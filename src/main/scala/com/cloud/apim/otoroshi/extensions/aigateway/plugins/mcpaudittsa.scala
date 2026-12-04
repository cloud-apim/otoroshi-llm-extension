package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins

import com.cloud.apim.otoroshi.extensions.aigateway.studio.{McpAuditCrypto, McpAuditKeyStore, McpAuditProof, McpAuditTimestampAuthority}
import org.apache.pekko.stream.Materializer
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.next.plugins.api.*
import otoroshi.next.proxy.NgProxyEngineError
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.mvc.Results

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

case class McpAuditTimestampAuthorityConfig(algorithm: String) extends NgPluginConfig {
  def json: JsValue = McpAuditTimestampAuthorityConfig.format.writes(this)
}

object McpAuditTimestampAuthorityConfig {
  val default = McpAuditTimestampAuthorityConfig(McpAuditCrypto.MlDsa87)
  val configFlow: Seq[String] = Seq("algorithm")
  def configSchema: Option[JsObject] = Some(Json.obj(
    "algorithm" -> Json.obj(
      "type" -> "select",
      "label" -> "Signature algorithm",
      "props" -> Json.obj("options" -> Json.arr(
        Json.obj("label" -> "ML-DSA-87 (lattices)", "value" -> McpAuditCrypto.MlDsa87),
        Json.obj("label" -> "SLH-DSA-SHA2-256s (hashes)", "value" -> McpAuditCrypto.SlhDsa256s),
      )),
    )
  ))
  val format = new Format[McpAuditTimestampAuthorityConfig] {
    override def writes(o: McpAuditTimestampAuthorityConfig): JsValue = Json.obj("algorithm" -> o.algorithm)
    override def reads(json: JsValue): JsResult[McpAuditTimestampAuthorityConfig] = Try {
      McpAuditTimestampAuthorityConfig(json.select("algorithm").asOpt[String].filter(McpAuditCrypto.PostQuantum.contains).getOrElse(McpAuditCrypto.MlDsa87))
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
  }
}

/**
 * A post-quantum RFC 3161 timestamp authority: the one MCP Studio runs in process, served by an Otoroshi of its own so
 * that it is a third party to the gateway it stamps for. A POST of a timestamp query (`application/timestamp-query`)
 * gets a timestamp reply signed with the algorithm of the plugin (ML-DSA-87 or SLH-DSA-SHA2-256s: two routes for both),
 * a GET gets its certificate, to trust it. Its keys are made the first time, kept by this Otoroshi.
 */
class McpAuditTimestampAuthority extends NgBackendCall {

  override def name: String = "Cloud APIM - MCP audit timestamp authority"
  override def description: Option[String] =
    "A post-quantum RFC 3161 timestamp authority (ML-DSA-87 or SLH-DSA-SHA2-256s) to stamp the anchors of the audit trail of MCP Studio from another Otoroshi. POST a timestamp query, GET its certificate.".some
  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - MCP"))
  override def steps: Seq[NgStep] = Seq(NgStep.CallBackend)
  override def useDelegates: Boolean = false
  override def defaultConfigObject: Option[NgPluginConfig] = Some(McpAuditTimestampAuthorityConfig.default)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = McpAuditTimestampAuthorityConfig.configFlow
  override def configSchema: Option[JsObject] = McpAuditTimestampAuthorityConfig.configSchema

  private def respond(result: play.api.mvc.Result): Future[Either[NgProxyEngineError, BackendCallResponse]] =
    Right(BackendCallResponse(NgPluginHttpResponse.fromResult(result), None)).vfuture

  override def callBackend(ctx: NgbBackendCallContext, delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val config = ctx.cachedConfig(internalName)(McpAuditTimestampAuthorityConfig.format).getOrElse(McpAuditTimestampAuthorityConfig.default)
    McpAuditKeyStore.ensure(env, McpAuditKeyStore.Tsa, config.algorithm).flatMap { key =>
      ctx.request.method.toUpperCase match {
        case "GET" =>
          respond(Results.Ok(key.certificate.map(McpAuditProof.pemOf).getOrElse("")).as("application/x-pem-file"))
        case "POST" =>
          ctx.request.body.runFold(ByteString.empty)(_ ++ _).flatMap { body =>
            if (body.isEmpty) respond(Results.BadRequest("a timestamp query (application/timestamp-query) is expected"))
            else Future(McpAuditTimestampAuthority.reply(key, body.toArray)).flatMap { reply =>
              respond(Results.Ok(ByteString(reply)).as("application/timestamp-reply"))
            }.recoverWith { case e: Throwable => respond(Results.BadRequest(s"not a valid timestamp query: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}")) }
          }
        case _ => respond(Results.MethodNotAllowed("POST a timestamp query, GET the certificate"))
      }
    }
  }
}
