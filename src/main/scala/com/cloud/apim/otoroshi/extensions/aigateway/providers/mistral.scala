package com.cloud.apim.otoroshi.extensions.aigateway.providers

import com.cloud.apim.otoroshi.extensions.aigateway.decorators.FirstTokenSignal
import org.apache.pekko.http.scaladsl.model.{ContentType, HttpEntity, Multipart, Uri}
import org.apache.pekko.stream.scaladsl.{Framing, Source}
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.*
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{GenericApiResponseChoiceMessageToolCall, LlmFunctions}
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.libs.ws.WSResponse
import play.api.libs.ws.WSBodyWritables.given

import scala.concurrent.*
import scala.concurrent.duration.*


case class MistralAiApiResponse(status: Int, headers: Map[String, String], body: JsValue) {
  def toOpenAi: OpenAiApiResponse = OpenAiApiResponse(status, headers, body)
  def json: JsValue = Json.obj(
    "status" -> status,
    "headers" -> headers,
    "body" -> body,
  )
}
object MistralAiModels {
  val TINY = "open-mistral-7b"
  val MIXTRAL_7B = "open-mixtral-8x7b"
  val MIXTRAL_22B = "open-mixtral-8x22b"
  val CODESTRAL_MAMBA = "open-codestral-mamba"
  val MISTRAL_EMBED = "mistral-embed"
  val CODESTRAL_LATEST = "codestral-latest"
  val OPEN_MISTRAL_NEMO = "open-mistral-nemo"
  val MIXTRAL = "mistral-large-latest"
  val SMALL = "mistral-small-latest"
  val MEDIUM = "mistral-medium-latest"
  val LARGE = "mistral-large-latest"
}
object MistralAiApi {
  val baseUrl = "https://api.mistral.ai/v1"
}
class MistralAiApi(_baseUrl: String = MistralAiApi.baseUrl, token: String, timeout: FiniteDuration = 3.minutes, env: Env, providerId: Option[String] = None) extends ApiClient[MistralAiApiResponse, OpenAiChatResponseChunk] {

  val supportsTools: Boolean = true
  val supportsStreaming: Boolean = true
  override def supportsCompletion: Boolean = false

  lazy val baseUrl: String = {
    if (_baseUrl.startsWith("https://api.mistral.ai") && !_baseUrl.startsWith("https://api.mistral.ai/v1")) {
      s"${_baseUrl}/v1"
    } else {
      _baseUrl
    }
  }

  def rawCall(method: String, path: String, body: Option[JsValue])(using ec: ExecutionContext): Future[WSResponse] = {
    val url = s"${baseUrl}${path}"
    ProviderHelpers.logCall("Mistral", method, url, body)(using env)
    env.Ws
      .url(url)
      .withHttpHeaders(
        "Authorization" -> s"Bearer ${token}",
        "Accept" -> "application/json",
      ).applyOnWithOpt(body) {
        case (builder, body) => builder
          .addHttpHeaders("Content-Type" -> "application/json")
          .withBody(body)
      }
      .withMethod(method)
      .withRequestTimeout(timeout)
      .execute().observeQuotas("Mistral", url, token, providerId)(using ec, env)
  }

  def rawCallForm(method: String, path: String, body: Multipart)(using ec: ExecutionContext): Future[WSResponse] = {
    val url = s"${baseUrl}${path}"
    val uri = Uri(url)
    ProviderHelpers.logCall("Mistral", method, url, None)(using env)
    val entity = body.toEntity
    env.Ws
      .url(url)
      .withHttpHeaders(
        "Authorization" -> s"Bearer ${token}",
        "Accept" -> "application/json",
        "Host" -> uri.authority.host.toString(),
        "Content-Type" -> entity.contentType.toString()
      )
      .withBody(entity.dataBytes)
      .withMethod(method)
      .withRequestTimeout(timeout)
      .execute().observeQuotas("Mistral", url, token, providerId)(using ec, env)
  }

  def call(method: String, path: String, body: Option[JsValue], acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, MistralAiApiResponse]] = {
    rawCall(method, path, body)
      .map(r => ProviderHelpers.wrapResponse("Mistral", r, env) { resp =>
        acc.updateOpenai(resp.json.select("usage").asOpt[JsObject])
        MistralAiApiResponse(resp.status, resp.headers.view.mapValues(_.last).toMap, resp.json)
      })
  }

  override def callWithToolSupport(method: String, path: String, body: Option[JsValue], mcpConnectors: Seq[String], attrs: TypedMap, nameToFunction: Map[String, String], maxCalls: Int, currentCallCounter: Int, acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, MistralAiApiResponse]] = {
    if (currentCallCounter >= maxCalls) {
      return call(method, path, body, acc)
    }
    // TODO: accumulate consumptions ???
    if (body.flatMap(_.select("tools").asOpt[JsArray]).exists(_.value.nonEmpty)) {
      call(method, path, body, acc).map(_.map(_.toOpenAi)).flatMap {
        case Left(err) => err.leftf
        case Right(resp) if resp.finishBecauseOfToolCalls => {
          body match {
            case None => resp.toMistral.rightf
            case Some(body) => {
              val messages = body.select("messages").asOpt[Seq[JsObject]].getOrElse(Seq.empty) //.map(v => v.flatMap(o => ChatMessage.format.reads(o).asOpt)).getOrElse(Seq.empty)
              val toolCalls = resp.toolCalls
              // the reasoning that led to the calls goes back with them, as the `thinking` chunks Mistral wrote
              val reasoning = resp.choices.find(_.message.toolCalls.nonEmpty).map(c => Reasoning.of(MistralAiChatClient.normalizeMessage(c.message.raw))).getOrElse(Seq.empty)
              LlmFunctions.callToolsOpenai(toolCalls.map(tc => GenericApiResponseChoiceMessageToolCall(tc.raw)), mcpConnectors, "mistral", attrs, nameToFunction)(using ec, env)
                .flatMap { callResps =>
                  // val newMessages: Seq[JsValue] = messages.map(_.json) ++ callResps
                  val newMessages: Seq[JsValue] = messages ++ ReasoningToolLoop.openAi(callResps, MistralAiChatClient.reasoningContent(reasoning))
                  val newBody = body.asObject ++ Json.obj("messages" -> JsArray(newMessages))
                  callWithToolSupport(method, path, newBody.some, mcpConnectors, attrs, nameToFunction, maxCalls, currentCallCounter + 1, acc)
                }
            }
          }
        }
        case Right(resp) => resp.toMistral.rightf
      }
    } else {
      call(method, path, body, acc)
    }
  }


  override def stream(method: String, path: String, body: Option[JsValue], acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, (Source[OpenAiChatResponseChunk, ?], WSResponse)]] = {
    val url = s"${baseUrl}${path}"
    ProviderHelpers.logStream("Mistral", method, url, body)(using env)
    env.Ws
      .url(url)
      .withHttpHeaders(
        "Authorization" -> s"Bearer ${token}",
        "Accept" -> "application/json",
      ).applyOnWithOpt(body) {
        case (builder, body) => builder
          .addHttpHeaders("Content-Type" -> "application/json")
          .withBody(body.asObject ++ Json.obj(
            "stream" -> true,
            // "stream_options" -> Json.obj("include_usage" -> true)
          ))
      }
      .withMethod(method)
      .withRequestTimeout(timeout)
      .stream()
      .flatMap(r => ProviderHelpers.wrapStreamResponse("Mistral", r, env) { resp =>
        (resp.bodyAsSource
          .via(Framing.delimiter(ByteString("\n\n"), Int.MaxValue, false))
          .map(_.utf8String)
          .filter(_.startsWith("data: "))
          .map(_.replaceFirst("data: ", "").trim())
          .filter(_.nonEmpty)
          .takeWhile(_ != "[DONE]")
          .map(str => Json.parse(str))
          .map(json => MistralAiChatClient.normalizeStreamChunk(json))
          .map(json => OpenAiChatResponseChunk(json))
          .map { c =>
            acc.updateOpenaiChunk(c.usage)
            c
          }
        , resp)
      })
  }

  override def streamWithToolSupport(method: String, path: String, body: Option[JsValue], mcpConnectors: Seq[String], attrs: TypedMap, nameToFunction: Map[String, String], maxCalls: Int, currentCallCounter: Int, acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, (Source[OpenAiChatResponseChunk, ?], WSResponse)]] = {
    if (currentCallCounter >= maxCalls) {
      return stream(method, path, body, acc)
    }
    if (body.flatMap(_.select("tools").asOpt[JsArray]).exists(_.value.nonEmpty)) {
      val messages = body.get.select("messages").asOpt[Seq[JsObject]].getOrElse(Seq.empty) //.map(v => v.flatMap(o => ChatMessage.format.reads(o).asOpt)).getOrElse(Seq.empty)
      stream(method, path, body, acc).flatMap {
        case Left(err) => err.leftf
        case Right(res) => {
          var isToolCall = false
          var isToolCallEnded = false
          var toolCalls: Seq[OpenAiChatResponseChunkChoiceDeltaToolCall] = Seq.empty
          var toolCallArgs: scala.collection.mutable.ArraySeq[String] = scala.collection.mutable.ArraySeq.empty
          // the reasoning streamed before the calls, which goes back with them
          val streamedReasoning = new ReasoningAccumulator()
          val newSource = res._1.flatMapConcat { chunk =>
            if (!isToolCall) chunk.choices.headOption.flatMap(_.delta).foreach(delta => streamedReasoning.add(delta.reasoning_details))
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
              val a: Future[Either[JsValue, (Source[OpenAiChatResponseChunk, ?], WSResponse)]] = LlmFunctions.callToolsOpenai(calls, mcpConnectors, "mistral", attrs, nameToFunction)(using ec, env)
                .flatMap { callResps =>
                  // val newMessages: Seq[JsValue] = messages.map(_.json) ++ callResps
                  val newMessages: Seq[JsValue] = messages ++ ReasoningToolLoop.openAi(callResps, MistralAiChatClient.reasoningContent(streamedReasoning.result))
                  val newBody = body.get.asObject ++ Json.obj("messages" -> JsArray(newMessages))
                  streamWithToolSupport(method, path, newBody.some, mcpConnectors, attrs, nameToFunction, maxCalls, currentCallCounter + 1, acc)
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

object MistralAiChatClientOptions {
  def fromJson(json: JsValue): MistralAiChatClientOptions = {
    MistralAiChatClientOptions(
      model = json.select("model").asOpt[String].getOrElse(MistralAiModels.TINY),
      max_tokens = json.select("max_tokens").asOpt[Int],
      safe_prompt = json.select("safe_prompt").asOpt[Boolean],
      random_seed = json.select("random_seed").asOpt[Int],
      temperature = json.select("temperature").asOpt[Float],
      topP = json.select("topP").asOpt[Float].orElse(json.select("top_p").asOpt[Float]),
      tools = json.select("tools").asOpt[Seq[JsValue]],
      tool_choice = json.select("tool_choice").asOpt[Seq[JsValue]],
      wasmTools = json.select("wasm_tools").asOpt[Seq[String]].filter(_.nonEmpty).orElse(json.select("tool_functions").asOpt[Seq[String]]).getOrElse(Seq.empty),
      mcpConnectors = json.select("mcp_connectors").asOpt[Seq[String]].getOrElse(Seq.empty),
      a2aConnectors = json.select("a2a_connectors").asOpt[Seq[String]].getOrElse(Seq.empty),
      searchEngines = json.select("search_engines").asOpt[Seq[String]].getOrElse(Seq.empty),
      allowConfigOverride = json.select("allow_config_override").asOptBoolean.getOrElse(true),
      mcpIncludeFunctions = json.select("mcp_include_functions").asOpt[Seq[String]].getOrElse(Seq.empty),
      mcpExcludeFunctions = json.select("mcp_exclude_functions").asOpt[Seq[String]].getOrElse(Seq.empty),
      maxFunctionCalls = json.select("max_function_calls").asOpt[Int].getOrElse(10),
    )
  }
}

case class MistralAiChatClientOptions(
  model: String = MistralAiModels.TINY,
  safe_prompt: Option[Boolean] = Some(false),
  max_tokens: Option[Int] = None,
  random_seed: Option[Int] = None,
  temperature: Option[Float] = None,
  topP: Option[Float] = None,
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
) extends ChatOptions {

  lazy val wasmToolsNoInline: Seq[String] = wasmTools.filterNot(_.startsWith("__inline_"))

  lazy val wasmToolsInline: Seq[String] = wasmTools.filter(_.startsWith("__inline_"))

  override def json: JsObject = Json.obj(
    "model" -> model,
    "max_tokens" -> max_tokens,
    "random_seed" -> random_seed,
    "safe_prompt" -> safe_prompt,
    "temperature" -> temperature,
    "top_p" -> topP,
    "tool_functions" -> JsArray(wasmTools.map(_.json)),
    "mcp_connectors" -> JsArray(mcpConnectors.map(_.json)),
    "a2a_connectors" -> JsArray(a2aConnectors.map(_.json)),
    "search_engines" -> JsArray(searchEngines.map(_.json)),
    "allow_config_override" -> allowConfigOverride,
    "mcp_include_functions" -> JsArray(mcpIncludeFunctions.map(_.json)),
    "mcp_exclude_functions" -> JsArray(mcpExcludeFunctions.map(_.json)),
    "max_function_calls" -> maxFunctionCalls,
  ).applyOnWithOpt(tool_choice) {
    case (obj, tc) => obj ++ Json.obj("tool_choice" -> tc)
  }.applyOnWithOpt(tools) {
    case (obj, tc) => obj ++ Json.obj("tools" -> tc)
  }

  def jsonForCall: JsObject = optionsCleanup(json - "max_function_calls" - "wasm_tools" - "tool_functions" - "mcp_connectors" - "a2a_connectors" - "search_engines" - "allow_config_override" - "mcp_include_functions" - "mcp_exclude_functions")
}

object MistralAiChatClient {

  // Per the Mistral chat API, an assistant message `content` can be a plain string, `null`, or an
  // array of typed chunks: TextChunk | ImageURLChunk | DocumentURLChunk | ReferenceChunk | FileChunk |
  // ThinkChunk | AudioChunk. In reasoning mode it comes back as an array mixing `thinking` and `text`
  // chunks (a ThinkChunk nests its reasoning in a `thinking` array of TextChunk/ReferenceChunk).
  //
  // This normalizes any of those shapes into a message whose `content` is a plain string, routing each
  // chunk to the field OutputChatMessage understands: text -> content, thinking -> reasoning_content,
  // image_url -> images. Chunk types we have no model home for (document_url / file / reference /
  // input_audio) are preserved verbatim under `content_parts` so nothing is silently dropped; the
  // untouched original always remains in the raw response body regardless.
  /** the reasoning of an assistant message, as the `thinking` chunks of its content */
  def reasoningContent(reasoning: Seq[JsObject]): JsObject = {
    val chunks = Reasoning.toMistralChunks(reasoning)
    if (chunks.isEmpty) Json.obj() else Json.obj("content" -> JsArray(chunks))
  }

  def normalizeMessage(message: JsObject): JsObject = {
    message.select("content").asOpt[JsValue] match {
      case Some(JsString(_)) => message // already a plain string, nothing to normalize
      case Some(JsArray(chunks)) =>
        val content = new StringBuilder
        val reasoning = new StringBuilder
        // Mistral signs a reasoning it takes back across turns
        var signature: Option[String] = None
        val images = scala.collection.mutable.ArrayBuffer.empty[JsValue]
        val others = scala.collection.mutable.ArrayBuffer.empty[JsValue]
        chunks.foreach {
          case JsString(text) => content.append(text) // defensive: a bare string element
          case chunk => chunk.select("type").asOpt[String] match {
            case Some("text") => chunk.select("text").asOpt[String].foreach(content.append)
            case Some("thinking") =>
              chunk.select("thinking").asOpt[Seq[JsValue]].getOrElse(Seq.empty).foreach {
                case JsString(text) => reasoning.append(text)
                case part => part.select("text").asOpt[String].foreach(reasoning.append) // skip nested references
              }
              chunk.select("signature").asOptString.filter(_.nonEmpty).foreach(s => signature = s.some)
            case Some("image_url") => images.append(chunk)
            case _ => others.append(chunk) // document_url / file / reference / input_audio
          }
        }
        val existingImages = message.select("images").asOpt[Seq[JsValue]].getOrElse(Seq.empty)
        // omit `content` entirely when there is no text: a reasoning-only chunk must not look like an
        // empty-content delta downstream (asOptString would otherwise report a legitimate Some("")).
        (message - "content")
          .applyOnIf(content.nonEmpty) { _ ++ Json.obj("content" -> content.toString()) }
          .applyOnIf(reasoning.nonEmpty) { _ ++ Json.obj("reasoning_content" -> reasoning.toString()) }
          .applyOnIf(reasoning.nonEmpty || signature.isDefined) {
            _ ++ Json.obj("reasoning_details" -> Json.arr(Reasoning.textDetail(reasoning.toString(), Reasoning.Formats.Unknown, signature) ++ Json.obj("index" -> 0)))
          }
          .applyOnIf(images.nonEmpty) { _ ++ Json.obj("images" -> JsArray(existingImages ++ images)) }
          .applyOnIf(others.nonEmpty) { _ ++ Json.obj("content_parts" -> JsArray(others)) }
      case _ => message ++ Json.obj("content" -> "") // null or absent (e.g. tool-call only messages)
    }
  }

  // Streaming deltas carry the exact same `content` union as a full message: in reasoning mode a chunk's
  // `delta.content` arrives as an array of (partial) `thinking`/`text` chunks. We rewrite only those deltas
  // whose content is an array — flattening `text` into a string `content` and exposing the incremental
  // reasoning as `reasoning_content` — so OpenAiChatResponseChunkChoiceDelta reads them like any other
  // provider. String/null/absent content (role-only or tool-call deltas) passes through untouched.
  def normalizeStreamChunk(json: JsValue): JsValue = {
    json.select("choices").asOpt[Seq[JsObject]] match {
      case Some(choices) if choices.exists(_.select("delta").select("content").asOpt[JsArray].isDefined) =>
        val newChoices = choices.map { choice =>
          choice.select("delta").asOpt[JsObject] match {
            case Some(delta) if delta.select("content").asOpt[JsArray].isDefined =>
              choice ++ Json.obj("delta" -> normalizeMessage(delta))
            case _ => choice
          }
        }
        json.asObject ++ Json.obj("choices" -> JsArray(newChoices))
      case _ => json
    }
  }
}

class MistralAiChatClient(api: MistralAiApi, options: MistralAiChatClientOptions, id: String) extends ChatClient {

  override def supportsTools: Boolean = api.supportsTools
  override def supportsStreaming: Boolean = api.supportsStreaming
  override def supportsCompletion: Boolean = true
  override def computeModel(payload: JsValue): Option[String] = payload.select("model").asOpt[String].orElse(options.model.some)

  override def transformOpenAIInputBodyToProviderInputBody(inputBody: JsObject): JsObject = {
    val maxCompletionTokens = inputBody.select("max_completion_tokens").asOptLong
    //val reasoningEffort = inputBody.select("reasoning_effort").asOptString
    (inputBody - "max_completion_tokens")// - "reasoning_effort")
      .applyOnWithOpt(maxCompletionTokens) {
        case (obj, mct) => obj ++ Json.obj("max_tokens" -> mct)
      }
      // .applyOnWithOpt(reasoningEffort) {
      //   case (obj, value) => obj ++ Json.obj(
      //     "prompt_mode" -> "reasoning",
      //     "reasoning_effort" -> value
      //   )
      // }
  }

  override def listModels(raw: Boolean, attrs: TypedMap)(using ec: ExecutionContext): Future[Either[JsValue, List[String]]] = {
    api.rawCall("GET", "/models", None).map { resp =>
      if (resp.status == 200) {
        Right(resp.json.select("data").as[List[JsObject]].map(obj => obj.select("id").asString))
      } else {
        Left(Json.obj("error" -> s"bad response code: ${resp.status}"))
      }
    }
  }

  override def call(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    val obody = originalBody.asObject - "messages" - "provider"
    val mergedOptions = (ClientTools.merged(options.jsonForCall, obody, options.allowConfigOverride, attrs)).applyOn(transformOpenAIInputBodyToProviderInputBody)
    val finalModel = mergedOptions.select("model").asOptString.orElse(computeModel(mergedOptions)).getOrElse("--")
    val startTime = System.currentTimeMillis()
    val acc = new UsageAccumulator()
    val hasToolsInRequest = obody.select("tools").asOpt[JsArray].exists(_.value.nonEmpty)
    val callF = if (!hasToolsInRequest && api.supportsTools && (options.wasmTools.nonEmpty || options.mcpConnectors.nonEmpty || options.a2aConnectors.nonEmpty)) {
      attrs.put(com.cloud.apim.otoroshi.extensions.aigateway.entities.A2ASupport.A2AConnectorsKey -> options.a2aConnectors)
      val tools = LlmFunctions.toolsWithInline(options.wasmToolsNoInline, options.wasmToolsInline, options.mcpConnectors, options.mcpIncludeFunctions, options.mcpExcludeFunctions, attrs, options.searchEngines)
      val nameToFunction = LlmFunctions.nameToFunction(options.wasmToolsNoInline)
      api.callWithToolSupport("POST", "/chat/completions", Some(mergedOptions ++ tools ++ Json.obj("messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.OpenAi, ReasoningInput.MistralChunks))), options.mcpConnectors, attrs, nameToFunction, options.maxFunctionCalls, 0, acc)
    } else {
      api.call("POST", "/chat/completions", Some(mergedOptions ++ Json.obj("messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.OpenAi, ReasoningInput.MistralChunks))), acc)
    }
    callF.map {
      case Left(err) => err.left
      case Right(resp) =>
        //api.call("POST", "/chat/completions", Some(mergedOptions ++ Json.obj("messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.OpenAi, ReasoningInput.MistralChunks)))).map { resp =>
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
      val duration: Long = System.currentTimeMillis() - startTime //resp.headers.getIgnoreCase("mistral-processing-ms").map(_.toLong).getOrElse(0L)
      val slug = Json.obj(
        "provider_kind" -> "mistral",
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
        case Some(obj @ JsObject(_)) => {
          val arr = obj.select("ai").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
          val newArr = arr ++ Seq(slug)
          obj ++ Json.obj("ai" -> newArr)
        }
        case None => Json.obj("ai" -> Seq(slug))
      }
      val messages = resp.body.select("choices").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map { obj =>
        // the assistant message `content` may be a string, null, or an array of typed chunks (text,
        // thinking, image_url, ...) — normalize it so content is a plain string and reasoning/images
        // land in the fields OutputChatMessage reads
        val message = MistralAiChatClient.normalizeMessage(obj.select("message").asOpt[JsObject].getOrElse(Json.obj()))
        val role = message.select("role").asOpt[String].getOrElse("user")
        val content = message.select("content").asOpt[String].getOrElse("")
        ChatGeneration(ChatMessage.output(role, content, None, obj ++ Json.obj("message" -> message)))
      }
      Right(ChatResponse(messages, usage, resp.body))
    }
  }

  override def stream(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    val obody = originalBody.asObject - "messages" - "provider"
    val mergedOptions = (ClientTools.merged(options.jsonForCall, obody, options.allowConfigOverride, attrs)).applyOn(transformOpenAIInputBodyToProviderInputBody)
    val finalModel = mergedOptions.select("model").asOptString.orElse(computeModel(mergedOptions)).getOrElse("--")
    val acc = new UsageAccumulator()
    val hasToolsInRequest = obody.select("tools").asOpt[JsArray].exists(_.value.nonEmpty)
    val callF = if (!hasToolsInRequest && api.supportsTools && (options.wasmTools.nonEmpty || options.mcpConnectors.nonEmpty || options.a2aConnectors.nonEmpty)) {
      attrs.put(com.cloud.apim.otoroshi.extensions.aigateway.entities.A2ASupport.A2AConnectorsKey -> options.a2aConnectors)
      val tools = LlmFunctions.tools(options.wasmTools, options.mcpConnectors, options.mcpIncludeFunctions, options.mcpExcludeFunctions, attrs, options.searchEngines)
      val nameToFunction = LlmFunctions.nameToFunction(options.wasmToolsNoInline)
      api.streamWithToolSupport("POST", "/chat/completions", Some(mergedOptions ++ tools ++ Json.obj("messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.OpenAi, ReasoningInput.MistralChunks))), options.mcpConnectors, attrs, nameToFunction, options.maxFunctionCalls, 0, acc)
    } else {
      api.stream("POST", "/chat/completions", Some(mergedOptions ++ Json.obj("messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.OpenAi, ReasoningInput.MistralChunks))), acc)
    }
    callF.map {
    // api.stream("POST", "/chat/completions", Some(mergedOptions ++ Json.obj("messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.OpenAi, ReasoningInput.MistralChunks)))).map {
      case Left(err) => err.left
      case Right((source, resp)) =>
        source
          .filterNot { chunk =>
            if (chunk.usage.nonEmpty) {
              val usage = ChatResponseMetadata(
                ChatResponseMetadataRateLimit(
                  requestsLimit = resp.header("x-ratelimit-limit-requests").map(_.toLong).getOrElse(-1L),
                  requestsRemaining = resp.header("x-ratelimit-remaining-requests").map(_.toLong).getOrElse(-1L),
                  tokensLimit = resp.header("x-ratelimit-limit-tokens").map(_.toLong).getOrElse(-1L),
                  tokensRemaining = resp.header("x-ratelimit-remaining-tokens").map(_.toLong).getOrElse(-1L),
                ),
                acc.usage(),
                None
              )
              val duration: Long = resp.header("mistral-processing-ms").map(_.toLong).getOrElse(0L)
              val slug = Json.obj(
                "provider_kind" -> "mistral",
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
              // a chunk that also carries the finish reason is kept (its usage is not forwarded): dropping it loses how the stream ended
              chunk.choices.forall(_.finish_reason.isEmpty)
            } else {
              false
            }
          }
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

  override def completion(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    val obody = originalBody.asObject - "messages" - "provider" - "prompt"
    val mergedOptions = (ClientTools.merged(options.jsonForCall, obody, options.allowConfigOverride, attrs)).applyOn(transformOpenAIInputBodyToProviderInputBody)
    val finalModel = mergedOptions.select("model").asOptString.orElse(computeModel(mergedOptions)).getOrElse("--")
    val startTime = System.currentTimeMillis()
    val acc = new UsageAccumulator()
    val callF = api.call("POST", "/fim/completions", Some(mergedOptions ++ Json.obj("prompt" -> prompt.messages.head.content)), acc)
    callF.map {
      case Left(err) => err.left
      case Right(resp) =>
        //api.call("POST", "/chat/completions", Some(mergedOptions ++ Json.obj("messages" -> prompt.json))).map { resp =>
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
      val duration: Long = System.currentTimeMillis() - startTime //resp.headers.getIgnoreCase("mistral-processing-ms").map(_.toLong).getOrElse(0L)
      val slug = Json.obj(
        "provider_kind" -> "mistral",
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
        case Some(obj @ JsObject(_)) => {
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

}

case class MistralAiEmbeddingModelClientOptions(raw: JsObject) {
  lazy val model: String = raw.select("model").asOpt[String].getOrElse("mistral-embed")
}

object MistralAiEmbeddingModelClientOptions {
  def fromJson(raw: JsObject): MistralAiEmbeddingModelClientOptions = MistralAiEmbeddingModelClientOptions(raw)
}

class MistralAiEmbeddingModelClient(val api: MistralAiApi, val options: MistralAiEmbeddingModelClientOptions, id: String) extends EmbeddingModelClient {

  override def embed(opts: EmbeddingClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, EmbeddingResponse]] = {
    val finalModel: String = opts.model.getOrElse(options.model)
    api.rawCall("POST", "/embeddings", (options.raw ++ Json.obj("input" -> opts.input, "model" -> finalModel)).some).map { resp =>
      if (resp.status == 200) {
        Right(EmbeddingResponse(
          model = finalModel,
          embeddings = resp.json.select("data").as[Seq[JsObject]].map(o => Embedding(o.select("embedding").as[Array[Float]])),
          metadata = EmbeddingResponseMetadata(
            resp.json.select("usage").select("prompt_tokens").asOpt[Long].getOrElse(-1L)
          ),
        ))
      } else {
        Left(Json.obj("status" -> resp.status, "body" -> resp.json))
      }
    }
  }
}

////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                    Mistral Moderation Models                                    ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class MistralAiModerationModelClientOptions(raw: JsObject) {
  lazy val model: String = raw.select("model").asOpt[String].getOrElse("mistral-moderation-latest")
}

object MistralAiModerationModelClientOptions {
  def fromJson(raw: JsObject): MistralAiModerationModelClientOptions = MistralAiModerationModelClientOptions(raw)
}

class MistralAiModerationModelClient(val api: MistralAiApi, val options: MistralAiModerationModelClientOptions, id: String) extends ModerationModelClient {

  override def moderate(opts: ModerationModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ModerationResponse]] = {
    val finalModel: String = opts.model.getOrElse(options.model)
    val body = Json.obj(
      "input" -> JsArray(opts.input.filter(_.isText).map(_.mistralJson)),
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

case class MistralAiAudioModelClientSttOptions(raw: JsObject) {
  lazy val enabled: Boolean = raw.select("enabled").asOptBoolean.getOrElse(true)
  lazy val model: Option[String] = raw.select("model").asOptString
  lazy val diarize: Option[Boolean] = raw.select("diarize").asOptBoolean
  lazy val language: Option[String] = raw.select("language").asOptString
  lazy val temperature: Option[Double] = raw.select("temperature").asOpt[Double]
}

object MistralAiAudioModelClientSttOptions {
  def fromJson(raw: JsObject): MistralAiAudioModelClientSttOptions = MistralAiAudioModelClientSttOptions(raw)
}

class MistralAIAudioModelClient(val api: MistralAiApi, val sttOptions: MistralAiAudioModelClientSttOptions, id: String) extends AudioModelClient {

  override def supportsTts: Boolean = false
  override def supportsStt: Boolean = sttOptions.enabled
  override def supportsTranslation: Boolean = false

  override def listModels(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[AudioGenModel]]] = {
    Right(
      List(
        AudioGenModel("voxtral-mini-latest", "voxtral-mini-latest"),
        AudioGenModel("voxtral-mini-2507", "voxtral-mini-2507"),
      )
    ).vfuture
  }

  override def listVoices(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[AudioGenVoice]]] = {
    List.empty.rightf
  }

  override def speechToText(opts: AudioModelClientSpeechToTextInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, AudioTranscriptionResponse]] = {
    val model = opts.model.orElse(sttOptions.model)
    val language = opts.language.orElse(sttOptions.language)
    val diarize = rawBody.select("diarize").asOptBoolean.orElse(sttOptions.diarize)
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
      .applyOnWithOpt(diarize) {
        case (list, diarize) => list :+ Multipart.FormData.BodyPart(
          "diarize",
          HttpEntity(diarize.toString.byteString),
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
/////////                                       OCR (OcrModel client)                                    ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class MistralOcrModelClientOptions(raw: JsObject) {
  lazy val model: String = raw.select("model").asOpt[String].getOrElse("mistral-ocr-latest")
}

object MistralOcrModelClientOptions {
  def fromJson(raw: JsObject): MistralOcrModelClientOptions = MistralOcrModelClientOptions(raw)
}

class MistralOcrModelClient(val api: MistralAiApi, val options: MistralOcrModelClientOptions, id: String) extends OcrModelClient {

  override def listModels(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[OcrGenModel]]] = {
    Right(List(
      OcrGenModel("mistral-ocr-latest", "mistral-ocr-latest"),
      OcrGenModel("mistral-ocr-2505", "mistral-ocr-2505"),
    )).vfuture
  }

  override def ocr(opts: OcrModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, OcrModelClientResponse]] = {
    val model = opts.model.getOrElse(options.model)
    // Build the Mistral document reference: a remote url, or an inline base64 data-uri.
    val documentOpt: Option[JsObject] = opts.url match {
      case Some(u) =>
        val isImage = opts.fileContentType.exists(_.startsWith("image/"))
        Some(if (isImage) Json.obj("type" -> "image_url", "image_url" -> Json.obj("url" -> u)) else Json.obj("type" -> "document_url", "document_url" -> u))
      case None => opts.bytes.map { b =>
        val ct = opts.fileContentType.getOrElse("application/pdf")
        val dataUrl = s"data:${ct};base64,${b.encodeBase64.utf8String}"
        if (ct.startsWith("image/")) Json.obj("type" -> "image_url", "image_url" -> Json.obj("url" -> dataUrl))
        else Json.obj("type" -> "document_url", "document_url" -> dataUrl)
      }
    }
    documentOpt match {
      case None => Left(Json.obj("error" -> "bad_request", "error_details" -> "a document (image or pdf) is required")).vfuture
      case Some(document) => {
        val body = Json.obj("model" -> model, "document" -> document).applyOnWithOpt(opts.pages) {
          case (obj, pages) => obj ++ Json.obj("pages" -> pages)
        }
        api.rawCall("POST", "/ocr", body.some).map { resp =>
          if (resp.status == 200) {
            val j = resp.json
            val pages = j.select("pages").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map { p =>
              OcrModelClientResultPage(p.select("index").asOpt[Int].getOrElse(0), p.select("markdown").asOpt[String].getOrElse(""))
            }
            val text = pages.map(_.markdown).mkString("\n\n")
            val usage = OcrModelClientResultUsage(
              j.at("usage_info.pages_processed").asOpt[Int].getOrElse(pages.size),
              j.at("usage_info.doc_size_bytes").asOpt[Long]
            )
            OcrModelClientResponse(j.select("model").asOpt[String].getOrElse(model), text, pages, usage).right
          } else {
            Left(Json.obj("error" -> "Bad response", "body" -> s"Failed with status ${resp.status}: ${resp.body}"))
          }
        }
      }
    }
  }
}