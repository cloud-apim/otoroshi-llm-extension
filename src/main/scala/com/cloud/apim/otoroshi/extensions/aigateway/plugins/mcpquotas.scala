package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins

import otoroshi.el.GlobalExpressionLanguage
import otoroshi.env.Env
import otoroshi.next.plugins.api.*
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import org.joda.time.{DateTime, DateTimeZone}
import play.api.libs.json.*
import play.api.libs.typedmap.TypedKey

import scala.concurrent.{ExecutionContext, Future}
import scala.util.*

/**
 * The quotas of the tool calls of an MCP server, per consumer: what a plan of a route grants each of its consumers.
 * A call of an MCP endpoint is one JSON-RPC message, an `initialize`, a `tools/list` or a `tools/call`
 * alike: the quotas of the calls of a route count them all. These quotas count the tool calls only.
 *
 * The plugin sits beside the MCP endpoint (the plugins of a plan, of a route): it says the quotas of the call and the
 * consumer they count, and the MCP endpoint counts each tool call against them (`McpToolsQuota.allows`), whatever its
 * transport — streamable HTTP, SSE, websocket. A tool call over a quota is refused, the others answer.
 *
 * The consumer is an expression of the otoroshi expression language (`${apikey.clientId}` by default, or a metadata of
 * the key: `${apikey.metadata.team}`). The windows are a minute, the current day and the current month,
 * in UTC; 0 is no limit. The counters are in the shared datastore: the quotas hold across a cluster.
 *
 * An api key may have quotas of its own: its `mcp_tools_quota` metadata, `per_minute=N,per_day=N,per_month=N` (any of
 * them, comma or space separated, 0 for no limit), replaces the windows it names for its calls; the others stay the
 * ones of the plugin.
 */
case class McpToolsQuotaConfig(partitionBy: String = "${apikey.clientId}", perMinute: Long = 0L, perDay: Long = 0L, perMonth: Long = 0L) extends NgPluginConfig {
  def json: JsValue = McpToolsQuotaConfig.format.writes(this)
  def isEmpty: Boolean = perMinute <= 0L && perDay <= 0L && perMonth <= 0L
  // the windows an api key names replace these ones
  def overriddenBy(windows: Map[String, Long]): McpToolsQuotaConfig = copy(
    perMinute = windows.getOrElse("per_minute", perMinute),
    perDay = windows.getOrElse("per_day", perDay),
    perMonth = windows.getOrElse("per_month", perMonth),
  )
}

object McpToolsQuotaConfig {
  val default = McpToolsQuotaConfig()
  // the metadata of an api key that holds quotas of its own
  val MetadataKey = "mcp_tools_quota"
  private val Windows = Set("per_minute", "per_day", "per_month")
  // `per_minute=N,per_day=N,per_month=N`, any of them: what is not a window with a whole number of zero or more is ignored
  def windowsOf(value: String): Map[String, Long] =
    value.split("[,\\s]+").toSeq.map(_.trim).filter(_.nonEmpty).flatMap { entry =>
      entry.split("=", 2) match {
        case Array(k, v) if Windows.contains(k.trim.toLowerCase) => v.trim.toLongOption.filter(_ >= 0L).map(k.trim.toLowerCase -> _)
        case _                                                   => None
      }
    }.toMap
  // the quotas of the calls of an api key: the ones of the plugin, with the windows the key names
  def forKey(config: McpToolsQuotaConfig, metadata: Map[String, String]): McpToolsQuotaConfig =
    metadata.get(MetadataKey).map(v => config.overriddenBy(windowsOf(v))).getOrElse(config)
  val format = new Format[McpToolsQuotaConfig] {
    override def writes(o: McpToolsQuotaConfig): JsValue = Json.obj(
      "partition_by" -> o.partitionBy,
      "per_minute" -> o.perMinute,
      "per_day" -> o.perDay,
      "per_month" -> o.perMonth,
    )
    override def reads(json: JsValue): JsResult[McpToolsQuotaConfig] = Try {
      McpToolsQuotaConfig(
        partitionBy = json.select("partition_by").asOpt[String].map(_.trim).filter(_.nonEmpty).getOrElse(default.partitionBy),
        perMinute = json.select("per_minute").asOpt[Long].getOrElse(0L),
        perDay = json.select("per_day").asOpt[Long].getOrElse(0L),
        perMonth = json.select("per_month").asOpt[Long].getOrElse(0L),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
  }
  val configFlow = Seq("partition_by", "per_minute", "per_day", "per_month")
  val configSchema = Some(Json.obj(
    "partition_by" -> Json.obj("type" -> "string", "label" -> "Count by", "props" -> Json.obj("help" -> "an expression: ${apikey.clientId}, ${apikey.metadata.team}…")),
    "per_minute" -> Json.obj("type" -> "number", "label" -> "Tool calls per minute", "props" -> Json.obj("help" -> "0: no limit")),
    "per_day" -> Json.obj("type" -> "number", "label" -> "Tool calls per day", "props" -> Json.obj("help" -> "0: no limit, the current day in UTC")),
    "per_month" -> Json.obj("type" -> "number", "label" -> "Tool calls per month", "props" -> Json.obj("help" -> "0: no limit, the current month in UTC")),
  ))
}

// the quotas a call counts against, and the consumer they count: resolved when the plugin ran
case class McpToolsQuotaScope(config: McpToolsQuotaConfig, partition: String)

object McpToolsQuota {

  val ScopeKey = TypedKey[McpToolsQuotaScope]("cloud-apim.ai-gateway.McpToolsQuotaScope")

  // what the expression language answers when it finds nothing
  private def found(value: String): Boolean = value.nonEmpty && value != "bad-expr" && !value.startsWith("no-") && !value.contains("${")

  /** None when the tool call is within the quotas of the call (or when it has none), the reason it is not otherwise */
  def allows(attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Option[String]] = attrs.get(ScopeKey) match {
    case None => Future.successful(None)
    case Some(scope) =>
      val now = DateTime.now(DateTimeZone.UTC)
      val segment = scope.partition.sha256.take(32)
      val windows = Seq(
        (scope.config.perMinute, s"m:${System.currentTimeMillis() / 60000L}", 60000L, "a minute"),
        (scope.config.perDay, s"d:${now.toString("yyyy-MM-dd")}", 2L * 86400000L, "a day"),
        (scope.config.perMonth, s"M:${now.toString("yyyy-MM")}", 32L * 86400000L, "a month"),
      ).filter(_._1 > 0L)
      Future.sequence(windows.map { case (limit, window, ttl, label) =>
        val key = s"${env.storageRoot}:llmext:mcp:quota:$segment:$window"
        env.datastores.rawDataStore.incrby(key, 1L).flatMap { count =>
          (if (count == 1L) env.datastores.rawDataStore.pexpire(key, ttl) else Future.successful(true)).map(_ => (count, limit, label))
        }
      }).map(_.collectFirst { case (count, limit, label) if count > limit => s"the quota of tool calls is exceeded: $limit $label" })
  }

  /** the scope of the call, from the configuration of the plugin and the quotas of its api key */
  def scopeOf(plugin: McpToolsQuotaConfig, ctx: NgAccessContext)(using env: Env): Option[McpToolsQuotaScope] = {
    val config = McpToolsQuotaConfig.forKey(plugin, ctx.apikey.map(_.metadata).getOrElse(Map.empty))
    if (config.isEmpty) None
    else {
      val partition = GlobalExpressionLanguage.apply(
        value = config.partitionBy,
        req = ctx.request.some,
        service = ctx.route.legacy.some,
        route = ctx.route.some,
        apiKey = ctx.apikey,
        user = ctx.user,
        context = Map.empty,
        attrs = ctx.attrs,
        env = env
      ).trim
      // a consumer the expression does not find counts with the others it does not find
      Some(McpToolsQuotaScope(config, if (found(partition)) partition.toLowerCase else "unknown"))
    }
  }
}

class McpToolsQuota extends NgAccessValidator {

  override def steps: Seq[NgStep] = Seq(NgStep.ValidateAccess)
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"), NgPluginCategory.AccessControl)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = McpToolsQuotaConfig.configFlow
  override def configSchema: Option[JsObject] = McpToolsQuotaConfig.configSchema
  override def name: String = "Cloud APIM - MCP tool calls quotas"
  override def description: Option[String] = "The quotas of the tool calls of the MCP endpoint of the route, per consumer: a minute, a day, a month. The other messages of the protocol (initialize, tools/list…) are not tool calls.".some
  override def defaultConfigObject: Option[NgPluginConfig] = McpToolsQuotaConfig.default.some

  override def start(env: Env): Future[Unit] = {
    env.adminExtensions.extension[AiExtension].foreach { ext =>
      ext.logger.info("the 'MCP tool calls quotas' plugin is available !")
    }
    ().vfuture
  }

  override def access(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    val config = ctx.cachedConfig(internalName)(McpToolsQuotaConfig.format).getOrElse(McpToolsQuotaConfig.default)
    McpToolsQuota.scopeOf(config, ctx).foreach(scope => ctx.attrs.put(McpToolsQuota.ScopeKey -> scope))
    NgAccess.NgAllowed.vfuture
  }
}
