package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.GuardrailItem
import com.cloud.apim.otoroshi.extensions.aigateway.entities.*
import otoroshi.models.EntityLocation
import otoroshi.next.models.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{McpProxyEndpointConfig, McpRespEndpoint, McpZeroTrustConfig, OpenAiCompatApi}
import play.api.libs.json.{JsObject, JsValue, Json}
import play.api.libs.ws.WSResponse
import reactor.core.publisher.Mono

import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.concurrent.duration.{DurationInt, DurationLong}

// Who an MCP server answers to, and who its rate limits count: the same on its own endpoint and on the unified api.
class McpServerAccessSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  private val AuthModuleId = "auth_mod_mcp_access"
  private val basic = Base64.getEncoder.encodeToString("admin-api-apikey-id:admin-api-apikey-secret".getBytes(StandardCharsets.UTF_8))

  // what the identity provider says of each opaque token
  private def introspected(token: String): JsObject = token match {
    case "for-us"        => Json.obj("active" -> true, "sub" -> "bob", "aud" -> "http://access.oto.tools")
    case "for-us-again"  => Json.obj("active" -> true, "sub" -> "bob", "aud" -> Json.arr("account", "http://access.oto.tools"))
    case "for-alice"     => Json.obj("active" -> true, "sub" -> "alice", "aud" -> "http://access.oto.tools")
    case "for-an-app"    => Json.obj("active" -> true, "client_id" -> "an-app", "aud" -> "http://access.oto.tools")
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
      endpoint("/any-audience", Json.obj("server_ref" -> "vs-any-audience")),
    )
    Seq("for-us", "for-us-again").foreach(t => assertEquals(rpc("/audience", "tools/list", token = t.some).status, 200, t))
    Seq("for-others", "for-nobody", "unknown").foreach(t => assertEquals(rpc("/audience", "tools/list", token = t.some).status, 401, t))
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
