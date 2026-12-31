package com.cloud.apim.otoroshi.extensions.aigateway.providers

import org.apache.pekko.http.scaladsl.model.{ContentType, ContentTypes, HttpEntity, Multipart}
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.*
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.libs.ws.WSResponse
import play.api.libs.ws.WSBodyWritables.given

import scala.concurrent.*
import scala.concurrent.duration.*

// AlphaEdge AI - https://api-docs.alphaedge-ai.com
// AlphaEdge only exposes "file -> text" models:
//   - audio transcription (STT)  -> exposed as an AudioModel  (see AlphaEdgeAudioModelClient)
//   - OCR (image/pdf -> text)     -> exposed as a chat provider that requires a file content part
//                                    (see AlphaEdgeChatClient)
object AlphaEdgeApi {
  val baseUrl = "https://api-endpoints.alphaedge-ai.com"
  val defaultAudioModel = "alpha-audio-v1"
  val defaultOcrModel = "alpha-digit-max"
}

/**
 * The api only takes the bytes of a file: the gateway fetches the documents given by their url.
 *
 * @param allowedHosts the hosts of a private network it can fetch them from (`*` accepted in them)
 * @param maxSize the size of the largest one, in bytes
 */
case class AlphaEdgeDocuments(allowedHosts: Seq[String], maxSize: Long) {
  def fetch(url: String)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, DocumentConverter.Fetched]] = {
    def refused(reason: String) = Left(Json.obj("error" -> "bad_request", "error_details" -> s"unable to fetch the document: $reason"))
    DocumentConverter.fetchPublic(url, allowedHosts = allowedHosts, maxSize = maxSize).map {
      case document if document.status == 200 => Right(document)
      case document => refused(s"its server answered with the status ${document.status}")
    }.recover { case e: Throwable => refused(e.getMessage) }
  }
}

object AlphaEdgeDocuments {
  val defaultMaxSize: Long = 20L * 1024L * 1024L
  def fromJson(options: JsObject): AlphaEdgeDocuments = AlphaEdgeDocuments(
    allowedHosts = options.select("allowed_hosts").asOpt[Seq[String]].getOrElse(Seq.empty),
    maxSize = options.select("max_document_size").asOpt[Long].filter(_ > 0L).getOrElse(defaultMaxSize),
  )
}

class AlphaEdgeApi(baseUrl: String = AlphaEdgeApi.baseUrl, token: String, timeout: FiniteDuration = 3.minutes, env: Env, providerId: Option[String] = None) {

  def rawCall(method: String, path: String, body: Option[JsValue])(using ec: ExecutionContext): Future[WSResponse] = {
    val url = s"${baseUrl}${path}"
    ProviderHelpers.logCall("AlphaEdge", method, url, body)(using env)
    env.Ws
      .url(url)
      .withHttpHeaders(
        "X-API-Key" -> token,
        "Accept" -> "application/json",
      ).applyOnWithOpt(body) {
        case (builder, body) => builder
          .addHttpHeaders("Content-Type" -> "application/json")
          .withBody(body)
      }
      .withMethod(method)
      .withRequestTimeout(timeout)
      .execute().observeQuotas("AlphaEdge", url, token, providerId)(using ec, env)
  }

  def rawCallForm(method: String, path: String, body: Multipart)(using ec: ExecutionContext): Future[WSResponse] = {
    val url = s"${baseUrl}${path}"
    ProviderHelpers.logCall("AlphaEdge", method, url, None)(using env)
    val entity = body.toEntity
    env.Ws
      .url(url)
      .withHttpHeaders(
        "X-API-Key" -> token,
        "Accept" -> "application/json",
        "Content-Type" -> entity.contentType.toString()
      )
      .withBody(entity.dataBytes)
      .withMethod(method)
      .withRequestTimeout(timeout)
      .execute().observeQuotas("AlphaEdge", url, token, providerId)(using ec, env)
  }
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                     Audio transcription (STT)                                  ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class AlphaEdgeAudioModelClientSttOptions(raw: JsObject) {
  lazy val enabled: Boolean = raw.select("enabled").asOptBoolean.getOrElse(true)
  lazy val model: Option[String] = raw.select("model").asOptString
  lazy val enableDiarization: Option[Boolean] = raw.select("enable_diarization").asOptBoolean
  lazy val enablePostcorrect: Option[Boolean] = raw.select("enable_postcorrect").asOptBoolean
}

object AlphaEdgeAudioModelClientSttOptions {
  def fromJson(raw: JsObject): AlphaEdgeAudioModelClientSttOptions = AlphaEdgeAudioModelClientSttOptions(raw)
}

class AlphaEdgeAudioModelClient(val api: AlphaEdgeApi, val sttOptions: AlphaEdgeAudioModelClientSttOptions, id: String) extends AudioModelClient {

  override def supportsTts: Boolean = false
  override def supportsStt: Boolean = sttOptions.enabled
  override def supportsTranslation: Boolean = false

  override def listModels(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[AudioGenModel]]] = {
    api.rawCall("GET", "/models", None).map { resp =>
      if (resp.status == 200) {
        Right(resp.json.asOpt[Seq[JsObject]].getOrElse(Seq.empty)
          .filter(o => o.select("type").asOpt[String].contains("audio"))
          .map { o =>
            val slug = o.select("model_slug").asString
            AudioGenModel(slug, slug)
          }.toList)
      } else {
        Left(Json.obj("error" -> s"bad response code: ${resp.status}"))
      }
    }
  }

  override def listVoices(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[AudioGenVoice]]] = {
    List.empty.rightf
  }

  override def speechToText(opts: AudioModelClientSpeechToTextInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, AudioTranscriptionResponse]] = {
    val model = opts.model.orElse(sttOptions.model).getOrElse(AlphaEdgeApi.defaultAudioModel)
    val segment = UrlNames.segment("model", model) match {
      case Left(err) => return err.leftf
      case Right(value) => value
    }
    val diarization = rawBody.select("enable_diarization").asOptBoolean.orElse(sttOptions.enableDiarization)
    val postcorrect = rawBody.select("enable_postcorrect").asOptBoolean.orElse(sttOptions.enablePostcorrect)
    val parts = List(
      Multipart.FormData.BodyPart(
        "audio",
        HttpEntity(ContentType.parse(opts.fileContentType).toOption.getOrElse(ContentTypes.`application/octet-stream`), opts.fileLength, opts.file),
        Map("filename" -> opts.fileName.getOrElse("audio.wav"))
      )
    ).applyOnWithOpt(diarization) {
      case (list, diarization) => list :+ Multipart.FormData.BodyPart(
        "enable_diarization",
        HttpEntity(diarization.toString.byteString),
      )
    }.applyOnWithOpt(postcorrect) {
      case (list, postcorrect) => list :+ Multipart.FormData.BodyPart(
        "enable_postcorrect",
        HttpEntity(postcorrect.toString.byteString),
      )
    }
    val form = Multipart.FormData(parts*)
    api.rawCallForm("POST", s"/models/${segment}/transcript", form).map { response =>
      if (response.status == 200) {
        AudioTranscriptionResponse(response.json.select("text").asString, AudioTranscriptionResponseMetadata.empty).right
      } else {
        Left(Json.obj("error" -> "Bad response", "body" -> s"Failed with status ${response.status}: ${response.body}"))
      }
    }
  }
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                              OCR (chat)                                        ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class AlphaEdgeChatClientOptions(raw: JsObject) {
  lazy val model: String = raw.select("model").asOpt[String].getOrElse(AlphaEdgeApi.defaultOcrModel)
  lazy val pdfPassword: Option[String] = raw.select("pdf_password").asOptString
  lazy val documents: AlphaEdgeDocuments = AlphaEdgeDocuments.fromJson(raw)
  lazy val allowConfigOverride: Boolean = raw.select("allow_config_override").asOptBoolean.getOrElse(true)
}

object AlphaEdgeChatClientOptions {
  def fromJson(json: JsValue): AlphaEdgeChatClientOptions = AlphaEdgeChatClientOptions(json.asObject)
}

class AlphaEdgeChatClient(api: AlphaEdgeApi, options: AlphaEdgeChatClientOptions, id: String) extends ChatClient {

  override def supportsStreaming: Boolean = false
  override def supportsTools: Boolean = false
  override def supportsCompletion: Boolean = false

  override def computeModel(payload: JsValue): Option[String] = payload.select("model").asOpt[String].orElse(options.model.some)

  override def listModels(raw: Boolean, attrs: TypedMap)(using ec: ExecutionContext): Future[Either[JsValue, List[String]]] = {
    api.rawCall("GET", "/models", None).map { resp =>
      if (resp.status == 200) {
        Right(resp.json.asOpt[Seq[JsObject]].getOrElse(Seq.empty)
          .filter(o => o.select("type").asOpt[String].contains("ocr"))
          .map(o => o.select("model_slug").asString).toList)
      } else {
        Left(Json.obj("error" -> s"bad response code: ${resp.status}"))
      }
    }
  }

  private def fileExtension(mediaType: String): String =
    mediaType.split("/").lastOption.map(_.split(";").head.trim).filter(_.nonEmpty).getOrElse("bin")

  // OCR needs a single image/pdf file. We extract it from the first image or pdf content part of the prompt.
  private def resolveOcrFile(prompt: ChatPrompt)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, (ByteString, String, String)]] = {
    val missing = Left(Json.obj("error" -> "bad_request", "error_details" -> "a file content part (image or pdf) is required for OCR"))
    val parts = prompt.messages.flatMap(_.contentParts)
    parts.collectFirst {
      case img: ChatMessageContent.ImageContent => (img.data, img.url, img.mediaType, s"image.${fileExtension(img.mediaType)}")
      case pdf: ChatMessageContent.PdfFileContent => (pdf.data, pdf.url, "application/pdf", pdf.filename.getOrElse("document.pdf"))
    } match {
      case None => missing.vfuture
      case Some((Some(bytes), _, ct, name)) => Right((bytes, ct, name)).vfuture
      case Some((None, Some(url), ct, name)) => options.documents.fetch(url).map(_.map(document => (document.bytes, ct, name)))
      case Some((None, None, _, _)) => missing.vfuture
    }
  }

  override def call(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    val obody = originalBody.asObject
    val finalModel = computeModel(originalBody).getOrElse(options.model)
    val segment = UrlNames.segment("model", finalModel) match {
      case Left(err) => return err.leftf
      case Right(value) => value
    }
    val pdfPassword = (if (options.allowConfigOverride) obody.select("pdf_password").asOptString else None).orElse(options.pdfPassword)
    val startTime = System.currentTimeMillis()
    resolveOcrFile(prompt).flatMap {
      case Left(err) => err.leftf
      case Right((bytes, contentType, filename)) => {
        val ct = ContentType.parse(contentType).toOption.getOrElse(ContentTypes.`application/octet-stream`)
        val parts = List(
          Multipart.FormData.BodyPart(
            "image",
            HttpEntity(ct, bytes),
            Map("filename" -> filename)
          )
        ).applyOnWithOpt(pdfPassword) {
          case (list, pwd) => list :+ Multipart.FormData.BodyPart("pdf_password", HttpEntity(pwd.byteString))
        }
        val form = Multipart.FormData(parts*)
        api.rawCallForm("POST", s"/models/${segment}/ocr", form).map { resp =>
          if (resp.status == 200) {
            val body = resp.json
            val text = body.select("text").asString
            val usage = ChatResponseMetadata.empty
            val duration: Long = System.currentTimeMillis() - startTime
            val slug = Json.obj(
              "provider_kind" -> "alphaedge",
              "provider" -> id,
              "duration" -> duration,
              "model" -> finalModel.json,
              "rate_limit" -> usage.rateLimit.json,
              "usage" -> usage.usage.json
            )
            attrs.update(ChatClient.ApiUsageKey -> usage)
            attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
              case Some(obj @ JsObject(_)) => {
                val arr = obj.select("ai").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                obj ++ Json.obj("ai" -> (arr ++ Seq(slug)))
              }
              case None => Json.obj("ai" -> Seq(slug))
            }
            val gen = ChatGeneration(ChatMessage.output("assistant", text, None, Json.obj("role" -> "assistant", "content" -> text)))
            Right(ChatResponse(Seq(gen), usage, body))
          } else {
            Left(Json.obj("error" -> "Bad response", "body" -> s"Failed with status ${resp.status}: ${resp.body}"))
          }
        }
      }
    }
  }
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                       OCR (OcrModel client)                                    ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class AlphaEdgeOcrModelClientOptions(raw: JsObject) {
  lazy val model: String = raw.select("model").asOpt[String].getOrElse(AlphaEdgeApi.defaultOcrModel)
  lazy val pdfPassword: Option[String] = raw.select("pdf_password").asOptString
  lazy val documents: AlphaEdgeDocuments = AlphaEdgeDocuments.fromJson(raw)
}

object AlphaEdgeOcrModelClientOptions {
  def fromJson(raw: JsObject): AlphaEdgeOcrModelClientOptions = AlphaEdgeOcrModelClientOptions(raw)
}

class AlphaEdgeOcrModelClient(val api: AlphaEdgeApi, val options: AlphaEdgeOcrModelClientOptions, id: String) extends OcrModelClient {

  override def listModels(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[OcrGenModel]]] = {
    api.rawCall("GET", "/models", None).map { resp =>
      if (resp.status == 200) {
        Right(resp.json.asOpt[Seq[JsObject]].getOrElse(Seq.empty)
          .filter(o => o.select("type").asOpt[String].contains("ocr"))
          .map { o =>
            val slug = o.select("model_slug").asString
            OcrGenModel(slug, slug)
          }.toList)
      } else {
        Left(Json.obj("error" -> s"bad response code: ${resp.status}"))
      }
    }
  }

  private def resolveBytes(opts: OcrModelClientInputOptions)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, (ByteString, String, String)]] = {
    val ct = opts.fileContentType.getOrElse("application/octet-stream")
    val name = opts.fileName.getOrElse(if (ct.startsWith("image/")) s"image.${ct.split("/").lastOption.getOrElse("png")}" else "document.pdf")
    opts.bytes match {
      case Some(b) => Right((b, ct, name)).vfuture
      case None => opts.url match {
        case Some(u) => options.documents.fetch(u).map(_.map(document => (document.bytes, opts.fileContentType.getOrElse(document.mimeType), name)))
        case None => Left(Json.obj("error" -> "bad_request", "error_details" -> "a document (image or pdf) is required")).vfuture
      }
    }
  }

  override def ocr(opts: OcrModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, OcrModelClientResponse]] = {
    val model = opts.model.getOrElse(options.model)
    val segment = UrlNames.segment("model", model) match {
      case Left(err) => return err.leftf
      case Right(value) => value
    }
    val pdfPassword = rawBody.select("pdf_password").asOptString.orElse(options.pdfPassword)
    resolveBytes(opts).flatMap {
      case Left(err) => err.leftf
      case Right((bytes, contentType, filename)) => {
        val ct = ContentType.parse(contentType).toOption.getOrElse(ContentTypes.`application/octet-stream`)
        val parts = List(
          Multipart.FormData.BodyPart("image", HttpEntity(ct, bytes), Map("filename" -> filename))
        ).applyOnWithOpt(pdfPassword) {
          case (list, pwd) => list :+ Multipart.FormData.BodyPart("pdf_password", HttpEntity(pwd.byteString))
        }
        val form = Multipart.FormData(parts*)
        api.rawCallForm("POST", s"/models/${segment}/ocr", form).map { resp =>
          if (resp.status == 200) {
            val text = resp.json.select("text").asString
            OcrModelClientResponse(model, text, Seq(OcrModelClientResultPage(0, text)), OcrModelClientResultUsage(1, None)).right
          } else {
            Left(Json.obj("error" -> "Bad response", "body" -> s"Failed with status ${resp.status}: ${resp.body}"))
          }
        }
      }
    }
  }
}
