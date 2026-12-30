package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.entities.*
import otoroshi.models.{ApiKey, EntityLocation, EntityLocationSupport, PrivateAppsUser, RouteIdentifier}
import otoroshi.next.models.*
import otoroshi.next.plugins.NgApikeyCallsConfig
import otoroshi.plugins.Keys as OtoroshiKeys
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{McpProxyEndpointConfig, McpRespEndpoint}
import play.api.libs.json.{JsArray, JsObject, JsValue, Json}
import play.api.libs.ws.WSResponse
import reactor.core.publisher.Mono

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.DurationInt

// The filters and the rules of an MCP server and of its connectors: an item has to pass all of them, whoever it comes
// from, when it is listed and when it is called or read.
class McpServerFiltersSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  private val calls = new AtomicInteger(0)

  private val (apiPort, _) = createTestServerWithRoutes("mcp-filters-api", routes => routes
    .get("/flight", (_, response) => {
      calls.incrementAndGet()
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just("""{"duration":"13h"}"""))
    })
  )

  private def function(name: String): LlmToolFunction = LlmToolFunction(
    id = s"tool-function_mcp_filters_$name",
    name = name,
    description = s"the $name tool",
    parameters = Json.obj(),
    backend = LlmToolFunctionBackend(
      kind = LlmToolFunctionBackendKind.Http,
      options = LlmToolFunctionBackendOptions.Http(Json.obj("method" -> "GET", "url" -> s"http://localhost:$apiPort/flight")),
    ),
  )
  private val times = function("get_times")
  private val gate = function("get_gate")
  private val cancel = function("cancel_flight")

  private def routeId(path: String) = s"route_mcp_filters_${path.filter(_.isLetterOrDigit)}"
  private val paths = scala.collection.mutable.ArrayBuffer.empty[String]

  private def route(path: String, config: JsObject, keys: Boolean = true): NgRoute = {
    if (keys) paths += path
    NgRoute(
      location = EntityLocation.default,
      id = routeId(path),
      name = s"mcp filters $path",
      description = "",
      tags = Seq.empty,
      metadata = Map.empty,
      enabled = true,
      debugFlow = false,
      capture = false,
      exportReporting = false,
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"filters.oto.tools$path")), stripPath = false),
      backend = NgBackend.empty.copy(targets = Seq(NgTarget.default)),
      plugins = NgPlugins(
        (if (keys) Seq(NgPluginInstance(plugin = "cp:otoroshi.next.plugins.ApikeyCalls", config = NgPluginInstanceConfig(NgApikeyCallsConfig().json.asObject))) else Seq.empty) ++
          Seq(NgPluginInstance(plugin = s"cp:${classOf[McpRespEndpoint].getName}", config = NgPluginInstanceConfig(config)))
      ),
    )
  }

  private def when(field: String, value: String): JsObject = condition(s"$$.apikey.metadata.$field", value)
  private def condition(path: String, value: String): JsObject = Json.obj("path" -> path, "value" -> value)
  private def toolRules(rules: (String, Seq[JsObject])*): JsObject = Json.obj("tool_rules" -> JsObject(rules.map { case (k, v) => k -> JsArray(v) }))
  private def rules(json: JsObject): McpConnectorRules = McpConnectorRules.format.reads(json).get

  private def connector(name: String, f: McpConnector => McpConnector = identity): McpConnector = f(McpConnector(
    id = s"mcp-connector_filters_$name",
    enabled = true,
    name = name,
    transport = McpConnectorTransport(kind = McpConnectorTransportKind.Http20260728, options = Json.obj("url" -> s"http://filters.oto.tools:$port/upstream")),
  ))

  private val wide = connector("wide", _.copy(includeFunctions = Seq("get_.*"), includeResources = Seq("doc-a", "doc-b"), includePrompts = Seq("plan", "review")))
  private val narrow = connector("narrow", _.copy(includeFunctions = Seq("get_times"), includeResources = Seq("doc-a"), includePrompts = Seq("plan")))
  private val ruled = connector("ruled", _.copy(disallowRules = rules(toolRules("*" -> Seq(when("env", "prod")), "get_gate" -> Seq(when("env", "prod"))))))
  private val granted = connector("granted", _.copy(allowRules = rules(toolRules("*" -> Seq(when("env", "dev"))))))
  private val behind = connector("behind").copy(transport = McpConnectorTransport(
    kind = McpConnectorTransportKind.Meta, options = Json.obj("connectors" -> Json.arr(ruled.id, granted.id)),
  ))

  private def resource(name: String): JsObject = Json.obj("uri" -> s"docs://$name", "name" -> name, "text" -> s"content of $name")
  private def prompt(name: String): JsObject = Json.obj("name" -> name, "messages" -> Json.arr(Json.obj("role" -> "user", "text" -> s"text of $name")))
  private val documents = Json.obj(
    "resources" -> Json.arr(resource("doc-a"), resource("doc-b"), resource("doc-c")),
    "prompts" -> Json.arr(prompt("plan"), prompt("review"), prompt("audit")),
  )
  private val functions = Json.obj("refs" -> Json.arr(times.id, gate.id, cancel.id))

  private val routes = Seq(
    route("/upstream", Json.obj("protocol_version" -> "2026-07-28") ++ functions ++ documents, keys = false),
    route("/wide", Json.obj("mcp_refs" -> Json.arr(wide.id), "include_functions" -> Json.arr("get_times", "cancel_flight"), "include_resources" -> Json.arr("doc-b", "doc-c"), "include_prompts" -> Json.arr("review", "audit"))),
    route("/narrow", Json.obj("mcp_refs" -> Json.arr(narrow.id), "include_functions" -> Json.arr("get_gate"), "include_resources" -> Json.arr("doc-b"), "include_prompts" -> Json.arr("review"))),
    route("/ruled", Json.obj("mcp_refs" -> Json.arr(ruled.id), "disallow_rules" -> toolRules("get_times" -> Seq(when("plan", "free")), "get_gate" -> Seq(when("plan", "free"))))),
    route("/own", functions ++ documents ++ Json.obj(
      "exclude_functions" -> Json.arr("cancel_.*"), "exclude_resources" -> Json.arr("doc-c"), "exclude_prompts" -> Json.arr("audit"),
      "disallow_rules" -> Json.obj(
        "tool_rules" -> Json.obj("get_gate" -> Json.arr(when("env", "prod"))),
        "resource_rules" -> Json.obj("doc-b" -> Json.arr(when("env", "prod")), "docs://doc-a" -> Json.arr(when("plan", "free"))),
        "prompt_rules" -> Json.obj("review" -> Json.arr(when("env", "prod"))),
      ),
    )),
    route("/both", Json.obj("server_ref" -> "vs-filters-both", "disallow_rules" -> toolRules("get_times" -> Seq(when("plan", "free"))))),
    route("/meta", Json.obj("mcp_refs" -> Json.arr(behind.id))),
    route("/as-meta", Json.obj("mcp_refs" -> Json.arr(ruled.id, granted.id), "expose_as_meta" -> true)),
    // each part of the context, and the api key under the name otoroshi gives it
    route("/context", functions ++ Json.obj(
      "allow_rules" -> toolRules(
        "get_times" -> Seq(condition("$.apikey.enabled", "true"), condition("$.route.name", "mcp filters /context"), condition("$.request.method", "POST"), condition("$.user", "NotDefined()")),
        "get_gate" -> Seq(condition("$.route.name", "another one")),
      ),
      "disallow_rules" -> toolRules("get_times" -> Seq(condition("$['otoroshi.core.ApiKey'].metadata.env", "prod")), "cancel_flight" -> Seq(condition("$.apikey.clientName", "free"))),
    )),
    route("/cached", functions ++ Json.obj("tool_cache_ttls" -> Json.obj("*" -> 60), "disallow_rules" -> toolRules("get_times" -> Seq(when("env", "prod"))))),
  )

  private def key(name: String, metadata: Map[String, String]): ApiKey = ApiKey(
    clientId = s"mcp_filters_$name", clientSecret = "secret", clientName = name, authorizedEntities = paths.toSeq.map(p => RouteIdentifier(routeId(p))), metadata = metadata,
  )
  private val dev = key("dev", Map("env" -> "dev", "plan" -> "paid"))
  private val prod = key("prod", Map("env" -> "prod", "plan" -> "paid"))
  private val free = key("free", Map("env" -> "dev", "plan" -> "free"))

  override def beforeAll(): Unit = {
    super.beforeAll()
    def save[T <: EntityLocationSupport](group: String, plural: String)(entities: T*): Unit =
      entities.foreach { e =>
        val saved = client.forEntity(group, "v1", plural).upsertRaw(e.internalId, e.json).awaitf(10.seconds)
        assert(saved.createdOrUpdated, saved.state)
      }
    val group = "ai-gateway.extensions.cloud-apim.com"
    save(group, "tool-functions")(times, gate, cancel)
    save(group, "mcp-connectors")(wide, narrow, ruled, granted, behind)
    save(group, "mcp-virtual-servers")(McpVirtualServer(id = "vs-filters-both", name = "both", config =
      McpProxyEndpointConfig.default.copy(
        functionRefs = Seq(times.id, gate.id), disallowRules = rules(toolRules("get_times" -> Seq(when("env", "prod")))))))
    save("proxy.otoroshi.io", "routes")(routes*)
    Seq(dev, prod, free).foreach(k => client.forEntity("apim.otoroshi.io", "v1", "apikeys").upsertEntity(k).awaitf(10.seconds))
    await(4.seconds)
  }

  private def rpc(path: String, method: String, params: JsObject, as: ApiKey): WSResponse = {
    val resp = client.call("POST", s"http://filters.oto.tools:$port$path", Map("Otoroshi-Client-Id" -> as.clientId, "Otoroshi-Client-Secret" -> as.clientSecret),
      Some(Json.obj("jsonrpc" -> "2.0", "id" -> 1, "method" -> method, "params" -> params))).awaitf(30.seconds)
    assert(resp.status == 200 || resp.status == 404, s"$path $method: ${resp.status} ${resp.body}")
    resp
  }
  private def listed(path: String, kind: String, as: ApiKey): Set[String] = {
    val resp = rpc(path, s"$kind/list", Json.obj(), as)
    (resp.json \ "result" \ kind).as[Seq[JsObject]].map(_.select("name").asString).toSet
  }
  private def tools(path: String, as: ApiKey): Set[String] = listed(path, "tools", as)
  private def calls(path: String, tool: String, as: ApiKey): Boolean = {
    val resp = rpc(path, "tools/call", Json.obj("name" -> tool, "arguments" -> Json.obj()), as)
    if (resp.body.contains("13h")) true
    else { assertEquals((resp.json \ "error" \ "message").asOpt[String], Some(s"Unknown tool: $tool"), resp.body); false }
  }
  private def reads(path: String, name: String, as: ApiKey): Boolean = rpc(path, "resources/read", Json.obj("uri" -> s"docs://$name"), as).body.contains(s"content of $name")
  private def gets(path: String, name: String, as: ApiKey): Boolean = rpc(path, "prompts/get", Json.obj("name" -> name), as).body.contains(s"text of $name")

  test("a tool, a resource or a prompt has to pass the lists of the connector and the ones of the server") {
    assertEquals(tools("/wide", dev), Set("get_times"))
    assertEquals(Seq("get_times", "get_gate", "cancel_flight").filter(calls("/wide", _, dev)), Seq("get_times"))
    assertEquals(listed("/wide", "resources", dev), Set("doc-b"))
    assertEquals(Seq("doc-a", "doc-b", "doc-c").filter(reads("/wide", _, dev)), Seq("doc-b"))
    assertEquals(listed("/wide", "prompts", dev), Set("review"))
    assertEquals(Seq("plan", "review", "audit").filter(gets("/wide", _, dev)), Seq("review"))
    // what the connector leaves out is not given back by the server
    assertEquals(tools("/narrow", dev), Set.empty[String])
    assert(!calls("/narrow", "get_gate", dev))
    assertEquals(listed("/narrow", "resources", dev), Set.empty[String])
    assert(!reads("/narrow", "doc-b", dev))
    assertEquals(listed("/narrow", "prompts", dev), Set.empty[String])
    assert(!gets("/narrow", "review", dev))
  }

  test("the rules of the connector and the ones of the server are looked at apart") {
    assertEquals(tools("/ruled", dev), Set("get_times", "get_gate", "cancel_flight"))
    // a rule of the server on a tool does not replace the one the connector has for all of them
    assertEquals(tools("/ruled", prod), Set.empty[String])
    assert(!calls("/ruled", "get_times", prod))
    // two rules on the same tool: each of them is enough to refuse it
    assert(!calls("/ruled", "get_gate", prod))
    assertEquals(tools("/ruled", free), Set("cancel_flight"))
    assert(!calls("/ruled", "get_gate", free))
    assert(calls("/ruled", "get_gate", dev))
  }

  test("the rules of a virtual server and the ones of the plugin are looked at apart") {
    assertEquals(tools("/both", dev), Set("get_times", "get_gate"))
    assertEquals(tools("/both", prod), Set("get_gate"))
    assertEquals(tools("/both", free), Set("get_gate"))
    assertEquals(Seq(dev, prod, free).map(k => calls("/both", "get_times", k)), Seq(true, false, false))
  }

  test("the functions, the resources and the prompts of the server itself pass its filters and its rules") {
    assertEquals(tools("/own", dev), Set("get_times", "get_gate"))
    assertEquals(Seq("get_times", "get_gate", "cancel_flight").filter(calls("/own", _, dev)), Seq("get_times", "get_gate"))
    assertEquals(tools("/own", prod), Set("get_times"))
    assert(!calls("/own", "get_gate", prod))

    assertEquals(listed("/own", "resources", dev), Set("doc-a", "doc-b"))
    assertEquals(Seq("doc-a", "doc-b", "doc-c").filter(reads("/own", _, dev)), Seq("doc-a", "doc-b"))
    assertEquals(listed("/own", "resources", prod), Set("doc-a"))
    assert(!reads("/own", "doc-b", prod))
    // a rule written under the uri of a resource
    assertEquals(listed("/own", "resources", free), Set("doc-b"))
    assert(!reads("/own", "doc-a", free))

    assertEquals(listed("/own", "prompts", dev), Set("plan", "review"))
    assertEquals(Seq("plan", "review", "audit").filter(gets("/own", _, dev)), Seq("plan", "review"))
    assertEquals(listed("/own", "prompts", prod), Set("plan"))
    assert(!gets("/own", "review", prod))
  }

  // the text a meta tool answers, as json
  private def meta(path: String, tool: String, arguments: JsObject, as: ApiKey): JsValue = {
    val text = (rpc(path, "tools/call", Json.obj("name" -> tool, "arguments" -> arguments), as).json \ "result" \ "content" \ 0 \ "text").as[String]
    scala.util.Try(Json.parse(text)).getOrElse(Json.obj("text" -> text))
  }

  test("behind a meta connector, the rules of a connector are about the caller") {
    Seq("/meta", "/as-meta").foreach { path =>
      def names(json: JsValue): Set[String] = json.as[Seq[JsObject]].map(_.select("name").asString).toSet
      def execute(server: String, as: ApiKey): JsValue =
        meta(path, "execute", Json.obj("calls" -> Json.arr(Json.obj("name" -> "it", "server" -> server, "tool" -> "get_times", "arguments" -> "{}"))), as).select("it").as[JsValue]
      def search(as: ApiKey): Set[String] =
        meta(path, "search_tools", Json.obj("query" -> "get_times", "servers" -> Json.arr()), as).as[Seq[JsObject]].map(e => s"${e.select("server").asString}/${e.select("name").asString}").toSet
      // refused to the keys of production, and given to the ones of development only
      Seq("ruled", "granted").foreach { server =>
        assertEquals(names(meta(path, "list_tools", Json.obj("server" -> server), dev)), Set("get_times", "get_gate", "cancel_flight"), s"$path $server")
        assertEquals(names(meta(path, "list_tools", Json.obj("server" -> server), prod)), Set.empty[String], s"$path $server")
        assert(meta(path, "get_tool_schema", Json.obj("server" -> server, "tool" -> "get_times"), dev).stringify.contains("parameters"), s"$path $server")
        assert(meta(path, "get_tool_schema", Json.obj("server" -> server, "tool" -> "get_times"), prod).stringify.contains("unknown tool"), s"$path $server")
        assert(execute(server, dev).stringify.contains("13h"), s"$path $server ${execute(server, dev)}")
        val before = calls.get()
        assert(!execute(server, prod).stringify.contains("13h"), s"$path $server")
        assertEquals(calls.get(), before)
        // whoever searched first
        assert(!search(prod).exists(_.startsWith(server)), s"$path $server ${search(prod)}")
        assert(search(dev).contains(s"$server/get_times"), s"$path $server ${search(dev)}")
      }
    }
  }

  test("the rules see the caller, the route and the request, by their short names or the ones of otoroshi") {
    assertEquals(tools("/context", dev), Set("get_times", "cancel_flight"))
    assert(calls("/context", "get_times", dev))
    assertEquals(tools("/context", prod), Set("cancel_flight"))
    assert(!calls("/context", "get_times", prod))
    assertEquals(tools("/context", free), Set("get_times"))
    assert(!calls("/context", "cancel_flight", free))

    val attrs = TypedMap.empty
    assertEquals(McpConnectorRules.context(attrs), Json.obj())
    attrs.put(OtoroshiKeys.ApiKeyKey -> dev)
    attrs.put(OtoroshiKeys.UserKey -> PrivateAppsUser(randomId = "u", name = "Ada", email = "ada@oto.tools", profile = Json.obj(), realm = "r",
      authConfigId = "a", otoroshiData = Some(Json.obj("team" -> "core")), tags = Seq.empty, metadata = Map.empty, location = EntityLocation()))
    val context = McpConnectorRules.context(attrs)
    assertEquals(context.select("user").select("email").asOpt[String], Some("ada@oto.tools"))
    assertEquals(context.select("user").select("metadata").select("team").asOpt[String], Some("core"))
    assertEquals(context.select("apikey").as[JsObject].keys.toSet, Set("clientId", "clientName", "enabled", "metadata", "tags"))
    assertEquals(context.select("otoroshi.core.ApiKey").select("clientId").asOpt[String], Some(dev.clientId))
    assert(context.select("route").asOpt[JsObject].isEmpty)
  }

  test("a cached result is only given to the callers its tool is open to") {
    assert(calls("/cached", "get_times", dev))
    val before = calls.get()
    assert(calls("/cached", "get_times", free))
    assertEquals(calls.get(), before)
    assert(!calls("/cached", "get_times", prod))
  }
}
