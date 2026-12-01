package com.cloud.apim.otoroshi.extensions.aigateway.studio

import com.cloud.apim.otoroshi.extensions.aigateway.entities.{McpConnector, McpConnectorTransportKind, McpSupport}
import org.apache.pekko.actor.Cancellable
import otoroshi.env.Env
import otoroshi.events.AuditEvent
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.Logger
import play.api.libs.json.*

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/**
 * The availability of the sources of the servers of MCP Studio: every so often (`mcpstudio.probes_interval_seconds`
 * of the danger zone, 60 by default, 0 for never), on the leader, each source is asked for its tools, and how it
 * answered is an `McpStudioProbe` event the analytics keep. The probe uses a copy of the source that audits nothing:
 * a probe is not traffic, and never shows up as an upstream call.
 */
object McpStudioProbes {

  private val logger = Logger("otoroshi-extension-mcp-studio-probes")
  private val schedulerRef = new AtomicReference[Cancellable]()
  private val lastRun = new AtomicReference[Long](0L)
  private val lastReleases = new AtomicReference[Long](0L)

  def intervalOf(env: Env): Long =
    McpStudioConfig.current(env).raw.select("probes_interval_seconds").asOpt[Long].getOrElse(60L)

  def start(env: Env, ext: AiExtension): Unit = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    // a tick every 10 seconds, a round when the interval of the danger zone says so
    schedulerRef.set(env.otoroshiScheduler.scheduleAtFixedRate(30.seconds, 10.seconds) { () =>
      Try {
        val every = intervalOf(env)
        val leader = env.clusterConfig.mode.isOff || env.clusterConfig.mode.isLeader
        if (every > 0 && leader && McpStudioConfig.current(env).enabled && System.currentTimeMillis() - lastRun.get() >= every * 1000L) {
          lastRun.set(System.currentTimeMillis())
          runAll(env, ext)
        }
        // the seals of the audit trail, when they are on
        McpAuditSealing.tick(env)
        // the planned switches of versions and the retirement of the old ones, every 30 seconds
        if (leader && McpStudioConfig.current(env).enabled && System.currentTimeMillis() - lastReleases.get() >= 30000L) {
          lastReleases.set(System.currentTimeMillis())
          ext.mcpStudioApi.runDue().recover { case err => logger.error("error while running the planned operations of the publications of mcp studio", err) }
        }
      }.recover { case err => logger.error("error while probing the sources of mcp studio", err) }
      ()
    })
  }

  def stop(): Unit = Option(schedulerRef.get()).foreach(_.cancel())

  private def isStudioSource(c: McpConnector): Boolean =
    c.metadata.get("mcp_studio").contains("true") && c.metadata.get("mcp_studio_kind").contains("source")

  def runAll(env: Env, ext: AiExtension): Future[Unit] = {
    given ExecutionContext = env.otoroshiExecutionContext
    given Env = env
    ext.datastores.mcpConnectorsDatastore.findAllAndFillSecrets().flatMap { connectors =>
      probeSeq(connectors.filter(c => c.enabled && isStudioSource(c)), env)
    }.map(_ => ())
  }

  /** the sources of one workspace, now, whatever the interval: what `check now` of the studio runs */
  def runWorkspace(wsId: String, env: Env, ext: AiExtension): Future[Seq[JsObject]] = {
    given ExecutionContext = env.otoroshiExecutionContext
    given Env = env
    ext.datastores.mcpConnectorsDatastore.findAllAndFillSecrets().flatMap { connectors =>
      probeSeq(connectors.filter(c => isStudioSource(c) && c.metadata.get("mcp_studio_workspace").contains(wsId)), env)
    }
  }

  private def probeSeq(sources: Seq[McpConnector], env: Env)(using ec: ExecutionContext): Future[Seq[JsObject]] =
    sources.foldLeft(Future.successful(Seq.empty[JsObject])) { (acc, source) =>
      acc.flatMap(results => probe(source, env).map(results :+ _))
    }

  // a copy of the source that audits nothing, a client of its own, and 10 seconds at most
  private def probeCopy(source: McpConnector): McpConnector = {
    val timeout = source.transport.options.select("timeout").asOpt[Long].map(_.min(10000L)).getOrElse(10000L)
    source.copy(
      id = s"mcp-studio-probe-${source.id}",
      auditEvents = false,
      transport = source.transport.copy(options = source.transport.options ++ Json.obj("timeout" -> timeout)),
    )
  }

  def probe(source: McpConnector, env: Env)(using ec: ExecutionContext): Future[JsObject] = {
    given Env = env
    val copy = probeCopy(source)
    val start = System.currentTimeMillis()
    val toolsF: Future[Int] =
      if (copy.isRawHttpTransport) copy.rawHttpRpc("tools/list", Json.obj(), TypedMap.empty).map { result =>
        (result \ "tools").asOpt[Seq[JsValue]].map(_.size).getOrElse(throw new RuntimeException("no tools list in the answer"))
      }
      else if (copy.transport.kind == McpConnectorTransportKind.Openapi) copy.listTools(TypedMap.empty).map(_.size)
      else Future.failed(new RuntimeException(s"the ${copy.transport.kind.name} transport is not probed"))
    toolsF.map(count => (true, Some(count), None)).recover { case e: Throwable => (false, None, Some(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))) }.map {
      case (ok, tools, error) =>
        val result = Json.obj(
          "workspace" -> source.metadata.getOrElse("mcp_studio_workspace", ""),
          "target_kind" -> "source",
          "target_id" -> source.id,
          "target_name" -> source.name,
          "ok" -> ok,
          "latency_ms" -> (System.currentTimeMillis() - start),
          "tools" -> tools.map(JsNumber(_)).getOrElse(JsNull).as[JsValue],
          "error" -> error.map(JsString.apply).getOrElse(JsNull).as[JsValue],
        )
        // `route._loc` is where the analytics read the tenant of an event from
        AuditEvent.generic("McpStudioProbe")(result ++ Json.obj("route" -> source.location.jsonWithKey)).toAnalytics()
        result
    }
  }
}
