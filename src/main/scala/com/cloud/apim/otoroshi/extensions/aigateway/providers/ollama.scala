package com.cloud.apim.otoroshi.extensions.aigateway.providers

import com.cloud.apim.otoroshi.extensions.aigateway.decorators.FirstTokenSignal
import org.apache.pekko.stream.scaladsl.{Framing, Source}
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.*
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.LlmCallTelemetry
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{GenericApiResponseChoiceMessageToolCall, LlmFunctions, ProviderMcpTools}
import org.joda.time.DateTime
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.libs.ws.WSResponse
import play.api.libs.ws.WSBodyWritables.given

import scala.concurrent.*
import scala.concurrent.duration.*

case class OllamaAiApiResponseChoiceMessageToolCallFunction(raw: JsObject) {
  lazy val name: String = raw.select("name").asString
  lazy val arguments: JsObject = raw.select("arguments").asObject
  def asChatResponseChunkChoiceDeltaToolCallFunction: ChatResponseChunkChoiceDeltaToolCallFunction = {
    ChatResponseChunkChoiceDeltaToolCallFunction(
      nameOpt = raw.select("name").asOptString,
      arguments = raw.select("arguments").asOpt[JsObject].map(_.stringify).orElse(raw.select("arguments").asOptString).getOrElse("{}"),
    )
  }
}

case class OllamaAiApiResponseChoiceMessageToolCall(raw: JsObject) {
  lazy val id: String = raw.select("id").asString
  lazy val function: OllamaAiApiResponseChoiceMessageToolCallFunction = OllamaAiApiResponseChoiceMessageToolCallFunction(raw.select("function").asObject)

  def asChatResponseChunkChoiceDeltaToolCall: ChatResponseChunkChoiceDeltaToolCall = {
    ChatResponseChunkChoiceDeltaToolCall(
      index = 0L,
      id = raw.select("id").asOptString,
      typ = None,
      function = function.asChatResponseChunkChoiceDeltaToolCallFunction,
    )
  }
}

case class OllamaAiApiResponseMessage(raw: JsValue) {
  lazy val role: String = raw.select("role").asOpt[String].getOrElse("assistant")
  lazy val content: Option[String] = raw.select("content").asOpt[String]
  lazy val toolCalls: Seq[OllamaAiApiResponseChoiceMessageToolCall] = raw.select("tool_calls").asOpt[Seq[JsObject]].map(_.map(v => OllamaAiApiResponseChoiceMessageToolCall(v))).getOrElse(Seq.empty)
  lazy val hasToolCalls: Boolean = toolCalls.nonEmpty
}

case class OllamaAiApiResponse(status: Int, headers: Map[String, String], body: JsValue, response: WSResponse) {
  lazy val finishBecauseOfToolCalls: Boolean = doneReason == "stop" && message.hasToolCalls
  lazy val message: OllamaAiApiResponseMessage = OllamaAiApiResponseMessage(body.select("message").asObject)
  lazy val doneReason: String = body.select("done_reason").asOpt[String].getOrElse("")
  def toolCalls: Seq[OllamaAiApiResponseChoiceMessageToolCall] = message.toolCalls
  def json: JsValue = Json.obj(
    "status" -> status,
    "headers" -> headers,
    "body" -> body,
  )
}

case class OllamaAiChatResponseChunkMessage(raw: JsValue) {
  lazy val role: String = raw.select("role").asOpt[String].getOrElse("assistant")
  lazy val content: String = raw.select("content").asOpt[String].getOrElse("")
  // the native api streams the thinking of the model in `thinking`
  lazy val reasoning: Option[String] = raw.select("thinking").asOptString.orElse(raw.select("reasoning").asOptString)
  lazy val toolCalls: Seq[OllamaAiApiResponseChoiceMessageToolCall] = raw.select("tool_calls").asOpt[Seq[JsObject]].map(_.map(v => OllamaAiApiResponseChoiceMessageToolCall(v))).getOrElse(Seq.empty)
  lazy val hasToolCalls: Boolean = toolCalls.nonEmpty
}

case class OllamaAiChatResponseChunk(raw: JsValue) {

  lazy val model: String = raw.select("model").asString
  lazy val done: Boolean = raw.select("done").asOptBoolean.getOrElse(false)
  lazy val done_reason: Option[String] = raw.select("done_reason").asOptString
  lazy val created_at: String = raw.select("created_at").asString
  lazy val created_at_datetime: DateTime = DateTime.parse(created_at)
  lazy val message: OllamaAiChatResponseChunkMessage = OllamaAiChatResponseChunkMessage(raw.select("message").asObject)
  lazy val total_duration: Option[Long] = raw.select("total_duration").asOpt[Long]
  lazy val load_duration: Option[Long] = raw.select("load_duration").asOpt[Long]
  lazy val reasoning_count: Option[Long] = raw.select("reasoning_count").asOpt[Long]
  lazy val prompt_eval_count: Option[Long] = raw.select("prompt_eval_count").asOpt[Long]
  lazy val prompt_eval_duration: Option[Long] = raw.select("prompt_eval_duration").asOpt[Long]
  lazy val eval_count: Option[Long] = raw.select("eval_count").asOpt[Long]
  lazy val eval_duration: Option[Long] = raw.select("eval_duration").asOpt[Long]
}

object OllamaAiApi {
  val baseUrl = "http://localhost:11434"
  val baseUrlOAI = s"$baseUrl/v1"
  val logger = Logger("ollama-logger")
}
class OllamaAiApi(val baseUrl: String = OllamaAiApi.baseUrl, val token: Option[String], val timeout: FiniteDuration = 3.minutes, env: Env, providerId: Option[String] = None) extends ApiClient[OllamaAiApiResponse, OllamaAiChatResponseChunk] {

  override def supportsTools: Boolean = true
  override def supportsStreaming: Boolean = true
  override def  supportsCompletion: Boolean = true

  def rawCall(method: String, path: String, body: Option[JsValue])(using ec: ExecutionContext): Future[WSResponse] = {
    val url = s"${baseUrl}${path}"
    ProviderHelpers.logCall("Ollama", method, url, body)(using env)
    env.Ws
      .url(url)
      .withHttpHeaders(
        "Accept" -> "application/json",
      )
      .applyOnWithOpt(token) {
        case (builder, token) => builder
          .addHttpHeaders(
            "Authorization" -> s"Bearer ${token}",
          )
      }
      .applyOnWithOpt(body) {
        case (builder, body) => builder
          .addHttpHeaders("Content-Type" -> "application/json")
          .withBody(body)
      }
      .withMethod(method)
      .withRequestTimeout(timeout)
      .execute().observeQuotas("Ollama", url, token.getOrElse(""), providerId)(using ec, env)
  }

  /** raw streamed POST, used by the native /responses path */
  def rawStream(method: String, path: String, body: Option[JsValue])(using ec: ExecutionContext): Future[WSResponse] = {
    val url = s"${baseUrl}${path}"
    ProviderHelpers.logStream("Ollama", method, url, body)(using env)
    env.Ws
      .url(url)
      .withHttpHeaders(
        "Accept" -> "text/event-stream",
      )
      .applyOnWithOpt(token) {
        case (builder, token) => builder.addHttpHeaders("Authorization" -> s"Bearer ${token}")
      }
      .applyOnWithOpt(body) {
        case (builder, body) => builder
          .addHttpHeaders("Content-Type" -> "application/json")
          .withBody(body)
      }
      .withMethod(method)
      .withRequestTimeout(timeout)
      .stream().observeStreamQuotas("Ollama", url, token.getOrElse(""), providerId)(using ec, env)
  }

  def call(method: String, path: String, body: Option[JsValue], acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, OllamaAiApiResponse]] = {
    rawCall(method, path, body)
      .map(r => ProviderHelpers.wrapResponse("Ollama", r, env) { resp =>
        acc.updateOllama(resp.json.some)
        OllamaAiApiResponse(resp.status, resp.headers.view.mapValues(_.last).toMap, resp.json, resp)
      })
  }

  override def stream(method: String, path: String, body: Option[JsValue], acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, (Source[OllamaAiChatResponseChunk, ?], WSResponse)]] = {
    val url = s"${baseUrl}${path}"
    ProviderHelpers.logStream("Ollama", method, url, body)(using env)
    env.Ws
      .url(url)
      .withHttpHeaders(
        "Accept" -> "application/json",
      )
      .applyOnWithOpt(token) {
        case (builder, token) => builder
          .addHttpHeaders(
            "Authorization" -> s"Bearer ${token}",
          )
      }
      .applyOnWithOpt(body) {
        case (builder, body) => builder
          .addHttpHeaders("Content-Type" -> "application/json")
          .withBody(body)
      }
      .withMethod(method)
      .withRequestTimeout(timeout)
      .stream()
      .flatMap(r => ProviderHelpers.wrapStreamResponse("Ollama", r, env) { resp =>
        (resp.bodyAsSource
          .via(Framing.delimiter(ByteString("\n"), Int.MaxValue, false))
          .map(_.utf8String)
          .filter(_.nonEmpty)
          .map(str => Json.parse(str))
          .map(json => OllamaAiChatResponseChunk(json))
          .map { c =>
            acc.update(c.prompt_eval_count.getOrElse(0L), c.eval_count.getOrElse(0L), c.reasoning_count.getOrElse(0L))
            c
          }
          .takeWhile(!_.done, inclusive = true)
        , resp)
      })
  }

  override def callWithToolSupport(method: String, path: String, body: Option[JsValue], mcpTools: ProviderMcpTools, attrs: TypedMap, nameToFunction: Map[String, String], maxCalls: Int, currentCallCounter: Int, acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, OllamaAiApiResponse]] = {
    if (currentCallCounter >= maxCalls) {
      return call(method, path, body, acc)
    }
    // TODO: accumulate consumptions ???
    if (body.flatMap(_.select("tools").asOpt[JsArray]).exists(_.value.nonEmpty)) {
      call(method, path, body, acc ).flatMap {
        case Left(err) => err.leftf
        case Right(resp) if resp.finishBecauseOfToolCalls => {
          // the provider answered: the tools about to run take time of their own
          FirstTokenSignal.fire(attrs)
          body match {
            case None => resp.rightf
            case Some(body) => {
              val messages = body.select("messages").asOpt[Seq[JsObject]].getOrElse(Seq.empty)//.map(v => v.flatMap(o => ChatMessage.format.reads(o).asOpt)).getOrElse(Seq.empty)
              val toolCalls = resp.toolCalls
              // the thinking that led to the calls goes back with them
              val reasoning = Reasoning.write(Json.obj(), resp.body.select("message").asOpt[JsObject].map(Reasoning.of).getOrElse(Seq.empty), ReasoningInput.Thinking)
              LlmFunctions.callToolsOllama(toolCalls.map(tc => GenericApiResponseChoiceMessageToolCall(tc.raw)), mcpTools, attrs, nameToFunction)(using ec, env)
                .flatMap { callResps =>
                  // val newMessages: Seq[JsValue] = messages.map(_.json) ++ callResps
                  val newMessages: Seq[JsValue] = messages ++ ReasoningToolLoop.openAi(callResps, reasoning)
                  val newBody = body.asObject ++ Json.obj("messages" -> JsArray(newMessages))
                  callWithToolSupport(method, path, newBody.some, mcpTools, attrs, nameToFunction, maxCalls, currentCallCounter + 1, acc)
                }
            }
          }
        }
        case Right(resp) => resp.rightf
      }
    } else {
      call(method, path, body, acc)
    }
  }

  override def streamWithToolSupport(method: String, path: String, body: Option[JsValue], mcpTools: ProviderMcpTools, attrs: TypedMap, nameToFunction: Map[String, String], maxFunctionCalls: Int, functionCalls: Int, acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, (Source[OllamaAiChatResponseChunk, ?], WSResponse)]] = {
    callWithToolSupport(method, path, body, mcpTools, attrs, nameToFunction, maxFunctionCalls, functionCalls, acc).map {case Left(err) => err.left
    case Right(resp) =>
      val source = resp.message.content.get.chunks(5).map { str =>
        OllamaAiChatResponseChunk(resp.body.asObject.deepMerge(Json.obj(
          "message" -> Json.obj("content" -> str),
          "done" -> false,
        )))
      }.concat(Source.single(OllamaAiChatResponseChunk(resp.body.asObject.deepMerge(Json.obj(
        "message" -> Json.obj("content" -> ""),
        "done" -> true
      )))))
      (source, resp.response).right
    }
  }
}

object OllamaAiChatClientOptions {
  def fromJson(json: JsValue): OllamaAiChatClientOptions = {
    OllamaAiChatClientOptions(
      model = json.select("model").asOpt[String].getOrElse("llama3.2"),
      num_predict = ChatOptions.int(json, "num_predict"),
      tfs_z = json.select("tfs_z").asOpt[Double],
      seed = json.select("seed").asOpt[Int],
      temper = json.select("temperature").asOpt[Double].getOrElse(0.7),
      top_p = json.select("top_p").asOpt[Double].getOrElse(0.9),
      top_k = json.select("top_k").asOpt[Int].getOrElse(40),
      repeat_penalty = json.select("repeat_penalty").asOpt[Double],
      repeat_last_n = json.select("repeat_last_n").asOpt[Int],
      num_thread = json.select("num_thread").asOpt[Int],
      num_gpu = json.select("num_gpu").asOpt[Int],
      num_gqa = json.select("num_gqa").asOpt[Int],
      num_ctx = json.select("num_ctx").asOpt[Int],
      wasmTools = json.select("wasm_tools").asOpt[Seq[String]].filter(_.nonEmpty).orElse(json.select("tool_functions").asOpt[Seq[String]]).getOrElse(Seq.empty),
      mcpConnectors = json.select("mcp_connectors").asOpt[Seq[String]].getOrElse(Seq.empty),
      a2aConnectors = json.select("a2a_connectors").asOpt[Seq[String]].getOrElse(Seq.empty),
      searchEngines = json.select("search_engines").asOpt[Seq[String]].getOrElse(Seq.empty),
      allowConfigOverride = json.select("allow_config_override").asOptBoolean.getOrElse(true),
      mcpIncludeFunctions = json.select("mcp_include_functions").asOpt[Seq[String]].getOrElse(Seq.empty),
      mcpExcludeFunctions = json.select("mcp_exclude_functions").asOpt[Seq[String]].getOrElse(Seq.empty),
      maxFunctionCalls = json.select("max_function_calls").asOpt[Int].getOrElse(10),
      responses = json.select("responses").asOpt[Boolean].getOrElse(false),
    )
  }
}

// https://github.com/ollama/ollama/blob/main/docs/modelfile.md#valid-parameters-and-values
case class OllamaAiChatClientOptions(
   model: String = "llama3.2",
   num_predict: Option[Int] = None,
   tfs_z: Option[Double] = None,
   seed: Option[Int] = None,
   temper: Double = 0.7,
   top_p: Double = 0.9,
   top_k: Int = 40,
   repeat_penalty: Option[Double] = None,
   repeat_last_n: Option[Int] = None,
   num_thread: Option[Int] = None,
   num_gpu: Option[Int] = None,
   num_gqa: Option[Int] = None,
   num_ctx: Option[Int] = None,
   wasmTools: Seq[String] = Seq.empty,
   mcpConnectors: Seq[String] = Seq.empty,
   a2aConnectors: Seq[String] = Seq.empty,
   searchEngines: Seq[String] = Seq.empty,
   allowConfigOverride: Boolean = true,
   mcpIncludeFunctions: Seq[String] = Seq.empty,
   mcpExcludeFunctions: Seq[String] = Seq.empty,
   maxFunctionCalls: Int = 10,
   // opt-in native /responses endpoint (`POST /v1/responses`, ollama v0.13.3+)
   responses: Boolean = false,
) extends ChatOptions {

  lazy val mcpTools: ProviderMcpTools = ProviderMcpTools(mcpConnectors, mcpIncludeFunctions, mcpExcludeFunctions)
  lazy val wasmToolsNoInline: Seq[String] = wasmTools.filterNot(_.startsWith("__inline_"))

  lazy val wasmToolsInline: Seq[String] = wasmTools.filter(_.startsWith("__inline_"))

  def temperature: Float = temper.toFloat
  def topP: Float = top_p.toFloat
  def topK: Int = top_k

  override def json: JsObject = Json.obj(
    "model" -> model,
    "num_predict" -> num_predict,
    "seed" -> seed,
    "temperature" -> temper,
    "top_p" -> top_p,
    "top_k" -> top_k,
    "repeat_penalty" -> repeat_penalty,
    "repeat_last_n" -> repeat_last_n,
    "num_thread" -> num_thread,
    "num_gpu" -> num_gpu,
    "num_gqa" -> num_gqa,
    "num_ctx" -> num_ctx,
    "tool_functions" -> JsArray(wasmTools.map(_.json)),
    "mcp_connectors" -> JsArray(mcpConnectors.map(_.json)),
    "a2a_connectors" -> JsArray(a2aConnectors.map(_.json)),
    "search_engines" -> JsArray(searchEngines.map(_.json)),
    "mcp_include_functions" -> JsArray(mcpIncludeFunctions.map(_.json)),
    "mcp_exclude_functions" -> JsArray(mcpExcludeFunctions.map(_.json)),
    "allow_config_override" -> allowConfigOverride,
    "max_function_calls" -> maxFunctionCalls,
    "responses" -> responses,
  )

  def jsonForCall: JsObject = optionsCleanup(json - "max_function_calls" - "wasm_tools" - "tool_functions" - "mcp_connectors" - "a2a_connectors" - "search_engines" - "allow_config_override" - "mcp_include_functions" - "mcp_exclude_functions" - "responses")
}

class OllamaAiChatClient(api: OllamaAiApi, options: OllamaAiChatClientOptions, id: String) extends ChatClient with NativeResponsesSupport {

  override def computeModel(payload: JsValue): Option[String] = payload.select("model").asOpt[String].orElse(options.model.some)
  override def supportsStreaming: Boolean = api.supportsStreaming
  override def supportsTools: Boolean = api.supportsTools
  override def supportsCompletion: Boolean = api.supportsCompletion

  ////////////////////////////////////////////////////////////////////////////////////////////////////
  //  native /responses (enabled by the `responses` option, off by default)
  ////////////////////////////////////////////////////////////////////////////////////////////////////

  override protected def responsesEnabled: Boolean = options.responses
  override protected def responsesProviderKind: String = "Ollama"
  override protected def responsesProviderId: String = id
  // ollama-native generation options are dropped by the converter, only what /v1/responses takes is kept
  override protected def responsesChatOptions: JsObject = options.jsonForCall
  override protected def responsesAllowConfigOverride: Boolean = options.allowConfigOverride
  override protected def responsesSupportsTools: Boolean = api.supportsTools
  // only the non-stateful flavor is implemented by ollama
  override protected def responsesUnsupportedParams: Seq[String] = Seq("previous_response_id", "conversation", "truncation", "store", "include", "metadata", "max_tool_calls", "background", "safety_identifier", "prompt_cache_key")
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
  override protected def responsesRawCall(body: JsValue)(using ec: ExecutionContext, env: Env): Future[WSResponse] = api.rawCall("POST", "/v1/responses", body.some)
  override protected def responsesRawStream(body: JsValue)(using ec: ExecutionContext, env: Env): Future[WSResponse] = api.rawStream("POST", "/v1/responses", (body.asObject ++ Json.obj("stream" -> true)).some)

  override def listModels(raw: Boolean, attrs: TypedMap)(using ec: ExecutionContext): Future[Either[JsValue, List[String]]] = {
    api.rawCall("GET", "/api/tags", None).map { resp =>
      if (resp.status == 200) {
        Right(resp.json.select("models").as[List[JsObject]].map(obj => obj.select("name").asString))
      } else {
        Left(Json.obj("error" -> s"bad response code: ${resp.status}"))
      }
    }
  }

  override def call(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    val obody = originalBody.asObject - "messages" - "provider"
    val mergedOptions = (ClientTools.merged(options.jsonForCall, obody, options.allowConfigOverride, attrs))
    val finalModel: String = mergedOptions.select("model").asOptString.orElse(computeModel(mergedOptions)).getOrElse("--")
    val mergedOptionsWithoutModel = mergedOptions - "model"
    val startTime = System.currentTimeMillis()
    val acc = new UsageAccumulator()
    val hasToolsInRequest = obody.select("tools").asOpt[JsArray].exists(_.value.nonEmpty)
    val callF = if (!hasToolsInRequest && api.supportsTools && (options.wasmTools.nonEmpty || options.mcpConnectors.nonEmpty || options.a2aConnectors.nonEmpty || options.searchEngines.nonEmpty)) {
      attrs.put(com.cloud.apim.otoroshi.extensions.aigateway.entities.A2ASupport.A2AConnectorsKey -> options.a2aConnectors)
      val tools = LlmFunctions.toolsWithInline(options.wasmToolsNoInline, options.wasmToolsInline, options.mcpTools, attrs, options.searchEngines)
      val nameToFunction = LlmFunctions.nameToFunction(options.wasmToolsNoInline)
      api.callWithToolSupport("POST", "/api/chat", Some(Json.obj(
        "model" -> finalModel,
        "stream" -> false,
        "messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.Ollama, ReasoningInput.Thinking),
        "options" -> mergedOptionsWithoutModel,
      ) ++ tools), options.mcpTools, attrs, nameToFunction, options.maxFunctionCalls, 0, acc)
    } else {
      api.call("POST", "/api/chat", Some(Json.obj(
        "model" -> finalModel,
        "stream" -> false,
        "messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.Ollama, ReasoningInput.Thinking),
        "options" -> mergedOptionsWithoutModel
      )), acc)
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
      val duration: Long = System.currentTimeMillis() - startTime //resp.body.select("total_duration").asOpt[Long].map(_ / 100000).getOrElse(-1L)
      val slug = Json.obj(
        "provider_kind" -> "ollama",
        "provider" -> id,
        "duration" -> duration,
        "model" -> finalModel,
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
      val role = resp.body.select("message").select("role").asOpt[String].getOrElse("user")
      val content = resp.body.select("message").select("content").asOpt[String].getOrElse("")
      val message = ChatGeneration(ChatMessage.output(role, content, None, resp.body.asObject))
      Right(ChatResponse(Seq(message), usage, resp.body))
    }
  }

  override def stream(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    val hasOtoTools = api.supportsTools && (options.wasmTools.nonEmpty || options.mcpConnectors.nonEmpty || options.a2aConnectors.nonEmpty || options.searchEngines.nonEmpty)
    val hasBodyTools = originalBody.select("tools").asOpt[JsArray].isDefined
    val startTime = System.currentTimeMillis()
    val acc = new UsageAccumulator()
    if (hasOtoTools || hasBodyTools) {
      val a = new OpenAiApi(api.baseUrl + "/v1", api.token.getOrElse("token"), api.timeout, providerName = "Ollama", env = env)
      val opts = OpenAiChatClientOptions.fromJson(options.json) // TODO: transform options here
      val client = new OpenAiChatClient(a, opts, id, "ollama")
      client.stream(prompt, attrs, originalBody)
    } else {
      val obody = originalBody.asObject - "messages" - "provider"
      val mergedOptions = (ClientTools.merged(options.jsonForCall, obody, options.allowConfigOverride, attrs))
      val finalModel: String = mergedOptions.select("model").asOptString.orElse(computeModel(mergedOptions)).getOrElse("--")
      val mergedOptionsWithoutModel = mergedOptions - "model"
      api.stream("POST", "/api/chat", Some(Json.obj(
        "model" -> finalModel,
        "stream" -> true,
        "messages" -> prompt.jsonWithFlavor(ChatMessageContentFlavor.Ollama, ReasoningInput.Thinking),
        "options" -> mergedOptionsWithoutModel
      )), acc).map {
        case Left(err) => err.left
        case Right((source, resp)) =>
          source
            .filterNot { chunk =>
              if (chunk.eval_count.nonEmpty) {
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
                val duration: Long = System.currentTimeMillis() - startTime
                val slug = Json.obj(
                  "provider_kind" -> "ollama",
                  "provider" -> id,
                  "duration" -> duration,
                  "model" -> finalModel,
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
                !chunk.done
              } else {
                false
              }
            }
            .zipWithIndex
            .map {
              case (chunk, idx) =>
                ChatResponseChunk(
                  id = chunk.created_at.sha256,
                  created = chunk.created_at_datetime.toDate.getTime / 1000,
                  model = chunk.model,
                  choices = Seq(ChatResponseChunkChoice(
                    index = idx,
                    delta = ChatResponseChunkChoiceDelta(
                      content = chunk.message.content.some,
                      reasoning = chunk.message.reasoning,
                      role = chunk.message.role,
                      tool_calls = chunk.message.toolCalls.map(tc => tc.asChatResponseChunkChoiceDeltaToolCall),
                    ),
                    finishReason = if (chunk.done) Some(chunk.done_reason.map(LlmCallTelemetry.normalizeFinishReason).getOrElse("stop")) else None
                  ))
                )
            }.right
      }
    }
  }

  override def completion(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    val body = originalBody.asObject - "messages" - "provider" - "prompt"
    val mergedOptions = ClientTools.merged(options.jsonForCall, body, options.allowConfigOverride, attrs)
    val finalModel: String = mergedOptions.select("model").asOptString.getOrElse(options.model)
    val headMessage = prompt.messages.head
    val images = headMessage.images
    val acc = new UsageAccumulator()
    val callF = api.call("POST", "/v1/completions", Some(mergedOptions ++ Json.obj(
      "prompt" -> headMessage.content
    ).applyOnIf(images.value.nonEmpty)(_ ++ Json.obj("images" -> images))), acc)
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
      val duration: Long = resp.body.select("total_duration").asOpt[Long].map(_ / 100000).getOrElse(-1L)
      val slug = Json.obj(
        "provider_kind" -> "ollama",
        "provider" -> id,
        "duration" -> duration,
        "model" -> finalModel,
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
}

case class OllamaEmbeddingModelClientOptions(raw: JsObject) {
  lazy val model: String = raw.select("model").asOpt[String].getOrElse("snowflake-arctic-embed:22m")
}

object OllamaEmbeddingModelClientOptions {
  def fromJson(raw: JsObject): OllamaEmbeddingModelClientOptions = OllamaEmbeddingModelClientOptions(raw)
}

class OllamaEmbeddingModelClient(val api: OllamaAiApi, val options: OllamaEmbeddingModelClientOptions, id: String) extends EmbeddingModelClient {

  override def embed(opts: EmbeddingClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, EmbeddingResponse]] = {
    val finalModel: String = opts.model.getOrElse(options.model)
    api.rawCall("POST", "/api/embed", (options.raw ++ Json.obj("input" -> opts.input)).some).map { resp =>
      if (resp.status == 200) {
        Right(EmbeddingResponse(
          model = finalModel,
          embeddings = resp.json.select("embeddings").as[Seq[JsArray]].map(o => Embedding(o.as[Array[Float]])),
          metadata = EmbeddingResponseMetadata(resp.json.select("prompt_eval_count").asOpt[Long].getOrElse(-1L)),
        ))
      } else {
        Left(Json.obj("status" -> resp.status, "body" -> resp.json))
      }
    }
  }
}
