package com.cloud.apim.otoroshi.extensions.aigateway.studio

import otoroshi.next.analytics.queries.{AnalyticsRuntime, Filters}
import otoroshi.next.extensions.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.mvc.{Result, Results}

import scala.concurrent.Future

/**
 * What MCP Studio shows of the activity of a workspace: the analytics queries of the extension, of the gateway and of
 * the Threat Studio, always narrowed to the routes of the servers of the workspace and to its tenant.
 */
trait McpStudioObserve extends McpStudioIdentity {

  import AiStudioApiError.*
  import StudioForm.*

  // the gateway queries of Otoroshi a server shows (they filter on one route)
  private val GatewayQueries = Set(
    "requests_total", "errors_total", "requests_by_status", "requests_by_method", "requests_by_country", "requests_by_apikey",
    "requests_by_user", "error_rate_ts", "duration_avg_ts", "overhead_avg_ts", "duration_percentiles_ts", "traffic_in_out_ts",
    "requests_by_status_class_ts", "response_time_heatmap", "requests_per_second", "top_error_routes",
  )
  // the families that take the routes they count (`route_ids`): the MCP ones of the extension, the Threat Studio ones
  private val Families = Seq("cloudapim_mcp_", "cloudapim_security_", "cloudapim_waf_")

  protected def routesOfWorkspace(ws: Workspace)(using call: AiStudioApiRequest): Future[Seq[String]] =
    serversOf(ws.id).map(_.map(s => metaOf(s, MetaRoute).getOrElse(routeIdOfServer(McpVirtualServers.idOf(s)))))

  /**
   * A query of the activity of a workspace, or of one of its servers (`server`): a query that takes the routes it
   * counts gets the ones of the workspace (or of the server), any other only runs on one server, on its route.
   */
  protected def runAnalytics(ws: Workspace, form: JsObject)(using call: AiStudioApiRequest): Future[Result] = {
    val queryId = string(form, "query").getOrElse(throw badRequest("'query' is required"))
    if (!(Families.exists(queryId.startsWith) || GatewayQueries.contains(queryId))) {
      throw badRequest(s"only the mcp, security and gateway queries can be run on a workspace, not '$queryId'")
    }
    if (!(environment.clusterConfig.mode.isOff || environment.clusterConfig.mode.isLeader)) throw notFound("leader-only endpoint")
    val query = AnalyticsRuntime.registry.flatMap(_.find(queryId)).getOrElse(throw notFound(s"unknown query '$queryId'"))
    // the probes of the sources are counted per workspace, the rest per route
    val probes = query.params.exists(_.name == "workspace") && queryId.startsWith("cloudapim_mcp_probes_")
    val takesRoutes = query.params.exists(_.name == "route_ids")
    for {
      routes <- routesOfWorkspace(ws)
      server <- string(form, "server").filter(_.nonEmpty) match {
        case None      => Future.successful(None)
        case Some(sid) => workspaceServer(ws, sid).map(s => Some(metaOf(s, MetaRoute).getOrElse(routeIdOfServer(sid))))
      }
      result <- {
        val scope = server.map(Seq(_)).getOrElse(routes)
        // the filters of the caller, never its route, its group nor its tenant
        val base = Filters.fromJson(obj(form, "filters").getOrElse(Json.obj()) - "route_id" - "group_id" - "tenant").copy(tenant = Some(ws.tenant))
        // a gateway query counts one server (its route), or all of them (the service group of their routes)
        val filters =
          if (takesRoutes || probes) base.copy(routeId = None)
          else if (server.isDefined) base.copy(routeId = server)
          else base.copy(routeId = None, groupId = Some(groupIdOf(ws.id)))
        val params = obj(form, "params").getOrElse(Json.obj()) ++
          (if (takesRoutes) Json.obj("route_ids" -> scope) else Json.obj()) ++
          (if (probes) Json.obj("workspace" -> ws.id) else Json.obj())
        AnalyticsRuntime.executor match {
          case None => Results.InternalServerError(Json.obj("error" -> "internal_error", "error_description" -> "analytics runtime not initialized")).vfuture
          case Some(executor) =>
            executor.run(queryId, filters, params, string(form, "bucket"), boolean(form, "compare").getOrElse(false), boolean(form, "nocache").getOrElse(false)).map {
              case Left(err) if err.contains("no active") => Results.PreconditionFailed(Json.obj("error" -> "precondition_failed", "error_description" -> err))
              case Left(err) if err.startsWith("unknown") => Results.NotFound(Json.obj("error" -> "not_found", "error_description" -> err))
              case Left(err) => Results.BadRequest(Json.obj("error" -> "bad_request", "error_description" -> err))
              case Right(res) => Results.Ok(res)
            }
        }
      }
    } yield result
  }

  // the seals of the audit trail live in the database of the user analytics, read on the leader
  private def withAnalyticsDb(f: (otoroshi.next.analytics.exporter.UserAnalyticsExporterSettings, io.vertx.sqlclient.Pool) => Future[JsObject]): Future[Result] =
    if (!(environment.clusterConfig.mode.isOff || environment.clusterConfig.mode.isLeader)) throw notFound("leader-only endpoint")
    else otoroshi.next.analytics.exporter.UserAnalyticsExporterRegistry.activeRunning(using environment, ec).flatMap {
      case None => Results.PreconditionFailed(Json.obj("error" -> "precondition_failed", "error_description" -> "no active user-analytics exporter")).vfuture
      case Some((settings, pool)) => f(settings, pool).map(ok)
    }

  protected def observeRoutes: Seq[AdminExtensionAdminApiRoute] = Seq(
    route("POST", "/workspaces/:id/analytics/_query", wantsBody = true) {
      withWorkspace(ws => runAnalytics(ws, call.form))
    },
    // the seals of the audit trail of the organization of the workspace: the last one, the calls not sealed yet
    route("GET", "/workspaces/:id/audit/_seals") {
      withWorkspace { ws =>
        val config = McpStudioConfig.current(environment)
        withAnalyticsDb((s, pool) => McpAuditSeals.status(s, pool, ws.tenant).map(_ ++ Json.obj("enabled" -> config.sealsEnabled, "kid" -> McpAuditSealKeys.certIdOf(environment))))
      }
    },
    // the seals of a period checked again: signatures, hashes, chain, and their calls read again
    route("POST", "/workspaces/:id/audit/_verify", wantsBody = true) {
      withWorkspace { ws =>
        val to = call.form.select("to").asOpt[Long].map(java.time.Instant.ofEpochMilli).getOrElse(java.time.Instant.now())
        val from = call.form.select("from").asOpt[Long].map(java.time.Instant.ofEpochMilli).getOrElse(to.minusSeconds(24 * 3600))
        withAnalyticsDb((s, pool) => McpAuditSeals.verify(s, pool, kid => McpAuditSealKeys.algorithmOf(kid)(using environment), ws.tenant, from, to))
      }
    },
    // the public keys of the seals, to check them anywhere
    route("GET", "/workspaces/:id/audit/_seal-keys") {
      withWorkspace(ws => withAnalyticsDb((s, pool) => McpAuditSeals.kids(s, pool, ws.tenant).map(kids => McpAuditSealKeys.jwks(kids :+ McpAuditSealKeys.certIdOf(environment)))))
    },
  )
}
