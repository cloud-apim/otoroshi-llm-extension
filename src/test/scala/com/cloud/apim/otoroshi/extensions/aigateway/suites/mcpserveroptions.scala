package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.entities.*
import otoroshi.models.{ApiKey, EntityLocation, RouteIdentifier}
import otoroshi.next.models.*
import otoroshi.next.plugins.NgApikeyCallsConfig
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{McpAppBinding, McpConnectorExposure, McpOAuthFilterUtils, McpProxyEndpointConfig, McpRespEndpoint}
import play.api.libs.json.{JsObject, Json}
import play.api.libs.ws.WSResponse
import reactor.core.publisher.Mono

import java.util.UUID
import scala.concurrent.duration.DurationInt

// The options a virtual server got for MCP Studio: neutral when they are not set, the json of a server written
// without them staying the json it always was.
class McpServerOptionsSuite extends munit.FunSuite {

  // what a config wrote before these options existed
  private val historicalKeys = Set(
    "server_ref", "name", "version", "enforce_oauth", "validate_audience", "opaque_token", "use_introspection",
    "tool_scopes", "tool_cache_ttls", "tool_rate_limits", "auth_module_ref", "auth_prm_url", "refs", "mcp_refs",
    "expose_as_meta", "meta_semantic_search", "emit_audit_events", "include_functions", "exclude_functions",
    "include_resources", "exclude_resources", "include_resource_templates", "exclude_resource_templates",
    "include_resource_template_uris", "exclude_resource_template_uris", "include_prompts", "exclude_prompts",
    "allow_rules", "disallow_rules", "resources", "resource_fetch_allowed_hosts", "prompts", "overlays", "zero_trust",
    "protocol_version", "cache_ttl_ms",
  )

  test("a config without the new options writes the json it always wrote") {
    val json = McpProxyEndpointConfig.default.copy(name = Some("x"), mcpRefs = Seq("c1")).json.as[JsObject]
    assertEquals(json.keys.toSet, historicalKeys)
    val reread = McpProxyEndpointConfig.format.reads(json).get
    assertEquals(reread.json, json)
    assertEquals(reread.instructions, None)
    assertEquals(reread.connectorOptions, Map.empty[String, McpConnectorExposure])
    assertEquals(reread.structuredResults, false)
    assertEquals(reread.resourcesPassthrough, false)
    assertEquals(reread.appBindings, Seq.empty[McpAppBinding])
  }

  test("the new options are written when set, and read back") {
    val config = McpProxyEndpointConfig.default.copy(
      instructions = Some("use search first"),
      connectorOptions = Map("c1" -> McpConnectorExposure(prefix = Some("gh__"), rename = Map("a" -> "b"), tools = Some(Seq("a")))),
      structuredResults = true,
      resourcesPassthrough = true,
      capturePayloads = true,
      appBindings = Seq(McpAppBinding("mcp-app_1", Seq("get_forecast"))),
      chatgptCompat = true,
      publicTools = Seq("get_open_times"),
      publicResources = Seq("docs://open/.*"),
      publicPrompts = Seq("hello"),
      allowedAudiences = Seq("account"),
      auditHttpRequest = true,
    )
    val json = config.json.as[JsObject]
    assertEquals(json.keys.toSet, historicalKeys ++ Set("instructions", "connector_options", "structured_results", "resources_passthrough", "capture_payloads", "app_bindings", "chatgpt_compat", "public_tools", "public_resources", "public_prompts", "allowed_audiences", "audit_http_request"))
    assertEquals(McpProxyEndpointConfig.format.reads(json).get, config)
  }

  test("an inline config of a route overrides the new options of its server like the other fields") {
    val base = McpProxyEndpointConfig.default.copy(instructions = Some("base"), connectorOptions = Map("c1" -> McpConnectorExposure(prefix = Some("a__"))))
    val merged = base.overriddenBy(McpProxyEndpointConfig.default.copy(connectorOptions = Map("c2" -> McpConnectorExposure(prefix = Some("b__"))), structuredResults = true))
    assertEquals(merged.instructions, Some("base"))
    assertEquals(merged.connectorOptions.keySet, Set("c1", "c2"))
    assertEquals(merged.structuredResults, true)
    assertEquals(merged.resourcesPassthrough, false)
    assertEquals(base.overriddenBy(McpProxyEndpointConfig.default.copy(instructions = Some("route"))).instructions, Some("route"))
    val withApps = base.copy(appBindings = Seq(McpAppBinding("a1", Seq("t1"))))
    assertEquals(withApps.overriddenBy(McpProxyEndpointConfig.default).appBindings, Seq(McpAppBinding("a1", Seq("t1"))))
    assertEquals(withApps.overriddenBy(McpProxyEndpointConfig.default.copy(appBindings = Seq(McpAppBinding("a2")))).appBindings, Seq(McpAppBinding("a2")))
  }

  test("an app is one html document: its own stylesheets and scripts inline, the bridge with them, nothing else fetched") {
    val app = McpApp(
      id = "mcp-app_1", name = "Forecast", uri = "ui://weather/forecast",
      files = Map(
        "index.html" -> "<html><head><link rel=\"stylesheet\" href=\"css/style.css\"><link rel=\"icon\" href=\"icon.png\"><script src=\"mcp-app-bridge.js\"></script></head><body><script type=\"module\" src=\"app.js\"></script><script src=\"https://cdn.example.com/x.js\"></script></body></html>",
        "css/style.css" -> "body { margin: 0; }",
        "app.js" -> "const tag = '</script>'; console.log($1);",
      ),
    )
    val html = McpApp.render(app)
    assert(html.contains("<style>\nbody { margin: 0; }\n</style>"), html)
    assert(html.contains("<link rel=\"icon\" href=\"icon.png\">"), html)
    assert(html.contains("<script type=\"module\">\nconst tag = '<\\/script>'; console.log($1);\n</script>"), html)
    assert(html.contains("window.mcpApp"), html)
    assert(html.contains("<script src=\"https://cdn.example.com/x.js\"></script>"), html)
    assert(McpApp.render(app.copy(entry = "main.html")).contains("has no main.html file"))
    // an app may bring its own bridge
    assert(McpApp.render(app.copy(files = app.files + ("mcp-app-bridge.js" -> "/* mine */"))).contains("/* mine */"))
    assertEquals((app.toolMeta \ "ui" \ "resourceUri").as[String], "ui://weather/forecast")
    assertEquals((app.copy(openaiCompat = true).toolMeta \ "openai/outputTemplate").as[String], "ui://weather/forecast")
    assertEquals(app.uiMeta, Json.obj())
    assertEquals(app.copy(csp = McpAppCsp(connectDomains = Seq("https://api.example.com")), prefersBorder = Some(false)).uiMeta,
      Json.obj("csp" -> Json.obj("connectDomains" -> Json.arr("https://api.example.com")), "prefersBorder" -> false))
    assertEquals(McpApp.format.reads(app.json).get, app)
  }

  test("for ChatGPT, a tool says how it is authenticated, and a missing scope answers the OAuth challenge") {
    val tool = Json.obj("name" -> "list_claims", "_meta" -> Json.obj("ui" -> Json.obj("resourceUri" -> "ui://a/b")))
    val plain = McpProxyEndpointConfig.default
    assertEquals(plain.withSecuritySchemes(tool), tool)
    val public = plain.copy(chatgptCompat = true)
    assertEquals((public.withSecuritySchemes(tool) \ "securitySchemes").as[Seq[JsObject]], Seq(Json.obj("type" -> "noauth")))
    val oauth = public.copy(enforceOAuth = true, toolScopes = Map("list_claims" -> Seq("claims:read"), "*" -> Seq("profile")), authPrmUrl = Some("https://claims.example.com/.well-known/oauth-protected-resource"))
    val listed = oauth.withSecuritySchemes(tool)
    assertEquals((listed \ "securitySchemes").as[Seq[JsObject]], Seq(Json.obj("type" -> "oauth2", "scopes" -> Json.arr("claims:read"))))
    assertEquals((listed \ "_meta" \ "securitySchemes").as[Seq[JsObject]], (listed \ "securitySchemes").as[Seq[JsObject]])
    assertEquals((listed \ "_meta" \ "ui" \ "resourceUri").as[String], "ui://a/b")
    assertEquals(oauth.requiredScopes("other"), Seq("profile"))
    val refused = oauth.insufficientScope("list_claims")
    assertEquals(refused.select("isError").as[Boolean], true)
    val challenge = (refused \ "_meta" \ "mcp/www_authenticate" \ 0).as[String]
    assert(challenge.startsWith("Bearer resource_metadata=\"https://claims.example.com/.well-known/oauth-protected-resource\""), challenge)
    assert(challenge.contains("error=\"insufficient_scope\""), challenge)
    assert(challenge.contains("scope=\"claims:read\""), challenge)
  }

  test("a hybrid server opens some tools to the callers that did not sign in, and only on a server enforcing OAuth2") {
    val signedIn = TypedMap.empty.put(McpOAuthFilterUtils.McpUserAuthTokenKey -> "token", McpOAuthFilterUtils.McpGrantedScopesKey -> Set("tickets:read"))
    val base = McpProxyEndpointConfig.default.copy(enforceOAuth = true, toolScopes = Map("get_my_tickets" -> Seq("tickets:read")))
    // without open tools: as before
    assertEquals(base.hybrid, false)
    assertEquals(base.anonymous(TypedMap.empty), false)
    assertEquals(McpProxyEndpointConfig.default.copy(publicTools = Seq("x")).hybrid, false)
    val hybrid = base.copy(publicTools = Seq("get_open_.*"))
    assertEquals(hybrid.hybrid, true)
    assertEquals(hybrid.anonymous(TypedMap.empty), true)
    assertEquals(hybrid.anonymous(signedIn), false)
    assertEquals(hybrid.toolAllowedFor("get_open_times", TypedMap.empty), true)
    assertEquals(hybrid.toolAllowedFor("get_my_tickets", TypedMap.empty), false)
    assertEquals(hybrid.toolAllowedFor("get_my_tickets", signedIn), true)
    assertEquals(hybrid.toolAllowedFor("get_my_tickets", TypedMap.empty.put(McpOAuthFilterUtils.McpUserAuthTokenKey -> "token")), false)
    val compat = hybrid.copy(chatgptCompat = true)
    def schemes(name: String) = (compat.withSecuritySchemes(Json.obj("name" -> name)) \ "securitySchemes").as[Seq[JsObject]].map(_.select("type").asString)
    assertEquals(schemes("get_open_times"), Seq("noauth", "oauth2"))
    assertEquals(schemes("get_my_tickets"), Seq("oauth2"))
    val anonymousChallenge = (compat.insufficientScope("get_my_tickets", signedIn = false) \ "_meta" \ "mcp/www_authenticate" \ 0).as[String]
    assert(!anonymousChallenge.contains("insufficient_scope"), anonymousChallenge)
    assertEquals(McpProxyEndpointConfig.format.reads(hybrid.json).get.publicTools, Seq("get_open_.*"))
  }

  test("a hybrid server opens the resources and the prompts it names, and no other one") {
    given env: otoroshi.env.Env = null // no app is bound
    val signedIn = TypedMap.empty.put(McpOAuthFilterUtils.McpUserAuthTokenKey -> "token")
    val closed = McpProxyEndpointConfig.default.copy(enforceOAuth = true, publicTools = Seq("get_open_.*"))
    assertEquals(closed.resourceAllowedFor("readme", "docs://readme", TypedMap.empty), false)
    assertEquals(closed.promptAllowedFor("hello", TypedMap.empty), false)
    assertEquals(closed.resourceAllowedFor("readme", "docs://readme", signedIn), true)
    assertEquals(closed.promptAllowedFor("hello", signedIn), true)
    val open = McpProxyEndpointConfig.default.copy(enforceOAuth = true, publicResources = Seq("readme", "docs://open/.*"), publicPrompts = Seq("hello"))
    assertEquals(open.hybrid, true)
    assertEquals(open.toolAllowedFor("get_open_times", TypedMap.empty), false)
    assertEquals(open.resourceAllowedFor("readme", "docs://readme", TypedMap.empty), true)
    assertEquals(open.resourceAllowedFor("a guide", "docs://open/{guide}", TypedMap.empty), true)
    assertEquals(open.resourceAllowedFor("a guide", "docs://closed/guide", TypedMap.empty), false)
    assertEquals(open.promptAllowedFor("hello", TypedMap.empty), true)
    assertEquals(open.promptAllowedFor("hello_all", TypedMap.empty), false)
    // the lists of the route, when it has some
    assertEquals(open.overriddenBy(McpProxyEndpointConfig.default).publicResources, open.publicResources)
    assertEquals(open.overriddenBy(McpProxyEndpointConfig.default.copy(publicPrompts = Seq("bye"))).publicPrompts, Seq("bye"))
    // without OAuth2, nothing is closed
    assertEquals(open.copy(enforceOAuth = false).resourceAllowedFor("other", "docs://other", TypedMap.empty), true)
  }

  private def read(json: JsObject): McpProxyEndpointConfig = McpProxyEndpointConfig.format.reads(json).get

  test("the scopes and the rate limits of the tools are read one by one, an unreadable one closes its tool") {
    val scoped = read(Json.obj("tool_scopes" -> Json.obj("a" -> Json.arr("x", "y"), "b" -> "x, z", "c" -> 12, "d" -> Json.arr())))
    assertEquals(scoped.toolScopes("a"), Seq("x", "y"))
    assertEquals(scoped.toolScopes("b"), Seq("x", "z"))
    def allowed(config: McpProxyEndpointConfig, granted: String*) = Seq("a", "b", "c", "d", "e").filter(config.toolAllowedForScopes(_, granted.toSet))
    assertEquals(allowed(scoped), Seq("d", "e"))
    assertEquals(allowed(scoped, "x", "y", "z"), Seq("a", "b", "d", "e"))
    // no scope opens it, not even one written like the one it was given
    assertEquals(allowed(scoped, scoped.toolScopes("c")*), Seq("d", "e"))
    assertEquals(scoped.requiredScopes("c"), Seq.empty[String])
    assertEquals(allowed(read(Json.obj("tool_scopes" -> "a:x")), "x"), Seq.empty[String])
    // written back, it stays closed
    assertEquals(allowed(read(scoped.json.as[JsObject]), "x", "y", "z"), Seq("a", "b", "d", "e"))
    // what a form leaves when nothing was written
    Seq(Json.obj(), Json.obj("tool_scopes" -> Json.obj()), Json.obj("tool_scopes" -> ""), Json.obj("tool_scopes" -> play.api.libs.json.JsNull))
      .foreach(json => assertEquals(read(json).toolScopes, Map.empty[String, Seq[String]]))

    val limited = read(Json.obj("tool_rate_limits" -> Json.obj("a" -> 10, "b" -> "20", "c" -> "often", "d" -> 0)))
    assertEquals(limited.toolRateLimits, Map("a" -> 10L, "b" -> 20L, "c" -> McpRestrictions.UnreadableLimit, "d" -> 0L))
  }

  test("the lists of names are read one by one, an unreadable pattern includes nothing and excludes everything") {
    given env: otoroshi.env.Env = null // no rule is evaluated
    def exposed(json: JsObject) = Seq("get_a", "get_b", "drop_a").filter(read(json).exposesFunction(_, Json.obj()))
    assertEquals(exposed(Json.obj()), Seq("get_a", "get_b", "drop_a"))
    assertEquals(exposed(Json.obj("include_functions" -> "get_.*")), Seq("get_a", "get_b"))
    assertEquals(exposed(Json.obj("include_functions" -> Json.arr("get_a", 12))), Seq("get_a"))
    assertEquals(exposed(Json.obj("include_functions" -> Json.arr(12))), Seq.empty[String])
    assertEquals(exposed(Json.obj("include_functions" -> Json.obj("name" -> "get_a"))), Seq.empty[String])
    assertEquals(exposed(Json.obj("include_functions" -> Json.arr("get_a", "["))), Seq("get_a"))
    assertEquals(exposed(Json.obj("exclude_functions" -> Json.arr("drop_.*", 12))), Seq.empty[String])
    assertEquals(exposed(Json.obj("exclude_functions" -> Json.arr("["))), Seq.empty[String])
    assertEquals(exposed(Json.obj("include_functions" -> Json.arr("*"))), Seq("get_a", "get_b", "drop_a"))
    val connector = McpConnector.format.reads(Json.obj("id" -> "c", "name" -> "c", "include_functions" -> Json.arr("get_a", 12))).get
    assertEquals(Seq("get_a", "get_b").filter(connector.allowsTool(_, Json.obj())), Seq("get_a"))
    // the server is asked too, on top of the connector
    val served = read(Json.obj("include_functions" -> Json.arr("get_b"))).applyFiltersTo(connector)
    assertEquals(Seq("get_a", "get_b").filter(served.allowsTool(_, Json.obj())), Seq.empty[String])
    assertEquals(served.json, connector.json)
  }

  test("a condition that can not be read lets nobody through, and stops everybody") {
    given env: otoroshi.env.Env = null // only the conditions that can not be read are evaluated
    val ctx = Json.obj()
    def rules(json: play.api.libs.json.JsValue) = McpConnectorRules.format.reads(json).get.toolRules
    val unreadable = Seq(
      Json.obj("tool_rules" -> Json.obj("*" -> Json.arr(Json.obj("path" -> "$.a")))),
      Json.obj("tool_rules" -> Json.obj("*" -> Json.arr(Json.obj("value" -> "a")))),
      Json.obj("tool_rules" -> Json.obj("*" -> Json.arr(Json.obj("path" -> "$.a['b", "value" -> "a")))),
      Json.obj("tool_rules" -> Json.obj("*" -> Json.arr("$.a"))),
      Json.obj("tool_rules" -> Json.obj("*" -> Json.obj("path" -> "$.a", "value" -> "a"))),
      Json.obj("tool_rules" -> Json.arr(Json.obj("path" -> "$.a", "value" -> "a"))),
      Json.arr("tool_rules"),
    )
    unreadable.foreach { json =>
      assertEquals(rules(json).allows("get_a", ctx), false, json.toString)
      assertEquals(rules(json).refuses("get_a", ctx), true, json.toString)
      // written as it was, for who comes to correct it
      val written = McpConnectorRules.format.reads(json).get.json
      assertEquals(rules(written).allows("get_a", ctx), false, written.toString)
    }
    assertEquals((McpConnectorRules.format.reads(unreadable.head).get.json \ "tool_rules" \ "*" \ 0).as[JsObject], Json.obj("path" -> "$.a"))
    // without a rule, and with a rule without conditions, as before
    Seq(Json.obj(), Json.obj("tool_rules" -> Json.obj()), Json.obj("tool_rules" -> play.api.libs.json.JsNull)).foreach { json =>
      assertEquals(rules(json).allows("get_a", ctx), true)
      assertEquals(rules(json).refuses("get_a", ctx), false)
    }
    val empty = rules(Json.obj("tool_rules" -> Json.obj("get_a" -> Json.arr())))
    assertEquals((empty.allows("get_a", ctx), empty.refuses("get_a", ctx)), (true, true))
  }

  test("the restrictions that can not be read are named") {
    val condition = Json.obj("path" -> "$.a", "value" -> "b")
    val fine = Json.obj(
      "include_functions" -> Json.arr("get_.*", "*"), "exclude_prompts" -> "drop",
      "tool_scopes" -> Json.obj("a" -> Json.arr("x"), "b" -> "x,y"), "tool_rate_limits" -> Json.obj("a" -> 10, "b" -> "20"),
      "allow_rules" -> Json.obj("tool_rules" -> Json.obj("*" -> Json.arr(condition))), "disallow_rules" -> Json.obj(),
    )
    assertEquals(McpRestrictions.unreadable(fine), Seq.empty[String])
    assertEquals(McpRestrictions.unreadable(McpProxyEndpointConfig.default.json), Seq.empty[String])
    assertEquals(McpRestrictions.unreadable(read(fine).json), Seq.empty[String])
    val wrong = Json.obj(
      "include_functions" -> Json.arr("get_.*", "[", 12), "exclude_prompts" -> 3,
      "tool_scopes" -> Json.obj("a" -> Json.arr("x"), "b" -> 1), "tool_rate_limits" -> Json.obj("a" -> "often"),
      "allow_rules" -> Json.obj("tool_rules" -> Json.obj("*" -> Json.arr(condition, Json.obj("path" -> "$.a"))), "tools_rules" -> Json.obj()), "disallow_rules" -> Json.arr(condition),
    )
    val fields = Seq("include_functions[1]", "include_functions[2]", "exclude_prompts[0]", "tool_scopes.b", "tool_rate_limits.a", "allow_rules.tool_rules.*[1]", "allow_rules.tools_rules", "disallow_rules")
    assertEquals(McpRestrictions.unreadable(wrong).toSet, fields.toSet)
    McpRestrictions.validateJson(wrong) match {
      case Left(error) => fields.foreach(f => assert(error.contains(s"'$f'"), error))
      case Right(_)    => fail("not refused")
    }
    // still named once read and written
    assert(McpRestrictions.unreadable(read(wrong).json).toSet.contains("tool_scopes.b"))
  }

  test("an audience names a server by its url, or by the one of a parent path") {
    val url = "https://mcp.example.com/flights/mcp"
    Seq(
      url, s"$url/", "https://mcp.example.com/flights", "https://mcp.example.com", "https://mcp.example.com/", "https://MCP.example.com:443/flights", "HTTPS://mcp.example.com",
    ).foreach(aud => assert(McpOAuthFilterUtils.audienceNames(aud, url), aud))
    Seq(
      "https://mcp.example.co", "https://", "https", "", "https://mcp.example.com/fli", "https://mcp.example.com/flights/mcp/other", "https://mcp.example.com.other.org",
      "http://mcp.example.com/flights", "https://mcp.example.com:8443/flights", "https://example.com", "https://user@mcp.example.com/", "https://mcp.example.com/flights?a=b",
      "mcp.example.com", "//mcp.example.com/flights", "/flights", "account",
    ).foreach(aud => assert(!McpOAuthFilterUtils.audienceNames(aud, url), aud))
    assert(McpOAuthFilterUtils.audienceNames("http://mcp.oto.tools:9999", "http://mcp.oto.tools:9999/mcp"))
    assert(!McpOAuthFilterUtils.audienceNames("http://mcp.oto.tools", "http://mcp.oto.tools:9999/mcp"))
  }

  test("the metrics of a method are the ones of a method the servers know") {
    import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.McpAuditHelper.metricNameOf
    assertEquals(metricNameOf("tools/call"), "tools.call")
    assertEquals(metricNameOf("resources/templates/list"), "resources.templates.list")
    assertEquals(metricNameOf("notifications/initialized"), "notifications.initialized")
    assertEquals((1 to 50).map(i => metricNameOf(s"tools/call$i")).toSet, Set("other"))
    assertEquals(Seq("", "--", "notifications/anything", "TOOLS/CALL").map(metricNameOf).toSet, Set("other"))
  }

  test("an url written for every host a server answers on, and only when it says so") {
    import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.McpHostTemplate
    assertEquals(McpHostTemplate.resolve("https://a.example.com/mcp", "http", "b.example.com"), "https://a.example.com/mcp")
    assertEquals(McpHostTemplate.resolve("{scheme}://{host}/mcp", "https", "mcp.example.com"), "https://mcp.example.com/mcp")
    assertEquals(McpHostTemplate.resolve("{scheme}://{host}/s/.well-known/oauth-protected-resource", "http", "x.oto.tools:9999"), "http://x.oto.tools:9999/s/.well-known/oauth-protected-resource")
  }

  test("what a client says of a call: ChatGPT names its end user, its conversation, its organization and its locale") {
    import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{ClientHints, McpAuditHelper}
    val params = Json.obj("name" -> "x", "_meta" -> Json.obj(
      "openai/subject" -> "v1/abc", "openai/session" -> "v1/conv-1", "openai/organization" -> "org-1", "openai/locale" -> "fr-FR",
      "openai/userLocation" -> Json.obj("city" -> "Niort", "latitude" -> 46.3),
    ))
    assertEquals(ClientHints.of(params), Json.obj("client_subject" -> "v1/abc", "client_session" -> "v1/conv-1", "client_organization" -> "org-1", "client_locale" -> "fr-FR"))
    // the older clients of ChatGPT, and nothing for the others
    assertEquals(ClientHints.of(Json.obj("_meta" -> Json.obj("webplus/i18n" -> "en-US"))), Json.obj("client_locale" -> "en-US"))
    assertEquals(ClientHints.of(Json.obj("name" -> "x")), Json.obj())
    // in the audit event, the location is never kept
    val identity = McpAuditHelper.identityOf(Json.obj("method" -> "tools/call", "params" -> params), TypedMap.empty)
    assertEquals(identity.select("client_session").asString, "v1/conv-1")
    assert(!identity.stringify.contains("Niort"))
    // and what a connector forwarding them sends
    val attrs = TypedMap.empty.put(ClientHints.Key -> ClientHints.of(params), otoroshi.plugins.Keys.SnowFlakeKey -> "req-1")
    assertEquals(ClientHints.upstreamHeaders(attrs), Map("x-openai-subject" -> "v1/abc", "x-openai-session" -> "v1/conv-1", "x-openai-organization" -> "org-1", "x-request-id" -> "req-1"))
    assertEquals(ClientHints.upstreamMeta(attrs), Json.obj("openai/subject" -> "v1/abc", "openai/session" -> "v1/conv-1", "openai/organization" -> "org-1", "openai/locale" -> "fr-FR"))
    assertEquals(ClientHints.upstreamHeaders(TypedMap.empty), Map.empty[String, String])
  }

  test("a connector writes the json it always wrote until it forwards the hints of its clients") {
    val connector = McpConnector.format.reads(Json.obj("id" -> "c1", "name" -> "c1")).get
    assertEquals(connector.forwardClientHints, false)
    assert(!connector.json.as[JsObject].keys.contains("forward_client_hints"))
    val forwarding = connector.copy(forwardClientHints = true)
    assertEquals(forwarding.json.select("forward_client_hints").as[Boolean], true)
    assertEquals(McpConnector.format.reads(forwarding.json).get.forwardClientHints, true)
  }

  test("an app for ChatGPT also carries the keys of the OpenAI Apps SDK, and only then") {
    val app = McpApp(id = "a", name = "Forecast", description = "The forecast of a city", uri = "ui://weather/forecast", files = Map("index.html" -> "<html></html>"),
      csp = McpAppCsp(connectDomains = Seq("https://api.weather.example"), redirectDomains = Seq("https://weather.example")), prefersBorder = Some(true), domain = Some("https://forecast.example.com"),
      invoking = Some("Looking up the forecast…"), invoked = Some("Forecast ready"))
    assertEquals(app.resourceMeta.keys, Set("ui"))
    assert(!app.toolMeta.keys.exists(_.startsWith("openai/")))
    val forChatgpt = app.copy(openaiCompat = true)
    val meta = forChatgpt.resourceMeta
    assertEquals((meta \ "openai/widgetCSP").as[JsObject], Json.obj("connect_domains" -> Json.arr("https://api.weather.example"), "resource_domains" -> Json.arr(), "redirect_domains" -> Json.arr("https://weather.example")))
    assertEquals((meta \ "openai/widgetDescription").as[String], "The forecast of a city")
    assertEquals((meta \ "openai/widgetDomain").as[String], "https://forecast.example.com")
    assertEquals((meta \ "openai/widgetPrefersBorder").as[Boolean], true)
    // the standard csp has no redirect domains
    assert((meta \ "ui" \ "csp" \ "redirectDomains").isEmpty)
    val tool = forChatgpt.toolMeta
    assertEquals((tool \ "openai/outputTemplate").as[String], "ui://weather/forecast")
    assertEquals((tool \ "openai/widgetAccessible").as[Boolean], true)
    assertEquals((tool \ "openai/toolInvocation/invoking").as[String], "Looking up the forecast…")
    assertEquals((tool \ "openai/toolInvocation/invoked").as[String], "Forecast ready")
    assertEquals(McpApp.format.reads(forChatgpt.json).get, forChatgpt)
  }

  test("an exposure prefixes, renames and selects the tools of a connector") {
    val exposure = McpConnectorExposure(prefix = Some("gh__"), rename = Map("create_issue" -> "open_ticket"), tools = Some(Seq("create_issue", "list_issues")))
    val tools = Seq("create_issue", "list_issues", "delete_repo").map(n => Json.obj("name" -> n, "description" -> n))
    assertEquals(exposure.expose(tools).map(t => (t \ "name").as[String]), Seq("open_ticket", "gh__list_issues"))
    assertEquals(exposure.expose(tools).head.select("description").asString, "create_issue")
    val upstreams = Seq("create_issue", "list_issues", "delete_repo")
    assertEquals(exposure.upstreamOf("open_ticket", upstreams), Some("create_issue"))
    assertEquals(exposure.upstreamOf("gh__list_issues", upstreams), Some("list_issues"))
    // a renamed tool is not served under its prefixed name, a tool left out is not served at all
    assertEquals(exposure.upstreamOf("gh__create_issue", upstreams), None)
    assertEquals(exposure.upstreamOf("gh__delete_repo", upstreams), None)
    assertEquals(McpConnectorExposure().expose(tools), tools)
  }

  test("the http request of a call: what reached the gateway, the values holding a credential masked") {
    import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.McpAuditHelper
    import com.cloud.apim.otoroshi.extensions.aigateway.analytics.McpCallsProjection
    val request = play.api.mvc.request.RequestFactory.plain.createRequestHeader(
      play.api.mvc.request.RemoteConnection("10.0.0.1", secure = true, None),
      "POST",
      play.api.mvc.request.RequestTarget("/mcp?debug=1&access_token=abc", "/mcp", Map("debug" -> Seq("1"), "access_token" -> Seq("abc"))),
      "HTTP/1.1",
      play.api.mvc.Headers(
        "Host" -> "travel.example.com",
        "Authorization" -> "Bearer eyJ.secret",
        "Otoroshi-Client-Secret" -> "s3cr3t",
        "X-Api-Key" -> "k-123",
        "X-Custom-Token" -> "t-456",
        "Cookie" -> "session=1",
        "User-Agent" -> "openai-mcp/1.0.0",
        "Mcp-Session-Id" -> "sess-1",
        "X-OpenAI-Session" -> "v1/conv-1",
        // added by the http server of the gateway
        "Raw-Request-URI" -> "/mcp?debug=1&access_token=abc",
        "Remote-Address" -> "10.0.0.1:51234",
        "Tls-Session-Info" -> "Session(1|SSL_NULL_WITH_NULL_NULL)",
      ),
      play.api.libs.typedmap.TypedMap.empty
    )
    val http = McpAuditHelper.httpRequestJson(request, Set("authorization", "otoroshi-client-secret", "cookie"))
    assertEquals(http.select("method").asString, "POST")
    assertEquals(http.select("scheme").asString, "https")
    assertEquals(http.select("host").asString, "travel.example.com")
    assertEquals(http.select("path").asString, "/mcp")
    assertEquals(http.select("query").as[JsObject], Json.obj("debug" -> Json.arr("1"), "access_token" -> Json.arr("********")))
    val headers = http.select("headers").as[Seq[JsObject]].map(h => h.select("name").asString -> h.select("value").asString).toMap
    Seq("Authorization", "Otoroshi-Client-Secret", "X-Api-Key", "X-Custom-Token", "Cookie").foreach(h => assertEquals(headers(h), "********", h))
    assertEquals(headers("User-Agent"), "openai-mcp/1.0.0")
    assertEquals(headers("Mcp-Session-Id"), "sess-1")
    assertEquals(headers("X-OpenAI-Session"), "v1/conv-1")
    assert(!http.stringify.contains("s3cr3t") && !http.stringify.contains("eyJ.secret") && !http.stringify.contains("k-123") && !http.stringify.contains("abc"), http.toString)
    assert(!headers.contains("Raw-Request-URI") && !headers.contains("Remote-Address") && !headers.contains("Tls-Session-Info"), headers.toString)
    // a call that was not an http request has none
    assertEquals(McpAuditHelper.httpRequestOf(TypedMap.empty)(using null), Json.obj())
    // the calls table keeps it in the stored event, which the seals hash
    val stored = McpCallsProjection.strip(Json.obj("@type" -> "AuditEvent", "audit" -> "McpAudit", "mcp_method" -> "tools/list", "http" -> http))
    assertEquals(stored.select("http").as[JsObject], http)
  }

  test("the identity of a caller: its clientInfo, else its user agent, the subject and the client of its token") {
    import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{McpAuditHelper, McpClients}
    assertEquals(McpClients.fromUserAgent("claude-code/2.1.3 (external, cli)"), "Claude Code")
    assertEquals(McpClients.fromUserAgent("Claude-User (claude.ai)"), "Claude")
    assertEquals(McpClients.fromUserAgent("openai-mcp/1.0.0"), "ChatGPT")
    assertEquals(McpClients.fromUserAgent("Cursor/1.4 (darwin)"), "Cursor")
    assertEquals(McpClients.fromUserAgent("python-httpx/0.27"), "python-httpx")
    val init = Json.obj("method" -> "initialize", "params" -> Json.obj("clientInfo" -> Json.obj("name" -> "Visual Studio Code", "version" -> "1.104.0")))
    assertEquals(McpAuditHelper.identityOf(init, TypedMap.empty), Json.obj("client_name" -> "Visual Studio Code", "client_version" -> "1.104.0"))
    val modern = Json.obj("params" -> Json.obj("_meta" -> Json.obj("io.modelcontextprotocol/clientInfo" -> Json.obj("name" -> "claude-ai", "version" -> "0.1.0"))))
    assertEquals(McpAuditHelper.identityOf(modern, TypedMap.empty).select("client_name").asString, "claude-ai")
    // a token says who the user is and which OAuth client acts for them
    val claims = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString("""{"sub":"user-42","azp":"claude","scope":"tickets:read"}""".getBytes("UTF-8"))
    val attrs = TypedMap.empty.put(McpOAuthFilterUtils.McpUserAuthTokenKey -> s"eyJhbGciOiJSUzI1NiJ9.$claims.sig", McpOAuthFilterUtils.McpGrantedScopesKey -> Set("tickets:read"))
    val identity = McpAuditHelper.identityOf(Json.obj("method" -> "tools/call"), attrs)
    assertEquals(identity, Json.obj("subject" -> "user-42", "oauth_client_id" -> "claude", "granted_scopes" -> Json.arr("tickets:read")))
    // a call that says nothing of itself adds nothing to its event
    assertEquals(McpAuditHelper.identityOf(Json.obj("method" -> "tools/list"), TypedMap.empty), Json.obj())
    assertEquals(McpAuditHelper.identityOf(Json.obj(), TypedMap.empty.put(McpAuditHelper.ClientNameKey -> "mcp-studio-playground")).select("client_name").asString, "mcp-studio-playground")
  }

  test("an alert reads as each kind of channel takes it, and the notifier only takes the alerts of its workspace") {
    import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{McpStudioAlertMessages, McpStudioAlertsNotifier}
    val event = Json.obj(
      "@type" -> "AlertEvent", "alert" -> "UserAnalyticsAlert", "alertName" -> "Failure rate", "severity" -> "critical",
      "message" -> "too many failures", "teams" -> Json.arr("team_mcp_studio_ws1"),
      "conditions" -> Json.arr(Json.obj("query" -> "cloudapim_mcp_error_rate", "operator" -> ">", "threshold" -> 0.05, "value" -> 0.2, "matched" -> true)),
    )
    val slack = McpStudioAlertMessages.payload("slack", event, "Support")
    assertEquals(slack.select("text").asString, ":rotating_light: [Support] Failure rate")
    assert((slack \ "attachments" \ 0 \ "text").as[String].contains("cloudapim_mcp_error_rate: 0.2000 > 0.05"), slack.toString)
    assertEquals((McpStudioAlertMessages.payload("discord", event, "Support") \ "embeds" \ 0 \ "color").as[Int], 0xE5484D)
    assertEquals((McpStudioAlertMessages.payload("teams", event, "Support") \ "attachments" \ 0 \ "content" \ "type").as[String], "AdaptiveCard")
    assertEquals(McpStudioAlertMessages.payload("generic", event, "Support").select("alert").asString, "Failure rate")
    val notifier = new McpStudioAlertsNotifier()
    val ctx = otoroshi.events.CustomDataExporterContext(Json.obj("workspace" -> "ws1", "team" -> "team_mcp_studio_ws1"), null)
    given otoroshi.env.Env = null
    assert(notifier.accept(event, ctx))
    assert(!notifier.accept(event ++ Json.obj("teams" -> Json.arr("team_mcp_studio_ws2")), ctx))
    assert(!notifier.accept(Json.obj("@type" -> "AuditEvent", "teams" -> Json.arr("team_mcp_studio_ws1")), ctx))
  }

  test("the scopes of a caller come from its token, else from the mcp_scopes of its api key") {
    val config = McpProxyEndpointConfig.default
    val key = ApiKey(clientId = "k", clientSecret = "s", clientName = "k", authorizedEntities = Seq.empty, metadata = Map("mcp_scopes" -> "flights:read, flights:write admin"))
    assertEquals(config.grantedScopes(TypedMap.empty), Set.empty[String])
    assertEquals(config.grantedScopes(TypedMap.empty.put(otoroshi.plugins.Keys.ApiKeyKey -> key.copy(metadata = Map.empty))), Set.empty[String])
    assertEquals(config.grantedScopes(TypedMap.empty.put(otoroshi.plugins.Keys.ApiKeyKey -> key)), Set("flights:read", "flights:write", "admin"))
    assertEquals(config.grantedScopes(TypedMap.empty.put(otoroshi.plugins.Keys.ApiKeyKey -> key).put(McpOAuthFilterUtils.McpGrantedScopesKey -> Set("oauth"))), Set("oauth"))
  }

  test("the tools an api key may use: its mcp_tools_include and mcp_tools_exclude, full matches, the excluded ones never") {
    import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.McpKeyTools
    assert(McpKeyTools.allows(Map.empty, "search"))
    assert(McpKeyTools.allows(Map("mcp_tools_include" -> " ", "mcp_tools_exclude" -> ""), "search"))
    val some = Map("mcp_tools_include" -> "search, get_.*")
    assert(McpKeyTools.allows(some, "search"))
    assert(McpKeyTools.allows(some, "get_forecast"))
    assert(!McpKeyTools.allows(some, "research"))
    assert(!McpKeyTools.allows(some, "delete_booking"))
    val excluded = Map("mcp_tools_exclude" -> "delete_.*")
    assert(McpKeyTools.allows(excluded, "search"))
    assert(!McpKeyTools.allows(excluded, "delete_booking"))
    assert(!McpKeyTools.allows(some ++ Map("mcp_tools_exclude" -> "get_secret"), "get_secret"))
    // an expression that does not compile matches nothing
    assert(!McpKeyTools.allows(Map("mcp_tools_include" -> "(unclosed"), "search"))
    assert(McpKeyTools.allows(Map("mcp_tools_exclude" -> "(unclosed"), "search"))
    // the config reads the key of the call; a caller without one is not restricted
    val config = McpProxyEndpointConfig.default
    val key = ApiKey(clientId = "k", clientSecret = "s", clientName = "k", authorizedEntities = Seq.empty, metadata = some)
    assert(config.keyAllowsTool("delete_booking", TypedMap.empty))
    assert(!config.keyAllowsTool("delete_booking", TypedMap.empty.put(otoroshi.plugins.Keys.ApiKeyKey -> key)))
    assert(config.keyAllowsTool("search", TypedMap.empty.put(otoroshi.plugins.Keys.ApiKeyKey -> key)))
  }
}

// The same options through real MCP calls: a server exposed by Otoroshi, consumed by a connector of another one.
class McpServerOptionsIntegrationSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  val (apiPort, _) = createTestServerWithRoutes("mcp-options-api", routes => routes
    .get("/flight", (_, response) => {
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just("""{"departure":"08:00","duration":"13h"}"""))
    })
    .get("/fail", (_, response) => {
      response.status(500).addHeader("Content-Type", "application/json").sendString(Mono.just("""{"error":"boom"}"""))
    })
  )

  private def function(name: String, path: String): LlmToolFunction = LlmToolFunction(
    id = UUID.randomUUID().toString,
    name = name,
    description = s"the $name tool",
    parameters = Json.obj("departure" -> Json.obj("type" -> "string")),
    backend = LlmToolFunctionBackend(
      kind = LlmToolFunctionBackendKind.Http,
      options = LlmToolFunctionBackendOptions.Http(Json.obj("method" -> "GET", "url" -> s"http://localhost:$apiPort$path"))
    )
  )

  private def route(path: String, config: JsObject, before: Seq[NgPluginInstance] = Seq.empty, id: String = UUID.randomUUID().toString): NgRoute = NgRoute(
    location = EntityLocation.default,
    id = id,
    name = s"route $path",
    description = "",
    tags = Seq.empty,
    metadata = Map.empty,
    enabled = true,
    debugFlow = false,
    capture = false,
    exportReporting = false,
    frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"options.oto.tools$path")), stripPath = false),
    backend = NgBackend.empty.copy(targets = Seq(NgTarget.default)),
    plugins = NgPlugins(before ++ Seq(NgPluginInstance(plugin = s"cp:${classOf[McpRespEndpoint].getName}", config = NgPluginInstanceConfig(config))))
  )

  private def rpc(path: String, id: Int, method: String, params: JsObject = Json.obj(), headers: Map[String, String] = Map.empty): WSResponse =
    client.call("POST", s"http://options.oto.tools:$port$path", headers, Some(Json.obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method, "params" -> params))).awaitf(30.seconds)

  private def toolNames(resp: WSResponse): Seq[String] = (resp.json \ "result" \ "tools").as[Seq[JsObject]].map(_.select("name").asString)

  val flight = function("get_flight_times", "/flight")
  val gate = function("get_boarding_gate", "/flight")
  val failing = function("failing", "/fail")

  val card = Json.obj(
    "uri" -> "ui://flights/card.html",
    "name" -> "flight card",
    "mime_type" -> "text/html;profile=mcp-app",
    "text" -> "<html><body>flight</body></html>",
    "meta" -> Json.obj("ui" -> Json.obj("prefersBorder" -> true)),
  )

  val upstream = route("/upstream", Json.obj("refs" -> Json.arr(flight.id, gate.id, failing.id), "protocol_version" -> "2026-07-28", "resources" -> Json.arr(card)))

  val connector = McpConnector(
    enabled = true,
    id = UUID.randomUUID().toString,
    name = "flights",
    transport = McpConnectorTransport(kind = McpConnectorTransportKind.Http20260728, options = Json.obj("url" -> s"http://options.oto.tools:$port/upstream"))
  )

  val apikeyRouteId = "route_mcp_options_keys"
  val reader = ApiKey(clientId = "mcp_options_reader", clientSecret = "reader-secret", clientName = "reader", authorizedEntities = Seq(RouteIdentifier(apikeyRouteId)), metadata = Map("mcp_scopes" -> "flights:read"))
  val nobody = ApiKey(clientId = "mcp_options_nobody", clientSecret = "nobody-secret", clientName = "nobody", authorizedEntities = Seq(RouteIdentifier(apikeyRouteId)))
  // granted the scope, but kept to some tools by name
  val narrowed = ApiKey(clientId = "mcp_options_narrowed", clientSecret = "narrowed-secret", clientName = "narrowed", authorizedEntities = Seq(RouteIdentifier(apikeyRouteId)),
    metadata = Map("mcp_scopes" -> "flights:read", "mcp_tools_include" -> "get_.*", "mcp_tools_exclude" -> "get_boarding_gate"))

  lazy val setup: Unit = {
    Seq(flight, gate, failing).foreach(f => client.forEntity("ai-gateway.extensions.cloud-apim.com", "v1", "tool-functions").upsertEntity(f).awaitf(10.seconds))
    client.forEntity("ai-gateway.extensions.cloud-apim.com", "v1", "mcp-connectors").upsertEntity(connector).awaitf(10.seconds)
    Seq(
      upstream,
      route("/plain", Json.obj("mcp_refs" -> Json.arr(connector.id))),
      route("/exposed", Json.obj("mcp_refs" -> Json.arr(connector.id), "connector_options" -> Json.obj(connector.id -> Json.obj(
        "prefix" -> "air__", "rename" -> Json.obj("get_boarding_gate" -> "gate"), "tools" -> Json.arr("get_flight_times", "get_boarding_gate"))))),
      route("/text", Json.obj("refs" -> Json.arr(flight.id, failing.id))),
      route("/structured", Json.obj("refs" -> Json.arr(flight.id, failing.id), "structured_results" -> true, "instructions" -> "call get_flight_times first", "protocol_version" -> "2026-07-28")),
      route("/passthrough", Json.obj("mcp_refs" -> Json.arr(connector.id), "resources_passthrough" -> true)),
      route("/keys", Json.obj("refs" -> Json.arr(flight.id, gate.id), "tool_scopes" -> Json.obj("get_flight_times" -> Json.arr("flights:read"))), id = apikeyRouteId,
        before = Seq(NgPluginInstance(plugin = "cp:otoroshi.next.plugins.ApikeyCalls", config = NgPluginInstanceConfig(NgApikeyCallsConfig().json.asObject)))),
    ).foreach(r => client.forEntity("proxy.otoroshi.io", "v1", "routes").upsertEntity(r).awaitf(10.seconds))
    Seq(reader, nobody, narrowed).foreach(k => client.forEntity("apim.otoroshi.io", "v1", "apikeys").upsertEntity(k).awaitf(10.seconds))
    await(4.seconds)
  }

  test("the tools of a connector are exposed with a prefix, names of their own and a selection") {
    setup
    // without options, the tools are served as the upstream lists them, as before
    val plain = rpc("/plain", 1, "tools/list")
    assertEquals(plain.status, 200, plain.body)
    assertEquals(toolNames(plain).sorted, Seq("failing", "get_boarding_gate", "get_flight_times"))
    assert(rpc("/plain", 2, "tools/call", Json.obj("name" -> "get_flight_times", "arguments" -> Json.obj())).body.contains("13h"))

    val exposed = rpc("/exposed", 3, "tools/list")
    assertEquals(exposed.status, 200, exposed.body)
    assertEquals(toolNames(exposed).sorted, Seq("air__get_flight_times", "gate"))
    val call = rpc("/exposed", 4, "tools/call", Json.obj("name" -> "air__get_flight_times", "arguments" -> Json.obj()))
    assert(call.body.contains("13h"), call.body)
    assert(rpc("/exposed", 5, "tools/call", Json.obj("name" -> "gate", "arguments" -> Json.obj())).body.contains("13h"))
    // the upstream names, and a tool left out, are unknown tools
    assertEquals((rpc("/exposed", 6, "tools/call", Json.obj("name" -> "get_flight_times", "arguments" -> Json.obj())).json \ "error" \ "code").as[Int], -32602)
    assertEquals((rpc("/exposed", 7, "tools/call", Json.obj("name" -> "air__failing", "arguments" -> Json.obj())).json \ "error" \ "code").as[Int], -32602)
  }

  test("local functions answer structured content and errors only when the server asks for it") {
    setup
    val text = rpc("/text", 1, "tools/call", Json.obj("name" -> "get_flight_times", "arguments" -> Json.obj()))
    assertEquals(text.status, 200, text.body)
    assertEquals((text.json \ "result").as[JsObject].keys.toSet, Set("content"))
    val textFailure = rpc("/text", 2, "tools/call", Json.obj("name" -> "failing", "arguments" -> Json.obj()))
    assertEquals((textFailure.json \ "result").as[JsObject].keys.toSet, Set("content"))

    val legacy = Map("MCP-Protocol-Version" -> "2025-11-25")
    val structured = rpc("/structured", 3, "tools/call", Json.obj("name" -> "get_flight_times", "arguments" -> Json.obj()), legacy)
    assertEquals(structured.status, 200, structured.body)
    assertEquals((structured.json \ "result" \ "structuredContent" \ "duration").as[String], "13h")
    assert((structured.json \ "result" \ "content").as[Seq[JsObject]].head.select("text").asString.contains("13h"))
    assert((structured.json \ "result" \ "isError").asOpt[Boolean].isEmpty)
    val failure = rpc("/structured", 4, "tools/call", Json.obj("name" -> "failing", "arguments" -> Json.obj()), legacy)
    assertEquals((failure.json \ "result" \ "isError").as[Boolean], true)
    assertEquals((failure.json \ "result" \ "structuredContent" \ "error").as[String], "boom")
  }

  test("a server tells its instructions in initialize and server/discover, and only when it has some") {
    setup
    val init = Json.obj("protocolVersion" -> "2025-11-25", "capabilities" -> Json.obj(), "clientInfo" -> Json.obj("name" -> "t", "version" -> "1"))
    assertEquals((rpc("/structured", 1, "initialize", init).json \ "result" \ "instructions").as[String], "call get_flight_times first")
    assert((rpc("/text", 2, "initialize", init).json \ "result" \ "instructions").asOpt[String].isEmpty)
    val discover = client.call("POST", s"http://options.oto.tools:$port/structured", Map("MCP-Protocol-Version" -> "2026-07-28", "Mcp-Method" -> "server/discover"), Some(Json.obj(
      "jsonrpc" -> "2.0", "id" -> 3, "method" -> "server/discover", "params" -> Json.obj("_meta" -> Json.obj(
        "io.modelcontextprotocol/protocolVersion" -> "2026-07-28",
        "io.modelcontextprotocol/clientInfo" -> Json.obj("name" -> "t", "version" -> "1"),
        "io.modelcontextprotocol/clientCapabilities" -> Json.obj(),
      ))
    ))).awaitf(30.seconds)
    assertEquals(discover.status, 200, discover.body)
    assertEquals((discover.json \ "result" \ "instructions").as[String], "call get_flight_times first")
  }

  test("the scopes of the tools are granted to an api key by its mcp_scopes metadata") {
    setup
    def asKey(k: ApiKey) = Map("Otoroshi-Client-Id" -> k.clientId, "Otoroshi-Client-Secret" -> k.clientSecret)
    val readerTools = rpc("/keys", 1, "tools/list", headers = asKey(reader))
    assertEquals(readerTools.status, 200, readerTools.body)
    assertEquals(toolNames(readerTools).sorted, Seq("get_boarding_gate", "get_flight_times"))
    assert(rpc("/keys", 2, "tools/call", Json.obj("name" -> "get_flight_times", "arguments" -> Json.obj()), asKey(reader)).body.contains("13h"))
    // a key without the metadata is granted no scope, as before
    assertEquals(toolNames(rpc("/keys", 3, "tools/list", headers = asKey(nobody))), Seq("get_boarding_gate"))
    assertEquals((rpc("/keys", 4, "tools/call", Json.obj("name" -> "get_flight_times", "arguments" -> Json.obj()), asKey(nobody)).json \ "error" \ "code").as[Int], -32602)
  }

  test("an api key kept to some tools by its mcp_tools_include and mcp_tools_exclude: the others are unknown to it") {
    setup
    def asKey(k: ApiKey) = Map("Otoroshi-Client-Id" -> k.clientId, "Otoroshi-Client-Secret" -> k.clientSecret)
    val tools = rpc("/keys", 1, "tools/list", headers = asKey(narrowed))
    assertEquals(tools.status, 200, tools.body)
    assertEquals(toolNames(tools), Seq("get_flight_times"))
    assert(rpc("/keys", 2, "tools/call", Json.obj("name" -> "get_flight_times", "arguments" -> Json.obj()), asKey(narrowed)).body.contains("13h"))
    // excluded by name, though open to every key: refused as an unknown tool
    val refused = rpc("/keys", 3, "tools/call", Json.obj("name" -> "get_boarding_gate", "arguments" -> Json.obj()), asKey(narrowed))
    assertEquals((refused.json \ "error" \ "code").as[Int], -32602, refused.body)
    // the other keys are not affected
    assertEquals(toolNames(rpc("/keys", 4, "tools/list", headers = asKey(reader))).sorted, Seq("get_boarding_gate", "get_flight_times"))
  }

  test("the resources of an http connector keep their _meta only when the server relays them as they are") {
    setup
    val plain = rpc("/plain", 1, "resources/list")
    assertEquals(plain.status, 200, plain.body)
    val plainCard = (plain.json \ "result" \ "resources").as[Seq[JsObject]].find(_.select("uri").asString == "ui://flights/card.html").get
    assert(plainCard.select("_meta").asOpt[JsObject].isEmpty, "the langchain4j path drops it, as before")

    val passed = rpc("/passthrough", 2, "resources/list")
    val passedCard = (passed.json \ "result" \ "resources").as[Seq[JsObject]].find(_.select("uri").asString == "ui://flights/card.html").get
    assertEquals(passedCard.select("_meta").select("ui").select("prefersBorder").as[Boolean], true)
    assertEquals(passedCard.select("mimeType").asString, "text/html;profile=mcp-app")
    val read = rpc("/passthrough", 3, "resources/read", Json.obj("uri" -> "ui://flights/card.html"))
    assertEquals(read.status, 200, read.body)
    val contents = (read.json \ "result" \ "contents").as[Seq[JsObject]]
    assert(contents.head.select("text").asString.contains("flight"), read.body)
    assertEquals(contents.head.select("_meta").select("ui").select("prefersBorder").as[Boolean], true)
  }
}
