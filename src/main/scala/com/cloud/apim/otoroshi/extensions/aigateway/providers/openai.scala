package com.cloud.apim.otoroshi.extensions.aigateway.providers

import com.cloud.apim.otoroshi.extensions.aigateway.decorators.FirstTokenSignal
import org.apache.pekko.http.scaladsl.model.{ContentType, HttpEntity, MediaTypes, Multipart, Uri}
import org.apache.pekko.stream.scaladsl.{Framing, Source}
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.*
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{GenericApiResponseChoiceMessageToolCall, LlmFunctions}
import io.azam.ulidj.ULID
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.{JsArray, JsObject, JsValue, Json}
import play.api.libs.ws.WSResponse
import play.api.libs.ws.WSBodyWritables.given

import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.concurrent.{ExecutionContext, Future}

case class OpenAiChatResponseChunkUsage(raw: JsValue) {
  lazy val completion_tokens: Option[Long] = raw.select("completion_tokens").asOptLong
  lazy val prompt_tokens: Option[Long] = raw.select("prompt_tokens").asOptLong
  lazy val total_tokens: Option[Long] = raw.select("total_tokens").asOptLong
  lazy val reasoningTokens: Option[Long] = raw.at("completion_tokens_details.reasoning_tokens").asOptLong
}

case class OpenAiChatResponseChunkChoiceDeltaToolCallFunction(raw: JsValue) {
  lazy val name: String = raw.select("name").asString
  lazy val nameOpt: Option[String] = raw.select("name").asOptString
  lazy val hasName: Boolean = nameOpt.isDefined
  lazy val arguments: String = raw.select("arguments").asOptString.getOrElse("")

  def asChatResponseChunkChoiceDeltaToolCallFunction: ChatResponseChunkChoiceDeltaToolCallFunction = {
    ChatResponseChunkChoiceDeltaToolCallFunction(
      nameOpt = nameOpt,
      arguments = arguments,
    )
  }
}

case class OpenAiChatResponseChunkChoiceDeltaToolCall(raw: JsValue) {
  lazy val index: Long = raw.select("index").asOptLong.getOrElse(0L)
  lazy val id: String = raw.select("id").asString
  lazy val idOpt: Option[String] = raw.select("id").asOptString
  lazy val typ: String = raw.select("type").asString
  lazy val typOpt: Option[String] = raw.select("type").asOptString
  lazy val function: OpenAiChatResponseChunkChoiceDeltaToolCallFunction = OpenAiChatResponseChunkChoiceDeltaToolCallFunction(raw.select("function").asObject)

  // what a provider adds to a tool call: the thought signature of Gemini (`extra_content.google.thought_signature`),
  // which it refuses the next call without
  lazy val extraContent: Option[JsObject] = raw.select("extra_content").asOpt[JsObject]

  def asChatResponseChunkChoiceDeltaToolCall: ChatResponseChunkChoiceDeltaToolCall = {
    ChatResponseChunkChoiceDeltaToolCall(
      index = index,
      id = idOpt,
      typ = typOpt.orElse("function".some),
      function = function.asChatResponseChunkChoiceDeltaToolCallFunction,
      extraContent = extraContent,
    )
  }
}

case class OpenAiChatResponseChunkChoiceDelta(raw: JsValue) {
  lazy val content: Option[String] = raw.select("content").asOptString
  // the text OpenRouter streams in `reasoning`, DeepSeek and the servers built on vLLM in `reasoning_content`
  lazy val reasoning: Option[String] = raw.select("reasoning").asOptString
    .orElse(raw.select("reasoning_content").asOptString)
    .orElse(raw.select("reasoning_details").asOptString)
  // the pieces of `reasoning_details` OpenRouter streams along
  lazy val reasoning_details: Seq[JsObject] = raw.select("reasoning_details").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
  lazy val role: String = raw.select("role").asOptString.getOrElse("assistant")
  lazy val refusal: Option[String] = raw.select("refusal").asOptString
  lazy val tool_calls: Seq[OpenAiChatResponseChunkChoiceDeltaToolCall] = raw.select("tool_calls").asOpt[Seq[JsObject]].map(_.map(OpenAiChatResponseChunkChoiceDeltaToolCall.apply)).getOrElse(Seq.empty)

  def asChatResponseChunkChoiceDelta: ChatResponseChunkChoiceDelta = {
    ChatResponseChunkChoiceDelta(
      content = content,
      reasoning = reasoning,
      role = role,
      refusal = refusal,
      tool_calls = tool_calls.map(_.asChatResponseChunkChoiceDeltaToolCall),
      reasoning_details = reasoning_details,
    )
  }
}

case class OpenAiChatResponseChunkChoice(raw: JsValue) {
  lazy val finish_reason: Option[String] = raw.select("finish_reason").asOptString
  lazy val index: Option[Int] = raw.select("index").asOptInt
  lazy val delta: Option[OpenAiChatResponseChunkChoiceDelta] = raw.select("delta").asOpt[JsObject].map(OpenAiChatResponseChunkChoiceDelta.apply)
}

case class OpenAiChatResponseChunk(raw: JsValue) {
  lazy val id: String = raw.select("id").asOptString.getOrElse(s"chatcmpl-${ULID.random().toLowerCase()}")
  lazy val obj: String = raw.select("object").asString
  lazy val created: Long = raw.select("created").asLong
  lazy val model: String = raw.select("model").asString
  lazy val system_fingerprint: String = raw.select("system_fingerprint").asString
  lazy val service_tier: Option[String] = raw.select("service_tier").asOptString
  lazy val usage: Option[OpenAiChatResponseChunkUsage] = raw.select("usage").asOpt[JsObject].map { obj =>
    OpenAiChatResponseChunkUsage(obj)
  }
  lazy val choices: Seq[OpenAiChatResponseChunkChoice] = raw.select("choices").asOpt[Seq[JsObject]].map(_.map(i => OpenAiChatResponseChunkChoice(i))).getOrElse(Seq.empty)
}

case class OpenAiApiResponseChoiceMessageToolCallFunction(raw: JsObject) {
  lazy val name: String = raw.select("name").asString
  lazy val arguments: String = raw.select("arguments").asString
}

case class OpenAiApiResponseChoiceMessageToolCall(raw: JsObject) {
  lazy val id: String = raw.select("id").asString
  lazy val function: OpenAiApiResponseChoiceMessageToolCallFunction = OpenAiApiResponseChoiceMessageToolCallFunction(raw.select("function").asObject)
}

case class OpenAiApiResponseChoiceMessage(raw: JsObject) {
  lazy val role: String = raw.select("role").asString
  lazy val content: Option[String] = raw.select("content").asOpt[String]
  lazy val refusal: Option[String] = raw.select("refusal").asOpt[String]
  lazy val toolCalls: Seq[OpenAiApiResponseChoiceMessageToolCall] = raw.select("tool_calls").asOpt[Seq[JsObject]].map(_.map(v => OpenAiApiResponseChoiceMessageToolCall(v))).getOrElse(Seq.empty)
}

case class OpenAiApiResponseChoice(raw: JsObject) {
  lazy val index: Int = raw.select("index").asOpt[Int].getOrElse(-1)
  lazy val finishReason: String = raw.select("finish_reason").asOpt[String].getOrElse("--")
  lazy val finishBecauseOfToolCalls: Boolean = finishReason == "tool_calls"
  lazy val message: OpenAiApiResponseChoiceMessage = raw.select("message").asOpt[JsObject].map(v => OpenAiApiResponseChoiceMessage(v)).get
}

case class OpenAiApiResponse(status: Int, headers: Map[String, String], body: JsValue) {
  lazy val finishBecauseOfToolCalls: Boolean = choices.exists(_.finishBecauseOfToolCalls)
  lazy val toolCalls: Seq[OpenAiApiResponseChoiceMessageToolCall] = choices.map(_.message).flatMap(_.toolCalls)
  lazy val choices: Seq[OpenAiApiResponseChoice] = {
    body.select("choices").asOpt[Seq[JsObject]].map(_.map(v => OpenAiApiResponseChoice(v))).getOrElse(Seq.empty)
  }
  def toMistral: MistralAiApiResponse = MistralAiApiResponse(status, headers, body)
  def toGroq: GroqApiResponse = GroqApiResponse(status, headers, body)
  def json: JsValue = Json.obj(
    "status" -> status,
    "headers" -> headers,
    "body" -> body,
  )
}
object OpenAiModels {
  val GPT_4_0125_PREVIEW = "gpt-4-0125-preview"
  val GPT_4_TURBO_PREVIEW = "gpt-4-turbo-preview"
  val GPT_4_VISION_PREVIEW = "gpt-4-vision-preview"
  val GPT_4 = "gpt-4"
  val GPT_4_O = "gpt-4o"
  val GPT_4_O_MINI = "gpt-4o-mini"
  val GPT_4_32K = "gpt-4-32k"
  val GPT_3_5_TURBO = "gpt-3.5-turbo"
  val GPT_3_5_TURBO_0125 = "gpt-3.5-turbo-0125"
  val GPT_3_5_TURBO_1106 = "gpt-3.5-turbo-1106"
}

object OpenAiApi {
  val baseUrl = "https://api.openai.com/v1"
}

class OpenAiApi(
  _baseUrl: String = OpenAiApi.baseUrl,
  token: String,
  timeout: FiniteDuration = 3.minutes,
  providerName: String,
  env: Env,
  val supportsTools: Boolean = true,
  val supportsStreaming: Boolean = true,
  val supportsCompletion: Boolean = true,
  param_mappings: Map[String, String] = Map.empty,
  headers: Map[String, String] = Map("Authorization" -> "Bearer {api_key}"),
  additional_body_params: JsObject = Json.obj(),
  // the provider entity this api serves, when known: lets the quota state be tied to an entity so the
  // routing can ask about one provider rather than about a shared endpoint
  providerId: Option[String] = None,
  // the headers carrying the api key are left out: for a provider called without one (see `keyOptional`)
  anonymous: Boolean = false,
) extends ApiClient[OpenAiApiResponse, OpenAiChatResponseChunk] {

  lazy val baseUrl: String = {
    if (_baseUrl.startsWith("https://api.openai.com") && !_baseUrl.startsWith("https://api.openai.com/v1")) {
      "https://api.openai.com/v1"
    } else {
      _baseUrl
    }
  }

  private def resolvedHeaders: Seq[(String, String)] = {
    val hdrs = if (headers.isEmpty) Map("Authorization" -> s"Bearer {api_key}") else headers
    val sent = if (anonymous) hdrs.filterNot { case (_, v) => v.contains("{api_key}") || v.contains("{token}") } else hdrs
    sent.map { case (k, v) => k -> v.replace("{api_key}", token).replace("{token}", token) }.toSeq
  }

  private lazy val quotaCredential: String = ProviderQuotas.credentialOf(token, headers)

  private def applyParamMappings(body: Option[JsValue]): Option[JsValue] = {
    body.map { b =>
      val withMappings = if (param_mappings.isEmpty) b.asObject
      else param_mappings.foldLeft(b.asObject) { case (obj, (from, to)) =>
        obj.value.get(from) match {
          case Some(value) => (obj - from) + (to -> value)
          case None => obj
        }
      }
      if (additional_body_params.value.isEmpty) withMappings
      else withMappings ++ additional_body_params
    }
  }

  // a json call to an url of the server that is not under its base url (`/tokenize` of vLLM is at its root), with the
  // headers of the provider but none of the parameters mapped for a chat call
  def rawJsonCallTo(method: String, url: String, body: JsValue)(using ec: ExecutionContext): Future[WSResponse] = {
    ProviderHelpers.logCall(providerName, method, url, Some(body))(using env)
    env.Ws
      .url(url)
      .withHttpHeaders(resolvedHeaders ++ Seq("Accept" -> "application/json", "Content-Type" -> "application/json")*)
      .withBody(body)
      .withMethod(method)
      .withRequestTimeout(timeout)
      .execute()
  }

  def rawCall(method: String, path: String, body: Option[JsValue])(using ec: ExecutionContext): Future[WSResponse] = {
    val url = s"${baseUrl}${path}"
    val uri = Uri(url)
    ProviderHelpers.logCall(providerName, method, url, body)(using env)
    env.Ws
      .url(url)
      .withHttpHeaders(
        resolvedHeaders ++ Seq(
          "Accept" -> "application/json",
          "Host" -> uri.authority.host.toString()
        )*
      ).applyOnWithOpt(applyParamMappings(body)) {
        case (builder, body) => builder
          .addHttpHeaders("Content-Type" -> "application/json")
          .withBody(body)
      }
      .withMethod(method)
      .withRequestTimeout(timeout)
      .execute().observeQuotas(providerName, url, quotaCredential, providerId)(using ec, env)
      // .map { resp =>
      //   println(s"resp: ${resp.status} - ${resp.body}")
      //   println("\n\n================================\n")
      //   resp
      // }
  }

  def rawCallForm(method: String, path: String, body: Multipart)(using ec: ExecutionContext): Future[WSResponse] = {
    val url = s"${baseUrl}${path}"
    val uri = Uri(url)
    ProviderHelpers.logCall(providerName, method, url, None)(using env)
    val entity = body.toEntity
    env.Ws
      .url(url)
      .withHttpHeaders(
        resolvedHeaders ++ Seq(
          "Accept" -> "application/json",
          "Host" -> uri.authority.host.toString(),
          "Content-Type" -> entity.contentType.toString())*
      )
      .withBody(entity.dataBytes)
      .withMethod(method)
      .withRequestTimeout(timeout)
      .execute().observeQuotas(providerName, url, quotaCredential, providerId)(using ec, env)
      // .map { resp =>
      //   println(s"form resp: ${resp.status} - ${resp.body}")
      //   println("\n\n================================\n")
      //   resp
      // }
  }

  override def call(method: String, path: String, body: Option[JsValue], acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, OpenAiApiResponse]] = {
    rawCall(method, path, body).map(r => ProviderHelpers.wrapResponse(providerName, r, env) { resp =>
      acc.updateOpenai(resp.json.select("usage").asOpt[JsObject])
      OpenAiApiResponse(resp.status, resp.headers.view.mapValues(_.last).toMap, resp.json)
    })
  }

  private def defaultReasoningInput(body: Option[JsValue]): ReasoningInput = ReasoningInput.forOpenAiApi(providerName, baseUrl, body.flatMap(_.select("model").asOptString))

  override def callWithToolSupport(method: String, path: String, body: Option[JsValue], mcpConnectors: Seq[String], attrs: TypedMap, nameToFunction: Map[String, String], maxCalls: Int, currentCallCounter: Int, acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, OpenAiApiResponse]] = {
    callWithToolSupport(method, path, body, mcpConnectors, attrs, nameToFunction, maxCalls, currentCallCounter, acc, defaultReasoningInput(body))
  }

  // `reasoning`: how the provider takes back the reasoning that led to the tool calls
  def callWithToolSupport(method: String, path: String, body: Option[JsValue], mcpConnectors: Seq[String], attrs: TypedMap, nameToFunction: Map[String, String], maxCalls: Int, currentCallCounter: Int, acc: UsageAccumulator, reasoning: ReasoningInput)(using ec: ExecutionContext): Future[Either[JsValue, OpenAiApiResponse]] = {
    // TODO: accumulate consumptions ???
    if (currentCallCounter >= maxCalls) {
      return call(method, path, body, acc)
    }
    if (body.flatMap(_.select("tools").asOpt[JsArray]).exists(_.value.nonEmpty)) {
      call(method, path, body, acc).flatMap {
        case Left(err) => err.leftf
        case Right(resp) if resp.finishBecauseOfToolCalls => {
          body match {
            case None => resp.rightf
            case Some(body) => {
              val messages = body.select("messages").asOpt[Seq[JsObject]].getOrElse(Seq.empty) //.map(v => v.flatMap(o => ChatMessage.format.reads(o).asOpt)).getOrElse(Seq.empty)
              val toolCalls = resp.toolCalls
              // the reasoning that led to the calls goes back with them, the way the provider takes it
              val reasoningFields = Reasoning.write(Json.obj(), resp.choices.find(_.message.toolCalls.nonEmpty).map(c => Reasoning.of(c.message.raw)).getOrElse(Seq.empty), reasoning)
              LlmFunctions.callToolsOpenai(toolCalls.map(tc => GenericApiResponseChoiceMessageToolCall(tc.raw)), mcpConnectors, providerName, attrs, nameToFunction)(using ec, env)
                .flatMap { callResps =>
                  // val newMessages: Seq[JsValue] = messages.map(_.json) ++ callResps
                  val newMessages: Seq[JsValue] = messages ++ ReasoningToolLoop.openAi(callResps, reasoningFields)
                  val newBody = body.asObject ++ Json.obj("messages" -> JsArray(newMessages))
                  callWithToolSupport(method, path, newBody.some, mcpConnectors, attrs, nameToFunction, maxCalls, currentCallCounter + 1, acc, reasoning)
                }
            }
          }
        }
        case Right(resp) =>
          // println(s"resp: ${resp.status} - ${resp.body.prettify}")
          resp.rightf
      }
    } else {
      call(method, path, body, acc)
    }
  }

  // reads the usage the chunks of one round trip of a stream report: OpenAI reports it once, in its last chunk, and
  // every usage is added up. An api reporting it another way reads it its own way (see `GeminiOpenAiApi`)
  protected def streamUsageReader(acc: UsageAccumulator): Option[OpenAiChatResponseChunkUsage] => Unit =
    usage => acc.updateOpenaiChunk(usage)

  override def stream(method: String, path: String, body: Option[JsValue], acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, (Source[OpenAiChatResponseChunk, ?], WSResponse)]] = {
    val readUsage = streamUsageReader(acc)
    val url = s"${baseUrl}${path}"
    val uri = Uri(url)
    ProviderHelpers.logStream(providerName, method, url, body)(using env)
    env.Ws
      .url(s"${baseUrl}${path}")
      .withHttpHeaders(
        resolvedHeaders ++ Seq(
          "Accept" -> "application/json",
          "Host" -> uri.authority.host.toString())*
      ).applyOnWithOpt(applyParamMappings(body)) {
        case (builder, body) => builder
          .addHttpHeaders("Content-Type" -> "application/json")
          .withBody(body.asObject ++ Json.obj(
            "stream" -> true,
            "stream_options" -> Json.obj("include_usage" -> true)
          ))
      }
      .withMethod(method)
      .withRequestTimeout(timeout)
      .stream().observeStreamQuotas(providerName, url, quotaCredential, providerId)(using ec, env)
      .flatMap(r => ProviderHelpers.wrapStreamResponse(providerName, r, env) { resp =>
        (resp.bodyAsSource
          .via(Framing.delimiter(ByteString("\n\n"), Int.MaxValue, false))
          .map(_.utf8String)
          .filter(_.startsWith("data: "))
          .map(_.replaceFirst("data: ", "").trim())
          .filter(_.nonEmpty)
          .takeWhile(_ != "[DONE]")
          .map(str => Json.parse(str))
          .map(json => OpenAiChatResponseChunk(json))
          .map { c =>
            readUsage(c.usage)
            c
          }
        , resp)
      })
  }

  /** raw streamed POST, used by the native /responses path */
  def rawStream(method: String, path: String, body: Option[JsValue])(using ec: ExecutionContext): Future[WSResponse] = {
    val url = s"${baseUrl}${path}"
    val uri = Uri(url)
    ProviderHelpers.logStream(providerName, method, url, body)(using env)
    env.Ws
      .url(url)
      .withHttpHeaders(
        resolvedHeaders ++ Seq(
          "Accept" -> "text/event-stream",
          "Host" -> uri.authority.host.toString())*
      ).applyOnWithOpt(applyParamMappings(body)) {
        case (builder, body) => builder
          .addHttpHeaders("Content-Type" -> "application/json")
          .withBody(body)
      }
      .withMethod(method)
      .withRequestTimeout(timeout)
      .stream().observeStreamQuotas(providerName, url, quotaCredential, providerId)(using ec, env)
  }

  override def streamWithToolSupport(method: String, path: String, body: Option[JsValue], mcpConnectors: Seq[String], attrs: TypedMap, nameToFunction: Map[String, String], maxCalls: Int, currentCallCounter: Int, acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, (Source[OpenAiChatResponseChunk, ?], WSResponse)]] = {
    streamWithToolSupport(method, path, body, mcpConnectors, attrs, nameToFunction, maxCalls, currentCallCounter, acc, defaultReasoningInput(body))
  }

  // `reasoning`: how the provider takes back the reasoning that led to the tool calls
  def streamWithToolSupport(method: String, path: String, body: Option[JsValue], mcpConnectors: Seq[String], attrs: TypedMap, nameToFunction: Map[String, String], maxCalls: Int, currentCallCounter: Int, acc: UsageAccumulator, reasoning: ReasoningInput)(using ec: ExecutionContext): Future[Either[JsValue, (Source[OpenAiChatResponseChunk, ?], WSResponse)]] = {
    if (currentCallCounter >= maxCalls) {
      return stream(method, path, body, acc)
    }
    val tools_arr = body.get.select("tools").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
    val tools = tools_arr.collect {
      case tool if tool.select("type").asOptString.contains("function") => tool.select("function").asObject
    }.map { tool =>
      (tool.select("name").asString, tool)
    }.toMap
    if (tools_arr.nonEmpty) {
      val messages = body.get.select("messages").asOpt[Seq[JsObject]].getOrElse(Seq.empty) //.map(v => v.flatMap(o => ChatMessage.format.reads(o).asOpt)).getOrElse(Seq.empty)
      stream(method, path, body, acc).flatMap {
        case Left(err) => err.leftf
        case Right(res) if res._2.status != 200 => Json.obj("error" -> "error while streaming response", "error_details" -> res._2.json).leftf
        case Right(res) => {
          var isToolCall = false
          var isToolCallEnded = false
          var toolCalls: Seq[OpenAiChatResponseChunkChoiceDeltaToolCall] = Seq.empty
          var toolCallArgs: scala.collection.mutable.ArraySeq[String] = scala.collection.mutable.ArraySeq.empty
          // the reasoning streamed before the calls, which goes back with them
          val streamedReasoning = new ReasoningAccumulator()
          val newSource: Source[OpenAiChatResponseChunk, ?]  = res._1.flatMapConcat { chunk =>
            if (!isToolCall) chunk.choices.headOption.flatMap(_.delta).foreach { delta =>
              if (delta.reasoning_details.nonEmpty) streamedReasoning.add(delta.reasoning_details) else delta.reasoning.foreach(streamedReasoning.addText)
            }
            if (!isToolCall && chunk.choices.exists(_.delta.exists(_.tool_calls.nonEmpty))) {
              isToolCall = true
              // the provider answered: the tools about to run take time of their own
              FirstTokenSignal.fire(attrs)
              toolCalls = chunk.choices.head.delta.head.tool_calls
              toolCallArgs = scala.collection.mutable.ArraySeq((0 to toolCallArgs.size).map(_ => "")*)
              Source.empty
            } else if (isToolCall && !isToolCallEnded) {
              if (chunk.choices.head.finish_reason.contains("tool_calls")) {
                isToolCallEnded = true
              } else {
                chunk.choices.head.delta.head.tool_calls.foreach { tc =>
                  val index = tc.index.toInt
                  val arg = tc.function.arguments
                  if (index >= toolCallArgs.size) {
                    toolCallArgs = toolCallArgs :+ ""
                  }
                  if (tc.function.hasName && !toolCalls.exists(t => t.function.hasName && t.function.name == tc.function.name)) {
                    toolCalls = toolCalls :+ tc
                  }
                  toolCallArgs.update(index, toolCallArgs.apply(index) + arg)
                }}
              Source.empty
            } else if (isToolCall && isToolCallEnded) {
              val calls = toolCalls.zipWithIndex.map {
                case (toolCall, idx) =>
                  GenericApiResponseChoiceMessageToolCall(toolCall.raw.asObject.deepMerge(Json.obj("function" -> Json.obj("arguments" -> toolCallArgs(idx)))))
              }
              val a: Future[Either[JsValue, (Source[OpenAiChatResponseChunk, ?], WSResponse)]] = LlmFunctions.callToolsOpenai(calls, mcpConnectors, providerName, attrs, nameToFunction)(using ec, env)
                .flatMap { callResps =>
                  // val newMessages: Seq[JsValue] = messages.map(_.json) ++ callResps
                  val newMessages: Seq[JsValue] = messages ++ ReasoningToolLoop.openAi(callResps.map { resp =>
                    val tcs = resp.select("tool_calls").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                    if (providerName.toLowerCase() == "ollama" && tcs.nonEmpty) { // TODO: check if it's always the case ?
                      val newTcs = tcs.map { call =>
                        val funcOpt = call.select("function").asOpt[JsObject]
                        if (funcOpt.isDefined) {
                          val func = funcOpt.get
                          val name = func.select("name").asString
                          val arguments = func.select("arguments").asString
                          tools.get(name) match {
                            case None => call
                            case Some(tool) => {
                              val isObject = tool.select("parameters").select("type").asOptString.contains("object")
                              val properties = tool.select("parameters").select("properties").asOpt[JsObject].getOrElse(Json.obj())
                              val additionalProperties = tool.select("parameters").select("additionalProperties").asOptBoolean.getOrElse(false)
                              if (isObject && properties.value.isEmpty && !additionalProperties && arguments.isBlank) {
                                call ++ Json.obj("function" -> (func ++ Json.obj("arguments" -> "{}")))
                              } else {
                                call
                              }
                            }
                          }
                        } else {
                          call
                        }
                      }
                      resp.asObject ++ Json.obj("tool_calls" -> newTcs)
                    } else {
                      resp
                    }
                  }, Reasoning.write(Json.obj(), streamedReasoning.result, reasoning))
                  val newBody = body.get.asObject ++ Json.obj("messages" -> JsArray(newMessages))
                  streamWithToolSupport(method, path, newBody.some, mcpConnectors, attrs, nameToFunction, maxCalls, currentCallCounter + 1, acc, reasoning)
                }
              Source.future(a).flatMapConcat {
                case Left(err) => Source.failed(new Throwable(err.stringify))
                case Right(tuple) => tuple._1
              }
            } else {
              Source.single(chunk)
            }
          }
          (newSource, res._2).rightf
        }
      }
    } else {
      stream(method, path, body, acc)
    }
  }
}

object OpenAiChatClientOptions {
  def fromJson(json: JsValue): OpenAiChatClientOptions = {
    OpenAiChatClientOptions(
      model = json.select("model").asOpt[String].getOrElse(OpenAiModels.GPT_4_O_MINI),
      max_tokens = ChatOptions.int(json, "max_tokens"),
      n = json.select("n").asOpt[Int],
      _temperature = json.select("temperature").asOpt[Float],
      _topP = json.select("topP").asOpt[Float].orElse(json.select("top_p").asOpt[Float]),
      wasmTools = json.select("wasm_tools").asOpt[Seq[String]].filter(_.nonEmpty).orElse(json.select("tool_functions").asOpt[Seq[String]]).getOrElse(Seq.empty),
      mcpConnectors = json.select("mcp_connectors").asOpt[Seq[String]].getOrElse(Seq.empty),
      a2aConnectors = json.select("a2a_connectors").asOpt[Seq[String]].getOrElse(Seq.empty),
      searchEngines = json.select("search_engines").asOpt[Seq[String]].getOrElse(Seq.empty),
      frequency_penalty = json.select("frequency_penalty").asOpt[Double],
      logprobs = json.select("logprobs").asOpt[Boolean],
      top_logprobs = json.select("top_logprobs").asOpt[Int],
      seed = json.select("seed").asOpt[Int],
      presence_penalty = json.select("presence_penalty").asOpt[Double],
      tools = json.select("tools").asOpt[Seq[JsValue]],
      tool_choice = json.select("tools").asOpt[Seq[JsValue]],
      allowConfigOverride = json.select("allow_config_override").asOptBoolean.getOrElse(true),
      mcpIncludeFunctions = json.select("mcp_include_functions").asOpt[Seq[String]].getOrElse(Seq.empty),
      mcpExcludeFunctions = json.select("mcp_exclude_functions").asOpt[Seq[String]].getOrElse(Seq.empty),
      maxFunctionCalls = json.select("max_function_calls").asOpt[Int].getOrElse(10),
      responses = json.select("responses").asOpt[Boolean].getOrElse(false),
      reasoningInput = json.select("reasoning_input").asOptString.filter(_.trim.nonEmpty),
    )
  }
}

case class OpenAiChatClientOptions(
  model: String = OpenAiModels.GPT_4_O_MINI,
  frequency_penalty: Option[Double] = None,
  logit_bias: Option[Map[String, Int]] = None,
  logprobs: Option[Boolean] = None,
  stream: Option[Boolean] = Some(false),
  top_logprobs: Option[Int] = None,
  max_tokens: Option[Int] = None,
  n: Option[Int] = None,
  seed: Option[Int] = None,
  presence_penalty: Option[Double] = None,
  response_format: Option[String] = None,
  stop: Option[String] = None,
  _temperature: Option[Float] = None,
  _topP: Option[Float] = None,
  user: Option[String] = None,
  tools: Option[Seq[JsValue]] = None,
  tool_choice: Option[Seq[JsValue]] =  None,
  wasmTools: Seq[String] = Seq.empty,
  mcpConnectors: Seq[String] = Seq.empty,
  a2aConnectors: Seq[String] = Seq.empty,
  searchEngines: Seq[String] = Seq.empty,
  allowConfigOverride: Boolean = true,
  mcpIncludeFunctions: Seq[String] = Seq.empty,
  mcpExcludeFunctions: Seq[String] = Seq.empty,
  maxFunctionCalls: Int = 10,
  // opt-in native OpenAI Responses API (`POST /responses`). Off by default: most OpenAI-compatible
  // providers have no such endpoint, and the default degradation to /chat/completions is right for them.
  responses: Boolean = false,
  // how the provider takes back the reasoning of the assistant messages (`reasoning_content`, `reasoning`,
  // `reasoning_details`, `thinking`, `none`): known from its kind and its host when not set (see ReasoningInput)
  reasoningInput: Option[String] = None,
) extends ChatOptions {

  lazy val wasmToolsNoInline: Seq[String] = wasmTools.filterNot(_.startsWith("__inline_"))

  lazy val wasmToolsInline: Seq[String] = wasmTools.filter(_.startsWith("__inline_"))

  //override def temperature: Float = _temperature.getOrElse(1.0f)

  override def json: JsObject = Json.obj(
    "model" -> model,
    "frequency_penalty" -> frequency_penalty,
    "logit_bias" -> logit_bias,
    "logprobs" -> logprobs,
    "top_logprobs" -> top_logprobs,
    "max_tokens" -> max_tokens,
    "n" -> n,
    "presence_penalty" -> presence_penalty,
    "response_format" -> response_format,
    "seed" -> seed,
    "stop" -> stop,
    "stream" -> stream,
    "temperature" -> _temperature,
    "top_p" -> _topP,
    "tools" -> tools,
    "tool_choice" -> tool_choice,
    "user" -> user,
    "tool_functions" -> JsArray(wasmTools.map(_.json)),
    "mcp_connectors" -> JsArray(mcpConnectors.map(_.json)),
    "a2a_connectors" -> JsArray(a2aConnectors.map(_.json)),
    "search_engines" -> JsArray(searchEngines.map(_.json)),
    "mcp_include_functions" -> JsArray(mcpIncludeFunctions.map(_.json)),
    "mcp_exclude_functions" -> JsArray(mcpExcludeFunctions.map(_.json)),
    "allow_config_override" -> allowConfigOverride,
    "max_function_calls" -> maxFunctionCalls,
    "responses" -> responses,
    "reasoning_input" -> reasoningInput,
  )

  def jsonForCall: JsObject = optionsCleanup(json - "max_function_calls" - "wasm_tools" - "tool_functions" - "mcp_connectors" - "a2a_connectors" - "search_engines" - "allow_config_override" - "mcp_include_functions" - "mcp_exclude_functions" - "responses" - "reasoning_input")
}

class OpenAiChatClient(val api: OpenAiApi, val options: OpenAiChatClientOptions, id: String, providerName: String, modelsPath: String = "/models", completion: Boolean = true, accumulateStreamConsumptions: Boolean = false, tokenizePath: Option[String] = None) extends ChatClient with NativeResponsesSupport {

  // The `/tokenize` route of a vLLM server (`connection.tokenize_path`): it applies the chat template of the model to
  // the messages and the tools, and counts. A path is taken from the root of the server, an url as it is
  override def countTokens(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Option[Either[JsValue, Long]]] = tokenizePath match {
    case None => Future.successful(None)
    case Some(path) =>
      val body = originalBody.asObject - "messages" - "provider"
      val mergedOptions = ClientTools.merged(options.jsonForCall, body, options.allowConfigOverride, attrs)
      val finalModel = mergedOptions.select("model").asOptString.orElse(computeModel(mergedOptions)).getOrElse("--")
      val reasoning = reasoningInput(finalModel.some)
      val tools = mergedOptions.select("tools").asOpt[JsArray].filter(_.value.nonEmpty).map(t => Json.obj("tools" -> t)).getOrElse {
        if (api.supportsTools && (options.wasmTools.nonEmpty || options.mcpConnectors.nonEmpty || options.searchEngines.nonEmpty)) {
          LlmFunctions.toolsWithInline(options.wasmToolsNoInline, options.wasmToolsInline, options.mcpConnectors, options.mcpIncludeFunctions, options.mcpExcludeFunctions, attrs, options.searchEngines)
        } else Json.obj()
      }
      val payload = Json.obj("model" -> finalModel, "messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.OpenAi, reasoning), "add_generation_prompt" -> true) ++ tools
      val url = if (path.startsWith("http://") || path.startsWith("https://")) path else ProviderQuotas.endpointOf(api.baseUrl) + (if (path.startsWith("/")) path else s"/$path")
      api.rawJsonCallTo("POST", url, payload).map { resp =>
        if (resp.status == 200) {
          val json = resp.json
          Some(json.select("count").asOpt[Long].orElse(json.select("tokens").asOpt[JsArray].map(_.value.size.toLong)).toRight(Json.obj("error" -> "no count in the answer of the tokenize route")))
        } else Some(Left(ProviderHelpers.errorBodyJson(resp.status, resp.body)))
      }
  }

  override def computeModel(payload: JsValue): Option[String] = payload.select("model").asOpt[String].orElse(options.model.some)

  /** how this provider takes back the reasoning of the assistant messages, for a call to `model` */
  def reasoningInput(model: Option[String]): ReasoningInput = {
    options.reasoningInput.flatMap(name => ReasoningInput.fromName(name, model))
      .getOrElse(ReasoningInput.forOpenAiApi(providerName, api.baseUrl, model))
  }

  override def supportsTools: Boolean = api.supportsTools
  override def supportsStreaming: Boolean = api.supportsStreaming
  override def supportsCompletion: Boolean = completion //api.supportsCompletion

  // OpenAI calls the limit of an answer `max_completion_tokens`, and its reasoning models refuse `max_tokens`. The
  // other providers this client serves are sent what they were given: `max_tokens` is the name about every
  // openai compatible api knows, and many of them know no other
  override def transformOpenAIInputBodyToProviderInputBody(inputBody: JsObject): JsObject = {
    inputBody.select("max_tokens").asOpt[Long] match {
      case Some(maxTokens) if providerName == "openai" => inputBody - "max_tokens" ++ Json.obj("max_completion_tokens" -> maxTokens)
      case _ => inputBody
    }
  }

  override def stream(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    val body = originalBody.asObject - "messages" - "provider"
    val _mergedOptions = ClientTools.merged(options.jsonForCall, body, options.allowConfigOverride, attrs)
    val finalModel = _mergedOptions.select("model").asOptString.orElse(computeModel(_mergedOptions)).getOrElse("--")
    val mergedOptions = (if (finalModel.contains("search-preview")) (_mergedOptions - "n" - "top_p" - "temperature" - "stop" - "presence_penalty" - "frequency_penalty" - "logprobs" - "top_logprobs" - "max_completion_tokens" - "logit_bias" - "seed") else _mergedOptions).applyOn(transformOpenAIInputBodyToProviderInputBody)
    val hasToolsInRequest = body.select("tools").asOpt[JsArray].exists(_.value.nonEmpty)
    val reasoning = reasoningInput(finalModel.some)
    val acc = new UsageAccumulator()
    // tracks whether this stream already pushed its analytics slug, so that seeing the final state twice
    // updates the entry instead of duplicating it
    val streamSlugWritten = new java.util.concurrent.atomic.AtomicBoolean(false)
    val callF = if (!hasToolsInRequest && api.supportsTools && (options.wasmTools.nonEmpty || options.mcpConnectors.nonEmpty || options.a2aConnectors.nonEmpty || options.searchEngines.nonEmpty)) {
      attrs.put(com.cloud.apim.otoroshi.extensions.aigateway.entities.A2ASupport.A2AConnectorsKey -> options.a2aConnectors)
      val tools = LlmFunctions.tools(options.wasmTools, options.mcpConnectors, options.mcpIncludeFunctions, options.mcpExcludeFunctions, attrs, options.searchEngines)
      val nameToFunction = LlmFunctions.nameToFunction(options.wasmToolsNoInline)
      api.streamWithToolSupport("POST", "/chat/completions", Some(mergedOptions ++ tools ++ Json.obj("messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.OpenAi, reasoning))), options.mcpConnectors, attrs, nameToFunction, options.maxFunctionCalls, 0, acc, reasoning)
    } else {
      api.stream("POST", "/chat/completions", Some(mergedOptions ++ Json.obj("messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.OpenAi, reasoning))), acc)
    }
    callF.map {
      case Left(err) => err.left
      case Right((source, resp)) =>
        (source: Source[OpenAiChatResponseChunk, Any])
          .applyOnIf(accumulateStreamConsumptions)(
            _.map { chunk =>
              // a stream ends on any finish reason, not just "stop": truncation ("length"), tool calls or a
              // content filter end it too, and skipping those left the call with no usage, no cost and no
              // budget consumption at all. With `stream_options.include_usage` the usage lands in a chunk
              // after the one carrying the finish reason, so the final state is seen twice - the second pass
              // replaces the first slug rather than adding a second one.
              if (chunk.usage.nonEmpty || chunk.choices.exists(_.finish_reason.isDefined)) {
                val tokensUsage = acc.usage()
                val usage = ChatResponseMetadata(
                  ChatResponseMetadataRateLimit(
                    requestsLimit = resp.header("x-ratelimit-limit-requests").map(_.toLong).getOrElse(-1L),
                    requestsRemaining = resp.header("x-ratelimit-remaining-requests").map(_.toLong).getOrElse(-1L),
                    tokensLimit = resp.header("x-ratelimit-limit-tokens").map(_.toLong).getOrElse(-1L),
                    tokensRemaining = resp.header("x-ratelimit-remaining-tokens").map(_.toLong).getOrElse(-1L),
                  ),
                  tokensUsage,
                  None
                )
                val duration: Long = resp.header("openai-processing-ms").map(_.toLong).getOrElse(0L)
                val slug = Json.obj(
                  "provider_kind" -> providerName,
                  "provider" -> id,
                  "duration" -> duration,
                  "model" -> finalModel.json,
                  "rate_limit" -> usage.rateLimit.json,
                  "usage" -> usage.usage.json
                ).applyOnWithOpt(usage.cache) {
                  case (obj, cache) => obj ++ Json.obj("cache" -> cache.json)
                }
                attrs.update(ChatClient.ApiUsageKey -> usage)
                attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
                  case Some(obj@JsObject(_)) => {
                    val arr = obj.select("ai").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                    val newArr = if (streamSlugWritten.getAndSet(true) && arr.nonEmpty) arr.init :+ slug else arr :+ slug
                    obj ++ Json.obj("ai" -> newArr)
                  }
                  case _ => {
                    streamSlugWritten.set(true)
                    Json.obj("ai" -> Seq(slug))
                  }
                }
              }
              chunk
            }
          )
          .applyOnIf(!accumulateStreamConsumptions)(
            // a chunk with a `usage` is read for the consumption, then dropped only when that is all it carries
            // (OpenAI's last chunk, `choices: []`): Gemini puts a `usage` on its text chunks too, and dropping
            // those streamed answers without their text. The usage is not passed on either way (see the map below).
            _.filterNot { chunk =>
              if (chunk.usage.nonEmpty) {
                val tokensUsage = acc.usage()
                val usage = ChatResponseMetadata(
                  ChatResponseMetadataRateLimit(
                    requestsLimit = resp.header("x-ratelimit-limit-requests").map(_.toLong).getOrElse(-1L),
                    requestsRemaining = resp.header("x-ratelimit-remaining-requests").map(_.toLong).getOrElse(-1L),
                    tokensLimit = resp.header("x-ratelimit-limit-tokens").map(_.toLong).getOrElse(-1L),
                    tokensRemaining = resp.header("x-ratelimit-remaining-tokens").map(_.toLong).getOrElse(-1L),
                  ),
                  tokensUsage,
                  None
                )
                val duration: Long = resp.header("openai-processing-ms").map(_.toLong).getOrElse(0L)
                val slug = Json.obj(
                  "provider_kind" -> providerName,
                  "provider" -> id,
                  "duration" -> duration,
                  "model" -> finalModel.json,
                  "rate_limit" -> usage.rateLimit.json,
                  "usage" -> usage.usage.json
                ).applyOnWithOpt(usage.cache) {
                  case (obj, cache) => obj ++ Json.obj("cache" -> cache.json)
                }
                attrs.update(ChatClient.ApiUsageKey -> usage)
                // several chunks may carry a usage (Gemini: every one): the last one seen replaces the slug
                // this stream already wrote instead of adding one more
                attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
                  case Some(obj@JsObject(_)) => {
                    val arr = obj.select("ai").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                    val newArr = if (streamSlugWritten.getAndSet(true) && arr.nonEmpty) arr.init :+ slug else arr :+ slug
                    obj ++ Json.obj("ai" -> newArr)
                  }
                  case _ => {
                    streamSlugWritten.set(true)
                    Json.obj("ai" -> Seq(slug))
                  }
                }
                chunk.choices.isEmpty
              } else {
                false
              }
            }
          )
          .map { chunk =>
            ChatResponseChunk(
              id = chunk.id,
              created = chunk.created,
              model = chunk.model,
              choices = chunk.choices.map { choice =>
                ChatResponseChunkChoice(
                  index = choice.index.map(_.toLong).getOrElse(0L),
                  delta = choice.delta.map(_.asChatResponseChunkChoiceDelta).getOrElse(ChatResponseChunkChoiceDelta(None)),
                  finishReason = choice.finish_reason
                )
              }
            )
          }.right
    }
  }

  override def call(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    val body = originalBody.asObject - "messages" - "provider"
    val _mergedOptions = ClientTools.merged(options.jsonForCall, body, options.allowConfigOverride, attrs)
    val finalModel = _mergedOptions.select("model").asOptString.orElse(computeModel(_mergedOptions)).getOrElse("--")
    val mergedOptions = (if (finalModel.contains("search-preview")) (_mergedOptions - "n" - "top_p" - "temperature" - "stop" - "presence_penalty" - "frequency_penalty" - "logprobs" - "top_logprobs" - "max_completion_tokens" - "logit_bias" - "seed") else _mergedOptions).applyOn(transformOpenAIInputBodyToProviderInputBody)
    val hasToolsInRequest = body.select("tools").asOpt[JsArray].exists(_.value.nonEmpty)
    val reasoning = reasoningInput(finalModel.some)
    val acc = new UsageAccumulator()
    val callF = if (!hasToolsInRequest && api.supportsTools && (options.wasmTools.nonEmpty || options.mcpConnectors.nonEmpty || options.a2aConnectors.nonEmpty || options.searchEngines.nonEmpty)) {
      attrs.put(com.cloud.apim.otoroshi.extensions.aigateway.entities.A2ASupport.A2AConnectorsKey -> options.a2aConnectors)
      val tools = LlmFunctions.toolsWithInline(options.wasmToolsNoInline, options.wasmToolsInline, options.mcpConnectors, options.mcpIncludeFunctions, options.mcpExcludeFunctions, attrs, options.searchEngines)
      val nameToFunction = LlmFunctions.nameToFunction(options.wasmToolsNoInline)
      // println(s"tools added: ${tools.prettify}")
      api.callWithToolSupport("POST", "/chat/completions", Some(mergedOptions ++ tools ++ Json.obj("messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.OpenAi, reasoning))), options.mcpConnectors, attrs, nameToFunction, options.maxFunctionCalls, 0, acc, reasoning)
    } else {
      api.call("POST", "/chat/completions", Some(mergedOptions ++ Json.obj("messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.OpenAi, reasoning))), acc)
    }
    callF.map {
      case Left(err) => err.left
      case Right(resp) =>
        val usage = ChatResponseMetadata(
          ChatResponseMetadataRateLimit(
            requestsLimit = resp.headers.getIgnoreCase("x-ratelimit-limit-requests").map(_.toLong).getOrElse(-1L),
            requestsRemaining = resp.headers.getIgnoreCase("x-ratelimit-remaining-requests").map(_.toLong).getOrElse(-1L),
            tokensLimit = resp.headers.getIgnoreCase("x-ratelimit-limit-tokens").map(_.toLong).getOrElse(-1L),
            tokensRemaining = resp.headers.getIgnoreCase("x-ratelimit-remaining-tokens").map(_.toLong).getOrElse(-1L),
          ),
          acc.usage(),
          None
        )
        val duration: Long = resp.headers.getIgnoreCase("openai-processing-ms").map(_.toLong).getOrElse(0L)
        val slug = Json.obj(
          "provider_kind" -> providerName,
          "provider" -> id,
          "duration" -> duration,
          "model" -> finalModel.json,
          "rate_limit" -> usage.rateLimit.json,
          "usage" -> usage.usage.json
        ).applyOnWithOpt(usage.cache) {
          case (obj, cache) => obj ++ Json.obj("cache" -> cache.json)
        }
        attrs.update(ChatClient.ApiUsageKey -> usage)
        attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
          case Some(obj@JsObject(_)) => {
            val arr = obj.select("ai").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
            val newArr = arr ++ Seq(slug)
            obj ++ Json.obj("ai" -> newArr)
          }
          case None => Json.obj("ai" -> Seq(slug))
        }
        val messages = resp.body.select("choices").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map { obj =>
          val role = obj.select("message").select("role").asOpt[String].getOrElse("user")
          val content = obj.select("message").select("content").asOpt[String].getOrElse("")
          ChatGeneration(ChatMessage.output(role, content, None, obj))
        }
        Right(ChatResponse(messages, usage, resp.body))
      }
  }

  override def completion(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    val body = originalBody.asObject - "messages" - "provider" - "prompt"
    val _mergedOptions = ClientTools.merged(options.jsonForCall, body, options.allowConfigOverride, attrs)
    val finalModel = _mergedOptions.select("model").asString
    val mergedOptions = (if (finalModel.contains("search-preview")) (_mergedOptions - "n" - "top_p" - "temperature" - "stop" - "presence_penalty" - "frequency_penalty" - "logprobs" - "top_logprobs" - "max_completion_tokens" - "logit_bias" - "seed") else _mergedOptions).applyOn(transformOpenAIInputBodyToProviderInputBody)
    val acc = new UsageAccumulator()
    val callF = api.call("POST", "/completions", Some(mergedOptions ++ Json.obj("prompt" -> prompt.messages.head.content)), acc)
    callF.map {
      case Left(err) => err.left
      case Right(resp) =>
      val tokensUsage = acc.usage()
      val usage = ChatResponseMetadata(
        ChatResponseMetadataRateLimit(
          requestsLimit = resp.headers.getIgnoreCase("x-ratelimit-limit-requests").map(_.toLong).getOrElse(-1L),
          requestsRemaining = resp.headers.getIgnoreCase("x-ratelimit-remaining-requests").map(_.toLong).getOrElse(-1L),
          tokensLimit = resp.headers.getIgnoreCase("x-ratelimit-limit-tokens").map(_.toLong).getOrElse(-1L),
          tokensRemaining = resp.headers.getIgnoreCase("x-ratelimit-remaining-tokens").map(_.toLong).getOrElse(-1L),
        ),
        tokensUsage,
        None
      )
      val duration: Long = resp.headers.getIgnoreCase("openai-processing-ms").map(_.toLong).getOrElse(0L)
      val slug = Json.obj(
        "provider_kind" -> providerName,
        "provider" -> id,
        "duration" -> duration,
        "model" -> finalModel.json,
        "rate_limit" -> usage.rateLimit.json,
        "usage" -> usage.usage.json
      ).applyOnWithOpt(usage.cache) {
        case (obj, cache) => obj ++ Json.obj("cache" -> cache.json)
      }
      attrs.update(ChatClient.ApiUsageKey -> usage)
      attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
        case Some(obj@JsObject(_)) => {
          val arr = obj.select("ai").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
          val newArr = arr ++ Seq(slug)
          obj ++ Json.obj("ai" -> newArr)
        }
        case None => Json.obj("ai" -> Seq(slug))
      }
      val messages = resp.body.select("choices").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map { obj =>
        val content = obj.select("text").asString
        ChatGeneration(ChatMessage.output("assistant", content, None, obj))
      }
      Right(ChatResponse(messages, usage, resp.body))
    }
  }

  override def listModels(raw: Boolean, attrs: TypedMap)(using ec: ExecutionContext): Future[Either[JsValue, List[String]]] = {
    api.rawCall("GET", modelsPath, None).map { resp =>
      if (resp.status == 200) {
        Right(resp.json.select("data").as[List[JsObject]].map(obj => obj.select("id").asString)
          //.applyOnIf(providerName.toLowerCase() == "openai")(_.filter(v => v.toLowerCase.startsWith("gpt") || v.toLowerCase.startsWith("o1")))
        )
      } else {
        Left(Json.obj("error" -> s"bad response code: ${resp.status}"))
      }
    }
  }

  ////////////////////////////////////////////////////////////////////////////////////////////////////
  //  native /responses (enabled by the `responses` option, off by default)
  ////////////////////////////////////////////////////////////////////////////////////////////////////

  override protected def responsesEnabled: Boolean = options.responses
  override protected def responsesProviderKind: String = providerName
  override protected def responsesProviderId: String = id
  override protected def responsesChatOptions: JsObject = options.jsonForCall
  override protected def responsesAllowConfigOverride: Boolean = options.allowConfigOverride
  override protected def responsesSupportsTools: Boolean = api.supportsTools
  override protected def responsesToolsOptions: NativeResponsesToolsOptions = NativeResponsesToolsOptions(
    wasmToolsNoInline = options.wasmToolsNoInline,
    wasmToolsInline = options.wasmToolsInline,
    mcpConnectors = options.mcpConnectors,
    a2aConnectors = options.a2aConnectors,
    searchEngines = options.searchEngines,
    mcpIncludeFunctions = options.mcpIncludeFunctions,
    mcpExcludeFunctions = options.mcpExcludeFunctions,
    maxFunctionCalls = options.maxFunctionCalls,
  )
  override protected def responsesRawCall(body: JsValue)(using ec: ExecutionContext, env: Env): Future[WSResponse] = api.rawCall("POST", "/responses", body.some)
  override protected def responsesRawStream(body: JsValue)(using ec: ExecutionContext, env: Env): Future[WSResponse] = api.rawStream("POST", "/responses", (body.asObject ++ Json.obj("stream" -> true)).some)
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                       OpenAI Embedding                                         ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class OpenAiEmbeddingModelClientOptions(raw: JsObject) {
  lazy val model: String = raw.select("model").asOpt[String].getOrElse("text-embedding-3-small")
}

object OpenAiEmbeddingModelClientOptions {
  def fromJson(raw: JsObject): OpenAiEmbeddingModelClientOptions = OpenAiEmbeddingModelClientOptions(raw)
}

class OpenAiEmbeddingModelClient(val api: OpenAiApi, val options: OpenAiEmbeddingModelClientOptions, id: String) extends EmbeddingModelClient {

  override def embed(opts: EmbeddingClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, EmbeddingResponse]] = {
    val finalModel: String = opts.model.getOrElse(options.model)
    api.rawCall("POST", "/embeddings", (options.raw ++ Json.obj("input" -> opts.input, "model" -> finalModel)).some).map { resp =>
      if (resp.status == 200) {
        val responseModel = resp.json.select("model").asOptString.getOrElse(finalModel)
        Right(EmbeddingResponse(
          model = responseModel,
          embeddings = resp.json.select("data").as[Seq[JsObject]].map(o => Embedding(o.select("embedding").as[Array[Float]])),
          metadata = EmbeddingResponseMetadata(
            resp.json.select("usage").select("total_tokens").asOpt[Long].orElse(
              resp.json.select("usage").select("prompt_tokens").asOpt[Long]
            ).getOrElse(-1L)
          ),
        ))
      } else {
        Left(Json.obj("status" -> resp.status, "body" -> resp.json))
      }
    }
  }
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                    OpenAI Moderation Models                                    ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class OpenAiModerationModelClientOptions(raw: JsObject) {
  lazy val model: String = raw.select("model").asOpt[String].getOrElse("omni-moderation-latest")
}

object OpenAiModerationModelClientOptions {
  def fromJson(raw: JsObject): OpenAiModerationModelClientOptions = OpenAiModerationModelClientOptions(raw)
}

class OpenAiModerationModelClient(val api: OpenAiApi, val options: OpenAiModerationModelClientOptions, id: String) extends ModerationModelClient {

  override def moderate(opts: ModerationModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ModerationResponse]] = {
    val finalModel: String = opts.model.getOrElse(options.model)
    val body = Json.obj(
      "input" -> JsArray(opts.input.map(_.openaiJson)),
      "model" -> finalModel
    )
    api.rawCall("POST", "/moderations", body.some).map { resp =>
      if (resp.status == 200) {
        val headers = resp.headers.view.mapValues(_.last).toMap
        Right(ModerationResponse(
          id = resp.json.select("id").asOptString,
          model = resp.json.select("model").asString,
          moderationResults = resp.json.select("results").as[Seq[JsObject]].map(o => ModerationResult(
            o.select("flagged").asOpt[Boolean].getOrElse(false),
            o.select("categories").asOpt[JsObject].getOrElse(Json.obj()),
            o.select("category_scores").asOpt[JsObject].getOrElse(Json.obj())
          )),
          metadata = ModerationResponseMetadata(
            usage = ModerationResponseMetadataUsage.fromJson(resp.json.select("usage").asOpt[JsValue].getOrElse(Json.obj())),
            rateLimit = ChatResponseMetadataRateLimit(
              requestsLimit = headers.getIgnoreCase("x-ratelimit-limit-requests").map(_.toLong).getOrElse(-1L),
              requestsRemaining = headers.getIgnoreCase("x-ratelimit-remaining-requests").map(_.toLong).getOrElse(-1L),
              tokensLimit = headers.getIgnoreCase("x-ratelimit-limit-tokens").map(_.toLong).getOrElse(-1L),
              tokensRemaining = headers.getIgnoreCase("x-ratelimit-remaining-tokens").map(_.toLong).getOrElse(-1L),
            ), impacts = None, costs = None
          )
        ))
      } else {
        Left(Json.obj("status" -> resp.status, "body" -> resp.json))
      }
    }
  }
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                             Audio generation and transcription                                 ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
case class OpenAIAudioModelClientTtsOptions(raw: JsObject) {
  lazy val enabled: Boolean = raw.select("enabled").asOptBoolean.getOrElse(true)
  lazy val model: String = raw.select("model").asOptString.getOrElse("gpt-4o-mini-tts")
  lazy val voice: String = raw.select("voice").asOptString.getOrElse("alloy")
  lazy val instructions: Option[String] = raw.select("instructions").asOptString
  lazy val responseFormat: Option[String] = raw.select("response_format").asOptString
  lazy val speed: Option[Double] = raw.select("speed").asOpt[Double]
}

object OpenAIAudioModelClientTtsOptions {
  def fromJson(raw: JsObject): OpenAIAudioModelClientTtsOptions = OpenAIAudioModelClientTtsOptions(raw)
}

case class OpenAIAudioModelClientSttOptions(raw: JsObject) {
  lazy val enabled: Boolean = raw.select("enabled").asOptBoolean.getOrElse(true)
  lazy val model: Option[String] = raw.select("model").asOptString
  lazy val language: Option[String] = raw.select("language").asOptString
  lazy val prompt: Option[String] = raw.select("prompt").asOptString
  lazy val responseFormat: Option[String] = raw.select("response_format").asOptString
  lazy val temperature: Option[Double] = raw.select("temperature").asOpt[Double]
}

object OpenAIAudioModelClientSttOptions {
  def fromJson(raw: JsObject): OpenAIAudioModelClientSttOptions = OpenAIAudioModelClientSttOptions(raw)
}

case class OpenAIAudioModelClientTranslationOptions(raw: JsObject) {
  lazy val enabled: Boolean = raw.select("enabled").asOptBoolean.getOrElse(true)
  lazy val model: Option[String] = raw.select("model").asOptString
  lazy val prompt: Option[String] = raw.select("prompt").asOptString
  lazy val responseFormat: Option[String] = raw.select("response_format").asOptString
  lazy val temperature: Option[Double] = raw.select("temperature").asOpt[Double]
}

object OpenAIAudioModelClientTranslationOptions {
  def fromJson(raw: JsObject): OpenAIAudioModelClientTranslationOptions = OpenAIAudioModelClientTranslationOptions(raw)
}

class OpenAIAudioModelClient(val api: OpenAiApi, val ttsOptions: OpenAIAudioModelClientTtsOptions, val sttOptions: OpenAIAudioModelClientSttOptions, val translationOptions: OpenAIAudioModelClientTranslationOptions, id: String) extends AudioModelClient {

  override def supportsTts: Boolean = ttsOptions.enabled
  override def supportsStt: Boolean = sttOptions.enabled
  override def supportsTranslation: Boolean = translationOptions.enabled

  override def listModels(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[AudioGenModel]]] = {
    Right(
      List(
        AudioGenModel("tts-1", "tts-1"),
        AudioGenModel("tts-1-hd", "tts-1-hd"),
        AudioGenModel("gpt-4o-mini-tts", "gpt-4o-mini-tts")
      )
    ).vfuture
  }

  override def listVoices(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[AudioGenVoice]]] = {
    List(
      "alloy", "ash", "ballad", "coral", "echo", "fable", "onyx", "nova", "sage", "shimmer", "verse"
    ).map(v => AudioGenVoice(v, v)).rightf
  }

  override def translate(opts: AudioModelClientTranslationInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, AudioTranscriptionResponse]] = {
    // the translation section first, then the transcription one, which used to be the only one read
    val model = opts.model.orElse(translationOptions.model).orElse(sttOptions.model)
    val prompt = opts.prompt.orElse(translationOptions.prompt).orElse(sttOptions.prompt)
    val responseFormat = opts.responseFormat.orElse(translationOptions.responseFormat).orElse(sttOptions.responseFormat)
    val temperature = opts.temperature.orElse(translationOptions.temperature).orElse(sttOptions.temperature)
    val parts = List(
      Multipart.FormData.BodyPart(
        "file",
        HttpEntity(ContentType.parse(opts.fileContentType).toOption.get, opts.fileLength, opts.file),
        Map("filename" -> opts.fileName.getOrElse("audio.mp3"))
      )
    ).applyOnWithOpt(model) {
        case (list, model) => list :+ Multipart.FormData.BodyPart(
          "model",
          HttpEntity(model.byteString),
        )
      }
      .applyOnWithOpt(responseFormat) {
        case (list, responseFormat) => list :+ Multipart.FormData.BodyPart(
          "response_format",
          HttpEntity(responseFormat.byteString),
        )
      }
      .applyOnWithOpt(prompt) {
        case (list, prompt) => list :+ Multipart.FormData.BodyPart(
          "prompt",
          HttpEntity(prompt.byteString),
        )
      }
      .applyOnWithOpt(temperature) {
        case (list, temperature) => list :+ Multipart.FormData.BodyPart(
          "temperature",
          HttpEntity(temperature.toString.byteString),
        )
      }
    val form = Multipart.FormData(parts*)
    api.rawCallForm("POST", "/audio/translations", form).map { response =>
      if (response.status == 200) {
        val body = response.json
        AudioTranscriptionResponse(body.select("text").asString, AudioTranscriptionResponseMetadata.fromOpenAiResponse(body.asObject, response.headers.view.mapValues(_.last).toMap)).right
      } else {
        Left(Json.obj("error" -> "Bad response", "body" -> s"Failed with status ${response.status}: ${response.body}"))
      }
    }
  }

  override def textToSpeech(opts: AudioModelClientTextToSpeechInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, (Source[ByteString, ?], String)]] = {
    val instructionsOpt: Option[String] = opts.instructions.orElse(ttsOptions.instructions)
    val responseFormatOpt: Option[String] = opts.responseFormat.orElse(ttsOptions.responseFormat)
    val speedOpt: Option[Double] = opts.speed.orElse(ttsOptions.speed)

    val body = Json.obj(
      "input" -> opts.input,
      "model" -> opts.model.getOrElse(ttsOptions.model).json,
      "voice" -> opts.voice.getOrElse(ttsOptions.voice).json,
    ).applyOnWithOpt(instructionsOpt) {
      case (obj, instructions) => obj ++ Json.obj("instructions" -> instructions)
    }.applyOnWithOpt(responseFormatOpt) {
      case (obj, responseFormat) => obj ++ Json.obj("response_format" -> responseFormat)
    }.applyOnWithOpt(speedOpt) {
      case (obj, speed) => obj ++ Json.obj("speed" -> speed)
    }

    api.rawCall("POST", "/audio/speech", body.some).map { response =>
      if (response.status == 200) {
        val contentType = response.contentType
        (response.bodyAsSource, contentType).right
      } else {
        Left(Json.obj("error" -> "Bad response", "body" -> s"Failed with status ${response.status}: ${response.body}"))
      }
    }
  }

  override def speechToText(opts: AudioModelClientSpeechToTextInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, AudioTranscriptionResponse]] = {
    val model = opts.model.orElse(sttOptions.model)
    val language = opts.language.orElse(sttOptions.language)
    val prompt = opts.prompt.orElse(sttOptions.prompt)
    val responseFormat = opts.responseFormat.orElse(sttOptions.responseFormat)
    val temperature = opts.responseFormat.orElse(sttOptions.temperature)
    val parts = List(
        Multipart.FormData.BodyPart(
          "file",
          HttpEntity(ContentType.parse(opts.fileContentType).toOption.get, opts.fileLength, opts.file),
          Map("filename" -> opts.fileName.getOrElse("audio.mp3"))
        )
      ).applyOnWithOpt(model) {
        case (list, model) => list :+ Multipart.FormData.BodyPart(
          "model",
          HttpEntity(model.byteString),
        )
      }.applyOnWithOpt(language) {
        case (list, language) => list :+ Multipart.FormData.BodyPart(
          "language",
          HttpEntity(language.byteString),
        )
      }
      .applyOnWithOpt(responseFormat) {
        case (list, responseFormat) => list :+ Multipart.FormData.BodyPart(
          "response_format",
          HttpEntity(responseFormat.byteString),
        )
      }
      .applyOnWithOpt(prompt) {
        case (list, prompt) => list :+ Multipart.FormData.BodyPart(
          "prompt",
          HttpEntity(prompt.byteString),
        )
      }
      .applyOnWithOpt(temperature) {
        case (list, temperature) => list :+ Multipart.FormData.BodyPart(
          "temperature",
          HttpEntity(temperature.toString.byteString),
        )
      }
    val form = Multipart.FormData(parts*)
    api.rawCallForm("POST", "/audio/transcriptions", form).map { response =>
      if (response.status == 200) {
        val body = response.json
        AudioTranscriptionResponse(body.select("text").asString, AudioTranscriptionResponseMetadata.fromOpenAiResponse(body.asObject, response.headers.view.mapValues(_.last).toMap)).right
      } else {
        Left(Json.obj("error" -> "Bad response", "body" -> s"Failed with status ${response.status}: ${response.body}"))
      }
    }
  }
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                     OpenAI Images Gen                                          ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class OpenAiImageModelClientOptions(raw: JsObject) {
  lazy val enabled: Boolean = raw.select("enabled").asOptBoolean.getOrElse(true)
  lazy val background: Option[String] = raw.select("background").asOptString
  lazy val model: Option[String] = raw.select("model").asOptString
  lazy val moderation: Option[String] = raw.select("moderation").asOptString
  lazy val n: Option[Int] = raw.select("n").asOptInt
  lazy val outputCompression: Option[Int] = raw.select("output_compression").asOptInt
  lazy val outputFormat: Option[String] = raw.select("output_format").asOptString
  lazy val responseFormat: Option[String] = raw.select("response_format").asOptString
  lazy val quality: Option[String] = raw.select("quality").asOptString
  lazy val size: Option[String] = raw.select("size").asOptString
  lazy val style: Option[String] = raw.select("style").asOptString
}

object OpenAiImageModelClientOptions {
  def fromJson(raw: JsObject): OpenAiImageModelClientOptions = OpenAiImageModelClientOptions(raw)
}

case class OpenAiImageEditionModelClientOptions(raw: JsObject) {
  lazy val enabled: Boolean = raw.select("enabled").asOptBoolean.getOrElse(true)
  lazy val background: Option[String] = raw.select("background").asOptString
  lazy val model: Option[String] = raw.select("model").asOptString
  lazy val n: Option[Int] = raw.select("n").asOptInt
  lazy val responseFormat: Option[String] = raw.select("response_format").asOptString
  lazy val quality: Option[String] = raw.select("quality").asOptString
  lazy val size: Option[String] = raw.select("size").asOptString
}

object OpenAiImageEditionModelClientOptions {
  def fromJson(raw: JsObject): OpenAiImageEditionModelClientOptions = OpenAiImageEditionModelClientOptions(raw)
}

class OpenAiImageModelClient(val api: OpenAiApi, val genOptions: OpenAiImageModelClientOptions, editOptions: OpenAiImageEditionModelClientOptions, id: String) extends ImageModelClient {

  override def supportsGeneration: Boolean = genOptions.enabled
  override def supportsEdit: Boolean = editOptions.enabled

  override def generate(opts: ImageModelClientGenerationInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ImagesGenResponse]] = {
    val finalModel = opts.model.orElse(genOptions.model).getOrElse("gpt-image-1")
    val body = Json.obj(
        "prompt" -> opts.prompt,
        "size" -> "auto",
        "model" -> finalModel,
        "quality" -> "auto",
        "n" -> 1
      )
      .applyOnWithOpt(opts.background.orElse(genOptions.background)) { case (obj, background) => obj ++ Json.obj("background" -> background) }
      .applyOnWithOpt(opts.model.orElse(genOptions.model)) { case (obj, model) => obj ++ Json.obj("model" -> model) }
      .applyOnWithOpt(opts.moderation.orElse(genOptions.moderation)) { case (obj, moderation) => obj ++ Json.obj("moderation" -> moderation) }
      .applyOnWithOpt(opts.n.orElse(genOptions.n)) { case (obj, n) => obj ++ Json.obj("n" -> n) }
      .applyOnWithOpt(opts.outputCompression.orElse(genOptions.outputCompression)) { case (obj, outputCompression) => obj ++ Json.obj("output_compression" -> outputCompression) }
      .applyOnWithOpt(opts.outputFormat.orElse(genOptions.outputFormat)) { case (obj, outputFormat) => obj ++ Json.obj("output_format" -> outputFormat) }
      .applyOnWithOpt(opts.responseFormat.orElse(genOptions.responseFormat)) { case (obj, responseFormat) => obj ++ Json.obj("response_format" -> responseFormat) }
      .applyOnWithOpt(opts.quality.orElse(genOptions.quality)) { case (obj, quality) => obj ++ Json.obj("quality" -> quality) }
      .applyOnWithOpt(opts.size.orElse(genOptions.size)) { case (obj, size) => obj ++ Json.obj("size" -> size) }
      .applyOnWithOpt(opts.style.orElse(genOptions.style)) { case (obj, style) => obj ++ Json.obj("style" -> style) }

    api.rawCall("POST", "/images/generations", body.some).map { resp =>
      if (resp.status == 200) {
        val headers = resp.headers.view.mapValues(_.last).toMap
        Right(ImagesGenResponse(
          created = resp.json.select("created").asOpt[Long].getOrElse(-1L),
          images = resp.json.select("data").asOpt[Seq[JsObject]].map(_.map(o => ImagesGen(o.select("b64_json").asOpt[String], o.select("revised_prompt").asOpt[String], o.select("url").asOpt[String]))).getOrElse(Seq.empty),
          metadata = ImagesGenResponseMetadata(
            rateLimit = ChatResponseMetadataRateLimit(
              requestsLimit = headers.getIgnoreCase("x-ratelimit-limit-requests").map(_.toLong).getOrElse(-1L),
              requestsRemaining = headers.getIgnoreCase("x-ratelimit-remaining-requests").map(_.toLong).getOrElse(-1L),
              tokensLimit = headers.getIgnoreCase("x-ratelimit-limit-tokens").map(_.toLong).getOrElse(-1L),
              tokensRemaining = headers.getIgnoreCase("x-ratelimit-remaining-tokens").map(_.toLong).getOrElse(-1L),
            ), impacts = None, costs = None,
            usage = ImagesGenResponseMetadataUsage(
              totalTokens = resp.json.at("usage.total_tokens").asOpt[Long].getOrElse(-1L),
              tokenInput = resp.json.at("usage.input_tokens").asOpt[Long].getOrElse(-1L),
              tokenOutput = resp.json.at("usage.output_tokens").asOpt[Long].getOrElse(-1L),
              tokenText = resp.json.at("usage.input_tokens_details.text_tokens").asOpt[Long].getOrElse(-1L),
              tokenImage = resp.json.at("usage.input_tokens_details.image_tokens").asOpt[Long].getOrElse(-1L),
            )
          )
        ))
      } else {
        Left(Json.obj("status" -> resp.status, "body" -> resp.json))
      }
    }
  }


  override def edit(opts: ImageModelClientEditionInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ImagesGenResponse]] = {
    val finalModel = opts.model.orElse(editOptions.model).getOrElse("gpt-image-1")
    def field(name: String, value: String): Multipart.FormData.BodyPart = Multipart.FormData.BodyPart(name, HttpEntity(value.byteString))
    // one image goes as `image`, several as `image[]`, the way the OpenAI sdks send them
    val imageField = if (opts.images.size > 1) "image[]" else "image"
    val images = opts.images.map(i => Multipart.FormData.BodyPart(
      imageField,
      HttpEntity(ContentType.parse(i.contentType).toOption.getOrElse(ContentType(MediaTypes.`image/png`)), i.length, i.bytes),
      Map("filename" -> i.name.getOrElse("image.png"))
    ))
    val fields = Seq(
      Some("prompt" -> opts.prompt),
      Some("model" -> finalModel),
      opts.background.orElse(editOptions.background).map("background" -> _),
      opts.n.orElse(editOptions.n).map(n => "n" -> n.toString),
      opts.responseFormat.orElse(editOptions.responseFormat).map("response_format" -> _),
      opts.quality.orElse(editOptions.quality).map("quality" -> _),
      opts.size.orElse(editOptions.size).map("size" -> _),
    ).flatten.map { case (name, value) => field(name, value) }
    val form = Multipart.FormData((images ++ fields)*)
    api.rawCallForm("POST", "/images/edits", form).map { resp =>
      if (resp.status == 200) {
        val headers = resp.headers.view.mapValues(_.last).toMap
        Right(ImagesGenResponse(
          created = resp.json.select("created").asOpt[Long].getOrElse(-1L),
          images = resp.json.select("data").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map(o => ImagesGen(o.select("b64_json").asOpt[String], o.select("revised_prompt").asOpt[String], o.select("url").asOpt[String])),
          metadata = ImagesGenResponseMetadata(
            rateLimit = ChatResponseMetadataRateLimit(
              requestsLimit = headers.getIgnoreCase("x-ratelimit-limit-requests").map(_.toLong).getOrElse(-1L),
              requestsRemaining = headers.getIgnoreCase("x-ratelimit-remaining-requests").map(_.toLong).getOrElse(-1L),
              tokensLimit = headers.getIgnoreCase("x-ratelimit-limit-tokens").map(_.toLong).getOrElse(-1L),
              tokensRemaining = headers.getIgnoreCase("x-ratelimit-remaining-tokens").map(_.toLong).getOrElse(-1L),
            ), impacts = None, costs = None,
            // every model counting its tokens gives them, as on a generation
            usage = ImagesGenResponseMetadataUsage(
              totalTokens = resp.json.at("usage.total_tokens").asOpt[Long].getOrElse(-1L),
              tokenInput = resp.json.at("usage.input_tokens").asOpt[Long].getOrElse(-1L),
              tokenOutput = resp.json.at("usage.output_tokens").asOpt[Long].getOrElse(-1L),
              tokenText = resp.json.at("usage.input_tokens_details.text_tokens").asOpt[Long].getOrElse(-1L),
              tokenImage = resp.json.at("usage.input_tokens_details.image_tokens").asOpt[Long].getOrElse(-1L),
            )
          )
        ))
      } else {
        Left(Json.obj("status" -> resp.status, "body" -> resp.json))
      }
    }
  }
}
