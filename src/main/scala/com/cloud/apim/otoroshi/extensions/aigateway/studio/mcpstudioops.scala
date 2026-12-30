package com.cloud.apim.otoroshi.extensions.aigateway.studio

import otoroshi.next.extensions.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{McpStudioAlertChannels, McpStudioAlertMessages, McpStudioAlerts}
import play.api.libs.json.*
import play.api.mvc.Results

import scala.concurrent.Future

/**
 * The operations of an MCP Studio workspace: its alerts (user analytics alerts of Otoroshi on its queries), the
 * channels they are posted to (one data exporter per workspace, see McpStudioAlertsNotifier), their history, and
 * the probes of its sources.
 */
trait McpStudioOps extends McpStudioObserve {

  import AiStudioApiError.*
  import StudioForm.*

  protected val UserAlerts = new Entities("analytics.otoroshi.io", "user-alerts")
  protected val DataExporters = new Entities("events.otoroshi.io", "data-exporters")

  private val NotifierPlugin = "cp:otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.McpStudioAlertsNotifier"

  protected def exporterIdOf(wsId: String): String = s"data-exporter_mcps_$wsId"

  /**
   * The kinds of alerts a workspace can have, each a condition on one query: (query, operator, needs a server, takes
   * the routes of the workspace, extra params)
   */
  private final case class AlertKind(query: String, operator: String, needsServer: Boolean = false, routes: Boolean = true, params: JsObject = Json.obj("side" -> "server"), label: String)

  private val AlertKinds: Map[String, AlertKind] = Map(
    "failure_rate" -> AlertKind("cloudapim_mcp_error_rate", ">", label = "The failure rate goes over"),
    "failures" -> AlertKind("cloudapim_mcp_errors_total", ">", label = "Failed calls go over"),
    "latency_p95" -> AlertKind("cloudapim_mcp_latency_p95", ">", label = "The p95 latency (ms) goes over"),
    "no_traffic" -> AlertKind("cloudapim_mcp_calls_total", "<", label = "Calls fall under"),
    "probe_failures" -> AlertKind("cloudapim_mcp_probes_failures", ">", routes = false, params = Json.obj(), label = "Failed probes of the sources go over"),
    "zero_trust_blocked" -> AlertKind("cloudapim_mcp_zero_trust_blocked_total", ">", needsServer = true, routes = false, params = Json.obj(), label = "Zero-trust blocks go over"),
    "security_enforced" -> AlertKind("cloudapim_security_enforced_total", ">", params = Json.obj(), label = "Threat Studio blocks go over"),
  )

  private val Severities = Seq("info", "warning", "critical")

  // the condition of an alert, with the routes the workspace (or its server) has now
  private def conditionOf(kind: AlertKind, threshold: Double, ws: Workspace, serverRoute: Option[String], routes: Seq[String]): JsObject = {
    val scope = serverRoute.map(Seq(_)).getOrElse(routes)
    Json.obj(
      "query" -> kind.query,
      "params" -> (kind.params ++
        (if (kind.routes) Json.obj("route_ids" -> scope) else Json.obj()) ++
        (if (kind.query.startsWith("cloudapim_mcp_probes_")) Json.obj("workspace" -> ws.id) else Json.obj())),
      "filters" -> (if (kind.needsServer) Json.obj("route_id" -> serverRoute.getOrElse("--")) else Json.obj()),
      "reducer" -> "max",
      "operator" -> kind.operator,
      "threshold" -> threshold,
    )
  }

  protected def alertJson(alert: JsObject): JsObject = {
    val condition = alert.select("conditions").asOpt[Seq[JsObject]].flatMap(_.headOption).getOrElse(Json.obj())
    Json.obj(
      "id" -> UserAlerts.idOf(alert),
      "name" -> alert.select("name").asOptString.getOrElse(""),
      "description" -> alert.select("description").asOptString.getOrElse(""),
      "enabled" -> alert.select("enabled").asOptBoolean.getOrElse(true),
      "kind" -> metaOf(alert, "mcp_studio_alert_kind").getOrElse(""),
      "server" -> optString(metaOf(alert, MetaServer)),
      "threshold" -> condition.select("threshold").asOpt[Double].getOrElse(0.0),
      "window_minutes" -> alert.select("windowSeconds").asOpt[Long].map(_ / 60).getOrElse(5L),
      "cooldown_minutes" -> alert.select("cooldownSeconds").asOpt[Long].map(_ / 60).getOrElse(15L),
      "severity" -> alert.select("severity").asOptString.getOrElse("warning"),
      "message" -> alert.select("message").asOptString.getOrElse(""),
    )
  }

  protected def workspaceAlert(ws: Workspace, aid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    UserAlerts.get(aid).map {
      case Some(a) if metaOf(a, MetaWorkspace).contains(ws.id) => a
      case _ => throw notFound("alert not found")
    }

  protected def saveAlert(ws: Workspace, form: JsObject, existing: Option[JsObject])(using call: AiStudioApiRequest): Future[JsObject] = {
    writable(ws)
    val prev = existing.getOrElse(Json.obj())
    val current = alertJson(prev)
    val kindName = string(form, "kind").orElse(metaOf(prev, "mcp_studio_alert_kind")).getOrElse(throw badRequest("'kind' is required"))
    val kind = AlertKinds.getOrElse(kindName, throw badRequest(s"unknown kind of alert '$kindName', expected ${AlertKinds.keys.toSeq.sorted.mkString(", ")}"))
    val name = string(form, "name").orElse(prev.select("name").asOptString).map(_.trim).filter(_.nonEmpty).getOrElse(kind.label)
    val threshold = number(form, "threshold").map(_.toDouble).getOrElse(current.select("threshold").as[Double])
    val window = number(form, "window_minutes").map(_.toLong).getOrElse(current.select("window_minutes").as[Long]).max(1L).min(24L * 60L)
    val cooldown = number(form, "cooldown_minutes").map(_.toLong).getOrElse(current.select("cooldown_minutes").as[Long]).max(1L).min(24L * 60L)
    val severity = string(form, "severity").orElse(prev.select("severity").asOptString).getOrElse("warning")
    if (!Severities.contains(severity)) throw badRequest(s"'severity' must be one of ${Severities.mkString(", ")}")
    val serverId = (if (has(form, "server")) string(form, "server") else metaOf(prev, MetaServer)).filter(_.nonEmpty)
    if (kind.needsServer && serverId.isEmpty) throw badRequest(s"an alert '$kindName' watches one server: give it 'server'")
    for {
      server <- serverId.map(sid => workspaceServer(ws, sid).map(Some(_))).getOrElse(Future.successful(None))
      routes <- routesOfWorkspace(ws)
      serverRoute = server.map(s => metaOf(s, MetaRoute).getOrElse(routeIdOfServer(McpVirtualServers.idOf(s))))
      base = existing.getOrElse(UserAlerts.template())
      entity = base ++ Json.obj(
        "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
        "id" -> existing.map(UserAlerts.idOf).getOrElse(entityIdOf("user-alert")),
        "name" -> name,
        "description" -> (if (has(form, "description")) string(form, "description").getOrElse("") else current.select("description").asOptString.getOrElse("")),
        "tags" -> prev.select("tags").asOpt[JsArray].getOrElse(Json.arr()).as[JsValue],
        "metadata" -> (objOf(prev.select("metadata")) - MetaServer ++ workspaceMetadata(ws.id, "alert", "mcp_studio_alert_kind" -> kindName) ++
          JsObject(server.map(s => MetaServer -> JsString(McpVirtualServers.idOf(s))).toSeq)),
        "enabled" -> boolean(form, "enabled").getOrElse(current.select("enabled").as[Boolean]),
        "windowSeconds" -> window * 60,
        "evaluationIntervalSeconds" -> 60,
        "cooldownSeconds" -> cooldown * 60,
        "severity" -> severity,
        "message" -> string(form, "message").orElse(prev.select("message").asOptString).filter(_.trim.nonEmpty).getOrElse(s"$name $threshold"),
        "combine" -> "AND",
        "conditions" -> Json.arr(conditionOf(kind, threshold, ws, serverRoute, routes)),
      )
      saved <- if (existing.isDefined) UserAlerts.update(entity) else UserAlerts.create(entity)
    } yield alertJson(saved)
  }

  // the alerts watch the routes the workspace has: a server added or removed changes them
  override protected def afterServersChanged(ws: Workspace)(using call: AiStudioApiRequest): Future[Unit] =
    for {
      _ <- super.afterServersChanged(ws)
      alerts <- UserAlerts.list(ws.id)
      routes <- routesOfWorkspace(ws)
      servers <- serversOf(ws.id)
      _ <- sequentially(alerts) { alert =>
        val kind = metaOf(alert, "mcp_studio_alert_kind").flatMap(AlertKinds.get)
        val server = metaOf(alert, MetaServer).flatMap(sid => servers.find(s => McpVirtualServers.idOf(s) == sid))
        kind match {
          case None => ().vfuture
          // an alert of a server that is gone goes with it
          case Some(_) if metaOf(alert, MetaServer).isDefined && server.isEmpty => UserAlerts.delete(UserAlerts.idOf(alert))
          case Some(k) =>
            val threshold = alertJson(alert).select("threshold").as[Double]
            val route = server.map(s => metaOf(s, MetaRoute).getOrElse(routeIdOfServer(McpVirtualServers.idOf(s))))
            UserAlerts.update(alert ++ Json.obj("conditions" -> Json.arr(conditionOf(k, threshold, ws, route, routes))))
        }
      }
    } yield ()

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // channels
  /////////////////////////////////////////////////////////////////////////////////////////////////

  // a url shown without its secrets: the host, then nothing (a webhook url is its own credential)
  private def masked(url: String): String = Option(java.net.URI.create(url)).map(u => s"${u.getScheme}://${u.getHost}/…").getOrElse("…")

  protected def channelsOf(ws: Workspace): Future[Seq[JsObject]] = McpStudioAlertChannels.of(ws.id, ws.settings)

  protected def channelJson(c: JsObject): JsObject = Json.obj(
    "id" -> c.select("id").asOptString.getOrElse(""),
    "name" -> c.select("name").asOptString.getOrElse(""),
    "format" -> c.select("format").asOptString.getOrElse("generic"),
    "enabled" -> c.select("enabled").asOptBoolean.getOrElse(true),
    "url" -> SecretSentinel,
    // a reference to a vault tells nothing of the url, it is shown as it is
    "url_hint" -> c.select("url").asOptString.map(u => if (McpStudioAlertChannels.isVaultReference(u)) u else scala.util.Try(masked(u)).getOrElse("…")).getOrElse(""),
  )

  private val SecretSentinel = "__ai_studio_secret__"

  /** the channels of a workspace, the whole list: an url left as the sentinel keeps the one stored */
  protected def saveChannels(ws: Workspace, form: JsObject)(using call: AiStudioApiRequest): Future[Seq[JsObject]] = {
    writable(ws)
    channelsOf(ws).flatMap(current => saveChannels(ws, form, current))
  }

  private def saveChannels(ws: Workspace, form: JsObject, current: Seq[JsObject])(using call: AiStudioApiRequest): Future[Seq[JsObject]] = {
    val channels = form.value.get("channels") match {
      case Some(JsArray(items)) => items.toSeq.map {
        case o: JsObject =>
          val id = string(o, "id").filter(_.nonEmpty).getOrElse(randomId(10))
          val url = string(o, "url").map(_.trim) match {
            case Some(SecretSentinel) | None => current.find(_.select("id").asOptString.contains(id)).flatMap(_.select("url").asOptString).getOrElse(throw badRequest("a new channel needs its 'url'"))
            case Some(u) => u
          }
          if (!McpStudioAlertChannels.isHttp(url) && !McpStudioAlertChannels.isVaultReference(url)) throw badRequest("a channel url must be an http(s) url, or a reference to a vault (${vault://...})")
          val format = string(o, "format").getOrElse("generic")
          if (!McpStudioAlertMessages.Formats.contains(format)) throw badRequest(s"'format' must be one of ${McpStudioAlertMessages.Formats.mkString(", ")}")
          Json.obj("id" -> id, "name" -> string(o, "name").getOrElse(format), "url" -> url, "format" -> format, "enabled" -> boolean(o, "enabled").getOrElse(true))
        case _ => throw badRequest("'channels' must be an array of objects")
      }
      case _ => throw badRequest("'channels' is required")
    }
    for {
      // the urls first: a channel of the workspace always has one
      _ <- McpStudioAlertChannels.saveUrls(ws.id, channels.map(c => c.select("id").asString -> c.select("url").asString).toMap)
      _ <- Workspaces.update(ws.entity ++ Json.obj("settings" -> (ws.settings ++ Json.obj("alert_channels" -> channels.map(_ - "url")))))
      _ <- ensureExporter(ws, channels.nonEmpty)
    } yield channels.map(channelJson)
  }

  // the data exporter posting the alerts of the workspace to its channels, there as long as it has channels
  private def ensureExporter(ws: Workspace, wanted: Boolean)(using call: AiStudioApiRequest): Future[Unit] = {
    val id = exporterIdOf(ws.id)
    DataExporters.get(id).flatMap {
      case Some(_) if wanted => ().vfuture
      case Some(_) => DataExporters.delete(id)
      case None if !wanted => ().vfuture
      case None =>
        val base = DataExporters.template(Map("type" -> "custom"))
        DataExporters.create(base ++ Json.obj(
          "_loc" -> ws.location,
          "id" -> id,
          "name" -> s"MCP Studio - ${ws.name} - alerts",
          "desc" -> "Posts the alerts of the MCP Studio workspace to its channels",
          "enabled" -> true,
          "type" -> "custom",
          "metadata" -> workspaceMetadata(ws.id, "exporter"),
          "bufferSize" -> 500,
          "groupSize" -> 10,
          "groupDuration" -> 5000,
          "filtering" -> Json.obj("include" -> Json.arr(Json.obj("@type" -> "AlertEvent")), "exclude" -> Json.arr()),
          "projection" -> Json.obj(),
          "config" -> Json.obj("ref" -> NotifierPlugin, "config" -> Json.obj("workspace" -> ws.id, "team" -> teamIdOf(ws.id))),
        )).map(_ => ())
    }
  }

  override protected def workspaceKinds: Seq[Entities] = super.workspaceKinds ++ Seq(UserAlerts, DataExporters)

  override protected def beforeWorkspaceDeletion(ws: Workspace)(using call: AiStudioApiRequest): Future[Unit] =
    super.beforeWorkspaceDeletion(ws).flatMap(_ => McpStudioAlerts.forget(ws.id)).flatMap(_ => McpStudioAlertChannels.forget(ws.id))

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // routes
  /////////////////////////////////////////////////////////////////////////////////////////////////

  protected def opsRoutes: Seq[AdminExtensionAdminApiRoute] = Seq(
    route("GET", "/workspaces/:id/alerts") {
      withWorkspace(ws => UserAlerts.list(ws.id).map(list => ok(JsArray(list.map(alertJson).sortBy(_.select("name").asString.toLowerCase)))))
    },
    route("GET", "/workspaces/:id/alerts/_kinds") {
      ok(JsArray(AlertKinds.toSeq.sortBy(_._1).map { case (id, k) => Json.obj("id" -> id, "label" -> k.label, "needs_server" -> k.needsServer, "query" -> k.query) })).vfuture
    },
    route("GET", "/workspaces/:id/alerts/_history") {
      withWorkspace(ws => McpStudioAlerts.history(ws.id).map(list => ok(JsArray(list))))
    },
    route("POST", "/workspaces/:id/alerts", wantsBody = true) {
      withWorkspace(ws => saveAlert(ws, call.form, None).map(a => Results.Created(a)))
    },
    route("PUT", "/workspaces/:id/alerts/:aid", wantsBody = true) {
      withWorkspace(ws => workspaceAlert(ws, call.param("aid")).flatMap(a => saveAlert(ws, call.form, Some(a))).map(ok))
    },
    route("DELETE", "/workspaces/:id/alerts/:aid") {
      withWorkspace(ws => for {
        _ <- Future.successful(writable(ws))
        _ <- workspaceAlert(ws, call.param("aid"))
        _ <- UserAlerts.delete(call.param("aid"))
      } yield Results.NoContent)
    },
    route("GET", "/workspaces/:id/alert-channels") {
      withWorkspace(ws => channelsOf(ws).map(list => ok(JsArray(list.map(channelJson)))))
    },
    route("PUT", "/workspaces/:id/alert-channels", wantsBody = true) {
      withWorkspace(ws => saveChannels(ws, call.form).map(list => ok(JsArray(list))))
    },
    route("POST", "/workspaces/:id/alert-channels/:cid/_test") {
      withWorkspace { ws =>
        writable(ws)
        channelsOf(ws).map(_.find(_.select("id").asOptString.contains(call.param("cid")))).flatMap {
          case None => Future.failed(notFound("channel not found"))
          case Some(c) =>
            val sample = Json.obj("alertName" -> "Test alert", "severity" -> "info", "message" -> "The channel is set up: the alerts of the workspace are posted here.", "conditions" -> Json.arr())
            McpStudioAlerts.post(c, McpStudioAlertMessages.payload(c.select("format").asOptString.getOrElse("generic"), sample, McpStudioConfig.current(environment).labelOf(ws.name))).map {
              case Right(status) => ok(Json.obj("ok" -> true, "status" -> status))
              case Left(err) => ok(Json.obj("ok" -> false, "error" -> err))
            }
        }
      }
    },
    route("POST", "/workspaces/:id/probes/_run") {
      withWorkspace { ws =>
        writable(ws)
        McpStudioProbes.runWorkspace(ws.id, environment, extension).map(results => ok(JsArray(results)))
      }
    },
  )
}
