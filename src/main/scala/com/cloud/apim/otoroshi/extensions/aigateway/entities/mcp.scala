package com.cloud.apim.otoroshi.extensions.aigateway.entities

import org.apache.pekko.stream.scaladsl.{Sink, Source}
import com.cloud.apim.otoroshi.extensions.aigateway.agents.InlineFunctions
import com.cloud.apim.otoroshi.extensions.aigateway.entities.McpConnectorTransportKind.Stdio
import com.cloud.apim.otoroshi.extensions.aigateway.mcp.{McpClientKey, McpClientPools, McpProtocol, McpStatelessHttpClient, McpStatelessHttpTransport, MetaMcpClient, MetaServer, OpenApiMcpClient, WsMcpTransport}
import com.google.gson.Gson
import dev.langchain4j.agent.tool.{ToolExecutionRequest, ToolSpecification}
import dev.langchain4j.mcp.client.transport.http.{HttpMcpTransport, StreamableHttpMcpTransport}
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport
import dev.langchain4j.mcp.client.transport.websocket.WebSocketMcpTransport
import dev.langchain4j.mcp.client.*
import dev.langchain4j.model.chat.request.json.*
import otoroshi.api.{GenericResourceAccessApiWithStateAndWriteValidation, Resource, ResourceVersion}
import otoroshi.env.Env
import otoroshi.events.AuditEvent
import otoroshi.models.{EntityLocation, EntityLocationSupport}
import otoroshi.next.extensions.AdminExtensionId
import otoroshi.next.utils.JsonHelpers
import otoroshi.security.IdGenerator
import otoroshi.storage.{BasicStore, RedisLike, RedisLikeStore}
import otoroshi.utils.syntax.implicits.*
import otoroshi.utils.{JsonPathValidator, RegexPool, TypedMap}
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.{AiExtension, AiGatewayExtensionDatastores, AiGatewayExtensionState}
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{ClientHints, McpOAuthFilterUtils}
import play.api.libs.json.*

import java.util.UUID
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.{Duration, DurationLong, FiniteDuration}
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success, Try}
import play.api.libs.ws.WSBodyWritables.given

sealed trait McpConnectorTransportKind {
  def name: String
}

object McpConnectorTransportKind {
  def apply(str: String): McpConnectorTransportKind = str.toLowerCase match {
    case "sse" => Sse
    case "ws" => Websocket
    case "http_langchain" => HttpLangchain
    case "http" => Http
    case "http_2026_07_28" => Http20260728
    case "meta" => Meta
    case "openapi" => Openapi
    case _ => Stdio
  }

  case object Stdio extends McpConnectorTransportKind {
    def name: String = "stdio"
  }

  case object Sse extends McpConnectorTransportKind {
    def name: String = "sse"
  }

  case object Websocket extends McpConnectorTransportKind {
    def name: String = "ws"
  }

  case object Http extends McpConnectorTransportKind {
    def name: String = "http"
  }

  // stateless Streamable HTTP of MCP revision 2026-07-28 (no initialize handshake, per-request metadata)
  case object Http20260728 extends McpConnectorTransportKind {
    def name: String = "http_2026_07_28"
  }

  case object HttpLangchain extends McpConnectorTransportKind {
    def name: String = "http_langchain"
  }

  case object Meta extends McpConnectorTransportKind {
    def name: String = "meta"
  }

  case object Openapi extends McpConnectorTransportKind {
    def name: String = "openapi"
  }
}

case class McpConnectorTransportStdioOption(raw: JsObject) {
  lazy val command: String = raw.select("command").asString
  lazy val args: Seq[String] = raw.select("args").asOpt[Seq[String]].getOrElse(Seq.empty)
  lazy val env: Map[String, String] = raw.select("env").asOpt[Map[String, String]].getOrElse(Map.empty)
  lazy val log: Boolean = raw.select("log").asOptBoolean.getOrElse(false)
}

case class McpConnectorTransportSseOption(raw: JsObject) {
  lazy val url: String = raw.select("url").asString
  lazy val headers: Map[String, String] = raw.select("headers").asOpt[Map[String, String]].getOrElse(Map.empty)
  lazy val timeout: FiniteDuration = raw.select("timeout").asOpt[Long].map(_.millis).getOrElse(3.minutes)
  lazy val log: Boolean = raw.select("log").asOptBoolean.getOrElse(false)
}

case class McpConnectorTransportMetaOption(raw: JsObject) {
  lazy val connectors: Seq[String] = raw.select("connectors").asOpt[Seq[String]].getOrElse(Seq.empty)
  lazy val semanticSearchEnabled: Boolean = raw.select("semantic_search_enabled").asOpt[Boolean].getOrElse(false)
}

case class McpConnectorTransportOpenApiOption(raw: JsObject) {
  // OpenAPI spec source: a URL to fetch (cached) OR an inline spec (JsObject, or a JsString of JSON/YAML)
  lazy val specUrl: Option[String] = raw.select("spec_url").asOpt[String].map(_.trim).filter(_.nonEmpty)
  lazy val spec: Option[JsValue] = raw.value.get("spec").filterNot(_ == JsNull).filterNot {
    case JsString(s) => s.trim.isEmpty
    case _ => false
  }
  // base URL of the target API. Defaults to the spec's first `servers[].url` when not set.
  lazy val baseUrl: Option[String] = raw.select("base_url").asOpt[String].map(_.trim).filter(_.nonEmpty)
  // static headers (downstream auth) sent on every call to the target API
  lazy val headers: Map[String, String] = raw.select("headers").asOpt[Map[String, String]].getOrElse(Map.empty)
  lazy val timeout: FiniteDuration = raw.select("timeout").asOpt[Long].map(_.millis).getOrElse(3.minutes)
  lazy val log: Boolean = raw.select("log").asOptBoolean.getOrElse(false)
  // operation filtering (glob/regex via RegexPool, like include/exclude functions)
  lazy val includeOperationIds: Seq[String] = raw.select("include_operation_ids").asOpt[Seq[String]].getOrElse(Seq.empty)
  lazy val excludeOperationIds: Seq[String] = raw.select("exclude_operation_ids").asOpt[Seq[String]].getOrElse(Seq.empty)
  lazy val includeTags: Seq[String] = raw.select("include_tags").asOpt[Seq[String]].getOrElse(Seq.empty)
  lazy val excludeTags: Seq[String] = raw.select("exclude_tags").asOpt[Seq[String]].getOrElse(Seq.empty)
  // when true, expose a small meta-style surface (search_operations/get_operation_schema/execute) instead of N tools
  lazy val exposeAsMeta: Boolean = raw.select("expose_as_meta").asOptBoolean.getOrElse(false)
  // TTL of the cached parsed spec when fetched from a URL
  lazy val cacheTtl: FiniteDuration = raw.select("cache_ttl").asOpt[Long].map(_.millis).getOrElse(10.minutes)
  // optional allow-list of target hosts (empty = no restriction, base URL is operator-configured)
  lazy val allowedHosts: Seq[String] = raw.select("allowed_hosts").asOpt[Seq[String]].getOrElse(Seq.empty)
}

case class McpConnectorTransport(kind: McpConnectorTransportKind = McpConnectorTransportKind.Stdio, options: JsObject = Json.obj()) {
  lazy val isStdio: Boolean = kind == McpConnectorTransportKind.Stdio
  lazy val isSse: Boolean = kind == McpConnectorTransportKind.Sse
  lazy val isMeta: Boolean = kind == McpConnectorTransportKind.Meta
  lazy val isOpenapi: Boolean = kind == McpConnectorTransportKind.Openapi
  lazy val stdioOptions: McpConnectorTransportStdioOption = McpConnectorTransportStdioOption(options)
  lazy val sseOptions: McpConnectorTransportSseOption = McpConnectorTransportSseOption(options)
  lazy val metaOptions: McpConnectorTransportMetaOption = McpConnectorTransportMetaOption(options)
  lazy val openapiOptions: McpConnectorTransportOpenApiOption = McpConnectorTransportOpenApiOption(options)
  // the copies a server makes of its connectors share their transport: both are read once for all of them
  lazy val sha: String = json.stringify.sha256
  lazy val hasExpressions: Boolean = options.stringify.contains("${")

  def json: JsValue = McpConnectorTransport.format.writes(this)
}

object McpConnectorTransport {
  val format = new Format[McpConnectorTransport] {
    override def reads(json: JsValue): JsResult[McpConnectorTransport] = Try {
      McpConnectorTransport(
        kind = McpConnectorTransportKind.apply(json.select("kind").asOpt[String].getOrElse("stdio")),
        options = json.select("options").asOpt[JsObject].getOrElse(Json.obj()),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }

    override def writes(o: McpConnectorTransport): JsValue = Json.obj(
      "kind" -> o.kind.name,
      "options" -> o.options,
    )
  }
}

case class McpConnectorPoolSettings(size: Int = 1) {
  def json: JsValue = Json.obj("size" -> size)
}

/**
 * What restricts the items of an MCP connector or of an MCP server (its lists of names, its rules, the scopes and the
 * rate limits of its tools) is read entry by entry. An entry that can not be read closes what it was written for, it
 * never counts as an absent one: it is said by the logs, and an entity holding one is not saved.
 */
object McpRestrictions {

  private val Unreadable = "(unreadable)"
  // a scope no caller has, whatever its token says (see McpProxyEndpointConfig.toolAllowedForScopes)
  val UnreadableScope: String = Unreadable
  // a rate limit that lets no call through (zero and the other negative ones are no limit)
  val UnreadableLimit: Long = Long.MinValue
  // a pattern no name matches, and one every name matches
  private val NoName = s"(?!)$Unreadable"
  private val AnyName = s"(?s).*|$Unreadable"

  private val NameFields = Seq("functions", "resources", "resource_templates", "resource_template_uris", "prompts")
    .flatMap(kind => Seq(s"include_$kind", s"exclude_$kind"))

  // null, and what a form leaves in a field nobody filled
  def isBlank(value: JsValue): Boolean = value match {
    case JsNull          => true
    case JsString(text)  => text.trim.isEmpty
    case JsArray(values) => values.isEmpty
    case JsObject(keys)  => keys.isEmpty
    case _               => false
  }

  private def field(json: JsValue, name: String): Option[JsValue] = json match {
    case JsObject(fields) => fields.get(name).filterNot(isBlank)
    case _                => None
  }

  // an `include_*` or `exclude_*` field: a list of patterns, or a single one
  def names(json: JsValue, name: String): Seq[String] = {
    val closed = if (name.startsWith("include_")) NoName else AnyName
    field(json, name) match {
      case None                    => Seq.empty
      case Some(JsString(pattern)) => Seq(pattern)
      case Some(JsArray(values))   => values.toSeq.map(_.asOpt[String].getOrElse(closed))
      case Some(_)                 => Seq(closed)
    }
  }

  // the patterns are regular expressions, `*` alone is every name
  private def isPattern(pattern: String): Boolean = pattern == "*" || Try(java.util.regex.Pattern.compile(pattern)).isSuccess

  // a pattern that is not a regular expression includes nothing, and excludes everything
  def allowsName(name: String, include: Seq[String], exclude: Seq[String]): Boolean = {
    def matches(pattern: String, otherwise: Boolean): Boolean = pattern == "*" || Try(RegexPool.regex(pattern).matches(name)).getOrElse(otherwise)
    (include.isEmpty || include.exists(p => matches(p, otherwise = false))) && !exclude.exists(p => matches(p, otherwise = true))
  }

  private def perTool[T](json: JsValue, name: String, unreadable: T)(read: JsValue => Option[T]): Map[String, T] = field(json, name) match {
    case None                  => Map.empty
    case Some(JsObject(tools)) => tools.toMap.map { case (tool, value) => tool -> read(value).getOrElse(unreadable) }
    case Some(_)               => Map("*" -> unreadable)
  }

  // the scopes of each tool: a list, or a text separated by commas
  def toolScopes(json: JsValue): Map[String, Seq[String]] = perTool(json, "tool_scopes", Seq(UnreadableScope)) {
    case JsString(scopes) => Some(scopes.split(",").map(_.trim).toSeq).filter(_.nonEmpty)
    case scopes           => scopes.asOpt[Seq[String]]
  }

  // the calls per minute of each tool: a number, or a text holding one
  def toolRateLimits(json: JsValue): Map[String, Long] = perTool(json, "tool_rate_limits", UnreadableLimit) {
    case JsString(limit) => limit.trim.toLongOption
    case limit           => limit.asOpt[Long]
  }

  // a condition of a rule that can not be read, or whose path is not one: kept as it was written, it lets nobody
  // through in `allow_rules` and stops everybody in `disallow_rules`
  def unreadableCondition(json: JsValue): JsonPathValidator = JsonPathValidator(Unreadable, json)
  def isUnreadable(condition: JsonPathValidator): Boolean = condition.path == Unreadable
  def condition(json: JsValue): JsonPathValidator =
    JsonPathValidator.format.reads(json).asOpt
      .filter(c => Try(com.jayway.jsonpath.JsonPath.compile(c.path)).isSuccess)
      .getOrElse(unreadableCondition(json))

  // the fields of a connector, or of the config of a server, that can not be read
  def unreadable(json: JsValue): Seq[String] = {
    val lists = NameFields.flatMap { f =>
      names(json, f).zipWithIndex.collect { case (p, idx) if p == NoName || p == AnyName || !isPattern(p) => s"$f[$idx]" }
    }
    val scopes = toolScopes(json).toSeq.collect { case (tool, s) if s.contains(UnreadableScope) => s"tool_scopes.$tool" }
    val limits = toolRateLimits(json).toSeq.collect { case (tool, UnreadableLimit) => s"tool_rate_limits.$tool" }
    val rules = Seq("allow_rules", "disallow_rules").flatMap { f =>
      field(json, f) match {
        case None                       => Seq.empty
        case Some(JsObject(categories)) => categories.toSeq.flatMap {
          case (category, _) if !McpConnectorRules.Categories.contains(category) => Seq(s"$f.$category")
          case (category, value) => McpConnectorCategoryRules.format.reads(value).asOpt.toSeq.flatMap(_.rules.toSeq).flatMap {
            case (name, conditions) => conditions.zipWithIndex.collect { case (c, idx) if isUnreadable(c) => s"$f.$category.$name[$idx]" }
          }
        }
        case Some(_)                    => Seq(f)
      }
    }
    lists ++ scopes.sorted ++ limits.sorted ++ rules
  }

  private def said(fields: Seq[String]): String = fields.take(10).map(f => s"'$f'").mkString(", ") + (if (fields.size > 10) ", ..." else "")

  // asked before an entity is saved
  def validateJson(json: JsValue): Either[String, Unit] = unreadable(json) match {
    case Seq()  => Right(())
    case fields => Left(s"these restrictions can not be read: ${said(fields)}")
  }

  // the last time something was said by the logs, to say it once a minute
  private val lastSaid = new TrieMap[String, Long]()
  def onceAMinute(key: String)(say: => Unit): Unit = {
    val now = System.currentTimeMillis()
    if (lastSaid.get(key).forall(_ < now - 60000L)) {
      if (lastSaid.size > 1000) lastSaid.clear()
      lastSaid.put(key, now)
      say
    }
  }

  def warnUnreadable(what: String, json: JsValue): Unit = {
    val fields = unreadable(json)
    if (fields.nonEmpty) {
      val message = s"$what has restrictions that can not be read, what they are written for is closed: ${said(fields)}"
      onceAMinute(message)(AiExtension.logger.warn(message))
    }
  }
}

case class McpConnectorCategoryRules(rules: Map[String, Seq[JsonPathValidator]] = Map.empty) {
  def json: JsValue = McpConnectorCategoryRules.format.writes(this)
  def rulesFor(name: String): Option[Seq[JsonPathValidator]] = {
    rules.get(name).orElse(rules.get("*"))
  }
  // as `allow_rules`: an item without a rule is allowed, one with a rule needs all its conditions
  def allows(name: String, ctx: => JsValue)(using env: Env): Boolean =
    rulesFor(name).forall(_.forall(c => !McpRestrictions.isUnreadable(c) && c.validate(ctx)))
  // as `disallow_rules`: an item is refused when all the conditions of its rule are met
  def refuses(name: String, ctx: => JsValue)(using env: Env): Boolean =
    rulesFor(name).exists(_.forall(c => McpRestrictions.isUnreadable(c) || c.validate(ctx)))
  def merge(other: McpConnectorCategoryRules): McpConnectorCategoryRules = {
    val allKeys = rules.keySet ++ other.rules.keySet
    val merged = allKeys.map { k =>
      k -> (rules.getOrElse(k, Seq.empty) ++ other.rules.getOrElse(k, Seq.empty))
    }.toMap
    McpConnectorCategoryRules(merged)
  }
}

object McpConnectorCategoryRules {
  val empty = McpConnectorCategoryRules()
  val format = new Format[McpConnectorCategoryRules] {
    override def writes(o: McpConnectorCategoryRules): JsValue = JsObject(o.rules.map {
      case (k, v) => k -> JsArray(v.map(c => if (McpRestrictions.isUnreadable(c)) c.value else JsonPathValidator.format.writes(c)))
    })
    override def reads(json: JsValue): JsResult[McpConnectorCategoryRules] = JsSuccess(McpConnectorCategoryRules(json match {
      case JsObject(rules)                => rules.toMap.map {
        case (name, JsArray(conditions)) => name -> conditions.toSeq.map(McpRestrictions.condition)
        case (name, other)               => name -> Seq(McpRestrictions.unreadableCondition(other))
      }
      case blank if McpRestrictions.isBlank(blank) => Map.empty
      case other                          => Map("*" -> Seq(McpRestrictions.unreadableCondition(other)))
    }))
  }
}

case class McpConnectorRules(
  toolRules: McpConnectorCategoryRules = McpConnectorCategoryRules.empty,
  promptRules: McpConnectorCategoryRules = McpConnectorCategoryRules.empty,
  resourceRules: McpConnectorCategoryRules = McpConnectorCategoryRules.empty,
  resourceTemplatesRules: McpConnectorCategoryRules = McpConnectorCategoryRules.empty,
) {
  def json: JsValue = McpConnectorRules.format.writes(this)
  def merge(other: McpConnectorRules): McpConnectorRules = McpConnectorRules(
    toolRules = toolRules.merge(other.toolRules),
    promptRules = promptRules.merge(other.promptRules),
    resourceRules = resourceRules.merge(other.resourceRules),
    resourceTemplatesRules = resourceTemplatesRules.merge(other.resourceTemplatesRules),
  )
}

object McpConnectorRules {
  val empty = McpConnectorRules()
  val Categories = Seq("tool_rules", "prompt_rules", "resource_rules", "resource_templates_rules")

  // What the conditions of the rules look at: the caller, the route and the request, under the names the rules of the
  // budgets give them. What a call does not have is left out. The attributes of the call are there too, under the names
  // otoroshi gives them (`$['otoroshi.core.ApiKey']`), as they were the only ones before.
  def context(attrs: TypedMap): JsValue = attrs.json.asOpt[JsObject].getOrElse(Json.obj()) ++ JsObject(Seq[Option[(String, JsValue)]](
    attrs.get(otoroshi.plugins.Keys.ApiKeyKey).map(key => "apikey" -> (key.lightJson ++ Json.obj("enabled" -> key.enabled))),
    attrs.get(otoroshi.plugins.Keys.UserKey).map(user => "user" -> user.lightJson),
    attrs.get(otoroshi.next.plugins.Keys.RouteKey).map(route => "route" -> route.json),
    attrs.get(otoroshi.plugins.Keys.RequestKey).map(request => "request" -> JsonHelpers.requestToJson(request, attrs)),
  ).flatten)

  val format = new Format[McpConnectorRules] {
    override def writes(o: McpConnectorRules): JsValue = Json.obj(
      "tool_rules" -> o.toolRules.json,
      "prompt_rules" -> o.promptRules.json,
      "resource_rules" -> o.resourceRules.json,
      "resource_templates_rules" -> o.resourceTemplatesRules.json,
    )
    override def reads(json: JsValue): JsResult[McpConnectorRules] = Try {
      // rules that are not an object can not be read: they are the ones of every category
      def category(name: String): McpConnectorCategoryRules = (json match {
        case JsObject(categories) => categories.get(name)
        case other                => Some(other)
      }).flatMap(McpConnectorCategoryRules.format.reads(_).asOpt).getOrElse(McpConnectorCategoryRules.empty)
      McpConnectorRules(
        toolRules = category("tool_rules"),
        promptRules = category("prompt_rules"),
        resourceRules = category("resource_rules"),
        resourceTemplatesRules = category("resource_templates_rules"),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

// The filters and the rules of a connector, or of a server that serves it: an item has to pass the lists of names, then
// the rules. They look at the names the items have on the server they come from.
case class McpItemFilters(
  includeFunctions: Seq[String] = Seq.empty,
  excludeFunctions: Seq[String] = Seq.empty,
  includeResources: Seq[String] = Seq.empty,
  excludeResources: Seq[String] = Seq.empty,
  includeResourceTemplates: Seq[String] = Seq.empty,
  excludeResourceTemplates: Seq[String] = Seq.empty,
  includeResourceTemplateUris: Seq[String] = Seq.empty,
  excludeResourceTemplateUris: Seq[String] = Seq.empty,
  includePrompts: Seq[String] = Seq.empty,
  excludePrompts: Seq[String] = Seq.empty,
  allowRules: McpConnectorRules = McpConnectorRules.empty,
  disallowRules: McpConnectorRules = McpConnectorRules.empty,
) {
  private def rulesAllow(name: String, ctx: => JsValue)(category: McpConnectorRules => McpConnectorCategoryRules)(using env: Env): Boolean =
    !category(disallowRules).refuses(name, ctx) && category(allowRules).allows(name, ctx)

  // what filters written where the meta tools are shown say of the tools behind these. A list that only names meta tools
  // chooses the ones that are shown, and nothing else
  def behindMeta: McpItemFilters =
    if (includeFunctions.nonEmpty && includeFunctions.forall(MetaMcpClient.toolSpecsByName.contains)) copy(includeFunctions = Seq.empty) else this

  def hasToolRules: Boolean = allowRules.toolRules.rules.nonEmpty || disallowRules.toolRules.rules.nonEmpty

  def allowsTool(name: String, ctx: => JsValue)(using env: Env): Boolean =
    McpRestrictions.allowsName(name, includeFunctions, excludeFunctions) && rulesAllow(name, ctx)(_.toolRules)

  // the rules of a resource are written under its name, or under its uri
  def allowsResource(name: String, uri: String, ctx: => JsValue)(using env: Env): Boolean = {
    val ruleOnUri = Seq(allowRules, disallowRules).exists(_.resourceRules.rules.contains(uri))
    McpRestrictions.allowsName(name, includeResources, excludeResources) &&
      rulesAllow(name, ctx)(_.resourceRules) && (!ruleOnUri || allowsResourceUri(uri, ctx))
  }
  def allowsResourceUri(uri: String, ctx: => JsValue)(using env: Env): Boolean = rulesAllow(uri, ctx)(_.resourceRules)

  def allowsResourceTemplate(name: String, uriTemplate: String, ctx: => JsValue)(using env: Env): Boolean =
    McpRestrictions.allowsName(name, includeResourceTemplates, excludeResourceTemplates) &&
      McpRestrictions.allowsName(uriTemplate, includeResourceTemplateUris, excludeResourceTemplateUris) &&
      rulesAllow(name, ctx)(_.resourceTemplatesRules)

  def allowsPrompt(name: String, ctx: => JsValue)(using env: Env): Boolean =
    McpRestrictions.allowsName(name, includePrompts, excludePrompts) && rulesAllow(name, ctx)(_.promptRules)
}

// Audit for the MCP *client* side: every call this gateway makes to an upstream MCP server through an
// McpConnector (tools/list, tools/call, resources/*, prompts/*, ...). Mirrors McpAuditHelper which audits
// the MCP *server*/exposure side. Gated per-connector by `McpConnector.auditEvents`.
object McpClientAudit {

  def emit(connector: McpConnector, operation: String, request: JsValue, duration: Long, error: Option[String], attrs: TypedMap, response: JsValue = JsNull)(using env: Env): Unit = {
    if (!connector.auditEvents) return
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    // request_id = Otoroshi snowflake of the triggering request, for correlation across LLMUsageAudit /
    // McpAudit / McpClientAudit events (null when called out of a request context, e.g. meta connector).
    val requestId = attrs.get(otoroshi.plugins.Keys.SnowFlakeKey)
    AuditEvent.generic("McpClientAudit") {
      Json.obj(
        "request_id" -> requestId.map(JsString.apply).getOrElse(JsNull).asValue,
        "mcp_connector_id" -> connector.id,
        "mcp_connector_name" -> connector.name,
        "mcp_connector_kind" -> connector.transport.kind.name,
        "mcp_operation" -> operation,
        "mcp_request" -> request,
        "mcp_response" -> response,
        "duration" -> duration,
        "status" -> (if (error.isEmpty) "success" else "error"),
        "error" -> error.map(_.json).getOrElse(JsNull).asValue,
        "user" -> EventCaller.user(user),
        "apikey" -> EventCaller.apikey(apikey),
        "route" -> EventCaller.route(route),
      )
    }.toAnalytics()
  }

  // Real-time metrics for upstream MCP calls (always on when env metrics are enabled, independent of the
  // opt-in audit events). Flat metric names (Otoroshi's String metric API carries no tags), the operation
  // is encoded in the name. Exposed through Otoroshi's metrics endpoint (prometheus / json export).
  def markMetrics(operation: String, durationMs: Long, isError: Boolean)(using env: Env): Unit = {
    if (!env.metricsEnabled) return
    val op = operation.replace('/', '.')
    env.metrics.counterInc("mcp.client.calls")
    env.metrics.counterInc(s"mcp.client.$op.calls")
    if (isError) {
      env.metrics.counterInc("mcp.client.errors")
      env.metrics.counterInc(s"mcp.client.$op.errors")
    }
    env.metrics.timerUpdate(s"mcp.client.$op.duration", durationMs, java.util.concurrent.TimeUnit.MILLISECONDS)
  }

  // wraps an upstream operation: times it, records metrics (always), and emits a success/error audit event
  // when it completes (only if the connector has audit events enabled).
  // `toResponse` turns the result into the json logged as mcp_response (the full raw upstream payload).
  def audited[T](connector: McpConnector, operation: String, request: JsValue, attrs: TypedMap)(toResponse: T => JsValue)(f: => Future[T])(using ec: ExecutionContext, env: Env): Future[T] = {
    val start = System.currentTimeMillis()
    f.andThen {
      case Success(v) =>
        val dur = System.currentTimeMillis() - start
        markMetrics(operation, dur, isError = false)
        emit(connector, operation, request, dur, None, attrs, Try(toResponse(v)).getOrElse(JsNull))
      case Failure(ex) =>
        val dur = System.currentTimeMillis() - start
        markMetrics(operation, dur, isError = true)
        emit(connector, operation, request, dur, Some(ex.getMessage), attrs)
    }
  }
}

case class McpConnector(
  location: EntityLocation = EntityLocation.default,
  id: String,
  enabled: Boolean,
  name: String,
  description: String = "",
  tags: Seq[String] = Seq.empty,
  metadata: Map[String, String] = Map.empty,
  pool: McpConnectorPoolSettings = McpConnectorPoolSettings(),
  transport: McpConnectorTransport = McpConnectorTransport(),
  strict: Boolean = true,
  includeFunctions: Seq[String] = Seq.empty,
  excludeFunctions: Seq[String] = Seq.empty,
  includeResources: Seq[String] = Seq.empty,
  excludeResources: Seq[String] = Seq.empty,
  includeResourceTemplates: Seq[String] = Seq.empty,
  excludeResourceTemplates: Seq[String] = Seq.empty,
  includeResourceTemplateUris: Seq[String] = Seq.empty,
  excludeResourceTemplateUris: Seq[String] = Seq.empty,
  includePrompts: Seq[String] = Seq.empty,
  excludePrompts: Seq[String] = Seq.empty,
  allowRules: McpConnectorRules = McpConnectorRules.empty,
  disallowRules: McpConnectorRules = McpConnectorRules.empty,
  forwardAuth: Boolean = false,
  auditEvents: Boolean = false,
  // the hints of the client of the call (ChatGPT: its end user, its conversation) and the request id go to the
  // upstream server, as headers and in the `_meta` of the tool calls (see ClientHints). Off: nothing of the client.
  forwardClientHints: Boolean = false,
  // the filters of the server serving it (see McpProxyEndpointConfig.applyFiltersTo), on top of its own: an item has to
  // pass all of them. Never written
  restrictedBy: Seq[McpItemFilters] = Seq.empty,
  // how the server serving a connector of kind `meta` serves the connectors behind it: as its own. Without a server, they
  // are the ones of this connector (see MetaMcpClient). Never written
  servedBehind: Option[McpConnector => MetaServer] = None,
) extends EntityLocationSupport {
  override def internalId: String = id

  override def theName: String = name

  override def theDescription: String = description

  override def theTags: Seq[String] = tags

  override def theMetadata: Map[String, String] = metadata

  override def json: JsValue = McpConnector.format.writes(this)

  // what the clients are made with, whoever calls: when it changes, the ones that are kept are not used anymore
  def clientSettings: String = Seq(
    transport.sha, name, pool.size, forwardAuth, metadata.getOrElse("version", "1.0"), legacyProtocolVersion, metadata.getOrElse("timeout", ""),
  ).mkString("\n").sha256

  // the transports whose clients send headers with what they are asked
  private lazy val clientHeaders: Boolean = transport.kind match {
    case McpConnectorTransportKind.Stdio | McpConnectorTransportKind.Meta | McpConnectorTransportKind.Openapi => false
    case _                                                                                                    => true
  }

  private def clientDependsOnCaller: Boolean = transport.kind match {
    case McpConnectorTransportKind.Meta | McpConnectorTransportKind.Openapi => false
    case _                                                                  => forwardAuth || transport.hasExpressions
  }

  // what a client is made with for a caller, and whether it would be the same without one
  private def clientTarget(resolved: (McpConnectorTransport, Map[String, String]))(using env: Env): (String, Boolean) = {
    def hash(target: (McpConnectorTransport, Map[String, String])): String = {
      val headers = if (clientHeaders) target._2.toSeq.sorted else Seq.empty
      Json.stringify(Json.obj("options" -> (target._1.options - "headers"), "headers" -> headers.map { case (k, v) => Json.arr(k, v) })).sha256
    }
    val target = hash(resolved)
    (target, target == hash(resolvedTransportAndHeaders(TypedMap.empty)))
  }

  /**
   * What tells the callers apart for the server of this connector: the token it forwards, what its settings read of them,
   * the hints of their client. Its answers can be different for each value. Nothing when it calls it the same way for all.
   */
  def callerTarget(attrs: TypedMap)(using env: Env): Option[String] = transport.kind match {
    case McpConnectorTransportKind.Meta | McpConnectorTransportKind.Openapi => None
    case _ if !(clientDependsOnCaller || forwardClientHints)                => None
    case _ =>
      // the headers of the hints hold the id of the request
      val target = clientTarget(copy(forwardClientHints = false).resolvedTransportAndHeaders(attrs))._1
      Some(if (forwardClientHints) s"$target|${ClientHints.upstreamMeta(attrs).stringify}" else target)
  }

  // EL-evaluated transport + computed headers (incl. forwardAuth / {input_token} substitution).
  // Shared by buildClient (langchain4j path) and the raw JSON-RPC passthrough (Http kind).
  private def resolvedTransportAndHeaders(attrs: TypedMap)(using env: Env): (McpConnectorTransport, Map[String, String]) = {
    // each text of the options is evaluated apart
    val finaltransport = transport.copy(options = transport.options.evaluateElOnStrings(attrs).asObject)
    val inputToken: String = if (forwardAuth) {
      attrs.get(McpOAuthFilterUtils.McpUserAuthTokenKey)
        // .orElse(attrs.get(otoroshi.plugins.Keys.MatchedRawInputTokenKey)) // TODO: use MatchedRawInputTokenKey
        .orElse(
          attrs.get(otoroshi.plugins.Keys.RequestKey)
            .flatMap(_.headers.get("Authorization")).map(_.replaceFirst("Bearer ", ""))
        )
        .getOrElse("--")
    } else "--"
    val headers: Map[String, String] = if (forwardAuth) finaltransport.sseOptions.headers.view.mapValues(_.applyOnWithPredicate(_.contains("{input_token}"))(_.replace("{input_token}", inputToken))).toMap else transport.sseOptions.headers
    (finaltransport, if (forwardClientHints) headers ++ otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.ClientHints.upstreamHeaders(attrs) else headers)
  }

  // true when this connector talks to an upstream MCP server over our own streamable-HTTP transport.
  // For those we can proxy the raw JSON-RPC payloads and keep full fidelity (_meta, annotations,
  // outputSchema, structuredContent, rich content blocks) instead of going through the lossy
  // langchain4j McpClient/ToolSpecification abstraction.
  def isRawHttpTransport: Boolean = transport.kind == McpConnectorTransportKind.Http || isStatelessHttpTransport

  def isStatelessHttpTransport: Boolean = transport.kind == McpConnectorTransportKind.Http20260728

  // protocol version requested by the initialize-based transports (metadata `protocol_version` overrides it)
  private def legacyProtocolVersion: String = metadata.getOrElse("protocol_version", McpProtocol.V2025_11_25)

  private def statelessClient(attrs: TypedMap)(using ec: ExecutionContext, env: Env): McpStatelessHttpClient = {
    val (finaltransport, hdrs) = resolvedTransportAndHeaders(attrs)
    val opts = finaltransport.sseOptions
    new McpStatelessHttpClient(opts.url, hdrs, opts.timeout, opts.log, name, metadata.getOrElse("version", "1.0"))
  }

  private def parseSseRaw(body: String): Seq[JsValue] = {
    body.split("\\r?\\n\\r?\\n").toSeq.flatMap { event =>
      val data = event.split("\\r?\\n").iterator
        .filter(_.startsWith("data:"))
        .map(_.stripPrefix("data:").stripPrefix(" "))
        .mkString("\n")
      if (data.isEmpty) None else Try(Json.parse(data)).toOption
    }
  }

  private def rawHttpPost(url: String, headers: Seq[(String, String)], timeout: FiniteDuration, body: JsValue)(using ec: ExecutionContext, env: Env): Future[(Option[String], Seq[JsValue])] = {
    env.Ws.url(url)
      .withHttpHeaders(headers*)
      .withRequestTimeout(timeout)
      .withMethod("POST")
      .withBody(body.stringify)
      .execute()
      .map { resp =>
        val sid = resp.headers.find { case (k, _) => k.equalsIgnoreCase("Mcp-Session-Id") }.flatMap(_._2.headOption)
        val ctype = resp.headers.collectFirst { case (k, v) if k.equalsIgnoreCase("Content-Type") => v.headOption.getOrElse("") }.getOrElse("")
        val nodes: Seq[JsValue] =
          if (ctype.contains("text/event-stream")) parseSseRaw(resp.body)
          else if (resp.body.trim.nonEmpty) Try(Json.parse(resp.body)).toOption.toSeq
          else Seq.empty
        (sid, nodes)
      }
  }

  // raw JSON-RPC call to the upstream streamable-HTTP MCP server: initialize handshake (to obtain the
  // Mcp-Session-Id), then the actual request. Returns the raw `result` object of the response.
  def rawHttpRpc(method: String, params: JsValue, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[JsValue] = {
    if (isStatelessHttpTransport) return statelessClient(attrs).call(method, params.asOpt[JsObject].getOrElse(Json.obj()))
    val (finaltransport, hdrs) = resolvedTransportAndHeaders(attrs)
    val opts = finaltransport.sseOptions
    val url = opts.url
    val timeout = opts.timeout
    val baseHeaders: Seq[(String, String)] = Seq(
      "Content-Type" -> "application/json",
      "Accept" -> "application/json, text/event-stream",
    ) ++ hdrs.toSeq
    val protocolVersion: String = legacyProtocolVersion
    val clientVersion: String = metadata.getOrElse("version", "1.0").toString
    val initBody = Json.obj(
      "jsonrpc" -> "2.0", "id" -> 0, "method" -> "initialize",
      "params" -> Json.obj(
        "protocolVersion" -> protocolVersion,
        "capabilities" -> Json.obj(),
        "clientInfo" -> Json.obj("name" -> name, "version" -> clientVersion),
      ),
    )
    rawHttpPost(url, baseHeaders, timeout, initBody).flatMap { case (sid, _) =>
      val sessHeaders = baseHeaders ++ sid.map(s => "Mcp-Session-Id" -> s).toSeq
      rawHttpPost(url, sessHeaders, timeout, Json.obj("jsonrpc" -> "2.0", "method" -> "notifications/initialized")).flatMap { _ =>
        rawHttpPost(url, sessHeaders, timeout, Json.obj("jsonrpc" -> "2.0", "id" -> 1, "method" -> method, "params" -> params)).map { case (_, nodes) =>
          val envelope = nodes.find(n => (n \ "result").toOption.isDefined || (n \ "error").toOption.isDefined).orElse(nodes.lastOption).getOrElse(Json.obj())
          (envelope \ "result").asOpt[JsValue].getOrElse {
            (envelope \ "error").asOpt[JsValue] match {
              case Some(err) => throw new RuntimeException(s"upstream mcp error: ${err.stringify}")
              case None => Json.obj()
            }
          }
        }
      }
    }
  }

  // raw, full-fidelity tools/list for Http connectors (preserves _meta/annotations/outputSchema/title).
  def rawListTools(attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Seq[JsObject]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    McpClientAudit.audited[Seq[JsObject]](this, "tools/list", Json.obj("raw" -> true), attrs)(rs => Json.obj("tools" -> JsArray(rs))) {
      val toolsF: Future[Seq[JsObject]] =
        if (isStatelessHttpTransport) statelessClient(attrs).listTools()
        else rawHttpRpc("tools/list", Json.obj(), attrs).map(result => (result \ "tools").asOpt[Seq[JsObject]].getOrElse(Seq.empty))
      toolsF.map { tools =>
        tools.filter { tool =>
          val tname = (tool \ "name").asOpt[String].getOrElse("")
          allowsTool(tname, ctx)
        }
      }
    }
  }

  // raw, full-fidelity tools/call for Http connectors (preserves content/structuredContent/_meta/isError).
  def rawCallTool(name: String, args: String, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[JsObject] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    McpClientAudit.audited[JsObject](this, "tools/call", Json.obj("raw" -> true, "name" -> name, "arguments" -> (Try(Json.parse(args)).getOrElse(JsString(args)): JsValue)), attrs)(res => res) {
      if (allowsTool(name, ctx)) {
        val argsJson: JsValue = Try(Json.parse(args)).getOrElse(Json.obj())
        val hintsMeta = if (forwardClientHints) otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.ClientHints.upstreamMeta(attrs) else Json.obj()
        rawHttpRpc("tools/call", Json.obj("name" -> name, "arguments" -> argsJson) ++ (if (hintsMeta.keys.isEmpty) Json.obj() else Json.obj("_meta" -> hintsMeta)), attrs).map {
          case o: JsObject => o
          case other => Json.obj("content" -> Json.arr(Json.obj("type" -> "text", "text" -> other.stringify)))
        }
      } else {
        Future.successful(Json.obj("isError" -> true, "content" -> Json.arr(Json.obj("type" -> "text", "text" -> s"you cannot call tool named: '${name}'"))))
      }
    }
  }

  // raw, full-fidelity resources/list for Http connectors (preserves _meta/annotations/title/size), with the same
  // filters and rules as `listResources`
  def rawListResources(attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Seq[JsObject]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    McpClientAudit.audited[Seq[JsObject]](this, "resources/list", Json.obj("raw" -> true), attrs)(rs => Json.obj("resources" -> JsArray(rs))) {
      rawHttpRpc("resources/list", Json.obj(), attrs).map(result => (result \ "resources").asOpt[Seq[JsObject]].getOrElse(Seq.empty)).map { resources =>
        resources.filter { r =>
          val rname = (r \ "name").asOpt[String].getOrElse("")
          val ruri = (r \ "uri").asOpt[String].getOrElse("")
          filters.forall(_.allowsResource(rname, ruri, ctx))
        }
      }
    }
  }

  // raw, full-fidelity resources/templates/list for Http connectors, with the same filters and rules as
  // `listResourceTemplates`
  def rawListResourceTemplates(attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Seq[JsObject]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    McpClientAudit.audited[Seq[JsObject]](this, "resources/templates/list", Json.obj("raw" -> true), attrs)(rs => Json.obj("templates" -> JsArray(rs))) {
      rawHttpRpc("resources/templates/list", Json.obj(), attrs).map(result => (result \ "resourceTemplates").asOpt[Seq[JsObject]].getOrElse(Seq.empty)).map { templates =>
        templates.filter { t =>
          val tname = (t \ "name").asOpt[String].getOrElse("")
          val turi = (t \ "uriTemplate").asOpt[String].getOrElse("")
          filters.forall(_.allowsResourceTemplate(tname, turi, ctx))
        }
      }
    }
  }

  // raw, full-fidelity resources/read for Http connectors (preserves the `_meta` of the contents): the `contents`,
  // None when the rules refuse the uri or the call fails, as `readResource`
  def rawReadResource(uri: String, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Option[Seq[JsObject]]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    if (filters.forall(_.allowsResourceUri(uri, ctx))) {
      McpClientAudit.audited[Seq[JsObject]](this, "resources/read", Json.obj("raw" -> true, "uri" -> uri), attrs)(cs => Json.obj("contents" -> JsArray(cs))) {
        rawHttpRpc("resources/read", Json.obj("uri" -> uri), attrs).map(result => (result \ "contents").asOpt[Seq[JsObject]].getOrElse(Seq.empty))
      }.map(Option(_)).recover { case _ => None }
    } else {
      None.vfuture
    }
  }

  private def buildClient(resolved: => (McpConnectorTransport, Map[String, String]))(using ec: ExecutionContext, env: Env): McpClient = {
    AiExtension.logger.debug(s"building McpClient for ${name}")
    if (transport.kind == McpConnectorTransportKind.Meta) {
      return new MetaMcpClient(this, env, ec)
    }
    if (transport.kind == McpConnectorTransportKind.Openapi) {
      return new OpenApiMcpClient(this, env, ec)
    }
    val (finaltransport, headers) = resolved
    val trsprt = finaltransport.kind match {
      case McpConnectorTransportKind.Stdio => {
        val opts = finaltransport.stdioOptions
        new StdioMcpTransport.Builder()
          .command((Seq(opts.command) ++ opts.args).asJava)
          .logEvents(opts.log)
          .environment(opts.env.asJava)
          .build()
      }
      case McpConnectorTransportKind.Sse => {
        val opts = finaltransport.sseOptions
        new HttpMcpTransport.Builder()
          .sseUrl(opts.url)
          .customHeaders(headers.asJava)
          .logRequests(opts.log)
          .logResponses(opts.log)
          .timeout(java.time.Duration.ofMillis(opts.timeout.toMillis))
          .build()
      }
      case McpConnectorTransportKind.Websocket => {
        val opts = finaltransport.sseOptions
        new WebSocketMcpTransport.Builder()
          .url(opts.url)
          .headersSupplier(() => headers.asJava)
          .logRequests(opts.log)
          .logResponses(opts.log)
          .timeout(java.time.Duration.ofMillis(opts.timeout.toMillis))
          .build()
        // new WebsocketHttpTransport(opts.url, opts.log, opts.log, java.time.Duration.ofMillis(opts.timeout.toMillis))
      }
      case McpConnectorTransportKind.HttpLangchain => {
        val opts = finaltransport.sseOptions
        new StreamableHttpMcpTransport.Builder()
          .url(opts.url)
          .customHeaders(headers.asJava)
          .logRequests(opts.log)
          .logResponses(opts.log)
          .timeout(java.time.Duration.ofMillis(opts.timeout.toMillis))
          .build()
      }
      case McpConnectorTransportKind.Http => {
        val opts = finaltransport.sseOptions
        new WsMcpTransport(
          url = opts.url,
          customHeaders = headers,
          timeout = opts.timeout,
          log = opts.log,
        )
      }
      case McpConnectorTransportKind.Http20260728 => {
        val opts = finaltransport.sseOptions
        new McpStatelessHttpTransport(
          url = opts.url,
          customHeaders = headers,
          timeout = opts.timeout,
          log = opts.log,
          clientName = name,
          clientVersion = metadata.getOrElse("version", "1.0"),
        )
      }
      case McpConnectorTransportKind.Meta => throw new IllegalStateException("unreachable")
      case McpConnectorTransportKind.Openapi => throw new IllegalStateException("unreachable")
    }
    try new DefaultMcpClient.Builder()
      .transport(trsprt)
      .clientName(name)
      .clientVersion(metadata.getOrElse("version", "1.0"))
      .protocolVersion(legacyProtocolVersion)
      .toolExecutionTimeout(java.time.Duration.ofMillis(Duration.apply(metadata.get("timeout").getOrElse("180s")).toMillis))
      .build()
    catch {
      // the client talks to its server when it is made: the transport is already started
      case t: Throwable =>
        Try(trsprt.close())
        throw t
    }
  }

  // its own filters, then the ones of the server serving it
  lazy val filters: Seq[McpItemFilters] = McpItemFilters(
    includeFunctions = includeFunctions,
    excludeFunctions = excludeFunctions,
    includeResources = includeResources,
    excludeResources = excludeResources,
    includeResourceTemplates = includeResourceTemplates,
    excludeResourceTemplates = excludeResourceTemplates,
    includeResourceTemplateUris = includeResourceTemplateUris,
    excludeResourceTemplateUris = excludeResourceTemplateUris,
    includePrompts = includePrompts,
    excludePrompts = excludePrompts,
    allowRules = allowRules,
    disallowRules = disallowRules,
  ) +: restrictedBy

  def allowsTool(name: String, ctx: => JsValue)(using env: Env): Boolean = filters.forall(_.allowsTool(name, ctx))

  private def matchesTool(tool: ToolSpecification, ctx: => JsValue, attrs: TypedMap)(using env: Env): Boolean =
    allowsTool(tool.name(), ctx)

  def matchesResource(resource: McpResource, ctx: => JsValue, attrs: TypedMap)(using env: Env): Boolean =
    filters.forall(_.allowsResource(resource.name(), resource.uri(), ctx))

  def matchesResourceTemplate(resourceTemplate: McpResourceTemplate, ctx: => JsValue, attrs: TypedMap)(using env: Env): Boolean =
    filters.forall(_.allowsResourceTemplate(resourceTemplate.name(), resourceTemplate.uriTemplate(), ctx))

  def matchesPrompt(prompt: McpPrompt, ctx: => JsValue, attrs: TypedMap)(using env: Env): Boolean =
    filters.forall(_.allowsPrompt(prompt.name(), ctx))

  def listToolsBlocking(attrs: TypedMap)(using ec: ExecutionContext, env: Env): Seq[ToolSpecification] = Await.result(listTools(attrs), 10.seconds)
  def listResources(attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Seq[McpResource]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    McpClientAudit.audited[Seq[McpResource]](this, "resources/list", Json.obj(), attrs)(rs => Json.obj("resources" -> JsArray(rs.map(McpSupport.resourceToJson)))) {
      withClient(attrs)(_.listResources().asScala.toSeq.filter(r => matchesResource(r, ctx, attrs)))
    }
  }
  def listResourceTemplates(attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Seq[McpResourceTemplate]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    McpClientAudit.audited[Seq[McpResourceTemplate]](this, "resources/templates/list", Json.obj(), attrs)(rs => Json.obj("templates" -> JsArray(rs.map(McpSupport.resourceTemplateToJson)))) {
      withClient(attrs)(_.listResourceTemplates().asScala.toSeq.filter(r => matchesResourceTemplate(r, ctx, attrs)))
    }
  }
  def listPrompts(attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Seq[McpPrompt]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    McpClientAudit.audited[Seq[McpPrompt]](this, "prompts/list", Json.obj(), attrs)(rs => Json.obj("prompts" -> JsArray(rs.map(McpSupport.promptToJson)))) {
      withClient(attrs)(_.listPrompts().asScala.toSeq.filter(r => matchesPrompt(r, ctx, attrs)))
    }
  }
  def listTools(attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Seq[ToolSpecification]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    McpClientAudit.audited[Seq[ToolSpecification]](this, "tools/list", Json.obj(), attrs)(rs => Json.obj("tools" -> JsArray(rs.map(McpSupport.toolSpecToJson)))) {
      withClient(attrs)(_.listTools().asScala.toSeq.filter(r => matchesTool(r, ctx, attrs)))
    }
  }

  def readResource(uri: String, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Option[McpReadResourceResult]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    if (filters.forall(_.allowsResourceUri(uri, ctx))) {
      McpClientAudit.audited[McpReadResourceResult](this, "resources/read", Json.obj("uri" -> uri), attrs)(r => Json.obj("contents" -> JsArray(r.contents().asScala.toSeq.map(McpSupport.resourceContentsToJson)))) {
        withClient(attrs)(_.readResource(uri))
      }.map(Option(_)).recover { case _ => None }
    } else {
      None.vfuture
    }
  }
  def getPrompt(name: String, arguments: Map[String, Object], attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Option[McpGetPromptResult]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    if (filters.forall(_.allowsPrompt(name, ctx))) {
      val request = Json.obj("name" -> name, "arguments" -> JsArray(arguments.keys.toSeq.map(JsString.apply)))
      McpClientAudit.audited[McpGetPromptResult](this, "prompts/get", request, attrs)(r => Json.obj(
        "description" -> Option(r.description()).map(JsString.apply).getOrElse(JsNull).asValue,
        "messages" -> JsArray(Option(r.messages()).map(_.asScala.toSeq).getOrElse(Seq.empty).map(m => Json.obj(
          "role" -> m.role().name().toLowerCase,
          "content" -> McpSupport.promptContentToJson(m.content()),
        ))),
      )) {
        withClient(attrs)(_.getPrompt(name, arguments.asJava))
      }.map(Option(_)).recover { case _ => None }
    } else {
      None.vfuture
    }
  }
  def call(name: String, args: String, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[String] = McpClientAudit.audited[String](this, "tools/call", Json.obj("name" -> name, "arguments" -> (Try(Json.parse(args)).getOrElse(JsString(args)): JsValue)), attrs)(res => Json.obj("result" -> res)) {
    lazy val ctx = McpConnectorRules.context(attrs)
    if (allowsTool(name, ctx)) {
      val request = ToolExecutionRequest.builder().id(UUID.randomUUID().toString()).name(name).arguments(args).build()
      val possibleNode = attrs.get(InlineFunctions.InlineMcpWfrKey).flatMap(_.get(id))
      possibleNode.foreach { tool =>
        attrs.get(InlineFunctions.InlineFunctionWfrKey).flatten.filter(_ => possibleNode.isDefined).foreach { wfr =>
          wfr.attrs.get(otoroshi.next.workflow.WorkflowAdminExtension.liveUpdatesSourceKey).foreach { source =>
            source.tryEmitNext(Json.obj("kind" -> "progress", "data" -> Json.obj(
              "timestamp" -> System.currentTimeMillis(),
              "message" -> s"starting '$name' on mcp connector '${this.name}'",
              "node" -> tool,
              "memory" -> wfr.memory.json,
              "error" -> JsNull
            )))
          }
        }
      }
      executeTool(request, attrs).map { case (isError, resultText) =>
        possibleNode.foreach { tool =>
          attrs.get(InlineFunctions.InlineFunctionWfrKey).flatten.foreach { wfr =>
            wfr.attrs.get(otoroshi.next.workflow.WorkflowAdminExtension.liveUpdatesSourceKey).foreach { source =>
              source.tryEmitNext(Json.obj("kind" -> "progress", "data" -> Json.obj(
                "timestamp" -> System.currentTimeMillis(),
                "message" -> s"ending '$name' on mcp connector '${this.name}'",
                "node" -> tool,
                "memory" -> wfr.memory.json,
                "error" -> JsNull
              )))
            }
          }
        }
        if (isError) {
          s"an error occurred while executing request: $resultText"
        } else {
          resultText
        }
      }
    } else {
      s"you cannot call tool named: '${name}'".future
    }
  }

  // whether the call failed, and the text of its result. The interface of the clients has no place for the caller: the
  // meta client, that calls other connectors for it, is not called through it
  private def executeTool(request: ToolExecutionRequest, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[(Boolean, String)] = {
    if (enabled && transport.kind == McpConnectorTransportKind.Meta) {
      new MetaMcpClient(this, env, ec).callTool(request.name(), request.arguments(), attrs)
    } else {
      withClient(attrs)(_.executeTool(request)).map(res => (res.isError, res.resultText()))
    }
  }

  private def withClient[T](attrs: TypedMap)(f: McpClient => T)(using ec: ExecutionContext, env: Env): Future[T] = {
    lazy val resolved = resolvedTransportAndHeaders(attrs)
    if (!enabled) {
      Future.failed(new RuntimeException("Mcp client is not enabled"))
    } else if (pool.size <= 0 || (forwardClientHints && clientHeaders)) {
      // pool.size == 0 → one-shot mode: build a fresh client, run f, close it. Nothing is cached. The hints of the client
      // hold the id of the request: their headers are the ones of a single call
      McpClientPools.once(buildClient(resolved))(f)
    } else {
      val (target, shared) = if (clientDependsOnCaller) clientTarget(resolved) else ("", true)
      McpClientPools.use(McpClientKey(id, clientSettings, target), shared, pool.size)(buildClient(resolved))(f)
    }
  }
}

object McpConnector {
  val format = new Format[McpConnector] {
    override def writes(o: McpConnector): JsValue = o.location.jsonWithKey ++ Json.obj(
      "id" -> o.id,
      "enabled" -> o.enabled,
      "name" -> o.name,
      "description" -> o.description,
      "metadata" -> o.metadata,
      "tags" -> JsArray(o.tags.map(JsString.apply)),
      "pool" -> o.pool.json,
      "transport" -> o.transport.json,
      "strict" -> o.strict,
      "include_functions" -> o.includeFunctions,
      "exclude_functions" -> o.excludeFunctions,
      "include_resources" -> o.includeResources,
      "exclude_resources" -> o.excludeResources,
      "include_resource_templates" -> o.includeResourceTemplates,
      "exclude_resource_templates" -> o.excludeResourceTemplates,
      "include_resource_template_uris" -> o.includeResourceTemplateUris,
      "exclude_resource_template_uris" -> o.excludeResourceTemplateUris,
      "include_prompts" -> o.includePrompts,
      "exclude_prompts" -> o.excludePrompts,
      "allow_rules" -> o.allowRules.json,
      "disallow_rules" -> o.disallowRules.json,
      "forward_auth" -> o.forwardAuth,
      "audit_events" -> o.auditEvents,
    ) ++ (if (o.forwardClientHints) Json.obj("forward_client_hints" -> true) else Json.obj())

    override def reads(json: JsValue): JsResult[McpConnector] = Try {
      McpRestrictions.warnUnreadable(s"the MCP connector '${json.select("name").asOptString.getOrElse("")}' (${json.select("id").asOptString.getOrElse("")})", json)
      McpConnector(
        location = otoroshi.models.EntityLocation.readFromKey(json),
        id = (json \ "id").as[String],
        enabled = (json \ "enabled").asOpt[Boolean].getOrElse(true),
        name = (json \ "name").as[String],
        description = (json \ "description").asOpt[String].getOrElse(""),
        metadata = (json \ "metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
        tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty[String]),
        pool = McpConnectorPoolSettings((json \ "pool" \ "size").asOpt[Int].filter(_ >= 0).getOrElse(1)),
        transport = (json \ "transport").asOpt(using McpConnectorTransport.format).getOrElse(McpConnectorTransport()),
        strict = (json \ "strict").asOpt[Boolean].getOrElse(true),
        includeFunctions = McpRestrictions.names(json, "include_functions"),
        excludeFunctions = McpRestrictions.names(json, "exclude_functions"),
        includeResources = McpRestrictions.names(json, "include_resources"),
        excludeResources = McpRestrictions.names(json, "exclude_resources"),
        includeResourceTemplates = McpRestrictions.names(json, "include_resource_templates"),
        excludeResourceTemplates = McpRestrictions.names(json, "exclude_resource_templates"),
        includeResourceTemplateUris = McpRestrictions.names(json, "include_resource_template_uris"),
        excludeResourceTemplateUris = McpRestrictions.names(json, "exclude_resource_template_uris"),
        includePrompts = McpRestrictions.names(json, "include_prompts"),
        excludePrompts = McpRestrictions.names(json, "exclude_prompts"),
        allowRules = json.select("allow_rules").asOpt(using McpConnectorRules.format).getOrElse(McpConnectorRules.empty),
        disallowRules = json.select("disallow_rules").asOpt(using McpConnectorRules.format).getOrElse(McpConnectorRules.empty),
        forwardAuth = json.select("forward_auth").asOpt[Boolean].getOrElse(false),
        auditEvents = json.select("audit_events").asOpt[Boolean].getOrElse(false),
        forwardClientHints = json.select("forward_client_hints").asOpt[Boolean].getOrElse(false),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }

  def resource(env: Env, datastores: AiGatewayExtensionDatastores, states: AiGatewayExtensionState): Resource = {
    Resource(
      "McpConnector",
      "mcp-connectors",
      "mcp-connectors",
      "ai-gateway.extensions.cloud-apim.com",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithStateAndWriteValidation[McpConnector](
        format = McpConnector.format,
        clazz = classOf[McpConnector],
        keyf = id => datastores.mcpConnectorsDatastore.key(id),
        extractIdf = c => datastores.mcpConnectorsDatastore.extractId(c),
        extractIdJsonf = json => json.select("id").asString,
        idFieldNamef = () => "id",
        tmpl = (_, _, _) => {
          McpConnector(
            id = IdGenerator.namedId("mcp-connector", env),
            enabled = true,
            name = "MCP Connector",
            description = "A new MCP Connector",
            metadata = Map.empty,
            tags = Seq.empty,
            location = EntityLocation.default,
            pool = McpConnectorPoolSettings(),
            includeFunctions = Seq.empty,
            excludeFunctions = Seq.empty,
            transport = McpConnectorTransport(
              kind = Stdio,
              options = Json.obj(
                "command" -> "node",
                "args" -> Json.arr("/foo/bar/index.js"),
                "env" -> Json.obj(
                  "TOKEN" -> "secret"
                )
              )
            )
          ).json
        },
        canRead = true,
        canCreate = true,
        canUpdate = true,
        canDelete = true,
        canBulk = true,
        stateAll = () => states.allMcpConnectors(),
        stateOne = id => states.mcpConnector(id),
        stateUpdate = values => states.updateMcpConnectors(values),
        writeValidator = (entity, body, _, _, _, _, _) => McpRestrictions.validateJson(body) match {
          // the admin api answers with this status instead of a 500
          case Left(error) => Json.obj("error" -> error, "http_status_code" -> 400).leftf
          case Right(_)    => entity.rightf
        },
      )
    )
  }
}

trait McpConnectorsDataStore extends BasicStore[McpConnector]

class KvMcpConnectorsDataStore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env)
  extends McpConnectorsDataStore
    with RedisLikeStore[McpConnector] {
  override def fmt: Format[McpConnector] = McpConnector.format

  override def redisLike(using env: Env): RedisLike = redisCli

  override def key(id: String): String = s"${_env.storageRoot}:extensions:${extensionId.cleanup}:mcpconntr:$id"

  override def extractId(value: McpConnector): String = value.id
}

object McpSupportImplicits {
  extension (node: JsonBooleanSchema) {
    def safeDescription(): String = Option(node.description()).getOrElse("")
  }

  extension (node: JsonEnumSchema) {
    def safeDescription(): String = Option(node.description()).getOrElse("")
  }

  extension (node: JsonIntegerSchema) {
    def safeDescription(): String = Option(node.description()).getOrElse("")
  }

  extension (node: JsonNumberSchema) {
    def safeDescription(): String = Option(node.description()).getOrElse("")
  }

  extension (node: JsonStringSchema) {
    def safeDescription(): String = Option(node.description()).getOrElse("")
  }

  extension (node: JsonObjectSchema) {
    def safeDescription(): String = Option(node.description()).getOrElse("")
  }

  extension (node: JsonAnyOfSchema) {
    def safeDescription(): String = Option(node.description()).getOrElse("")
  }

  extension (node: JsonArraySchema) {
    def safeDescription(): String = Option(node.description()).getOrElse("")
  }

  extension (node: ToolSpecification) {
    def safeDescription(): String = Option(node.description()).getOrElse("")
  }
}

/**
 * The MCP tools a provider gives its models: the ones of its connectors that its own lists let through. The lists add to
 * the filters of each connector, when the tools are shown to a model and when it calls one.
 */
case class ProviderMcpTools(connectors: Seq[String], includeFunctions: Seq[String] = Seq.empty, excludeFunctions: Seq[String] = Seq.empty) {

  private lazy val filters = McpItemFilters(includeFunctions = includeFunctions, excludeFunctions = excludeFunctions)

  // the connector at a place of the list: the names the models read have this place, not its id
  def at(idx: Int)(using env: Env): Option[McpConnector] = connectors.lift(idx)
    .flatMap(id => env.adminExtensions.extension[AiExtension].get.states.mcpConnector(id))
    .map(c => c.copy(restrictedBy = c.restrictedBy :+ filters))

  def all(using env: Env): Seq[(McpConnector, Int)] = connectors.indices.flatMap(idx => at(idx).map(c => (c, idx)))
}

object ProviderMcpTools {
  val none = ProviderMcpTools(Seq.empty)
}

object McpSupport {

  import McpSupportImplicits.*

  private val gson = new Gson()

  // called when the connectors are read again: the clients that are no use anymore are closed
  def closeUnusedClients()(using env: Env): Unit = {
    val ext = env.adminExtensions.extension[AiExtension].get
    McpClientPools.sweep()(id => ext.states.mcpConnector(id).filter(_.enabled).map(_.clientSettings))(using env.otoroshiExecutionContext)
  }

  def promptContentToJson(c: McpPromptContent): JsObject = {
    c match {
      case t: McpTextContent => Json.obj("type" -> "text", "text" -> t.text())
      case i: McpImageContent => Json.obj("type" -> "image", "data" -> i.data(), "mimeType" -> i.mimeType())
      case _ => Json.obj("type" -> c.getType())
    }
  }

  def resourceContentsToJson(c: McpResourceContents): JsObject = {
    c match {
      case t: McpTextResourceContents => Json.obj(
        "uri" -> t.uri(),
        "mimeType" -> t.mimeType(),
        "text" -> t.text(),
      )
      case b: McpBlobResourceContents => Json.obj(
        "uri" -> b.uri(),
        "mimeType" -> b.mimeType(),
        "blob" -> b.blob(),
      )
      case _ => Json.obj()
    }
  }

  // optional fields (description, mimeType, ...) MUST be omitted when null, the MCP spec uses
  // optional fields and clients (e.g. the TS SDK zod schemas) reject an explicit `null` value.
  def resourceToJson(r: McpResource): JsObject = {
    Json.obj("uri" -> r.uri(), "name" -> r.name()) ++
      Option(r.description()).map(d => Json.obj("description" -> d)).getOrElse(Json.obj()) ++
      Option(r.mimeType()).map(m => Json.obj("mimeType" -> m)).getOrElse(Json.obj())
  }

  def resourceTemplateToJson(r: McpResourceTemplate): JsObject = {
    Json.obj("uriTemplate" -> r.uriTemplate(), "name" -> r.name()) ++
      Option(r.description()).map(d => Json.obj("description" -> d)).getOrElse(Json.obj()) ++
      Option(r.mimeType()).map(m => Json.obj("mimeType" -> m)).getOrElse(Json.obj())
  }

  def promptToJson(p: McpPrompt): JsObject = {
    Json.obj(
      "name" -> p.name(),
      "arguments" -> JsArray(Option(p.arguments()).map(_.asScala.toSeq).getOrElse(Seq.empty).map { a =>
        Json.obj("name" -> a.name(), "required" -> a.required()) ++
          Option(a.description()).map(d => Json.obj("description" -> d)).getOrElse(Json.obj())
      })
    ) ++ Option(p.description()).map(d => Json.obj("description" -> d)).getOrElse(Json.obj())
  }

  // converts an arbitrary value coming from langchain4j's ToolSpecification.metadata() (Jackson-produced
  // Map/List/primitives) back to a play-json value.
  def anyRefToJsValue(o: Any): JsValue = o match {
    case null => JsNull
    case v: JsValue => v
    case v => scala.util.Try(Json.parse(gson.toJson(v))).getOrElse(JsString(v.toString))
  }

  // langchain4j folds the MCP tool `annotations` hints + top-level `title` into the same flat metadata()
  // map as the `_meta` properties. We reconstruct the original shape: known annotation/title keys go back
  // into `annotations`/`title`, everything else is considered part of `_meta`.
  private val ToolAnnotationKeys: Set[String] = Set("readOnlyHint", "destructiveHint", "idempotentHint", "openWorldHint")
  private val ToolMetaExcludedKeys: Set[String] = ToolAnnotationKeys ++ Set("title", "title-annotation")

  // Faithful-ish tools/list entry built from a parsed ToolSpecification. Used for non-Http connectors
  // (Http connectors use the raw passthrough which preserves the full upstream payload incl. outputSchema).
  // NOTE: langchain4j never parses the MCP `outputSchema`, so it cannot be recovered through this path.
  def toolSpecToJson(desc: ToolSpecification): JsObject = {
    val required: Seq[String] = Option(desc.parameters()).flatMap(p => Option(p.required())).map(_.asScala.toSeq).getOrElse(Seq.empty)
    val properties: JsObject = JsObject(Option(desc.parameters()).flatMap(p => Option(p.properties())).map(_.asScala).getOrElse(Map.empty[String, JsonSchemaElement]).view.mapValues(schemaToJson).toMap)
    val base = Json.obj(
      "name" -> desc.name(),
      "description" -> desc.description(),
      "inputSchema" -> Json.obj(
        "type" -> "object",
        "properties" -> properties,
        "required" -> required,
      ),
    )
    val md: Map[String, AnyRef] = Option(desc.metadata()).map(_.asScala.toMap).getOrElse(Map.empty)
    val titleObj = md.get("title").map(v => Json.obj("title" -> anyRefToJsValue(v))).getOrElse(Json.obj())
    val annotations = ToolAnnotationKeys.toSeq.flatMap(k => md.get(k).map(v => k -> anyRefToJsValue(v))) ++
      md.get("title-annotation").map(v => "title" -> anyRefToJsValue(v)).toSeq
    val annotationsObj = if (annotations.nonEmpty) Json.obj("annotations" -> JsObject(annotations.toMap)) else Json.obj()
    val metaEntries = md.view.filterKeys(k => !ToolMetaExcludedKeys.contains(k)).toMap
    val metaObj = if (metaEntries.nonEmpty) Json.obj("_meta" -> JsObject(metaEntries.view.mapValues(anyRefToJsValue).toMap)) else Json.obj()
    base ++ titleObj ++ annotationsObj ++ metaObj
  }

  def schemaToJson(el: JsonSchemaElement): JsObject = {
    el match {
      case s: JsonBooleanSchema => Json.obj("description" -> s.safeDescription(), "type" -> "boolean")
      case s: JsonEnumSchema => Json.obj("description" -> s.safeDescription(), "type" -> "string", "enum" -> (s.enumValues().asScala.toSeq))
      case s: JsonIntegerSchema => Json.obj("description" -> s.safeDescription(), "type" -> "integer")
      case s: JsonNumberSchema => Json.obj("description" -> s.safeDescription(), "type" -> "number")
      case s: JsonStringSchema => Json.obj("description" -> s.safeDescription(), "type" -> "string")
      case s: JsonObjectSchema => {
        val additionalProperties: scala.Boolean = Option(s.additionalProperties()).map(_.booleanValue()).getOrElse(false)
        val required: Seq[String] = Option(s.required()).map(_.asScala.toSeq).getOrElse(Seq.empty)
        val properties: JsObject = JsObject(Option(s.properties()).map(_.asScala).getOrElse(Map.empty[String, JsonSchemaElement]).view.mapValues(schemaToJson).toMap)
        val definitions: JsObject = JsObject(Option(s.definitions()).map(_.asScala).getOrElse(Map.empty[String, JsonSchemaElement]).view.mapValues(schemaToJson).toMap)
        Json.obj(
          "description" -> s.safeDescription(),
          "type" -> "object",
          "required" -> required,
          "properties" -> properties,
          "definitions" -> definitions,
          "additionalProperties" -> additionalProperties,
        )
      }
      case s: JsonAnyOfSchema => Json.obj("description" -> s.safeDescription(), "anyOf" -> JsArray(s.anyOf().asScala.toSeq.map(schemaToJson)))
      case s: JsonArraySchema => Json.obj("description" -> s.safeDescription(), "type" -> "array", "items" -> schemaToJson(s.items()))
      case s: JsonReferenceSchema => Json.obj("$ref" -> s.reference())
      case _ => Json.parse(gson.toJson(el)).asObject
    }
  }

  def tools(mcpTools: ProviderMcpTools, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Seq[JsObject] = {
    mcpTools.all.flatMap {
      case (connector, idx) =>
        connector.listToolsBlocking(attrs).map { function =>
          val additionalProperties: scala.Boolean = Option(function.parameters().additionalProperties()).map(_.booleanValue()).getOrElse(false)
          val required: Seq[String] = Option(function.parameters().required()).map(_.asScala.toSeq).getOrElse(Seq.empty)
          val properties: JsObject = JsObject(Option(function.parameters().properties()).map(_.asScala).getOrElse(Map.empty[String, JsonSchemaElement]).view.mapValues(schemaToJson).toMap)
          val definitions: JsObject = JsObject(Option(function.parameters().definitions()).map(_.asScala).getOrElse(Map.empty[String, JsonSchemaElement]).view.mapValues(schemaToJson).toMap)
          Json.obj(
            "type" -> "function",
            "function" -> Json.obj(
              //"name" -> s"mcp___${connector.id}___${function.name()}",
              "name" -> s"mcp___${idx}___${function.name()}",
              "description" -> function.safeDescription(),
              "strict" -> connector.strict,
              "parameters" -> Json.obj(
                "type" -> "object",
                "required" -> required,
                "additionalProperties" -> additionalProperties,
                "properties" -> properties,
                "definitions" -> definitions,
              )
            )
          )
        }
    }
  }

  def toolsCohere(mcpTools: ProviderMcpTools, attrs: TypedMap)(using env: Env, ec: ExecutionContext): (Seq[JsObject], Map[String, String]) = {
    val map = new TrieMap[String, String]()
    (mcpTools.all.flatMap {
      case (connector, idx) =>
        connector.listToolsBlocking(attrs).map { function =>
          val additionalProperties: scala.Boolean = Option(function.parameters().additionalProperties()).map(_.booleanValue()).getOrElse(false)
          val required: Seq[String] = Option(function.parameters().required()).map(_.asScala.toSeq).getOrElse(Seq.empty)
          val properties: JsObject = JsObject(Option(function.parameters().properties()).map(_.asScala).getOrElse(Map.empty[String, JsonSchemaElement]).view.mapValues(schemaToJson).toMap)
          val definitions: JsObject = JsObject(Option(function.parameters().definitions()).map(_.asScala).getOrElse(Map.empty[String, JsonSchemaElement]).view.mapValues(schemaToJson).toMap)
          val fname = ("mcp___" + s"${idx}___${function.name()}".sha256)
          map.put(s"${idx}___${function.name()}".sha256, s"${idx}___${function.name()}")
          Json.obj(
            "type" -> "function",
            "function" -> Json.obj(
              //"name" -> s"mcp___${connector.id}___${function.name()}",
              "name" -> fname,
              "description" -> function.safeDescription(),
              "strict" -> connector.strict,
              "parameters" -> Json.obj(
                "type" -> "object",
                "required" -> required,
                "additionalProperties" -> additionalProperties,
                "properties" -> properties,
                "definitions" -> definitions,
              )
            )
          )
        }
    }, map.toMap)
  }

  def toolsAnthropic(mcpTools: ProviderMcpTools, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Seq[JsObject] = {
    mcpTools.all.flatMap {
      case (connector, idx) =>
        connector.listToolsBlocking(attrs).map { function =>
          val additionalProperties: scala.Boolean = Option(function.parameters().additionalProperties()).map(_.booleanValue()).getOrElse(false)
          val required: Seq[String] = Option(function.parameters().required()).map(_.asScala.toSeq).getOrElse(Seq.empty)
          val properties: JsObject = JsObject(Option(function.parameters().properties()).map(_.asScala).getOrElse(Map.empty[String, JsonSchemaElement]).view.mapValues(schemaToJson).toMap)
          val definitions: JsObject = JsObject(Option(function.parameters().definitions()).map(_.asScala).getOrElse(Map.empty[String, JsonSchemaElement]).view.mapValues(schemaToJson).toMap)
          Json.obj(
            "name" -> s"mcp___${idx}___${function.name()}",
            "description" -> function.safeDescription(),
            "input_schema" -> Json.obj(
              "type" -> "object",
              "required" -> required,
              "additionalProperties" -> additionalProperties,
              "properties" -> properties,
              "definitions" -> definitions,
            )
          )
        }
    }
  }

  def callToolsOpenai(functions: Seq[GenericApiResponseChoiceMessageToolCall], mcpTools: ProviderMcpTools, providerName: String, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Seq[JsValue]] = {
    callTool(functions, mcpTools, attrs) { (resp, tc) =>
      Source(List(Json.obj("role" -> "assistant", "tool_calls" -> Json.arr(tc.raw)), Json.obj(
        "role" -> "tool",
        "content" -> resp,
        "tool_call_id" -> tc.id
      ))).applyOnIf(providerName.toLowerCase().contains("deepseek")) { s => // temporary fix for https://github.com/deepseek-ai/DeepSeek-V3/issues/15
        s.concat(Source(List(
          Json.obj("role" -> "user", "content" -> resp)
        )))
      }
    }
  }

  def callToolsCohere(functions: Seq[GenericApiResponseChoiceMessageToolCall], mcpTools: ProviderMcpTools, providerName: String, fmap: Map[String, String], attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Seq[JsValue]] = {
    callToolCohere(functions, mcpTools, fmap, attrs) { (resp, tc) =>
      Source(List(Json.obj("role" -> "assistant", "tool_calls" -> Json.arr(tc.raw)), Json.obj(
        "role" -> "tool",
        "content" -> resp,
        "tool_call_id" -> tc.id
      ))).applyOnIf(providerName.toLowerCase().contains("deepseek")) { s => // temporary fix for https://github.com/deepseek-ai/DeepSeek-V3/issues/15
        s.concat(Source(List(
          Json.obj("role" -> "user", "content" -> resp)
        )))
      }
    }
  }

  private def callToolCohere(functions: Seq[GenericApiResponseChoiceMessageToolCall], mcpTools: ProviderMcpTools, fmap: Map[String, String], attrs: TypedMap)(f: (String, GenericApiResponseChoiceMessageToolCall) => Source[JsValue, ?])(using ec: ExecutionContext, env: Env): Future[Seq[JsValue]] = {
    Source(functions.toList)
      .mapAsync(1) { _toolCall =>
        val fn = _toolCall.raw.select("function").asObject
        // the names the model reads are hashes: `fmap` has the place of the connector and the name of the tool of each
        val name = fmap.get(fn.select("name").asString.stripPrefix("mcp___")).map(n => s"mcp___$n").getOrElse("mcp___-1___unknown")
        val toolCall = GenericApiResponseChoiceMessageToolCall(_toolCall.raw.asObject ++ Json.obj("function" -> (fn ++ Json.obj("name" -> name))))

        val cid = toolCall.function.connectorId
        val functionName = toolCall.function.connectorFunctionName
        mcpTools.at(cid) match {
          case None => (s"undefined mcp connector ${mcpTools.connectors.lift(cid).getOrElse(cid)}", _toolCall).some.vfuture
          case Some(function) => {
            AiExtension.logger.debug(s"calling mcp function '${functionName}'")
            function.call(functionName, toolCall.function.arguments, attrs).map { r =>
              (r, _toolCall).some
            }
          }
        }
      }
      .collect {
        case Some(t) => t
      }
      .flatMapConcat {
        case (resp, tc) => f(resp, tc)
      }
      .runWith(Sink.seq)(using env.otoroshiMaterializer)
  }

  def callToolsAnthropic(functions: Seq[AnthropicApiResponseChoiceMessageToolCall], mcpTools: ProviderMcpTools, providerName: String, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Seq[JsValue]] = {
    callAnthropic(functions, mcpTools, attrs) { (resp, tc) =>
      Source(List(
        Json.obj("role" -> "assistant", "content" -> Json.arr(Json.obj(
          "type" -> "tool_use",
          "id" -> tc.id,
          "name" -> tc.name,
          "input" -> tc.input,
        ))),
        Json.obj("role" -> "user", "content" -> Json.arr(Json.obj(
          "type" -> "tool_result",
          "tool_use_id" -> tc.id,
          "content" -> resp
        )))))
    }
  }

  private def callAnthropic(functions: Seq[AnthropicApiResponseChoiceMessageToolCall], mcpTools: ProviderMcpTools, attrs: TypedMap)(f: (String, AnthropicApiResponseChoiceMessageToolCall) => Source[JsValue, ?])(using ec: ExecutionContext, env: Env): Future[Seq[JsValue]] = {
    Source(functions.toList)
      .mapAsync(1) { toolCall =>
        val args = toolCall.arguments
        val cid: Int = toolCall.connectorId
        val functionName: String = toolCall.connectorFunctionName
        mcpTools.at(cid) match {
          case None => (s"undefined mcp connector ${mcpTools.connectors.lift(cid).getOrElse(cid)}", toolCall).some.vfuture
          case Some(function) => {
            AiExtension.logger.debug(s"calling mcp function '${functionName}'")
            function.call(functionName, args, attrs).map { r =>
              (r, toolCall).some
            }
          }
        }
      }
      .collect {
        case Some(t) => t
      }
      .flatMapConcat {
        case (resp, tc) => f(resp, tc)
      }
      .runWith(Sink.seq)(using env.otoroshiMaterializer)
  }

  def callToolsOllama(functions: Seq[GenericApiResponseChoiceMessageToolCall], mcpTools: ProviderMcpTools, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Seq[JsValue]] = {
    callTool(functions, mcpTools, attrs) { (resp, tc) =>
      Source(List(Json.obj("role" -> "assistant", "content" -> "", "tool_calls" -> Json.arr(tc.raw)), Json.obj(
        "role" -> "tool",
        "content" -> resp,
      )))
    }
  }

  private def callTool(functions: Seq[GenericApiResponseChoiceMessageToolCall], mcpTools: ProviderMcpTools, attrs: TypedMap)(f: (String, GenericApiResponseChoiceMessageToolCall) => Source[JsValue, ?])(using ec: ExecutionContext, env: Env): Future[Seq[JsValue]] = {
    Source(functions.toList)
      .mapAsync(1) { toolCall =>
        val cid = toolCall.function.connectorId
        val functionName = toolCall.function.connectorFunctionName
        mcpTools.at(cid) match {
          case None => (s"undefined mcp connector ${mcpTools.connectors.lift(cid).getOrElse(cid)}", toolCall).some.vfuture
          case Some(function) => {
            AiExtension.logger.debug(s"calling mcp function '${functionName}'")
            function.call(functionName, toolCall.function.arguments, attrs).map { r =>
              (r, toolCall).some
            }
          }
        }
      }
      .collect {
        case Some(t) => t
      }
      .flatMapConcat {
        case (resp, tc) => f(resp, tc)
      }
      .runWith(Sink.seq)(using env.otoroshiMaterializer)
  }
}

/*
object WebsocketHttpTransport {
  val logger = LoggerFactory.getLogger(classOf[WebsocketHttpTransport])
  val OBJECT_MAPPER = new ObjectMapper()
}

class WebsocketHttpTransport(wsUrl: String, logRequests: Boolean, logResponses: Boolean, timeout: java.time.Duration) extends McpTransport {

  private val log = WebsocketHttpTransport.logger
  private val OBJECT_MAPPER = WebsocketHttpTransport.OBJECT_MAPPER

  private val client = new OkHttpClient.Builder().build()
  private val websocket = new AtomicReference[WebSocket]()
  private val websocketOpen = new AtomicBoolean(false)
  private val handler = new AtomicReference[McpOperationHandler]()

  override def start(messageHandler: McpOperationHandler): Unit = {
    initWebSocket()
    handler.set(messageHandler)
  }

  override def initialize(request: McpInitializeRequest): CompletableFuture[JsonNode] = {
    val future = new CompletableFuture[JsonNode]()
    handler.get.startOperation(request.getId, future)
    val payload = OBJECT_MAPPER.writeValueAsString(request)
    if (logRequests) {
      log.info("request: {}", payload)
    }
    websocketClient().send(payload)
    future
  }

  override def listTools(request: McpListToolsRequest): CompletableFuture[JsonNode] = {
    val future = new CompletableFuture[JsonNode]()
    handler.get.startOperation(request.getId, future)
    val payload = OBJECT_MAPPER.writeValueAsString(request)
    if (logRequests) {
      log.info("request: {}", payload)
    }
    websocketClient().send(payload)
    future
  }

  private def websocketClient(): WebSocket = synchronized {
    if (!websocketOpen.get()) {
      initWebSocket()
    }
    websocket.get()
  }

  private def initWebSocket(): Unit = {
    val request = new Request.Builder()
      .url(wsUrl)
      .get()
      .build()
    val ws: WebSocket = client.newWebSocket(request, new WebSocketListener {
      override def onMessage(webSocket: WebSocket, bytes: ByteString): Unit = onWebsocketMessage(bytes.utf8().parseJson)

      override def onMessage(webSocket: WebSocket, text: String): Unit = onWebsocketMessage(text.parseJson)

      override def onOpen(webSocket: WebSocket, response: Response): Unit = websocketOpen.set(true)

      override def onClosed(webSocket: WebSocket, code: Int, reason: String): Unit = websocketOpen.set(false)

      override def onClosing(webSocket: WebSocket, code: Int, reason: String): Unit = ()

      override def onFailure(webSocket: WebSocket, t: Throwable, response: Response): Unit = ()
    })
    websocket.set(ws)
  }

  private def onWebsocketMessage(message: JsValue): Unit = {
    val payload = OBJECT_MAPPER.readTree(message.stringify)
    if (logResponses) {
      log.info("response: {}", message.stringify)
    }
    handler.get().handle(payload)
  }

  override def executeTool(request: McpCallToolRequest): CompletableFuture[JsonNode] = {
    val future = new CompletableFuture[JsonNode]()
    handler.get.startOperation(request.getId, future)
    val payload = OBJECT_MAPPER.writeValueAsString(request)
    if (logRequests) {
      log.info("request: {}", payload)
    }
    websocketClient().send(payload)
    future
  }

  override def cancelOperation(operationId: Long): Unit = {
    ()
  }

  override def close(): Unit = {
    Option(websocket.get()).foreach(_.close(1000, "close"))
    client.dispatcher.executorService.shutdown()
  }
}


object OtoroshiHttpTransport {
  val logger = LoggerFactory.getLogger(classOf[OtoroshiHttpTransport])
  val OBJECT_MAPPER = new ObjectMapper()
}

class OtoroshiHttpTransport(httpUrl: String, logRequests: Boolean, logResponses: Boolean, timeout: java.time.Duration) extends McpTransport {

  private val log = OtoroshiHttpTransport.logger
  private val OBJECT_MAPPER = OtoroshiHttpTransport.OBJECT_MAPPER

  private val client = new OkHttpClient.Builder().build()
  private val handler = new AtomicReference[McpOperationHandler]()

  override def start(messageHandler: McpOperationHandler): Unit = {
    handler.set(messageHandler)
  }

  override def initialize(request: McpInitializeRequest): CompletableFuture[JsonNode] = {
    try {
      val payload = OBJECT_MAPPER.writeValueAsString(request)
      if (logRequests) {
        log.info("request: {}", payload)
      }
      val httpRequest = new Request.Builder()
        .url(httpUrl)
        .header("Content-Type", "application/json")
        .post(RequestBody.create(OBJECT_MAPPER.writeValueAsBytes(request)))
        .build()
      execute(httpRequest, request.getId)
    } catch {
      case e: JsonProcessingException => CompletableFuture.failedFuture(e)
    }
  }

  private def execute(request: Request, id: Long): CompletableFuture[JsonNode] = {
    val future = new CompletableFuture[JsonNode]()
    handler.get().startOperation(id, future)
    client.newCall(request).enqueue(new Callback() {
      override def onFailure(call: Call, e: IOException): Unit = {
        future.completeExceptionally(e)
      }

      override def onResponse(call: Call, response: Response): Unit = {
        val statusCode = response.code
        if (!isExpectedStatusCode(statusCode)) {
          future.completeExceptionally(new RuntimeException("Unexpected status code: " + statusCode))
        } else {
          val payload = response.body().byteString().utf8()
          if (logResponses) {
            log.info("response: {}", payload)
          }
          handler.get().handle(OBJECT_MAPPER.readTree(payload))
        }
      }
    })
    future
  }

  private def isExpectedStatusCode(statusCode: Int) = statusCode >= 200 && statusCode < 300

  override def listTools(request: McpListToolsRequest): CompletableFuture[JsonNode] = {
    try {
      val payload = OBJECT_MAPPER.writeValueAsString(request)
      if (logRequests) {
        log.info("request: {}", payload)
      }
      val httpRequest = new Request.Builder()
        .url(httpUrl)
        .header("Content-Type", "application/json")
        .post(RequestBody.create(OBJECT_MAPPER.writeValueAsBytes(request)))
        .build()
      execute(httpRequest, request.getId)
    } catch {
      case e: JsonProcessingException => CompletableFuture.failedFuture(e)
    }
  }

  override def executeTool(request: McpCallToolRequest): CompletableFuture[JsonNode] = {
    try {
      val payload = OBJECT_MAPPER.writeValueAsString(request)
      if (logRequests) {
        log.info("request: {}", payload)
      }
      val httpRequest = new Request.Builder()
        .url(httpUrl)
        .header("Content-Type", "application/json")
        .post(RequestBody.create(OBJECT_MAPPER.writeValueAsBytes(request)))
        .build()
      execute(httpRequest, request.getId)
    } catch {
      case e: JsonProcessingException => CompletableFuture.failedFuture(e)
    }
  }

  override def cancelOperation(operationId: Long): Unit = {
    ()
  }

  override def close(): Unit = {
    client.dispatcher.executorService.shutdown()
  }
}
*/