package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins

import otoroshi.env.Env
import otoroshi.events.{CustomDataExporter, CustomDataExporterContext, ExportResult}
import otoroshi.next.plugins.api.{NgPluginCategory, NgPluginVisibility, NgStep}
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.Logger
import play.api.libs.json.*
import play.api.libs.ws.JsonBodyWritables.writeableOf_JsValue

import scala.concurrent.duration.DurationInt
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/**
 * How an alert of a workspace of MCP Studio reads in each kind of channel. Pure: the payloads are tested as they are.
 */
object McpStudioAlertMessages {

  val Formats: Seq[String] = Seq("slack", "discord", "teams", "generic")

  private def colorOf(severity: String): String = severity.toLowerCase match {
    case "critical" | "error" => "#E5484D"
    case "warning" | "warn"   => "#F5A524"
    case _                    => "#3E63DD"
  }

  private def emoji(severity: String): String = severity.toLowerCase match {
    case "critical" | "error" => ":rotating_light:"
    case "warning" | "warn"   => ":warning:"
    case _                    => ":information_source:"
  }

  // what each condition measured, in words
  def details(event: JsValue): Seq[String] = (event \ "conditions").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map { c =>
    val value = (c \ "value").asOpt[Double].map(v => if (v == math.rint(v)) v.toLong.toString else String.format(java.util.Locale.ROOT, "%.4f", Double.box(v))).getOrElse("n/a")
    s"${(c \ "query").asOpt[String].getOrElse("?")}: $value ${(c \ "operator").asOpt[String].getOrElse("")} ${(c \ "threshold").asOpt[Double].map(t => if (t == math.rint(t)) t.toLong.toString else t.toString).getOrElse("")}".trim
  }

  def payload(format: String, event: JsValue, workspace: String): JsValue = {
    val name = (event \ "alertName").asOpt[String].getOrElse("MCP Studio alert")
    val severity = (event \ "severity").asOpt[String].getOrElse("warning")
    val message = (event \ "message").asOpt[String].getOrElse("")
    val title = s"[$workspace] $name"
    val lines = details(event)
    format match {
      case "slack" => Json.obj(
        "text" -> s"${emoji(severity)} $title",
        "attachments" -> Json.arr(Json.obj(
          "color" -> colorOf(severity),
          "text" -> (message +: lines).filter(_.nonEmpty).mkString("\n"),
          "fields" -> Json.arr(Json.obj("title" -> "Severity", "value" -> severity, "short" -> true)),
        )),
      )
      case "discord" => Json.obj(
        "content" -> title,
        "embeds" -> Json.arr(Json.obj(
          "title" -> name,
          "description" -> (message +: lines).filter(_.nonEmpty).mkString("\n"),
          "color" -> Integer.parseInt(colorOf(severity).stripPrefix("#"), 16),
          "footer" -> Json.obj("text" -> s"MCP Studio · $workspace · $severity"),
        )),
      )
      case "teams" => Json.obj(
        "type" -> "message",
        "attachments" -> Json.arr(Json.obj(
          "contentType" -> "application/vnd.microsoft.card.adaptive",
          "content" -> Json.obj(
            "$schema" -> "http://adaptivecards.io/schemas/adaptive-card.json",
            "type" -> "AdaptiveCard",
            "version" -> "1.4",
            "body" -> JsArray(Seq(
              Json.obj("type" -> "TextBlock", "size" -> "Medium", "weight" -> "Bolder", "text" -> title, "wrap" -> true),
              Json.obj("type" -> "TextBlock", "text" -> message, "wrap" -> true),
            ) ++ lines.map(l => Json.obj("type" -> "TextBlock", "text" -> l, "wrap" -> true, "isSubtle" -> true))),
          ),
        )),
      )
      case _ => Json.obj(
        "source" -> "mcp-studio",
        "workspace" -> workspace,
        "alert" -> name,
        "severity" -> severity,
        "message" -> message,
        "conditions" -> (event \ "conditions").asOpt[JsArray].getOrElse(Json.arr()),
        "fired_at" -> (event \ "@timestamp").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      )
    }
  }
}

/**
 * The data exporter of the alerts of a workspace of MCP Studio: it gets the alerts the user analytics fire for the
 * workspace (its team), posts each one to the channels of the workspace, formatted for each, and keeps the last ones
 * for the history the studio shows.
 */
class McpStudioAlertsNotifier extends CustomDataExporter {

  private val logger = Logger("otoroshi-extension-mcp-studio-alerts")

  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))
  override def steps: Seq[NgStep] = Seq.empty
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def core: Boolean = false
  override def name: String = "Cloud APIM - MCP Studio alerts"
  override def description: Option[String] = "Posts the alerts of an MCP Studio workspace to its channels (Slack, Discord, Teams, webhooks)".some

  override def accept(event: JsValue, ctx: CustomDataExporterContext)(using env: Env): Boolean = {
    val team = (ctx.config \ "team").asOpt[String]
    (event \ "@type").asOpt[String].contains("AlertEvent") &&
      (event \ "alert").asOpt[String].contains("UserAnalyticsAlert") &&
      team.exists(t => (event \ "teams").asOpt[Seq[String]].exists(_.contains(t)))
  }

  override def project(event: JsValue, ctx: CustomDataExporterContext)(using env: Env): JsValue = event

  override def send(events: Seq[JsValue], ctx: CustomDataExporterContext)(using ec: ExecutionContext, env: Env): Future[ExportResult] = {
    val wsId = (ctx.config \ "workspace").asOpt[String].getOrElse("")
    val ext = env.adminExtensions.extension[AiExtension].get
    ext.datastores.mcpStudioWorkspacesDataStore.findById(wsId).flatMap {
      case None => Future.successful(ExportResult.ExportResultSuccess)
      case Some(ws) =>
        McpStudioAlertChannels.of(ws.id, ws.settings).map(_.filterNot(c => (c \ "enabled").asOpt[Boolean].contains(false))).flatMap { channels =>
          Future.sequence(events.map { event =>
            McpStudioAlerts.remember(wsId, event).flatMap { _ =>
              Future.sequence(channels.map(c => McpStudioAlerts.post(c, McpStudioAlertMessages.payload((c \ "format").asOpt[String].getOrElse("generic"), event, com.cloud.apim.otoroshi.extensions.aigateway.studio.McpStudioConfig.current(env).labelOf(ws.name)))))
            }
          })
        }.map(_ => ExportResult.ExportResultSuccess).recover { case e: Throwable =>
          logger.error(s"error while posting the alerts of the workspace $wsId", e)
          ExportResult.ExportResultFailure(e.getMessage)
        }
    }
  }

  override def startExporter(ctx: CustomDataExporterContext)(using ec: ExecutionContext, env: Env): Future[Unit] = ().vfuture
  override def stopExporter(ctx: CustomDataExporterContext)(using ec: ExecutionContext, env: Env): Future[Unit] = ().vfuture
}

/**
 * The channels of a workspace. Their names and formats are in the settings of the workspace, their urls in a key of
 * their own. A channel written with its url in the workspace keeps it there until the channels are saved again.
 */
object McpStudioAlertChannels {

  private def urlsKey(wsId: String)(using env: Env): String = s"${env.storageRoot}:extensions:cloud-apim_extensions_LlmExtension:mcpstudio:alert-channels:$wsId"

  // a reference to a vault, alone: filled when a message is posted
  def isVaultReference(url: String): Boolean = url.matches("""\$\{vault://[^{}\s]+\}""")

  def isHttp(url: String): Boolean = url.startsWith("https://") || url.startsWith("http://")

  private def urlsOf(wsId: String)(using env: Env, ec: ExecutionContext): Future[Map[String, String]] =
    env.datastores.rawDataStore.get(urlsKey(wsId)).map(_.flatMap(b => Try(Json.parse(b.utf8String).as[Map[String, String]]).toOption).getOrElse(Map.empty))

  // the channels, each with its url
  def of(wsId: String, settings: JsObject)(using env: Env, ec: ExecutionContext): Future[Seq[JsObject]] = {
    val channels = (settings \ "alert_channels").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
    if (channels.forall(c => (c \ "url").asOpt[String].isDefined)) channels.vfuture
    else urlsOf(wsId).map { urls =>
      channels.map { c =>
        if ((c \ "url").asOpt[String].isDefined) c
        else c ++ (c \ "id").asOpt[String].flatMap(urls.get).map(u => Json.obj("url" -> u)).getOrElse(Json.obj())
      }
    }
  }

  def saveUrls(wsId: String, urls: Map[String, String])(using env: Env, ec: ExecutionContext): Future[Unit] =
    if (urls.isEmpty) forget(wsId) else env.datastores.rawDataStore.set(urlsKey(wsId), Json.toJson(urls).stringify.byteString, None).map(_ => ())

  def forget(wsId: String)(using env: Env, ec: ExecutionContext): Future[Unit] =
    env.datastores.rawDataStore.del(Seq(urlsKey(wsId))).map(_ => ())
}

object McpStudioAlerts {

  private val HistorySize = 200L

  private def historyKey(wsId: String)(using env: Env): String = s"${env.storageRoot}:extensions:cloud-apim_extensions_LlmExtension:mcpstudio:alerts:$wsId"

  // the last alerts of a workspace, newest first (a json array: alerts are rare, a read and a write each is enough)
  def remember(wsId: String, event: JsValue)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    val key = historyKey(wsId)
    history(wsId).flatMap { current =>
      env.datastores.rawDataStore.set(key, JsArray((event +: current).take(HistorySize.toInt)).stringify.byteString, None).map(_ => ())
    }.recover { case _ => () }
  }

  def history(wsId: String)(using env: Env, ec: ExecutionContext): Future[Seq[JsValue]] =
    env.datastores.rawDataStore.get(historyKey(wsId)).map(_.flatMap(b => Try(Json.parse(b.utf8String).as[Seq[JsValue]]).toOption).getOrElse(Seq.empty))

  def forget(wsId: String)(using env: Env, ec: ExecutionContext): Future[Unit] =
    env.datastores.rawDataStore.del(Seq(historyKey(wsId))).map(_ => ())

  // a channel takes an http(s) url only, given as it is or by a reference to a vault
  def post(channel: JsValue, payload: JsValue)(using env: Env, ec: ExecutionContext): Future[Either[String, Int]] = {
    val url = (channel \ "url").asOpt[String].getOrElse("")
    val filled = if (McpStudioAlertChannels.isVaultReference(url)) env.vaults.fillSecretsAsync("mcp-studio-alert-channel", url) else url.vfuture
    filled.flatMap {
      case url if !McpStudioAlertChannels.isHttp(url) => Future.successful(Left("the channel has no http(s) url"))
      case url =>
        env.Ws.url(url).withRequestTimeout(10.seconds).withHttpHeaders("Content-Type" -> "application/json").post(payload).map { resp =>
          if (resp.status >= 200 && resp.status < 300) Right(resp.status) else Left(s"the channel answered ${resp.status}")
        }.recover { case e: Throwable => Left(e.getMessage) }
    }
  }
}
