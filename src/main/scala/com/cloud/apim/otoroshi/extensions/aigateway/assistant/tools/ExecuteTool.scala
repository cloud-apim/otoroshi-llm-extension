package com.cloud.apim.otoroshi.extensions.aigateway.assistant.tools

import org.apache.pekko.http.scaladsl.model.Uri
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.assistant.AssistantConfiguration
import com.cloud.apim.otoroshi.extensions.aigateway.assistant.logic.{AdminClient, AdminCredentials, ExpressionLanguage}
import otoroshi.env.Env
import otoroshi.models.{ApiKey, TenantId}
import otoroshi.next.proxy.{BackOfficeRequest, ProxyEngine}
import otoroshi.script.RequestHandler
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.libs.typedmap.TypedMap
import play.api.mvc.request.{Cell, RemoteConnection, RequestAttrKey, RequestTarget}
import play.api.mvc.{Cookies, Headers, Request, Results}

import java.util.Locale
import scala.concurrent.{ExecutionContext, Future}

object ExecuteTool {

  private val readMethods: Set[String] = Set("GET", "HEAD", "OPTIONS")
  private val writeMethods: Set[String] = Set("POST", "PUT", "PATCH")
  private val deleteMethods: Set[String] = Set("DELETE")

  /** the method of a request as it is sent, or why it is not */
  def methodOf(request: JsObject, config: AssistantConfiguration): Either[String, String] = {
    val method = request.select("method").asOpt[String].map(_.trim.toUpperCase(Locale.ROOT)).filter(_.nonEmpty).getOrElse("GET")
    if (readMethods.contains(method)) Right(method)
    else if (writeMethods.contains(method)) Either.cond(config.allowApiWrite, method, "Write not allowed")
    else if (deleteMethods.contains(method)) Either.cond(config.allowApiDelete, method, "Delete not allowed")
    else Left(s"unsupported method '$method'")
  }
}

class ExecuteTool extends AssistantTool {

  override def definition: ToolDefinition = ToolDefinition(
    name = "execute",
    description =
      """Run a sequence of HTTP requests against the Otoroshi Admin API. Requests run **in order**, one after the other, against the admin API of this Otoroshi instance.
        |
        |Each entry in `requests` is an object with:
        |- `method` (required): HTTP method (`GET`, `POST`, `PUT`, `PATCH`, `DELETE`).
        |- `url` (required): **relative path** under the Otoroshi admin API (e.g. `/apis/proxy.otoroshi.io/v1/routes`). Absolute URLs and cross-origin paths are rejected.
        |- `headers` (optional): object of additional headers. `Authorization`, `Cookie`, `Host`, `Proxy-Authorization` are stripped.
        |- `body` (optional): JSON body for write methods.
        |- `name` (optional): label used as the key in the response. Defaults to `request_{idx}` (0-indexed).
        |
        |Returns a JSON object keyed by request name, each value `{ status, headers, body }`. If a request fails before reaching the server (refused URL, network error, unresolved reference), its entry is `{ error: "..." }`. Non-2xx responses are still returned (they are not failures), so the model can inspect them.
        |
        |### Inter-request references (expression language)
        |Inside any string field of a later request (`url`, header values, any string in `body`), use `${<name>.<path>}` to inject a value extracted from a previous request's result. The referenced request must have already executed (the engine runs in order).
        |- `<name>` is the previous request's `name` (or `request_<idx>`).
        |- `<path>` walks into the result object, which has shape `{ status, headers, body }`. Use dotted keys and `[idx]` for array indices.
        |- Examples: `${list.body[0].id}`, `${create.status}`, `${list.headers.x-ratelimit-remaining}`.
        |- A whole-string placeholder preserves the value's type (a number stays a number); a partial placeholder (e.g. `"/routes/${create.body.id}"`) splices a stringified form.
        |- An unresolved reference fails the request with `{ error: "${...}: ..." }` and execution continues with the next entry.
        |
        |Use the `search` tool first to discover endpoints (operationIds + paths + body schemas).
        |
        |Example:
        |```
        |{
        |  "requests": [
        |    { "name": "list", "method": "GET", "url": "/apis/proxy.otoroshi.io/v1/routes" },
        |    { "name": "create", "method": "POST", "url": "/apis/proxy.otoroshi.io/v1/routes",
        |      "body": { "name": "my-route", "enabled": true, "frontend": { "domains": ["api.example.com"] } } }
        |  ]
        |}
        |```
        |""".stripMargin,
    parameters = Json.obj(
      "type" -> "object",
      "properties" -> Json.obj(
        "requests" -> Json.obj(
          "type" -> "array",
          "description" -> "Ordered list of admin API requests to run sequentially.",
          "items" -> Json.obj(
            "type" -> "object",
            "properties" -> Json.obj(
              "name" -> Json.obj("type" -> "string", "description" -> "Optional label used as the key in the response object."),
              "method" -> Json.obj("type" -> "string", "description" -> "HTTP method (GET, POST, PUT, PATCH, DELETE)."),
              "url" -> Json.obj("type" -> "string", "description" -> "Relative path under the Otoroshi admin API origin."),
              "headers" -> Json.obj("type" -> "object", "description" -> "Optional additional request headers (string→string)."),
              "body" -> Json.obj("description" -> "Optional JSON body."),
            ),
            "required" -> Json.arr("method", "url"),
          ),
        ),
      ),
      "required" -> Json.arr("requests"),
    ),
  )

  override def call(arguments: JsValue, ctx: ToolCallContext)(using ec: ExecutionContext): Future[String] = {
    if (!ctx.config.allowApiUsage) {
      Future.successful("Error: Admin API usage is disabled. You have to enabled it in danger zone")
    } else {
      val requests = arguments.select("requests").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
      if (requests.isEmpty) return Future.successful("Error: missing or empty 'requests' array.")

      AdminCredentials.fetch(ctx) match {
        case Left(err) => Future.successful(s"Error: $err")
        case Right(creds) =>
          given env: Env = ctx.env
          runSequentially(creds, ctx, requests, 0, Vector.empty)
            .map(entries => JsObject(entries))
            .map(json => AssistantTool.truncate(Json.prettyPrint(json)))
      }
    }
  }

  private def runSequentially(
    creds: AdminCredentials,
    ctx: ToolCallContext,
    requests: Seq[JsObject],
    idx: Int,
    acc: Vector[(String, JsValue)],
  )(using ec: ExecutionContext, env: otoroshi.env.Env): Future[Vector[(String, JsValue)]] = {
    if (idx >= requests.size) Future.successful(acc)
    else {
      val rawReq = requests(idx)
      val name = rawReq.select("name").asOpt[String].map(_.trim).filter(_.nonEmpty).getOrElse(s"request_$idx")
      runSingle(creds, ctx, rawReq, acc.toMap)
        .recover { case t: Throwable => Json.obj("error" -> s"unexpected error: ${t.getMessage}") }
        .flatMap(entry => runSequentially(creds, ctx, requests, idx + 1, acc :+ (name -> entry)))
    }
  }

  private def runSingle(creds: AdminCredentials, ctx: ToolCallContext, rawReq: JsObject, refCtx: Map[String, JsValue])(using ec: ExecutionContext, env: otoroshi.env.Env): Future[JsValue] = {
    ExpressionLanguage.expandValue(rawReq, refCtx) match {
      case Left(err) => Future.successful(Json.obj("error" -> s"unresolved expression: $err"))
      case Right(expanded) =>
        val req = expanded.asOpt[JsObject].getOrElse(Json.obj())
        val url = req.select("url").asOpt[String].map(_.trim).getOrElse("")
        ExecuteTool.methodOf(req, ctx.config) match {
          case Left(err) => Future.successful(Json.obj("error" -> err))
          case Right(_) if url.isEmpty => Future.successful(Json.obj("error" -> "missing 'url'"))
          case Right(method) =>
            val headers = req.select("headers").asOpt[JsObject].map(_.value.toMap.flatMap {
              case (k, JsString(v)) => Some(k -> v)
              case (k, v) if v != JsNull => Some(k -> v.toString)
              case _ => None
            }).getOrElse(Map.empty)
            val body = req.value.get("body").filter(_ != JsNull)
            val opts = AdminClient.CallOptions(
              pathParams = Map.empty,
              query = Map.empty,
              body = body,
              headers = headers,
            )
            ctx.ext.logger.debug(s"assistant call: ${method} ${url.takeWhile(c => c != '?' && c != '#')}")
            val host = env.adminApiExposedHost
            val call = new AssistantRequest(host, method, url, opts, creds.apikey, creds.tenant)
            // the way the backoffice calls the admin api for its own pages: the rights checked are the ones of the user
            val request = creds.user.map(user => new BackOfficeRequest(call, host, creds.apikey, user, env)).getOrElse(call)
            val engine = env.scriptManager.getAnyScript[RequestHandler](s"cp:${classOf[ProxyEngine].getName}").toOption.get
            engine.handle(request, _ => Results.InternalServerError("bad default routing").vfuture).flatMap { resp =>
              resp.body.dataStream.runFold(ByteString.empty)(_ ++ _)(using env.otoroshiMaterializer).map { bodyRaw =>
                val ctype = resp.header.headers.getIgnoreCase("content-type").getOrElse("text/plain")
                val body: JsValue = if (ctype.startsWith("application/json")) bodyRaw.utf8String.parseJson else bodyRaw.utf8String.json
                Json.obj(
                  "status" -> resp.header.status,
                  "headers" -> JsObject(resp.header.headers.collect { case (k, v) if !AdminClient.sensitiveResponseHeaders.contains(k.toLowerCase) => k -> JsString(v) }),
                  "body" -> body,
                )
              }
            }
        }
    }
  }

}

class AssistantRequest(_host: String, m: String, _url: String, opts: AdminClient.CallOptions, apikey: ApiKey, tenant: TenantId) extends Request[Source[ByteString, ?]] {


  val bodyBs  = opts.body.map(_.stringify.byteString)
  val bodyBsSize  = bodyBs.map(_.length).getOrElse(0L)
  val _cookies = Cookies(Seq.empty)

  lazy val attrs           = TypedMap.apply(
    RequestAttrKey.Id      -> 1L,
    RequestAttrKey.Cookies -> Cell(_cookies)
  )


  override def hasBody: Boolean = opts.body.isDefined

  override def body: Source[ByteString, ?] = opts.body.map(json => Source.single(json.stringify.byteString)).getOrElse(Source.empty[ByteString])

  override def connection: RemoteConnection = RemoteConnection("127.0.0.1", true, None)

  override def method: String = m

  override def target: RequestTarget = {
    val uri = Uri(_url)
    RequestTarget(_url, uri.path.toString(), uri.query().toMultiMap)
  }

  override def version: String = "HTTP/1.1"

  override def headers: Headers = if (hasBody) {
    Headers.apply(
      Seq(
        "Host" -> _host,
        "Accept" -> "application/json",
        "Content-Type" -> "application/json",
        "Content-Length" -> bodyBsSize.toString,
        "Otoroshi-Tenant" -> tenant.value,
        "Authorization" -> s"Bearer ${apikey.toBearer()}"
      )*
    )
  } else {
    Headers.apply(
      Seq(
        "Host" -> _host,
        "Accept" -> "application/json",
        "Otoroshi-Tenant" -> tenant.value,
        "Authorization" -> s"Bearer ${apikey.toBearer()}"
      )*
    )
  }
}
