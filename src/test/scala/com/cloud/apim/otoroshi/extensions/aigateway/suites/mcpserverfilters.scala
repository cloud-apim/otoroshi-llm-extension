package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.{ChatMessage, ChatPrompt, LlmExtensionOneOtoroshiServerPerSuite}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.*
import otoroshi.env.Env
import otoroshi.models.{ApiKey, DataExporterConfig, DataExporterConfigFiltering, DataExporterConfigTypeWebhook, EntityLocation, EntityLocationSupport, PrivateAppsUser, RouteIdentifier, Webhook}
import otoroshi.next.models.*
import otoroshi.next.plugins.NgApikeyCallsConfig
import otoroshi.plugins.Keys as OtoroshiKeys
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{McpProxyEndpointConfig, McpRespEndpoint, McpToolsQuota, McpToolsQuotaConfig}
import play.api.libs.json.{JsArray, JsObject, JsValue, Json}
import play.api.libs.ws.WSResponse
import reactor.core.publisher.Mono

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.{DurationInt, DurationLong}
import scala.jdk.CollectionConverters.*

// The filters and the rules of an MCP server and of its connectors: an item has to pass all of them, whoever it comes
// from, when it is listed and when it is called or read.
class McpServerFiltersSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  private given env: Env = otoroshi.env

  private val calls = new AtomicInteger(0)
  private val events = new ConcurrentLinkedQueue[JsObject]()
  private val offered = new AtomicReference[Seq[String]](Seq.empty)

  private val (apiPort, _) = createTestServerWithRoutes("mcp-filters-api", routes => routes
    .get("/flight", (_, response) => {
      calls.incrementAndGet()
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just("""{"duration":"13h"}"""))
    })
    .get("/own", (_, response) => response.status(200).sendString(Mono.just("its own")))
    // a model that calls a tool it was not given, then says what it got
    .post("/v1/chat/completions", (request, response) => request.receive().aggregate().asString().flatMap { body =>
      val messages = Json.parse(body).select("messages").as[Seq[JsObject]]
      offered.set(Json.parse(body).select("tools").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map(_.at("function.name").asString))
      val message = messages.find(_.select("role").asOptString.contains("tool")) match {
        case Some(result) => Json.obj("role" -> "assistant", "content" -> result.select("content").asString)
        case None => Json.obj("role" -> "assistant", "content" -> "", "tool_calls" -> Json.arr(Json.obj("id" -> "1", "type" -> "function", "function" -> Json.obj("name" -> "mcp___0___cancel_flight", "arguments" -> "{}"))))
      }
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
        "id" -> "chatcmpl-1", "object" -> "chat.completion", "created" -> 1700000000, "model" -> "a-model",
        "choices" -> Json.arr(Json.obj("index" -> 0, "finish_reason" -> (if (message.keys("tool_calls")) "tool_calls" else "stop"), "message" -> message)),
        "usage" -> Json.obj("prompt_tokens" -> 1, "completion_tokens" -> 1, "total_tokens" -> 2),
      ).stringify)).`then`()
    })
    .post("/events", (request, response) => request.receive().aggregate().asString().flatMap { body =>
      Json.parse(body).as[Seq[JsObject]].foreach(events.add)
      response.status(200).send()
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
  // a function of a server with the name of a tool of its connector
  private val homonym = times.copy(id = "tool-function_mcp_filters_homonym", backend = LlmToolFunctionBackend(
    kind = LlmToolFunctionBackendKind.Http,
    options = LlmToolFunctionBackendOptions.Http(Json.obj("method" -> "GET", "url" -> s"http://localhost:$apiPort/own")),
  ))

  private def routeId(path: String) = s"route_mcp_filters_${path.filter(_.isLetterOrDigit)}"
  private val paths = scala.collection.mutable.ArrayBuffer.empty[String]

  private def route(path: String, config: JsObject, keys: Boolean = true, before: Seq[NgPluginInstance] = Seq.empty): NgRoute = {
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
        (if (keys) Seq(NgPluginInstance(plugin = "cp:otoroshi.next.plugins.ApikeyCalls", config = NgPluginInstanceConfig(NgApikeyCallsConfig().json.asObject))) else Seq.empty) ++ before ++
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
  private val open = connector("open")
  private val behind = connector("behind").copy(transport = McpConnectorTransport(
    kind = McpConnectorTransportKind.Meta, options = Json.obj("connectors" -> Json.arr(ruled.id, granted.id)),
  ))

  private def metaOver(name: String, behind: McpConnector*): McpConnector = connector(name).copy(transport = McpConnectorTransport(
    kind = McpConnectorTransportKind.Meta, options = Json.obj("connectors" -> behind.map(_.id)),
  ))
  private val behindOpen = metaOver("behind-open", open)
  // filters of its own: the first list only chooses the meta tools it shows
  private val behindShown = metaOver("behind-shown", open).copy(includeFunctions = Seq("list_tools", "execute"), excludeFunctions = Seq("cancel_flight"))
  private val behindSome = metaOver("behind-some", open).copy(includeFunctions = Seq("list_tools", "execute", "get_times", "get_gate"), disallowRules = rules(toolRules("get_gate" -> Seq(when("env", "prod")))))

  private def resource(name: String): JsObject = Json.obj("uri" -> s"docs://$name", "name" -> name, "text" -> s"content of $name")
  private def prompt(name: String): JsObject = Json.obj("name" -> name, "messages" -> Json.arr(Json.obj("role" -> "user", "text" -> s"text of $name")))
  private val documents = Json.obj(
    "resources" -> Json.arr(resource("doc-a"), resource("doc-b"), resource("doc-c")),
    "prompts" -> Json.arr(prompt("plan"), prompt("review"), prompt("audit")),
  )
  private val functions = Json.obj("refs" -> Json.arr(times.id, gate.id, cancel.id))

  // what a server says of the tools of its connector, in the ways it has to say it
  private val served: Seq[(String, JsObject)] = Seq(
    "/names" -> Json.obj("include_functions" -> Json.arr("get_.*"), "exclude_functions" -> Json.arr("get_gate")),
    "/rules" -> Json.obj("disallow_rules" -> toolRules("cancel_flight" -> Seq(when("env", "prod")))),
    "/scopes" -> Json.obj("tool_scopes" -> Json.obj("cancel_flight" -> Json.arr("flights:cancel"))),
    "/options" -> Json.obj("connector_options" -> Json.obj(open.id -> Json.obj("prefix" -> "air__", "rename" -> Json.obj("get_gate" -> "gate"), "tools" -> Json.arr("get_times", "get_gate")))),
    "/scanned" -> Json.obj("zero_trust" -> Json.obj(
      "description_guardrails" -> Json.arr(Json.obj("enabled" -> true, "id" -> "contains", "config" -> Json.obj("operation" -> "contains_none", "values" -> Json.arr("get_gate")))),
      "guardrails_enforce" -> true,
    )),
    "/pinned" -> Json.obj("zero_trust" -> Json.obj("pinning_enabled" -> true, "pinning_enforce" -> true, "pinned_hashes" -> Json.obj("cancel_flight" -> "another one"))),
  )
  private def asMeta(config: JsObject): JsObject = Json.obj("mcp_refs" -> Json.arr(open.id), "expose_as_meta" -> true) ++ config
  // the same server with a meta connector: a list of names is about its tools too, the server has to show them
  private def asBehind(config: JsObject): JsObject = Json.obj("mcp_refs" -> Json.arr(behindOpen.id)) ++ config ++
    config.select("include_functions").asOpt[Seq[String]].map(names => Json.obj("include_functions" -> (names ++ metaTools))).getOrElse(Json.obj())
  private lazy val metaTools = Seq("list_servers", "list_tools", "get_tool_schema", "search_tools", "execute")
  private val quotas = Seq(NgPluginInstance(plugin = s"cp:${classOf[McpToolsQuota].getName}", config = NgPluginInstanceConfig(McpToolsQuotaConfig(perDay = 3L).json.asObject)))

  private val routes = served.flatMap { case (path, config) =>
    Seq(route(path, Json.obj("mcp_refs" -> Json.arr(open.id)) ++ config), route(s"$path/meta", asMeta(config)), route(s"$path/behind", asBehind(config)))
  } ++ Seq(
    route("/limited-behind", asBehind(Json.obj("name" -> "behind", "tool_rate_limits" -> Json.obj("get_times" -> 1)))),
    route("/quota-behind", asBehind(Json.obj()), before = quotas),
    route("/cached-behind", asBehind(Json.obj("name" -> "behind", "tool_cache_ttls" -> Json.obj("*" -> 60), "disallow_rules" -> toolRules("get_times" -> Seq(when("env", "prod")))))),
    // these share their connector, and do not have the same tools
    route("/cached-all", Json.obj("mcp_refs" -> Json.arr(open.id), "tool_cache_ttls" -> Json.obj("*" -> 60))),
    route("/cached-some", Json.obj("mcp_refs" -> Json.arr(open.id), "tool_cache_ttls" -> Json.obj("*" -> 60), "exclude_functions" -> Json.arr("get_gate"))),
    route("/shown", Json.obj("mcp_refs" -> Json.arr(behindShown.id))),
    route("/some", Json.obj("mcp_refs" -> Json.arr(behindSome.id))),
    route("/limited", asMeta(Json.obj("tool_rate_limits" -> Json.obj("get_times" -> 1)))),
    route("/quota", asMeta(Json.obj()), before = quotas),
    route("/cached-meta", asMeta(Json.obj("tool_cache_ttls" -> Json.obj("*" -> 60), "disallow_rules" -> toolRules("get_times" -> Seq(when("env", "prod")))))),
    route("/audited", asMeta(Json.obj("refs" -> Json.arr(homonym.id), "exclude_functions" -> Json.arr("cancel_flight"), "emit_audit_events" -> true))),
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
  private val agent = key("agent", Map("mcp_tools_include" -> ".*get_times,cancel_flight,list_servers,list_tools,get_tool_schema,search_tools,execute", "mcp_scopes" -> "flights:cancel"))

  override def beforeAll(): Unit = {
    super.beforeAll()
    // all the requests of the suite come from the same ip, the ones to the upstream included
    val config = env.datastores.globalConfigDataStore.findById("global").awaitf(10.seconds).get
    config.copy(perIpThrottlingQuota = 100000L).save().awaitf(10.seconds)
    def save[T <: EntityLocationSupport](group: String, plural: String)(entities: T*): Unit =
      entities.foreach { e =>
        val saved = client.forEntity(group, "v1", plural).upsertRaw(e.internalId, e.json).awaitf(10.seconds)
        assert(saved.createdOrUpdated, saved.state)
      }
    val group = "ai-gateway.extensions.cloud-apim.com"
    save(group, "tool-functions")(times, gate, cancel, homonym)
    save(group, "mcp-connectors")(wide, narrow, ruled, granted, open, behind, behindOpen, behindShown, behindSome)
    save(group, "mcp-virtual-servers")(McpVirtualServer(id = "vs-filters-both", name = "both", config =
      McpProxyEndpointConfig.default.copy(
        functionRefs = Seq(times.id, gate.id), disallowRules = rules(toolRules("get_times" -> Seq(when("env", "prod")))))))
    save("proxy.otoroshi.io", "routes")(routes*)
    client.forEntity("events.otoroshi.io", "v1", "data-exporters").upsertEntity(DataExporterConfig(
      enabled = true, typ = DataExporterConfigTypeWebhook, id = "exporter_mcp_filters", name = "mcp filters", desc = "",
      bufferSize = 100, jsonWorkers = 1, sendWorkers = 1, groupSize = 10, groupDuration = 500.millis,
      filtering = DataExporterConfigFiltering(include = Seq(Json.obj("@type" -> "AuditEvent", "audit" -> "McpAudit"))),
      projection = Json.obj(), config = Webhook(url = s"http://localhost:$apiPort/events"),
    )).awaitf(10.seconds)
    Seq(dev, prod, free, agent).foreach(k => client.forEntity("apim.otoroshi.io", "v1", "apikeys").upsertEntity(k).awaitf(10.seconds))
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

  // the answer to each call of an `execute` on the only connector of a server
  private def execute(path: String, tools: Seq[String], as: ApiKey): Seq[JsObject] = {
    val answer = meta(path, "execute", Json.obj("calls" -> JsArray(tools.zipWithIndex.map { case (tool, idx) =>
      Json.obj("name" -> s"c$idx", "server" -> "open", "tool" -> tool, "arguments" -> "{}")
    })), as)
    tools.indices.map(idx => answer.select(s"c$idx").as[JsObject])
  }
  private def answered(entry: JsObject): Boolean = entry.select("ok").asOpt[Boolean].contains(true) && (entry \ "result" \ "duration").asOpt[String].contains("13h")

  test("in meta mode, a server shows and calls the tools it has out of it, and no other one") {
    val names = Seq("get_times", "get_gate", "cancel_flight", "air__get_times", "air__get_gate", "air__cancel_flight", "gate")
    for ((path, _) <- served; mode <- Seq("meta", "behind")) {
      Seq(dev, prod, agent).foreach { as =>
        val (clue, metaPath, expected) = (s"$path/$mode ${as.clientName}", s"$path/$mode", tools(path, as))
        assertEquals(tools(metaPath, as), Set("list_servers", "list_tools", "get_tool_schema", "search_tools", "execute"), clue)
        assertEquals(meta(metaPath, "list_servers", Json.obj(), as).as[Seq[JsObject]].map(_.select("slug").asString), if (expected.isEmpty) Seq.empty else Seq("open"), clue)
        assertEquals(meta(metaPath, "list_tools", Json.obj("server" -> "open"), as).as[Seq[JsObject]].map(_.select("name").asString).toSet, expected, clue)
        assertEquals(names.filter(n => meta(metaPath, "get_tool_schema", Json.obj("server" -> "open", "tool" -> n), as).select("parameters").asOpt[JsObject].isDefined).toSet, expected, clue)
        assertEquals(meta(metaPath, "search_tools", Json.obj("query" -> "tool", "servers" -> Json.arr()), as).as[Seq[JsObject]].map(_.select("name").asString).toSet, expected, clue)
        val before = calls.get()
        assertEquals(names.zip(execute(metaPath, names, as)).filter(e => answered(e._2)).map(_._1).toSet, expected, clue)
        assertEquals(calls.get() - before, expected.size, clue)
      }
    }
    assertEquals(tools("/names", dev), Set("get_times"))
    assertEquals(tools("/rules", prod), Set("get_times", "get_gate"))
    assertEquals(tools("/scopes", dev), Set("get_times", "get_gate"))
    assertEquals(tools("/scopes", agent), Set("get_times", "cancel_flight"))
    assertEquals(tools("/options", dev), Set("air__get_times", "gate"))
    assertEquals(tools("/scanned", dev), Set("get_times", "cancel_flight"))
    assertEquals(tools("/pinned", dev), Set("get_times", "get_gate"))
  }

  test("behind the filters of a meta connector, there are the tools they let through") {
    def behind(path: String, as: ApiKey) = meta(path, "list_tools", Json.obj("server" -> "open"), as).as[Seq[JsObject]].map(_.select("name").asString).toSet
    val names = Seq("get_times", "get_gate", "cancel_flight")
    def answers(path: String, as: ApiKey) = names.zip(execute(path, names, as)).filter(e => answered(e._2)).map(_._1).toSet
    Seq(("/shown", dev, Set("get_times", "get_gate")), ("/some", dev, Set("get_times", "get_gate")), ("/some", prod, Set("get_times"))).foreach { case (path, as, expected) =>
      assertEquals(tools(path, as), Set("list_tools", "execute"), path)
      assertEquals(behind(path, as), expected, path)
      assertEquals(answers(path, as), expected, path)
    }
    // for a model too, that has no server in front of the connector
    val attrs = TypedMap.empty.put(OtoroshiKeys.ApiKeyKey -> dev)
    def model(c: McpConnector, tool: String) =
      c.call("execute", Json.obj("calls" -> Json.arr(Json.obj("name" -> "it", "server" -> "open", "tool" -> tool, "arguments" -> "{}"))).stringify, attrs).awaitf(10.seconds).contains("13h")
    assertEquals(names.filter(model(behindShown, _)), Seq("get_times", "get_gate"))
    assertEquals(names.filter(model(behindSome, _)), Seq("get_times", "get_gate"))
    assertEquals(names.filter(model(behindOpen, _)), names)
  }

  test("the tools of a provider pass its lists and the ones of its connector, when they are given and when they are called") {
    val attrs = TypedMap.empty.put(OtoroshiKeys.ApiKeyKey -> dev)
    val names = Seq("get_times", "get_gate", "cancel_flight")
    Seq(
      (ProviderMcpTools(Seq(open.id)), names),
      (ProviderMcpTools(Seq(open.id), Seq("get_.*"), Seq("get_gate")), Seq("get_times")),
      (ProviderMcpTools(Seq(open.id), Seq.empty, Seq("cancel_flight")), Seq("get_times", "get_gate")),
      (ProviderMcpTools(Seq(narrow.id), Seq("get_times", "get_gate")), Seq("get_times")),
      (ProviderMcpTools(Seq(narrow.id), Seq("get_gate")), Seq.empty),
    ).foreach { case (mcp, expected) =>
      def short(tool: String) = tool.split("___").last
      val (cohere, _) = McpSupport.toolsCohere(mcp, attrs)
      val hashes = names.map(n => n -> s"0___$n".sha256).toMap
      assertEquals(McpSupport.tools(mcp, attrs).map(t => short(t.at("function.name").asString)), expected, mcp.toString)
      assertEquals(McpSupport.toolsAnthropic(mcp, attrs).map(t => short(t.select("name").asString)), expected, mcp.toString)
      assertEquals(cohere.map(t => short(t.at("function.name").asString)).toSet, expected.map(hashes).toSet, mcp.toString)
      def asked(tool: String, n: String) = GenericApiResponseChoiceMessageToolCall(Json.obj("id" -> "1", "function" -> Json.obj("name" -> tool, "arguments" -> "{}")))
      Seq[(String, String => scala.concurrent.Future[Seq[JsValue]])](
        "openai"    -> (n => McpSupport.callToolsOpenai(Seq(asked(s"mcp___0___$n", n)), mcp, "openai", attrs)),
        "ollama"    -> (n => McpSupport.callToolsOllama(Seq(asked(s"mcp___0___$n", n)), mcp, attrs)),
        "cohere"    -> (n => McpSupport.callToolsCohere(Seq(asked(s"mcp___${hashes(n)}", n)), mcp, "cohere", hashes.map { case (name, hash) => hash -> s"0___$name" }, attrs)),
        "anthropic" -> (n => McpSupport.callToolsAnthropic(Seq(AnthropicApiResponseChoiceMessageToolCall(Json.obj("id" -> "1", "name" -> s"mcp___0___$n", "input" -> Json.obj()))), mcp, "anthropic", attrs)),
      ).foreach { case (kind, call) =>
        val before = calls.get()
        assertEquals(names.filter(n => JsArray(call(n).awaitf(10.seconds)).stringify.contains("13h")), expected, s"$kind $mcp")
        assertEquals(calls.get() - before, expected.size, s"$kind $mcp")
      }
    }
    // a tool or a connector it does not have
    val unknown = McpSupport.callToolsCohere(Seq(GenericApiResponseChoiceMessageToolCall(Json.obj("id" -> "1", "function" -> Json.obj("name" -> "mcp___another", "arguments" -> "{}")))), ProviderMcpTools(Seq(open.id)), "cohere", Map.empty, attrs).awaitf(10.seconds)
    assert(JsArray(unknown).stringify.contains("undefined mcp connector"), unknown.toString)
    val none = McpSupport.callToolsOpenai(Seq(GenericApiResponseChoiceMessageToolCall(Json.obj("id" -> "1", "function" -> Json.obj("name" -> "mcp___7___get_times", "arguments" -> "{}")))), ProviderMcpTools(Seq(open.id)), "openai", attrs).awaitf(10.seconds)
    assert(JsArray(none).stringify.contains("undefined mcp connector"), none.toString)
  }

  test("a model can not call the tools its provider keeps for itself") {
    def ask(options: JsObject): String = AiProvider(id = "provider_mcp_filters", name = "mcp filters", provider = "openai",
      connection = Json.obj("base_url" -> s"http://localhost:$apiPort/v1", "token" -> "sk-test"), options = Json.obj("model" -> "a-model", "mcp_connectors" -> Json.arr(open.id)) ++ options,
    ).getChatClient().get.call(ChatPrompt(Seq(ChatMessage.userStrInput("cancel my flight"))), TypedMap.empty, Json.obj()).awaitf(20.seconds).toOption.get.headGeneration.message.content
    assert(ask(Json.obj()).contains("13h"))
    assertEquals(offered.get().size, 3)
    val before = calls.get()
    Seq(Json.obj("mcp_include_functions" -> Json.arr("get_.*")), Json.obj("mcp_exclude_functions" -> Json.arr("cancel_flight"))).foreach { options =>
      assert(!ask(options).contains("13h"), options.stringify)
      assertEquals(offered.get().toSet, Set("mcp___0___get_times", "mcp___0___get_gate"))
    }
    assertEquals(calls.get(), before)
  }

  test("in meta mode, each call of an execute is counted") {
    val left = 60000L - System.currentTimeMillis() % 60000L
    if (left < 15000L) await((left + 500L).millis)
    Seq("/limited", "/limited-behind").foreach { path =>
      val limited = execute(path, Seq("get_times", "get_times", "get_gate"), dev)
      assertEquals(limited.map(answered), Seq(true, false, true), path)
      assert(limited(1).select("error").asString.contains("rate limit exceeded"), limited(1).stringify)
      assert(answered(execute(path, Seq("get_times"), free).head), path)
    }

    // a tool call of the quotas is one of its calls, not the `execute` that carries them
    Seq(("/quota", dev), ("/quota-behind", free)).foreach { case (path, as) =>
      assertEquals(execute(path, Seq("get_times", "get_gate"), as).map(answered), Seq(true, true), path)
      assertEquals(execute(path, Seq("get_times", "get_gate"), as).map(answered), Seq(true, false), path)
      assert(meta(path, "execute", Json.obj("calls" -> JsArray(Seq.fill(101)(Json.obj()))), as).stringify.contains("100 at most"), path)
    }
  }

  test("in meta mode, the results are cached call by call, and what the meta tools answer is not") {
    Seq("/cached-meta", "/cached-behind").foreach { path =>
      assert(answered(execute(path, Seq("get_times"), dev).head), path)
      val before = calls.get()
      assertEquals(execute(path, Seq("get_times"), dev).map(answered), Seq(true), path)
      assertEquals(execute(path, Seq("get_times"), free).map(answered), Seq(true), path)
      assertEquals(execute(path, Seq("get_times"), prod).map(answered), Seq(false), path)
      assertEquals(calls.get(), before, path)
      def listed(as: ApiKey) = meta(path, "list_tools", Json.obj("server" -> "open"), as).as[Seq[JsObject]].map(_.select("name").asString).toSet
      assertEquals(listed(dev), Set("get_times", "get_gate", "cancel_flight"), path)
      assertEquals(listed(prod), Set("get_gate", "cancel_flight"), path)
    }
  }

  test("two servers over the same connector do not share the results of their tools") {
    assert(calls("/cached-all", "get_gate", dev))
    val before = calls.get()
    assert(calls("/cached-all", "get_gate", dev))
    assertEquals(calls.get(), before)
    assert(!calls("/cached-some", "get_gate", dev))
  }

  test("in meta mode, a call goes to the server it names, and leaves an event of its own") {
    // the function of the server is called by its name, the tool of the connector with `execute`. Otoroshi takes some
    // seconds to start an exporter: the events are looked at once it gives some
    (1 to 40).takeWhile { _ =>
      assertEquals(meta("/audited", "get_times", Json.obj(), dev).select("text").asOpt[String], Some("its own"))
      await(1.seconds)
      events.isEmpty
    }
    assert(!events.isEmpty, "the exporter gives no event")
    assertEquals(execute("/audited", Seq("get_times", "cancel_flight"), dev).map(answered), Seq(true, false))
    def left = events.asScala.toSeq.filter(_.select("transport").asOpt[String].contains("meta"))
    (1 to 20).takeWhile { _ => val missing = left.size < 2; if (missing) await(1.seconds); missing }
    assertEquals(left.map(e => ((e \ "mcp_request_payload" \ "params" \ "name").as[String], e.select("status").asString)).toSet, Set("get_times" -> "success", "cancel_flight" -> "error"))
    assert(left.forall(e => e.select("mcp_method").asString == "tools/call" && (e \ "apikey" \ "clientId").asOpt[String].contains(dev.clientId)), left.mkString("\n"))
    // with the id of the request that carried them
    val carrier = events.asScala.toSeq.filter(e => (e \ "mcp_request_payload" \ "params" \ "name").asOpt[String].contains("execute"))
    assertEquals(carrier.map(_.select("request_id").asString).toSet, left.map(_.select("request_id").asString).toSet)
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
