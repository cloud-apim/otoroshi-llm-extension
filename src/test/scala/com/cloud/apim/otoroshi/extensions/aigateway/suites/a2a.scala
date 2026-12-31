package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatMessageContent, LlmExtensionOneOtoroshiServerPerSuite}
import com.cloud.apim.otoroshi.extensions.aigateway.a2a.*
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{A2AConnector, A2AConnectorAuth, A2AServer, A2AServerBackend, A2AServerCard, A2ASkillConfig, AiProvider, AnthropicApiResponseChoiceMessageToolCall, GenericApiResponseChoiceMessageToolCall}
import otoroshi.env.Env
import otoroshi.models.{ApiKey, EntityLocation, PrivateAppsUser, RouteIdentifier}
import otoroshi.next.models.*
import otoroshi.next.plugins.NgApikeyCallsConfig
import otoroshi.plugins.Keys
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{A2AServerPlugin, A2ASupportServer}
import play.api.libs.json.*
import reactor.core.publisher.Mono

import java.util.UUID
import scala.concurrent.duration.DurationInt

// Pure unit tests for the A2A v1.0 wire models (no running server required).
class A2ASuite extends munit.FunSuite {

  test("TextPart serializes as a member (no `kind`) with mediaType") {
    val js = A2APart.ofText("hello").json.as[JsObject]
    assertEquals((js \ "text").as[String], "hello")
    assertEquals((js \ "mediaType").as[String], "text/plain")
    assert(!js.keys.contains("kind"), "v1.0 parts must not carry a `kind` discriminator")
    assert(!js.keys.contains("type"), "v1.0 parts must not carry a `type` discriminator")
  }

  test("Part discrimination is by member presence (text|url|raw|data)") {
    val text = A2APart.format.reads(Json.obj("text" -> "hi")).get
    val file = A2APart.format.reads(Json.obj("url" -> "https://x/y.pdf", "mediaType" -> "application/pdf")).get
    val raw  = A2APart.format.reads(Json.obj("raw" -> "QQ==", "mediaType" -> "image/png")).get
    val data = A2APart.format.reads(Json.obj("data" -> Json.obj("k" -> "v"))).get
    assert(text.isText && !text.isFile && !text.isData)
    assert(file.isFile && file.url.contains("https://x/y.pdf"))
    assert(raw.isFile && raw.raw.contains("QQ=="))
    assert(data.isData && data.data.contains(Json.obj("k" -> "v")))
  }

  test("legacy mimeType is read into mediaType (0.3 backward read)") {
    val p = A2APart.format.reads(Json.obj("url" -> "https://x", "mimeType" -> "application/pdf")).get
    assertEquals(p.mediaType, Some("application/pdf"))
  }

  test("Message uses ROLE_* enum and round-trips") {
    val msg = A2AMessage(messageId = "m1", role = A2ARole.User, parts = Seq(A2APart.ofText("yo")), contextId = Some("ctx1"))
    val js = msg.json.as[JsObject]
    assertEquals((js \ "role").as[String], "ROLE_USER")
    assert(!js.keys.contains("kind"))
    val back = A2AMessage.format.reads(js).get
    assertEquals(back.role, A2ARole.User)
    assertEquals(back.textContent, "yo")
    assertEquals(back.contextId, Some("ctx1"))
  }

  test("Message reads legacy lowercase role (compat)") {
    val back = A2AMessage.format.reads(Json.obj("messageId" -> "m", "role" -> "user", "parts" -> Json.arr(Json.obj("text" -> "x")))).get
    assertEquals(back.role, A2ARole.User)
  }

  test("TaskState wire values are SCREAMING_SNAKE_CASE and terminal flags are correct") {
    assertEquals(TaskState.Completed.wire, "TASK_STATE_COMPLETED")
    assert(TaskState.Completed.isTerminal)
    assert(TaskState.Failed.isTerminal)
    assert(TaskState.InputRequired.isInterrupted)
    assert(!TaskState.Working.isTerminal)
    assertEquals(TaskState("TASK_STATE_WORKING"), TaskState.Working)
    // legacy kebab-case read
    assertEquals(TaskState("completed"), TaskState.Completed)
  }

  test("Task round-trips with completed status and agent message") {
    val agent = A2AMessage.agentText("done", Some("ctx"), Some("task"))
    val task = A2ATask("task", "ctx", TaskStatus(TaskState.Completed, Some(agent), Some("2026-03-12T10:00:00.000Z")), history = Seq(agent))
    val js = task.json.as[JsObject]
    assertEquals((js \ "status" \ "state").as[String], "TASK_STATE_COMPLETED")
    assert(!js.keys.contains("kind"))
    val back = A2ATask.format.reads(js).get
    assertEquals(back.id, "task")
    assertEquals(back.status.state, TaskState.Completed)
    assertEquals(back.history.size, 1)
  }

  test("StreamResponse encapsulates by member and parses back") {
    val ev = TaskStatusUpdateEvent("t", "c", TaskStatus(TaskState.Working))
    val result = StreamResponse.OfStatusUpdate(ev).resultJson
    assert(result.keys.contains("statusUpdate"))
    assert(!result.keys.contains("kind"))
    StreamResponse.fromResult(result) match {
      case Some(StreamResponse.OfStatusUpdate(e)) =>
        assertEquals(e.taskId, "t")
        assertEquals(e.status.state, TaskState.Working)
      case other => fail(s"expected OfStatusUpdate, got $other")
    }
  }

  test("SendMessageResponse encapsulates the task by member") {
    val task = A2ATask("t", "c", TaskStatus(TaskState.Completed))
    val rpc = A2AJsonRpc.ok(JsNumber(1), Json.obj("task" -> task.json))
    assertEquals((rpc \ "jsonrpc").as[String], "2.0")
    assertEquals((rpc \ "result" \ "task" \ "id").as[String], "t")
  }

  test("error envelope carries google.rpc.ErrorInfo") {
    val rpc = A2AJsonRpc.err(JsNumber(1), A2AErrors.TaskNotFound, "task not found", Some(A2AErrors.errorInfo("TASK_NOT_FOUND", Json.obj("taskId" -> "x"))))
    assertEquals((rpc \ "error" \ "code").as[Int], -32001)
    val info = (rpc \ "error" \ "data").as[JsArray].value.head
    assertEquals((info \ "reason").as[String], "TASK_NOT_FOUND")
    assertEquals((info \ "domain").as[String], "a2a-protocol.org")
    assertEquals((info \ "@type").as[String], "type.googleapis.com/google.rpc.ErrorInfo")
  }

  test("AgentCard generated from A2AServer uses supportedInterfaces with protocolVersion 1.0") {
    val server = A2AServer(
      id = "a2a-server_test",
      name = "Math Tutor",
      description = "Helps with math",
      agentCard = A2AServerCard(skills = Seq(A2ASkillConfig("math", "Math", "Math help", tags = Seq("math")))),
      backend = A2AServerBackend(kind = "agent", agent = Some(Json.obj("name" -> "a", "instructions" -> Json.arr("x"), "provider" -> "p"))),
    )
    val card = server.toAgentCard("https://otoroshi.example.com/math").json.as[JsObject]
    assert(!card.keys.contains("url"), "v1.0 AgentCard has no top-level url")
    assert(!card.keys.contains("preferredTransport"), "v1.0 dropped preferredTransport")
    val ifaces = (card \ "supportedInterfaces").as[JsArray].value
    assertEquals(ifaces.size, 1)
    assertEquals((ifaces.head \ "url").as[String], "https://otoroshi.example.com/math")
    assertEquals((ifaces.head \ "protocolBinding").as[String], "JSONRPC")
    assertEquals((ifaces.head \ "protocolVersion").as[String], "1.0")
    assertEquals((card \ "skills").as[JsArray].value.size, 1)
    assertEquals((card \ "capabilities" \ "extendedAgentCard").as[Boolean], false)
  }

  test("partsToContent maps each A2A part variant to the right ChatMessageContent") {
    val parts = Seq(
      A2APart.ofText("hello"),
      A2APart(url = Some("https://x/y.png"), mediaType = Some("image/png")),
      A2APart(raw = Some("QQ=="), mediaType = Some("image/png")),
      A2APart(url = Some("https://x/d.pdf"), mediaType = Some("application/pdf")),
      A2APart(data = Some(Json.obj("k" -> "v"))),
    )
    val content = A2ASupportServer.partsToContent(parts)
    assertEquals(content.size, 5)
    content(0) match { case ChatMessageContent.TextContent(t) => assertEquals(t, "hello"); case o => fail(s"expected TextContent, got $o") }
    content(1) match { case ChatMessageContent.ImageContent(mt, url, data) => assertEquals(mt, "image/png"); assertEquals(url, Some("https://x/y.png")); assert(data.isEmpty); case o => fail(s"expected ImageContent(url), got $o") }
    content(2) match { case ChatMessageContent.ImageContent(mt, url, data) => assertEquals(mt, "image/png"); assert(url.isEmpty); assert(data.isDefined); case o => fail(s"expected ImageContent(raw), got $o") }
    content(3) match { case ChatMessageContent.PdfFileContent(url, _, _, _, _, _) => assertEquals(url, Some("https://x/d.pdf")); case o => fail(s"expected PdfFileContent, got $o") }
    content(4) match { case ChatMessageContent.TextContent(t) => assert(t.contains("\"k\"")); case o => fail(s"expected TextContent(json), got $o") }
  }

  test("buildAgentInput produces one user message with the mapped parts") {
    val msg = A2AMessage("m", A2ARole.User, Seq(A2APart.ofText("a"), A2APart(url = Some("https://x/y.png"), mediaType = Some("image/png"))))
    val input = A2ASupportServer.buildAgentInput(msg)
    assertEquals(input.messages.size, 1)
    assertEquals(input.messages.head.role, "user")
    assertEquals(input.messages.head.contentParts.size, 2)
  }

  test("buildAgentInput falls back to textContent when no mappable parts") {
    val msg = A2AMessage("m", A2ARole.User, Seq(A2APart.ofText("just text")))
    val input = A2ASupportServer.buildAgentInput(msg)
    input.messages.head.contentParts.head match {
      case ChatMessageContent.TextContent(t) => assertEquals(t, "just text")
      case o => fail(s"expected TextContent, got $o")
    }
  }

  test("artifactUpdate stream event encapsulates by member without kind") {
    val ev = TaskArtifactUpdateEvent("t", "c", Artifact("art-1", Seq(A2APart.ofText("chunk"))), append = true, lastChunk = false)
    val result = StreamResponse.OfArtifactUpdate(ev).resultJson
    assert(result.keys.contains("artifactUpdate"))
    assert(!result.keys.contains("kind"))
    assertEquals((result \ "artifactUpdate" \ "append").as[Boolean], true)
    assertEquals((result \ "artifactUpdate" \ "artifact" \ "parts").as[JsArray].value.size, 1)
    // round-trips back through fromResult
    StreamResponse.fromResult(result) match {
      case Some(StreamResponse.OfArtifactUpdate(e)) => assertEquals(e.taskId, "t"); assert(e.append)
      case other => fail(s"expected OfArtifactUpdate, got $other")
    }
  }

  test("A2A tool-call is classified by the a2a___ prefix (idx + skill id)") {
    val tc = GenericApiResponseChoiceMessageToolCall(Json.obj("id" -> "c1", "function" -> Json.obj("name" -> "a2a___2___route-optimizer", "arguments" -> Json.obj("message" -> "hi"))))
    assert(tc.isA2A)
    assert(!tc.isMcp && !tc.isWasm && !tc.isSearchEngine)
    assertEquals(tc.function.a2aConnectorId, 2)
    assertEquals(tc.function.a2aFunctionName, "route-optimizer")
  }

  test("A2A skill id containing ___ is preserved in a2aFunctionName") {
    val tc = GenericApiResponseChoiceMessageToolCall(Json.obj("function" -> Json.obj("name" -> "a2a___0___weird___skill")))
    assertEquals(tc.function.a2aConnectorId, 0)
    assertEquals(tc.function.a2aFunctionName, "weird___skill")
  }

  test("Anthropic A2A tool-call classification") {
    val tc = AnthropicApiResponseChoiceMessageToolCall(Json.obj("id" -> "t1", "name" -> "a2a___1___math", "input" -> Json.obj("message" -> "2+2")))
    assert(tc.isA2A)
    assertEquals(tc.a2aConnectorId, 1)
    assertEquals(tc.a2aFunctionName, "math")
    assertEquals(tc.arguments, Json.stringify(Json.obj("message" -> "2+2")))
  }

  test("mcp___ tool-call is NOT classified as A2A") {
    val tc = GenericApiResponseChoiceMessageToolCall(Json.obj("function" -> Json.obj("name" -> "mcp___0___do_thing")))
    assert(tc.isMcp)
    assert(!tc.isA2A)
  }

  test("A2AConnectorAuth.toHeaders builds the right headers per kind") {
    assertEquals(A2AConnectorAuth(kind = "bearer", token = Some("sk-1")).toHeaders, Seq("Authorization" -> "Bearer sk-1"))
    assertEquals(A2AConnectorAuth(kind = "apikey", headerName = Some("X-Api-Key"), value = Some("v")).toHeaders, Seq("X-Api-Key" -> "v"))
    assertEquals(A2AConnectorAuth(kind = "custom_headers", headers = Map("H" -> "V")).toHeaders, Seq("H" -> "V"))
    assertEquals(A2AConnectorAuth(kind = "none").toHeaders, Seq.empty)
    val basic = A2AConnectorAuth(kind = "basic", username = Some("u"), password = Some("p")).toHeaders
    assertEquals(basic.head._1, "Authorization")
    assert(basic.head._2.startsWith("Basic "))
  }

  test("A2AConnector entity JSON round-trips (auth + tls + paths)") {
    val conn = A2AConnector(
      id = "a2a-connector_test",
      name = "Remote planner",
      description = "d",
      url = "https://remote.example.com",
      authentication = A2AConnectorAuth(kind = "bearer", token = Some("sk-xxx")),
      skillsFilter = Seq("plan"),
    )
    val back = A2AConnector.format.reads(conn.json).get
    assertEquals(back.id, "a2a-connector_test")
    assertEquals(back.url, "https://remote.example.com")
    assertEquals(back.agentCardPath, "/.well-known/agent-card.json")
    assertEquals(back.agentCardFallbackPath, "/.well-known/agent.json")
    assertEquals(back.authentication.kind, "bearer")
    assertEquals(back.authentication.token, Some("sk-xxx"))
    assertEquals(back.skillsFilter, Seq("plan"))
  }

  test("A2APushConfig round-trips and AuthenticationInfo builds an Authorization header") {
    val cfg = A2APushConfig(id = "p1", taskId = "t1", url = "https://hook.example.com", token = Some("tok"), authentication = Some(AuthenticationInfo("Bearer", Some("sek"))))
    val back = A2APushConfig.from(cfg.json)
    assertEquals(back.id, "p1")
    assertEquals(back.taskId, "t1")
    assertEquals(back.url, "https://hook.example.com")
    assertEquals(back.token, Some("tok"))
    assertEquals(back.authentication.flatMap(_.header), Some("Authorization" -> "Bearer sek"))
  }

  test("a push config is given back without the token and the credentials") {
    val cfg = A2APushConfig(id = "p1", taskId = "t1", url = "https://hook.example.com", token = Some("tok"), authentication = Some(AuthenticationInfo("Bearer", Some("sek"))))
    assertEquals(cfg.publicJson, Json.obj("id" -> "p1", "taskId" -> "t1", "url" -> "https://hook.example.com", "authentication" -> Json.obj("scheme" -> "Bearer")))
  }

  test("a caller is known by its api key, its user and its token") {
    def caller(key: Option[String] = None, user: Option[(String, JsObject)] = None, token: Option[JsObject] = None) = A2ASupportServer.callerOf {
      val attrs = TypedMap.empty
      key.foreach(id => attrs.put(Keys.ApiKeyKey -> ApiKey(clientId = id, clientSecret = "secret", clientName = "app", authorizedEntities = Seq.empty)))
      user.foreach { case (email, profile) => attrs.put(Keys.UserKey -> PrivateAppsUser(
        randomId = UUID.randomUUID().toString, name = email, email = email, profile = profile, realm = "r", authConfigId = "auth", otoroshiData = None, tags = Seq.empty, metadata = Map.empty, location = EntityLocation.default)) }
      token.foreach(payload => attrs.put(Keys.MatchedInputTokenKey -> payload))
      attrs
    }
    val jane = ("jane@acme.io", Json.obj("sub" -> "1"))
    val token = Json.obj("iss" -> "idp", "sub" -> "1")
    val callers = Seq(
      caller(Some("k1")), caller(Some("k2")), caller(user = Some(jane)), caller(user = Some(jane.copy(_1 = "joe@acme.io"))), caller(user = Some(jane.copy(_2 = Json.obj("sub" -> "2")))),
      caller(token = Some(token)), caller(token = Some(token ++ Json.obj("sub" -> "2"))), caller(token = Some(token ++ Json.obj("iss" -> "other"))),
      caller(token = Some(Json.obj("iss" -> "idp", "client_id" -> "app"))), caller(token = Some(Json.obj("azp" -> "app"))),
      // users of the same application
      caller(Some("k1"), Some(jane)), caller(Some("k1"), token = Some(token)), caller(Some("k1"), Some(jane), Some(token)),
    )
    assert(callers.forall(_.isDefined))
    assertEquals(callers.distinct.size, callers.size)
    // a new token of the same user, a new session
    assertEquals(caller(token = Some(token ++ Json.obj("iat" -> 2, "jti" -> "b"))), caller(token = Some(token ++ Json.obj("iat" -> 1, "jti" -> "a"))))
    assertEquals(caller(user = Some(jane)), caller(user = Some(jane)))
    // nothing that tells one from another
    Seq(caller(), caller(token = Some(Json.obj("iss" -> "idp"))), caller(user = Some(("--", Json.obj()))), caller(user = Some(("No email", Json.obj())))).foreach(c => assertEquals(c, None))
  }

  test("the owner of a task is its server and its caller, whatever their names are made of") {
    def owner(server: String, caller: String) = A2ATaskOwner(server, Some(JsString(caller)))
    val owners = Seq(
      owner("a", "b"), owner("a", "c"), owner("b", "b"), owner("a:b", "c"), owner("a", "b:c"), owner("a", "caller\",\"b"), owner("a", "shared"), owner("a", ""),
      A2ATaskOwner("a"), A2ATaskOwner("b"), A2ATaskOwner("a", shared = true),
    )
    assertEquals(owners.map(_.id).distinct.size, owners.size)
    assertEquals(owner("a", "b").id, owner("a", "b").id)
    assertEquals(owner("a", "b").copy(shared = true).id, A2ATaskOwner("a", shared = true).id)
    assertEquals(Seq(owner("a", "b"), A2ATaskOwner("a", shared = true), A2ATaskOwner("a")).map(_.canList), Seq(true, true, false))
  }

  test("push webhook payload is a StreamResponse {task} (no kind)") {
    val task = A2ATask("t", "c", TaskStatus(TaskState.Completed))
    val payload = StreamResponse.OfTask(task).resultJson
    assert(payload.keys.contains("task"))
    assert(!payload.keys.contains("kind"))
    assertEquals((payload \ "task" \ "id").as[String], "t")
  }

  test("A2AConnectorAuth oauth2_client_credentials round-trips") {
    val auth = A2AConnectorAuth(kind = "oauth2_client_credentials", tokenUrl = Some("https://idp/token"), clientId = Some("cid"), clientSecret = Some("sec"), scope = Some("a2a"))
    val back = A2AConnectorAuth.from(auth.json)
    assertEquals(back.kind, "oauth2_client_credentials")
    assertEquals(back.tokenUrl, Some("https://idp/token"))
    assertEquals(back.clientId, Some("cid"))
    assertEquals(back.clientSecret, Some("sec"))
    assertEquals(back.scope, Some("a2a"))
    // oauth2 yields no synchronous headers (resolved async)
    assertEquals(back.toHeaders, Seq.empty)
  }

  test("tenant propagates to AgentInterface and round-trips on both entities") {
    val server = A2AServer(id = "a2a-server_t", name = "srv", tenant = Some("acme"),
      backend = A2AServerBackend(kind = "agent", agent = Some(Json.obj("name" -> "a", "instructions" -> Json.arr("x"), "provider" -> "p"))))
    val card = server.toAgentCard("https://x/a2a").json.as[JsObject]
    assertEquals((card \ "supportedInterfaces" \ 0 \ "tenant").as[String], "acme")
    assertEquals(A2AServer.format.reads(server.json).get.tenant, Some("acme"))

    val conn = A2AConnector(id = "a2a-connector_t", name = "c", url = "https://r", tenant = Some("acme"))
    assertEquals(A2AConnector.format.reads(conn.json).get.tenant, Some("acme"))
  }

  test("A2AServer entity JSON round-trips") {
    val server = A2AServer(
      id = "a2a-server_test",
      name = "srv",
      description = "d",
      agentCard = A2AServerCard(skills = Seq(A2ASkillConfig("main", "Main", "main skill"))),
      backend = A2AServerBackend(kind = "workflow", workflowRef = Some("workflow_123")),
      pushAllowedHosts = Seq("hooks.internal"),
      sharedTasks = true,
    )
    val back = A2AServer.format.reads(server.json).get
    assertEquals(back.sharedTasks, true)
    assertEquals(A2AServer.format.reads(server.json.as[JsObject] - "shared_tasks").get.sharedTasks, false)
    assertEquals(back.pushAllowedHosts, Seq("hooks.internal"))
    assertEquals(A2AServer.format.reads(server.json.as[JsObject] - "push_allowed_hosts").get.pushAllowedHosts, Seq.empty)
    assertEquals(back.id, "a2a-server_test")
    assertEquals(back.name, "srv")
    assertEquals(back.backend.kind, "workflow")
    assertEquals(back.backend.workflowRef, Some("workflow_123"))
    assertEquals(back.agentCard.skills.size, 1)
    assertEquals(back.agentCard.skills.head.id, "main")
  }
}

// The tasks of the A2A servers, asked by several callers through the routes of these servers
class A2ATasksSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  given env: Env = otoroshi.env

  private val (modelPort, _) = createTestServer("a2a-model", (req, response) => req.receive().aggregate().asString().defaultIfEmpty("").flatMap { _ =>
    response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
      "id" -> "chatcmpl-1", "object" -> "chat.completion", "created" -> 1700000000, "model" -> "a-model",
      "choices" -> Json.arr(Json.obj("index" -> 0, "finish_reason" -> "stop", "message" -> Json.obj("role" -> "assistant", "content" -> "forty two"))),
      "usage" -> Json.obj("prompt_tokens" -> 1, "completion_tokens" -> 1, "total_tokens" -> 2),
    ).stringify)).`then`()
  })
  private val provider = AiProvider(id = "provider_a2a_tasks", name = "a2a tasks", provider = "openai",
    connection = Json.obj("base_url" -> s"http://localhost:$modelPort/v1", "token" -> "sk-test", "timeout" -> 10000), options = Json.obj("model" -> "a-model"))

  private def server(name: String, shared: Boolean = false) = A2AServer(id = s"a2a-server_$name", name = name,
    agentCard = A2AServerCard(capabilities = AgentCapabilities(streaming = true, pushNotifications = true)),
    backend = A2AServerBackend(agent = Json.obj("name" -> "agent", "description" -> "", "instructions" -> Json.arr("answer"), "provider" -> provider.id).some),
    sharedTasks = shared)
  private val math = server("math")
  private val history = server("history")
  private val team = server("team", shared = true)

  private val secret = "a-secret-that-is-long-enough-for-hs512-signatures"
  private val verifier = Json.obj(
    "id" -> "verifier_a2a_tasks", "name" -> "a2a tasks", "desc" -> "", "enabled" -> true, "strict" -> true,
    "source" -> Json.obj("type" -> "InHeader", "name" -> "Authorization", "remove" -> "Bearer "),
    "algoSettings" -> Json.obj("type" -> "HSAlgoSettings", "size" -> 512, "secret" -> secret),
    "strategy" -> Json.obj("type" -> "PassThrough", "verificationSettings" -> Json.obj("fields" -> Json.obj(), "arrayFields" -> Json.obj())),
  )

  private def plugin(name: String, config: JsObject) = NgPluginInstance(plugin = s"cp:$name", config = NgPluginInstanceConfig(config))
  private val keys = plugin("otoroshi.next.plugins.ApikeyCalls", NgApikeyCallsConfig().json.asObject)
  private val tokens = plugin("otoroshi.next.plugins.JwtVerification", Json.obj("verifiers" -> Json.arr("verifier_a2a_tasks")))
  private val users = plugin("otoroshi.next.plugins.NgJwtUserExtractor", Json.obj("verifier" -> "verifier_a2a_tasks"))

  private def route(name: String, server: A2AServer, auth: NgPluginInstance*) = NgRoute(
    location = EntityLocation.default, id = s"route_a2a_$name", name = name, description = "", tags = Seq.empty, metadata = Map.empty,
    enabled = true, debugFlow = false, capture = false, exportReporting = false,
    frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"a2a-$name.oto.tools"))),
    backend = NgBackend.empty.copy(targets = Seq(NgTarget.default)),
    plugins = NgPlugins(auth ++ Seq(plugin(classOf[A2AServerPlugin].getName, Json.obj("ref" -> server.id)))),
  )
  private val routes = Seq(
    route("math", math, keys), route("math-bis", math, keys), route("math-open", math), route("math-tokens", math, tokens), route("math-users", math, users),
    route("history", history, keys), route("team", team, keys), route("team-open", team),
  )

  private def key(name: String) = ApiKey(clientId = s"a2a_$name", clientSecret = "secret", clientName = name, authorizedEntities = routes.map(r => RouteIdentifier(r.id)))
  private val (one, two) = (key("one"), key("two"))

  override def beforeAll(): Unit = {
    super.beforeAll()
    assert(client.forLlmEntity("providers").upsertEntity(provider).awaitf(10.seconds).createdOrUpdated)
    Seq(math, history, team).foreach(s => assert(client.forLlmEntity("a2a-servers").upsertEntity(s).awaitf(10.seconds).createdOrUpdated))
    assert(client.forEntity("security.otoroshi.io", "v1", "jwt-verifiers").upsertRaw("verifier_a2a_tasks", verifier).awaitf(10.seconds).createdOrUpdated)
    routes.foreach(r => assert(client.forEntity("proxy.otoroshi.io", "v1", "routes").upsertEntity(r).awaitf(10.seconds).createdOrUpdated))
    Seq(one, two).foreach(k => assert(client.forEntity("apim.otoroshi.io", "v1", "apikeys").upsertEntity(k).awaitf(10.seconds).createdOrUpdated))
    await(4.seconds)
  }

  private type Caller = Map[String, String]
  private val nobody: Caller = Map.empty
  private def by(key: ApiKey): Caller = Map("Otoroshi-Client-Id" -> key.clientId, "Otoroshi-Client-Secret" -> key.clientSecret)
  private def tokenOf(subject: String): Caller =
    Map("Authorization" -> s"Bearer ${JWT.create().withIssuer("idp").withSubject(subject).withClaim("email", s"$subject@acme.io").withJWTId(UUID.randomUUID().toString).sign(Algorithm.HMAC512(secret))}")

  private def raw(route: String, caller: Caller, method: String, params: JsObject): String = {
    val resp = client.call("POST", s"http://a2a-$route.oto.tools:$port/", caller + ("Content-Type" -> "application/json"),
      Json.obj("jsonrpc" -> "2.0", "id" -> 1, "method" -> method, "params" -> params).some).awaitf(20.seconds)
    assertEquals(resp.status, 200, s"$route $method ${resp.body}")
    resp.body
  }
  private def rpc(route: String, caller: Caller, method: String, params: JsObject): JsValue = Json.parse(raw(route, caller, method, params))
  private def code(answer: JsValue): Option[Int] = answer.at("error.code").asOpt[Int]

  private def send(route: String, caller: Caller, contextId: Option[String] = None): String = {
    val message = Json.obj("messageId" -> "m", "role" -> "ROLE_USER", "parts" -> Json.arr(Json.obj("text" -> "what is it?"))) ++ contextId.map(c => Json.obj("contextId" -> c)).getOrElse(Json.obj())
    val answer = rpc(route, caller, "SendMessage", Json.obj("message" -> message))
    assertEquals(answer.at("result.task.status.state").asOpt[String], "TASK_STATE_COMPLETED".some, answer.stringify)
    answer.at("result.task.id").asString
  }
  private def reads(route: String, caller: Caller, taskId: String): Boolean = rpc(route, caller, "GetTask", Json.obj("id" -> taskId)).at("result.task.id").asOpt[String].contains(taskId)
  private def listed(route: String, caller: Caller, params: JsObject = Json.obj()): Set[String] = {
    val page = rpc(route, caller, "ListTasks", params)
    val ids = page.at("result.tasks").as[Seq[JsObject]].map(_.select("id").asString)
    assertEquals(page.at("result.totalSize").asOpt[Int], ids.size.some)
    ids.toSet
  }
  // a task that is still in progress
  private def started(server: A2AServer, key: ApiKey): String = {
    val owner = A2ASupportServer.tasksOf(server, TypedMap.empty.put(Keys.ApiKeyKey -> key))
    new A2ATaskStore(env, owner).put(A2ATask(A2A.newId("task"), A2A.newId("ctx"), TaskStatus(TaskState.Working, None, Some(A2A.nowTimestamp())))).awaitf(10.seconds).id
  }

  // every method that is given a task
  private def answers(route: String, caller: Caller, taskId: String): Seq[String] = Seq(
    "GetTask" -> Json.obj("id" -> taskId),
    "CancelTask" -> Json.obj("id" -> taskId),
    "SubscribeToTask" -> Json.obj("id" -> taskId),
    "CreateTaskPushNotificationConfig" -> Json.obj("taskId" -> taskId, "id" -> "hook", "url" -> "https://hooks.example.com/other"),
    "GetTaskPushNotificationConfig" -> Json.obj("taskId" -> taskId, "id" -> "hook"),
    "ListTaskPushNotificationConfigs" -> Json.obj("taskId" -> taskId),
    "DeleteTaskPushNotificationConfig" -> Json.obj("taskId" -> taskId, "id" -> "hook"),
  ).map { case (method, params) => raw(route, caller, method, params).replace(taskId, "the-task") }

  test("a task is the one of its caller on its server") {
    val done = send("math", by(one))
    val working = started(math, one)
    Seq(done, working).foreach { id =>
      rpc("math", by(one), "CreateTaskPushNotificationConfig", Json.obj("taskId" -> id, "id" -> "hook", "url" -> "https://hooks.example.com/mine"))
      val unknown = answers("math", by(two), A2A.newId("task"))
      assertEquals(unknown.take(4).map(a => code(Json.parse(a))).distinct, Seq(A2AErrors.TaskNotFound.some))
      assertEquals(answers("math", by(two), id), unknown, "another caller")
      assertEquals(answers("history", by(one), id), unknown, "another server")
      assertEquals(answers("math-open", nobody, id), unknown, "no caller")
      assertEquals(answers("math-tokens", tokenOf("jane"), id), unknown, "a caller known otherwise")
    }
    // nothing changed for its caller, from any route of the server
    Seq("math", "math-bis").foreach { route =>
      assertEquals(rpc(route, by(one), "GetTask", Json.obj("id" -> working)).at("result.task.status.state").asOpt[String], "TASK_STATE_WORKING".some)
      assertEquals(rpc(route, by(one), "GetTaskPushNotificationConfig", Json.obj("taskId" -> working, "id" -> "hook")).at("result.url").asOpt[String], "https://hooks.example.com/mine".some)
      assert(raw(route, by(one), "SubscribeToTask", Json.obj("id" -> done)).contains("TASK_STATE_COMPLETED"))
    }
    assertEquals(code(rpc("math", by(one), "CancelTask", Json.obj("id" -> done))), A2AErrors.TaskNotCancelable.some)
    assertEquals(rpc("math", by(one), "CancelTask", Json.obj("id" -> working)).at("result.task.status.state").asOpt[String], "TASK_STATE_CANCELED".some)
  }

  test("a caller lists its tasks on a server") {
    val before = listed("math", by(one))
    // the same context, that its clients choose
    val (first, second, other, elsewhere) = (send("math", by(one), "trip".some), send("math-bis", by(one)), send("math", by(two), "trip".some), send("history", by(one), "trip".some))
    assertEquals(listed("math", by(one)) -- before, Set(first, second))
    assertEquals(listed("math", by(one), Json.obj("contextId" -> "trip")), Set(first))
    assertEquals(listed("math", by(two), Json.obj("contextId" -> "trip")), Set(other))
    assert(!listed("math", by(two)).contains(first))
    assertEquals(listed("history", by(one)), Set(elsewhere))
  }

  test("the tasks of a user and of a token are kept from one token to the next") {
    Seq("math-tokens", "math-users").foreach { route =>
      val task = send(route, tokenOf("jane"))
      assert(reads(route, tokenOf("jane"), task), route)
      assertEquals(listed(route, tokenOf("jane")), Set(task), route)
      assert(!reads(route, tokenOf("joe"), task), route)
      assertEquals(listed(route, tokenOf("joe")), Set.empty[String], route)
    }
  }

  test("without authentication a task is read with its id, and not listed") {
    val task = send("math-open", nobody, "trip".some)
    assert(reads("math-open", nobody, task))
    Seq(Json.obj(), Json.obj("contextId" -> "trip")).foreach(params => assertEquals(code(rpc("math-open", nobody, "ListTasks", params)), A2AErrors.UnsupportedOperation.some))
    assert(!reads("math", by(one), task))
  }

  test("the callers of a server can share their tasks") {
    val (first, second) = (send("team", by(one)), started(team, two))
    assertEquals(listed("team", by(two)), Set(first, second))
    assertEquals(listed("team-open", nobody), Set(first, second))
    assertEquals(rpc("team", by(one), "CancelTask", Json.obj("id" -> second)).at("result.task.status.state").asOpt[String], "TASK_STATE_CANCELED".some)
    assert(!reads("math", by(one), first), "on this server only")
  }

  test("the token and the credentials of a push config are kept for the notifications") {
    val task = send("math", by(one))
    val config = Json.obj("taskId" -> task, "id" -> "hook", "url" -> "https://hooks.example.com/", "token" -> "the-token", "authentication" -> Json.obj("scheme" -> "Bearer", "credentials" -> "the-credentials"))
    val expected = Json.obj("taskId" -> task, "id" -> "hook", "url" -> "https://hooks.example.com/", "authentication" -> Json.obj("scheme" -> "Bearer"))
    val ref = Json.obj("taskId" -> task, "id" -> "hook")
    assertEquals(rpc("math", by(one), "CreateTaskPushNotificationConfig", config).at("result").asOpt[JsObject], expected.some)
    assertEquals(rpc("math", by(one), "GetTaskPushNotificationConfig", ref).at("result").asOpt[JsObject], expected.some)
    assertEquals(rpc("math", by(one), "ListTaskPushNotificationConfigs", ref).at("result.configs").asOpt[Seq[JsObject]], Seq(expected).some)
    val owner = A2ASupportServer.tasksOf(math, TypedMap.empty.put(Keys.ApiKeyKey -> one))
    val kept = new A2ATaskStore(env, owner).getPushConfig(task, "hook").awaitf(10.seconds)
    assertEquals(kept.flatMap(_.token), "the-token".some)
    assertEquals(kept.flatMap(_.authentication).flatMap(_.credentials), "the-credentials".some)
  }

  test("the tasks stored without an owner are not served") {
    val prefix = s"${env.storageRoot}:extensions:${AiExtension.id.cleanup}"
    val redis = env.datastores.redis
    val task = A2ATask("task-of-before", "ctx-of-before", TaskStatus(TaskState.Working, None, Some(A2A.nowTimestamp())))
    redis.set(s"$prefix:a2a-tasks:${task.id}", task.json.stringify, exSeconds = Some(600)).awaitf(10.seconds)
    Seq("a2a-task-index", s"a2a-contexts:${task.contextId}").foreach(index => redis.sadd(s"$prefix:$index", task.id).awaitf(10.seconds))
    Seq("math" -> by(one), "team" -> by(one), "math-open" -> nobody).foreach { case (route, caller) =>
      assertEquals(code(rpc(route, caller, "GetTask", Json.obj("id" -> task.id))), A2AErrors.TaskNotFound.some, route)
      assertEquals(code(rpc(route, caller, "CancelTask", Json.obj("id" -> task.id))), A2AErrors.TaskNotFound.some, route)
    }
    Seq("math", "team").foreach(route => assertEquals(listed(route, by(one), Json.obj("contextId" -> task.contextId)), Set.empty[String], route))
  }
}
