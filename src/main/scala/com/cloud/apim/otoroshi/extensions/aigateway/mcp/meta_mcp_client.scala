package com.cloud.apim.otoroshi.extensions.aigateway.mcp

import com.cloud.apim.otoroshi.extensions.aigateway.assistant.docsearch.{DocChunk, HybridSearcher, LexicalIndex, SemanticIndex}
import com.cloud.apim.otoroshi.extensions.aigateway.assistant.logic.ExpressionLanguage
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{McpConnector, McpSupport}
import com.github.blemale.scaffeine.Scaffeine
import dev.langchain4j.agent.tool.{ToolExecutionRequest, ToolSpecification}
import dev.langchain4j.invocation.InvocationContext
import dev.langchain4j.mcp.client.*
import dev.langchain4j.model.chat.request.json.*
import dev.langchain4j.service.tool.ToolExecutionResult
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*

import java.{util => ju}
import scala.jdk.CollectionConverters.*
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}

// a tool as the meta tools show it, its parameters being a json schema that is only made when it is asked for
class MetaTool(val name: String, val description: String, schema: => JsValue) {
  lazy val parameters: JsValue = schema
}

// one of the servers behind the meta tools: its tools are the ones of the caller described by `attrs`
trait MetaServer {
  def name: String
  def description: String
  // whether `list_servers` tells it to the caller
  def listed(attrs: TypedMap): Future[Boolean]
  def tools(attrs: TypedMap): Future[Seq[MetaTool]]
  // the result of a call, or why there is none
  def call(tool: String, arguments: JsValue, attrs: TypedMap): Future[Either[String, JsValue]]
}

private final case class MetaToolEntry(serverSlug: String, serverName: String, tool: MetaTool) {
  def docId: String = s"$serverSlug:${tool.name}"
}

private final case class MetaSearchIndex(lexical: LexicalIndex, semantic: Option[SemanticIndex])

object MetaMcpClient {

  // The search indices, by what they hold: the callers who are shown the same tools share one. They are in memory only,
  // nothing has to be closed when one goes away.
  private[mcp] val searchIndices = Scaffeine().maximumSize(100).expireAfterAccess(10.minutes).build[String, MetaSearchIndex]()

  private[mcp] val rrfK: Int = 60
  private[mcp] val lexicalCandidates: Int = 50
  private[mcp] val semanticCandidates: Int = 50
  private[mcp] val defaultTopK: Int = 10
  // the calls one `execute` can carry
  val MaxCalls: Int = 100

  // the result of a tool: json when it is, else its text
  def resultOf(text: String): JsValue = scala.util.Try(Json.parse(text)).getOrElse(JsString(text))

  def slug(name: String): String = {
    val lower = name.trim.toLowerCase
    val replaced = lower.replaceAll("[^a-z0-9]+", "-").stripPrefix("-").stripSuffix("-")
    if (replaced.isEmpty) "server" else replaced
  }

  // ---------- Tool specifications ----------

  private def strField(desc: String): JsonStringSchema =
    JsonStringSchema.builder().description(desc).build()

  private val listServersTool: ToolSpecification = ToolSpecification.builder()
    .name("list_servers")
    .description(
      "List the MCP servers exposed by this meta connector. Returns a JSON array (as a string) of " +
        "`{slug, name, description}`. The `slug` is the identifier used in other tools (list_tools, " +
        "get_tool_schema, execute, search_tools)."
    )
    .parameters(JsonObjectSchema.builder().build())
    .build()

  private val listToolsTool: ToolSpecification = ToolSpecification.builder()
    .name("list_tools")
    .description(
      "List the tools exposed by one MCP server known to this meta connector. " +
        "Returns a JSON array (as a string) of `{name, description}`. Call `list_servers` first to obtain a valid `server` slug."
    )
    .parameters(
      JsonObjectSchema.builder()
        .addProperty("server", strField("Slug of the server (from list_servers)."))
        .required(ju.Arrays.asList("server"))
        .build()
    )
    .build()

  private val getToolSchemaTool: ToolSpecification = ToolSpecification.builder()
    .name("get_tool_schema")
    .description(
      "Return the JSON schema of a specific tool exposed by one MCP server. Returns a JSON object " +
        "(as a string) of shape `{server, tool, description, parameters}` where `parameters` follows JSON Schema."
    )
    .parameters(
      JsonObjectSchema.builder()
        .addProperty("server", strField("Slug of the server (from list_servers)."))
        .addProperty("tool", strField("Name of the tool (from list_tools)."))
        .required(ju.Arrays.asList("server", "tool"))
        .build()
    )
    .build()

  private val executeTool: ToolSpecification = ToolSpecification.builder()
    .name("execute")
    .description(
      """Run one or more tool calls against MCP servers in order. Each `calls` entry is `{server, tool, arguments, name}`:
        |- `server`: server slug (from list_servers).
        |- `tool`: tool name (from list_tools).
        |- `arguments`: JSON-encoded **string** of the tool's parameters object. Examples:
        |    - tool that takes `{city: string}` → `"{\"city\": \"Paris\"}"`
        |    - tool that takes nothing → `"{}"`
        |  Always use `get_tool_schema` first to know exactly which keys the tool expects.
        |- `name`: label used as the key in the response.
        |
        |Returns a JSON object (as a string) keyed by each call's name. Each entry is `{ok, result}` for a successful call or `{error}` for a failed one. Non-error results stay in the response; execution continues regardless.
        |
        |### Inter-call references (expression language)
        |Inside the JSON-encoded `arguments` string of a later call, use `${<name>.<path>}` to inject a value extracted from a previous call's result. The engine parses the JSON, substitutes, and re-encodes — placeholders preserve their native type when the whole field value is a single placeholder.
        |- `<name>` is the previous call's `name` (or `call_<idx>`).
        |- `<path>` walks into the entry, which has shape `{ok, result}` (or `{error}`). Use dotted keys and `[idx]` for array indices. The tool's own JSON output is under `.result`.
        |- Example: `"{\"id\": \"${first.result.id}\"}"` to pass the id field returned by the call named `first`.
        |- An unresolved reference produces `{error}` for that call; subsequent calls still run.
        |""".stripMargin
    )
    .parameters(
      JsonObjectSchema.builder()
        .addProperty(
          "calls",
          JsonArraySchema.builder()
            .description(s"Ordered list of tool calls to run, $MaxCalls at most.")
            .items(
              JsonObjectSchema.builder()
                .addProperty("name", strField("Label used as the key in the response."))
                .addProperty("server", strField("Server slug (from list_servers)."))
                .addProperty("tool", strField("Tool name (from list_tools)."))
                .addProperty(
                  "arguments",
                  strField(
                    "JSON-encoded string of the tool's arguments object. " +
                      "Example: \"{\\\"city\\\": \\\"Paris\\\"}\". Use \"{}\" for tools that take no arguments."
                  ),
                )
                .required(ju.Arrays.asList("server", "tool", "name", "arguments"))
                .build()
            )
            .build(),
        )
        .required(ju.Arrays.asList("calls"))
        .build()
    )
    .build()

  private val searchToolsTool: ToolSpecification = ToolSpecification.builder()
    .name("search_tools")
    .description(
      "Search tools across all (or a filtered subset of) MCP servers using BM25 over tool name and description. " +
        "If semantic search is enabled on this meta connector, results are fused with embedding-based similarity (MiniLM-L6-v2). " +
        "Returns a JSON array (as a string) of `{server, name, description, score}` ranked by relevance."
    )
    .parameters(
      JsonObjectSchema.builder()
        .addProperty("query", strField("Free-text query (a few keywords work best)."))
        .addProperty(
          "servers",
          JsonArraySchema.builder()
            .description("Optional list of server slugs to restrict the search. Empty if none specifically searched.")
            .items(strField("Server slug"))
            .build(),
        )
        .required(ju.Arrays.asList("query", "servers"))
        .build()
    )
    .build()

  val toolSpecs: Seq[ToolSpecification] = Seq(
    listServersTool,
    listToolsTool,
    getToolSchemaTool,
    executeTool,
    searchToolsTool,
  )

  val toolSpecsByName: Map[String, ToolSpecification] = toolSpecs.map(t => t.name() -> t).toMap
}

class MetaMcpClient(connector: McpConnector, env: Env, ec: ExecutionContext) extends McpClient {

  private given _env: Env = env
  private given _ec: ExecutionContext = ec

  override def subscribeToResource(uri: String): Unit = ()

  override def unsubscribeFromResource(uri: String): Unit = ()

  override def key(): String = s"meta-${connector.id}"

  override def listTools(): ju.List[ToolSpecification] = MetaMcpClient.toolSpecs.asJava

  // whether the call of a meta tool failed, and the text of its result. The connectors behind are listed and called for
  // the caller described by `attrs`: their rules, their audit events and the token they forward are about it
  def callTool(name: String, arguments: String, attrs: TypedMap): Future[(Boolean, String)] =
    new MetaMcpTools(subConnectors().map(c => connector.servedBehind.map(serve => serve(c)).getOrElse(new MetaConnector(c))), connector.transport.metaOptions.semanticSearchEnabled)
      .call(name, scala.util.Try(Json.parse(Option(arguments).getOrElse("{}"))).getOrElse(JsObject.empty), attrs)

  // the interface of the clients does not say who calls: see `callTool`, that McpConnector uses
  override def executeTool(request: ToolExecutionRequest): ToolExecutionResult = {
    val (isError, text) = try Await.result(callTool(request.name(), request.arguments(), TypedMap.empty), 5.minutes) catch {
      case t: Throwable => (true, s"meta tool '${request.name()}' failed: ${t.getMessage}")
    }
    ToolExecutionResult.builder()
      .isError(isError)
      .result(text)
      .resultText(text)
      .build()
  }

  override def listResources(): ju.List[McpResource] = ju.Collections.emptyList()

  override def listResourceTemplates(): ju.List[McpResourceTemplate] = ju.Collections.emptyList()

  override def readResource(uri: String): McpReadResourceResult = throw new RuntimeException(s"meta MCP connector does not expose resources")

  override def listTools(invocationContext: InvocationContext): ju.List[ToolSpecification] = MetaMcpClient.toolSpecs.asJava

  override def listResources(invocationContext: InvocationContext): ju.List[McpResource] = ju.Collections.emptyList()

  override def listResourceTemplates(invocationContext: InvocationContext): ju.List[McpResourceTemplate] = ju.Collections.emptyList()

  override def listPrompts(): ju.List[McpPrompt] = ju.Collections.emptyList()

  override def readResource(uri: String, invocationContext: InvocationContext): McpReadResourceResult = throw new RuntimeException(s"meta MCP connector does not expose resources")

  override def getPrompt(name: String, arguments: ju.Map[String, AnyRef]): McpGetPromptResult = throw new RuntimeException(s"meta MCP connector does not expose prompts")

  override def checkHealth(): Unit = ()

  override def setRoots(roots: ju.List[McpRoot]): Unit = ()

  override def close(): Unit = ()

  override def executeTool(request: ToolExecutionRequest, invocationContext: InvocationContext): ToolExecutionResult = {
    executeTool(request)
  }

  private def subConnectors(): Seq[McpConnector] = {
    val ext = env.adminExtensions.extension[AiExtension].get
    connector.transport.metaOptions.connectors
      .filter(_ != connector.id)
      .flatMap(cid => ext.states.mcpConnector(cid))
      .filter(_.enabled)
  }

  // its tools have to pass the filters of the meta connector on top of its own
  private class MetaConnector(behind: McpConnector) extends MetaServer {
    private val sub = behind.copy(restrictedBy = behind.restrictedBy ++ connector.filters.map(_.behindMeta))
    override def name: String = sub.name
    override def description: String = sub.description
    override def listed(attrs: TypedMap): Future[Boolean] = Future.successful(true)
    override def tools(attrs: TypedMap): Future[Seq[MetaTool]] = sub.listTools(attrs).map(_.map { t =>
      new MetaTool(t.name(), Option(t.description()).getOrElse(""), McpSupport.schemaToJson(t.parameters()))
    })
    override def call(tool: String, arguments: JsValue, attrs: TypedMap): Future[Either[String, JsValue]] =
      sub.call(tool, Json.stringify(arguments), attrs).map(out => Right(MetaMcpClient.resultOf(out)))
  }
}

// The five meta tools over some servers: the connectors of a `meta` connector, or the ones of an MCP server exposed as meta
class MetaMcpTools(metaServers: Seq[MetaServer], semanticSearch: Boolean)(using ec: ExecutionContext) {

  // whether the call failed, and the text of its result
  def call(name: String, args: JsValue, attrs: TypedMap): Future[(Boolean, String)] = {
    (name match {
      case "list_servers" => handleListServers(attrs)
      case "list_tools" => handleListTools(args, attrs)
      case "get_tool_schema" => handleGetToolSchema(args, attrs)
      case "execute" => handleExecute(args, attrs)
      case "search_tools" => handleSearchTools(args, attrs)
      case other => Future.successful((true, s"unknown meta tool: '$other'"))
    }).recover { case t: Throwable => (true, s"meta tool '$name' failed: ${t.getMessage}") }
  }

  private case class ResolvedServer(slug: String, server: MetaServer)

  // the servers by slug. If two of them share a slug, suffix with a counter.
  private val servers: Seq[ResolvedServer] = {
    val seen = scala.collection.mutable.Map[String, Int]()
    metaServers.map { server =>
      val base = MetaMcpClient.slug(server.name)
      val count = seen.getOrElse(base, 0)
      seen.update(base, count + 1)
      val finalSlug = if (count == 0) base else s"$base-$count"
      ResolvedServer(finalSlug, server)
    }
  }

  private def findServer(slug: String): Option[ResolvedServer] =
    servers.find(_.slug == slug)

  // ---------- list_servers ----------

  private def handleListServers(attrs: TypedMap): Future[(Boolean, String)] =
    Future.sequence(servers.map(s => s.server.listed(attrs).map(listed => s -> listed))).map { all =>
      val arr = JsArray(all.collect { case (s, true) =>
        Json.obj(
          "slug" -> s.slug,
          "name" -> s.server.name,
          "description" -> s.server.description,
        )
      })
      (false, Json.stringify(arr))
    }

  // ---------- list_tools ----------

  private def handleListTools(args: JsValue, attrs: TypedMap): Future[(Boolean, String)] = {
    val serverSlug = args.select("server").asOpt[String].map(_.trim).getOrElse("")
    if (serverSlug.isEmpty) return Future.successful((true, "missing required argument 'server'"))
    findServer(serverSlug) match {
      case None => Future.successful((true, s"unknown server slug '$serverSlug'. Call list_servers to discover available servers."))
      case Some(rs) =>
        rs.server.tools(attrs).map { tools =>
          val arr = JsArray(tools.map(t => Json.obj("name" -> t.name, "description" -> t.description)))
          (false, Json.stringify(arr))
        }.recover { case t => (true, s"failed to list tools for '$serverSlug': ${t.getMessage}") }
    }
  }

  // ---------- get_tool_schema ----------

  private def handleGetToolSchema(args: JsValue, attrs: TypedMap): Future[(Boolean, String)] = {
    val serverSlug = args.select("server").asOpt[String].map(_.trim).getOrElse("")
    val toolName = args.select("tool").asOpt[String].map(_.trim).getOrElse("")
    if (serverSlug.isEmpty) return Future.successful((true, "missing required argument 'server'"))
    if (toolName.isEmpty) return Future.successful((true, "missing required argument 'tool'"))
    findServer(serverSlug) match {
      case None => Future.successful((true, s"unknown server slug '$serverSlug'."))
      case Some(rs) =>
        rs.server.tools(attrs).map { tools =>
          tools.find(_.name == toolName) match {
            case None => (true, s"unknown tool '$toolName' on server '$serverSlug'.")
            case Some(t) =>
              val obj = Json.obj(
                "server" -> serverSlug,
                "tool" -> t.name,
                "description" -> t.description,
                "parameters" -> t.parameters,
              )
              (false, Json.stringify(obj))
          }
        }.recover { case t => (true, s"failed to get schema for '$serverSlug:$toolName': ${t.getMessage}") }
    }
  }

  // ---------- execute ----------

  private def handleExecute(args: JsValue, attrs: TypedMap): Future[(Boolean, String)] = {
    val calls = args.select("calls").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
    if (calls.isEmpty) return Future.successful((true, "missing or empty 'calls' array"))
    if (calls.size > MetaMcpClient.MaxCalls) return Future.successful((true, s"too many calls: ${calls.size}, ${MetaMcpClient.MaxCalls} at most"))
    runSequentially(calls, 0, attrs, Vector.empty).map { entries =>
      (false, Json.stringify(JsObject(entries)))
    }
  }

  private def runSequentially(
                               calls: Seq[JsObject],
                               idx: Int,
                               attrs: TypedMap,
                               acc: Vector[(String, JsValue)],
                             ): Future[Vector[(String, JsValue)]] = {
    if (idx >= calls.size) Future.successful(acc)
    else {
      val raw = calls(idx)
      val name = raw.select("name").asOpt[String].map(_.trim).filter(_.nonEmpty).getOrElse(s"call_$idx")
      runSingle(raw, acc.toMap, attrs)
        .recover { case t: Throwable => Json.obj("error" -> s"unexpected error: ${t.getMessage}") }
        .flatMap(entry => runSequentially(calls, idx + 1, attrs, acc :+ (name -> entry)))
    }
  }

  private def runSingle(
                         raw: JsObject,
                         refCtx: Map[String, JsValue],
                         attrs: TypedMap,
                       ): Future[JsValue] = {
    val serverSlug = raw.select("server").asOpt[String].map(_.trim).getOrElse("")
    val toolName   = raw.select("tool").asOpt[String].map(_.trim).getOrElse("")
    if (serverSlug.isEmpty) return Future.successful(Json.obj("error" -> "missing 'server'"))
    if (toolName.isEmpty)   return Future.successful(Json.obj("error" -> "missing 'tool'"))

    // `arguments` is a JSON-encoded string per the strict-mode schema. Accept legacy
    // `args`/`parameters` objects too, in case the model produced them directly.
    val rawArgs: JsValue =
      raw.value.get("arguments")
        .orElse(raw.value.get("args"))
        .orElse(raw.value.get("parameters"))
        .getOrElse(JsObject.empty)

    val argsTree: Either[String, JsValue] = rawArgs match {
      case JsString(s) =>
        val trimmed = s.trim
        if (trimmed.isEmpty) Right(JsObject.empty)
        else scala.util.Try(Json.parse(trimmed)).toEither.left.map(t => s"invalid JSON in 'arguments': ${t.getMessage}")
      case other => Right(other)
    }

    argsTree.flatMap(t => ExpressionLanguage.expandValue(t, refCtx)) match {
      case Left(err) => Future.successful(Json.obj("error" -> s"unresolved expression: $err"))
      case Right(expandedArgs) =>
        findServer(serverSlug) match {
          case None => Future.successful(Json.obj("error" -> s"unknown server '$serverSlug'"))
          case Some(rs) =>
            rs.server.call(toolName, expandedArgs, attrs)
              .map {
                case Right(result) => Json.obj("ok" -> true, "result" -> result)
                case Left(reason) => Json.obj("error" -> reason)
              }
              .recover { case t: Throwable => Json.obj("error" -> s"call failed: ${t.getMessage}") }
        }
    }
  }

  // ---------- search_tools ----------

  private def handleSearchTools(args: JsValue, attrs: TypedMap): Future[(Boolean, String)] = {
    val query = args.select("query").asOpt[String].map(_.trim).getOrElse("")
    if (query.isEmpty) return Future.successful((true, "missing required argument 'query'"))
    val filterServers = args.select("servers").asOpt[Seq[String]].map(_.toSet).getOrElse(Set.empty[String])
    Future.sequence(servers.map { rs =>
      rs.server.tools(attrs).map(_.map(t => MetaToolEntry(rs.slug, rs.server.name, t))).recover { case _ => Seq.empty[MetaToolEntry] }
    }).map(_.flatten).map { entries =>
      val chunks: Seq[DocChunk] = entries.map(e => DocChunk(
        corpusId = e.serverSlug,
        docId = e.docId,
        title = e.tool.name,
        breadcrumb = Seq(e.serverName),
        heading = None,
        url = "",
        text = e.tool.description,
      ))
      val idx = searchIndex(chunks)
      val byId = entries.map(e => e.docId -> e).toMap
      val filterFn: ((String, ?)) => Boolean = { case (docId, _) =>
        filterServers.isEmpty || byId.get(docId).exists(e => filterServers.contains(e.serverSlug))
      }
      val lex = idx.lexical.search(query, MetaMcpClient.lexicalCandidates).filter(filterFn)
      val sem = idx.semantic.map(_.search(query, MetaMcpClient.semanticCandidates).filter(filterFn)).getOrElse(Seq.empty)
      val fused = HybridSearcher.fuse(lex, sem, chunks.map(c => c.docId -> c).toMap, MetaMcpClient.rrfK, MetaMcpClient.defaultTopK)
      val arr = JsArray(fused.flatMap(r => byId.get(r.chunk.docId).map { e =>
        Json.obj(
          "server" -> e.serverSlug,
          "name" -> e.tool.name,
          "description" -> e.tool.description,
          "score" -> r.score,
        )
      }))
      (false, Json.stringify(arr))
    }.recover { case t => (true, s"search failed: ${t.getMessage}") }
  }

  private def searchIndex(chunks: Seq[DocChunk]): MetaSearchIndex = {
    val held = JsArray(chunks.map(c => Json.arr(c.docId, c.breadcrumb, c.text)))
    MetaMcpClient.searchIndices.get(Json.stringify(Json.arr(semanticSearch, held)).sha256, _ => MetaSearchIndex(
      lexical = LexicalIndex.build(chunks),
      semantic = if (semanticSearch) Some(SemanticIndex.build(chunks)) else None,
    ))
  }
}
