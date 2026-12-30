package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.GuardrailItem
import com.cloud.apim.otoroshi.extensions.aigateway.entities.*
import otoroshi.models.EntityLocation
import otoroshi.next.models.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{McpAppBinding, McpProxyEndpointConfig, McpRespEndpoint, McpSseEndpoint, McpStaticPrompt, McpStaticPromptMessage, McpStaticResource, McpWebsocketEndpoint, McpZeroTrustConfig, OpenAiCompatApi}
import play.api.libs.json.{JsObject, JsValue, Json}
import play.api.libs.ws.WSResponse
import reactor.core.publisher.Mono

import java.net.URI
import java.net.http.{HttpClient, WebSocket}
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.{CompletableFuture, CompletionStage, ConcurrentLinkedQueue, TimeUnit}
import scala.concurrent.duration.{DurationInt, DurationLong}

// Who an MCP server answers to, and who its rate limits count: the same on its own endpoint and on the unified api.
class McpServerAccessSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  private val AuthModuleId = "auth_mod_mcp_access"
  private val basic = Base64.getEncoder.encodeToString("admin-api-apikey-id:admin-api-apikey-secret".getBytes(StandardCharsets.UTF_8))

  // what the identity provider says of each opaque token
  private def introspected(token: String): JsObject = token match {
    case "for-us"        => Json.obj("active" -> true, "sub" -> "bob", "aud" -> s"http://access.oto.tools:$port")
    case "for-us-again"  => Json.obj("active" -> true, "sub" -> "bob", "aud" -> Json.arr("account", s"http://access.oto.tools:$port/audience"))
    case "for-alice"     => Json.obj("active" -> true, "sub" -> "alice", "aud" -> s"http://access.oto.tools:$port")
    case "for-an-app"    => Json.obj("active" -> true, "client_id" -> "an-app", "aud" -> s"http://access.oto.tools:$port")
    case "for-a-name"    => Json.obj("active" -> true, "sub" -> "bob", "aud" -> "mcp-flights")
    case "for-a-part"    => Json.obj("active" -> true, "sub" -> "bob", "aud" -> Json.arr("http://", "http://access.oto", s"http://access.oto.tools:$port/aud"))
    case "for-a-port"    => Json.obj("active" -> true, "sub" -> "bob", "aud" -> "http://access.oto.tools:1")
    case "for-others"    => Json.obj("active" -> true, "sub" -> "bob", "aud" -> "https://billing.oto.tools")
    case "for-nobody"    => Json.obj("active" -> true, "sub" -> "bob")
    case _               => Json.obj("active" -> false)
  }

  private val (idpPort, _) = createTestServerWithRoutes("mcp-access-idp", routes => routes
    .post("/introspect", (req, response) => req.receive().aggregate().asString().flatMap { body =>
      val token = body.split("&").map(_.split("=", 2)).collectFirst { case Array("token", t) => t }.getOrElse("")
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(introspected(token).stringify)).`then`()
    })
    .get("/flight", (_, response) => response.status(200).sendString(Mono.just("13h")))
  )

  private def admin(method: String, group: String, plural: String, id: String, body: Option[JsValue]): WSResponse =
    client.call(method, s"http://otoroshi-api.oto.tools:$port/apis/$group/v1/$plural${if (id.isEmpty) "" else s"/$id"}", Map("Authorization" -> s"Basic $basic"), body).awaitf(30.seconds)

  private val function = LlmToolFunction(
    id = "tool-function_mcp_access",
    name = "get_flight_times",
    description = "the times of a flight",
    parameters = Json.obj(),
    backend = LlmToolFunctionBackend(
      kind = LlmToolFunctionBackendKind.Http,
      options = LlmToolFunctionBackendOptions.Http(Json.obj("method" -> "GET", "url" -> s"http://localhost:$idpPort/flight")),
    ),
  )

  private def server(id: String, config: McpProxyEndpointConfig => McpProxyEndpointConfig): McpVirtualServer = McpVirtualServer(
    id = id,
    name = id,
    config = config(McpProxyEndpointConfig.default.copy(name = id.some, functionRefs = Seq(function.id))),
  )

  private def oauth(c: McpProxyEndpointConfig): McpProxyEndpointConfig =
    c.copy(enforceOAuth = true, authModuleRef = AuthModuleId.some, opaqueToken = true, useIntrospection = true)

  private def route(path: String, plugin: String, config: JsObject): NgRoute = NgRoute(
    location = EntityLocation.default,
    id = s"route_mcp_access_${path.filter(_.isLetterOrDigit)}",
    name = s"mcp access $path",
    description = "",
    tags = Seq.empty,
    metadata = Map.empty,
    enabled = true,
    debugFlow = false,
    capture = false,
    exportReporting = false,
    frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"access.oto.tools$path")), stripPath = false),
    backend = NgBackend.empty.copy(targets = Seq(NgTarget.default)),
    plugins = NgPlugins(Seq(NgPluginInstance(plugin = plugin, config = NgPluginInstanceConfig(config)))),
  )

  private def endpoint(path: String, config: JsObject): NgRoute = route(path, s"cp:${classOf[McpRespEndpoint].getName}", config)
  private def unified(path: String, ref: String): NgRoute = route(path, s"cp:${classOf[OpenAiCompatApi].getName}", Json.obj("mcp_server_ref" -> ref))

  private def rpc(path: String, method: String, params: JsObject = Json.obj(), token: Option[String] = None, headers: Map[String, String] = Map.empty): WSResponse =
    client.call("POST", s"http://access.oto.tools:$port$path", headers ++ token.map(t => "Authorization" -> s"Bearer $t"), Some(Json.obj("jsonrpc" -> "2.0", "id" -> 1, "method" -> method, "params" -> params))).awaitf(30.seconds)

  private def callTool(path: String, token: Option[String] = None, headers: Map[String, String] = Map.empty): Boolean = {
    val resp = rpc(path, "tools/call", Json.obj("name" -> function.name, "arguments" -> Json.obj()), token, headers)
    assertEquals(resp.status, 200, resp.body)
    if (resp.body.contains("rate limit exceeded")) false
    else { assert(resp.body.contains("13h"), resp.body); true }
  }

  private def save(servers: McpVirtualServer*)(routes: NgRoute*): Unit = {
    client.forEntity("ai-gateway.extensions.cloud-apim.com", "v1", "tool-functions").upsertEntity(function).awaitf(10.seconds)
    servers.foreach(s => client.forEntity("ai-gateway.extensions.cloud-apim.com", "v1", "mcp-virtual-servers").upsertEntity(s).awaitf(10.seconds))
    routes.foreach(r => client.forEntity("proxy.otoroshi.io", "v1", "routes").upsertEntity(r).awaitf(10.seconds))
    await(2.seconds)
  }

  override def beforeAll(): Unit = {
    super.beforeAll()
    val template = client.call("GET", s"http://otoroshi-api.oto.tools:$port/apis/security.otoroshi.io/v1/auth-modules/_template?type=oauth2", Map("Authorization" -> s"Basic $basic"), None).awaitf(30.seconds).json.as[JsObject]
    val created = admin("POST", "security.otoroshi.io", "auth-modules", "", Some(template ++ Json.obj(
      "type" -> "oauth2",
      "id" -> AuthModuleId,
      "name" -> "mcp access",
      "clientId" -> "gateway",
      "clientSecret" -> "secret",
      "introspectionUrl" -> s"http://localhost:$idpPort/introspect",
      "userInfoUrl" -> s"http://localhost:$idpPort/userinfo",
      "useJson" -> false,
    )))
    assert(created.status == 200 || created.status == 201, created.body)
  }

  test("a server asking its callers to sign in does so on the unified api too") {
    save(server("vs-signed-in", oauth), server("vs-open", identity))(
      endpoint("/own", Json.obj("server_ref" -> "vs-signed-in")),
      unified("/v1", "vs-signed-in"),
      unified("/v2", "vs-open"),
    )
    Seq("/own", "/v1/mcp").foreach { path =>
      val refused = rpc(path, "tools/list")
      assertEquals(refused.status, 401, s"$path: ${refused.body}")
      assert(refused.header("WWW-Authenticate").exists(_.contains("resource_metadata=")), refused.headers.toString)
      assertEquals(rpc(path, "tools/list", token = "unknown".some).status, 401, path)
      val listed = rpc(path, "tools/list", token = "for-us".some)
      assertEquals(listed.status, 200, listed.body)
      assert(listed.body.contains(function.name), listed.body)
      assert(callTool(path, "for-us".some))
    }
    // a server that asks for nothing stays open to the callers of the route
    assertEquals(rpc("/v2/mcp", "tools/list").status, 200)
    assert(callTool("/v2/mcp"))
  }

  test("the audience of an opaque token is the one of its introspection") {
    save(server("vs-audience", c => oauth(c).copy(validateAudience = true)), server("vs-any-audience", oauth))(
      endpoint("/audience", Json.obj("server_ref" -> "vs-audience")),
      endpoint("/named-audience", Json.obj("server_ref" -> "vs-audience", "allowed_audiences" -> Json.arr("mcp-flights"))),
      endpoint("/any-audience", Json.obj("server_ref" -> "vs-any-audience")),
    )
    Seq("for-us", "for-us-again").foreach(t => assertEquals(rpc("/audience", "tools/list", token = t.some).status, 200, t))
    Seq("for-others", "for-nobody", "unknown", "for-a-name", "for-a-part", "for-a-port").foreach(t => assertEquals(rpc("/audience", "tools/list", token = t.some).status, 401, t))
    // the providers that give a name to a resource
    Seq("for-us", "for-a-name").foreach(t => assertEquals(rpc("/named-audience", "tools/list", token = t.some).status, 200, t))
    Seq("for-others", "for-a-part").foreach(t => assertEquals(rpc("/named-audience", "tools/list", token = t.some).status, 401, t))
    Seq("for-us", "for-others", "for-nobody").foreach(t => assertEquals(rpc("/any-audience", "tools/list", token = t.some).status, 200, t))
  }

  test("an audience nothing can tell is refused, when the server is saved and when it is called") {
    val unreadable = server("vs-unreadable", c => oauth(c).copy(validateAudience = true, useIntrospection = false))
    val refused = admin("POST", "ai-gateway.extensions.cloud-apim.com", "mcp-virtual-servers", "", Some(unreadable.json))
    assertEquals(refused.status, 400, refused.body)
    assert(refused.body.contains("use_introspection"), refused.body)
    // the options of the plugin are added to the ones of the server
    save(server("vs-userinfo", c => oauth(c).copy(useIntrospection = false)))(
      endpoint("/unreadable", Json.obj("server_ref" -> "vs-userinfo", "validate_audience" -> true)),
    )
    val called = rpc("/unreadable", "tools/list", token = "for-us".some)
    assertEquals(called.status, 400, called.body)
    // without OAuth2, the options of the tokens are not read
    val unused = server("vs-unused", _.copy(validateAudience = true, opaqueToken = true))
    val saved = admin("POST", "ai-gateway.extensions.cloud-apim.com", "mcp-virtual-servers", "", Some(unused.json))
    assertEquals(saved.status, 201, saved.body)
  }

  test("a tool is not served as judged by a guardrail nobody knows") {
    val misspelled = Seq(GuardrailItem(enabled = true, before = true, after = true, guardrailId = "regexp", config = Json.obj()))
    def scanned(enforce: Boolean) = server("vs-scanned", _.copy(zeroTrust = McpZeroTrustConfig(resultGuardrails = misspelled, guardrailsEnforce = enforce)))
    val refused = admin("POST", "ai-gateway.extensions.cloud-apim.com", "mcp-virtual-servers", "", Some(scanned(true).json))
    assertEquals(refused.status, 400, refused.body)
    assert(refused.body.contains("zero_trust.result_guardrails[0].id"), refused.body)
    // the options of the plugin are not saved with the server
    save(server("vs-judged", identity))(
      endpoint("/judged", Json.obj("server_ref" -> "vs-judged", "zero_trust" -> scanned(true).config.zeroTrust.json)),
      endpoint("/watched", Json.obj("server_ref" -> "vs-judged", "zero_trust" -> scanned(false).config.zeroTrust.json)),
    )
    def answer(path: String) = rpc(path, "tools/call", Json.obj("name" -> function.name, "arguments" -> Json.obj())).body
    assert(!answer("/judged").contains("13h"), answer("/judged"))
    // without the enforcement, the guardrails only alert
    assert(answer("/watched").contains("13h"), answer("/watched"))
  }

  test("a server that is disabled, or that does not exist, is not served") {
    val inline = Json.obj("refs" -> Json.arr(function.id))
    save(server("vs-off", _.copy()).copy(enabled = false), server("vs-on", identity))(
      endpoint("/off", Json.obj("server_ref" -> "vs-off")),
      endpoint("/off-inline", Json.obj("server_ref" -> "vs-off") ++ inline),
      endpoint("/missing", Json.obj("server_ref" -> "vs-nowhere") ++ inline),
      route("/missing-sse", s"cp:${classOf[McpSseEndpoint].getName}", Json.obj("server_ref" -> "vs-nowhere") ++ inline),
      route("/missing-ws", s"cp:${classOf[McpWebsocketEndpoint].getName}", Json.obj("server_ref" -> "vs-nowhere") ++ inline),
      unified("/off-unified", "vs-off"),
      endpoint("/on", Json.obj("server_ref" -> "vs-on")),
      endpoint("/inline", inline),
    )
    Seq("/off", "/off-inline", "/missing", "/off-unified/mcp").foreach { path =>
      val resp = rpc(path, "tools/list")
      assertEquals(resp.status, 404, s"$path: ${resp.body}")
      assertEquals((resp.json \ "error").as[String], "not_found", path)
    }
    Seq("/missing-sse", "/missing-ws").foreach(path => assertEquals(client.call("GET", s"http://access.oto.tools:$port$path", Map.empty, None).awaitf(30.seconds).status, 404, path))
    // a plugin without a server is served as it is, a server once enabled too
    Seq("/on", "/inline").foreach(path => assert(callTool(path), path))
    save(server("vs-off", identity), server("vs-on", identity).copy(enabled = false))()
    assert(callTool("/off"))
    assertEquals(rpc("/on", "tools/list").status, 404)
  }

  test("a server that is disabled closes the connections opened before") {
    save(server("vs-ws", identity))(route("/ws", s"cp:${classOf[McpWebsocketEndpoint].getName}", Json.obj("server_ref" -> "vs-ws")))
    val received = new ConcurrentLinkedQueue[String]()
    val closed = new CompletableFuture[Integer]()
    val connection = HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(URI.create(s"ws://access.oto.tools:$port/ws"), new WebSocket.Listener {
      override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] = { received.add(data.toString); ws.request(1); null }
      override def onClose(ws: WebSocket, status: Int, reason: String): CompletionStage[?] = { closed.complete(status); null }
      override def onError(ws: WebSocket, error: Throwable): Unit = closed.completeExceptionally(error)
    }).get(30, TimeUnit.SECONDS)
    def send(id: Int, method: String): Unit = { connection.sendText(Json.obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method).stringify, true).get(10, TimeUnit.SECONDS); await(1.seconds) }
    send(1, "notifications/initialized")
    send(2, "tools/list")
    assertEquals(received.size(), 2, received.toString)
    assert(received.toString.contains(function.name), received.toString)
    assert(!closed.isDone)
    save(server("vs-ws", identity).copy(enabled = false))()
    send(3, "tools/list")
    closed.get(10, TimeUnit.SECONDS)
    assertEquals(received.size(), 2, received.toString)
  }

  test("a caller that did not sign in gets the open tools, resources and prompts, and no other one") {
    def doc(name: String) = McpStaticResource(uri = s"docs://$name", name = name, text = s"content of $name".some)
    def prompt(name: String) = McpStaticPrompt(name = name, messages = Seq(McpStaticPromptMessage(text = s"text of $name")))
    val other = function.copy(id = "tool-function_mcp_access_other", name = "get_my_flights")
    val (openApp, closedApp) = (McpApp(id = "mcp-app_access_open", name = "times", uri = "ui://access/times"), McpApp(id = "mcp-app_access_closed", name = "mine", uri = "ui://access/mine"))
    val upstream = McpConnector(id = "mcp-connector_access", enabled = true, name = "upstream", transport = McpConnectorTransport(
      kind = McpConnectorTransportKind.Http20260728, options = Json.obj("url" -> s"http://access.oto.tools:$port/upstream")))
    val group = "ai-gateway.extensions.cloud-apim.com"
    client.forEntity(group, "v1", "tool-functions").upsertEntity(other).awaitf(10.seconds)
    client.forEntity(group, "v1", "mcp-connectors").upsertEntity(upstream).awaitf(10.seconds)
    Seq(openApp, closedApp).foreach(a => client.forEntity(group, "v1", "mcp-apps").upsertEntity(a).awaitf(10.seconds))
    def mixed(id: String, passthrough: Boolean, f: McpProxyEndpointConfig => McpProxyEndpointConfig = identity) = server(id, c => f(oauth(c).copy(
      functionRefs = Seq(function.id, other.id), mcpRefs = Seq(upstream.id), publicTools = Seq(function.name), resourcesPassthrough = passthrough,
      resources = Seq(doc("open"), doc("closed")), prompts = Seq(prompt("hello"), prompt("secret")),
      appBindings = Seq(McpAppBinding(openApp.id, Seq(function.name)), McpAppBinding(closedApp.id, Seq(other.name))),
    )))
    def opened(c: McpProxyEndpointConfig) = McpProxyEndpointConfig.format.reads(c.json.as[JsObject] ++ Json.obj(
      "public_resources" -> Json.arr("open", "docs://up-open"), "public_prompts" -> Json.arr("hello", "up-hello"))).get
    save(mixed("vs-mixed", false), mixed("vs-mixed-open", false, opened), mixed("vs-mixed-relay", true, opened))(
      endpoint("/upstream", McpProxyEndpointConfig.default.copy(protocolVersion = "2026-07-28".some, resources = Seq(doc("up-open"), doc("up-closed")), prompts = Seq(prompt("up-hello"), prompt("up-secret"))).json.as[JsObject]),
      endpoint("/mixed", Json.obj("server_ref" -> "vs-mixed")),
      endpoint("/mixed-open", Json.obj("server_ref" -> "vs-mixed-open")),
      endpoint("/mixed-relay", Json.obj("server_ref" -> "vs-mixed-relay")),
    )
    val signedIn = "for-us".some
    def listed(path: String, kind: String, token: Option[String]) = (rpc(path, s"$kind/list", token = token).json \ "result" \ kind).as[Seq[JsObject]].map(_.select("name").asString).toSet
    def read(path: String, token: Option[String]) = Seq("open", "closed", "up-open", "up-closed").filter(n => rpc(path, "resources/read", Json.obj("uri" -> s"docs://$n"), token).body.contains(s"content of $n"))
    def got(path: String, token: Option[String]) = Seq("hello", "secret", "up-hello", "up-secret").filter(n => rpc(path, "prompts/get", Json.obj("name" -> n), token).body.contains(s"text of $n"))
    def apps(path: String, token: Option[String]) = Seq(openApp, closedApp).filter(a => rpc(path, "resources/read", Json.obj("uri" -> a.uri), token).body.contains("contents")).map(_.name)
    def capabilities(path: String, token: Option[String]) = (rpc(path, "initialize", Json.obj("protocolVersion" -> "2025-11-25"), token).json \ "result" \ "capabilities").as[JsObject].keys.toSet

    assertEquals(listed("/mixed", "tools", None), Set(function.name))
    // the app of the open tool is what a client shows it with
    assertEquals(listed("/mixed", "resources", None), Set("times"))
    assertEquals(apps("/mixed", None), Seq("times"))
    assertEquals(read("/mixed", None), Seq.empty[String])
    assertEquals(listed("/mixed", "prompts", None), Set.empty[String])
    assertEquals(got("/mixed", None), Seq.empty[String])
    assert(!capabilities("/mixed", None).contains("prompts"))
    Seq("/mixed-open", "/mixed-relay").foreach { path =>
      assertEquals(listed(path, "resources", None), Set("open", "up-open", "times"), path)
      assertEquals(read(path, None), Seq("open", "up-open"), path)
      assertEquals(listed(path, "prompts", None), Set("hello", "up-hello"), path)
      assertEquals(got(path, None), Seq("hello", "up-hello"), path)
      assert(Set("tools", "resources", "prompts").subsetOf(capabilities(path, None)), path)
    }
    // nothing changes for the others
    Seq("/mixed", "/mixed-open", "/mixed-relay").foreach { path =>
      assertEquals(listed(path, "resources", signedIn), Set("open", "closed", "up-open", "up-closed", "times", "mine"), path)
      assertEquals(read(path, signedIn), Seq("open", "closed", "up-open", "up-closed"), path)
      assertEquals(got(path, signedIn), Seq("hello", "secret", "up-hello", "up-secret"), path)
      assertEquals(apps(path, signedIn), Seq("times", "mine"), path)
      assert(Set("tools", "resources", "prompts").subsetOf(capabilities(path, signedIn)), path)
    }
  }

  test("in meta mode, a caller that did not sign in only finds and calls the open tools") {
    val group = "ai-gateway.extensions.cloud-apim.com"
    val other = function.copy(id = "tool-function_mcp_access_closed", name = "get_my_flights")
    val upstream = McpConnector(id = "mcp-connector_access_tools", enabled = true, name = "flights", transport = McpConnectorTransport(
      kind = McpConnectorTransportKind.Http20260728, options = Json.obj("url" -> s"http://access.oto.tools:$port/upstream-tools")))
    client.forEntity(group, "v1", "tool-functions").upsertEntity(other).awaitf(10.seconds)
    client.forEntity(group, "v1", "mcp-connectors").upsertEntity(upstream).awaitf(10.seconds)
    def meta(id: String, open: String*) = server(id, c => oauth(c).copy(functionRefs = Seq.empty, mcpRefs = Seq(upstream.id), exposeAsMeta = true, publicTools = open))
    save(meta("vs-meta-closed", function.name), meta("vs-meta-open", function.name, "execute", "list_tools", "search_tools"))(
      endpoint("/upstream-tools", McpProxyEndpointConfig.default.copy(protocolVersion = "2026-07-28".some, functionRefs = Seq(function.id, other.id)).json.as[JsObject]),
      endpoint("/meta-closed", Json.obj("server_ref" -> "vs-meta-closed")),
      endpoint("/meta-open", Json.obj("server_ref" -> "vs-meta-open")),
    )
    def names(json: JsValue) = json.as[Seq[JsObject]].map(_.select("name").asString).toSet
    def tools(path: String, token: Option[String]) = names((rpc(path, "tools/list", token = token).json \ "result" \ "tools").as[JsValue])
    def ask(tool: String, arguments: JsObject, token: Option[String]) =
      Json.parse((rpc("/meta-open", "tools/call", Json.obj("name" -> tool, "arguments" -> arguments), token).json \ "result" \ "content" \ 0 \ "text").as[String])
    def executed(token: Option[String]) = Seq(function.name, other.name).filter { tool =>
      ask("execute", Json.obj("calls" -> Json.arr(Json.obj("name" -> "it", "server" -> "flights", "tool" -> tool, "arguments" -> "{}"))), token).stringify.contains("13h")
    }
    // the meta tools are tools of the server: it opens them by their names too
    assertEquals(tools("/meta-closed", None), Set.empty[String])
    assertEquals(tools("/meta-open", None), Set("execute", "list_tools", "search_tools"))
    val (search, list) = (Json.obj("query" -> "flight", "servers" -> Json.arr()), Json.obj("server" -> "flights"))
    val signedIn = "for-us".some
    assertEquals(names(ask("list_tools", list, signedIn)), Set(function.name, other.name))
    assertEquals(names(ask("search_tools", search, signedIn)), Set(function.name, other.name))
    assertEquals(executed(signedIn), Seq(function.name, other.name))
    assertEquals(names(ask("list_tools", list, None)), Set(function.name))
    assertEquals(names(ask("search_tools", search, None)), Set(function.name))
    assertEquals(executed(None), Seq(function.name))
  }

  test("a restriction that can not be read is refused when it is saved, and closes what it is written for") {
    val group = "ai-gateway.extensions.cloud-apim.com"
    val base = server("vs-readable", identity).json.as[JsObject]
    def withConfig(fields: (String, JsValue)*) = base ++ Json.obj("config" -> (base.select("config").as[JsObject] ++ JsObject(fields)))
    Seq(
      withConfig("tool_scopes" -> Json.obj("a" -> Json.arr("x"), "b" -> 12)) -> "tool_scopes.b",
      withConfig("tool_rate_limits" -> Json.obj("a" -> "often")) -> "tool_rate_limits.a",
      withConfig("exclude_functions" -> Json.arr("[")) -> "exclude_functions[0]",
      withConfig("allow_rules" -> Json.obj("tool_rules" -> Json.obj("a" -> Json.arr(Json.obj("path" -> "$.b"))))) -> "allow_rules.tool_rules.a[0]",
    ).foreach { case (json, field) =>
      val refused = admin("POST", group, "mcp-virtual-servers", "", Some(json))
      assertEquals(refused.status, 400, refused.body)
      assert(refused.body.contains(field), refused.body)
    }
    // a list for a tool, a text for another
    val saved = admin("POST", group, "mcp-virtual-servers", "", Some(withConfig("tool_scopes" -> Json.obj("a" -> Json.arr("x"), "b" -> "x,y"))))
    assertEquals(saved.status, 201, saved.body)
    assertEquals((saved.json \ "config" \ "tool_scopes").as[Map[String, Seq[String]]], Map("a" -> Seq("x"), "b" -> Seq("x", "y")))

    val connector = McpConnector(id = "mcp-connector_readable", enabled = true, name = "readable").json.as[JsObject]
    val refused = admin("POST", group, "mcp-connectors", "", Some(connector ++ Json.obj("disallow_rules" -> Json.obj("tool_rules" -> Json.obj("a" -> Json.arr("b"))))))
    assertEquals(refused.status, 400, refused.body)
    assert(refused.body.contains("disallow_rules.tool_rules.a[0]"), refused.body)
    assertEquals(admin("POST", group, "mcp-connectors", "", Some(connector)).status, 201)

    // the options of the plugin are not saved with the server
    save()(
      endpoint("/closed-scope", Json.obj("refs" -> Json.arr(function.id), "tool_scopes" -> Json.obj(function.name -> 12, "other" -> Json.arr("x")))),
      endpoint("/closed-limit", Json.obj("refs" -> Json.arr(function.id), "tool_rate_limits" -> Json.obj(function.name -> "often"))),
    )
    assert(!rpc("/closed-scope", "tools/list").body.contains(function.name))
    assert(!rpc("/closed-scope", "tools/call", Json.obj("name" -> function.name, "arguments" -> Json.obj())).body.contains("13h"))
    assert(!callTool("/closed-limit"))
  }

  test("the rate limit of a tool is counted per server and per caller") {
    val limits = Map(function.name -> 1L)
    save(
      server("vs-limited", _.copy(toolRateLimits = limits)),
      server("vs-limited-too", _.copy(toolRateLimits = limits)),
      server("vs-limited-oauth", c => oauth(c).copy(toolRateLimits = limits)),
    )(
      endpoint("/limited", Json.obj("server_ref" -> "vs-limited")),
      unified("/limited-unified", "vs-limited"),
      endpoint("/limited-too", Json.obj("server_ref" -> "vs-limited-too")),
      endpoint("/limited-oauth", Json.obj("server_ref" -> "vs-limited-oauth")),
    )
    // the window is the minute of the clock: not started at the end of one
    val left = 60000L - System.currentTimeMillis() % 60000L
    if (left < 20000L) await((left + 500L).millis)
    def from(ip: String) = Map("X-Forwarded-For" -> ip)

    // callers nobody knows: each address has its own count, on this server only, wherever it is served
    assert(callTool("/limited", headers = from("10.1.1.1")))
    assert(!callTool("/limited", headers = from("10.1.1.1")))
    assert(!callTool("/limited-unified/mcp", headers = from("10.1.1.1")))
    assert(callTool("/limited", headers = from("10.1.1.2")))
    assert(callTool("/limited-too", headers = from("10.1.1.1")))

    // another token of the same user, or of the same application, is the same caller
    assert(callTool("/limited-oauth", "for-us".some))
    assert(!callTool("/limited-oauth", "for-us-again".some))
    assert(callTool("/limited-oauth", "for-alice".some))
    assert(callTool("/limited-oauth", "for-an-app".some))
    assert(!callTool("/limited-oauth", "for-an-app".some))
  }
}
