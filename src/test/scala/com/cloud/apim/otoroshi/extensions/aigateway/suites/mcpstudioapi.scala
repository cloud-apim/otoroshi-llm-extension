package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.{JsObject, JsValue, Json}
import play.api.libs.ws.WSResponse
import reactor.core.publisher.Mono

import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.concurrent.duration.DurationInt

// The admin api of MCP Studio builds the workspaces, servers and everything they use, with the rights of its caller.
class McpStudioApiSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  val chatReceived = new java.util.concurrent.atomic.AtomicReference[JsValue](play.api.libs.json.JsNull)
  // what the MCP server behind the gateway got with its last tool call: the headers and the _meta of ChatGPT
  val upstreamHints = new java.util.concurrent.atomic.AtomicReference[JsObject](Json.obj())

  val (apiPort, _) = createTestServerWithRoutes("mcp-studio-api", routes => routes
    .get("/flight", (_, response) => {
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just("""{"departure":"08:00","duration":"13h"}"""))
    })
    // a chat channel (slack-like) the alerts are posted to
    .post("/hook", (_, response) => response.status(200).sendString(Mono.just("ok")))
    // an MCP server behind the gateway, reading the hints ChatGPT gives (an end user, a conversation, a request id)
    .post("/upstream-mcp", (req, response) => req.receive().aggregate().asString().flatMap { body =>
      val msg = Json.parse(body)
      val id = (msg \ "id").asOpt[JsValue].getOrElse(play.api.libs.json.JsNull)
      def answer(result: JsValue) = response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj("jsonrpc" -> "2.0", "id" -> id, "result" -> result).stringify)).`then`()
      (msg \ "method").asOpt[String].getOrElse("") match {
        case "initialize" => answer(Json.obj("protocolVersion" -> "2025-11-25", "capabilities" -> Json.obj("tools" -> Json.obj()), "serverInfo" -> Json.obj("name" -> "upstream", "version" -> "1.0")))
        case "tools/list" => answer(Json.obj("tools" -> Json.arr(Json.obj("name" -> "echo_hints", "description" -> "what the call says of itself", "inputSchema" -> Json.obj("type" -> "object", "properties" -> Json.obj())))))
        case "tools/call" =>
          upstreamHints.set(Json.obj(
            "headers" -> JsObject(Seq("x-openai-subject", "x-openai-session", "x-request-id").flatMap(h => Option(req.requestHeaders().get(h)).map(v => h -> play.api.libs.json.JsString(v)))),
            "meta" -> (msg \ "params" \ "_meta").asOpt[JsObject].getOrElse(Json.obj()),
          ))
          answer(Json.obj("content" -> Json.arr(Json.obj("type" -> "text", "text" -> "ok"))))
        case "resources/list" => answer(Json.obj("resources" -> Json.arr()))
        case "resources/templates/list" => answer(Json.obj("resourceTemplates" -> Json.arr()))
        case "prompts/list" => answer(Json.obj("prompts" -> Json.arr()))
        case _ if id != play.api.libs.json.JsNull => answer(Json.obj())
        case _ => response.status(202).send().`then`()
      }
    })
    // the models of the provider: some chat, the others make images, embeddings or speech
    .get("/v1/models", (_, response) => response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
      "object" -> "list",
      "data" -> Seq("a-model", "another-model", "gpt-image-1", "text-embedding-3-small", "whisper-1", "dall-e-3").map(id => Json.obj("id" -> id, "object" -> "model", "owned_by" -> "test")),
    ).stringify)).`then`())
    // a model answering with a tool call, streamed
    .post("/v1/chat/completions", (req, response) => req.receive().aggregate().asString().flatMap { body =>
      chatReceived.set(Json.parse(body))
      def chunk(delta: JsObject, finish: JsValue = play.api.libs.json.JsNull) = Json.obj("id" -> "c1", "object" -> "chat.completion.chunk", "created" -> 1700000000, "model" -> "a-model",
        "choices" -> Json.arr(Json.obj("index" -> 0, "delta" -> delta, "finish_reason" -> finish)))
      val events = Seq(
        chunk(Json.obj("role" -> "assistant", "tool_calls" -> Json.arr(Json.obj("index" -> 0, "id" -> "call_1", "type" -> "function", "function" -> Json.obj("name" -> "get_forecast", "arguments" -> ""))))),
        chunk(Json.obj("tool_calls" -> Json.arr(Json.obj("index" -> 0, "function" -> Json.obj("arguments" -> "{\"city\":\"Paris\"}"))))),
        chunk(Json.obj(), play.api.libs.json.JsString("tool_calls")),
        Json.obj("id" -> "c1", "object" -> "chat.completion.chunk", "created" -> 1700000000, "model" -> "a-model", "choices" -> Json.arr(),
          "usage" -> Json.obj("prompt_tokens" -> 10, "completion_tokens" -> 5, "total_tokens" -> 15)),
      ).map(e => s"data: ${e.stringify}\n\n").mkString + "data: [DONE]\n\n"
      response.status(200).addHeader("Content-Type", "text/event-stream").sendString(Mono.just(events)).`then`()
    })
  )

  // an OIDC issuer (Keycloak-like): its discovery document only, the studio never calls anything else at setup
  lazy val (issuerPort: Int, _) = createTestServerWithRoutes("mcp-studio-issuer", routes => routes
    .get("/realms/demo/.well-known/openid-configuration", (_, response) => {
      val base = s"http://localhost:$issuerPort/realms/demo"
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
        "issuer" -> base,
        "authorization_endpoint" -> s"$base/protocol/openid-connect/auth",
        "token_endpoint" -> s"$base/protocol/openid-connect/token",
        "userinfo_endpoint" -> s"$base/protocol/openid-connect/userinfo",
        "introspection_endpoint" -> s"$base/protocol/openid-connect/token/introspect",
        "end_session_endpoint" -> s"$base/protocol/openid-connect/logout",
        "jwks_uri" -> s"$base/protocol/openid-connect/certs",
        "registration_endpoint" -> s"$base/clients-registrations/openid-connect",
        "scopes_supported" -> Json.arr("openid", "tickets:read"),
        "code_challenge_methods_supported" -> Json.arr("plain", "S256"),
      ).stringify))
    })
  )

  def basicOf(id: String, secret: String): String = Base64.getEncoder.encodeToString(s"$id:$secret".getBytes(StandardCharsets.UTF_8))

  val basic: String = basicOf("admin-api-apikey-id", "admin-api-apikey-secret")

  def mcpStudioAs(auth: String, method: String, path: String, body: JsValue = null, headers: Map[String, String] = Map.empty): WSResponse =
    client.call(method, s"http://otoroshi-api.oto.tools:$port/api/extensions/cloud-apim/extensions/ai-extension/mcp-studio$path", Map("Authorization" -> s"Basic $auth") ++ headers, Option(body)).awaitf(30.seconds)

  def mcpStudio(method: String, path: String, body: JsValue = null): WSResponse = mcpStudioAs(basic, method, path, body)

  // an api key of the admin api with the rights of its `otoroshi-access-rights` metadata
  def adminApikey(id: String, rights: JsValue): String = {
    val url = s"http://otoroshi-api.oto.tools:$port/apis/apim.otoroshi.io/v1/apikeys"
    val template = client.call("GET", s"$url/_template", Map("Authorization" -> s"Basic $basic"), None).awaitf(30.seconds).json.as[JsObject]
    val created = client.call("POST", url, Map("Authorization" -> s"Basic $basic"), Some(template ++ Json.obj(
      "clientId" -> id,
      "clientSecret" -> s"$id-secret",
      "clientName" -> id,
      "authorizedEntities" -> Json.arr("group_admin-api-group"),
      "metadata" -> Json.obj("otoroshi-access-rights" -> rights.stringify),
    ))).awaitf(30.seconds)
    assert(created.status == 200 || created.status == 201, created.body)
    basicOf(id, s"$id-secret")
  }

  def entity(group: String, plural: String, id: String): Option[JsObject] = {
    val resp = client.call("GET", s"http://otoroshi-api.oto.tools:$port/apis/$group/v1/$plural/$id", Map("Authorization" -> s"Basic $basic"), None).awaitf(30.seconds)
    if (resp.status == 200) resp.json.asOpt[JsObject] else None
  }

  def aiEntity(plural: String, id: String): Option[JsObject] = entity("ai-gateway.extensions.cloud-apim.com", plural, id)

  // what was just written reaches the gateway (keys, routes, providers) within a second or so: poll rather than sleep
  def eventually(what: String, timeout: scala.concurrent.duration.FiniteDuration = 15.seconds)(ok: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + timeout.toMillis
    while (!ok && System.currentTimeMillis() < deadline) Thread.sleep(200)
    assert(ok, s"$what did not happen within $timeout")
  }

  def expect(resp: WSResponse, status: Int): JsValue = {
    assertEquals(resp.status, status, resp.body)
    if (resp.body.isEmpty) Json.obj() else resp.json
  }

  test("a workspace is created, read, renamed and deleted with its team") {
    val info = expect(mcpStudio("GET", "/_info"), 200)
    assert(info.select("features").as[Seq[String]].contains("workspaces"))
    assert(info.select("integrations").select("threat_studio").asOpt[Boolean].isDefined)

    val ws = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Support tools", "description" -> "the tools of the support team")), 201)
    val wsId = ws.select("id").asString
    assertEquals(ws.select("servers").as[Int], 0)
    assertEquals(ws.select("team_id").asString, s"team_mcp_studio_$wsId")
    val stored = aiEntity("mcp-studio-workspaces", wsId).get
    assertEquals(stored.select("_loc").select("teams").as[Seq[String]], Seq(s"team_mcp_studio_$wsId"))
    assertEquals(stored.select("metadata").select("mcp_studio_workspace").asString, wsId)
    assertEquals(stored.select("metadata").select("mcp_studio_kind").asString, "workspace")
    assertEquals(entity("organize.otoroshi.io", "teams", s"team_mcp_studio_$wsId").map(_.select("name").asString), Some("MCP Studio - Support tools"))

    assert(expect(mcpStudio("GET", "/workspaces"), 200).as[Seq[JsObject]].exists(_.select("id").asString == wsId))
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId"), 200).select("description").asString, "the tools of the support team")
    expect(mcpStudio("GET", "/workspaces/nope"), 404)
    expect(mcpStudio("POST", "/workspaces", Json.obj("description" -> "no name")), 400)

    val renamed = expect(mcpStudio("PATCH", s"/workspaces/$wsId", Json.obj("name" -> "Support", "settings" -> Json.obj("chat_model" -> "x"))), 200)
    assertEquals(renamed.select("name").asString, "Support")
    assertEquals(renamed.select("description").asString, "the tools of the support team")
    assertEquals(renamed.select("settings").select("chat_model").asString, "x")
    assertEquals(entity("organize.otoroshi.io", "teams", s"team_mcp_studio_$wsId").map(_.select("name").asString), Some("MCP Studio - Support"))
    expect(mcpStudio("PATCH", s"/workspaces/$wsId", Json.obj("name" -> " ")), 400)

    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
    assert(aiEntity("mcp-studio-workspaces", wsId).isEmpty)
    assert(entity("organize.otoroshi.io", "teams", s"team_mcp_studio_$wsId").isEmpty)
    expect(mcpStudio("GET", s"/workspaces/$wsId"), 404)
  }

  test("the mcp studio api applies the rights of its caller") {
    val writer = adminApikey("mcp-studio-writer", Json.arr(Json.obj("tenant" -> "default:rw", "teams" -> Json.arr("default:rw", "team_mcp_rights:rw"))))
    val reader = adminApikey("mcp-studio-reader", Json.arr(Json.obj("tenant" -> "default:r", "teams" -> Json.arr("team_mcp_rights:r"))))
    eventually("the keys of the admin api") {
      mcpStudioAs(writer, "GET", "/workspaces").status == 200 && mcpStudioAs(reader, "GET", "/workspaces").status == 200
    }

    val foreign = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Not for them")), 201).select("id").asString
    // what it creates stays in the teams it can write, so it keeps seeing it
    val mine = expect(mcpStudioAs(writer, "POST", "/workspaces", Json.obj("name" -> "For the team")), 201).select("id").asString
    assertEquals(aiEntity("mcp-studio-workspaces", mine).get.select("_loc").select("teams").as[Seq[String]], Seq(s"team_mcp_studio_$mine", "default", "team_mcp_rights"))

    val listed = expect(mcpStudioAs(writer, "GET", "/workspaces"), 200).as[Seq[JsObject]].map(_.select("id").asString)
    assert(listed.contains(mine))
    assert(!listed.contains(foreign))
    expect(mcpStudioAs(writer, "GET", s"/workspaces/$foreign"), 404)
    expect(mcpStudioAs(writer, "PATCH", s"/workspaces/$foreign", Json.obj("name" -> "intruder")), 404)
    expect(mcpStudioAs(writer, "DELETE", s"/workspaces/$foreign"), 404)

    val writerPermissions = expect(mcpStudioAs(writer, "GET", s"/workspaces/$mine"), 200).select("permissions").as[Seq[String]]
    assert(Seq("config:write", "keys:manage", "workspace:delete").forall(writerPermissions.contains), writerPermissions.toString)
    val readerView = expect(mcpStudioAs(reader, "GET", s"/workspaces/$mine"), 200)
    assertEquals(readerView.select("permissions").as[Seq[String]].sorted, Seq("activity:read", "audit:read", "config:read", "workspace:read"))
    expect(mcpStudioAs(reader, "PATCH", s"/workspaces/$mine", Json.obj("description" -> "read-only")), 403)
    // the audit trail is the one of the organization: its rows are for who reads all of it (no analytics here: 412)
    val auditor = adminApikey("mcp-studio-auditor", Json.arr(Json.obj("tenant" -> "default:r", "teams" -> Json.arr("*:r"))))
    eventually("the key of the auditor") { mcpStudioAs(auditor, "GET", s"/workspaces/$mine").status == 200 }
    def proof(auth: String, rows: Boolean): Int = mcpStudioAs(auth, "GET", s"/workspaces/$mine/audit/_proof?rows=$rows").status
    Seq(reader, writer).foreach { key =>
      assertEquals(proof(key, rows = true), 403)
      assertEquals(proof(key, rows = false), 412)
      assert(!expect(mcpStudioAs(key, "GET", s"/workspaces/$mine"), 200).select("permissions").as[Seq[String]].contains("audit:rows"))
    }
    Seq(auditor, basic).foreach { key =>
      assertEquals(proof(key, rows = true), 412)
      assert(expect(mcpStudioAs(key, "GET", s"/workspaces/$mine"), 200).select("permissions").as[Seq[String]].contains("audit:rows"))
    }
    expect(mcpStudioAs(reader, "DELETE", s"/workspaces/$mine"), 403)

    expect(mcpStudioAs(writer, "DELETE", s"/workspaces/$mine"), 204)
    expect(mcpStudio("DELETE", s"/workspaces/$foreign"), 204)
  }
  test("a server is published on its route, called with its keys, previewed, tested, and assembled into another one") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Flights")), 201).select("id").asString
    // a function of the workspace (its own part of the api comes with the functions)
    val functionId = s"tool-function_mcps_${java.util.UUID.randomUUID().toString.replace("-", "")}"
    val fn = client.call("POST", s"http://otoroshi-api.oto.tools:$port/apis/ai-gateway.extensions.cloud-apim.com/v1/tool-functions", Map("Authorization" -> s"Basic $basic"), Some(Json.obj(
      "id" -> functionId, "name" -> "get_flight_times", "description" -> "the flight times",
      "metadata" -> Json.obj("mcp_studio" -> "true", "mcp_studio_workspace" -> wsId, "mcp_studio_kind" -> "function"),
      "parameters" -> Json.obj("departure" -> Json.obj("type" -> "string")),
      "backend" -> Json.obj("kind" -> "Http", "options" -> Json.obj("method" -> "GET", "url" -> s"http://localhost:$apiPort/flight")),
    ))).awaitf(30.seconds)
    assert(fn.status == 200 || fn.status == 201, fn.body)

    // the server and its route
    val server = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Flight times", "functions" -> Json.arr(functionId))), 201)
    val sid = server.select("id").asString
    assertEquals(server.select("slug").asString, "flight-times")
    assert(server.select("url").asString.endsWith("flight-times.oto.tools/mcp") || server.select("url").asString.contains("flight-times.oto.tools:"), server.select("url").asString)
    assertEquals(server.select("auth").select("mode").asString, "apikey")
    val routeId = server.select("route_id").asString
    val route = entity("proxy.otoroshi.io", "routes", routeId).get
    assertEquals(route.select("frontend").select("domains").as[Seq[String]], Seq("flight-times.oto.tools"))
    assertEquals(route.select("plugins").as[Seq[JsObject]].map(_.select("plugin").asString.split("\\.").last),
      Seq("IpAddressAllowedList", "IpAddressBlockList", "MandatoryConsumerPreset", "McpRespEndpoint", "StaticResponse"))
    assert(route.select("tags").as[Seq[String]].contains("mcp-studio"))
    assertEquals(route.select("metadata").select("mcp_studio_workspace").asString, wsId)
    val virtual = aiEntity("mcp-virtual-servers", sid).get
    assertEquals(virtual.select("config").select("refs").as[Seq[String]], Seq(functionId))
    assertEquals(virtual.select("config").select("emit_audit_events").as[Boolean], true)
    assertEquals(virtual.select("config").select("structured_results").as[Boolean], true)
    expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Flight times")), 409)
    expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Nope", "functions" -> Json.arr("tool-function_elsewhere"))), 400)
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId"), 200).select("servers").as[Int], 1)

    // its keys
    val key = expect(mcpStudio("POST", s"/workspaces/$wsId/apikeys", Json.obj("name" -> "assistant", "servers" -> Json.arr(sid), "scopes" -> Json.arr("flights:read"))), 201)
    val clientId = key.select("client_id").asString
    val secret = key.select("client_secret").asString
    assertEquals(key.select("servers").as[Seq[String]], Seq(sid))
    val keyEntity = entity("apim.otoroshi.io", "apikeys", clientId).get
    assertEquals(keyEntity.select("authorizations").as[Seq[JsObject]].map(_.select("id").asString), Seq(routeId))
    assert(keyEntity.select("tags").as[Seq[String]].contains(s"mcp_studio_ws_$wsId"))
    assertEquals(keyEntity.select("metadata").select("mcp_scopes").asString, "flights:read")
    eventually("the route and the key of the server") {
      client.call("POST", "http://flight-times.oto.tools:" + port + "/mcp", Map("Otoroshi-Client-Id" -> clientId, "Otoroshi-Client-Secret" -> secret),
        Some(Json.obj("jsonrpc" -> "2.0", "id" -> 0, "method" -> "tools/list"))).awaitf(30.seconds).status == 200
    }

    // the public endpoint, with and without a key, and nothing else on the route
    val publicUrl = s"http://flight-times.oto.tools:$port"
    val withKey = Map("Otoroshi-Client-Id" -> clientId, "Otoroshi-Client-Secret" -> secret)
    def publicCall(id: Int, method: String, headers: Map[String, String], params: JsObject = Json.obj()) =
      client.call("POST", s"$publicUrl/mcp", headers, Some(Json.obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method, "params" -> params))).awaitf(30.seconds)
    assert(publicCall(1, "tools/list", Map.empty).status >= 400)
    val tools = publicCall(2, "tools/list", withKey)
    assertEquals(tools.status, 200, tools.body)
    assert(tools.body.contains("get_flight_times"), tools.body)
    // with keys, the whole route needs one (the consumer preset applies to every path), and only /mcp answers
    assertEquals(client.call("GET", s"$publicUrl/nope", Map.empty, None).awaitf(30.seconds).status, 401)
    assertEquals(client.call("GET", s"$publicUrl/nope", withKey, None).awaitf(30.seconds).status, 404)

    // what a client sees, and the playground
    val preview = expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$sid/_preview", Json.obj()), 200)
    assertEquals(preview.select("tools").as[Seq[JsObject]].map(_.select("name").asString), Seq("get_flight_times"))
    assertEquals(preview.select("collisions").as[Seq[String]], Seq.empty[String])
    val rpc = expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$sid/_rpc", Json.obj("method" -> "tools/call", "params" -> Json.obj("name" -> "get_flight_times", "arguments" -> Json.obj()))), 200)
    assertEquals((rpc \ "result" \ "structuredContent" \ "duration").as[String], "13h")
    assert(rpc.select("duration_ms").asOpt[Long].isDefined)
    val asKey = expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$sid/_rpc", Json.obj("method" -> "tools/list", "as" -> Json.obj("apikey" -> clientId))), 200)
    assert((asKey \ "result" \ "tools").as[Seq[JsObject]].nonEmpty, asKey.toString)
    assertEquals((expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$sid/_rpc", Json.obj("method" -> "nope")), 200) \ "error" \ "code").as[Int], -32601)

    // a source proxying it, probed then saved, assembled with a prefix into a second server
    val sourceForm = Json.obj("name" -> "flight times upstream", "url" -> s"$publicUrl/mcp", "transport" -> "http", "headers" -> Json.obj("Otoroshi-Client-Id" -> clientId, "Otoroshi-Client-Secret" -> secret))
    val probe = expect(mcpStudio("POST", s"/workspaces/$wsId/sources/_probe", sourceForm), 200)
    assertEquals(probe.select("ok").as[Boolean], true, probe.toString)
    assertEquals(probe.select("tools").as[Seq[JsObject]].map(_.select("name").asString), Seq("get_flight_times"))
    val source = expect(mcpStudio("POST", s"/workspaces/$wsId/sources", sourceForm), 201)
    val rid = source.select("id").asString
    assertEquals(aiEntity("mcp-connectors", rid).get.select("audit_events").as[Boolean], true)
    val badProbe = expect(mcpStudio("POST", s"/workspaces/$wsId/sources/_probe", Json.obj("name" -> "x", "url" -> s"http://localhost:$apiPort/nothing", "transport" -> "http")), 200)
    assertEquals(badProbe.select("ok").as[Boolean], false)

    val aggregate = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Travel", "sources" -> Json.arr(Json.obj("id" -> rid, "prefix" -> "up__")))), 201)
    val aid = aggregate.select("id").asString
    assertEquals(aggregate.select("sources").as[Seq[JsObject]].map(_.select("prefix").asString), Seq("up__"))
    val aggregatePreview = expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$aid/_preview", Json.obj()), 200)
    assertEquals(aggregatePreview.select("tools").as[Seq[JsObject]].map(_.select("name").asString), Seq("up__get_flight_times"))
    val aggregateCall = expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$aid/_rpc", Json.obj("method" -> "tools/call", "params" -> Json.obj("name" -> "up__get_flight_times", "arguments" -> Json.obj()))), 200)
    assert(aggregateCall.toString.contains("13h"), aggregateCall.toString)
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId/sources/$rid"), 200).select("used_by").as[Seq[String]], Seq(aid))

    // a source deleted leaves the servers using it, a server deleted leaves no route and no key on it
    expect(mcpStudio("DELETE", s"/workspaces/$wsId/sources/$rid"), 204)
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId/servers/$aid"), 200).select("sources").as[Seq[JsObject]], Seq.empty[JsObject])
    expect(mcpStudio("DELETE", s"/workspaces/$wsId/servers/$sid"), 204)
    assert(entity("proxy.otoroshi.io", "routes", routeId).isEmpty)
    assert(aiEntity("mcp-virtual-servers", sid).isEmpty)
    assertEquals(entity("apim.otoroshi.io", "apikeys", clientId).get.select("authorizations").as[Seq[JsObject]], Seq.empty[JsObject])

    // the workspace takes everything with it
    val aggregateRoute = aggregate.select("route_id").asString
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
    assert(entity("proxy.otoroshi.io", "routes", aggregateRoute).isEmpty)
    assert(aiEntity("mcp-virtual-servers", aid).isEmpty)
    assert(aiEntity("tool-functions", functionId).isEmpty)
    assert(entity("apim.otoroshi.io", "apikeys", clientId).isEmpty)
  }
  test("functions are written as forms, tested before they are saved, and a route of the gateway is one of them") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Functions")), 201).select("id").asString
    val form = Json.obj(
      "name" -> "get_flight_times",
      "description" -> "the flight times",
      "kind" -> "http",
      "parameters" -> Json.obj("departure" -> Json.obj("type" -> "string")),
      "http" -> Json.obj("method" -> "GET", "url" -> s"http://localhost:$apiPort/flight"),
    )
    // a draft is tested as it would run
    val draft = expect(mcpStudio("POST", s"/workspaces/$wsId/functions/_test", Json.obj("function" -> form, "arguments" -> Json.obj("departure" -> "LAX"))), 200)
    assertEquals(draft.select("status").as[Int], 200)
    assertEquals(draft.select("is_error").as[Boolean], false)
    assertEquals(draft.select("structured").select("duration").asString, "13h")
    val fn = expect(mcpStudio("POST", s"/workspaces/$wsId/functions", form), 201)
    val fid = fn.select("id").asString
    assertEquals(fn.select("kind").asString, "http")
    assertEquals(fn.select("required").as[Seq[String]], Seq("departure"))
    val stored = aiEntity("tool-functions", fid).get
    assertEquals(stored.select("backend").select("kind").asString, "Http")
    assertEquals(stored.select("metadata").select("mcp_studio_workspace").asString, wsId)
    expect(mcpStudio("POST", s"/workspaces/$wsId/functions", form ++ Json.obj("name" -> "not a tool name")), 400)
    expect(mcpStudio("POST", s"/workspaces/$wsId/functions", form ++ Json.obj("http" -> Json.obj("method" -> "GET"))), 400)
    expect(mcpStudio("POST", s"/workspaces/$wsId/functions", form ++ Json.obj("required" -> Json.arr("arrival"))), 400)

    // a route of the gateway, called through the gateway
    val gate = client.call("POST", s"http://otoroshi-api.oto.tools:$port/apis/proxy.otoroshi.io/v1/routes", Map("Authorization" -> s"Basic $basic"), Some(Json.obj(
      "id" -> "route_mcp_studio_test_gates", "name" -> "gates api", "enabled" -> true,
      "frontend" -> Json.obj("domains" -> Json.arr("gates-api.oto.tools/api")),
      "backend" -> Json.obj("targets" -> Json.arr(Json.obj("hostname" -> "request.otoroshi.io", "port" -> 443, "tls" -> true))),
      "plugins" -> Json.arr(Json.obj("enabled" -> true, "plugin" -> "cp:otoroshi.next.plugins.StaticResponse", "config" -> Json.obj(
        "status" -> 200, "headers" -> Json.obj("Content-Type" -> "application/json"), "body" -> """{"gate":"B12"}""",
      ))),
    ))).awaitf(30.seconds)
    assert(gate.status == 200 || gate.status == 201, gate.body)
    eventually("the gates route") { client.call("GET", s"http://gates-api.oto.tools:$port/api/gates/x", Map.empty, None).awaitf(30.seconds).status == 200 }
    assert(expect(mcpStudio("GET", s"/workspaces/$wsId/functions/_routes"), 200).as[Seq[JsObject]].exists(_.select("id").asString == "route_mcp_studio_test_gates"))
    // the workflows a function can run, to pick one
    val wfUrl = s"http://otoroshi-api.oto.tools:$port/apis/plugins.otoroshi.io/v1/workflows"
    val wfTemplate = client.call("GET", s"$wfUrl/_template", Map("Authorization" -> s"Basic $basic"), None).awaitf(30.seconds).json.as[JsObject]
    val wf = client.call("POST", wfUrl, Map("Authorization" -> s"Basic $basic"), Some(wfTemplate ++ Json.obj("id" -> "workflow_mcp_studio_test", "name" -> "Gate of a flight"))).awaitf(30.seconds)
    assert(wf.status == 200 || wf.status == 201, wf.body)
    assert(expect(mcpStudio("GET", s"/workspaces/$wsId/functions/_workflows"), 200).as[Seq[JsObject]].exists(w => w.select("id").asString == "workflow_mcp_studio_test" && w.select("name").asString == "Gate of a flight"))
    client.call("DELETE", s"$wfUrl/workflow_mcp_studio_test", Map("Authorization" -> s"Basic $basic"), None).awaitf(30.seconds)
    val routeFn = expect(mcpStudio("POST", s"/workspaces/$wsId/functions", Json.obj(
      "name" -> "get_gate", "kind" -> "route", "parameters" -> Json.obj("flight" -> Json.obj("type" -> "string")),
      "route" -> Json.obj("route_id" -> "route_mcp_studio_test_gates", "path" -> "/gates/${flight}", "method" -> "GET"),
    )), 201)
    val called = expect(mcpStudio("POST", s"/workspaces/$wsId/functions/_test", Json.obj("id" -> routeFn.select("id").asString, "arguments" -> Json.obj("flight" -> "AF123"))), 200)
    assertEquals(called.select("status").as[Int], 200, called.toString)
    assertEquals(called.select("structured").select("gate").asString, "B12")

    // a server serves both, a deleted function leaves it
    val server = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Airport", "functions" -> Json.arr(fid, routeFn.select("id").asString))), 201)
    val sid = server.select("id").asString
    assertEquals(expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$sid/_preview", Json.obj()), 200).select("tools").as[Seq[JsObject]].map(_.select("name").asString).sorted, Seq("get_flight_times", "get_gate"))
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId/functions/$fid"), 200).select("used_by").as[Seq[String]], Seq(sid))
    expect(mcpStudio("DELETE", s"/workspaces/$wsId/functions/$fid"), 204)
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId/servers/$sid"), 200).select("functions").as[Seq[String]], Seq(routeFn.select("id").asString))
    client.call("DELETE", s"http://otoroshi-api.oto.tools:$port/apis/proxy.otoroshi.io/v1/routes/route_mcp_studio_test_gates", Map("Authorization" -> s"Basic $basic"), None).awaitf(30.seconds)
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
  }

  test("an identity provider made from its issuer protects a server with OAuth2, the MCP way") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Secured")), 201).select("id").asString
    val issuer = s"http://localhost:$issuerPort/realms/demo"
    val discovery = expect(mcpStudio("POST", s"/workspaces/$wsId/identity-providers/_discover", Json.obj("issuer" -> issuer)), 200)
    assertEquals(discovery.select("dynamic_registration").as[Boolean], true)
    assertEquals(discovery.select("pkce").as[Boolean], true)
    // the same answer whatever went wrong
    val nothing = expect(mcpStudio("POST", s"/workspaces/$wsId/identity-providers/_discover", Json.obj("issuer" -> s"http://localhost:$issuerPort/nope")), 400)
    val closed = expect(mcpStudio("POST", s"/workspaces/$wsId/identity-providers/_discover", Json.obj("issuer" -> "http://localhost:1/nope")), 400)
    assertEquals(closed.toString.replace("localhost:1/", s"localhost:$issuerPort/"), nothing.toString)
    val reader = adminApikey("mcp-discovery-reader", Json.arr(Json.obj("tenant" -> "default:r", "teams" -> Json.arr(s"team_mcp_studio_$wsId:r"))))
    eventually("the key of the reader") { mcpStudioAs(reader, "GET", s"/workspaces/$wsId/identity-providers").status == 200 }
    expect(mcpStudioAs(reader, "POST", s"/workspaces/$wsId/identity-providers/_discover", Json.obj("issuer" -> issuer)), 403)
    // or from the url of its configuration, as the identity provider gives it
    val byUrl = expect(mcpStudio("POST", s"/workspaces/$wsId/identity-providers/_discover", Json.obj("issuer" -> s"$issuer/.well-known/openid-configuration")), 200)
    assertEquals(byUrl.select("issuer").asString, issuer)
    assertEquals(byUrl.select("discovery_url").asString, s"$issuer/.well-known/openid-configuration")

    val provider = expect(mcpStudio("POST", s"/workspaces/$wsId/identity-providers", Json.obj("name" -> "Keycloak", "issuer" -> issuer, "client_id" -> "mcp-gateway", "client_secret" -> "s3cret", "scopes" -> Json.arr("openid", "tickets:read"))), 201)
    val pid = provider.select("id").asString
    assertEquals(provider.select("issuer").asString, issuer)
    val module = entity("security.otoroshi.io", "auth-modules", pid).get
    assertEquals(module.select("type").asString, "oauth2")
    assertEquals(module.select("oidConfig").asString, s"$issuer/.well-known/openid-configuration")
    assertEquals(module.select("jwtVerifier").select("url").asString, s"$issuer/protocol/openid-connect/certs")
    assertEquals(module.select("introspectionUrl").asString, s"$issuer/protocol/openid-connect/token/introspect")
    assertEquals(module.select("scope").asString, "openid tickets:read")
    assertEquals(module.select("metadata").select("mcp_studio_workspace").asString, wsId)
    assert(expect(mcpStudio("GET", s"/workspaces/$wsId/identity-providers"), 200).as[Seq[JsObject]].exists(_.select("id").asString == pid))

    expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Tickets", "auth" -> Json.obj("mode" -> "oauth"))), 400)
    expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Tickets", "auth" -> Json.obj("mode" -> "oauth", "identity_provider" -> "auth_mod_nope"))), 400)
    val server = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Tickets", "auth" -> Json.obj("mode" -> "oauth", "identity_provider" -> pid))), 201)
    val sid = server.select("id").asString
    assertEquals(server.select("auth").select("mode").asString, "oauth")
    assertEquals(server.select("auth").select("validate_audience").as[Boolean], true)
    // opaque tokens: their audience needs the introspection
    val opaque = Json.obj("mode" -> "oauth", "identity_provider" -> pid, "opaque_token" -> true)
    expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Opaque", "auth" -> (opaque ++ Json.obj("validate_audience" -> true)))), 400)
    val userinfo = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Opaque", "auth" -> opaque)), 201)
    assertEquals(userinfo.select("auth").select("validate_audience").as[Boolean], false)
    val introspection = expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/${userinfo.select("id").asString}", Json.obj("auth" -> Json.obj("use_introspection" -> true, "validate_audience" -> true))), 200)
    assertEquals(introspection.select("auth").select("validate_audience").as[Boolean], true)
    val route = entity("proxy.otoroshi.io", "routes", server.select("route_id").asString).get
    assertEquals(route.select("plugins").as[Seq[JsObject]].map(_.select("plugin").asString.split("\\.").last),
      Seq("IpAddressAllowedList", "IpAddressBlockList", "McpRespEndpoint", "McpProtectedResourceMetadata", "StaticResponse"))
    val config = aiEntity("mcp-virtual-servers", sid).get.select("config")
    assertEquals(config.select("enforce_oauth").as[Boolean], true)
    assertEquals(config.select("auth_module_ref").asString, pid)
    assert(config.select("auth_prm_url").asString.endsWith("/.well-known/oauth-protected-resource"))
    eventually("the route of the OAuth2 server") {
      client.call("POST", s"http://tickets.oto.tools:$port/mcp", Map.empty, Some(Json.obj("jsonrpc" -> "2.0", "id" -> 0, "method" -> "tools/list"))).awaitf(30.seconds).status == 401
    }

    // a client without a token is told where to find the authorization server, which the metadata document names
    val unauthorized = client.call("POST", s"http://tickets.oto.tools:$port/mcp", Map.empty, Some(Json.obj("jsonrpc" -> "2.0", "id" -> 1, "method" -> "tools/list"))).awaitf(30.seconds)
    assertEquals(unauthorized.status, 401, unauthorized.body)
    assert(unauthorized.header("WWW-Authenticate").exists(_.contains("resource_metadata=")), unauthorized.headers.toString)
    val prm = client.call("GET", s"http://tickets.oto.tools:$port/.well-known/oauth-protected-resource", Map.empty, None).awaitf(30.seconds)
    assertEquals(prm.status, 200, prm.body)
    assertEquals((prm.json \ "authorization_servers").as[Seq[String]], Seq(issuer))
    assert((prm.json \ "resource").as[String].endsWith("tickets.oto.tools/mcp") || (prm.json \ "resource").as[String].contains("tickets.oto.tools:"), prm.body)
    assertEquals(client.call("GET", s"http://tickets.oto.tools:$port/elsewhere", Map.empty, None).awaitf(30.seconds).status, 404)

    // hybrid: some tools open to everyone, the others for the signed in users
    def fn(name: String) = expect(mcpStudio("POST", s"/workspaces/$wsId/functions", Json.obj("name" -> name, "kind" -> "http", "http" -> Json.obj("method" -> "GET", "url" -> s"http://localhost:$apiPort/flight"))), 201).select("id").asString
    val open = fn("get_open_times")
    val secret = fn("get_my_tickets")
    val hybrid = expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("functions" -> Json.arr(open, secret), "auth" -> Json.obj("public_tools" -> Json.arr("get_open_times")))), 200)
    assertEquals(hybrid.select("auth").select("public_tools").as[Seq[String]], Seq("get_open_times"))
    def anonymous(id: Int, method: String, params: JsObject = Json.obj()) =
      client.call("POST", s"http://tickets.oto.tools:$port/mcp", Map.empty, Some(Json.obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method, "params" -> params))).awaitf(30.seconds)
    eventually("the hybrid server") { anonymous(2, "tools/list").status == 200 }
    assertEquals((anonymous(3, "tools/list").json \ "result" \ "tools").as[Seq[JsObject]].map(_.select("name").asString), Seq("get_open_times"))
    assertEquals((anonymous(4, "tools/call", Json.obj("name" -> "get_open_times", "arguments" -> Json.obj())).json \ "result" \ "structuredContent" \ "duration").as[String], "13h")
    assertEquals((anonymous(5, "tools/call", Json.obj("name" -> "get_my_tickets", "arguments" -> Json.obj())).json \ "error" \ "code").as[Int], -32602)
    // a token that does not check out is refused, as on any OAuth2 server
    assertEquals(client.call("POST", s"http://tickets.oto.tools:$port/mcp", Map("Authorization" -> "Bearer nope"), Some(Json.obj("jsonrpc" -> "2.0", "id" -> 6, "method" -> "tools/list"))).awaitf(30.seconds).status, 401)
    // for ChatGPT, every tool is listed with how it is reached, and the closed one asks the user to sign in
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("chatgpt_compat" -> true)), 200)
    eventually("the ChatGPT compatibility") { (anonymous(7, "tools/list").json \ "result" \ "tools").asOpt[Seq[JsObject]].exists(_.size == 2) }
    val listed = (anonymous(8, "tools/list").json \ "result" \ "tools").as[Seq[JsObject]]
    assertEquals(listed.find(_.select("name").asString == "get_open_times").get.select("securitySchemes").as[Seq[JsObject]].map(_.select("type").asString), Seq("noauth", "oauth2"))
    assertEquals(listed.find(_.select("name").asString == "get_my_tickets").get.select("securitySchemes").as[Seq[JsObject]].map(_.select("type").asString), Seq("oauth2"))
    val challenged = anonymous(9, "tools/call", Json.obj("name" -> "get_my_tickets", "arguments" -> Json.obj())).json
    assertEquals((challenged \ "result" \ "isError").as[Boolean], true, challenged.toString)
    val challenge = (challenged \ "result" \ "_meta" \ "mcp/www_authenticate" \ 0).as[String]
    assert(challenge.startsWith("Bearer resource_metadata="), challenge)
    assert(!challenge.contains("insufficient_scope"), challenge)
    val readiness = expect(mcpStudio("GET", s"/workspaces/$wsId/servers/$sid/_readiness"), 200)
    assertEquals(readiness.select("submission").select("auth_type").asString, "mixed")
    assertEquals(readiness.select("checks").as[Seq[JsObject]].find(_.select("id").asString == "pkce").map(_.select("status").asString), Some("ok"))

    // an identity provider protecting a server stays, then goes with the workspace
    expect(mcpStudio("DELETE", s"/workspaces/$wsId/identity-providers/$pid"), 409)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("auth" -> Json.obj("mode" -> "apikey"))), 200)
    assertEquals(entity("proxy.otoroshi.io", "routes", server.select("route_id").asString).get.select("plugins").as[Seq[JsObject]].map(_.select("plugin").asString.split("\\.").last),
      Seq("IpAddressAllowedList", "IpAddressBlockList", "MandatoryConsumerPreset", "McpRespEndpoint", "StaticResponse"))
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
    assert(entity("security.otoroshi.io", "auth-modules", pid).isEmpty)
  }
  test("alerts watch the servers of a workspace, are posted to its channels, and its sources are probed") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Watched")), 201).select("id").asString
    val kinds = expect(mcpStudio("GET", s"/workspaces/$wsId/alerts/_kinds"), 200).as[Seq[JsObject]].map(_.select("id").asString)
    assert(Seq("failure_rate", "latency_p95", "probe_failures", "zero_trust_blocked").forall(kinds.contains), kinds.toString)

    val alert = expect(mcpStudio("POST", s"/workspaces/$wsId/alerts", Json.obj("kind" -> "failure_rate", "threshold" -> 0.05, "window_minutes" -> 10, "severity" -> "critical")), 201)
    val aid = alert.select("id").asString
    def condition() = aiEntityOf("analytics.otoroshi.io", "user-alerts", aid).get.select("conditions").as[Seq[JsObject]].head
    assertEquals(condition().select("query").asString, "cloudapim_mcp_error_rate")
    assertEquals(condition().select("params").select("route_ids").as[Seq[String]], Seq.empty[String])
    assertEquals(aiEntityOf("analytics.otoroshi.io", "user-alerts", aid).get.select("windowSeconds").as[Long], 600L)
    expect(mcpStudio("POST", s"/workspaces/$wsId/alerts", Json.obj("kind" -> "zero_trust_blocked", "threshold" -> 0)), 400)
    expect(mcpStudio("POST", s"/workspaces/$wsId/alerts", Json.obj("kind" -> "nope")), 400)

    // a server added: the alert watches its route
    val server = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Watched server")), 201)
    assertEquals(condition().select("params").select("route_ids").as[Seq[String]], Seq(server.select("route_id").asString))
    val probeAlert = expect(mcpStudio("POST", s"/workspaces/$wsId/alerts", Json.obj("kind" -> "probe_failures", "threshold" -> 0)), 201)
    assertEquals(aiEntityOf("analytics.otoroshi.io", "user-alerts", probeAlert.select("id").asString).get.select("conditions").as[Seq[JsObject]].head.select("params").select("workspace").asString, wsId)

    // a channel: its url masked, kept as it is when it comes back masked, and a data exporter posting the alerts
    val channels = expect(mcpStudio("PUT", s"/workspaces/$wsId/alert-channels", Json.obj("channels" -> Json.arr(Json.obj("name" -> "ops", "format" -> "slack", "url" -> s"http://localhost:$apiPort/hook")))), 200).as[Seq[JsObject]]
    val cid = channels.head.select("id").asString
    assertEquals(channels.head.select("url").asString, "__ai_studio_secret__")
    assertEquals(channels.head.select("url_hint").asString, "http://localhost/…")
    val exporter = entity("events.otoroshi.io", "data-exporters", s"data-exporter_mcps_$wsId").get
    assertEquals(exporter.select("type").asString, "custom")
    assertEquals(exporter.select("config").select("config").select("team").asString, s"team_mcp_studio_$wsId")
    expect(mcpStudio("PUT", s"/workspaces/$wsId/alert-channels", Json.obj("channels" -> Json.arr(Json.obj("id" -> cid, "name" -> "ops", "format" -> "slack", "url" -> "__ai_studio_secret__")))), 200)
    // the workspace has its channels without their urls
    def stored() = aiEntity("mcp-studio-workspaces", wsId).get.select("settings").select("alert_channels").as[Seq[JsObject]]
    assertEquals(stored().map(_.select("name").asString), Seq("ops"))
    assertEquals(stored().flatMap(_.select("url").asOptString), Seq.empty[String])
    assertEquals(expect(mcpStudio("POST", s"/workspaces/$wsId/alert-channels/$cid/_test"), 200).select("ok").as[Boolean], true)
    // a url written in the workspace is still the one of its channel, until the channels are saved again
    val workspaceEntity = aiEntity("mcp-studio-workspaces", wsId).get.as[JsObject]
    client.forLlmEntity("mcp-studio-workspaces").call("PUT", Some(wsId), Some(workspaceEntity.deepMerge(Json.obj("settings" -> Json.obj("alert_channels" -> stored().map(_ ++ Json.obj("url" -> s"http://127.0.0.1:$apiPort/hook"))))))).awaitf(30.seconds)
    val written = expect(mcpStudio("GET", s"/workspaces/$wsId/alert-channels"), 200).as[Seq[JsObject]].head
    assertEquals((written.select("url").asString, written.select("url_hint").asString), ("__ai_studio_secret__", "http://127.0.0.1/…"))
    assertEquals(expect(mcpStudio("POST", s"/workspaces/$wsId/alert-channels/$cid/_test"), 200).select("ok").as[Boolean], true)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/alert-channels", Json.obj("channels" -> Json.arr(written))), 200)
    assertEquals(stored().flatMap(_.select("url").asOptString), Seq.empty[String])
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId/alert-channels"), 200).as[Seq[JsObject]].head.select("url_hint").asString, "http://127.0.0.1/…")
    assertEquals(expect(mcpStudio("POST", s"/workspaces/$wsId/alert-channels/$cid/_test"), 200).select("ok").as[Boolean], true)
    // or a reference to a vault, alone
    val referenced = Json.obj("id" -> cid, "name" -> "ops", "format" -> "slack", "url" -> "${vault://local/hooks/ops}")
    assertEquals(expect(mcpStudio("PUT", s"/workspaces/$wsId/alert-channels", Json.obj("channels" -> Json.arr(referenced))), 200).as[Seq[JsObject]].head.select("url_hint").asString, "${vault://local/hooks/ops}")
    assertEquals(expect(mcpStudio("POST", s"/workspaces/$wsId/alert-channels/$cid/_test"), 200).select("ok").as[Boolean], false)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/alert-channels", Json.obj("channels" -> Json.arr(referenced ++ Json.obj("url" -> "x${vault://local/hooks/ops}")))), 400)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/alert-channels", Json.obj("channels" -> Json.arr(Json.obj("name" -> "x", "format" -> "slack", "url" -> "file:///etc/passwd")))), 400)
    // the view of the workspace never shows them, and its settings never replace them
    assert(expect(mcpStudio("GET", s"/workspaces/$wsId"), 200).select("settings").select("alert_channels").asOpt[JsValue].isEmpty)
    expect(mcpStudio("PATCH", s"/workspaces/$wsId", Json.obj("settings" -> Json.obj("chat_provider" -> "p1", "alert_channels" -> Json.arr()))), 200)
    val settings = aiEntity("mcp-studio-workspaces", wsId).get.select("settings")
    assertEquals(settings.select("alert_channels").as[Seq[JsObject]].size, 1)
    assertEquals(settings.select("chat_provider").asString, "p1")
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId/alerts/_history"), 200).as[Seq[JsObject]], Seq.empty[JsObject])

    // a probe of a source, now
    val source = expect(mcpStudio("POST", s"/workspaces/$wsId/sources", Json.obj("name" -> "nowhere", "url" -> s"http://localhost:$apiPort/nothing", "transport" -> "http")), 201)
    val probed = expect(mcpStudio("POST", s"/workspaces/$wsId/probes/_run"), 200).as[Seq[JsObject]]
    assertEquals(probed.map(p => (p.select("target_id").asString, p.select("ok").as[Boolean])), Seq((source.select("id").asString, false)))

    // a server gone takes its own alerts with it, the workspace everything
    val serverAlert = expect(mcpStudio("POST", s"/workspaces/$wsId/alerts", Json.obj("kind" -> "zero_trust_blocked", "threshold" -> 0, "server" -> server.select("id").asString)), 201).select("id").asString
    expect(mcpStudio("DELETE", s"/workspaces/$wsId/servers/${server.select("id").asString}"), 204)
    assert(aiEntityOf("analytics.otoroshi.io", "user-alerts", serverAlert).isEmpty)
    assertEquals(condition().select("params").select("route_ids").as[Seq[String]], Seq.empty[String])
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
    assert(aiEntityOf("analytics.otoroshi.io", "user-alerts", aid).isEmpty)
    assert(entity("events.otoroshi.io", "data-exporters", s"data-exporter_mcps_$wsId").isEmpty)
  }

  test("an app is served by the servers of its workspace, in the tools bound to it") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Weather")), 201).select("id").asString
    val fid = expect(mcpStudio("POST", s"/workspaces/$wsId/functions", Json.obj(
      "name" -> "get_forecast", "kind" -> "http", "parameters" -> Json.obj("city" -> Json.obj("type" -> "string")),
      "http" -> Json.obj("method" -> "GET", "url" -> s"http://localhost:$apiPort/flight"),
    )), 201).select("id").asString
    val sid = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Weather", "functions" -> Json.arr(fid))), 201).select("id").asString
    def rpc(method: String, params: JsObject = Json.obj()): JsValue =
      expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$sid/_rpc", Json.obj("method" -> method, "params" -> params)), 200)

    // a server without app answers as before
    assert(aiEntity("mcp-virtual-servers", sid).get.select("config").select("app_bindings").asOpt[JsValue].isEmpty)
    assert((rpc("initialize") \ "result" \ "capabilities" \ "extensions").asOpt[JsValue].isEmpty)
    assertEquals((rpc("tools/list") \ "result" \ "tools" \ 0 \ "_meta").asOpt[JsValue], None)

    // an app, its stylesheet and its scripts put inline, the bridge of the studio with them
    val files = Json.obj(
      "index.html" -> """<!doctype html><html><head><link rel="stylesheet" href="style.css"><script src="mcp-app-bridge.js"></script></head><body><div id="out"></div><script src="app.js"></script><script src="https://cdn.example.com/lib.js"></script></body></html>""",
      "style.css" -> "body { color: teal; }",
      "app.js" -> "mcpApp.onToolResult(r => { document.getElementById('out').textContent = mcpApp.text(r); });",
    )
    val form = Json.obj("name" -> "Forecast", "files" -> files, "csp" -> Json.obj("connect_domains" -> Json.arr("https://api.weather.example")), "prefers_border" -> true)
    val app = expect(mcpStudio("POST", s"/workspaces/$wsId/apps", form ++ Json.obj("bindings" -> Json.arr(Json.obj("server" -> sid, "tools" -> Json.arr("get_forecast"))))), 201)
    val aid = app.select("id").asString
    val uri = app.select("uri").asString
    assertEquals(uri, "ui://weather/forecast")
    assertEquals(app.select("bindings").as[Seq[JsObject]].map(b => (b.select("server").asString, b.select("tools").as[Seq[String]])), Seq((sid, Seq("get_forecast"))))
    assertEquals(app.select("file_names").as[Seq[String]], Seq("app.js", "index.html", "style.css"))
    assertEquals(aiEntity("mcp-apps", aid).get.select("metadata").select("mcp_studio_workspace").asString, wsId)
    expect(mcpStudio("POST", s"/workspaces/$wsId/apps", form ++ Json.obj("name" -> "Other", "uri" -> uri)), 409)
    expect(mcpStudio("POST", s"/workspaces/$wsId/apps", form ++ Json.obj("name" -> "Bad", "files" -> Json.obj("../index.html" -> "x"))), 400)
    expect(mcpStudio("POST", s"/workspaces/$wsId/apps", form ++ Json.obj("name" -> "Bad", "csp" -> Json.obj("connect_domains" -> Json.arr("https://x.example; script-src *")))), 400)
    expect(mcpStudio("POST", s"/workspaces/$wsId/apps", form ++ Json.obj("name" -> "Bad", "entry" -> "main.html")), 400)
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId/servers/$sid"), 200).select("app_bindings").as[Seq[JsObject]].map(_.select("app_ref").asString), Seq(aid))

    // what a host gets from the server: the tool points at the app, the app is a resource, the extension is announced
    val tool = (rpc("tools/list") \ "result" \ "tools" \ 0).as[JsObject]
    assertEquals((tool \ "_meta" \ "ui" \ "resourceUri").as[String], uri)
    val preview = expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$sid/_preview", Json.obj()), 200)
    assertEquals(preview.select("resources").as[Seq[JsObject]].map(r => (r.select("uri").asString, r.select("mimeType").asString)), Seq((uri, "text/html;profile=mcp-app")))
    val init = rpc("initialize")
    assert((init \ "result" \ "capabilities" \ "extensions" \ "io.modelcontextprotocol/ui").asOpt[JsObject].isDefined, init.toString)
    assert((init \ "result" \ "capabilities" \ "resources").asOpt[JsObject].isDefined, init.toString)
    val contents = (rpc("resources/read", Json.obj("uri" -> uri)) \ "result" \ "contents" \ 0).as[JsObject]
    assertEquals(contents.select("mimeType").asString, "text/html;profile=mcp-app")
    assertEquals((contents \ "_meta" \ "ui" \ "csp" \ "connectDomains").as[Seq[String]], Seq("https://api.weather.example"))
    assertEquals((contents \ "_meta" \ "ui" \ "prefersBorder").as[Boolean], true)
    val html = contents.select("text").asString
    assert(html.contains("<style>\nbody { color: teal; }\n</style>"), html)
    assert(html.contains("window.mcpApp"), html)
    assert(html.contains("document.getElementById('out')"), html)
    assert(!html.contains("src=\"app.js\""), html)
    assert(html.contains("src=\"https://cdn.example.com/lib.js\""), html)
    // a draft of the editor renders the same way
    val draft = expect(mcpStudio("POST", s"/workspaces/$wsId/apps/_render", Json.obj("app" -> Json.obj("files" -> files))), 200)
    assertEquals(draft.select("html").asString, html)

    // the binding is a part of the server too: an app of another workspace can not be bound
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("app_bindings" -> Json.arr(Json.obj("app_ref" -> "mcp-app_elsewhere", "tools" -> Json.arr("get_forecast"))))), 400)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("app_bindings" -> Json.arr(Json.obj("app_ref" -> aid, "tools" -> Json.arr()))) ), 200)
    assert((rpc("tools/list") \ "result" \ "tools" \ 0 \ "_meta").asOpt[JsValue].isEmpty)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/apps/$aid", Json.obj("bindings" -> Json.arr(Json.obj("server" -> sid, "tools" -> Json.arr("get_forecast"))))), 200)
    assertEquals((rpc("tools/list") \ "result" \ "tools" \ 0 \ "_meta" \ "ui" \ "resourceUri").as[String], uri)

    // a deleted app leaves the servers as they were before it
    expect(mcpStudio("DELETE", s"/workspaces/$wsId/apps/$aid"), 204)
    assert(aiEntity("mcp-apps", aid).isEmpty)
    assert(aiEntity("mcp-virtual-servers", sid).get.select("config").select("app_bindings").asOpt[JsValue].isEmpty)
    assert((rpc("initialize") \ "result" \ "capabilities" \ "extensions").asOpt[JsValue].isEmpty)
    val second = expect(mcpStudio("POST", s"/workspaces/$wsId/apps", Json.obj("name" -> "Empty")), 201)
    assert(second.select("uri").asString == "ui://weather/empty")
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
    assert(aiEntity("mcp-apps", second.select("id").asString).isEmpty)
  }

  test("the test chat streams the answer of a model given the tools of a server, on behalf of a user") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Chatty")), 201).select("id").asString
    val providerId = s"provider_${java.util.UUID.randomUUID()}"
    // a provider that does not let its callers override its config: the tools of the chat still reach the model
    val created = client.call("POST", s"http://otoroshi-api.oto.tools:$port/apis/ai-gateway.extensions.cloud-apim.com/v1/providers", Map("Authorization" -> s"Basic $basic"), Some(Json.obj(
      "id" -> providerId, "name" -> "chat model", "provider" -> "openai",
      "connection" -> Json.obj("base_url" -> s"http://localhost:$apiPort/v1", "token" -> "sk-test", "timeout" -> 10000),
      "options" -> Json.obj("model" -> "a-model", "temperature" -> 0.3, "allow_config_override" -> false),
    ))).awaitf(30.seconds)
    assert(created.status == 200 || created.status == 201, created.body)
    eventually("the provider") { otoroshi.env.adminExtensions.extension[otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension].get.states.provider(providerId).isDefined }
    val request = Json.obj(
      "provider" -> providerId,
      "messages" -> Json.arr(Json.obj("role" -> "system", "content" -> "you test a server"), Json.obj("role" -> "user", "content" -> "the weather in Paris?")),
      "tools" -> Json.arr(Json.obj("type" -> "function", "function" -> Json.obj("name" -> "get_forecast", "description" -> "the forecast", "parameters" -> Json.obj("type" -> "object", "properties" -> Json.obj("city" -> Json.obj("type" -> "string")))))),
      "tool_choice" -> "auto",
      "temperature" -> 1.9,
    )
    expect(mcpStudio("POST", s"/workspaces/$wsId/chat/completions", request), 400)
    val user = Map("AI-Studio-User-Email" -> "ada@example.com", "AI-Studio-User-Name" -> "Ada")
    assertEquals(mcpStudioAs(basic, "POST", s"/workspaces/$wsId/chat/completions", request ++ Json.obj("provider" -> "provider_nope"), user).status, 404)
    val resp = mcpStudioAs(basic, "POST", s"/workspaces/$wsId/chat/completions", request, user)
    assertEquals(resp.status, 200, resp.body)
    assert(resp.header("Content-Type").exists(_.startsWith("text/event-stream")), resp.headers.toString)
    val chunks = resp.body.split("\n").map(_.trim).filter(l => l.startsWith("data:") && !l.contains("[DONE]")).map(l => Json.parse(l.substring(5).trim))
    val calls = chunks.flatMap(c => (c \ "choices" \ 0 \ "delta" \ "tool_calls").asOpt[Seq[JsObject]].getOrElse(Seq.empty))
    assertEquals(calls.flatMap(c => (c \ "function" \ "name").asOpt[String]).filter(_.nonEmpty).distinct.toSeq, Seq("get_forecast"))
    assertEquals(calls.flatMap(c => (c \ "function" \ "arguments").asOpt[String]).mkString, "{\"city\":\"Paris\"}")
    assert(chunks.exists(c => (c \ "usage" \ "total_tokens").asOpt[Int].contains(15)), resp.body)
    assert(resp.body.trim.endsWith("data: [DONE]"), resp.body)
    // what the model got: the tools of the chat, the options of the provider
    val sent = chatReceived.get()
    assertEquals((sent \ "tools" \ 0 \ "function" \ "name").asOpt[String], Some("get_forecast"), sent.toString)
    assertEquals((sent \ "temperature").asOpt[Double], Some(0.3), sent.toString)
    assertEquals((sent \ "messages").as[Seq[JsObject]].map(_.select("role").asString), Seq("system", "user"))
    // the model the chat picks: kept by a provider that lets its callers override its options, never by the others
    assertEquals(mcpStudioAs(basic, "POST", s"/workspaces/$wsId/chat/completions", request ++ Json.obj("model" -> "another-model"), user).status, 200)
    assertEquals((chatReceived.get() \ "model").asOpt[String], Some("a-model"))
    val openId = s"provider_${java.util.UUID.randomUUID()}"
    val open = client.call("POST", s"http://otoroshi-api.oto.tools:$port/apis/ai-gateway.extensions.cloud-apim.com/v1/providers", Map("Authorization" -> s"Basic $basic"), Some(Json.obj(
      "id" -> openId, "name" -> "open chat model", "provider" -> "openai",
      "connection" -> Json.obj("base_url" -> s"http://localhost:$apiPort/v1", "token" -> "sk-test", "timeout" -> 10000),
      "options" -> Json.obj("model" -> "a-model", "allow_config_override" -> true),
    ))).awaitf(30.seconds)
    assert(open.status == 200 || open.status == 201, open.body)
    eventually("the open provider") { otoroshi.env.adminExtensions.extension[otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension].get.states.provider(openId).isDefined }
    // the models the chat offers: the ones that chat, the own model of the provider first; none to pick on the other
    val listed = expect(mcpStudio("GET", s"/workspaces/$wsId/chat/models/$openId"), 200)
    assertEquals(listed.select("models").as[Seq[String]], Seq("a-model", "another-model"), listed.toString)
    assertEquals(listed.select("default").asOptString, Some("a-model"))
    assertEquals(listed.select("can_choose_model").as[Boolean], true)
    val fixed = expect(mcpStudio("GET", s"/workspaces/$wsId/chat/models/$providerId"), 200)
    assertEquals(fixed.select("models").as[Seq[String]], Seq("a-model"), fixed.toString)
    assertEquals(fixed.select("can_choose_model").as[Boolean], false)
    expect(mcpStudio("GET", s"/workspaces/$wsId/chat/models/provider_nope"), 404)
    assertEquals(mcpStudioAs(basic, "POST", s"/workspaces/$wsId/chat/completions", request ++ Json.obj("provider" -> openId, "model" -> "another-model"), user).status, 200)
    assertEquals((chatReceived.get() \ "model").asOpt[String], Some("another-model"))
    client.call("DELETE", s"http://otoroshi-api.oto.tools:$port/apis/ai-gateway.extensions.cloud-apim.com/v1/providers/$openId", Map("Authorization" -> s"Basic $basic"), None).awaitf(30.seconds)
    // a reader of the workspace can not talk on behalf of anyone
    val reader = adminApikey("mcp-chat-reader", Json.arr(Json.obj("tenant" -> "default:r", "teams" -> Json.arr(s"team_mcp_studio_$wsId:r"))))
    eventually("the reader key") { mcpStudioAs(reader, "GET", "/workspaces").status == 200 }
    val refused = mcpStudioAs(reader, "POST", s"/workspaces/$wsId/chat/completions", request, user)
    assertEquals(refused.status, 403, refused.body)
    client.call("DELETE", s"http://otoroshi-api.oto.tools:$port/apis/ai-gateway.extensions.cloud-apim.com/v1/providers/$providerId", Map("Authorization" -> s"Basic $basic"), None).awaitf(30.seconds)
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
  }

  test("a server gets ready for ChatGPT: public, its domain proved, its tools saying their auth, its clients' hints passed on") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "ChatGPT ready")), 201).select("id").asString
    val source = expect(mcpStudio("POST", s"/workspaces/$wsId/sources", Json.obj("name" -> "upstream", "url" -> s"http://localhost:$apiPort/upstream-mcp", "transport" -> "http")), 201)
    assertEquals(source.select("forward_client_hints").as[Boolean], true)
    val server = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj(
      "name" -> "Forecasts", "auth" -> Json.obj("mode" -> "public"), "sources" -> Json.arr(Json.obj("id" -> source.select("id").asString)),
      "chatgpt_compat" -> true, "openai_challenge" -> "tok-12345678abc",
    )), 201)
    val sid = server.select("id").asString
    assertEquals(server.select("auth").select("mode").asString, "public")
    assertEquals(server.select("chatgpt_compat").as[Boolean], true)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("openai_challenge" -> "not a token!")), 400)
    // no key on the route, the token served as text
    val route = entity("proxy.otoroshi.io", "routes", server.select("route_id").asString).get
    assert(!route.select("plugins").as[Seq[JsObject]].exists(_.select("plugin").asString.endsWith("MandatoryConsumerPreset")), route.toString)
    eventually("the public route") { client.call("GET", "http://forecasts.oto.tools:" + port + "/.well-known/openai-apps-challenge", Map.empty, None).awaitf(30.seconds).status == 200 }
    val publicUrl = s"http://forecasts.oto.tools:$port"
    val token = client.call("GET", s"$publicUrl/.well-known/openai-apps-challenge", Map.empty, None).awaitf(30.seconds)
    assertEquals(token.status, 200, token.body)
    assertEquals(token.body, "tok-12345678abc")
    assert(token.header("Content-Type").exists(_.startsWith("text/plain")), token.headers.toString)
    // the tools say how they are authenticated
    def publicCall(id: Int, method: String, params: JsObject = Json.obj(), headers: Map[String, String] = Map.empty) =
      client.call("POST", s"$publicUrl/mcp", headers, Some(Json.obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method, "params" -> params))).awaitf(30.seconds)
    val tools = publicCall(1, "tools/list")
    assertEquals(tools.status, 200, tools.body)
    val tool = (tools.json \ "result" \ "tools" \ 0).as[JsObject]
    assertEquals(tool.select("name").asString, "echo_hints")
    assertEquals((tool \ "securitySchemes").as[Seq[JsObject]], Seq(Json.obj("type" -> "noauth")))
    assertEquals((tool \ "_meta" \ "securitySchemes").as[Seq[JsObject]], Seq(Json.obj("type" -> "noauth")))
    // what ChatGPT says of a call reaches the server behind, as headers and in the _meta of the call
    val called = publicCall(2, "tools/call", Json.obj("name" -> "echo_hints", "arguments" -> Json.obj(), "_meta" -> Json.obj("openai/subject" -> "v1/user-1", "openai/locale" -> "fr-FR")),
      Map("x-openai-session" -> "v1/conversation-1", "x-request-id" -> "client-req-1"))
    assertEquals(called.status, 200, called.body)
    val hints = upstreamHints.get()
    assertEquals((hints \ "headers" \ "x-openai-subject").asOpt[String], Some("v1/user-1"), hints.toString)
    assertEquals((hints \ "headers" \ "x-openai-session").asOpt[String], Some("v1/conversation-1"), hints.toString)
    assertEquals((hints \ "headers" \ "x-request-id").asOpt[String], Some("client-req-1"), hints.toString)
    assertEquals((hints \ "meta" \ "openai/session").asOpt[String], Some("v1/conversation-1"), hints.toString)
    assertEquals((hints \ "meta" \ "openai/locale").asOpt[String], Some("fr-FR"), hints.toString)
    // the playground answers with the request id of the gateway
    assert(expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$sid/_rpc", Json.obj("method" -> "tools/list")), 200).select("request_id").asOpt[String].exists(_.nonEmpty))

    // what is left before a submission
    val readiness = expect(mcpStudio("GET", s"/workspaces/$wsId/servers/$sid/_readiness"), 200)
    def status(id: String) = readiness.select("checks").as[Seq[JsObject]].find(_.select("id").asString == id).map(_.select("status").asString)
    assertEquals(status("https"), Some("fail"))
    assertEquals(status("auth"), Some("warn"))
    assertEquals(status("domain"), Some("ok"))
    assertEquals(status("security_schemes"), Some("ok"))
    assertEquals(status("meta"), Some("ok"))
    assertEquals(status("annotations"), Some("fail"))
    assertEquals(readiness.select("checks").as[Seq[JsObject]].find(_.select("id").asString == "annotations").get.select("items").as[Seq[String]], Seq("echo_hints"))
    assertEquals(readiness.select("ready").as[Boolean], false)
    assertEquals(readiness.select("submission").select("auth_type").asString, "none")
    assertEquals(readiness.select("submission").select("challenge_url").asString, s"$publicUrl/.well-known/openai-apps-challenge")
    // a server called with keys can not be published, and without the option its tools are listed as before
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("auth" -> Json.obj("mode" -> "apikey"), "chatgpt_compat" -> false)), 200)
    val again = expect(mcpStudio("GET", s"/workspaces/$wsId/servers/$sid/_readiness"), 200)
    assertEquals(again.select("checks").as[Seq[JsObject]].find(_.select("id").asString == "auth").map(_.select("status").asString), Some("fail"))
    assert(aiEntity("mcp-virtual-servers", sid).get.select("config").select("chatgpt_compat").asOpt[JsValue].isEmpty)
    val listed = expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$sid/_rpc", Json.obj("method" -> "tools/list")), 200)
    assert((listed \ "result" \ "tools" \ 0 \ "securitySchemes").asOpt[JsValue].isEmpty, listed.toString)
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
  }

  test("a server answers on the addresses added to it, each one its own protected resource") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Addresses")), 201).select("id").asString
    val fid = expect(mcpStudio("POST", s"/workspaces/$wsId/functions", Json.obj("name" -> "get_flight_times", "kind" -> "http", "http" -> Json.obj("method" -> "GET", "url" -> s"http://localhost:$apiPort/flight"))), 201).select("id").asString
    val server = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Flights main", "auth" -> Json.obj("mode" -> "public"), "functions" -> Json.arr(fid))), 201)
    val sid = server.select("id").asString
    val routeId = server.select("route_id").asString
    assertEquals(server.select("domains").as[Seq[String]], Seq.empty[String])
    assertEquals(server.select("urls").as[Seq[String]], Seq(server.select("url").asString))
    // an address added to the existing server, as people paste it
    val added = expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("domains" -> Json.arr("https://Flights-Alias.oto.tools/mcp"))), 200)
    assertEquals(added.select("domains").as[Seq[String]], Seq("flights-alias.oto.tools"))
    assertEquals(added.select("urls").as[Seq[String]].size, 2)
    assertEquals(entity("proxy.otoroshi.io", "routes", routeId).get.select("frontend").select("domains").as[Seq[String]], Seq("flights-main.oto.tools", "flights-alias.oto.tools"))
    // the routes of the workspace are in its service group, which the gateway dashboards count them together by
    assert(entity("proxy.otoroshi.io", "routes", routeId).get.select("groups").as[Seq[String]].contains(s"group_mcp_studio_$wsId"))
    assertEquals(entity("organize.otoroshi.io", "service-groups", s"group_mcp_studio_$wsId").map(_.select("metadata").select("mcp_studio_workspace").asString), Some(wsId))
    // kept when the server is saved without them
    assertEquals(expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("description" -> "the flights")), 200).select("domains").as[Seq[String]], Seq("flights-alias.oto.tools"))
    def call(host: String, id: Int) = client.call("POST", s"http://$host:$port/mcp", Map.empty, Some(Json.obj("jsonrpc" -> "2.0", "id" -> id, "method" -> "tools/list"))).awaitf(30.seconds)
    eventually("the other address") { call("flights-alias.oto.tools", 1).status == 200 }
    assert(call("flights-alias.oto.tools", 2).body.contains("get_flight_times"))
    assert(call("flights-main.oto.tools", 3).body.contains("get_flight_times"))
    // an address is one server's, a host name is a host name, the main address is not an other one
    val other = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Flights other", "auth" -> Json.obj("mode" -> "public"))), 201).select("id").asString
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$other", Json.obj("domains" -> Json.arr("flights-alias.oto.tools"))), 409)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$other", Json.obj("domains" -> Json.arr("not a host"))), 400)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$other", Json.obj("domains" -> Json.arr("flights-other.oto.tools"))), 400)
    // with OAuth2, each address gives the resource clients get their tokens for
    val issuer = s"http://localhost:$issuerPort/realms/demo"
    val pid = expect(mcpStudio("POST", s"/workspaces/$wsId/identity-providers", Json.obj("name" -> "Keycloak", "issuer" -> issuer)), 201).select("id").asString
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("auth" -> Json.obj("mode" -> "oauth", "identity_provider" -> pid))), 200)
    def prm(host: String) = client.call("GET", s"http://$host:$port/.well-known/oauth-protected-resource", Map.empty, None).awaitf(30.seconds)
    eventually("the protected resource of the other address") { prm("flights-alias.oto.tools").status == 200 }
    assertEquals((prm("flights-alias.oto.tools").json \ "resource").as[String], s"http://flights-alias.oto.tools:$port/mcp")
    assertEquals((prm("flights-main.oto.tools").json \ "resource").as[String], s"http://flights-main.oto.tools:$port/mcp")
    val challenge = call("flights-alias.oto.tools", 4)
    assertEquals(challenge.status, 401)
    assert(challenge.header("WWW-Authenticate").exists(_.contains(s"http://flights-alias.oto.tools:$port/.well-known/oauth-protected-resource")), challenge.headers.toString)
    // removed, the route answers on its main address only
    val removed = expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("domains" -> Json.arr())), 200)
    assertEquals(removed.select("domains").as[Seq[String]], Seq.empty[String])
    assertEquals(entity("proxy.otoroshi.io", "routes", routeId).get.select("frontend").select("domains").as[Seq[String]], Seq("flights-main.oto.tools"))
    assert(aiEntity("mcp-virtual-servers", sid).get.select("config").select("auth_prm_url").asString.startsWith("http://flights-main.oto.tools"))
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
    assert(entity("organize.otoroshi.io", "service-groups", s"group_mcp_studio_$wsId").isEmpty)
  }

  test("a published server: its submission sheet, a candidate on an address of its own, a switch, a roll back, a planned switch") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Releases")), 201).select("id").asString
    val effects = Json.obj("readOnlyHint" -> true, "openWorldHint" -> false, "destructiveHint" -> false)
    val fid = expect(mcpStudio("POST", s"/workspaces/$wsId/functions", Json.obj("name" -> "get_flight_times", "description" -> "the flight times", "kind" -> "http", "annotations" -> effects, "http" -> Json.obj("method" -> "GET", "url" -> s"http://localhost:$apiPort/flight"))), 201).select("id").asString
    val sid = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Store app", "auth" -> Json.obj("mode" -> "public"), "functions" -> Json.arr(fid))), 201).select("id").asString
    val pub = s"/workspaces/$wsId/servers/$sid/publication"

    // the sheet of a server never published: what the server says, and what it lacks
    val first = expect(mcpStudio("GET", pub), 200)
    assertEquals(first.select("id").asOpt[String], None)
    assertEquals(first.select("saved").as[Boolean], false)
    assertEquals(first.select("sheet").select("app").select("display_name").asOpt[String], Some("Store app"))
    assertEquals(first.select("valid").as[Boolean], false)
    assertEquals(first.select("limits").select("subtitle").as[Int], 30)
    assertEquals(first.select("tools").as[Seq[JsObject]].map(_.select("name").asString), Seq("get_flight_times"))
    assert(first.select("tools").select(0).select("suggestions").select("read_only").asOpt[String].isDefined)
    // the limits of OpenAI are said, never refused; a category is one of the directory
    val tooLong = expect(mcpStudio("PUT", pub, Json.obj("app" -> Json.obj("subtitle" -> ("x" * 31)))), 200)
    assert(tooLong.select("issues").as[Seq[JsObject]].exists(i => i.select("field").asString == "app.subtitle" && i.select("message").asString.contains("30")), tooLong.toString)
    expect(mcpStudio("PUT", pub, Json.obj("app" -> Json.obj("category" -> "gardening"))), 400)
    def testCase(i: Int, tools: Seq[String]) = Json.obj("description" -> s"case $i", "user_prompt" -> s"prompt $i", "tools_triggered" -> tools, "expected_output" -> s"answer $i")
    val sheet = Json.obj(
      "app" -> Json.obj("display_name" -> "Flights", "subtitle" -> "Times of your flights", "description" -> "The times of the flights of the day.", "category" -> "travel", "developer_name" -> "Acme"),
      "links" -> Json.obj("website_url" -> "https://acme.example.com", "support_url" -> "https://acme.example.com/support", "privacy_policy_url" -> "https://acme.example.com/privacy", "terms_of_service_url" -> "https://acme.example.com/terms"),
      "review" -> Json.obj("demo_recording_url" -> "https://videos.example.com/flights", "release_notes" -> "first version"),
      "justifications" -> Json.obj("get_flight_times" -> Json.obj("read_only" -> "it reads times", "open_world" -> "only our api", "destructive" -> "it deletes nothing")),
      "test_cases" -> play.api.libs.json.JsArray((1 to 5).map(i => testCase(i, Seq("get_flight_times")))),
      "negative_test_cases" -> play.api.libs.json.JsArray((1 to 3).map(i => testCase(i, Seq.empty))),
    )
    val saved = expect(mcpStudio("PUT", pub, sheet), 200)
    assertEquals(saved.select("valid").as[Boolean], true, saved.select("issues").toString)
    assertEquals(saved.select("role").asOpt[String], Some("live"))
    assertEquals(saved.select("sheet").select("app").select("category").asOpt[String], Some("TRAVEL"))
    // the import file of the OpenAI dashboard
    val exported = expect(mcpStudio("GET", s"$pub/_export"), 200)
    assertEquals(exported.select("schema_version").as[Int], 1)
    assertEquals(exported.select("$schema").asString, "https://developers.openai.com/plugins/schemas/chatgpt-app-submission.v1.json")
    assertEquals(exported.select("app_info").select("subtitle").asString, "Times of your flights")
    assertEquals(exported.select("tools").select("get_flight_times").select("justifications").select("read_only_justification").asString, "it reads times")
    assertEquals(exported.select("tools").select("get_flight_times").select("annotations").select("readOnlyHint").as[Boolean], true)
    assertEquals(exported.select("test_cases").as[Seq[JsObject]].size, 5)
    assertEquals(exported.select("test_cases").select(0).select("tools_triggered").asString, "get_flight_times")
    assertEquals(exported.select("negative_test_cases").as[Seq[JsObject]].size, 3)
    // a prompt naming a tool the server does not serve
    val unknown = expect(mcpStudio("PUT", pub, Json.obj("test_cases" -> play.api.libs.json.JsArray((1 to 5).map(i => testCase(i, Seq("get_flight_times", "book_flight")))))), 200)
    assert(unknown.select("issues").as[Seq[JsObject]].exists(_.select("message").asString.contains("book_flight")), unknown.toString)
    assertEquals(expect(mcpStudio("GET", s"$pub/_export"), 200).select("test_cases").as[Seq[JsObject]].size, 5)

    // a key of the live version reaches the candidate
    val kid = expect(mcpStudio("POST", s"/workspaces/$wsId/apikeys", Json.obj("name" -> "reviewers", "servers" -> Json.arr(sid))), 201).select("client_id").asString
    // the next version: a copy on an address of its own, its code copied
    val candidate = expect(mcpStudio("POST", s"$pub/_candidate", Json.obj()), 201)
    val cid = candidate.select("candidate").select("id").asString
    // seen from the server it was asked from: the live one
    assertEquals(candidate.select("role").asOpt[String], Some("live"))
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId/servers/$cid/publication"), 200).select("role").asOpt[String], Some("candidate"))
    assertEquals(candidate.select("candidate").select("slug").asString, "store-app-review")
    assertEquals(candidate.select("candidate").select("version").as[Int], 2)
    assertEquals(candidate.select("live").select("id").asString, sid)
    val copies = expect(mcpStudio("GET", s"/workspaces/$wsId/functions"), 200).as[Seq[JsObject]]
    assertEquals(copies.map(_.select("name").asString).sorted, Seq("get_flight_times", "get_flight_times"))
    val copy = copies.find(_.select("id").asString != fid).get.select("id").asString
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId/servers/$cid"), 200).select("functions").as[Seq[String]], Seq(copy))
    assert(expect(mcpStudio("GET", s"/workspaces/$wsId/apikeys/$kid"), 200).select("servers").as[Seq[String]].contains(cid))
    expect(mcpStudio("POST", s"$pub/_candidate", Json.obj()), 409)
    // the live version can not go while it has another version
    expect(mcpStudio("DELETE", s"/workspaces/$wsId/servers/$sid"), 409)
    def tools(host: String): Option[Seq[String]] = scala.util.Try {
      val r = client.call("POST", s"http://$host:$port/mcp", Map.empty, Some(Json.obj("jsonrpc" -> "2.0", "id" -> 1, "method" -> "tools/list"))).awaitf(30.seconds)
      if (r.status != 200) None else Some((r.json \ "result" \ "tools").as[Seq[JsObject]].map(_.select("name").asString).sorted)
    }.toOption.flatten
    eventually("the candidate on its address") { tools("store-app-review.oto.tools").isDefined }
    // what changes in the next version: a new tool
    val gates = expect(mcpStudio("POST", s"/workspaces/$wsId/functions", Json.obj("name" -> "get_gates", "description" -> "the gates", "kind" -> "http", "annotations" -> effects, "http" -> Json.obj("method" -> "GET", "url" -> s"http://localhost:$apiPort/flight"))), 201).select("id").asString
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$cid", Json.obj("functions" -> Json.arr(copy, gates))), 200)
    val diff = expect(mcpStudio("GET", s"$pub/_diff"), 200)
    assertEquals(diff.select("added").as[Seq[String]], Seq("get_gates"))
    assertEquals(diff.select("removed").as[Seq[String]], Seq.empty[String])
    eventually("the new tool on the review address") { tools("store-app-review.oto.tools").contains(Seq("get_flight_times", "get_gates")) }
    assertEquals(tools("store-app.oto.tools"), Some(Seq("get_flight_times")))

    // the switch: refused while the candidate has blocking checks (no https here), then forced
    val refused = mcpStudio("POST", s"$pub/_switch", Json.obj("grace_hours" -> 1))
    assertEquals(refused.status, 409, refused.body)
    assert(refused.json.select("checks").as[Seq[JsObject]].exists(_.select("id").asString == "https"), refused.body)
    val switched = expect(mcpStudio("POST", s"$pub/_switch", Json.obj("grace_hours" -> 1, "force" -> true)), 200)
    assertEquals(switched.select("role").asOpt[String], Some("previous"))
    assertEquals(switched.select("live").select("id").asString, cid)
    assertEquals(switched.select("live").select("slug").asString, "store-app")
    assertEquals(switched.select("previous").select("id").asString, sid)
    assertEquals(switched.select("previous").select("slug").asString, "store-app-v1")
    assertEquals(switched.select("candidate").asOpt[JsObject], None)
    assertEquals(switched.select("version").as[Int], 2)
    assertEquals(switched.select("history").select(0).select("kind").asString, "switch")
    assertEquals(switched.select("history").select(0).select("tools").select("added").as[Seq[String]], Seq("get_gates"))
    eventually("the store address on the new version") { tools("store-app.oto.tools").contains(Seq("get_flight_times", "get_gates")) }
    eventually("the old version on its versioned address") { tools("store-app-v1.oto.tools").contains(Seq("get_flight_times")) }
    eventually("no more review address") { tools("store-app-review.oto.tools").isEmpty }
    // the sheet is the publication's, whatever the version
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId/servers/$cid/publication"), 200).select("sheet").select("app").select("display_name").asString, "Flights")

    // the roll back: the old version takes the store address back, the new one is the candidate again
    val rolledBack = expect(mcpStudio("POST", s"$pub/_rollback", Json.obj()), 200)
    assertEquals(rolledBack.select("live").select("id").asString, sid)
    assertEquals(rolledBack.select("candidate").select("id").asString, cid)
    assertEquals(rolledBack.select("candidate").select("slug").asString, "store-app-review")
    assertEquals(rolledBack.select("previous").asOpt[JsObject], None)
    eventually("the store address back on the old version") { tools("store-app.oto.tools").contains(Seq("get_flight_times")) }

    // planned: at its date the leader switches, then retires the old version once its grace period is over
    val planned = expect(mcpStudio("POST", s"$pub/_switch", Json.obj("at" -> (System.currentTimeMillis() + 3600000L), "force" -> true, "grace_hours" -> 1)), 200)
    assert(planned.select("schedule").select("at").asOpt[Long].isDefined)
    assertEquals(expect(mcpStudio("DELETE", s"$pub/_schedule"), 200).select("schedule").asOpt[JsObject], None)
    expect(mcpStudio("POST", s"$pub/_switch", Json.obj("at" -> (System.currentTimeMillis() + 3600000L), "force" -> true, "grace_hours" -> 1)), 200)
    val pubId = planned.select("id").asString
    def setPublication(patch: JsObject) = {
      val current = aiEntity("mcp-publications", pubId).get
      val r = client.call("PUT", s"http://otoroshi-api.oto.tools:$port/apis/ai-gateway.extensions.cloud-apim.com/v1/mcp-publications/$pubId", Map("Authorization" -> s"Basic $basic"), Some(current ++ patch)).awaitf(30.seconds)
      assert(r.status == 200 || r.status == 201, r.body)
    }
    val api = otoroshi.env.adminExtensions.extension[otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension].get.mcpStudioApi
    setPublication(Json.obj("schedule" -> (aiEntity("mcp-publications", pubId).get.select("schedule").as[JsObject] ++ Json.obj("at" -> (System.currentTimeMillis() - 1000L)))))
    eventually("the planned switch run by the leader") { api.runDue().awaitf(30.seconds); aiEntity("mcp-publications", pubId).get.select("live").asString == cid }
    assertEquals(aiEntity("mcp-publications", pubId).get.select("previous").asOpt[String], Some(sid))
    setPublication(Json.obj("previous_until" -> (System.currentTimeMillis() - 1000L)))
    eventually("the old version retired") { api.runDue().awaitf(30.seconds); aiEntity("mcp-publications", pubId).get.select("previous").asOpt[String].isEmpty }
    expect(mcpStudio("GET", s"/workspaces/$wsId/servers/$sid"), 404)
    // the function of the first version is not a copy: it stays
    assert(expect(mcpStudio("GET", s"/workspaces/$wsId/functions"), 200).as[Seq[JsObject]].exists(_.select("id").asString == fid))
    val history = expect(mcpStudio("GET", s"/workspaces/$wsId/servers/$cid/publication"), 200).select("history").as[Seq[JsObject]].map(_.select("kind").asString)
    assertEquals(history.take(3), Seq("retire", "switch", "schedule"))
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId/publications"), 200).as[Seq[JsObject]].size, 1)
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
    assert(aiEntity("mcp-publications", pubId).isEmpty)
  }

  test("the next version of a server has the plugins added to its route, and takes its place with them") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Plugins")), 201).select("id").asString
    val server = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Guarded", "auth" -> Json.obj("mode" -> "public"))), 201)
    val sid = server.select("id").asString
    val pub = s"/workspaces/$wsId/servers/$sid/publication"
    val Validator = "cp:otoroshi.next.plugins.NgHasClientCertValidator"
    val HeadersIn = "cp:otoroshi.next.plugins.AdditionalHeadersIn"
    def routeEntity(id: String): JsObject = entity("proxy.otoroshi.io", "routes", id).get
    def saveRoute(route: JsObject): Unit = {
      val r = client.call("PUT", s"http://otoroshi-api.oto.tools:$port/apis/proxy.otoroshi.io/v1/routes/${route.select("id").asString}", Map("Authorization" -> s"Basic $basic"), Some(route)).awaitf(30.seconds)
      assert(r.status == 200 || r.status == 201, r.body)
    }
    def addPlugin(routeId: String, plugin: String, config: JsObject = Json.obj()): Unit = {
      val route = routeEntity(routeId)
      saveRoute(route ++ Json.obj("plugins" -> (Json.obj("enabled" -> true, "plugin" -> plugin, "include" -> Json.arr(), "exclude" -> Json.arr(), "config" -> config) +: route.select("plugins").as[Seq[JsObject]])))
    }
    def pluginsOn(routeId: String): Seq[String] = routeEntity(routeId).select("plugins").as[Seq[JsObject]].map(_.select("plugin").asString)
    // added from the console: a plugin, a tag, a metadata, the timeout of the client
    val liveRoute = server.select("route_id").asString
    addPlugin(liveRoute, Validator)
    val current = routeEntity(liveRoute)
    saveRoute(current ++ Json.obj(
      "tags" -> (current.select("tags").as[Seq[String]] :+ "reviewed"),
      "metadata" -> (current.select("metadata").as[JsObject] ++ Json.obj("owner" -> "platform")),
      "backend" -> (current.select("backend").as[JsObject] ++ Json.obj("client" -> (current.select("backend").select("client").as[JsObject] ++ Json.obj("call_timeout" -> 12345)))),
    ))

    // and settings of the server the studio has no field for
    val liveServer = aiEntity("mcp-virtual-servers", sid).get
    val excluded = Json.obj("exclude_functions" -> Json.arr("internal_.*"), "exclude_prompts" -> Json.arr("draft_.*"))
    val savedServer = client.call("PUT", s"http://otoroshi-api.oto.tools:$port/apis/ai-gateway.extensions.cloud-apim.com/v1/mcp-virtual-servers/$sid", Map("Authorization" -> s"Basic $basic"),
      Some(liveServer ++ Json.obj("config" -> (liveServer.select("config").as[JsObject] ++ excluded)))).awaitf(30.seconds)
    assert(savedServer.status == 200 || savedServer.status == 201, savedServer.body)
    eventually("the settings of the live server") { aiEntity("mcp-virtual-servers", sid).exists(_.select("config").select("exclude_prompts").asOpt[Seq[String]].exists(_.nonEmpty)) }

    val candidate = expect(mcpStudio("POST", s"$pub/_candidate", Json.obj()), 201)
    val cid = candidate.select("candidate").select("id").asString
    val nextConfig = aiEntity("mcp-virtual-servers", cid).get.select("config").as[JsObject]
    excluded.fields.foreach { case (k, v) => assertEquals(nextConfig.select(k).asOpt[JsValue], Some(v), k) }
    assertEquals(nextConfig.select("name").asOpt[String], Some("guarded-review"))
    val nextRoute = expect(mcpStudio("GET", s"/workspaces/$wsId/servers/$cid"), 200).select("route_id").asString
    assertNotEquals(nextRoute, liveRoute)
    assertEquals(pluginsOn(nextRoute).count(_ == Validator), 1)
    val next = routeEntity(nextRoute)
    assert(next.select("tags").as[Seq[String]].contains("reviewed"))
    assertEquals(next.select("metadata").select("owner").asOpt[String], Some("platform"))
    assertEquals(next.select("metadata").select("mcp_studio_slug").asOpt[String], Some("guarded-review"))
    assertEquals(next.select("backend").select("client").select("call_timeout").asOpt[Int], Some(12345))
    // each route has the plugins of the studio once, on its own server
    assertEquals(pluginsOn(nextRoute).sorted, pluginsOn(liveRoute).sorted)
    assert(!next.toString.contains(sid), next.toString)
    assertEquals(expect(mcpStudio("GET", s"$pub/_diff"), 200).select("plugins").as[JsObject], Json.obj("missing" -> Json.arr(), "changed" -> Json.arr(), "added" -> Json.arr()))

    // a plugin added to the live route in the meantime: the switch waits for it
    addPlugin(liveRoute, HeadersIn, Json.obj("headers" -> Json.obj("x-checked" -> "yes")))
    assertEquals(expect(mcpStudio("GET", s"$pub/_diff"), 200).select("plugins").select("missing").as[Seq[String]], Seq(HeadersIn))
    def refusedFor(): Option[JsObject] = {
      val refused = mcpStudio("POST", s"$pub/_switch", Json.obj("grace_hours" -> 1))
      assertEquals(refused.status, 409, refused.body)
      refused.json.select("checks").as[Seq[JsObject]].find(_.select("id").asString == "route_plugins")
    }
    assertEquals(refusedFor().map(_.select("items").as[Seq[String]]), Some(Seq("AdditionalHeadersIn")))
    // there, with other settings
    addPlugin(nextRoute, HeadersIn, Json.obj("headers" -> Json.obj("x-checked" -> "no")))
    assertEquals(expect(mcpStudio("GET", s"$pub/_diff"), 200).select("plugins").select("changed").as[Seq[String]], Seq(HeadersIn))
    assert(refusedFor().isDefined)
    // switched anyway: the history says it
    val switched = expect(mcpStudio("POST", s"$pub/_switch", Json.obj("grace_hours" -> 1, "force" -> true)), 200)
    assertEquals(switched.select("history").select(0).select("plugins").select("changed").as[Seq[String]], Seq(HeadersIn))
    assertEquals(pluginsOn(nextRoute).count(_ == Validator), 1)
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
  }

  test("the quotas of a server: all its callers together, each caller, https only, as core plugins of its route") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Quotas")), 201).select("id").asString
    val fid = expect(mcpStudio("POST", s"/workspaces/$wsId/functions", Json.obj("name" -> "get_flight_times", "kind" -> "http", "http" -> Json.obj("method" -> "GET", "url" -> s"http://localhost:$apiPort/flight"))), 201).select("id").asString
    val server = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Quota flights", "auth" -> Json.obj("mode" -> "public"), "functions" -> Json.arr(fid))), 201)
    val sid = server.select("id").asString
    val routeId = server.select("route_id").asString
    def plugins() = entity("proxy.otoroshi.io", "routes", routeId).get.select("plugins").as[Seq[JsObject]]
    def ids() = plugins().map(_.select("plugin").asString.split('.').last)
    val quotaPlugins = Seq("NgServiceQuotas", "NgCustomQuotas", "NgCustomThrottling", "ForceHttpsTraffic")
    // without quotas, the route has the plugins it always had
    assertEquals(server.select("protection").select("quotas").select("enabled").as[Boolean], false)
    assert(!ids().exists(quotaPlugins.contains), ids().toString)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("description" -> "no quotas")), 200)
    assert(!ids().exists(quotaPlugins.contains), ids().toString)
    // the whole server: 2 calls a day
    val limited = expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("protection" -> Json.obj("quotas" -> Json.obj("enabled" -> true, "throttling_quota" -> 100, "daily_quota" -> 2)))), 200)
    assertEquals(limited.select("protection").select("quotas").select("daily_quota").asOpt[Long], Some(2L))
    assertEquals(limited.select("protection").select("quotas").select("monthly_quota").asOpt[Long], None)
    assertEquals(plugins().find(_.select("plugin").asString.endsWith("NgServiceQuotas")).get.select("config").select("daily_quota").as[Long], 2L)
    // per second in the studio, per throttling window (10 seconds) in the core plugin
    assertEquals(limited.select("protection").select("quotas").select("throttling_quota").asOpt[Long], Some(100L))
    assertEquals(plugins().find(_.select("plugin").asString.endsWith("NgServiceQuotas")).get.select("config").select("throttling_quota").as[Long], 1000L)
    def call() = client.call("POST", s"http://quota-flights.oto.tools:$port/mcp", Map.empty, Some(Json.obj("jsonrpc" -> "2.0", "id" -> 1, "method" -> "tools/list"))).awaitf(30.seconds).status
    eventually("the quotas on the route") { call() != 200 || call() != 200 || call() != 200 }
    assertNotEquals(call(), 200)
    // turned off: the plugin stays on the route, off, and remembers its limits
    val off = expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("protection" -> Json.obj("quotas" -> Json.obj("enabled" -> false, "daily_quota" -> 2)))), 200)
    assertEquals(off.select("protection").select("quotas").select("enabled").as[Boolean], false)
    assertEquals(off.select("protection").select("quotas").select("daily_quota").asOpt[Long], Some(2L))
    assertEquals(plugins().find(_.select("plugin").asString.endsWith("NgServiceQuotas")).get.select("enabled").as[Boolean], false)
    eventually("the quotas off") { call() == 200 }
    // each caller, by its ip or by an expression; https only
    val callers = expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("protection" -> Json.obj(
      "caller_quotas" -> Json.obj("enabled" -> true, "by" -> "expression", "expression" -> "${req.headers.x-openai-subject}", "throttling_quota" -> 5, "daily_quota" -> 1000),
      "force_https" -> true,
    ))), 200)
    val caller = callers.select("protection").select("caller_quotas")
    assertEquals(caller.select("by").asString, "expression")
    assertEquals(caller.select("throttling_quota").asOpt[Long], Some(5L))
    assertEquals(caller.select("daily_quota").asOpt[Long], Some(1000L))
    assertEquals(callers.select("protection").select("force_https").as[Boolean], true)
    assert(Seq("NgCustomQuotas", "NgCustomThrottling", "ForceHttpsTraffic").forall(ids().contains), ids().toString)
    assertEquals(plugins().find(_.select("plugin").asString.endsWith("NgCustomQuotas")).get.select("config").select("expression").asString, "${req.headers.x-openai-subject}")
    // kept when the server is saved without them, and copied by a candidate
    assertEquals(expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("description" -> "kept")), 200).select("protection").select("caller_quotas").select("daily_quota").asOpt[Long], Some(1000L))
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("protection" -> Json.obj("caller_quotas" -> Json.obj("enabled" -> true, "by" -> "expression")))), 400)
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
  }

  test("test profiles of the chat: a model, its settings, a prompt, who the tools are called as, kept in the workspace") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Profiles")), 201).select("id").asString
    val kid = expect(mcpStudio("POST", s"/workspaces/$wsId/apikeys", Json.obj("name" -> "reviewer")), 201).select("client_id").asString
    val base = s"/workspaces/$wsId/chat/profiles"
    assertEquals(expect(mcpStudio("GET", base), 200).as[Seq[JsObject]], Seq.empty[JsObject])
    // what is checked: a name, the values the chat knows, a key and a provider the caller can use
    expect(mcpStudio("POST", base, Json.obj()), 400)
    expect(mcpStudio("POST", base, Json.obj("name" -> "x", "policy" -> "whatever")), 400)
    expect(mcpStudio("POST", base, Json.obj("name" -> "x", "temperature" -> 3)), 400)
    expect(mcpStudio("POST", base, Json.obj("name" -> "x", "as" -> "someone-else")), 400)
    expect(mcpStudio("POST", base, Json.obj("name" -> "x", "provider" -> "provider_nope")), 400)
    val reviewer = expect(mcpStudio("POST", base, Json.obj(
      "name" -> "OpenAI reviewer", "model" -> "gpt-4.1-mini", "system" -> "You review the app as OpenAI does.", "temperature" -> 0.2,
      "policy" -> "auto", "max_steps" -> 6, "as" -> kid, "client_hints" -> true, "disabled_tools" -> Json.arr("cancel_booking"), "default" -> true,
    )), 201)
    val pid = reviewer.select("id").asString
    assertEquals(reviewer.select("default").as[Boolean], true)
    assertEquals(reviewer.select("as").asOptString, Some(kid))
    assertEquals(reviewer.select("disabled_tools").as[Seq[String]], Seq("cancel_booking"))
    val careful = expect(mcpStudio("POST", base, Json.obj("name" -> "Careful", "policy" -> "ask", "default" -> true)), 201)
    // one default at most: the last one asked
    val listed = expect(mcpStudio("GET", base), 200).as[Seq[JsObject]]
    assertEquals(listed.map(p => p.select("name").asString -> p.select("default").as[Boolean]), Seq("OpenAI reviewer" -> false, "Careful" -> true))
    assertEquals(listed.head.select("system").asOptString, Some("You review the app as OpenAI does."))
    assertEquals(careful.select("system").asOpt[String], None)
    // a part given changes, the rest stays
    val updated = expect(mcpStudio("PUT", s"$base/$pid", Json.obj("temperature" -> play.api.libs.json.JsNull, "system" -> play.api.libs.json.JsNull)), 200)
    assertEquals(updated.select("temperature").asOpt[Double], None)
    assertEquals(updated.select("system").asOpt[String], None)
    assertEquals(updated.select("model").asOptString, Some("gpt-4.1-mini"))
    assertEquals(updated.select("max_steps").as[Int], 6)
    // kept apart from the settings of the workspace, which can not overwrite them
    val ws = expect(mcpStudio("GET", s"/workspaces/$wsId"), 200)
    assertEquals(ws.select("settings").select("chat_profiles").asOpt[JsValue], None)
    expect(mcpStudio("PATCH", s"/workspaces/$wsId", Json.obj("settings" -> Json.obj("chat_profiles" -> Json.arr(), "chat_provider" -> play.api.libs.json.JsNull))), 200)
    assertEquals(expect(mcpStudio("GET", base), 200).as[Seq[JsObject]].size, 2)
    expect(mcpStudio("DELETE", s"$base/${careful.select("id").asString}"), 204)
    assertEquals(expect(mcpStudio("GET", base), 200).as[Seq[JsObject]].map(_.select("default").as[Boolean]), Seq(false))
    expect(mcpStudio("DELETE", s"$base/nope"), 404)
    // a reader sees them, and changes nothing
    val reader = adminApikey("mcp-profile-reader", Json.arr(Json.obj("tenant" -> "default:r", "teams" -> Json.arr(s"team_mcp_studio_$wsId:r"))))
    eventually("the reader key") { mcpStudioAs(reader, "GET", "/workspaces").status == 200 }
    assertEquals(mcpStudioAs(reader, "GET", base).status, 200)
    assertEquals(mcpStudioAs(reader, "POST", base, Json.obj("name" -> "mine")).status, 403)
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
  }

  def aiEntityOf(group: String, plural: String, id: String): Option[JsObject] = entity(group, plural, id)

  test("prompts of the workspace are offered by its servers, and resources of their own") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Trips")), 201).select("id").asString
    // a text and messages, their placeholders read as their arguments
    val text = expect(mcpStudio("POST", s"/workspaces/$wsId/prompts", Json.obj("kind" -> "prompt", "name" -> "Trip planner", "description" -> "Plans a trip",
      "text" -> "Plan a trip to {{city}} for @{days} days.")), 201)
    val pid = text.select("id").asString
    assertEquals(text.select("arguments").as[Seq[String]], Seq("city", "days"))
    assertEquals(aiEntity("prompts", pid).get.select("prompt").asString, "Plan a trip to {{city}} for @{days} days.")
    val tpl = expect(mcpStudio("POST", s"/workspaces/$wsId/prompts", Json.obj("kind" -> "template", "name" -> "Booking review", "messages" -> Json.arr(
      Json.obj("role" -> "system", "content" -> "You review bookings."),
      Json.obj("role" -> "user", "content" -> "Review the booking @{arguments.booking}."),
    ))), 201)
    val tid = tpl.select("id").asString
    assertEquals(tpl.select("arguments").as[Seq[String]], Seq("booking"))
    assert(aiEntity("prompt-templates", tid).isDefined)
    expect(mcpStudio("POST", s"/workspaces/$wsId/prompts", Json.obj("kind" -> "prompt", "name" -> "Empty", "text" -> " ")), 400)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/prompts/$pid", Json.obj("kind" -> "template")), 400)
    // a draft renders as a client gets it
    val rendered = expect(mcpStudio("POST", s"/workspaces/$wsId/prompts/_render", Json.obj("id" -> tid, "arguments" -> Json.obj("booking" -> "B-42"))), 200)
    assertEquals((rendered \ "messages").as[Seq[JsObject]].map(m => ((m \ "role").as[String], (m \ "content" \ "text").as[String])),
      Seq("user" -> "You review bookings.", "user" -> "Review the booking B-42."))

    val sid = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Trips")), 201).select("id").asString
    // a new server of the studio keeps the http request of each call in its audit trail, and can stop
    assertEquals(aiEntity("mcp-virtual-servers", sid).get.select("config").select("audit_http_request").asOpt[Boolean], Some(true))
    assertEquals(expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("audit_http_request" -> false)), 200).select("audit_http_request").as[Boolean], false)
    assertEquals(aiEntity("mcp-virtual-servers", sid).get.select("config").select("audit_http_request").asOpt[Boolean], None)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("name" -> "Trips")), 200)
    assertEquals(aiEntity("mcp-virtual-servers", sid).get.select("config").select("audit_http_request").asOpt[Boolean], None)
    def rpc(method: String, params: JsObject = Json.obj()): JsValue =
      expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$sid/_rpc", Json.obj("method" -> method, "params" -> params)), 200)
    // a server without prompts or resources says none
    assert((rpc("initialize") \ "result" \ "capabilities" \ "prompts").asOpt[JsValue].isEmpty)

    val served = Json.arr(
      Json.obj("name" -> "plan_trip", "title" -> "Plan a trip", "prompt_ref" -> pid, "arguments" -> Json.arr(Json.obj("name" -> "city", "required" -> true), Json.obj("name" -> "days"))),
      Json.obj("name" -> "review_booking", "template_ref" -> tid, "arguments" -> Json.arr(Json.obj("name" -> "booking", "required" -> true))),
      // written in the server itself, as before: served as before
      Json.obj("name" -> "hello", "arguments" -> Json.arr(Json.obj("name" -> "who")), "messages" -> Json.arr(Json.obj("role" -> "user", "text" -> "Hello {{who}}"))),
    )
    // only prompts of the workspace, one name each
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("prompts" -> Json.arr(Json.obj("name" -> "x", "prompt_ref" -> "prompt_elsewhere")))), 400)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("prompts" -> Json.arr(served.value(0), served.value(0)))), 400)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("prompts" -> Json.arr(Json.obj("name" -> "bad name", "prompt_ref" -> pid)))), 400)
    val withPrompts = expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("prompts" -> served)), 200)
    assertEquals(withPrompts.select("prompts").as[Seq[JsObject]].flatMap(_.select("prompt_ref").asOpt[String]), Seq(pid))
    assert((rpc("initialize") \ "result" \ "capabilities" \ "prompts").asOpt[JsObject].isDefined)
    // the prompts just written reach the state of the gateway within a second or so
    eventually("the server offers its prompts") {
      (rpc("prompts/list") \ "result" \ "prompts").as[Seq[JsObject]].map(_.select("name").asString) == Seq("plan_trip", "review_booking", "hello")
    }
    val got = rpc("prompts/get", Json.obj("name" -> "plan_trip", "arguments" -> Json.obj("city" -> "Lisbon", "days" -> "3")))
    assertEquals((got \ "result" \ "messages" \ 0 \ "content" \ "text").as[String], "Plan a trip to Lisbon for 3 days.")
    assertEquals((rpc("prompts/get", Json.obj("name" -> "hello", "arguments" -> Json.obj("who" -> "world"))) \ "result" \ "messages" \ 0 \ "content" \ "text").as[String], "Hello world")
    // written in the server or not, an argument is never evaluated
    assertEquals((rpc("prompts/get", Json.obj("name" -> "hello", "arguments" -> Json.obj("who" -> "${req.host}"))) \ "result" \ "messages" \ 0 \ "content" \ "text").as[String], "Hello ${req.host}")
    // an argument is never evaluated
    val sneaky = rpc("prompts/get", Json.obj("name" -> "plan_trip", "arguments" -> Json.obj("city" -> "${req.host}", "days" -> "1")))
    assertEquals((sneaky \ "result" \ "messages" \ 0 \ "content" \ "text").as[String], "Plan a trip to ${req.host} for 1 days.")
    val review = rpc("prompts/get", Json.obj("name" -> "review_booking", "arguments" -> Json.obj("booking" -> "B-7")))
    assertEquals((review \ "result" \ "messages").as[Seq[JsObject]].map(m => (m \ "role").as[String]), Seq("user", "user"))
    // the prompt changed is changed on the server
    expect(mcpStudio("PUT", s"/workspaces/$wsId/prompts/$pid", Json.obj("text" -> "A trip to {{city}}, {{days}} days, by train.")), 200)
    eventually("the server serves the prompt changed") {
      (rpc("prompts/get", Json.obj("name" -> "plan_trip", "arguments" -> Json.obj("city" -> "Porto", "days" -> "2"))) \ "result" \ "messages" \ 0 \ "content" \ "text").asOpt[String]
        .contains("A trip to Porto, 2 days, by train.")
    }
    assertEquals(expect(mcpStudio("GET", s"/workspaces/$wsId/prompts/$pid"), 200).select("used_by").as[Seq[JsObject]].map(_.select("name").asString), Seq("plan_trip"))

    // resources of its own: a text, a file, an url, never the uri of an app
    val app = expect(mcpStudio("POST", s"/workspaces/$wsId/apps", Json.obj("name" -> "Card")), 201).select("uri").asString
    val logo = java.util.Base64.getEncoder.encodeToString(Array[Byte](1, 2, 3, 4))
    val resources = Json.arr(
      Json.obj("uri" -> "docs://trips/policy.md", "name" -> "policy.md", "title" -> "Travel policy", "mime_type" -> "text/markdown", "text" -> "# Policy"),
      Json.obj("uri" -> "files://trips/logo.png", "name" -> "logo.png", "mime_type" -> "image/png", "blob" -> logo),
      Json.obj("uri" -> "https://trips.example/flights", "name" -> "flights", "url" -> s"http://localhost:$apiPort/flight", "url_as" -> "text"),
    )
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("resources" -> Json.arr(Json.obj("uri" -> app, "text" -> "x")))), 400)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("resources" -> Json.arr(Json.obj("uri" -> "no uri", "text" -> "x")))), 400)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("resources" -> Json.arr(Json.obj("uri" -> "docs://a", "url" -> "ftp://a")))), 400)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("resources" -> Json.arr(Json.obj("uri" -> "docs://a", "blob" -> "not base64!")))), 400)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("resources" -> Json.arr(resources.value(0), resources.value(0)))), 400)
    val withResources = expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$sid", Json.obj("resources" -> resources, "resource_fetch_allowed_hosts" -> Json.arr("localhost"))), 200)
    assertEquals(withResources.select("resource_fetch_allowed_hosts").as[Seq[String]], Seq("localhost"))
    // the prompts were left as they were
    assertEquals(withResources.select("prompts").as[Seq[JsObject]].size, 3)
    assertEquals((rpc("resources/list") \ "result" \ "resources").as[Seq[JsObject]].map(_.select("uri").asString).toSet, Set("docs://trips/policy.md", "files://trips/logo.png", "https://trips.example/flights"))
    assertEquals((rpc("resources/read", Json.obj("uri" -> "docs://trips/policy.md")) \ "result" \ "contents" \ 0 \ "text").as[String], "# Policy")
    assertEquals((rpc("resources/read", Json.obj("uri" -> "files://trips/logo.png")) \ "result" \ "contents" \ 0 \ "blob").as[String], logo)
    assert((rpc("resources/read", Json.obj("uri" -> "https://trips.example/flights")) \ "result" \ "contents" \ 0 \ "text").as[String].nonEmpty)

    // a prompt deleted is not offered any more
    expect(mcpStudio("DELETE", s"/workspaces/$wsId/prompts/$tid"), 204)
    assertEquals(aiEntity("mcp-virtual-servers", sid).get.select("config").select("prompts").as[Seq[JsObject]].map(_.select("name").asString), Seq("plan_trip", "hello"))
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
    assert(aiEntity("prompts", pid).isEmpty)
  }

  test("an app served by a server and by one of its sources is listed once") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Forecasts")), 201).select("id").asString
    val fid = expect(mcpStudio("POST", s"/workspaces/$wsId/functions", Json.obj(
      "name" -> "get_forecast", "kind" -> "http", "parameters" -> Json.obj("city" -> Json.obj("type" -> "string")),
      "http" -> Json.obj("method" -> "GET", "url" -> s"http://localhost:$apiPort/flight"),
    )), 201).select("id").asString
    val core = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Forecast core", "auth" -> Json.obj("mode" -> "public"), "functions" -> Json.arr(fid))), 201)
    val coreId = core.select("id").asString
    val app = expect(mcpStudio("POST", s"/workspaces/$wsId/apps", Json.obj("name" -> "Card", "bindings" -> Json.arr(Json.obj("server" -> coreId, "tools" -> Json.arr("get_forecast"))))), 201)
    val uri = app.select("uri").asString
    val coreUrl = s"http://forecast-core.oto.tools:$port/mcp"
    eventually("the route of the core server") {
      client.call("POST", coreUrl, Map.empty, Some(Json.obj("jsonrpc" -> "2.0", "id" -> 1, "method" -> "tools/list"))).awaitf(30.seconds).status == 200
    }
    // a second server: the first one as a source, and the app bound to its tool too
    val source = expect(mcpStudio("POST", s"/workspaces/$wsId/sources", Json.obj("name" -> "Forecast core", "url" -> coreUrl, "transport" -> "http")), 201).select("id").asString
    val trips = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Trips", "auth" -> Json.obj("mode" -> "public"),
      "sources" -> Json.arr(Json.obj("id" -> source, "prefix" -> "core_")))), 201).select("id").asString
    expect(mcpStudio("PUT", s"/workspaces/$wsId/servers/$trips", Json.obj("app_bindings" -> Json.arr(Json.obj("app_ref" -> app.select("id").asString, "tools" -> Json.arr("core_get_forecast"))))), 200)
    def resources(): Seq[String] =
      (expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$trips/_rpc", Json.obj("method" -> "resources/list")), 200) \ "result" \ "resources").as[Seq[JsObject]].map(_.select("uri").asString)
    // the source lists the app too: the server lists it once, as its own
    assertEquals(resources(), Seq(uri))
    val contents = (expect(mcpStudio("POST", s"/workspaces/$wsId/servers/$trips/_rpc", Json.obj("method" -> "resources/read", "params" -> Json.obj("uri" -> uri))), 200) \ "result" \ "contents" \ 0).as[JsObject]
    assertEquals(contents.select("mimeType").asString, "text/html;profile=mcp-app")
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
  }

  test("an api key: its owner, every server (the next ones too) or some, the default quotas or its own") {
    val wsId = expect(mcpStudio("POST", "/workspaces", Json.obj("name" -> "Keys")), 201).select("id").asString
    val first = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "First")), 201)
    val open = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Open", "auth" -> Json.obj("mode" -> "public"))), 201)
    def routesOf(kid: String): Seq[String] = entity("apim.otoroshi.io", "apikeys", kid).get.select("authorizations").as[Seq[JsObject]].map(_.select("id").asString)

    // a key of a teammate, on every server protected by api keys, with the default quotas
    val created = expect(mcpStudio("POST", s"/workspaces/$wsId/apikeys", Json.obj("name" -> "Support", "owner" -> "jane@company.com", "all_servers" -> true)), 201)
    val kid = created.select("client_id").asString
    assertEquals(created.select("owner").asString, "jane@company.com")
    assertEquals(created.select("all_servers").as[Boolean], true)
    assertEquals(created.select("servers").as[Seq[String]], Seq(first.select("id").asString))
    assertEquals(created.select("uses_workspace_quotas").as[Boolean], true)
    assert(created.select("bearer").asOpt[String].exists(_.nonEmpty))
    assertEquals(entity("apim.otoroshi.io", "apikeys", kid).get.select("metadata").select("ai_studio_owner").asString, "jane@company.com")
    assertEquals(routesOf(kid), Seq(first.select("route_id").asString))
    expect(mcpStudio("POST", s"/workspaces/$wsId/apikeys", Json.obj("name" -> "Bad", "owner" -> "not an email")), 400)

    // a server made later is reached too, a key with some servers is not
    val some = expect(mcpStudio("POST", s"/workspaces/$wsId/apikeys", Json.obj("name" -> "Some", "servers" -> Json.arr(first.select("id").asString))), 201).select("client_id").asString
    val later = expect(mcpStudio("POST", s"/workspaces/$wsId/servers", Json.obj("name" -> "Later")), 201)
    assertEquals(routesOf(kid).toSet, Set(first.select("route_id").asString, later.select("route_id").asString))
    assertEquals(routesOf(some), Seq(first.select("route_id").asString))
    assert(!routesOf(kid).contains(open.select("route_id").asString))

    // quotas of its own, then the defaults again; a workspace key, some servers only
    val custom = expect(mcpStudio("PUT", s"/workspaces/$wsId/apikeys/$kid", Json.obj("quotas" -> Json.obj("throttling_quota" -> 5, "daily_quota" -> 100, "monthly_quota" -> 1000))), 200)
    assertEquals(custom.select("uses_workspace_quotas").as[Boolean], false)
    assertEquals(custom.select("quotas").select("daily_quota").as[Long], 100L)
    expect(mcpStudio("PUT", s"/workspaces/$wsId/apikeys/$kid", Json.obj("name" -> "Support desk")), 200)
    assertEquals(entity("apim.otoroshi.io", "apikeys", kid).get.select("dailyQuota").as[Long], 100L)
    val reset = expect(mcpStudio("PUT", s"/workspaces/$wsId/apikeys/$kid", Json.obj("quotas" -> play.api.libs.json.JsNull, "owner" -> play.api.libs.json.JsNull, "all_servers" -> false, "servers" -> Json.arr(later.select("id").asString))), 200)
    assertEquals(reset.select("uses_workspace_quotas").as[Boolean], true)
    assertEquals(reset.select("owner").asOpt[String], None)
    assertEquals(reset.select("all_servers").as[Boolean], false)
    assertEquals(routesOf(kid), Seq(later.select("route_id").asString))
    assert(entity("apim.otoroshi.io", "apikeys", kid).get.select("metadata").select("mcp_studio_all_servers").asOpt[String].isEmpty)
    expect(mcpStudio("DELETE", s"/workspaces/$wsId"), 204)
  }
}
