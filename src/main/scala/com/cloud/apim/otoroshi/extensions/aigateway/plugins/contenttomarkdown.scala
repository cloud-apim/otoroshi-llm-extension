package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins

import org.apache.pekko.stream.Materializer
import com.cloud.apim.otoroshi.extensions.aigateway.{DocumentConverter, KreuzbergHelper}
import otoroshi.env.Env
import otoroshi.next.plugins.api.*
import otoroshi.next.proxy.NgProxyEngineError
import otoroshi.utils.RegexPool
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import play.api.mvc.Results

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/**
 * @param allowUrls whether the callers can give the url of a document
 * @param allowedHosts the hosts of these urls that can be on any address (`*` accepted), the others are public
 * @param allowedHeaders the headers the callers can add to the request for their document (`*` accepted)
 */
case class ContentToMarkdownConfig(
  maxBodySize: Long = 10L * 1024L * 1024L,
  allowUrls: Boolean = true,
  allowedHosts: Seq[String] = Seq.empty,
  allowedHeaders: Seq[String] = Seq("Accept", "Accept-Language", "Authorization", "Cookie", "User-Agent", "X-Api-Key"),
) extends NgPluginConfig {
  def json: JsValue = ContentToMarkdownConfig.format.writes(this)
  def headersOf(headers: Map[String, String]): Map[String, String] =
    headers.filter { case (name, _) => allowedHeaders.exists(h => RegexPool(h.trim.toLowerCase).matches(name.toLowerCase)) }
}

object ContentToMarkdownConfig {
  val default: ContentToMarkdownConfig = ContentToMarkdownConfig()
  val configFlow: Seq[String] = Seq("maxBodySize", "allowUrls", "allowedHosts", "allowedHeaders")
  val configSchema: Option[JsObject] = Some(Json.obj(
    "maxBodySize" -> Json.obj(
      "type" -> "number",
      "label" -> "Max body size (bytes)",
      "props" -> Json.obj(
        "description" -> "Maximum size of the body to process, and of the document to fetch (default: 10MB)"
      )
    ),
    "allowUrls" -> Json.obj(
      "type" -> "bool",
      "label" -> "Allow urls",
      "props" -> Json.obj(
        "description" -> "The callers can give the url of a document. Otherwise they send the document itself"
      )
    ),
    "allowedHosts" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Allowed hosts",
      "props" -> Json.obj(
        "description" -> "The documents are fetched from public addresses. The hosts of this list (* accepted) can also be private"
      )
    ),
    "allowedHeaders" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Allowed headers",
      "props" -> Json.obj(
        "description" -> "The headers the callers can add to the request for their document (* accepted)"
      )
    )
  ))
  val format = new Format[ContentToMarkdownConfig] {
    override def writes(o: ContentToMarkdownConfig): JsValue = Json.obj(
      "maxBodySize" -> o.maxBodySize,
      "allowUrls" -> o.allowUrls,
      "allowedHosts" -> o.allowedHosts,
      "allowedHeaders" -> o.allowedHeaders,
    )
    override def reads(json: JsValue): JsResult[ContentToMarkdownConfig] = Try {
      ContentToMarkdownConfig(
        maxBodySize = (json \ "maxBodySize").asOpt[Long].getOrElse(default.maxBodySize),
        allowUrls = (json \ "allowUrls").asOpt[Boolean].getOrElse(default.allowUrls),
        allowedHosts = (json \ "allowedHosts").asOpt[Seq[String]].getOrElse(default.allowedHosts),
        allowedHeaders = (json \ "allowedHeaders").asOpt[Seq[String]].getOrElse(default.allowedHeaders),
      )
    } match {
      case scala.util.Success(c) => JsSuccess(c)
      case scala.util.Failure(e) => JsError(e.getMessage)
    }
  }
}

class ContentToMarkdownPlugin extends NgBackendCall {

  override def name: String = "Cloud APIM - Content to Markdown"
  override def description: Option[String] = "Converts document content (from URL or body) to markdown using Kreuzberg (requires JDK 25+)".some
  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))
  override def steps: Seq[NgStep] = Seq(NgStep.CallBackend)
  override def useDelegates: Boolean = false
  override def defaultConfigObject: Option[NgPluginConfig] = Some(ContentToMarkdownConfig.default)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = ContentToMarkdownConfig.configFlow
  override def configSchema: Option[JsObject] = ContentToMarkdownConfig.configSchema

  override def start(env: Env): Future[Unit] = {
    env.adminExtensions.extension[AiExtension].foreach { ext =>
      ext.logger.info("the 'Content to Markdown' plugin is available !")
    }
    ().vfuture
  }

  // what converts the documents, none when they cannot be converted in this environment
  protected def converter(using env: Env): Option[DocumentConverter] = KreuzbergHelper.converter

  private def error(status: Results.Status, message: String, headers: (String, String)*): Either[NgProxyEngineError, BackendCallResponse] =
    Left(NgProxyEngineError.NgResultProxyEngineError(status(Json.obj("error" -> message)).withHeaders(headers*)))

  // the markdown of a document and its content type
  private def converted(document: Future[(String, String)])(using ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    document.map { case (markdown, sourceType) =>
      Right(BackendCallResponse(NgPluginHttpResponse.fromResult(
        Results.Ok(markdown).as("text/markdown; charset=utf-8")
          .withHeaders("X-Source-Content-Type" -> sourceType)
      ), None))
    }.recover {
      case e: DocumentConverter.Refused => error(Results.BadRequest, e.getMessage)
      case e: DocumentConverter.TooLarge => error(Results.EntityTooLarge, e.getMessage)
      case e: DocumentConverter.Busy => error(Results.ServiceUnavailable, e.getMessage, "Retry-After" -> "5")
      case e: DocumentConverter.TooLong => error(Results.GatewayTimeout, e.getMessage)
      case e: Exception => error(Results.InternalServerError, s"conversion failed: ${e.getMessage}")
    }
  }

  override def callBackend(ctx: NgbBackendCallContext, delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[NgProxyEngineError, BackendCallResponse]] = converter match {
    case None => error(Results.InternalServerError, KreuzbergHelper.errorMsg).vfuture
    case Some(converter) =>
      val config = ctx.cachedConfig(internalName)(ContentToMarkdownConfig.format).getOrElse(ContentToMarkdownConfig.default)
      def fetched(url: String, headers: Map[String, String] = Map.empty): Future[Either[NgProxyEngineError, BackendCallResponse]] =
        if (!config.allowUrls) error(Results.BadRequest, "urls are not accepted here, send the document").vfuture
        else converted(converter.fromPublicUrl(url, config.headersOf(headers), config.allowedHosts, config.maxBodySize))
      ctx.request.queryParam("url") match {
        case Some(encodedUrl) => fetched(java.net.URLDecoder.decode(encodedUrl, "UTF-8"))
        case None if ctx.request.hasBody =>
          DocumentConverter.read(ctx.request.body, config.maxBodySize).map(_.some).recover { case _: DocumentConverter.TooLarge => None }.flatMap {
            case None => error(Results.EntityTooLarge, s"body exceeds max size of ${config.maxBodySize} bytes").vfuture
            case Some(bodyRaw) => Try(bodyRaw.utf8String.parseJson) match {
              case scala.util.Success(json) =>
                val bodyUrl = json.select("url").asOpt[String]
                val method = json.select("method").asOpt[String].getOrElse("GET").toUpperCase
                val headers = json.select("headers").asOpt[JsObject].map(_.fields.map { case (k, v) => k -> v.asOpt[String].getOrElse(v.toString()) }.toMap).getOrElse(Map.empty)
                val content = json.select("content").asOpt[String]
                val contentType = json.select("content_type").asOpt[String]

                (bodyUrl, content, contentType) match {
                  case (Some(_), _, _) if method != "GET" => error(Results.BadRequest, "a document is only fetched with GET").vfuture
                  case (Some(url), _, _) => fetched(url, headers)
                  case (_, Some(b64Content), Some(ct)) =>
                    val bytes = java.util.Base64.getDecoder.decode(b64Content)
                    converted(converter.fromBytes(bytes, ct).map(markdown => (markdown, ct)))
                  case _ => error(Results.BadRequest, "provide 'url' or 'content' + 'content_type' in JSON body").vfuture
                }
              case scala.util.Failure(_) =>
                // Body is not JSON, treat as raw document content
                val contentType = ctx.request.contentType.getOrElse("application/octet-stream").split(";").head.trim
                converted(converter.fromBytes(bodyRaw.toArray, contentType).map(markdown => (markdown, contentType)))
            }
          }
        case None => error(Results.BadRequest, "provide a 'url' query parameter or a request body").vfuture
      }
  }
}
