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

  // how long a call checks each trail, and the anchors, before it answers what is left
  private val CheckFor = scala.concurrent.duration.FiniteDuration(5, java.util.concurrent.TimeUnit.SECONDS)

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
    // the seals of the audit trail of the organization of the workspace: the last seal of each trail, the rows not
    // sealed yet, and the anchors
    route("GET", "/workspaces/:id/audit/_seals") {
      withWorkspace { ws =>
        val config = McpStudioConfig.current(environment)
        withAnalyticsDb { (s, pool) =>
          for {
            calls    <- McpAuditSeals.status(s, pool, ws.tenant, McpAuditSeals.Calls)
            payloads <- McpAuditSeals.status(s, pool, ws.tenant, McpAuditSeals.Payloads)
            anchors  <- McpAuditAnchors.status(s, pool, ws.tenant, config.timestamps.isDefined, config.copies.isDefined)
          } yield calls ++ Json.obj(
            "enabled" -> config.sealsEnabled,
            "post_quantum" -> config.sealsPostQuantum,
            "sign_every_minutes" -> config.sealsSignEvery.toMinutes,
            "trails" -> Json.arr(calls, payloads ++ Json.obj("enabled" -> config.sealsPayloads)),
            "anchoring" -> (anchors ++ Json.obj(
              "enabled" -> config.anchoringEnabled,
              "every_minutes" -> config.anchorEvery.toMinutes,
              "authorities" -> config.timestamps.map(_.urls).getOrElse(Seq.empty[String]),
              "internal_authority" -> config.timestamps.exists(_.internal),
              "copies" -> config.copies.map(c => JsString(c.describe)).getOrElse(JsNull).as[JsValue],
              "object_lock" -> config.copies.flatMap(_.lockMode).map(JsString.apply).getOrElse(JsNull).as[JsValue],
            )),
          )
        }
      }
    },
    // the seals of a period checked again (signatures, hashes, chain, and their rows read again), for each trail, and
    // the anchors that hold them (timestamps, copies). A long period takes several calls: the answer is not `complete`,
    // and its `next` is what the next call gives as `after` to go on
    route("POST", "/workspaces/:id/audit/_verify", wantsBody = true) {
      withWorkspace { ws =>
        val to = call.form.select("to").asOpt[Long].map(java.time.Instant.ofEpochMilli).getOrElse(java.time.Instant.now())
        val from = call.form.select("from").asOpt[Long].map(java.time.Instant.ofEpochMilli).getOrElse(to.minusSeconds(24 * 3600))
        val after = (what: String) => call.form.select("after").select(what).asOpt[Long].filter(_ > 0).getOrElse(0L)
        val config = McpStudioConfig.current(environment)
        withAnalyticsDb { (s, pool) =>
          for {
            keyOf    <- McpAuditSigners.lookup(environment)
            internal <- McpAuditSigners.timestampCertificates(environment)
            calls    <- McpAuditSeals.verify(s, pool, keyOf, ws.tenant, from, to, McpAuditSeals.Calls, after = after("calls"), within = CheckFor)
            payloads <- McpAuditSeals.verify(s, pool, keyOf, ws.tenant, from, to, McpAuditSeals.Payloads, after = after("payloads"), within = CheckFor)
            copier   <- McpAuditAnchoring.copier(environment, config)
            // the anchors made during the period, and the day after it: the ones that hold its seals
            anchors  <- McpAuditAnchors.verify(s, pool, keyOf, ws.tenant, from, to.plusSeconds(24 * 3600), config.timestamps.map(_.trusted).getOrElse(Seq.empty), internal, config.timestamps.isDefined, copier, after = after("anchors"), within = CheckFor)
          } yield {
            val trails = Seq(calls) ++ (if (config.sealsPayloads || payloads.select("last_seq").asOpt[Long].exists(_ > 0)) Seq(payloads) else Seq.empty)
            Json.obj(
              "tenant" -> ws.tenant,
              "intact" -> (trails.forall(_.select("intact").asOpt[Boolean].contains(true)) && anchors.select("intact").asOpt[Boolean].contains(true)),
              "complete" -> Seq(calls, payloads, anchors).forall(_.select("complete").asOpt[Boolean].contains(true)),
              "next" -> Json.obj("calls" -> calls.select("next").as[Long], "payloads" -> payloads.select("next").as[Long], "anchors" -> anchors.select("next").as[Long]),
              "trails" -> trails,
              "anchors" -> anchors,
            )
          }
        }
      }
    },
    // the public keys of the seals and of the anchors (PEM), and the certificates of the timestamp authority of the
    // gateway, to check them anywhere
    route("GET", "/workspaces/:id/audit/_seal-keys") {
      withWorkspace { ws =>
        withAnalyticsDb { (s, pool) =>
          for {
            seals    <- McpAuditSeals.kids(s, pool, ws.tenant)
            anchors  <- McpAuditAnchors.kids(s, pool, ws.tenant)
            keyOf    <- McpAuditSigners.lookup(environment)
            internal <- McpAuditSigners.timestampCertificates(environment)
          } yield Json.obj("keys" -> McpAuditSealKeys.publicKeys(keyOf, seals ++ anchors), "internal_timestamp_authority" -> internal.map(McpAuditProof.pemOf))
        }
      }
    },
    // what an auditor checks away from the gateway (scripts/mcp-audit-verify.mjs): the seals of a period, up to the
    // ones the anchors hold, their rows when asked (`rows=true`), the anchors, the public keys. The trail is the one of
    // the organization: its rows are for who reads all of it
    route("GET", "/workspaces/:id/audit/_proof") {
      withWorkspace { ws =>
        val to = call.request.getQueryString("to").flatMap(_.toLongOption).map(java.time.Instant.ofEpochMilli).getOrElse(java.time.Instant.now())
        val from = call.request.getQueryString("from").flatMap(_.toLongOption).map(java.time.Instant.ofEpochMilli).getOrElse(to.minusSeconds(24 * 3600))
        val withRows = call.flag("rows")
        if (withRows && !readsAllOf(ws.tenant)) throw forbidden("the rows of the proof are the calls of the whole organization: only who can read all of it gets them")
        val config = McpStudioConfig.current(environment)
        withAnalyticsDb { (s, pool) =>
          for {
            anchors <- McpAuditAnchors.exportAnchors(s, pool, ws.tenant, from, to.plusSeconds(24 * 3600))
            upTo     = (trail: String) => anchors.flatMap(_.select("heads").asOpt[Seq[JsObject]].getOrElse(Seq.empty)).filter(_.select("trail").asOpt[String].contains(trail)).flatMap(_.select("seq").asOpt[Long]).maxOption.getOrElse(0L)
            plain   <- Future.sequence(McpAuditSeals.Trails.map(t => McpAuditSeals.exportSeals(s, pool, ws.tenant, t, from, to, upTo(t.name), withRows = false).map(t -> _)))
            count    = plain.flatMap(_._2).map(_.select("count").asOpt[Int].getOrElse(0)).sum
            _        = if (withRows && count > McpAuditProof.MaxRows) throw badRequest(s"$count rows are sealed in this period, ${McpAuditProof.MaxRows} at most go with their seals: narrow the period")
            trails  <- if (withRows) Future.sequence(McpAuditSeals.Trails.map(t => McpAuditSeals.exportSeals(s, pool, ws.tenant, t, from, to, upTo(t.name), withRows = true).map(t -> _))) else Future.successful(plain)
            kids     = (trails.flatMap(_._2) ++ anchors).flatMap(o => McpAuditSignatures.listOf(o.select("signatures").asOpt[JsValue].getOrElse(JsNull))).flatMap(_.select("kid").asOpt[String]).distinct
            keyOf   <- McpAuditSigners.lookup(environment)
            internal <- McpAuditSigners.timestampCertificates(environment)
          } yield Json.obj(
            "type" -> "mcp-audit-proof",
            "v" -> 2,
            "tenant" -> ws.tenant,
            "generated_at" -> java.time.Instant.now().toString,
            "from" -> from.toString,
            "to" -> to.toString,
            "keys" -> McpAuditSealKeys.publicKeys(keyOf, kids),
            "trails" -> JsArray(trails.filter(_._2.nonEmpty).map { case (t, seals) => Json.obj("trail" -> t.name, "columns" -> t.columns, "with_rows" -> withRows, "seals" -> seals) }),
            "anchors" -> anchors,
            "timestamp_authority" -> config.timestamps.map(t => Json.obj("urls" -> t.urls, "internal" -> t.internal, "trusted_certs" -> t.trusted.map(McpAuditProof.pemOf))).getOrElse(JsNull).as[JsValue],
            // the timestamps of the authority of the gateway are checked against its own certificates: not a third party
            "internal_timestamp_authority" -> internal.map(McpAuditProof.pemOf),
            "copies" -> config.copies.map(c => JsString(c.describe)).getOrElse(JsNull).as[JsValue],
          )
        }
      }
    },
  )
}
