package com.cloud.apim.otoroshi.extensions.aigateway.providers

import otoroshi.env.Env

import scala.concurrent.duration.FiniteDuration

// The OpenAI compatible api of Gemini, which the `gemini` provider talks to. Its streams put a running usage on
// every chunk, the same prompt tokens on each one and a growing completion, where OpenAI reports it once: each
// round trip of a stream counts for the last usage it reported, not for their sum (issue #254)
class GeminiOpenAiApi(_baseUrl: String, token: String, timeout: FiniteDuration, env: Env, providerId: Option[String] = None)
  extends OpenAiApi(_baseUrl, token, timeout, providerName = "gemini", env = env, providerId = providerId) {

  override protected def streamUsageReader(acc: UsageAccumulator): Option[OpenAiChatResponseChunkUsage] => Unit = {
    val round = acc.streamRound()
    usage => round.updateOpenaiChunk(usage)
  }
}

object GeminiApi {
  def baseUrl: String = "https://generativelanguage.googleapis.com/v1beta/openai"
  def url(model: String, token: String): String = {
    s"https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent?key=${token}"
  }
  def genericUrl(path: String, token: String): String = {
    s"https://generativelanguage.googleapis.com/v1beta${path}?key=${token}"
  }
}

object GeminiModels {
  val GEMINI_1_5_FLASH = "gemini-1.5-flash"
}

/*
case class GeminiApiResponse(status: Int, headers: Map[String, String], body: JsValue) {
  def json: JsValue = Json.obj(
    "status" -> status,
    "headers" -> headers,
    "body" -> body,
  )
}


class GeminiApi(val model: String, token: String, timeout: FiniteDuration = 10.seconds, env: Env, providerId: Option[String] = None) extends NoStreamingApiClient[GeminiApiResponse] {

  override def supportsCompletion: Boolean = false

  override def supportsTools: Boolean = false

  def rawCall(method: String, path: String, body: Option[JsValue])(using ec: ExecutionContext): Future[WSResponse] = {
    val url = GeminiApi.genericUrl(path, token)
    ProviderHelpers.logCall("Gemini", method, url, body)(env)
    env.Ws
      .url(url)
      .withHttpHeaders(
        "Accept" -> "application/json",
      ).applyOnWithOpt(body) {
        case (builder, body) => builder
          .addHttpHeaders("Content-Type" -> "application/json")
          .withBody(body)
      }
      .withMethod(method)
      .withRequestTimeout(timeout)
      .execute().observeQuotas("Gemini", url, token, providerId)(using ec, env)
  }

  def call(method: String, patkh: String, body: Option[JsValue])(using ec: ExecutionContext): Future[Either[JsValue, GeminiApiResponse]] = {
    val finalModel = Option(patkh).filter(_.nonEmpty).getOrElse(model)
    val url = s"${GeminiApi.url(finalModel, token)}"
    ProviderHelpers.logCall("Gemini", method, url, body)(env)
    env.Ws
      .url(url)
      .withHttpHeaders(
        "Accept" -> "application/json",
      ).applyOnWithOpt(body) {
        case (builder, body) => builder
          .addHttpHeaders("Content-Type" -> "application/json")
          .withBody(body)
      }
      .withMethod(method)
      .withRequestTimeout(timeout)
      .execute()
      .map(r => ProviderHelpers.wrapResponse("Gemini", r, env) { resp =>
        GeminiApiResponse(resp.status, resp.headers.view.mapValues(_.last).toMap, resp.json)
      })
  }

}

object GeminiChatClientOptions {
  def fromJson(json: JsValue): GeminiChatClientOptions = {
    GeminiChatClientOptions(
      maxOutputTokens = json.select("maxOutputTokens").asOpt[Int],
      temperature = json.select("temperature").asOpt[Float].getOrElse(1.0f),
      topP = json.select("topP").asOpt[Float].getOrElse(0.95f),
      topK = json.select("topK").asOpt[Int].getOrElse(40),
      candidateCount = json.select("candidateCount").asOpt[Int],
      responseMimeType = json.select("responseMimeType").asOpt[String],
      stopSequences = json.select("stopSequences").asOpt[Seq[String]],
      allowConfigOverride = json.select("allow_config_override").asOptBoolean.getOrElse(true),
    )
  }
}

case class GeminiChatClientOptions(
  maxOutputTokens: Option[Int] = None,
  temperature: Float = 1,
  topP: Float = 0.95f,
  topK: Int = 1,
  candidateCount: Option[Int] = None,
  responseMimeType: Option[String] = None,
  stopSequences: Option[Seq[String]] = None,
  allowConfigOverride: Boolean = true,
) extends ChatOptions {
  override def json: JsObject = Json.obj(
    "maxOutputTokens" -> maxOutputTokens,
    "temperature" -> temperature,
    "topP" -> topP,
    "topK" -> topK,
    "candidateCount" -> candidateCount,
    "responseMimeType" -> responseMimeType,
    "stopSequences" -> stopSequences,
    "responseMimeType" -> responseMimeType,
    "allow_config_override" -> allowConfigOverride,
  )
  def jsonForCall: JsObject = optionsCleanup(json - "wasm_tools" - "allow_config_override")
}

class GeminiChatClient(api: GeminiApi, options: GeminiChatClientOptions, id: String) extends ChatClient {

  // TODO: supports tools: true
  // TODO: supports streaming: true

  override def supportsCompletion: Boolean = api.supportsCompletion

  override def supportsStreaming: Boolean = api.supportsStreaming

  override def supportsTools: Boolean = api.supportsTools

  override def model: Option[String] = api.model.some

  override def listModels()(using ec: ExecutionContext): Future[Either[JsValue, List[String]]] = {
    api.rawCall("GET", "/models", None).map { resp =>
      if (resp.status == 200) {
        Right(resp.json.select("models").as[List[JsObject]].map(obj => obj.select("name").asString.replaceFirst("models/", "")))
      } else {
        Left(Json.obj("error" -> s"bad response code: ${resp.status}"))
      }
    }
  }

  override def call(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    val obody = originalBody.asObject - "messages" - "provider" - "model"
    val bodyOpts = obody.select("generationConfig").asOpt[JsObject].getOrElse(Json.obj())
    val mergedOptions = if (options.allowConfigOverride) options.jsonForCall.deepMerge(bodyOpts) else options.jsonForCall
    api.call("POST", originalBody.select("model").asOptString.getOrElse(""), Some(Json.obj(
      "contents" -> JsArray(prompt.messages.map(m => Json.obj("role" -> m.role, "parts" -> Json.arr(Json.obj("text" -> m.content))))),
      "generationConfig" -> mergedOptions
    ))).map {
      case Left(err) => err.left
      case Right(resp) =>
      val usage = ChatResponseMetadata(
        ChatResponseMetadataRateLimit.empty,
        ChatResponseMetadataUsage(
          promptTokens = resp.body.select("usageMetadata").select("promptTokenCount").asOpt[Long].getOrElse(-1L),
          generationTokens = resp.body.select("usageMetadata").select("totalTokenCount").asOpt[Long].getOrElse(-1L),
          reasoningTokens = resp.body.at("usageMetadata.reasoningTokenCount").asOpt[Long].getOrElse(-1L),
        ),
        None
      )
      val duration: Long = resp.headers.getIgnoreCase("gemini-processing-ms").map(_.toLong).getOrElse(0L)
      val slug = Json.obj(
        "provider_kind" -> "gemini",
        "provider" -> id,
        "duration" -> duration,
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
        case Some(other) => other
        case None => Json.obj("ai" -> Seq(slug))
      }
      val messages = resp.body.select("candidates").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map { obj =>
        val role = obj.select("content").select("role").asOpt[String].getOrElse("user")
        val content = obj.select("content").select("parts").asOpt[Seq[JsObject]].map(seq => seq.map(jso => jso.select("text").asString)).getOrElse(Seq.empty).mkString(" ")
        ChatGeneration(ChatMessage.output(role, content, None, obj))
      }
      Right(ChatResponse(messages, usage))
    }
  }
}

 */
