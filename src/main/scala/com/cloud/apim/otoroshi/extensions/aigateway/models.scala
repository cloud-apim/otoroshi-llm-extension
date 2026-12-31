package com.cloud.apim.otoroshi.extensions.aigateway

import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{CostsOutput, ImpactsOutput, ModelConstraints, RequiredCosts}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiBudget, AiBudgetConsumptions}
import otoroshi.env.Env
import otoroshi.security.IdGenerator
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import play.api.libs.typedmap.TypedKey

import java.nio.ByteOrder
import java.util.Base64
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

object ChatOptions {
  // a whole number of the options of a provider. Some were saved as a text ("256"), it is the same limit
  def int(options: JsValue, name: String): Option[Int] =
    options.select(name).asOpt[Int].orElse(options.select(name).asOpt[String].flatMap(_.trim.toIntOption))
}

trait ChatOptions {
  //def temperature: Float
  //def topP: Float
  //def topK: Int
  def json: JsObject
  def jsonForCall: JsObject
  def allowConfigOverride: Boolean

  def optionsCleanup(options: JsObject): JsObject = {
    JsObject(options.value.filter {
      case (_, JsNull) => false
      case _ => true
    })
  }
}
sealed trait ChatMessageContentFlavor
object ChatMessageContentFlavor {
  case object Common extends ChatMessageContentFlavor
  case object OpenAi extends ChatMessageContentFlavor
  case object Anthropic extends ChatMessageContentFlavor
  case object Ollama extends ChatMessageContentFlavor
  // content parts of an `input` item of the OpenAI Responses API (`input_text`, `input_image`, ...)
  case object OpenAiResponses extends ChatMessageContentFlavor
}
sealed trait ChatMessageContent { self =>
  def isSimpleText: Boolean = false
  def json(flavor: ChatMessageContentFlavor): JsValue
  def transformContent(f: String => String): ChatMessageContent = {
    self
  }
}
object ChatMessageContent {

  private val logger = play.api.Logger("cloud-apim-llm-extension-chat-message-content")

  private val textMediaTypes = Set("application/json", "application/xml", "application/x-yaml", "application/yaml")

  // content parts can embed huge base64 payloads, never log them entirely
  private def truncated(json: JsObject): String = {
    val str = json.stringify
    if (str.length > 512) s"${str.take(512)} ..." else str
  }

  // media type guessed from a filename or an url, used when a file content part does not carry one
  private def mediaTypeFromFileName(name: String): Option[String] = {
    name.takeWhile(c => c != '?' && c != '#').toLowerCase.split('.').toSeq match {
      case parts if parts.size < 2 => None
      case parts => parts.last match {
        case "pdf" => "application/pdf".some
        case "txt" | "text" | "md" | "markdown" | "csv" | "json" | "xml" | "yaml" | "yml" | "html" | "htm" => "text/plain".some
        case _ => None
      }
    }
  }

  private def isTextMediaType(mediaType: String): Boolean = {
    mediaType.startsWith("text/") || textMediaTypes.contains(mediaType)
  }

  // decodes the `file_data` of an openai file content part: either a data-uri
  // ("data:application/pdf;base64,....") or a bare base64 payload. also returns the
  // media type when the data-uri carries one
  private def decodeFileData(fileData: String): (Option[String], Option[ByteString]) = {
    if (fileData.startsWith("data:")) {
      val base = fileData.substring("data:".length)
      val mediaType = base.split(";").head.split(",").head.some.filter(_.nonEmpty)
      if (base.contains("base64,")) {
        (mediaType, base.split("base64,").drop(1).mkString("base64,").byteString.decodeBase64.some)
      } else if (base.contains(",")) {
        (mediaType, base.substring(base.indexOf(",") + 1).byteString.some)
      } else {
        (mediaType, None)
      }
    } else {
      (None, fileData.byteString.decodeBase64.some)
    }
  }

  // builds the right file content part from the openai `file` / `input_file` shapes
  private def fileContentFromJson(json: JsObject, filename: Option[String], fileData: Option[String], fileUrl: Option[String], fileId: Option[String]): ChatMessageContent = {
    val (mediaTypeFromData, data) = fileData.map(decodeFileData).getOrElse((None, None))
    val mediaType = mediaTypeFromData
      .orElse(filename.flatMap(mediaTypeFromFileName))
      .orElse(fileUrl.flatMap(mediaTypeFromFileName))
    if (data.isEmpty && fileUrl.isEmpty) {
      logger.warn(s"file content part without usable 'file_data' or 'file_url'${fileId.map(id => s" (unsupported 'file_id': ${id})").getOrElse("")}, it will not be sent to the provider: ${truncated(json)}")
    }
    mediaType match {
      case Some(mt) if isTextMediaType(mt) => TextFileContent(fileUrl, data, None, None, None, filename)
      case _ => PdfFileContent(fileUrl, data, None, None, None, filename)
    }
  }

  // fails on {"type":"tool_use","id":"call_T9ZK1A03AhQNoAw6toPo4mNz","name":"Glob","input":{"pattern":"README*","path":"/Users/mathieuancelin/projects/wines-api"}}
  def fromJson(json: JsObject): ChatMessageContent = try {
    val url = json.at("source.url").asOptString
    lazy val dataBase64 = json.at("source.data").asOptString.map(_.byteString.decodeBase64)
    lazy val dataText = json.at("source.data").asOptString.map(_.byteString)
    val mediaType = json.at("source.media_type").asOptString.getOrElse("application/octet-stream")
    json.select("type").asOpt[String] match {
      case Some("text") => TextContent(json.select("text").asString)
      case Some("document") => {
        val title = json.select("title").asOptString
        val context = json.select("context").asOptString
        val citations = json.at("citations.enabled").asOptBoolean
        json.at("source.media_type").asOptString match {
          case Some("text/plain") => TextFileContent(url, dataText, title, context, citations)
          case Some("application/pdf") => PdfFileContent(url, dataBase64, title, context, citations)
          case _ => TextFileContent(url, dataText, title, context, citations)
        }
      }
      // openai chat/completions shape: {"type":"file","file":{"filename":"...","file_data":"data:application/pdf;base64,..."}}
      case Some("file") => fileContentFromJson(
        json = json,
        filename = json.at("file.filename").asOptString,
        fileData = json.at("file.file_data").asOptString,
        fileUrl = json.at("file.file_url").asOptString,
        fileId = json.at("file.file_id").asOptString,
      )
      // openai responses shape: {"type":"input_file","filename":"...","file_data":"data:application/pdf;base64,..."}
      case Some("input_file") => fileContentFromJson(
        json = json,
        filename = json.select("filename").asOptString,
        fileData = json.select("file_data").asOptString,
        fileUrl = json.select("file_url").asOptString,
        fileId = json.select("file_id").asOptString,
      )
      case Some("video") => VideoContent(mediaType, url, dataBase64)
      case Some("image") => ImageContent(mediaType, url, dataBase64)
      case Some("audio") =>  AudioContent(mediaType, url, dataBase64)
      case Some("image_url") => {
        val (openaiUrl, openaiData, openaiMediaType) = json.at("image_url.url").asOpt[String] match {
          case Some(str) if str.startsWith("https://") || str.startsWith("http://") => (Some(str), None, "image/jpeg")
          case Some(str) if str.startsWith("data:") && str.contains("base64,")=> {
            val base = str.replaceFirst("data:", "")
            val media = base.split(";")(0)
            val base64 = base.split("base64,")(1).byteString.decodeBase64
            (None, base64.some, media)
          }
          case other => throw new IllegalArgumentException(s"unsupported image_url.url: ${other}")
        }
        ImageContent(openaiMediaType, openaiUrl, openaiData)
      }
      case Some("input_audio") => {
        val data = json.at("input_audio.data").asString.byteString.decodeBase64
        val format = json.at("input_audio.format").asString match {
          case "wav" => "audio/x-wav"
          case "mp3" => "audio/mpeg3"
          case other => throw new IllegalArgumentException(s"unsupported input_audio.format: ${other}")
        }
        AudioContent(format, None, data.some)
      }
      case other => {
        val text = json.select("text").asOptString
        if (text.isEmpty) {
          logger.warn(s"unsupported content part of type '${other.getOrElse("none")}', it will be sent as an empty text part: ${truncated(json)}")
        }
        TextContent(text.getOrElse(""))
      }
    }
  } catch {
    case t: Throwable =>
      t.printStackTrace()
      TextContent(s"error: ${t.getMessage}")
  }

  case class TextContent(text: String) extends ChatMessageContent {
    override def isSimpleText: Boolean = true
    override def json(flavor: ChatMessageContentFlavor): JsValue = flavor match {
      case ChatMessageContentFlavor.OpenAiResponses => Json.obj("type" -> "input_text", "text" -> text)
      case _ => Json.obj("type" -> "text", "text" -> text)
    }
    override def transformContent(f: String => String): ChatMessageContent = {
      copy(text = f(text))
    }
  }
  case class TextFileContent(url: Option[String], data: Option[ByteString], title: Option[String], context: Option[String], citations: Option[Boolean], filename: Option[String] = None) extends ChatMessageContent {
    override def json(flavor: ChatMessageContentFlavor): JsValue = flavor match {
      case ChatMessageContentFlavor.OpenAiResponses => {
        Json.obj("type" -> "input_file", "filename" -> filename.getOrElse("document.txt").json)
          .applyOnWithOpt(data) {
            case (obj, data) => obj ++ Json.obj("file_data" -> s"data:text/plain;base64,${data.encodeBase64.utf8String}")
          }.applyOnWithOpt(url) {
            case (obj, url) => obj ++ Json.obj("file_url" -> url)
          }
      }
      case ChatMessageContentFlavor.OpenAi => {
        val name: String = filename.getOrElse("document.txt")
        val file: JsObject = Json.obj("filename" -> name)
          .applyOnWithOpt(data) {
            case (obj, data) => obj ++ Json.obj("file_data" -> s"data:text/plain;base64,${data.encodeBase64.utf8String}")
          }.applyOnWithOpt(url) {
            case (obj, url) => obj ++ Json.obj("file_url" -> url)
          }
        Json.obj("type" -> "file", "file" -> file)
      }
      case _ => Json.obj(
        "type" -> "document",
        "source" -> Json.obj(
          "type" -> "text",
          "media_type" -> "text/plain",
        ).applyOnWithOpt(url) {
          case (obj, url) => obj ++ Json.obj("url" -> url)
        }.applyOnWithOpt(data) {
          case (obj, data) => obj ++ Json.obj("data" -> data.utf8String)
        }
      ).applyOnWithOpt(title.orElse(filename)) {
        case (obj, title) => obj ++ Json.obj("title" -> title)
      }.applyOnWithOpt(context) {
        case (obj, context) => obj ++ Json.obj("context" -> context)
      }.applyOnWithOpt(citations) {
        case (obj, citations) => obj ++ Json.obj("citations" -> Json.obj("enabled" -> citations))
      }
    }
  }
  case class PdfFileContent(url: Option[String], data: Option[ByteString], title: Option[String], context: Option[String], citations: Option[Boolean], filename: Option[String] = None) extends ChatMessageContent {
    val kind: String = url match {
      case Some(_) => "url"
      case None => data match {
        case Some(_) => "base64"
        case None => "unknown"
      }
    }
    override def json(flavor: ChatMessageContentFlavor): JsValue = flavor match {
      case ChatMessageContentFlavor.OpenAiResponses => {
        Json.obj("type" -> "input_file", "filename" -> filename.getOrElse("document.pdf").json)
          .applyOnWithOpt(data) {
            case (obj, data) => obj ++ Json.obj("file_data" -> s"data:application/pdf;base64,${data.encodeBase64.utf8String}")
          }.applyOnWithOpt(url) {
            case (obj, url) => obj ++ Json.obj("file_url" -> url)
          }
      }
      case ChatMessageContentFlavor.OpenAi => {
        val name: String = filename.getOrElse("document.pdf")
        val file: JsObject = Json.obj("filename" -> name)
          .applyOnWithOpt(data) {
            case (obj, data) => obj ++ Json.obj("file_data" -> s"data:application/pdf;base64,${data.encodeBase64.utf8String}")
          }.applyOnWithOpt(url) {
            case (obj, url) => obj ++ Json.obj("file_url" -> url)
          }
        Json.obj("type" -> "file", "file" -> file)
      }
      case _ => Json.obj(
        "type" -> "document",
        "source" -> Json.obj(
          "type" -> kind,
          "media_type" -> "application/pdf",
        ).applyOnWithOpt(url) {
          case (obj, url) => obj ++ Json.obj("url" -> url)
        }.applyOnWithOpt(data) {
          case (obj, data) => obj ++ Json.obj("data" -> data.encodeBase64.utf8String)
        }
      ).applyOnWithOpt(title.orElse(filename)) {
        case (obj, title) => obj ++ Json.obj("title" -> title)
      }.applyOnWithOpt(context) {
        case (obj, context) => obj ++ Json.obj("context" -> context)
      }.applyOnWithOpt(citations) {
        case (obj, citations) => obj ++ Json.obj("citations" -> Json.obj("enabled" -> citations))
      }
    }
  }
  case class VideoContent(mediaType: String, url: Option[String], data: Option[ByteString]) extends ChatMessageContent {
    val kind: String = url match {
      case Some(_) => "url"
      case None => data match {
        case Some(_) => "base64"
        case None => "unknown"
      }
    }
    override def json(flavor: ChatMessageContentFlavor): JsValue = flavor match {
      case ChatMessageContentFlavor.OpenAiResponses => Json.obj(
        "type" -> "input_video",
        "input_video" -> Json.obj("format" -> mediaType)
          .applyOnWithOpt(data) { case (obj, data) => obj ++ Json.obj("data" -> data.encodeBase64.utf8String) }
          .applyOnWithOpt(url) { case (obj, url) => obj ++ Json.obj("url" -> url) }
      )
      case _ => Json.obj(
        "type" -> "video",
        "source" -> Json.obj(
          "type" -> kind,
          "media_type" -> mediaType,
        ).applyOnWithOpt(url) {
          case (obj, url) => obj ++ Json.obj("url" -> url)
        }.applyOnWithOpt(data) {
          case (obj, data) => obj ++ Json.obj("data" -> data.encodeBase64.utf8String)
        }
      )
    }
  }
  case class ImageContent(mediaType: String, url: Option[String], data: Option[ByteString]) extends ChatMessageContent {
    val kind: String = url match {
      case Some(_) => "url"
      case None => data match {
        case Some(_) => "base64"
        case None => "unknown"
      }
    }
    override def json(flavor: ChatMessageContentFlavor): JsValue = flavor match {
      case ChatMessageContentFlavor.OpenAiResponses => {
        val computedUrl = data match {
          case Some(data) => s"data:${mediaType};base64,${data.encodeBase64.utf8String}"
          case _ => url.getOrElse("")
        }
        Json.obj("type" -> "input_image", "image_url" -> computedUrl)
      }
      case ChatMessageContentFlavor.OpenAi => {
        val computedUrl = data match {
          case Some(data) => s"data:${mediaType};base64,${data.encodeBase64.utf8String}"
          case _ => url.get
        }
        Json.obj(
          "type" -> "image_url",
          "image_url" -> Json.obj(
            "url" -> computedUrl,
          )
        )
      }
      case _ => Json.obj(
        "type" -> "image",
        "source" -> Json.obj(
          "type" -> kind,
          "media_type" -> mediaType,
        ).applyOnWithOpt(url) {
          case (obj, url) => obj ++ Json.obj("url" -> url)
        }.applyOnWithOpt(data) {
          case (obj, data) => obj ++ Json.obj("data" -> data.encodeBase64.utf8String)
        }
      )
    }
  }
  case class AudioContent(mediaType: String, url: Option[String], data: Option[ByteString]) extends ChatMessageContent {
    val kind: String = url match {
      case Some(_) => "url"
      case None => data match {
        case Some(_) => "base64"
        case None => "unknown"
      }
    }
    override def json(flavor: ChatMessageContentFlavor): JsValue = flavor match {
      case ChatMessageContentFlavor.OpenAi | ChatMessageContentFlavor.OpenAiResponses => Json.obj(
        "type" -> "input_audio",
        "input_audio" -> Json.obj(
          "data" -> data.get.encodeBase64.utf8String,
          "format" -> mediaType,
        )
      )
      case _ => Json.obj(
        "type" -> "audio",
        "source" -> Json.obj(
          "type" -> kind,
          "media_type" -> mediaType,
        ).applyOnWithOpt(url) {
          case (obj, url) => obj ++ Json.obj("url" -> url)
        }.applyOnWithOpt(data) {
          case (obj, data) => obj ++ Json.obj("data" -> data.encodeBase64.utf8String)
        }
      )
    }
  }
}

trait ChatMessage {
  def role: String
  def wholeTextContent: String
  // def content: String
}

object ChatMessage {
  def inputJson(raw: JsObject): InputChatMessage = {
    val role = raw.select("role").asOpt[String].getOrElse("user")
    val content = raw.select("content").asOpt[String].getOrElse("")
    val prefix = raw.select("prefix").asOpt[Boolean]
    val name = raw.select("name").asOpt[String]
    InputChatMessage(role, Seq(ChatMessageContent.TextContent(content)), prefix, name, raw)
  }
  def input(role: String, content: String, prefix: Option[Boolean], raw: JsObject): InputChatMessage = {
    InputChatMessage(role, Seq(ChatMessageContent.TextContent(content)), prefix, None, raw)
  }
  def userStrInput(content: String, raw: JsObject = Json.obj()): InputChatMessage = {
    InputChatMessage("user", Seq(ChatMessageContent.TextContent(content)), None, None, raw)
  }
  def output(role: String, content: String, prefix: Option[Boolean], raw: JsObject): OutputChatMessage = {
    OutputChatMessage(role, content, prefix, raw)
  }
}

case class ChatPrompt(messages: Seq[InputChatMessage], options: Option[ChatOptions] = None) {
  def json: JsValue = JsArray(messages.map(_.json(ChatMessageContentFlavor.Common)))
  // `reasoning`: how the api of the provider takes back the reasoning of the assistant messages
  def jsonWithFlavor(flavor: ChatMessageContentFlavor, reasoning: ReasoningInput = ReasoningInput.Skip): JsValue = JsArray(messages.map(_.json(flavor, reasoning)))
}
object InputChatMessage {
  def fromJson(json: JsValue): InputChatMessage = format.reads(json).get
  def fromJsonSafe(json: JsValue): Option[InputChatMessage] = format.reads(json).asOpt
  val format = new Format[InputChatMessage] {
    override def reads(json: JsValue): JsResult[InputChatMessage] = Try {
      val content: Seq[ChatMessageContent] = json.select("content").asOptString match {
        case Some(text) => Seq(ChatMessageContent.TextContent(text))
        // `thinking` blocks are the reasoning of the message, not its content (see `reasoning`)
        case None => json.select("content").asOpt[Seq[JsObject]].getOrElse(Seq.empty).filterNot(Reasoning.isReasoningBlock).map { obj =>
          ChatMessageContent.fromJson(obj)
        }
      }
      InputChatMessage(
        role = json.select("role").asString,
        contentParts = content,
        prefix = json.select("prefix").asOptBoolean,
        name = json.select("name").asOptString,
        raw = json.asObject,
      )
    } match {
      case Failure(e) =>
        e.printStackTrace()
        JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }

    override def writes(o: InputChatMessage): JsValue = o.json(ChatMessageContentFlavor.Common)
  }
}
case class InputChatMessage(role: String, contentParts: Seq[ChatMessageContent], prefix: Option[Boolean], name: Option[String], raw: JsObject) extends ChatMessage {

  def isUser: Boolean = role == "user"
  def isAssistant: Boolean = role == "assistant"
  def isSystem: Boolean = role == "system"

  val tool_call_id = raw.select("tool_call_id").asOpt[String]
  val tool_calls = raw.select("tool_calls").asOpt[Seq[JsObject]]
  val hasContent = contentParts.nonEmpty

  /** the reasoning of an assistant message, as `reasoning_details`, whatever shape the caller sent it in */
  lazy val reasoning: Seq[JsObject] = if (isAssistant) Reasoning.of(raw) else Seq.empty
  lazy val hasReasoning: Boolean = reasoning.nonEmpty

  def json(flavor: ChatMessageContentFlavor): JsValue = json(flavor, ReasoningInput.Skip)

  def json(flavor: ChatMessageContentFlavor, reasoningInput: ReasoningInput): JsValue = {
    // Anthropic takes the reasoning back as the first blocks of the content, and only the blocks it signed. Mistral
    // as `thinking` chunks of the content
    val thinkingBlocks: Seq[JsObject] = reasoningInput match {
      case ReasoningInput.AnthropicBlocks => Reasoning.toAnthropicBlocks(reasoning, forAnthropicApi = true)
      case ReasoningInput.MistralChunks => Reasoning.toMistralChunks(reasoning)
      case _ => Seq.empty
    }
    Json.obj(
      "role" -> role,
    ).applyOnIf(hasContent && isSingleTextContent && thinkingBlocks.isEmpty) { obj =>
      val text: String = singleTextContentUnsafe
      obj ++ Json.obj("content" -> text)
    }.applyOnIf(hasContent && !isSingleTextContent && thinkingBlocks.isEmpty) { obj =>
      val arr: JsArray = JsArray(contentParts.map(_.json(flavor)))
      obj ++ Json.obj("content" -> arr)
    }.applyOnIf(thinkingBlocks.nonEmpty) { obj =>
      // an empty text block is refused next to them
      val blocks: Seq[JsValue] = contentParts.map(_.json(flavor)).filterNot(b => b.select("type").asOptString.contains("text") && b.select("text").asOptString.forall(_.isEmpty))
      obj ++ Json.obj("content" -> JsArray(thinkingBlocks ++ blocks))
    }.applyOn { obj =>
      if (isAssistant) Reasoning.write(obj, reasoning, reasoningInput) else obj
    }.applyOnWithOpt(prefix) {
      case (obj, prefix) => obj ++ Json.obj("prefix" -> prefix)
    }.applyOnWithOpt(name) {
      case (obj, name) => obj ++ Json.obj("name" -> name)
    }.applyOnWithOpt(tool_call_id) {
      case (obj, tool_call_id) => obj ++ Json.obj("tool_call_id" -> tool_call_id)
    }.applyOnWithOpt(tool_calls) {
      case (obj, tool_calls) => obj ++ Json.obj("tool_calls" -> tool_calls)
    }.applyOnIf(flavor == ChatMessageContentFlavor.Anthropic && isSystem) { _ =>
       Json.obj("type" -> "text", "text" -> wholeTextContent)
    }.applyOnIf(flavor == ChatMessageContentFlavor.Ollama && hasImage) { obj =>
      val aggContent = contentParts.collect {
        case ChatMessageContent.TextContent(text) => text
      }
      if (aggContent.isEmpty) {
        (obj - "content") ++ Json.obj("images" -> images)
      } else {
        (obj - "content") ++ Json.obj("images" -> images, "content" -> aggContent.mkString(". "))
      }
    }
  }

  def content: String = singleTextContentUnsafe
  def images: JsArray = JsArray(contentParts.collect {
    case i: ChatMessageContent.ImageContent => i
  }.map { img =>
    img.data.get.encodeBase64.utf8String.json
  })

  lazy val wholeTextContent: String = {
    contentParts.collect {
      case p: ChatMessageContent.TextContent => p.text
    }.mkString(". ")
  }

  /**
   * The message as a memory keeps it, and gives it back to the next calls: as it came, unless it says something else
   * now. A guardrail can have rewritten its texts, the gateway can have made it, or read it in another way than
   * `InputChatMessage.fromJson` does.
   */
  def persisted: JsObject = {
    val received = raw - "message"
    val same = received.value.contains("role") && InputChatMessage.fromJsonSafe(received).exists(m => m.role == role && m.contentParts == contentParts)
    if (same) received
    else (Reasoning.replaceIn(received, reasoning) - "content") ++ json(ChatMessageContentFlavor.Common).asObject
  }

  // a guardrail that rewrites the messages (PII redaction) rewrites their readable reasoning too. A signed reasoning
  // can not change without being refused by the provider: it is left out when its text would change
  def transformContent(f: String => String): InputChatMessage = {
    val transformed = copy(contentParts = contentParts.map(_.transformContent(f)))
    if (!hasReasoning) transformed else {
      val newReasoning = reasoning.flatMap { detail =>
        Reasoning.typeOf(detail) match {
          case Reasoning.Types.Encrypted => detail.some
          case typ =>
            val field = if (typ == Reasoning.Types.Summary) "summary" else "text"
            val text = detail.select(field).asOptString.getOrElse("")
            val newText = f(text)
            if (newText == text) detail.some
            else if (Reasoning.signatureOf(detail).isDefined) None
            else (detail ++ Json.obj(field -> newText)).some
        }
      }
      transformed.copy(raw = Reasoning.replaceIn(raw, newReasoning))
    }
  }

  def isSingleTextContent: Boolean = {
    val textParts = contentParts/*.collect {
      case t: ChatMessageContent.TextContent => t
    }*/
    if (textParts.size == 1) {
      textParts.head match {
        case ChatMessageContent.TextContent(_) => true
        case _ => false
      }
    } else {
      false
    }
  }

  def hasImage: Boolean = {
    contentParts.collect {
      case t: ChatMessageContent.ImageContent => t
    }.nonEmpty
  }

  def singleTextContentUnsafe: String = singleTextContent.getOrElse("no content")

  def singleTextContent: Option[String] = {
    if (isSingleTextContent) {
      contentParts.head match {
        case ChatMessageContent.TextContent(text) => text.some
        case _ => None
      }
    } else {
      None
    }
  }
}

object OutputChatMessage {
  val format = new Format[OutputChatMessage] {
    override def reads(json: JsValue): JsResult[OutputChatMessage] = Try {
      OutputChatMessage(
        role = json.select("role").asString,
        content = json.select("content").asString,
        prefix = json.select("prefix").asOptBoolean,
        raw = json.asOpt[JsObject].getOrElse(Json.obj())
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }

    override def writes(o: OutputChatMessage): JsValue = o.json
  }
}
case class OutputChatMessage(role: String, content: String, prefix: Option[Boolean], raw: JsObject) extends ChatMessage {

  override def wholeTextContent: String = content

  lazy val citations = raw.select("citations").asOpt[Seq[JsObject]]
    .orElse(raw.select("message").select("citations").asOpt[Seq[JsObject]])
    .orElse(raw.select("content").select("citations").asOpt[Seq[JsObject]])
  lazy val hasCitations = citations.isDefined

  /** the reasoning of the answer, as `reasoning_details`, read from the message the provider client built */
  lazy val reasoning: Seq[JsObject] = {
    val fromMessage = raw.select("message").asOpt[JsObject].map(Reasoning.of).getOrElse(Seq.empty)
    if (fromMessage.nonEmpty) fromMessage else Reasoning.of(raw)
  }
  lazy val hasReasoning: Boolean = reasoning.nonEmpty
  lazy val reasoningText: Option[String] = Reasoning.text(reasoning)

  lazy val annotations = raw.select("message").select("annotations").asOpt[Seq[JsObject]]
  lazy val annotationsOrEmpty = annotations.getOrElse(Seq.empty[JsObject])
  lazy val audio = raw.select("message").select("audio").asOpt[JsObject]
  lazy val tool_calls = raw.select("message").select("tool_calls").asOpt[Seq[JsObject]]
  lazy val has_tool_calls = tool_calls.isDefined
  lazy val images = raw.select("message").select("images").asOpt[Seq[JsObject]].map(_.map(o => ChatMessageContent.fromJson(o)))

  /// Anthropic responses
  lazy val is_server_tool_use = raw.select("type").asOpt[String].contains("server_tool_use")
  lazy val is_web_search_tool_result = raw.select("type").asOpt[String].contains("web_search_tool_result")
  /// Anthropic responses

  def json: JsValue = {
    if (is_server_tool_use || is_web_search_tool_result) {
      return raw
    }
    Json.obj(
      "role" -> role,
      "content" -> content,
    ).applyOnWithOpt(prefix) {
      case (obj, prefix) => obj ++ Json.obj("prefix" -> prefix)
    }.applyOnWithOpt(citations) {
      case (obj, citations) => obj ++ Json.obj("citations" -> citations)
    }.applyOnIf(hasReasoning) { obj =>
      // the format of OpenRouter: the readable text in `reasoning`, everything needed to send it back in
      // `reasoning_details`. `reasoning_content` is what the gateway streamed until then, and what many clients read
      obj ++ Json.obj("reasoning_details" -> JsArray(reasoning))
        .applyOnWithOpt(reasoningText) { case (o, text) => o ++ Json.obj("reasoning" -> text, "reasoning_content" -> text) }
    }.applyOnWithOpt(annotations) {
      case (obj, annotations) => obj ++ Json.obj("annotations" -> annotations)
    }.applyOnWithOpt(audio) {
      case (obj, audio) => obj ++ Json.obj("audio" -> audio)
    }.applyOnWithOpt(tool_calls) {
      case (obj, tool_calls) => obj ++ Json.obj("tool_calls" -> tool_calls)
    }.applyOnWithOpt(images) {
      case (obj, images) => obj ++ Json.obj("images" -> images.map(_.json(ChatMessageContentFlavor.OpenAi)))
    }
  }

  def toInput(): InputChatMessage = InputChatMessage(role, Seq(ChatMessageContent.TextContent(content)), prefix, None, json.asObject)

  def transformContent(f: String => String): OutputChatMessage = {
    copy(content = f(content))
  }
}
/**
 * Why an answer ended. A provider says it for each generation (the choice of an OpenAI compatible api, kept as the
 * raw of its message, or the answer of Ollama) or once for the whole answer (Anthropic, a native `/responses` api,
 * Cohere), each in its own words: inside the gateway it is the word of OpenAI (`stop`, `length`, `tool_calls`,
 * `content_filter`), and each format a caller reads gets its own word for it. A message that calls tools ends on
 * them when the provider says it stopped, or says nothing: a server may call that `stop`. A cut answer stays cut,
 * tool calls or not, its arguments are likely incomplete.
 */
object FinishReasons {

  /** Every provider says it its own way: `end_turn`, `MAX_TOKENS`, `done`… one vocabulary, openai's. */
  def normalize(reason: String): String = reason.trim.toLowerCase match {
    case "end_turn" | "stop_sequence" | "complete" | "completed" | "eos"     => "stop"
    case "max_tokens" | "max_output_tokens" | "model_length" | "incomplete" => "length"
    case "tool_use" | "tool_call" | "function_call"                         => "tool_calls"
    case "safety" | "refusal" | "recitation"                                => "content_filter"
    case other                                                              => other
  }

  private def first(values: Option[String]*): Option[String] = values.flatten.map(_.trim).find(_.nonEmpty)

  /** what a generation says of its own end, in the words of the provider */
  def ofGeneration(raw: JsValue): Option[String] = first(
    raw.select("finish_reason").asOptString,
    raw.select("done_reason").asOptString,
  )

  /** what an answer says of the end of its generation at `index`, or of its own end, in the words of the provider */
  def ofResponse(raw: JsValue, index: Int): Option[String] = first(
    raw.select("choices").asOpt[Seq[JsValue]].flatMap(_.lift(index)).flatMap(_.select("finish_reason").asOptString),
    raw.select("stop_reason").asOptString,
    raw.select("done_reason").asOptString,
    raw.select("finish_reason").asOptString,
    raw.select("incomplete_details").select("reason").asOptString,
    raw.select("status").asOptString.filter(s => s == "completed" || s == "incomplete"),
  )

  /** the reason in the words of OpenAI, when the provider gave one or the message calls tools */
  def of(reason: Option[String], hasToolCalls: Boolean): Option[String] = {
    val normalized = reason.map(_.trim).filter(_.nonEmpty).map(normalize)
    if (hasToolCalls && normalized.forall(_ == "stop")) Some("tool_calls") else normalized
  }

  /** the `finish_reason` of `/chat/completions` and `/completions` */
  def openai(reason: Option[String], hasToolCalls: Boolean): String = of(reason, hasToolCalls).getOrElse("stop")

  /** the `stop_reason` of the messages api of Anthropic */
  def anthropic(reason: Option[String], hasToolCalls: Boolean): String = (reason.map(_.trim.toLowerCase), of(reason, hasToolCalls)) match {
    case (_, Some("tool_calls")) if hasToolCalls      => "tool_use"
    case (_, Some("length"))                          => "max_tokens"
    case (_, Some("content_filter"))                  => "refusal"
    case (Some(r @ ("stop_sequence" | "pause_turn")), _) => r
    case _                                            => "end_turn"
  }

  /** why a `/responses` answer is incomplete, when it is: it was cut (`max_output_tokens`) or filtered (`content_filter`) */
  def incomplete(reason: Option[String]): Option[String] = reason.map(_.trim).filter(_.nonEmpty).map(normalize).collect {
    case "length"         => "max_output_tokens"
    case "content_filter" => "content_filter"
  }

  /** the reason meaning something other than `stop` when several say different things, the last one otherwise */
  def meaningful(reasons: Seq[String]): Option[String] = {
    val normalized = reasons.map(_.trim).filter(_.nonEmpty)
    normalized.filterNot(r => normalize(r) == "stop").lastOption.orElse(normalized.lastOption)
  }
}

object ChatGeneration {
  val empty: ChatGeneration = ChatGeneration(OutputChatMessage("assistant", "", None, Json.obj("role" -> "assistant", "content" -> "")))
}

case class ChatGeneration(message: OutputChatMessage) {
  def json: JsValue = Json.obj(
    "message" -> message.json
  )
  // `reason` is what the provider said of the end of this generation, in its own words
  def openaiJson(idx: Int, reason: Option[String] = FinishReasons.ofGeneration(message.raw)): JsValue = {
    Json.obj(
      "index" -> idx,
      "message" -> message.json,
      "logprobs" -> JsNull,
      "finish_reason" -> FinishReasons.openai(reason, message.has_tool_calls),
    )
  }
  def openaiCompletionJson(idx: Int, reason: Option[String] = FinishReasons.ofGeneration(message.raw)): JsValue = {
    Json.obj(
      "index" -> idx,
      "text" -> message.content,
      "logprobs" -> JsNull,
      "finish_reason" -> FinishReasons.openai(reason, message.has_tool_calls),
    )
  }
}

object ChatResponse {
  val empty = ChatResponse(Seq.empty, ChatResponseMetadata.empty, Json.obj())
}

case class ChatResponse(
  generations: Seq[ChatGeneration],
  metadata: ChatResponseMetadata,
  raw: JsValue,
) {
  def headGeneration: ChatGeneration = generations.headOption.getOrElse(ChatGeneration.empty)
  /** what the provider said of the end of the generation at `index`, in its own words: in the generation, or in the answer */
  def finishReasonOf(index: Int): Option[String] =
    generations.lift(index).flatMap(g => FinishReasons.ofGeneration(g.message.raw)).orElse(FinishReasons.ofResponse(raw, index))
  /** what the provider said of the end of the answer, for the formats that have one reason for all the generations */
  lazy val finishReason: Option[String] =
    if (generations.isEmpty) FinishReasons.ofResponse(raw, 0) else FinishReasons.meaningful(generations.indices.flatMap(finishReasonOf))
  lazy val hasToolCalls: Boolean = generations.exists(_.message.has_tool_calls)
  def json(env: Env): JsValue = Json.obj(
    "generations" -> JsArray(generations.map(_.json)),
    "metadata" -> metadata.json(env),
  )
  def openaiJson(model: String, env: Env): JsValue = {
    val finalModel = raw.select("model").asOpt[String].getOrElse(model)
    Json.obj(
      "id" -> s"chatcmpl-${IdGenerator.token(32)}",
      "object" -> "chat.completion",
      "created" -> (System.currentTimeMillis() / 1000).toLong,
      "model" -> finalModel,
      "system_fingerprint" -> s"fp-${IdGenerator.token(32)}",
      "choices" -> JsArray(generations.zipWithIndex.map(t => t._1.openaiJson(t._2, finishReasonOf(t._2)))),
      "usage" -> metadata.usage.openaiJson,
    ).applyOnWithOpt(metadata.impacts) {
      case (o, impacts) => o ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
    }.applyOnWithOpt(metadata.costs) {
      case (o, costs) => o ++ Json.obj("costs" -> costs.json)
    }.applyOnWithOpt(metadata.budget) {
      case (o, budget) => o ++ Json.obj("budget" -> budget._1.jsonWithRemaining(budget._2))
    }
  }
  def openaiCompletionJson(model: String, echo: Boolean, prompt: String, env: Env): JsValue = {
    val finalModel = raw.select("model").asOpt[String].getOrElse(model)
    Json.obj(
      "id" -> s"cmpl-${IdGenerator.token(32)}",
      "object" -> "text_completion",
      "created" -> (System.currentTimeMillis() / 1000).toLong,
      "model" -> finalModel,
      "system_fingerprint" -> s"fp_${IdGenerator.token(32)}",
      "choices" -> JsArray(generations.zipWithIndex.map(t => t._1.openaiCompletionJson(t._2, finishReasonOf(t._2)))),
      "usage" -> metadata.usage.openaiJson,
    ).applyOnWithOpt(metadata.impacts) {
      case (o, impacts) => o ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
    }.applyOnWithOpt(metadata.costs) {
      case (o, costs) => o ++ Json.obj("costs" -> costs.json)
    }.applyOnWithOpt(metadata.budget) {
      case (o, budget) => o ++ Json.obj("budget" -> budget._1.jsonWithRemaining(budget._2))
    }
  }
  def anthropicJson(model: String, env: Env): JsValue = {
    val finalModel = raw.select("model").asOpt[String].getOrElse(model)
    val content = generations.flatMap { gen =>
      // the reasoning comes first, as Anthropic answers it: a caller sends these blocks back untouched
      val thinking: Seq[JsObject] = Reasoning.toAnthropicBlocks(gen.message.reasoning, forAnthropicApi = false)
      thinking ++ (if (gen.message.has_tool_calls) {
        // the text said before the tool calls
        val text = Option(gen.message.content).filter(_.trim.nonEmpty).map(t => Json.obj("type" -> "text", "text" -> t)).toSeq
        text ++ gen.message.tool_calls.getOrElse(Seq.empty).map(_.asObject).map { o =>
          // the arguments of an OpenAI tool call are a string of json, the input of a `tool_use` block is the object
          val input: JsValue = o.select("input")
            .asOpt[JsObject]
            .orElse(o.select("function").select("arguments").asOptString.flatMap(args => Try(Json.parse(args)).toOption))
            .getOrElse(Json.obj())
          val name: String = o.select("name").asOptString.orElse(o.select("function").select("name").asOptString).getOrElse("")
          Json.obj(
            "type" -> "tool_use",
            "id" -> o.select("id").asString,
            "name" -> name,
            "input" -> input,
          )
        }
      } else {
        Seq(Json.obj("type" -> "text", "text" -> gen.message.content))
      })
    }
    val stopReason = FinishReasons.anthropic(finishReason, hasToolCalls)
    Json.obj(
      "id" -> s"msg_${IdGenerator.token(32)}",
      "type" -> "message",
      "role" -> "assistant",
      "model" -> finalModel,
      "content" -> JsArray(content),
      "stop_reason" -> stopReason,
      "stop_sequence" -> JsNull,
      "usage" -> metadata.usage.anthropicJson,
    ).applyOnWithOpt(metadata.impacts) {
      case (o, impacts) => o ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
    }.applyOnWithOpt(metadata.costs) {
      case (o, costs) => o ++ Json.obj("costs" -> costs.json)
    }.applyOnWithOpt(metadata.budget) {
      case (o, budget) => o ++ Json.obj("budget" -> budget._1.jsonWithRemaining(budget._2))
    }
  }
  // true when `raw` is a payload a provider returned from a native /responses call
  def isNativeResponsePayload: Boolean = raw.select("object").asOpt[String].contains("response") && raw.select("output").asOpt[JsArray].isDefined

  def openaiResponseJson(model: String, env: Env): JsValue = {
    // a native /responses payload is richer than anything we could rebuild from the generations
    // (response id, reasoning items, annotations, `store` / `previous_response_id` continuity):
    // pass it through and only add the gateway extras
    if (isNativeResponsePayload) {
      return raw.asObject.applyOnWithOpt(metadata.impacts) {
        case (o, impacts) => o ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
      }.applyOnWithOpt(metadata.costs) {
        case (o, costs) => o ++ Json.obj("costs" -> costs.json)
      }.applyOnWithOpt(metadata.budget) {
        case (o, budget) => o ++ Json.obj("budget" -> budget._1.jsonWithRemaining(budget._2))
      }
    }
    val finalModel = raw.select("model").asOpt[String].getOrElse(model)
    // a cut or filtered answer is `incomplete`, and so is its message
    val incomplete = FinishReasons.incomplete(finishReason)
    val status = if (incomplete.isDefined) "incomplete" else "completed"
    val outputItems = generations.flatMap { gen =>
      // the reasoning first, as reasoning items a caller sends back with the rest of the output
      var items: Seq[JsValue] = Reasoning.toResponsesItems(gen.message.reasoning, forResponsesApi = false, () => s"rs_${IdGenerator.token(32)}")
      val textContent = gen.message.content
      val messageId = s"msg_${IdGenerator.token(32)}"
      if (!gen.message.has_tool_calls || (textContent != null && textContent.nonEmpty && !textContent.trim.isEmpty)) {
        items = items :+ Json.obj(
          "type" -> "message",
          "id" -> messageId,
          "status" -> status,
          "role" -> gen.message.role,
          "content" -> JsArray(Seq(Json.obj(
            "type" -> "output_text",
            "text" -> textContent,
            "annotations" -> JsArray()
          )))
        )
      }
      if (gen.message.images.isDefined) {
        items = items ++ gen.message.images.map { images =>
          images.map { image =>
            val img = image.asInstanceOf[ChatMessageContent.ImageContent]
            Json.obj(
              "type" -> "image_generation_call",
              "id" -> s"gen_${IdGenerator.token(32)}",
              "status" -> "completed",
              "result" -> (img match {
                case _ if img.data.isDefined => s"data:${img.mediaType};base64,${img.data.get.encodeBase64.utf8String}".json
                case _ if img.url.isDefined => img.url.get.json
                case _ => "".json
              })
            )
          }
        }.toSeq.flatten
      }
      if (gen.message.has_tool_calls) {
        items = items ++ gen.message.tool_calls.getOrElse(Seq.empty).map { tc =>
          val tcObj = tc.asObject
          val callId: String = tcObj.select("id").asOptString.getOrElse(s"call_${IdGenerator.token(16)}")
          val funcName: String = tcObj.select("function").select("name").asOptString.orElse(tcObj.select("name").asOptString).getOrElse("")
          val funcArgs: String = tcObj.select("function").select("arguments").asOptString.orElse(tcObj.select("arguments").asOptString).getOrElse("{}")
          Json.obj(
            "type" -> "function_call",
            "id" -> s"fc_${IdGenerator.token(32)}",
            "call_id" -> callId,
            "name" -> funcName,
            "arguments" -> funcArgs
          )
        }
      }
      if (items.isEmpty) {
        items = Seq(Json.obj(
          "type" -> "message",
          "id" -> messageId,
          "status" -> status,
          "role" -> "assistant",
          "content" -> JsArray(Seq(Json.obj(
            "type" -> "output_text",
            "text" -> "",
            "annotations" -> JsArray()
          )))
        ))
      }
      items
    }
    Json.obj(
      "id" -> s"resp_${IdGenerator.token(32)}",
      "object" -> "response",
      "created_at" -> (System.currentTimeMillis() / 1000).toLong,
      "model" -> finalModel,
      "status" -> status,
      "incomplete_details" -> incomplete.map(reason => Json.obj("reason" -> reason)).getOrElse(JsNull).asValue,
      "output" -> JsArray(outputItems),
      "usage" -> metadata.usage.openaiResponsesJson,
    ).applyOnWithOpt(metadata.impacts) {
      case (o, impacts) => o ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
    }.applyOnWithOpt(metadata.costs) {
      case (o, costs) => o ++ Json.obj("costs" -> costs.json)
    }.applyOnWithOpt(metadata.budget) {
      case (o, budget) => o ++ Json.obj("budget" -> budget._1.jsonWithRemaining(budget._2))
    }
  }
  def toSource(model: String): Source[ChatResponseChunk, ?] = {
    val id = s"chatgen-${IdGenerator.token(32)}"
    val finalModel = raw.select("model").asOpt[String].getOrElse(model)
    Source(generations.toList)
      .flatMapConcat { gen =>
        // the reasoning in one piece, before the text
        val reasoning = if (gen.message.hasReasoning) Source.single(ChatResponseChunkChoiceDelta(None, reasoning = gen.message.reasoningText, reasoning_details = gen.message.reasoning)) else Source.empty
        reasoning.concat(gen.message.content.chunks(5).map(chunk => ChatResponseChunkChoiceDelta(chunk.some, None)))
      }
      .map { delta =>
        ChatResponseChunk(id, System.currentTimeMillis() / 1000, finalModel, Seq(ChatResponseChunkChoice(0, delta, None)))
      }
      .concat(Source.single(
        // the stream ends the way the answer did; it carries no tool calls, so it never ends on them
        ChatResponseChunk(id, System.currentTimeMillis() / 1000, finalModel, Seq(ChatResponseChunkChoice(0, ChatResponseChunkChoiceDelta(None, None),
          FinishReasons.of(finishReason, hasToolCalls = false).filterNot(_ == "tool_calls").orElse(Some("stop")))))
      ))
  }
  def toResponseSource(model: String): Source[ChatResponseChunk, ?] = toSource(model)
}
sealed trait ChatResponseCacheStatus {
  def name: String
}
object ChatResponseCacheStatus {
  case object Hit extends ChatResponseCacheStatus { def name: String = "Hit" }
  case object Miss extends ChatResponseCacheStatus { def name: String = "Miss" }
  case object Refresh extends ChatResponseCacheStatus { def name: String = "Refresh" }
  case object Bypass extends ChatResponseCacheStatus { def name: String = "Bypass" }
}
case class ChatResponseCache(status: ChatResponseCacheStatus, key: String, ttl: FiniteDuration, age: FiniteDuration) {
  def json: JsValue = Json.obj(
    "status" -> status.name, // Hit, Miss, Refresh, Bypass
    "key" -> key,
    "ttl" -> ttl.toSeconds,
    "age" -> age.toSeconds,
  )
  def toHeaders(): Map[String, String] = Map(
    "X-Cache-Status" -> status.name,
    "X-Cache-Key" -> key,
    "X-Cache-Ttl" -> ttl.toSeconds.toString,
    "Age" -> age.toSeconds.toString,
  )
}

case class ChatResponseMetadata(
  rateLimit: ChatResponseMetadataRateLimit,
  usage: ChatResponseMetadataUsage,
  cache: Option[ChatResponseCache],
  impacts: Option[ImpactsOutput] = None,
  costs: Option[CostsOutput] = None,
  budget: Option[(AiBudgetConsumptions, AiBudget)] = None,
) {
  def cacheHeaders: Map[String, String] = cache match {
    case None => Map.empty
    case Some(cache) => cache.toHeaders()
  }
  def json(env: Env): JsValue = Json.obj(
    "rate_limit" -> rateLimit.json,
    "usage" -> usage.json,
  ).applyOnWithOpt(cache) {
    case(obj, cache) => obj ++ Json.obj("cache" -> cache.json)
  }.applyOnWithOpt(impacts) {
    case(obj, impacts) => obj ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
  }.applyOnWithOpt(costs) {
    case(obj, costs) => obj ++ Json.obj("costs" -> costs.json)
  }.applyOnWithOpt(budget) {
    case(obj, budget) => obj ++ Json.obj("budget" -> budget._1.jsonWithRemaining(budget._2))
  }
}

object ChatResponseMetadata {
  val empty: ChatResponseMetadata = ChatResponseMetadata(
    ChatResponseMetadataRateLimit.empty,
    ChatResponseMetadataUsage.empty,
    None,
    None,
    None,
    None,
  )
}

object ChatResponseMetadataRateLimit {
  def empty: ChatResponseMetadataRateLimit = ChatResponseMetadataRateLimit(0L, 0L, 0L, 0L)
}

case class ChatResponseMetadataRateLimit(requestsLimit: Long, requestsRemaining: Long, tokensLimit: Long, tokensRemaining: Long) {
  def json: JsValue = Json.obj(
    "requests_limit" -> requestsLimit,
    "requests_remaining" -> requestsRemaining,
    "tokens_limit" -> tokensLimit,
    "tokens_remaining" -> tokensRemaining,
  )
}

object ChatResponseMetadataUsage {
  val empty: ChatResponseMetadataUsage = ChatResponseMetadataUsage(0L, 0L, 0L)

  // the output of a call includes its reasoning, the way OpenAI counts it. A provider counting the reasoning apart
  // from the output (xAI, the OpenAI api of Gemini) says so with a total adding it on top: the output gets it back
  def outputWithReasoning(prompt: Long, completion: Long, reasoning: Long, total: Option[Long]): Long =
    if (reasoning > 0L && total.contains(prompt + completion + reasoning)) completion + reasoning else completion

  // the prompt tokens an OpenAI shaped usage says the provider read from its cache: `prompt_tokens_details` for
  // OpenAI and the compatible apis, `prompt_cache_hit_tokens` for DeepSeek
  def openaiCachedTokens(usage: JsValue): Long =
    usage.at("prompt_tokens_details.cached_tokens").asOpt[Long].orElse(usage.select("prompt_cache_hit_tokens").asOpt[Long]).getOrElse(0L)

  // the prompt tokens it wrote to its cache, which OpenRouter reports for the providers that charge for it
  def openaiCacheWriteTokens(usage: JsValue): Long = usage.at("prompt_tokens_details.cache_write_tokens").asOpt[Long].getOrElse(0L)
}

// `providerCosts` holds the cost the provider itself reported for the call (OpenRouter sends it in
// `usage.cost` when `usage.include` is set). It is authoritative: it beats anything we could derive
// from the static price table, and it is the only source available for models missing from it.
// `generationTokens` includes `reasoningTokens`, which only says how many of them were spent thinking.
// `promptTokens` includes `cachedTokens` and `cacheWriteTokens`, the way OpenAI counts them: the prompt tokens the
// provider read from its cache (prompt caching, cheaper), and the ones it wrote there (dearer, at Anthropic)
case class ChatResponseMetadataUsage(
  promptTokens: Long,
  generationTokens: Long,
  reasoningTokens: Long,
  providerCosts: Option[CostsOutput] = None,
  cachedTokens: Long = 0L,
  cacheWriteTokens: Long = 0L,
) {
  def totalTokens: Long = promptTokens + generationTokens
  /** the prompt tokens the provider neither read from its cache nor wrote to it */
  def uncachedPromptTokens: Long = (promptTokens - cachedTokens - cacheWriteTokens).max(0L)
  def json: JsValue = Json.obj(
    "prompt_tokens" -> promptTokens,
    "generation_tokens" -> generationTokens,
    "reasoning_tokens" -> reasoningTokens,
    "cached_tokens" -> cachedTokens,
    "cache_write_tokens" -> cacheWriteTokens,
  ).applyOnWithOpt(providerCosts) {
    case (obj, costs) => obj ++ Json.obj("provider_costs" -> costs.json)
  }
  def openaiJson: JsValue = Json.obj(
    "prompt_tokens" -> promptTokens,
    "completion_tokens" -> generationTokens,
    "total_tokens" -> (promptTokens + generationTokens),
    "prompt_tokens_details" -> Json.obj("cached_tokens" -> cachedTokens).applyOnIf(cacheWriteTokens > 0L)(_ ++ Json.obj("cache_write_tokens" -> cacheWriteTokens)),
    "completion_tokens_details" -> Json.obj(
      "reasoning_tokens" -> reasoningTokens
    )
  )
  // Anthropic counts the tokens read from the cache and the ones written to it apart from the input
  def anthropicJson: JsValue = Json.obj(
    "input_tokens" -> uncachedPromptTokens,
    "cache_creation_input_tokens" -> cacheWriteTokens,
    "cache_read_input_tokens" -> cachedTokens,
    "output_tokens" -> generationTokens,
  )
  def openaiResponsesJson: JsValue = Json.obj(
    "input_tokens" -> promptTokens,
    "input_tokens_details" -> Json.obj("cached_tokens" -> cachedTokens),
    "output_tokens" -> generationTokens,
    "total_tokens" -> (promptTokens + generationTokens),
    "output_tokens_details" -> Json.obj(
      "reasoning_tokens" -> reasoningTokens
    )
  )
}

case class ChatResponseChunkChoiceDeltaToolCallFunction(nameOpt: Option[String], arguments: String) {
  def hasName: Boolean = nameOpt.isDefined
  def name: String = nameOpt.get
  def json: JsValue = Json.obj(
    "name" -> nameOpt.map(_.json).getOrElse(JsNull).asValue,
    "arguments" -> arguments,
  )
}

case class ChatResponseChunkChoiceDeltaToolCall(
  index: Long,
  id: Option[String],
  typ: Option[String],
  function: ChatResponseChunkChoiceDeltaToolCallFunction,
  // what the provider adds to the call and needs back with it (the thought signature of Gemini)
  extraContent: Option[JsObject] = None,
) {
  def json: JsValue = Json.obj(
    "index" -> index,
    "id" -> id,
    "type" -> typ,
    "function" -> function.json,
  ).applyOnWithOpt(extraContent) {
    case (o, extra) => o ++ Json.obj("extra_content" -> extra)
  }
}

case class ChatResponseChunkChoiceDelta(
     content: Option[String],
     reasoning: Option[String] = None,
     role: String = "assistant",
     refusal: Option[String] = None,
     tool_calls: Seq[ChatResponseChunkChoiceDeltaToolCall] = Seq.empty, // TODO: fill it everywhere
     // pieces of `reasoning_details` (see `Reasoning`): the ones of the same index make one detail once put together
     reasoning_details: Seq[JsObject] = Seq.empty,
) {
  def hasReasoning: Boolean = reasoning.exists(_.nonEmpty) || reasoning_details.nonEmpty
  // the details of the delta, the plain text as one when the provider streamed nothing else
  def reasoningDetailsOrText: Seq[JsObject] = {
    if (reasoning_details.nonEmpty) reasoning_details
    else reasoning.filter(_.nonEmpty).map(text => Seq(Reasoning.textDetail(text) ++ Json.obj("index" -> 0))).getOrElse(Seq.empty)
  }
  def json: JsValue = Json.obj(
    "role" -> role,
  ).applyOnWithOpt(content) {
    case (o, content) => o ++ Json.obj("content" -> content)
  }.applyOnWithOpt(reasoning.filter(_.nonEmpty)) {
    // `reasoning` as OpenRouter streams it, `reasoning_content` as the gateway always streamed it
    case (o, reasoning) => o ++ Json.obj("reasoning" -> reasoning, "reasoning_content" -> reasoning)
  }.applyOnIf(hasReasoning) { o =>
    o ++ Json.obj("reasoning_details" -> JsArray(reasoningDetailsOrText))
  }.applyOnWithOpt(refusal) {
    case (o, _) => o ++ Json.obj("refusal" -> refusal)
  }.applyOnIf(tool_calls.nonEmpty) { o =>
    o ++ Json.obj("tool_calls" -> JsArray(tool_calls.map(_.json)))
  }
}

object ChatResponseChunkChoiceDelta {
  // reads back what `json` wrote (cached streams)
  def fromJson(delta: JsObject): ChatResponseChunkChoiceDelta = ChatResponseChunkChoiceDelta(
    content = delta.select("content").asOptString,
    reasoning = delta.select("reasoning").asOptString.orElse(delta.select("reasoning_content").asOptString),
    role = delta.select("role").asOptString.getOrElse("assistant"),
    refusal = delta.select("refusal").asOptString,
    tool_calls = delta.select("tool_calls").asOpt[Seq[JsObject]].map(_.map { tc =>
      val fn = tc.select("function").asOpt[JsObject].getOrElse(Json.obj())
      ChatResponseChunkChoiceDeltaToolCall(
        index = tc.select("index").asOpt[Long].getOrElse(0L),
        id = tc.select("id").asOptString,
        typ = tc.select("type").asOptString,
        function = ChatResponseChunkChoiceDeltaToolCallFunction(
          nameOpt = fn.select("name").asOptString,
          arguments = fn.select("arguments").asOptString.getOrElse("")
        ),
        extraContent = tc.select("extra_content").asOpt[JsObject],
      )
    }).getOrElse(Seq.empty),
    reasoning_details = delta.select("reasoning_details").asOpt[Seq[JsObject]].getOrElse(Seq.empty),
  )
}

case class ChatResponseChunkChoice(index: Long, delta: ChatResponseChunkChoiceDelta, finishReason: Option[String]) {
  def json: JsValue = Json.obj(
    "index" -> index,
    "delta" -> delta.json,
    "finish_reason" -> finishReason.map(_.json).getOrElse(JsNull).asValue
  )
  def openaiJson: JsValue = Json.obj(
    "index" -> index,
    "delta" -> delta.json,
    "logprobs" -> JsNull,
    "finish_reason" -> finishReason.map(_.json).getOrElse(JsNull).asValue
  )
  def openaiCompletionJson: JsValue = Json.obj(
    "index" -> index,
    "text" -> delta.content.map(_.json).getOrElse(JsNull).asValue,
    "logprobs" -> JsNull,
    "finish_reason" -> finishReason.map(_.json).getOrElse(JsNull).asValue
  )
  def hasToolCall: Boolean = delta.tool_calls.nonEmpty
}

case class ChatResponseChunk(id: String, created: Long, model: String, choices: Seq[ChatResponseChunkChoice], costs: Option[CostsOutput] = None, impacts: Option[ImpactsOutput] = None, budget: Option[(AiBudgetConsumptions, AiBudget)] = None, usage: Option[ChatResponseMetadataUsage] = None) {
  def json(env: Env): JsValue = Json.obj(
    "id" -> id,
    "created" -> created,
    "model" -> model,
    "choices" -> JsArray(choices.map(_.json))
  ).applyOnWithOpt(usage) {
    case (o, usage) => o ++ Json.obj("usage" -> usage.json)
  }.applyOnWithOpt(costs) {
    case (o, costs) => o ++ Json.obj("costs" -> costs.json)
  }.applyOnWithOpt(impacts) {
    case (o, impacts) => o ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
  }
  def openaiJson(env: Env): JsValue = Json.obj(
    "id" -> id,
    "object" -> "chat.completion.chunk",
    "created" -> created,
    "model" -> model,
    "system_fingerprint" -> JsNull,
    "choices" -> JsArray(choices.map(_.openaiJson))
  ).applyOnWithOpt(usage) {
    case (o, usage) => o ++ Json.obj("usage" -> usage.openaiJson)
  }.applyOnWithOpt(costs) {
    case (o, costs) => o ++ Json.obj("costs" -> costs.json)
  }.applyOnWithOpt(impacts) {
    case (o, impacts) => o ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
  }.applyOnWithOpt(budget) {
    case(obj, budget) => obj ++ Json.obj("budget" -> budget._1.jsonWithRemaining(budget._2))
  }
  def openaiCompletionJson(env: Env): JsValue = Json.obj(
    "id" -> id,
    "object" -> "text_completion",
    "created" -> created,
    "model" -> model,
    "system_fingerprint" -> JsNull,
    "choices" -> JsArray(choices.map(_.openaiCompletionJson))
  ).applyOnWithOpt(usage) {
    case (o, usage) => o ++ Json.obj("usage" -> usage.openaiJson)
  }.applyOnWithOpt(costs) {
    case (o, costs) => o ++ Json.obj("costs" -> costs.json)
  }.applyOnWithOpt(impacts) {
    case (o, impacts) => o ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
  }.applyOnWithOpt(budget) {
    case(obj, budget) => obj ++ Json.obj("budget" -> budget._1.jsonWithRemaining(budget._2))
  }
  def eventSource(env: Env): ByteString = s"data: ${json(env).stringify}\n\n".byteString
  def openaiEventSource(env: Env): ByteString = s"data: ${openaiJson(env).stringify}\n\n".byteString
  def openaiCompletionEventSource(env: Env): ByteString = s"data: ${openaiCompletionJson(env).stringify}\n\n".byteString
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                      Embedding                                                 ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class Embedding(vector: Array[Float]) {
  def toOpenAiJson(format: String, index: Int): JsValue = {
    val vectorJson: JsValue = if (format == "base64") {
      val byteBuffer = java.nio.ByteBuffer.allocate(4 * vector.length)
      byteBuffer.order(ByteOrder.LITTLE_ENDIAN)
      vector.foreach(float => byteBuffer.putFloat(float))
      Base64.getEncoder.encodeToString(byteBuffer.array).json
    } else {
      Json.toJson(vector)
    }
    Json.obj(
      "object" -> "embedding",
      "index" -> index,
      "embedding" -> vectorJson,
    )
  }
}
case class EmbeddingResponseMetadata(tokenUsage: Long, costs: Option[CostsOutput] = None) {
  def toOpenAiJson: JsValue = {
    Json.obj(
      "prompt_tokens" -> tokenUsage,
      "total_tokens" -> tokenUsage,
    )
  }
}
case class EmbeddingResponse(
  model: String,
  embeddings: Seq[Embedding],
  metadata: EmbeddingResponseMetadata,
) {
  def toOpenAiJson(format: String): JsValue = {
    Json.obj(
      "object" -> "list",
      "data" -> JsArray(embeddings.zipWithIndex.map(t => t._1.toOpenAiJson(format, t._2))),
      "model" -> model,
      "usage" -> metadata.toOpenAiJson
    ).applyOnWithOpt(metadata.costs) {
      // costs sit next to usage, not inside it, to stay consistent with the chat responses
      case (obj, costs) => obj ++ Json.obj("costs" -> costs.json)
    }
  }
}

case class EmbeddingClientInputOptions(
  input: Seq[String],
  model: Option[String] = None,
  dimensions: Option[Int] = None,
  encoding_format: Option[String] = None,
  user: Option[String] = None,
) {
  def json: JsValue = EmbeddingClientInputOptions.format.writes(this)
}

object EmbeddingClientInputOptions {
  val format = new Format[EmbeddingClientInputOptions] {
    override def reads(json: JsValue): JsResult[EmbeddingClientInputOptions] = Try {
      EmbeddingClientInputOptions(
        input = json.select("input").asOpt[Seq[String]].orElse(json.select("input").asOptString.map(s => Seq(s))).getOrElse(Seq.empty),
        model = json.select("model").asOptString,
        dimensions = json.select("dimensions").asOptInt,
        encoding_format = json.select("encoding_format").asOptString,
        user = json.select("user").asOptString,
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: EmbeddingClientInputOptions): JsValue = Json.obj(
      "input" -> o.input
    ).applyOnWithOpt(o.model) {
      case (obj, model) => obj ++ Json.obj("model" -> model)
    }.applyOnWithOpt(o.dimensions) {
      case (obj, dimensions) => obj ++ Json.obj("dimensions" -> dimensions)
    }.applyOnWithOpt(o.encoding_format) {
      case (obj, encoding_format) => obj ++ Json.obj("encoding_format" -> encoding_format)
    }.applyOnWithOpt(o.user) {
      case (obj, user) => obj ++ Json.obj("user" -> user)
    }
  }
}

trait EmbeddingModelClient {
  def embed(opts: EmbeddingClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, EmbeddingResponse]]
}

object EmbeddingModelClient {
  val ApiUsageKey = TypedKey[EmbeddingResponseMetadata]("otoroshi-extensions.cloud-apim.ai.llm.embedding.ApiUsage")
}

case class EmbeddingSearchMatch(score: Double, id: String, embedding: Embedding, embedded: String) {
  def json: JsValue = Json.obj(
    "score" -> score,
    "id" -> id,
    "embedded" -> embedded,
    "embedding" -> Json.obj(
      "vector" -> Json.toJson(embedding.vector)
    )
  )
}
case class EmbeddingSearchResponse(matches: Seq[EmbeddingSearchMatch]) {
  def json: JsValue = Json.obj(
    "matches" -> JsArray(matches.map(_.json))
  )
}

case class EmbeddingAddOptions(id: String, input: String, embedding: Embedding)

object EmbeddingAddOptions {
  val format = new Format[EmbeddingAddOptions] {
    override def reads(json: JsValue): JsResult[EmbeddingAddOptions] = Try {
      EmbeddingAddOptions(
        id = json.select("id").asString,
        input = json.select("input").asString,
        embedding = Embedding(json.select("embedding").select("vector").as[Array[Float]]),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(s) => JsSuccess(s)
    }

    override def writes(o: EmbeddingAddOptions): JsValue = Json.obj(
      "id" -> o.id,
      "input" -> o.input,
      "embedding" -> Json.obj(
        "vector" -> Json.toJson(o.embedding.vector)
      ),
    )
  }
}
case class EmbeddingRemoveOptions(id: String)

object EmbeddingRemoveOptions {
  val format = new Format[EmbeddingRemoveOptions] {
    override def reads(json: JsValue): JsResult[EmbeddingRemoveOptions] = Try {
      EmbeddingRemoveOptions(
        id = json.select("id").asString,
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(s) => JsSuccess(s)
    }

    override def writes(o: EmbeddingRemoveOptions): JsValue = Json.obj(
      "id" -> o.id,
    )
  }
}
case class EmbeddingSearchOptions(embedding: Embedding, maxResults: Int, minScore: Double)

object EmbeddingSearchOptions {
  val format = new Format[EmbeddingSearchOptions] {
    override def reads(json: JsValue): JsResult[EmbeddingSearchOptions] = Try {
      EmbeddingSearchOptions(
        embedding = Embedding(json.select("embedding").select("vector").as[Array[Float]]),
        maxResults = json.select("max_results").asOpt[Int].getOrElse(10),
        minScore = json.select("min_score").asOpt[Double].getOrElse(0.9),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(s) => JsSuccess(s)
    }

    override def writes(o: EmbeddingSearchOptions): JsValue = Json.obj(
      "max_results" -> o.maxResults,
      "min_score" -> o.minScore,
      "embedding" -> Json.obj(
        "vector" -> Json.toJson(o.embedding.vector)
      )
    )
  }
}

trait EmbeddingStoreClient {
  def add(options: EmbeddingAddOptions, raw: JsObject)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Unit]]
  def remove(options: EmbeddingRemoveOptions, raw: JsObject)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Unit]]
  def search(options: EmbeddingSearchOptions, raw: JsObject)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, EmbeddingSearchResponse]]
}

case class PersistedChatMessage(raw: JsObject) {
  lazy val role: String = raw.select("role").asOptString.getOrElse("")
  lazy val isSystem: Boolean = role == "system"
  lazy val isUser: Boolean = role == "user"
  lazy val isAssistant: Boolean = role == "assistant"
  lazy val isTool: Boolean = role == "tool" || (isAssistant && raw.select("tool_calls").isDefined)
  // in characters, once written
  lazy val size: Long = raw.stringify.length.toLong
}

object PersistedChatMessage {
  def from(raw: JsObject): PersistedChatMessage = PersistedChatMessage(raw.select("message").asOpt[JsObject].getOrElse(raw))
}

object PersistentMemoryClient {

  // in characters, for the messages of one session
  val defaultMaxSize: Long = 10000000L

  // the last messages, no more than `count` of them and than `size` characters in all
  def mostRecent(messages: Seq[PersistedChatMessage], count: Int, size: Long): Seq[PersistedChatMessage] = {
    val fitting = messages.reverseIterator.scanLeft(0L)(_ + _.size).drop(1).takeWhile(_ <= size).size
    messages.takeRight(math.min(count, fitting))
  }
}

trait PersistentMemoryClient {
  def config: JsObject
  def addMessages(sessionId: String, messages: Seq[PersistedChatMessage])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Unit]] = {
    getMessages(sessionId).flatMap {
      case Left(error) => error.leftf
      case Right(oldMessages) => {
        val newMessages = oldMessages ++ messages
        applyStrategy(sessionId, newMessages).flatMap {
          case Left(error) => error.leftf
          case Right(finalMessages) => {
            updateMessages(sessionId, finalMessages)
          }
        }
      }
    }
  }
  def updateMessages(sessionId: String, messages: Seq[PersistedChatMessage])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Unit]]
  def getMessages(sessionId: String)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Seq[PersistedChatMessage]]]
  def clearMemory(sessionId: String)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Unit]]
  def applyStrategy(sessionId: String, messages: Seq[PersistedChatMessage])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Seq[PersistedChatMessage]]] = {
    val options = config.select("options")
    options.select("strategy").asOptString.getOrElse("message_window") match {
      case "message_window" => {
        val maxMessages = options.select("max_messages").asOpt[Int].getOrElse(100)
        val maxSize = options.select("max_size").asOpt[Long].getOrElse(PersistentMemoryClient.defaultMaxSize)
        val (allSystemMessages, otherMessages) = messages.filter(_.size <= maxSize).partition(_.isSystem)
        // most clients send their system prompt with each call: it is kept once. The system messages are part of the
        // window, and leave half of it to the conversation
        val distinctSystemMessages = allSystemMessages.reverse.distinctBy(_.raw).reverse
        val systemMessages = PersistentMemoryClient.mostRecent(distinctSystemMessages, (maxMessages + 1) / 2, maxSize / 2)
        val finalMessages = PersistentMemoryClient.mostRecent(otherMessages.filterNot(_.isTool), maxMessages - systemMessages.size, maxSize - systemMessages.map(_.size).sum)
        (systemMessages ++ finalMessages).rightf
      }
      case strat =>
        env.adminExtensions.extension[AiExtension].get.logger.warn(s"unknown memory strategy: ${strat}")
        Seq.empty[PersistedChatMessage].rightf
    }
  }
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                        Moderation Models                                       ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class ModerationResult(flagged: Boolean, categories: JsObject, categoryScored: JsObject) {
  lazy val isFlagged: Boolean = {
    if (flagged) {
      true
    } else {
      categories.value.exists {
        case (_, JsBoolean(true)) => true
        case _ => false
      }
    }
  }
  def toOpenAiJson: JsValue = {
    Json.obj(
      "flagged" -> isFlagged,
      "categories" -> categories,
      "category_scores" -> categoryScored
    )
  }
}

object ModerationResponseMetadataUsage {
  val empty: ModerationResponseMetadataUsage = ModerationResponseMetadataUsage(
    input = 0L, output = 0L, total = 0L
  )

  // The `usage` of a moderation response, in the vocabulary of the provider: `prompt_tokens` or `input_tokens`,
  // `completion_tokens` or `output_tokens`, `total_tokens`. Not every provider reports one: OpenAI and Mistral
  // answer without it, and there is then nothing to count
  def fromJson(usage: JsValue): ModerationResponseMetadataUsage = {
    val input = usage.select("prompt_tokens").asOpt[Long].orElse(usage.select("input_tokens").asOpt[Long]).getOrElse(0L)
    val output = usage.select("completion_tokens").asOpt[Long].orElse(usage.select("output_tokens").asOpt[Long]).getOrElse(0L)
    ModerationResponseMetadataUsage(input, output, usage.select("total_tokens").asOpt[Long].getOrElse(input + output))
  }
}

case class ModerationResponseMetadataUsage(input: Long, output: Long, total: Long) {
  def toOpenAiJson: JsValue = {
    Json.obj(
      "total_tokens" -> total,
      "input_tokens" -> input,
      "output_tokens" -> output,
    )
  }
}

case class ModerationResponseMetadata(usage: ModerationResponseMetadataUsage, rateLimit: ChatResponseMetadataRateLimit, impacts: Option[ImpactsOutput] = None, costs: Option[CostsOutput] = None) {
  def toOpenAiJson(env: Env): JsObject = Json.obj(
    "usage" -> usage.toOpenAiJson,
    "rate_limit" -> rateLimit.json,
  ).applyOnWithOpt(impacts) {
    case (obj, impacts) => obj ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
  }.applyOnWithOpt(costs) {
    case (obj, costs) => obj ++ Json.obj("costs" -> costs.json)
  }
}


// `id` is the one the provider gave its response, when it gave one: never made up
case class ModerationResponse(
                              model: String,
                              moderationResults: Seq[ModerationResult],
                              metadata: ModerationResponseMetadata,
                              id: Option[String] = None,
                            ) {
  def toOpenAiJson(env: Env): JsValue = {
    id.map(i => Json.obj("id" -> i)).getOrElse(Json.obj()) ++ Json.obj(
      "results" -> moderationResults.map(_.toOpenAiJson),
      "model" -> model
    )
  } ++ metadata.toOpenAiJson(env)
}

sealed trait ModerationInputKind {
  def name: String
  def json: JsValue = JsString(name)
}
object ModerationInputKind {
  case object Text extends ModerationInputKind { def name: String = "text" }
  case object ImageUrl extends ModerationInputKind { def name: String = "image_url" }
}

case class ModerationInput(kind: ModerationInputKind, value: String) {
  def json: JsValue = Json.obj("kind" -> kind.json, "value" -> value)
  def mistralJson: JsValue = value.json
  def openaiJson: JsValue = kind match {
    case ModerationInputKind.Text => Json.obj("type" -> "text", "text" -> value)
    case ModerationInputKind.ImageUrl => Json.obj("type" -> "image_url", "image_url" -> value)
  }
  def isText: Boolean = kind == ModerationInputKind.Text
  def isImageUrl: Boolean = kind == ModerationInputKind.ImageUrl
}
object ModerationInput {
  def text(str: String): ModerationInput = ModerationInput(ModerationInputKind.Text, str)
  def fromObject(obj: JsObject): Seq[ModerationInput] = {
    obj.select("content").asOpt[Seq[JsObject]] match {
      // content: array<TextChunk | ImageURLChunk> -> one ModerationInput per chunk (text *and* image)
      case Some(chunks) => chunks.flatMap(fromObject)
      case None =>
        obj.select("content").asOpt[JsObject] match {
          // content: nested object (e.g. ChatMessage with a single chunk as content)
          case Some(content) => fromObject(content)
          case None          => leaf(obj).toSeq
        }
    }
  }
  private def leaf(obj: JsObject): Option[ModerationInput] = {
    obj.select("value").asOptString
      .orElse(
        // Text / TextChunk
        obj.select("text").asOptString
      )
      .orElse(
        // ImageURLChunk -> image_url: "..."
        obj.select("image_url").asOptString
      )
      .orElse(
        // ImageURLChunk -> image_url: { url: "..." }
        obj.select("image_url").select("url").asOptString
      )
      .orElse(
        // ChatMessage with a plain string content
        obj.select("content").asOptString
      )
      .flatMap { value =>
        val hasImage = obj.select("image_url").asOptString.isDefined ||
          obj.select("image_url").select("url").asOptString.isDefined
        val kindStr = obj.select("kind").asOptString
          .orElse(obj.select("type").asOptString)
          .getOrElse(if (hasImage) "image_url" else "text")
          .toLowerCase()
        kindStr match {
          case "image_url" => Some(ModerationInput(ModerationInputKind.ImageUrl, value))
          case "text" => Some(ModerationInput(ModerationInputKind.Text, value))
          case _ => None
        }
      }
  }
}

case class ModerationModelClientInputOptions(
  input: Seq[ModerationInput],
  model: Option[String] = None,
) {
  def json: JsValue = ModerationModelClientInputOptions.format.writes(this)
}

object ModerationModelClientInputOptions {
  def text(txt: String): ModerationModelClientInputOptions = ModerationModelClientInputOptions(Seq(ModerationInput.text(txt)))
  def textArray(seq: Seq[String]): ModerationModelClientInputOptions = ModerationModelClientInputOptions(seq.map(txt => (ModerationInput.text(txt))))
  val format = new Format[ModerationModelClientInputOptions] {
    override def reads(json: JsValue): JsResult[ModerationModelClientInputOptions] = Try {
      ModerationModelClientInputOptions(
        input = json.select("input").asOptString.map(str => Seq(ModerationInput(ModerationInputKind.Text, str)))
          .orElse(
            json.select("input").asOpt[Seq[String]].map(_.map(str => ModerationInput(ModerationInputKind.Text, str)))
          )
          .orElse(
            json.select("input").asOpt[Seq[JsObject]].map(_.flatMap(obj => ModerationInput.fromObject(obj)))
          )
          .getOrElse(Seq.empty),
        model = json.select("model").asOptString,
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: ModerationModelClientInputOptions): JsValue = Json.obj(
      "input" -> JsArray(o.input.map(_.json))
    ).applyOnWithOpt(o.model) {
      case (obj, model) => obj ++ Json.obj("model" -> model)
    }
  }
}

trait ModerationModelClient {
  def moderate(opts: ModerationModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ModerationResponse]]
}

object ModerationModelClient {
  val ApiUsageKey = TypedKey[ModerationResponseMetadata]("otoroshi-extensions.cloud-apim.ai.llm.moderation.ApiUsage")
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                  Decision Models (System One)                                  ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

// A decision model answers typed questions (noul, choice, score) about a state, with probabilities instead of
// text. The api is the TypeSafe "System One" one, and it is kept as is from the caller to the provider: the
// gateway only reads what it needs to route, bill and audit the call.

case class DecisionResponseMetadataUsage(input: Long, output: Long) {
  def total: Long = input + output
  def json: JsObject = Json.obj("input_tokens" -> input, "output_tokens" -> output)
}

object DecisionResponseMetadataUsage {
  val empty: DecisionResponseMetadataUsage = DecisionResponseMetadataUsage(0L, 0L)
  // `input_tokens` / `output_tokens` is the System One usage, a server built on an OpenAI one may keep its names
  def fromJson(usage: JsValue): DecisionResponseMetadataUsage = DecisionResponseMetadataUsage(
    input = usage.select("input_tokens").asOpt[Long].orElse(usage.select("prompt_tokens").asOpt[Long]).getOrElse(0L).max(0L),
    output = usage.select("output_tokens").asOpt[Long].orElse(usage.select("completion_tokens").asOpt[Long]).getOrElse(0L).max(0L),
  )
}

case class DecisionResponseMetadata(
  usage: DecisionResponseMetadataUsage,
  rateLimit: ChatResponseMetadataRateLimit = ChatResponseMetadataRateLimit.empty,
  impacts: Option[ImpactsOutput] = None,
  costs: Option[CostsOutput] = None,
  // the cost the provider itself reported for the call (OpenRouter `usage.cost`)
  providerCosts: Option[CostsOutput] = None,
  // the call was served by a text provider, which billed and audited it (llm emulation)
  delegated: Boolean = false,
)

case class DecisionResponse(model: String, answers: JsObject, metadata: DecisionResponseMetadata, raw: JsObject = Json.obj()) {
  // the System One body, with whatever the provider adds to the contract (`id`, `provider`, `usage.cost`)
  def toJson(env: Env): JsObject = {
    val usage = raw.select("usage").asOpt[JsObject].getOrElse(Json.obj()) ++ metadata.usage.json
    withExtras(raw ++ Json.obj("model" -> model, "answers" -> answers, "usage" -> usage), env)
  }

  // what the gateway adds to a decision, whatever the format it is given back in: its footprint and its cost
  def withExtras(body: JsObject, env: Env): JsObject = body.applyOnWithOpt(metadata.impacts) {
    case (obj, impacts) => obj ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
  }.applyOnWithOpt(metadata.costs) {
    case (obj, costs) => obj ++ Json.obj("costs" -> costs.json)
  }
}

case class DecisionModelClientInputOptions(
  state: JsValue,
  questions: JsObject,
  model: Option[String] = None,
  // the request in the decisions api of OpenAI, as the caller wrote it, when that is the api it was asked with:
  // an OpenAI server is given it as it is, the others read `state` and `questions`, made of it
  openai: Option[JsObject] = None,
  // the System One request as the caller wrote it, when its pictures were TypeSafe assets, which the internal
  // format (`images`) cannot place where the caller put them: a TypeSafe server is given them back as they were
  systemOne: Option[JsObject] = None,
  // the `TypeSafe-Danger-Zone-*` headers of the caller (long context, ...), which only a TypeSafe server is given
  dangerZone: Map[String, String] = Map.empty,
) {
  def json: JsValue = DecisionModelClientInputOptions.format.writes(this)
}

object DecisionModelClientInputOptions {
  val format = new Format[DecisionModelClientInputOptions] {
    override def reads(json: JsValue): JsResult[DecisionModelClientInputOptions] = Try {
      DecisionModelClientInputOptions(
        state = json.select("state").asOpt[JsValue].getOrElse(JsNull),
        questions = json.select("questions").asOpt[JsObject].getOrElse(Json.obj()),
        model = json.select("model").asOptString.map(_.trim).filter(_.nonEmpty),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: DecisionModelClientInputOptions): JsValue = Json.obj(
      "state" -> o.state,
      "questions" -> o.questions,
    ).applyOnWithOpt(o.model) {
      case (obj, model) => obj ++ Json.obj("model" -> model)
    }
  }
}

object DecisionRequests {

  val Noul = "noul"
  val Choice = "choice"
  val Score = "score"
  val knownTypes: Set[String] = Set(Noul, Choice, Score)
  // where something is in a picture (Jev 1.14): only TypeSafe answers it, the gateway leaves it to the provider
  val Box = "box"
  // the answer to a question a model would not answer (OpenAI says so): the other questions are answered all the same
  val Refusal = "refusal"

  private def issue(kind: String, message: String, loc: String*): JsObject =
    Json.obj("type" -> kind, "loc" -> ("body" +: loc), "msg" -> message)

  /**
   * What is wrong with a System One request, in the shape TypeSafe reports it. Only the structure every server
   * expects is checked: the question types and their limits belong to the provider, so a type it adds later is
   * not refused here. `strict` is for the llm emulation, which can only compute the types it knows.
   */
  def issues(body: JsValue, strict: Boolean = false): Seq[JsObject] = body match {
    case obj: JsObject =>
      val state = obj.value.get("state") match {
        case None | Some(JsNull) => Seq(issue("missing", "Field required", "state"))
        case _ => Seq.empty
      }
      val questions = obj.value.get("questions") match {
        case None | Some(JsNull) => Seq(issue("missing", "Field required", "questions"))
        case Some(JsObject(fields)) if fields.isEmpty => Seq(issue("too_short", "At least one question is required", "questions"))
        case Some(JsObject(fields)) => fields.toSeq.flatMap {
          case (name, question: JsObject) => questionIssues(name, question, strict)
          case (name, _) => Seq(issue("dict_type", "Input should be a valid dictionary", "questions", name))
        }
        case Some(_) => Seq(issue("dict_type", "Input should be a valid dictionary", "questions"))
      }
      state ++ questions
    case _ => Seq(issue("dict_type", "Input should be a valid dictionary"))
  }

  private def questionIssues(name: String, question: JsObject, strict: Boolean): Seq[JsObject] = {
    val kind = question.select("type").asOptString
    val typed = kind match {
      case None => Seq(issue("missing", "Field required", "questions", name, "type"))
      case Some(t) if strict && !knownTypes.contains(t) => Seq(issue("literal_error", s"Input should be ${knownTypes.toSeq.sorted.mkString(", ")}", "questions", name, "type"))
      case _ => Seq.empty
    }
    val instructed = question.value.get("instructions") match {
      case None | Some(JsNull) => Seq(issue("missing", "Field required", "questions", name, "instructions"))
      case _ => Seq.empty
    }
    val criteria = if (!strict) Seq.empty else (kind, question.value.get("criteria")) match {
      case (Some(Choice), Some(JsObject(options))) if options.size >= 2 => Seq.empty
      case (Some(Choice), _) => Seq(issue("too_short", "A choice needs at least two options", "questions", name, "criteria"))
      case (Some(Score), Some(JsArray(levels))) if levels.size >= 2 && levels.size <= 10 => Seq.empty
      case (Some(Score), _) => Seq(issue("too_short", "A score needs two to ten levels", "questions", name, "criteria"))
      case _ => Seq.empty
    }
    typed ++ instructed ++ criteria
  }
}

/**
 * The pictures of a decision. Inside the gateway they are the `images` of the request, the way Cloudflare takes
 * them and shows them to the model before the state: data urls, a `{content_type, base64}` object or a bare base64
 * being read too. TypeSafe has its own way since Jev 1.14: `assets`, named by references the caller writes where
 * each picture goes (state, instructions, criteria). A request with assets is read in the internal format, and a
 * TypeSafe server is given them back as they were written (`DecisionModelClientInputOptions.systemOne`).
 */
object DecisionImages {

  // what TypeSafe asks for any request showing it a picture or asking a box question
  val ImagesHeader = "TypeSafe-Danger-Zone-Images"
  val DangerZonePrefix = "typesafe-danger-zone-"

  final case class Picture(mediaType: String, base64: String) {
    def dataUrl: String = s"data:${mediaType};base64,${base64}"
  }

  // the formats of a TypeSafe asset, and their media types
  private val formats: Map[String, String] = Map("png" -> "image/png", "jpg" -> "image/jpeg", "jpeg" -> "image/jpeg")

  // the format of a TypeSafe asset of this media type
  def formatOf(mediaType: String): Option[String] = mediaType.toLowerCase match {
    case "image/png" => "png".some
    case "image/jpeg" | "image/jpg" => "jpeg".some
    case _ => None
  }

  private def invalid(message: String): JsValue = DecisionErrors.gateway(400, "invalid_request_error", message)

  def has(body: JsObject): Boolean = body.select("images").asOpt[JsArray].exists(_.value.nonEmpty)

  // a picture given by the address it is at: the gateway never fetches one, OpenAI does, Cloudflare and TypeSafe do not
  def isLink(url: String): Boolean = url.regionMatches(true, 0, "http://", 0, 7) || url.regionMatches(true, 0, "https://", 0, 8)

  def hasLinks(body: JsObject): Boolean = body.select("images").asOpt[Seq[JsValue]].exists(_.exists {
    case JsString(url) => isLink(url)
    case _ => false
  })

  def hasAssets(body: JsObject): Boolean = body.select("assets").asOpt[JsObject].exists(_.value.nonEmpty)

  def hasBox(body: JsObject): Boolean =
    body.select("questions").asOpt[JsObject].exists(_.values.exists(_.select("type").asOptString.contains(DecisionRequests.Box)))

  def dangerZoneOf(headers: Map[String, String]): Map[String, String] = headers.filter(_._1.toLowerCase.startsWith(DangerZonePrefix))

  // what a picture is, from its first bytes: a bare base64 says nothing else
  def mediaTypeOf(base64: String): Option[String] = {
    if (base64.startsWith("iVBORw0KGgo")) "image/png".some
    else if (base64.startsWith("/9j/")) "image/jpeg".some
    else if (base64.startsWith("R0lGOD")) "image/gif".some
    else if (base64.startsWith("UklGR")) "image/webp".some
    else None
  }

  def pictureOf(value: JsValue): Option[Picture] = value match {
    case JsString(url) if url.regionMatches(true, 0, "data:", 0, 5) =>
      val comma = url.indexOf(',')
      val meta = if (comma > 5) url.substring(5, comma).split(";").map(_.trim).toSeq else Seq.empty
      if (comma < 0 || !meta.exists(_.equalsIgnoreCase("base64"))) None
      else {
        val base64 = url.substring(comma + 1).filterNot(_.isWhitespace)
        meta.headOption.filter(_.contains("/")).map(_.toLowerCase).orElse(mediaTypeOf(base64)).map(Picture(_, base64))
      }
    case JsString(base64) => mediaTypeOf(base64).map(Picture(_, base64.filterNot(_.isWhitespace)))
    case obj: JsObject => obj.select("base64").asOptString.map(_.filterNot(_.isWhitespace)).flatMap { base64 =>
      obj.select("content_type").asOptString.map(_.toLowerCase).orElse(mediaTypeOf(base64)).map(Picture(_, base64))
    }
    case _ => None
  }

  /**
   * The pictures of `body` the way TypeSafe takes them: assets, whose references go before the state, where the
   * internal format shows them (the state becomes `[<reference>, ..., <state>]`).
   */
  def toAssets(body: JsObject): Either[JsValue, JsObject] = {
    val images = body.select("images").asOpt[Seq[JsValue]].getOrElse(Seq.empty)
    images.zipWithIndex.foldLeft[Either[JsValue, Seq[(String, JsValue)]]](Right(Seq.empty)) {
      case (Right(_), (JsString(url), idx)) if isLink(url) => Left(invalid(s"image ${idx + 1} is a link: TypeSafe takes the picture itself, as a data URL"))
      case (Right(acc), (image, idx)) => pictureOf(image).flatMap(p => formatOf(p.mediaType).map(f => (p, f))) match {
        case None => Left(invalid(s"image ${idx + 1} is not a PNG or JPEG image, the only ones TypeSafe takes"))
        case Some((picture, format)) =>
          Right(acc :+ (java.util.UUID.randomUUID().toString -> Json.obj("type" -> "image", "data_base64" -> picture.base64, "format" -> format)))
      }
      case (left, _) => left
    }.map {
      case assets if assets.isEmpty => body - "images"
      case assets =>
        val state = body.select("state").asOpt[JsValue].getOrElse(JsNull)
        val written = body.select("assets").asOpt[JsObject].getOrElse(Json.obj())
        (body - "images") ++ Json.obj("state" -> JsArray(assets.map(a => JsString(a._1)) :+ state), "assets" -> (written ++ JsObject(assets)))
    }
  }

  private def assetOf(ref: String, asset: JsValue): Either[JsValue, Picture] = asset match {
    case obj: JsObject if obj.select("type").asOptString.exists(_ != "image") => Left(invalid(s"the asset '${ref}' is not an image"))
    case obj: JsObject => (obj.select("data_base64").asOptString, obj.select("format").asOptString.map(_.toLowerCase)) match {
      case (None, _) if obj.select("part").isDefined => Left(invalid(s"the part of the asset '${ref}' is not in the request"))
      case (None, _) => Left(invalid(s"the asset '${ref}' has no 'data_base64'"))
      case (Some(base64), Some(format)) => formats.get(format).map(Picture(_, base64)).toRight(invalid(s"the format of the asset '${ref}' is png, jpg or jpeg"))
      case (Some(_), None) => Left(invalid(s"the asset '${ref}' has no 'format'"))
    }
    case _ => Left(invalid(s"the asset '${ref}' is not an object"))
  }

  private def strings(value: JsValue): Seq[String] = value match {
    case JsString(str) => Seq(str)
    case JsArray(values) => values.toSeq.flatMap(strings)
    case JsObject(fields) => fields.values.toSeq.flatMap(strings)
    case _ => Seq.empty
  }

  // a reference is the whole value or a piece of a text, read from the left, the longest first; keys are names, never pictures
  private def replaced(value: JsValue, labels: Seq[(String, String)]): JsValue = value match {
    case JsString(str) => labels.find(_._1 == str) match {
      case Some((_, label)) => JsString(label)
      case None =>
        val sb = new StringBuilder
        var i = 0
        while (i < str.length) {
          labels.find { case (ref, _) => str.startsWith(ref, i) } match {
            case Some((ref, label)) => sb.append(label); i += ref.length
            case None => sb.append(str.charAt(i)); i += 1
          }
        }
        JsString(sb.toString)
    }
    case JsArray(values) => JsArray(values.map(replaced(_, labels)))
    case JsObject(fields) => JsObject(fields.map { case (k, v) => k -> replaced(v, labels) })
    case other => other
  }

  /**
   * A request with TypeSafe assets in the internal format: the assets become `images`, in their order, and each
   * reference, wherever the caller wrote it, the name of its picture (`[image 2]`). An asset nothing refers to is
   * refused, as TypeSafe refuses it.
   */
  def fromAssets(body: JsObject): Either[JsValue, JsObject] = body.select("assets").asOpt[JsValue] match {
    case None | Some(JsNull) => Right(body)
    case Some(JsObject(fields)) if fields.isEmpty => Right(body - "assets")
    case Some(JsObject(fields)) =>
      val state = body.select("state").asOpt[JsValue].getOrElse(JsNull)
      val questions = body.select("questions").asOpt[JsValue].getOrElse(JsNull)
      val texts = strings(state) ++ strings(questions)
      fields.toSeq.foldLeft[Either[JsValue, Seq[(String, Picture)]]](Right(Seq.empty)) {
        case (Right(_), (ref, _)) if ref.trim.isEmpty => Left(invalid("a reference cannot be empty"))
        case (Right(_), (ref, _)) if !texts.exists(_.contains(ref)) => Left(invalid(s"the asset '${ref}' is not referenced"))
        case (Right(acc), (ref, asset)) => assetOf(ref, asset).map(p => acc :+ (ref -> p))
        case (left, _) => left
      }.map { pictures =>
        val images = body.select("images").asOpt[Seq[JsValue]].getOrElse(Seq.empty)
        val labels = pictures.zipWithIndex.map { case ((ref, _), i) => ref -> s"[image ${images.size + i + 1}]" }.sortBy(-_._1.length)
        (body - "assets") ++ Json.obj(
          "state" -> replaced(state, labels),
          "questions" -> replaced(questions, labels),
          "images" -> (images ++ pictures.map(p => JsString(p._2.dataUrl))),
        )
      }
    case Some(_) => Left(invalid("'assets' must be an object"))
  }
}

/**
 * The errors of a decision call. Clients and decorators keep the `Either[JsValue, _]` of every other model
 * type, so the shared helpers (model restrictions, required costs, budgets, metrics, analytics) apply as is.
 * An error that carries an http answer is `{"status", "body", "retry_after"}`: the plugins give it back
 * untouched, which is what lets a TypeSafe sdk retry a 429 or a 529 the way it would against the provider.
 */
object DecisionErrors {

  sealed trait Kind
  object Kind {
    case class Upstream(status: Int, body: JsValue, retryAfter: Option[String]) extends Kind
    case class Budget(message: String) extends Kind
    case object Denied extends Kind
    case class NotBillable(message: String) extends Kind
    case class Other(error: JsValue) extends Kind
  }

  def upstream(status: Int, body: JsValue, retryAfter: Option[String] = None): JsValue =
    Json.obj("status" -> status, "body" -> body).applyOnWithOpt(retryAfter) {
      case (obj, value) => obj ++ Json.obj("retry_after" -> value)
    }

  // the error envelope of the TypeSafe api
  def detail(errorType: String, message: String): JsObject =
    Json.obj("detail" -> Json.obj("error_type" -> errorType, "message" -> message))

  def gateway(status: Int, errorType: String, message: String): JsValue = upstream(status, detail(errorType, message))

  def invalid(issues: Seq[JsObject]): JsValue = upstream(422, Json.obj("detail" -> JsArray(issues)))

  def classify(err: JsValue): Kind = {
    if (err.select("budget_exceeded").asOpt[Boolean].contains(true)) {
      Kind.Budget(err.select("error").asOptString.getOrElse("budget exceeded"))
    } else if (err.select("rate_limit_exceeded").asOpt[Boolean].contains(true)) {
      // a limit of the gateway on this model: a 429 like the one of a provider, another model may take over
      Kind.Upstream(429, detail("rate_limit_exceeded", err.select("error").asOptString.getOrElse("rate limit exceeded")), err.select("retry_after").asOptString)
    } else if (ModelConstraints.isDenied(err)) {
      Kind.Denied
    } else err.select("error").asOptString match {
      case Some(message) if message == RequiredCosts.errorMessage || message == RequiredCosts.unbillableMessage => Kind.NotBillable(message)
      case _ => (err.select("status").asOpt[Int], err.select("body").asOpt[JsValue]) match {
        case (Some(status), Some(body)) => Kind.Upstream(status, body, err.select("retry_after").asOptString)
        case _ => Kind.Other(err)
      }
    }
  }

  // a technical failure: the request was fine, another model may well answer it
  def retryable(err: JsValue): Boolean = classify(err) match {
    case Kind.Upstream(status, _, _) => status == 408 || status == 429 || status >= 500
    case _ => false
  }
}

/**
 * The error of a chat call, and the status the caller gets for it (issue #247). What a provider answers with an error
 * status is kept with that status and its Retry-After, in the envelope of `DecisionErrors.upstream`
 * (`{status, body, retry_after}`, built by `ProviderHelpers.wrapResponse` / `wrapStreamResponse`), so that a caller
 * can tell its own mistakes from the failures of the provider.
 */
object ChatErrors {

  def upstream(status: Int, body: JsValue, retryAfter: Option[String]): JsValue = DecisionErrors.upstream(status, body, retryAfter)

  // The credentials, the account and the servers of the provider are the ones of the gateway: the caller can not fix
  // them, it is a 502. A 429 goes back as it is, a client knows how to wait, and the other 4xx are the mistakes of the
  // request (a prompt larger than the context window, an unknown parameter...), the caller's ones
  def callerStatus(providerStatus: Int): Int = providerStatus match {
    case 401 | 402 | 403 | 407 => 502
    case status if status >= 400 && status < 500 => status
    case _ => 502
  }

  final case class Answer(status: Int, body: JsValue, retryAfter: Option[String])

  /**
   * How a chat error is answered. What the provider answered goes back as it answered it, with `callerStatus`, its
   * text in the envelope when it is not json. An error of the gateway that tells its status (no target available,
   * a first token too late, a rate limit) is answered with it, any other one with a 400.
   */
  def answer(err: JsValue): Answer = (err.select("status").asOpt[Int], err.select("body").asOpt[JsValue]) match {
    case (Some(status), Some(body)) =>
      val shown = body match {
        case _: JsObject | _: JsArray => body
        case _ => err
      }
      Answer(callerStatus(status), shown, err.select("retry_after").asOptString)
    case (Some(status), None) if status >= 400 && status < 600 => Answer(status, err, err.select("retry_after").asOptString)
    case _ => Answer(400, err, None)
  }
}

/**
 * The answers of a decision model computed from probabilities, with the formulas TypeSafe documents: the
 * confidence of a choice is how far its best option sits above an even split, the one of a score how tightly
 * the probabilities gather around the most likely level. A noul has no confidence, its probability is the answer.
 */
object DecisionAnswers {

  private def rounded(value: Double): JsNumber = JsNumber(BigDecimal(value).setScale(4, BigDecimal.RoundingMode.HALF_UP))

  private def clamped(value: Double): Double = if (value.isNaN || value < 0.0) 0.0 else if (value > 1.0) 1.0 else value

  // probabilities as a model states them: kept positive and summing to one, an empty statement being an even split
  def normalized(values: Seq[Double]): Seq[Double] = {
    val positive = values.map(v => if (v.isNaN || v.isInfinite || v < 0.0) 0.0 else v)
    val sum = positive.sum
    if (positive.isEmpty) positive else if (sum <= 0.0) positive.map(_ => 1.0 / positive.size) else positive.map(_ / sum)
  }

  def noul(probability: Double): JsObject = Json.obj("type" -> DecisionRequests.Noul, "noul" -> rounded(clamped(probability)))

  val refusal: JsObject = Json.obj("type" -> DecisionRequests.Refusal)

  def isRefusal(answer: JsValue): Boolean = answer.select("type").asOptString.contains(DecisionRequests.Refusal)

  def choice(options: Seq[(String, Double)]): JsObject = {
    val names = options.map(_._1)
    val probabilities = normalized(options.map(_._2))
    val n = probabilities.size
    val best = probabilities.indexOf(probabilities.max)
    val even = 1.0 / n
    val confidence = if (n < 2) 1.0 else ((probabilities(best) - even) / (1.0 - even)).max(0.0)
    Json.obj(
      "type" -> DecisionRequests.Choice,
      "choice" -> names(best),
      "confidence" -> rounded(confidence),
      "probabilities" -> JsObject(names.zip(probabilities).map { case (name, p) => name -> rounded(p) }),
    )
  }

  def score(levels: Seq[JsValue], stated: Seq[Double]): JsObject = {
    val probabilities = normalized(stated)
    val n = probabilities.size
    val peak = probabilities.indexOf(probabilities.max)
    val spread = probabilities.zipWithIndex.map { case (p, i) => p * math.abs(i - peak) }.sum
    val evenSpread = (0 until n).map(i => math.abs(i - peak)).sum.toDouble / n
    val confidence = if (evenSpread <= 0.0) 1.0 else (1.0 - spread / evenSpread).max(0.0)
    Json.obj(
      "type" -> DecisionRequests.Score,
      "score" -> rounded(probabilities.zipWithIndex.map { case (p, i) => p * i }.sum),
      "confidence" -> rounded(confidence),
      "legend" -> JsObject(levels.zipWithIndex.map { case (level, i) => i.toString -> level }),
      "probabilities" -> JsObject(probabilities.zipWithIndex.map { case (p, i) => i.toString -> rounded(p) }),
    )
  }
}

trait DecisionModelClient {
  def decide(opts: DecisionModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, DecisionResponse]]
}

object DecisionModelClient {
  val ApiUsageKey = TypedKey[DecisionResponseMetadata]("otoroshi-extensions.cloud-apim.ai.llm.decision.ApiUsage")
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                             Audio generation and transcription                                 ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
case class AudioTranscriptionResponse(transcribedText: String, metadata: AudioTranscriptionResponseMetadata) {
  def toOpenAiJson(env: Env): JsValue = {
    Json.obj(
      "text" -> transcribedText,
    ) ++ metadata.toOpenAiJson(env)
  }
}

case class AudioTranscriptionResponseMetadata(usage: AudioTranscriptionResponseMetadataUsage, rateLimit: ChatResponseMetadataRateLimit, impacts: Option[ImpactsOutput] = None, costs: Option[CostsOutput] = None) {
  def toOpenAiJson(env: Env): JsObject = Json.obj(
    "usage" -> usage.toOpenAiJson,
    "rate_limit" -> rateLimit.json
  ).applyOnWithOpt(impacts) {
    case (obj, impacts) => obj ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
  }.applyOnWithOpt(costs) {
    case (obj, costs) => obj ++ Json.obj("costs" -> costs.json)
  }
}

object AudioTranscriptionResponseMetadata {
  def empty: AudioTranscriptionResponseMetadata = AudioTranscriptionResponseMetadata(
    usage = AudioTranscriptionResponseMetadataUsage.empty,
    rateLimit = ChatResponseMetadataRateLimit.empty,
    impacts = None, costs = None
  )
  def fromOpenAiResponse(raw: JsObject, headers: Map[String, String]): AudioTranscriptionResponseMetadata = {
    AudioTranscriptionResponseMetadata(
      usage = AudioTranscriptionResponseMetadataUsage(
        input = raw.select("usage").select("input_tokens").asOptLong.getOrElse(0L),
        output = raw.select("usage").select("output_tokens").asOptLong.getOrElse(0L),
        total = raw.select("usage").select("total_tokens").asOptLong.getOrElse(0L),
        input_details = raw.select("usage").select("total_tokens").asOpt[Map[String, Long]].getOrElse(Map.empty),
      ),
      rateLimit = ChatResponseMetadataRateLimit(
        requestsLimit = headers.getIgnoreCase("x-ratelimit-limit-requests").map(_.toLong).getOrElse(-1L),
        requestsRemaining = headers.getIgnoreCase("x-ratelimit-remaining-requests").map(_.toLong).getOrElse(-1L),
        tokensLimit = headers.getIgnoreCase("x-ratelimit-limit-tokens").map(_.toLong).getOrElse(-1L),
        tokensRemaining = headers.getIgnoreCase("x-ratelimit-remaining-tokens").map(_.toLong).getOrElse(-1L),
      ),
      impacts = None,
      costs = None
    )
  }
}

object AudioTranscriptionResponseMetadataUsage {
  val empty: AudioTranscriptionResponseMetadataUsage = AudioTranscriptionResponseMetadataUsage(
    input = 0L, output = 0L, total = 0L, input_details = Map.empty
  )
}

case class AudioTranscriptionResponseMetadataUsage(input: Long, output: Long, total: Long, input_details: Map[String, Long]) {
  def toOpenAiJson: JsObject = Json.obj(
    "type" -> "tokens",
    "input_tokens" -> input,
    "input_token_details" -> input_details,
    "output_tokens" -> output,
    "total_tokens" -> input,
  )
}

case class AudioGenVoice(
  voiceId: String,
  voiceName: String
){
  def toJson: JsValue = {
    Json.obj(
      "voice_id" -> voiceId,
      "voice_name" -> voiceName
    )
  }
}

case class AudioGenModel(
                          modelId: String,
                          modelName: String
                        ){
  def toJson: JsValue = {
    Json.obj(
      "model_id" -> modelId,
      "model_name" -> modelName
    )
  }
}

case class AudioModelClientTextToSpeechInputOptions(
  input: String,
  model: Option[String] = None,
  voice: Option[String] = None,
  instructions: Option[String] = None,
  responseFormat: Option[String] = None,
  speed: Option[Double] = None
) {
  def json: JsValue = AudioModelClientTextToSpeechInputOptions.format.writes(this)
}

object AudioModelClientTextToSpeechInputOptions {
  val format = new Format[AudioModelClientTextToSpeechInputOptions] {
    override def reads(json: JsValue): JsResult[AudioModelClientTextToSpeechInputOptions] = Try {
      AudioModelClientTextToSpeechInputOptions(
        input = json.select("input").asString,
        model = json.select("model").asOptString,
        voice = json.select("voice").asOptString,
        instructions = json.select("instructions").asOptString,
        responseFormat = json.select("response_format").asOptString,
        speed = json.select("speed").asOpt[Double],
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: AudioModelClientTextToSpeechInputOptions): JsValue = Json.obj(
      "input" -> o.input
    ).applyOnWithOpt(o.model) {
      case (obj, model) => obj ++ Json.obj("model" -> model)
    }.applyOnWithOpt(o.voice) {
      case (obj, voice) => obj ++ Json.obj("voice" -> voice)
    }.applyOnWithOpt(o.instructions) {
      case (obj, instructions) => obj ++ Json.obj("instructions" -> instructions)
    }.applyOnWithOpt(o.responseFormat) {
      case (obj, responseFormat) => obj ++ Json.obj("response_format" -> responseFormat)
    }.applyOnWithOpt(o.speed) {
      case (obj, speed) => obj ++ Json.obj("speed" -> speed)
    }
  }
}

case class AudioModelClientSpeechToTextInputOptions(
  file: Source[ByteString, ?],
  fileName: Option[String],
  fileContentType: String,
  fileLength: Long,
  model: Option[String] = None,
  language: Option[String] = None,
  prompt: Option[String] = None,
  responseFormat: Option[String] = None,
  temperature: Option[Double] = None
) {
  def json: JsValue = AudioModelClientSpeechToTextInputOptions.format.writes(this)
}

object AudioModelClientSpeechToTextInputOptions {
  val format = new Format[AudioModelClientSpeechToTextInputOptions] {
    override def reads(json: JsValue): JsResult[AudioModelClientSpeechToTextInputOptions] = Try {
      AudioModelClientSpeechToTextInputOptions(
        file = Source.empty,
        fileContentType = "",
        fileLength = 0L,
        fileName = None,
        model = json.select("model").asOptString,
        language = json.select("language").asOptString,
        prompt = json.select("prompt").asOptString,
        responseFormat = json.select("response_format").asOptString,
        temperature = json.select("temperature").asOpt[Double],
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: AudioModelClientSpeechToTextInputOptions): JsValue = Json.obj()
      .applyOnWithOpt(o.language) {
        case (obj, language) => obj ++ Json.obj("language" -> language)
      }.applyOnWithOpt(o.model) {
        case (obj, model) => obj ++ Json.obj("model" -> model)
      }.applyOnWithOpt(o.prompt) {
        case (obj, prompt) => obj ++ Json.obj("prompt" -> prompt)
      }.applyOnWithOpt(o.responseFormat) {
        case (obj, responseFormat) => obj ++ Json.obj("response_format" -> responseFormat)
      }.applyOnWithOpt(o.temperature) {
        case (obj, temperature) => obj ++ Json.obj("temperature" -> temperature)
      }
  }
}


case class AudioModelClientTranslationInputOptions(
  file: Source[ByteString, ?],
  fileName: Option[String],
  fileContentType: String,
  fileLength: Long,
  model: Option[String] = None,
  prompt: Option[String] = None,
  responseFormat: Option[String] = None,
  temperature: Option[Double] = None
) {
  def json: JsValue = AudioModelClientTranslationInputOptions.format.writes(this)
}

object AudioModelClientTranslationInputOptions {
  val format = new Format[AudioModelClientTranslationInputOptions] {
    override def reads(json: JsValue): JsResult[AudioModelClientTranslationInputOptions] = Try {
      AudioModelClientTranslationInputOptions(
        file = Source.empty,
        fileContentType = "",
        fileLength = 0L,
        fileName = None,
        model = json.select("model").asOptString,
        prompt = json.select("voice").asOptString,
        responseFormat = json.select("response_format").asOptString,
        temperature = json.select("temperature").asOpt[Double],
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: AudioModelClientTranslationInputOptions): JsValue = Json.obj()
      .applyOnWithOpt(o.model) {
        case (obj, model) => obj ++ Json.obj("model" -> model)
      }.applyOnWithOpt(o.prompt) {
        case (obj, prompt) => obj ++ Json.obj("prompt" -> prompt)
      }.applyOnWithOpt(o.responseFormat) {
        case (obj, responseFormat) => obj ++ Json.obj("response_format" -> responseFormat)
      }.applyOnWithOpt(o.temperature) {
        case (obj, temperature) => obj ++ Json.obj("temperature" -> temperature)
      }
  }
}

trait AudioModelClient {

  def supportsTts: Boolean
  def supportsStt: Boolean
  def supportsTranslation: Boolean

  def translate(options: AudioModelClientTranslationInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, AudioTranscriptionResponse]] = {
    Left(Json.obj("error" -> "audio translation not supported")).vfuture
  }
  def speechToText(options: AudioModelClientSpeechToTextInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, AudioTranscriptionResponse]] = {
    Left(Json.obj("error" -> "speech to text not supported")).vfuture
  }
  def textToSpeech(options: AudioModelClientTextToSpeechInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, (Source[ByteString, ?], String)]] = {
    Left(Json.obj("error" -> "text to speech not supported")).vfuture
  }
  def listModels(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[AudioGenModel]]] = Left(Json.obj("error" -> "models list not supported")).vfuture
  def listVoices(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[AudioGenVoice]]] = Left(Json.obj("error" -> "voices list not supported")).vfuture
}

object AudioModelClient {
  val ApiUsageKey = TypedKey[AudioTranscriptionResponseMetadata]("otoroshi-extensions.cloud-apim.ai.llm.audio.ApiUsage")
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                              OCR                                               ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class OcrGenModel(modelId: String, modelName: String) {
  def toJson: JsValue = Json.obj("model_id" -> modelId, "model_name" -> modelName)
}

// Unified OCR input. The document can be provided as raw bytes (multipart upload or inline base64) or as a remote url.
// The format reads a Mistral-inspired body: { model, document: { type, document_url | image_url } }, and also accepts
// flat fields (document_url, image_url, image_base64, document_base64, url).
case class OcrModelClientInputOptions(
  bytes: Option[ByteString] = None,
  url: Option[String] = None,
  fileName: Option[String] = None,
  fileContentType: Option[String] = None,
  model: Option[String] = None,
  pages: Option[Seq[Int]] = None,
) {
  def json: JsValue = OcrModelClientInputOptions.format.writes(this)
}

object OcrModelClientInputOptions {

  private def dataUrlToBytes(s: String): Option[(ByteString, Option[String])] = {
    if (s.startsWith("data:") && s.contains("base64,")) {
      val base = s.substring("data:".length)
      val media = base.split(";").headOption.filter(_.nonEmpty)
      val b64 = base.split("base64,").lift(1).getOrElse("")
      Some((b64.byteString.decodeBase64, media))
    } else None
  }

  // returns (bytes, url, contentType)
  def resolveDocument(json: JsValue): (Option[ByteString], Option[String], Option[String]) = {
    val doc = json.select("document").asOpt[JsObject]
    val urlCandidate: Option[String] = doc.flatMap { d =>
      d.select("document_url").asOptString
        .orElse(d.select("image_url").asOptString)
        .orElse(d.at("image_url.url").asOptString)
        .orElse(d.select("url").asOptString)
    }.orElse(json.select("document_url").asOptString)
      .orElse(json.select("image_url").asOptString)
      .orElse(json.at("image_url.url").asOptString)
      .orElse(json.select("url").asOptString)
    val base64Candidate: Option[String] = json.select("document_base64").asOptString
      .orElse(json.select("image_base64").asOptString)
      .orElse(doc.flatMap(_.select("document_base64").asOptString))
      .orElse(doc.flatMap(_.select("image_base64").asOptString))
    base64Candidate match {
      case Some(b64) => (Some(b64.byteString.decodeBase64), None, None)
      case None => urlCandidate match {
        case Some(u) => dataUrlToBytes(u) match {
          case Some((bytes, ct)) => (Some(bytes), None, ct)
          case None => (None, Some(u), None)
        }
        case None => (None, None, None)
      }
    }
  }

  val format = new Format[OcrModelClientInputOptions] {
    override def reads(json: JsValue): JsResult[OcrModelClientInputOptions] = Try {
      val (bytes, url, ct) = resolveDocument(json)
      OcrModelClientInputOptions(
        bytes = bytes,
        url = url,
        fileName = json.select("filename").asOptString.orElse(json.select("fileName").asOptString),
        fileContentType = json.select("content_type").asOptString.orElse(json.select("fileContentType").asOptString).orElse(ct),
        model = json.select("model").asOptString,
        pages = json.select("pages").asOpt[Seq[Int]],
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
    override def writes(o: OcrModelClientInputOptions): JsValue = Json.obj()
      .applyOnWithOpt(o.model) { case (obj, m) => obj ++ Json.obj("model" -> m) }
      .applyOnWithOpt(o.url) { case (obj, u) => obj ++ Json.obj("document_url" -> u) }
      .applyOnWithOpt(o.pages) { case (obj, p) => obj ++ Json.obj("pages" -> p) }
  }
}

case class OcrModelClientResultPage(index: Int, markdown: String) {
  def json: JsValue = Json.obj("index" -> index, "markdown" -> markdown)
}

object OcrModelClientResultUsage {
  val empty: OcrModelClientResultUsage = OcrModelClientResultUsage(0, None)
}

case class OcrModelClientResultUsage(pagesProcessed: Int, docSizeBytes: Option[Long]) {
  def json: JsValue = Json.obj("pages_processed" -> pagesProcessed).applyOnWithOpt(docSizeBytes) {
    case (obj, s) => obj ++ Json.obj("doc_size_bytes" -> s)
  }
}

case class OcrModelClientResponse(model: String, text: String, pages: Seq[OcrModelClientResultPage], usage: OcrModelClientResultUsage) {
  def toJson: JsValue = Json.obj(
    "model" -> model,
    "text" -> text,
    "pages" -> JsArray(pages.map(_.json)),
    "usage_info" -> usage.json,
  )
}

trait OcrModelClient {
  def supportsOcr: Boolean = true
  def ocr(options: OcrModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, OcrModelClientResponse]]
  def listModels(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[OcrGenModel]]] = Left(Json.obj("error" -> "models list not supported")).vfuture
}

object OcrModelClient {
  val ApiUsageKey = TypedKey[OcrModelClientResultUsage]("otoroshi-extensions.cloud-apim.ai.ocr.ApiUsage")
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                        Search Engine                                           ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

// Unified web search input. `query` is the only mandatory field. The reads is tolerant and accepts a few aliases
// (q, count, maxResults, locale, ...) so the same payload works whatever the provider behind the entity.
case class SearchEngineSearchOptions(
  query: String,
  maxResults: Option[Int] = None,
  offset: Option[Int] = None,
  market: Option[String] = None,        // locale / market, e.g. "fr-FR"
  safeSearch: Option[String] = None,    // off | moderate | strict
  includeDomains: Seq[String] = Seq.empty,
  excludeDomains: Seq[String] = Seq.empty,
  raw: JsObject = Json.obj()            // passthrough for provider specific params
) {
  def json: JsValue = SearchEngineSearchOptions.format.writes(this)
}

object SearchEngineSearchOptions {
  val format = new Format[SearchEngineSearchOptions] {
    override def reads(json: JsValue): JsResult[SearchEngineSearchOptions] = Try {
      SearchEngineSearchOptions(
        query = json.select("query").asOptString.orElse(json.select("q").asOptString).getOrElse(""),
        maxResults = json.select("max_results").asOpt[Int].orElse(json.select("maxResults").asOpt[Int]).orElse(json.select("count").asOpt[Int]),
        offset = json.select("offset").asOpt[Int],
        market = json.select("market").asOptString.orElse(json.select("locale").asOptString),
        safeSearch = json.select("safe_search").asOptString.orElse(json.select("safesearch").asOptString),
        includeDomains = json.select("include_domains").asOpt[Seq[String]].getOrElse(Seq.empty),
        excludeDomains = json.select("exclude_domains").asOpt[Seq[String]].getOrElse(Seq.empty),
        raw = json.asOpt[JsObject].getOrElse(Json.obj()),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
    override def writes(o: SearchEngineSearchOptions): JsValue = Json.obj("query" -> o.query)
      .applyOnWithOpt(o.maxResults) { case (obj, v) => obj ++ Json.obj("max_results" -> v) }
      .applyOnWithOpt(o.offset) { case (obj, v) => obj ++ Json.obj("offset" -> v) }
      .applyOnWithOpt(o.market) { case (obj, v) => obj ++ Json.obj("market" -> v) }
      .applyOnWithOpt(o.safeSearch) { case (obj, v) => obj ++ Json.obj("safe_search" -> v) }
      .applyOnWithOpt(o.includeDomains.some.filter(_.nonEmpty)) { case (obj, v) => obj ++ Json.obj("include_domains" -> v) }
      .applyOnWithOpt(o.excludeDomains.some.filter(_.nonEmpty)) { case (obj, v) => obj ++ Json.obj("exclude_domains" -> v) }
  }
}

case class SearchEngineResult(
  title: String,
  url: String,
  snippet: String,
  score: Option[Double] = None,
  publishedDate: Option[String] = None,
  raw: JsObject = Json.obj()
) {
  def toJson: JsValue = Json.obj(
    "title" -> title,
    "url" -> url,
    "snippet" -> snippet,
  )
    .applyOnWithOpt(score) { case (obj, v) => obj ++ Json.obj("score" -> v) }
    .applyOnWithOpt(publishedDate) { case (obj, v) => obj ++ Json.obj("published_date" -> v) }
}

case class SearchEngineResponse(
  provider: String,
  query: String,
  answer: Option[String],
  results: Seq[SearchEngineResult],
  raw: JsObject = Json.obj()
) {
  def toJson: JsValue = Json.obj(
    "provider" -> provider,
    "query" -> query,
    "results" -> JsArray(results.map(_.toJson)),
  ).applyOnWithOpt(answer) { case (obj, v) => obj ++ Json.obj("answer" -> v) }
}

trait SearchEngineClient {
  def search(options: SearchEngineSearchOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, SearchEngineResponse]]
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                       Images Gen                                               ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class ImageModelClientGenerationInputOptions(
   prompt: String,
   background: Option[String] = None,
   model: Option[String] = None,
   moderation: Option[String] = None,
   n: Option[Int] = None,
   outputCompression: Option[Int] = None,
   outputFormat: Option[String] = None,
   responseFormat: Option[String] = None,
   quality: Option[String] = None,
   size: Option[String] = None,
   style: Option[String] = None,
) {
  def json: JsValue = ImageModelClientGenerationInputOptions.format.writes(this)
}

object ImageModelClientGenerationInputOptions {
  val format = new Format[ImageModelClientGenerationInputOptions] {
    override def reads(json: JsValue): JsResult[ImageModelClientGenerationInputOptions] = Try {
      ImageModelClientGenerationInputOptions(
        prompt = json.select("prompt").asString,
        background = json.select("background").asOptString,
        model = json.select("model").asOptString,
        moderation = json.select("moderation").asOptString,
        n = json.select("n").asOptInt,
        outputCompression = json.select("output_compression").asOptInt,
        outputFormat = json.select("output_format").asOptString,
        responseFormat = json.select("response_format").asOptString,
        quality = json.select("quality").asOptString,
        size = json.select("size").asOptString,
        style = json.select("style").asOptString,
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: ImageModelClientGenerationInputOptions): JsValue =
      Json.obj("prompt" -> o.prompt)
        .applyOnWithOpt(o.background) { case (obj, background) => obj ++ Json.obj("background" -> background) }
        .applyOnWithOpt(o.model) { case (obj, model) => obj ++ Json.obj("model" -> model) }
        .applyOnWithOpt(o.moderation) { case (obj, moderation) => obj ++ Json.obj("moderation" -> moderation) }
        .applyOnWithOpt(o.n) { case (obj, n) => obj ++ Json.obj("n" -> n) }
        .applyOnWithOpt(o.outputCompression) { case (obj, outputCompression) => obj ++ Json.obj("output_compression" -> outputCompression) }
        .applyOnWithOpt(o.outputFormat) { case (obj, outputFormat) => obj ++ Json.obj("output_format" -> outputFormat) }
        .applyOnWithOpt(o.responseFormat) { case (obj, responseFormat) => obj ++ Json.obj("response_format" -> responseFormat) }
        .applyOnWithOpt(o.quality) { case (obj, quality) => obj ++ Json.obj("quality" -> quality) }
        .applyOnWithOpt(o.size) { case (obj, size) => obj ++ Json.obj("size" -> size) }
        .applyOnWithOpt(o.style) { case (obj, style) => obj ++ Json.obj("style" -> style) }
  }
}

case class ImageFile(bytes: Source[ByteString, ?],
                     name: Option[String],
                     contentType: String,
                     length: Long)

case class ImageModelClientEditionInputOptions(
   images: List[ImageFile],
   prompt: String,
   background: Option[String] = None,
   model: Option[String] = None,
   n: Option[Int] = None,
   responseFormat: Option[String] = None,
   quality: Option[String] = None,
   size: Option[String] = None,
) {
  def json: JsValue = ImageModelClientEditionInputOptions.format.writes(this)
}

object ImageModelClientEditionInputOptions {
  val format = new Format[ImageModelClientEditionInputOptions] {
    override def reads(json: JsValue): JsResult[ImageModelClientEditionInputOptions] = Try {
      ImageModelClientEditionInputOptions(
        images = List.empty,
        prompt = json.select("prompt").asString,
        background = json.select("background").asOptString,
        model = json.select("model").asOptString,
        // read from a multipart form, where every field is a string
        n = json.select("n").asOptInt.orElse(json.select("n").asOptString.flatMap(_.trim.toIntOption)),
        responseFormat = json.select("response_format").asOptString,
        quality = json.select("quality").asOptString,
        size = json.select("size").asOptString
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: ImageModelClientEditionInputOptions): JsValue =
      Json.obj("prompt" -> o.prompt)
        .applyOnWithOpt(o.background) { case (obj, background) => obj ++ Json.obj("background" -> background) }
        .applyOnWithOpt(o.model) { case (obj, model) => obj ++ Json.obj("model" -> model) }
        .applyOnWithOpt(o.n) { case (obj, n) => obj ++ Json.obj("n" -> n) }
        .applyOnWithOpt(o.responseFormat) { case (obj, responseFormat) => obj ++ Json.obj("response_format" -> responseFormat) }
        .applyOnWithOpt(o.quality) { case (obj, quality) => obj ++ Json.obj("quality" -> quality) }
        .applyOnWithOpt(o.size) { case (obj, size) => obj ++ Json.obj("size" -> size) }
  }
}

case class ImagesGen(b64Json: Option[String], revisedPrompt: Option[String], url: Option[String]) {
  def toOpenAiJson: JsValue = {
    Json.obj(
      "b64_json" -> b64Json,
      "revised_prompt" -> revisedPrompt,
      "url" -> url,
    )
  }
}

object ImagesGenResponseMetadataUsage {
  val empty: ImagesGenResponseMetadataUsage = ImagesGenResponseMetadataUsage(
    totalTokens = 0L, tokenInput = 0L, tokenOutput = 0L, tokenText = 0L, tokenImage = 0L
  )
}

case class ImagesGenResponseMetadataUsage(totalTokens: Long,tokenInput: Long, tokenOutput: Long, tokenText: Long, tokenImage: Long) {
  def toOpenAiJson: JsValue = {
    Json.obj(
      "total_tokens" -> totalTokens,
      "input_tokens" -> tokenInput,
      "output_tokens" -> tokenOutput,
      "input_tokens_details" -> Json.obj(
        "text_tokens" -> tokenText,
        "image_tokens" -> tokenImage
      )
    )
  }
}

case class ImagesGenResponseMetadata(usage: ImagesGenResponseMetadataUsage, rateLimit: ChatResponseMetadataRateLimit, impacts: Option[ImpactsOutput] = None, costs: Option[CostsOutput] = None) {
  def toOpenAiJson(env: Env): JsValue = Json.obj(
    "usage" -> usage.toOpenAiJson,
    "rate_limit" -> rateLimit.json,
  ).applyOnWithOpt(impacts) {
    case (obj, impacts) => obj ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
  }.applyOnWithOpt(costs) {
    case (obj, costs) => obj ++ Json.obj("costs" -> costs.json)
  }
}

case class ImagesGenResponse(
                              created: Long,
                              images: Seq[ImagesGen],
                              metadata: ImagesGenResponseMetadata,
                            ) {
  def toOpenAiJson(env: Env): JsValue = Json.obj(
    "created" -> created,
    "data" -> images.map(_.toOpenAiJson),
    "usage" -> metadata.toOpenAiJson(env)
  )
}

trait ImageModelClient {
  def supportsGeneration: Boolean
  def supportsEdit: Boolean
  def generate(opts: ImageModelClientGenerationInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ImagesGenResponse]] = Json.obj("error" -> "Image generation not supported").leftf
  def edit(opts: ImageModelClientEditionInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ImagesGenResponse]] = Json.obj("error" -> "Image edition not supported").leftf
}

object ImageModelClient {
  val ApiUsageKey = TypedKey[ImagesGenResponseMetadata]("otoroshi-extensions.cloud-apim.ai.llm.image.ApiUsage")
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                       Videos Gen                                               ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class VideosGen(b64Json: Option[String], revisedPrompt: Option[String], url: Option[String]) {
  def toOpenAiJson: JsValue = {
    Json.obj(
      "b64_json" -> b64Json,
      "revised_prompt" -> revisedPrompt,
      "url" -> url,
    )
  }
}

case class VideosGenResponseMetadataUsage(totalTokens: Long,tokenInput: Long, tokenOutput: Long, tokenText: Long, tokenImage: Long) {
  def toOpenAiJson: JsValue = {
    Json.obj(
      "total_tokens" -> totalTokens,
      "input_tokens" -> tokenInput,
      "output_tokens" -> tokenOutput,
      "input_tokens_details" -> Json.obj(
        "text_tokens" -> tokenText,
        "image_tokens" -> tokenImage
      )
    )
  }
}

case class VideosGenResponseMetadata(usage: VideosGenResponseMetadataUsage, rateLimit: ChatResponseMetadataRateLimit, impacts: Option[ImpactsOutput] = None, costs: Option[CostsOutput] = None) {
  def toOpenAiJson(env: Env): JsObject = Json.obj(
    "usage" -> usage.toOpenAiJson,
    "rate_limit" -> rateLimit.json,
  ).applyOnWithOpt(impacts) {
    case (obj, impacts) => obj ++ Json.obj("impacts" -> impacts.json(env.adminExtensions.extension[AiExtension].get.llmImpactsSettings.embedDescriptionInJson))
  }.applyOnWithOpt(costs) {
    case (obj, costs) => obj ++ Json.obj("costs" -> costs.json)
  }
}

case class VideosGenResponse(
                              created: Long,
                              videos: Seq[VideosGen],
                              metadata: VideosGenResponseMetadata,
                            ) {
  def toOpenAiJson(env: Env): JsValue = {
    Json.obj(
      "created" -> created,
      "data" -> videos.map(_.toOpenAiJson),
      "usage" -> metadata.toOpenAiJson(env)
    )
  }
}


case class VideoModelClientTextToVideoInputOptions(
                                                   prompt: String,
                                                   loop: Option[Boolean] = None,
                                                   model: Option[String] = None,
                                                   aspect_ratio: Option[String] = None,
                                                   resolution: Option[String] = None,
                                                   duration: Option[String] = None,
                                                 ) {
  def json: JsValue = VideoModelClientTextToVideoInputOptions.format.writes(this)
}

object VideoModelClientTextToVideoInputOptions {
  val format = new Format[VideoModelClientTextToVideoInputOptions] {
    override def reads(json: JsValue): JsResult[VideoModelClientTextToVideoInputOptions] = Try {
      VideoModelClientTextToVideoInputOptions(
        prompt = json.select("prompt").asString,
        loop = json.select("loop").asOptBoolean,
        model = json.select("model").asOptString,
        aspect_ratio = json.select("aspect_ratio").asOptString,
        resolution = json.select("resolution").asOptString,
        duration = json.select("duration").asOptString,
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: VideoModelClientTextToVideoInputOptions): JsValue =
      Json.obj("prompt" -> o.prompt)
        .applyOnWithOpt(o.loop) { case (obj, loop) => obj ++ Json.obj("loop" -> loop) }
        .applyOnWithOpt(o.model) { case (obj, model) => obj ++ Json.obj("model" -> model) }
        .applyOnWithOpt(o.aspect_ratio) { case (obj, aspect_ratio) => obj ++ Json.obj("aspect_ratio" -> aspect_ratio) }
        .applyOnWithOpt(o.resolution) { case (obj, resolution) => obj ++ Json.obj("resolution" -> resolution) }
        .applyOnWithOpt(o.duration) { case (obj, duration) => obj ++ Json.obj("duration" -> duration) }
  }
}

trait VideoModelClient {
  def supportsTextToVideo: Boolean
  def generate(opts: VideoModelClientTextToVideoInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, VideosGenResponse]]
}

object VideoModelClient {
  val ApiUsageKey = TypedKey[VideosGenResponseMetadata]("otoroshi-extensions.cloud-apim.ai.llm.video.ApiUsage")
}

/**
 * The endpoint a chat call comes from. `invoke` / `invokeStream` are parameterized by it so that a
 * decorator implements its cross-cutting concern once and every endpoint — including new ones — is
 * covered by construction instead of needing one more override per entry point.
 */
sealed trait ChatCallKind {
  def name: String
  // "consumed_using" value of the LLMUsageAudit event
  def consumedUsing(streaming: Boolean): String
  // `ai.*` metrics operation name
  def metricsOp(streaming: Boolean): String
}

object ChatCallKind {
  case object Chat extends ChatCallKind {
    def name: String = "chat"
    def consumedUsing(streaming: Boolean): String = if (streaming) "chat/completion/streaming" else "chat/completion/blocking"
    def metricsOp(streaming: Boolean): String = if (streaming) "chat.completion.streaming" else "chat.completion.blocking"
  }
  case object Completion extends ChatCallKind {
    def name: String = "completion"
    def consumedUsing(streaming: Boolean): String = if (streaming) "completion/streaming" else "completion/blocking"
    def metricsOp(streaming: Boolean): String = if (streaming) "completion.streaming" else "completion.blocking"
  }
  case object Responses extends ChatCallKind {
    def name: String = "responses"
    def consumedUsing(streaming: Boolean): String = if (streaming) "responses/streaming" else "responses/blocking"
    def metricsOp(streaming: Boolean): String = if (streaming) "responses.streaming" else "responses.blocking"
  }
}

trait ChatClient {

  def isAnthropic: Boolean = false
  def isCohere: Boolean = false
  def isOpenAi: Boolean = true
  def supportsStreaming: Boolean = false
  def supportsTools: Boolean = false
  def supportsCompletion: Boolean = false
  def supportsResponses: Boolean = false

  def computeModel(payload: JsValue): Option[String]

  def transformOpenAIInputBodyToProviderInputBody(inputBody: JsObject): JsObject = inputBody

  def listModels(raw: Boolean, attrs: TypedMap)(using ec: ExecutionContext): Future[Either[JsValue, List[String]]] = Left(ChatClient.ModelsListNotSupported).vfuture

  /**
   * The input tokens of a chat call, counted by the provider itself (`/v1/messages/count_tokens` of Anthropic, the
   * `/tokenize` route of a vLLM server...), without generating anything. `None` when the provider has no such route.
   * Same contract as `invoke`: `prompt` holds the messages, `originalBody` the parameters (model, tools...).
   */
  def countTokens(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Option[Either[JsValue, Long]]] = Future.successful(None)

  /**
   * Single blocking entry point. Implemented once by every decorator (see `DecoratorChatClient`) and
   * dispatched to the right endpoint by leaf provider clients.
   *
   * Contract: `prompt` is the source of truth for the messages, `originalBody` only carries
   * parameters. An implementation must serialize `prompt.messages` into the provider payload and
   * never forward the caller's own `messages` / `input` array: decorators (prompt contexts,
   * persistent memory, guardrail transforms) rewrite the prompt and never touch `originalBody`.
   */
  def invoke(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = kind match {
    case ChatCallKind.Chat => call(prompt, attrs, originalBody)
    case ChatCallKind.Completion => completion(prompt, attrs, originalBody)
    case ChatCallKind.Responses => response(prompt, attrs, originalBody)
  }

  /** streaming counterpart of `invoke`, same contract */
  def invokeStream(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = kind match {
    case ChatCallKind.Chat => stream(prompt, attrs, originalBody)
    case ChatCallKind.Completion => completionStream(prompt, attrs, originalBody)
    case ChatCallKind.Responses => responseStream(prompt, attrs, originalBody)
  }

  def call(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]]

  def completion(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    Left(Json.obj("error" -> "completion not supported")).vfuture
  }

  /**
   * Serves a `/responses` request. The default implementation degrades to `/chat/completions`,
   * converting the body with `OpenAiResponsesBodyConverter` — tools included — which is the right
   * behaviour for every provider without a native `/responses` endpoint.
   */
  def response(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    call(prompt, attrs, OpenAiResponsesBodyConverter.toChatCompletionsBody(originalBody))
  }

  def stream(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    Left(Json.obj("error" -> "streaming not supported")).future
  }

  def completionStream(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    Left(Json.obj("error" -> "streaming not supported")).future
  }

  def responseStream(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    stream(prompt, attrs, OpenAiResponsesBodyConverter.toChatCompletionsBody(originalBody))
  }

  final def tryStream(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    if (supportsStreaming) {
      stream(prompt, attrs, originalBody)
    } else {
      call(prompt, attrs, originalBody).map {
        case Left(err) => Left(err)
        case Right(resp) => Right(resp.toSource(computeModel(originalBody).getOrElse("none")))
      }
    }
  }

  // `invokeStream` for a client that may not stream, the way a client handing a streamed call over to another one
  // asks it (router, load balancer): a client that does not stream is asked blocking, without the stream flag of
  // the caller, and its answer handed out as a stream
  final def tryInvokeStream(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    if (supportsStreaming) {
      invokeStream(kind, prompt, attrs, originalBody)
    } else {
      invoke(kind, prompt, attrs, originalBody.asObject - "stream" - "stream_options").map {
        case Left(err) => Left(err)
        case Right(resp) if kind == ChatCallKind.Responses => Right(resp.toResponseSource(computeModel(originalBody).getOrElse("none")))
        case Right(resp) => Right(resp.toSource(computeModel(originalBody).getOrElse("none")))
      }
    }
  }

  def tryCompletion(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    if (supportsCompletion) {
      completion(prompt, attrs, originalBody)
    } else {
      val cleanBody = originalBody.asObject - "prompt" - "suffix"
      call(prompt, attrs, cleanBody)
    }
  }

  final def tryCompletionStream(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    if (supportsStreaming) {
      completionStream(prompt, attrs, originalBody)
    } else {
      val cleanBody = originalBody.asObject - "prompt" - "suffix"
      completion(prompt, attrs, cleanBody).map {
        case Left(err) => Left(err)
        case Right(resp) => Right(resp.toSource(computeModel(originalBody).getOrElse("none")))
      }
    }
  }

  // `response` already handles the non-native case by degrading to /chat/completions, so there is
  // nothing left to try: kept for symmetry with tryCompletion/tryStream at the call sites.
  final def tryResponse(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    response(prompt, attrs, originalBody)
  }

  final def tryResponseStream(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    if (supportsStreaming) {
      responseStream(prompt, attrs, originalBody)
    } else {
      response(prompt, attrs, originalBody).map {
        case Left(err) => Left(err)
        case Right(resp) => Right(resp.toResponseSource(computeModel(originalBody).getOrElse("none")))
      }
    }
  }
}

/**
 * For clients whose behaviour does not depend on which endpoint the call comes from: the six entry
 * points are wired to `invoke` / `invokeStream`, which is all the implementation has to provide. They
 * are final on purpose — an implementation that overrode `call` only would silently be bypassed on
 * `/responses`, which is exactly the class of bug this trait exists to prevent.
 */
trait KindBasedChatClient extends ChatClient {
  final override def call(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = invoke(ChatCallKind.Chat, prompt, attrs, originalBody)
  final override def completion(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = invoke(ChatCallKind.Completion, prompt, attrs, originalBody)
  final override def response(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = invoke(ChatCallKind.Responses, prompt, attrs, originalBody)
  final override def stream(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = invokeStream(ChatCallKind.Chat, prompt, attrs, originalBody)
  final override def completionStream(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = invokeStream(ChatCallKind.Completion, prompt, attrs, originalBody)
  final override def responseStream(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = invokeStream(ChatCallKind.Responses, prompt, attrs, originalBody)
}

object ChatClient {
  val ApiUsageKey = TypedKey[ChatResponseMetadata]("otoroshi-extensions.cloud-apim.ai.llm.ApiUsage")
  /** what `listModels` answers for a provider that has no models listing: the provider is not failing */
  val ModelsListNotSupported: JsObject = Json.obj("error" -> "models list not supported")
}
