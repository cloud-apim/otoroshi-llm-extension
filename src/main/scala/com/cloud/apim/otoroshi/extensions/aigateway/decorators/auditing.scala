package com.cloud.apim.otoroshi.extensions.aigateway.decorators

import org.apache.pekko.http.scaladsl.util.FastFuture
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.entities.redactedJson
import com.cloud.apim.otoroshi.extensions.aigateway.providers.ProviderTargetAttempts
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiBudget, AiBudgetConsumptions, AiBudgetUsageKind, AiBudgetsDataStore, AiProvider, AudioModel, DecisionModel, EmbeddingModel, ImageModel, ModerationModel, OcrModel, VideoModel, WithingBudgetConsumptions}
import com.cloud.apim.otoroshi.extensions.aigateway.{AudioModelClient, AudioModelClientSpeechToTextInputOptions, AudioModelClientTextToSpeechInputOptions, AudioModelClientTranslationInputOptions, AudioTranscriptionResponse, ChatCallKind, ChatClient, ChatGeneration, ChatPrompt, ChatResponse, ChatResponseChunk, ChatResponseChunkChoice, ChatResponseChunkChoiceDelta, ChatResponseMetadata, ChatResponseMetadataRateLimit, ChatResponseMetadataUsage, DecisionModelClient, DecisionModelClientInputOptions, DecisionResponse, EmbeddingClientInputOptions, FinishReasons, EmbeddingModelClient, EmbeddingResponse, ImageModelClient, ImageModelClientEditionInputOptions, ImageModelClientGenerationInputOptions, ImagesGenResponse, ModerationModelClient, ModerationModelClientInputOptions, ModerationResponse, OcrModelClient, OcrModelClientInputOptions, OcrModelClientResponse, OutputChatMessage, VideoModelClient, VideoModelClientTextToVideoInputOptions, VideosGenResponse}
import io.azam.ulidj.ULID
import otoroshi.env.Env
import otoroshi.events.AuditEvent
import otoroshi.models.Entity
import otoroshi.utils.TypedMap
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{LlmTokensRateLimitingValidatorConfig, LlmTokensRateLimits}
import play.api.libs.json.{JsArray, JsNull, JsNumber, JsObject, JsString, JsValue, Json}
import play.api.libs.typedmap.TypedKey

import java.util.concurrent.atomic.{AtomicLong, AtomicReference}
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success}

object ChatClientWithAuditing {
  def applyIfPossible(tuple: (AiProvider, ChatClient, Env)): ChatClient = {
    new ChatClientWithAuditing(tuple._1, tuple._2)
  }
}

object ChatClientWithStreamUsage {
  def applyIfPossible(tuple: (AiProvider, ChatClient, Env)): ChatClient = {
    new ChatClientWithStreamUsage(tuple._1, tuple._2)
  }
}

object ChatClientWithAuding {
  val ProviderKey = TypedKey[Entity]("cloud-apim.ai-gateway.Provider")
  val ModelKey = TypedKey[String]("cloud-apim.ai-gateway.Model")
  val BudgetConsumptionKey = TypedKey[(AiBudgetConsumptions, AiBudget)]("cloud-apim.ai-gateway.BudgetConsumption")
}

// What a log line of a model call needs beyond the usage: how it ended, how long it took, and who it was for.
object LlmCallTelemetry {

  private def bounded(value: Option[String]): Option[String] = value.map(_.trim).filter(_.nonEmpty).map(_.take(256))

  /** Every provider says it its own way: `end_turn`, `MAX_TOKENS`, `done`… one vocabulary, openai's. */
  def normalizeFinishReason(reason: String): String = FinishReasons.normalize(reason)

  /** A blocking response keeps the provider's own reason in its raw payload only: the one its caller is answered */
  def finishReasonOf(response: ChatResponse): Option[String] = FinishReasons.of(response.finishReason, response.hasToolCalls)

  /** The last reason a stream sent, a meaningful one over a plain `stop` when chunks disagree. */
  def finishReasonOf(chunks: Seq[ChatResponseChunk]): Option[String] = {
    val reasons = chunks.flatMap(_.choices.flatMap(_.finishReason)).map(normalizeFinishReason)
    reasons.filterNot(_ == "stop").lastOption.orElse(reasons.lastOption)
  }

  def carriesToken(chunk: ChatResponseChunk): Boolean =
    chunk.choices.exists(c => c.delta.content.exists(_.nonEmpty) || c.delta.reasoning.exists(_.nonEmpty) || c.delta.tool_calls.nonEmpty)

  /** Groups the calls of one conversation or agent run, as the caller names it. */
  def sessionIdOf(attrs: TypedMap, body: JsValue): Option[String] = bounded(
    attrs.get(otoroshi.plugins.Keys.RequestKey).flatMap(_.headers.get("x-session-id"))
      .orElse(body.select("session_id").asOptString)
      .orElse(body.select("metadata").select("session_id").asOptString)
  )

  /** The end user of the calling application (`user`, `safety_identifier`, anthropic's `metadata.user_id`). */
  def endUserOf(body: JsValue): Option[String] = bounded(
    body.select("user").asOptString
      .orElse(body.select("safety_identifier").asOptString)
      .orElse(body.select("metadata").select("user_id").asOptString)
  )

  def clientIpOf(attrs: TypedMap)(using env: Env): Option[String] = attrs.get(otoroshi.plugins.Keys.RequestKey).map(_.theIpAddress)

  def js(value: Option[String]): JsValue = value.map(JsString.apply).getOrElse(JsNull)

  def json(attrs: TypedMap, body: JsValue)(using env: Env): JsObject = Json.obj(
    "session_id" -> js(sessionIdOf(attrs, body)),
    "end_user" -> js(endUserOf(body)),
    "client_ip" -> js(clientIpOf(attrs)),
  )
}

class ChatClientWithAuditing(originalProvider: AiProvider, val chatClient: ChatClient) extends DecoratorChatClient {

  def consumerRateLimit(attrs: TypedMap, usageSlug: JsObject): JsValue = {
    attrs.get(LlmTokensRateLimitingValidatorConfig.LlmTokensRateLimitingValidatorKey).map { rlt =>
      val prompt_tokens = usageSlug.select("usage").select("prompt_tokens").asOpt[Int].getOrElse(0)
      // the generation includes the reasoning
      val generation_tokens = usageSlug.select("usage").select("generation_tokens").asOpt[Int].getOrElse(0)
      val consumed = prompt_tokens + generation_tokens
      Json.obj(
        "max_tokens" -> rlt.get("X-Llm-Ratelimit-Max-Tokens").map(_.toInt).getOrElse(-1).json,
        "window_millis" -> rlt.get("X-Llm-Ratelimit-Window-Millis").map(_.toInt).getOrElse(-1).json,
        "consumed_tokens" -> (rlt.get("X-Llm-Ratelimit-Consumed-Tokens").map(_.toInt).getOrElse(-1) + consumed).json,
        "remaining_tokens" -> (rlt.get("X-Llm-Ratelimit-Remaining-Tokens").map(_.toInt).getOrElse(-1) - consumed).json,
      )
    }.getOrElse(JsNull).asValue
  }

  // fields shared by every LLMUsageAudit event, whatever the endpoint and the outcome
  private def commonFields(consumedUsing: String, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using env: Env): JsObject = LlmCallTelemetry.json(attrs, originalBody) ++ Json.obj(
    "provider_kind" -> originalProvider.provider.toLowerCase,
    "consumed_using" -> consumedUsing,
    // the model as the caller named it to this provider: on a router, the routing model or endpoint it was called for
    "requested_model" -> originalBody.select("model").asOptString.map(JsString.apply).getOrElse(JsNull).asValue,
    "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
    "user" -> attrs.get(otoroshi.plugins.Keys.UserKey).map(_.json).getOrElse(JsNull).asValue,
    "apikey" -> attrs.get(otoroshi.plugins.Keys.ApiKeyKey).map(_.json).getOrElse(JsNull).asValue,
    "route" -> attrs.get(otoroshi.next.plugins.Keys.RouteKey).map(_.json).getOrElse(JsNull).asValue,
    "input_prompt" -> prompt.json,
    "provider_details" -> originalProvider.redactedJson,
    // the target that served the call (or the last one tried) and how many were, for a provider with targets
    "provider_target" -> ProviderTargetAttempts.of(attrs, originalProvider.id).getOrElse(JsNull).asValue,
  )

  private def auditError(consumedUsing: String, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue, start: Long, error: JsValue)(using env: Env): Unit = {
    AuditEvent.generic("LLMUsageAudit") {
      commonFields(consumedUsing, prompt, attrs, originalBody) ++ Json.obj("error" -> error, "output" -> JsNull, "call_duration" -> (System.currentTimeMillis() - start))
    }.toAnalytics()
  }

  // usage/costs/impacts are only known once the inner clients have run, hence the attrs lookups
  private def auditSuccess(consumedUsing: String, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue, output: JsObject)(using ec: ExecutionContext, env: Env): Future[Unit] = {
    val usageSlug: JsObject = attrs.get(otoroshi.plugins.Keys.ExtraAnalyticsDataKey).flatMap(_.select("ai").asOpt[Seq[JsObject]]).flatMap(_.lastOption).flatMap(_.asOpt[JsObject]).getOrElse(Json.obj())
    val impacts = attrs.get(ChatClientWithEcoImpact.key)
    val costs = attrs.get(ChatClientWithCostsTracking.key)
    val ext = env.adminExtensions.extension[AiExtension].get
    val totalCost = costs.map(_.totalCost)
    // A call handed over to another provider counts for the budgets of both: the provider that served it counted it
    // against the budgets it is in the scope of, this one counts it against those it is alone in the scope of. A
    // usage is what tells a call from another, without one there is no telling what was already counted
    val usage = attrs.get(ChatClient.ApiUsageKey)
    val totalTokens = usage.map(_.usage.totalTokens)
    // the rate limits count what a provider served: the one that handed the call over consumed nothing
    if (!HandOver.by(attrs, originalProvider)) LlmTokensRateLimits.count(attrs, callOf(originalBody), totalTokens)
    val scope = (originalProvider, modelOf(originalBody))
    val counted = usage match {
      case Some(served) => ext.datastores.budgetsDataStore.updateUsage(totalCost, totalTokens, AiBudgetUsageKind.Inference, attrs, scope.some, HandOver.claims(attrs, served).some)
      case None if HandOver.by(attrs, originalProvider) => WithingBudgetConsumptions().vfuture
      case None => ext.datastores.budgetsDataStore.updateUsage(totalCost, totalTokens, AiBudgetUsageKind.Inference, attrs, scope.some)
    }
    counted.map { budgetIds =>
      AuditEvent.generic("LLMUsageAudit") {
        usageSlug ++ commonFields(consumedUsing, prompt, attrs, originalBody) ++ output ++ Json.obj(
          "error" -> JsNull,
          "impacts" -> impacts.map(_.json(ext.llmImpactsSettings.embedDescriptionInJson)).getOrElse(JsNull).asValue,
          "costs" -> costs.map(_.json).getOrElse(JsNull).asValue,
          "budgets" -> budgetIds.json,
          "consumer_rate_limit" -> consumerRateLimit(attrs, usageSlug),
        )
      }.toAnalytics()
      ()
    }
  }

  // the model a call on this provider is about, as budgets are scoped on it
  private def modelOf(originalBody: JsValue): String =
    originalBody.select("model").asOptString.orElse(originalProvider.options.select("model").asOptString).getOrElse("--")

  // the model this provider calls: the one of the request is ignored when the provider does not let callers choose it
  private def callOf(originalBody: JsValue): ModelCall = {
    val requested = originalBody.select("model").asOptString
      .filter(_ => originalProvider.options.select("allow_config_override").asOptBoolean.getOrElse(true))
    ModelCall.of(originalProvider, requested, chatClient.computeModel(Json.obj()).orElse(originalProvider.options.select("model").asOptString))
  }

  // the budget check needs the provider and the model in the attrs
  private def prepare(attrs: TypedMap, originalBody: JsValue): ModelCall = {
    HandOver.start(attrs, originalProvider)
    attrs.put(ChatClientWithAuding.ProviderKey -> originalProvider)
    attrs.put(ChatClientWithAuding.ModelKey -> modelOf(originalBody))
    callOf(originalBody)
  }

  override def invoke(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    val consumedUsing = kind.consumedUsing(streaming = false)
    val start = System.currentTimeMillis()
    val call = prepare(attrs, originalBody)
    ModelCallAdmission.admit(attrs, call)(
      chatClient.invoke(kind, prompt, attrs, originalBody).andThen {
        case Failure(exception) => auditError(consumedUsing, prompt, attrs, originalBody, start, Json.obj("exception" -> exception.getMessage))
        case Success(Left(err)) => auditError(consumedUsing, prompt, attrs, originalBody, start, err)
        case Success(Right(value)) => auditSuccess(consumedUsing, prompt, attrs, originalBody, Json.obj(
          "output" -> value.json(env),
          "call_duration" -> (System.currentTimeMillis() - start),
          "finish_reason" -> LlmCallTelemetry.js(LlmCallTelemetry.finishReasonOf(value)),
        ))
      }
    )
  }

  override def invokeStream(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    val consumedUsing = kind.consumedUsing(streaming = true)
    val start = System.currentTimeMillis()
    val call = prepare(attrs, originalBody)
    ModelCallAdmission.admit(attrs, call)(
      chatClient.invokeStream(kind, prompt, attrs, originalBody).transformWith {
        case Failure(exception) =>
          auditError(consumedUsing, prompt, attrs, originalBody, start, Json.obj("exception" -> exception.getMessage))
          FastFuture.failed(exception)
        case Success(Left(err)) =>
          auditError(consumedUsing, prompt, attrs, originalBody, start, err)
          FastFuture.successful(Left(err))
        case Success(Right(value)) => {
          var seq = Seq.empty[ChatResponseChunk]
          // the first chunk carrying something to show: role only chunks come before any token
          val firstTokenAt = new AtomicLong(0L)
          val source = value
            .alsoTo(Sink.foreach { chunk =>
              if (firstTokenAt.get() == 0L && LlmCallTelemetry.carriesToken(chunk)) firstTokenAt.compareAndSet(0L, System.currentTimeMillis())
              seq = seq :+ chunk
            })
            .alsoTo(Sink.onComplete { _ =>
              // the audited output is rebuilt from the chunks: the individual ones for traceability,
              // the aggregated text + usage as the equivalent of a blocking response
              val usageSlug: JsObject = attrs.get(otoroshi.plugins.Keys.ExtraAnalyticsDataKey).flatMap(_.select("ai").asOpt[Seq[JsObject]]).flatMap(_.lastOption).flatMap(_.asOpt[JsObject]).getOrElse(Json.obj())
              val aggregated = ChatResponse(
                raw = Json.obj(),
                generations = Seq(ChatGeneration(OutputChatMessage("assistant", seq.flatMap(_.choices.flatMap(_.delta.content)).mkString(""), None, Json.obj()))),
                metadata = ChatResponseMetadata(
                  rateLimit = ChatResponseMetadataRateLimit(
                    requestsLimit = usageSlug.select("rate_limit").select("requests_limit").asOptLong.getOrElse(-1L),
                    requestsRemaining = usageSlug.select("rate_limit").select("requests_remaining").asOptLong.getOrElse(-1L),
                    tokensLimit = usageSlug.select("rate_limit").select("tokens_limit").asOptLong.getOrElse(-1L),
                    tokensRemaining = usageSlug.select("rate_limit").select("tokens_remaining").asOptLong.getOrElse(-1L),
                  ),
                  usage = ChatResponseMetadataUsage(
                    promptTokens = usageSlug.select("usage").select("prompt_tokens").asOptLong.getOrElse(-1L),
                    generationTokens = usageSlug.select("usage").select("generation_tokens").asOptLong.getOrElse(-1L),
                    reasoningTokens = usageSlug.select("usage").select("reasoning_tokens").asOptLong.getOrElse(-1L),
                    cachedTokens = usageSlug.select("usage").select("cached_tokens").asOptLong.getOrElse(0L),
                    cacheWriteTokens = usageSlug.select("usage").select("cache_write_tokens").asOptLong.getOrElse(0L),
                  ),
                  cache = None
                )
              )
              auditSuccess(consumedUsing, prompt, attrs, originalBody, Json.obj(
                "output_stream" -> JsArray(seq.map(_.json(env))),
                "output" -> aggregated.json(env),
                "call_duration" -> (System.currentTimeMillis() - start),
                "time_to_first_token" -> Option(firstTokenAt.get()).filter(_ > 0L).map(t => JsNumber(t - start)).getOrElse(JsNull).asValue,
                "finish_reason" -> LlmCallTelemetry.js(LlmCallTelemetry.finishReasonOf(seq)),
              ))
            })
          FastFuture.successful(Right(source))
        }
      }
    )
  }
}

// Appends a synthetic final chunk carrying the usage a provider only reports at the end of a stream,
// so front-ends can report token counts on any streaming endpoint (`/responses` included).
class ChatClientWithStreamUsage(originalProvider: AiProvider, val chatClient: ChatClient) extends DecoratorChatClient {

  override def invokeStream(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    chatClient.invokeStream(kind, prompt, attrs, originalBody).map {
      case Left(err) => Left(err)
      // the provider this call was handed over to ended its stream with that chunk already
      case Right(resp) if HandOver.by(attrs, originalProvider) => Right(resp)
      case Right(resp) => {
        val promise = Promise.apply[Option[ChatResponseChunk]]()
        val ref = new AtomicReference[String](null)
        // The final synthetic chunk carries the finish_reason. We strip it from upstream chunks, so we keep the
        // last real one to report it as is: a stream truncated on "length" or stopped by a content filter must
        // not be reported as a clean "stop". Only when the provider sent none do we fall back to the tool_calls
        // heuristic, then to "stop".
        val hadToolCalls = new java.util.concurrent.atomic.AtomicBoolean(false)
        val lastFinishReason = new AtomicReference[String](null)
        resp
          .map { chunk =>
            if (ref.get() == null) {
              ref.set(chunk.model)
            }
            if (chunk.choices.exists(_.delta.tool_calls.nonEmpty)) {
              hadToolCalls.set(true)
            }
            chunk.choices.flatMap(_.finishReason).lastOption.foreach(reason => lastFinishReason.set(reason))
            chunk
          }
          .map(r => r.copy(choices = r.choices.map(c => c.copy(finishReason = None))))
          .alsoTo(Sink.onComplete { _ =>
            promise.trySuccess(ChatResponseChunk(
              id = s"chatcmpl-${ULID.random().toLowerCase()}",
              created = (System.currentTimeMillis() / 1000L),
              model = ref.get(),
              usage = attrs.get(ChatClient.ApiUsageKey).map(_.usage),
              choices = Seq(ChatResponseChunkChoice(
                index = 0L,
                delta = ChatResponseChunkChoiceDelta(None),
                finishReason = Option(lastFinishReason.get()).getOrElse(if (hadToolCalls.get()) "tool_calls" else "stop").some,
              )),
            ).some)
          }).concat(Source.lazyFuture(() => promise.future).flatMapConcat(opt => Source(opt.toList))).right
      }
    }
  }
}

object EmbeddingModelClientWithAuditing {
  def applyIfPossible(tuple: (EmbeddingModel, EmbeddingModelClient, Env)): EmbeddingModelClient = {
    new EmbeddingModelClientWithAuditing(tuple._1, tuple._2)
  }
}

class EmbeddingModelClientWithAuditing(originalModel: EmbeddingModel, val embeddingModelClient: EmbeddingModelClient) extends DecoratorEmbeddingModelClient {

  override def embed(opts: EmbeddingClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, EmbeddingResponse]] = {
    val startTime = System.currentTimeMillis()
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    attrs.put(ChatClientWithAuding.ProviderKey -> originalModel)
    attrs.put(ChatClientWithAuding.ModelKey -> opts.model.getOrElse("--"))
    val call = ModelCall.of(originalModel, opts.model, originalModel.config.at("options.model").asOptString)
    ModelCallAdmission.admit(attrs, call)(
      embeddingModelClient.embed(opts, rawBody, attrs).andThen {
        case Failure(exception) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> Json.obj(
                "exception" -> exception.getMessage
              ),
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "embedding_model/embedding",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Left(err)) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> err,
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "embedding_model/embedding",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Right(resp)) => {
          val impacts = attrs.get(ChatClientWithEcoImpact.key)
          val costs = attrs.get(ChatClientWithCostsTracking.key)
          val ext = env.adminExtensions.extension[AiExtension].get
          val totalCost = costs.map(_.totalCost)
          // read from the response, not from the attrs: the attr below is only set further down, so reading
          // it here always yielded None and the tokens never reached the budget
          val totalTokens: Option[Long] = Some(resp.metadata.tokenUsage).filter(_ > 0L)
          LlmTokensRateLimits.count(attrs, call, totalTokens)
          ext.datastores.budgetsDataStore.updateUsage(totalCost, totalTokens, AiBudgetUsageKind.Embedding, attrs).map { budgetIds =>
            val _output = resp.toOpenAiJson("vector").asObject
            val slug = Json.obj(
              "provider_kind" -> originalModel.provider.toLowerCase,
              "provider" -> originalModel.id,
              "duration" -> (System.currentTimeMillis() - startTime),
            ) ++ _output
            attrs.update(EmbeddingModelClient.ApiUsageKey -> resp.metadata)
            attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
              case Some(obj@JsObject(_)) => {
                val arr = obj.select("ai-embedding").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                val newArr = arr ++ Seq(slug)
                obj ++ Json.obj("ai-embedding" -> newArr)
              }
              case None => Json.obj("ai-embedding" -> Seq(slug))
            }
            AuditEvent.generic("LLMUsageAudit") {
              Json.obj(
                "provider_kind" -> originalModel.provider.toLowerCase,
                "provider" -> originalModel.id,
                "duration" -> (System.currentTimeMillis() - startTime),
                "error" -> JsNull,
                "consumed_using" -> "embedding_model/embedding",
                "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
                "user" -> user.map(_.json).getOrElse(JsNull).asValue,
                "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
                "route" -> route.map(_.json).getOrElse(JsNull).asValue,
                "input_body" -> rawBody,
                "output" -> _output,
                "provider_details" -> originalModel.redactedJson,
                "impacts" -> impacts.map(_.json(ext.llmImpactsSettings.embedDescriptionInJson)).getOrElse(JsNull).asValue,
                "costs" -> costs.map(_.json).getOrElse(JsNull).asValue,
                "budgets" -> budgetIds.json
              ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
            }.toAnalytics()
          }
        }
      }
    )
  }
}

object AudioModelClientWithAuditing {
  def applyIfPossible(tuple: (AudioModel, AudioModelClient, Env)): AudioModelClient = {
    new AudioModelClientWithAuditing(tuple._1, tuple._2)
  }
}

class AudioModelClientWithAuditing(originalModel: AudioModel, val audioModelClient: AudioModelClient) extends DecoratorAudioModelClient {

  override def translate(opts: AudioModelClientTranslationInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, AudioTranscriptionResponse]] = {
    val startTime = System.currentTimeMillis()
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    attrs.put(ChatClientWithAuding.ProviderKey -> originalModel)
    attrs.put(ChatClientWithAuding.ModelKey -> opts.model.getOrElse("--"))
    val call = ModelCall.of(originalModel, opts.model, originalModel.config.at("translate.model").asOptString)
    ModelCallAdmission.admit(attrs, call)(
      audioModelClient.translate(opts, rawBody, attrs).andThen {
        case Failure(exception) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> Json.obj(
                "exception" -> exception.getMessage
              ),
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "audio_model/translate",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Left(err)) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> err,
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "audio_model/translate",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Right(resp)) => {
          val impacts = attrs.get(ChatClientWithEcoImpact.key)
          val costs = attrs.get(ChatClientWithCostsTracking.key)
          val ext = env.adminExtensions.extension[AiExtension].get
          val totalCost = costs.map(_.totalCost)
          // read from the response, not from the attrs: the attr below is only set further down, so reading
          // it here always yielded None and the tokens never reached the budget
          val totalTokens: Option[Long] = Some(resp.metadata.usage.total).filter(_ > 0L)
          LlmTokensRateLimits.count(attrs, call, totalTokens)
          ext.datastores.budgetsDataStore.updateUsage(totalCost, totalTokens, AiBudgetUsageKind.Audio, attrs).map { budgetIds =>
            val _output = resp.toOpenAiJson(env).asObject
            val slug = Json.obj(
              "provider_kind" -> originalModel.provider.toLowerCase,
              "provider" -> originalModel.id,
              "duration" -> (System.currentTimeMillis() - startTime),
            ) ++ _output
            attrs.update(AudioModelClient.ApiUsageKey -> resp.metadata)
            attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
              case Some(obj@JsObject(_)) => {
                val arr = obj.select("ai-audio").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                val newArr = arr ++ Seq(slug)
                obj ++ Json.obj("ai-audio" -> newArr)
              }
              case None => Json.obj("ai-audio" -> Seq(slug))
            }
            AuditEvent.generic("LLMUsageAudit") {
              Json.obj(
                "provider_kind" -> originalModel.provider.toLowerCase,
                "provider" -> originalModel.id,
                "duration" -> (System.currentTimeMillis() - startTime),
                "error" -> JsNull,
                "consumed_using" -> "audio_model/translate",
                "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
                "user" -> user.map(_.json).getOrElse(JsNull).asValue,
                "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
                "route" -> route.map(_.json).getOrElse(JsNull).asValue,
                "input_body" -> rawBody,
                "output" -> _output,
                "provider_details" -> originalModel.redactedJson,
                "impacts" -> impacts.map(_.json(ext.llmImpactsSettings.embedDescriptionInJson)).getOrElse(JsNull).asValue,
                "costs" -> costs.map(_.json).getOrElse(JsNull).asValue,
                "budgets" -> budgetIds.json
              ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
            }.toAnalytics()
          }
        }
      }
    )
  }

  override def speechToText(opts: AudioModelClientSpeechToTextInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, AudioTranscriptionResponse]] = {
    val startTime = System.currentTimeMillis()
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    attrs.put(ChatClientWithAuding.ProviderKey -> originalModel)
    attrs.put(ChatClientWithAuding.ModelKey -> opts.model.getOrElse("--"))
    val call = ModelCall.of(originalModel, opts.model, originalModel.config.at("stt.model").asOptString)
    ModelCallAdmission.admit(attrs, call)(
      audioModelClient.speechToText(opts, rawBody, attrs).andThen {
        case Failure(exception) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> Json.obj(
                "exception" -> exception.getMessage
              ),
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "audio_model/stt",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Left(err)) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> err,
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "audio_model/stt",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Right(resp)) => {
          val impacts = attrs.get(ChatClientWithEcoImpact.key)
          val costs = attrs.get(ChatClientWithCostsTracking.key)
          val ext = env.adminExtensions.extension[AiExtension].get
          val totalCost = costs.map(_.totalCost)
          // read from the response, not from the attrs: the attr below is only set further down, so reading
          // it here always yielded None and the tokens never reached the budget
          val totalTokens: Option[Long] = Some(resp.metadata.usage.total).filter(_ > 0L)
          LlmTokensRateLimits.count(attrs, call, totalTokens)
          ext.datastores.budgetsDataStore.updateUsage(totalCost, totalTokens, AiBudgetUsageKind.Audio, attrs).map { budgetIds =>
            val _output = resp.toOpenAiJson(env).asObject
            val slug = Json.obj(
              "provider_kind" -> originalModel.provider.toLowerCase,
              "provider" -> originalModel.id,
              "duration" -> (System.currentTimeMillis() - startTime),
            ) ++ _output
            attrs.update(AudioModelClient.ApiUsageKey -> resp.metadata)
            attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
              case Some(obj@JsObject(_)) => {
                val arr = obj.select("ai-audio").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                val newArr = arr ++ Seq(slug)
                obj ++ Json.obj("ai-audio" -> newArr)
              }
              case None => Json.obj("ai-audio" -> Seq(slug))
            }
            AuditEvent.generic("LLMUsageAudit") {
              Json.obj(
                "provider_kind" -> originalModel.provider.toLowerCase,
                "provider" -> originalModel.id,
                "duration" -> (System.currentTimeMillis() - startTime),
                "error" -> JsNull,
                "consumed_using" -> "audio_model/stt",
                "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
                "user" -> user.map(_.json).getOrElse(JsNull).asValue,
                "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
                "route" -> route.map(_.json).getOrElse(JsNull).asValue,
                "input_body" -> rawBody,
                "output" -> _output,
                "provider_details" -> originalModel.redactedJson,
                "impacts" -> impacts.map(_.json(ext.llmImpactsSettings.embedDescriptionInJson)).getOrElse(JsNull).asValue,
                "costs" -> costs.map(_.json).getOrElse(JsNull).asValue,
                "budgets" -> budgetIds.json
              ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
            }.toAnalytics()
          }
        }
      }
    )
  }

  // A voice answers with a stream of audio and no usage at all: it used to go straight through, audited by
  // nothing and counted by no budget. What it read is what bills it, and the costs decorator has put that
  // in the attrs by now.
  override def textToSpeech(opts: AudioModelClientTextToSpeechInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, (Source[ByteString, ?], String)]] = {
    val startTime = System.currentTimeMillis()
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    attrs.put(ChatClientWithAuding.ProviderKey -> originalModel)
    attrs.put(ChatClientWithAuding.ModelKey -> opts.model.getOrElse("--"))
    val call = ModelCall.of(originalModel, opts.model, originalModel.config.at("tts.model").asOptString)
    def failed(error: JsValue): Unit = {
      AuditEvent.generic("LLMUsageAudit") {
        Json.obj(
          "error" -> error,
          "provider_kind" -> originalModel.provider.toLowerCase,
          "consumed_using" -> "audio_model/tts",
          "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
          "user" -> user.map(_.json).getOrElse(JsNull).asValue,
          "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
          "route" -> route.map(_.json).getOrElse(JsNull).asValue,
          "input_body" -> rawBody,
          "output" -> JsNull,
          "provider_details" -> originalModel.redactedJson
        ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
      }.toAnalytics()
    }
    ModelCallAdmission.admit(attrs, call, countable = false)(
      audioModelClient.textToSpeech(opts, rawBody, attrs).andThen {
        case Failure(exception) => failed(Json.obj("exception" -> exception.getMessage))
        case Success(Left(err)) => failed(err)
        case Success(Right((_, contentType))) => {
          val impacts = attrs.get(ChatClientWithEcoImpact.key)
          val costs = attrs.get(ChatClientWithCostsTracking.key)
          val ext = env.adminExtensions.extension[AiExtension].get
          ext.datastores.budgetsDataStore.updateUsage(costs.map(_.totalCost), None, AiBudgetUsageKind.Audio, attrs).map { budgetIds =>
            val _output = Json.obj("characters" -> opts.input.length, "content_type" -> contentType)
            val slug = Json.obj(
              "provider_kind" -> originalModel.provider.toLowerCase,
              "provider" -> originalModel.id,
              "duration" -> (System.currentTimeMillis() - startTime),
            ) ++ _output
            attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
              case Some(obj@JsObject(_)) => {
                val arr = obj.select("ai-audio").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                obj ++ Json.obj("ai-audio" -> (arr ++ Seq(slug)))
              }
              case None => Json.obj("ai-audio" -> Seq(slug))
            }
            AuditEvent.generic("LLMUsageAudit") {
              Json.obj(
                "provider_kind" -> originalModel.provider.toLowerCase,
                "provider" -> originalModel.id,
                "duration" -> (System.currentTimeMillis() - startTime),
                "error" -> JsNull,
                "consumed_using" -> "audio_model/tts",
                "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
                "user" -> user.map(_.json).getOrElse(JsNull).asValue,
                "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
                "route" -> route.map(_.json).getOrElse(JsNull).asValue,
                "input_body" -> rawBody,
                "output" -> _output,
                "provider_details" -> originalModel.redactedJson,
                "impacts" -> impacts.map(_.json(ext.llmImpactsSettings.embedDescriptionInJson)).getOrElse(JsNull).asValue,
                "costs" -> costs.map(_.json).getOrElse(JsNull).asValue,
                "budgets" -> budgetIds.json
              ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
            }.toAnalytics()
          }
        }
      }
    )
  }
}

object ImageModelClientWithAuditing {
  def applyIfPossible(tuple: (ImageModel, ImageModelClient, Env)): ImageModelClient = {
    new ImageModelClientWithAuditing(tuple._1, tuple._2)
  }
}

class ImageModelClientWithAuditing(originalModel: ImageModel, val imageModelClient: ImageModelClient) extends DecoratorImageModelClient {

  override def edit(opts: ImageModelClientEditionInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ImagesGenResponse]] = {
    val startTime = System.currentTimeMillis()
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    attrs.put(ChatClientWithAuding.ProviderKey -> originalModel)
    attrs.put(ChatClientWithAuding.ModelKey -> opts.model.getOrElse("--"))
    val call = ModelCall.of(originalModel, opts.model, originalModel.config.at("options.edition.model").asOptString)
    ModelCallAdmission.admit(attrs, call)(
      imageModelClient.edit(opts, rawBody, attrs).andThen {
        case Failure(exception) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> Json.obj(
                "exception" -> exception.getMessage
              ),
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "image_model/edit",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Left(err)) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> err,
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "image_model/edit",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Right(resp)) => {
          val impacts = attrs.get(ChatClientWithEcoImpact.key)
          val costs = attrs.get(ChatClientWithCostsTracking.key)
          val ext = env.adminExtensions.extension[AiExtension].get
          val totalCost = costs.map(_.totalCost)
          // read from the response, not from the attrs: the attr below is only set further down, so reading
          // it here always yielded None and the tokens never reached the budget
          val totalTokens: Option[Long] = Some(resp.metadata.usage.totalTokens).filter(_ > 0L)
          LlmTokensRateLimits.count(attrs, call, totalTokens)
          ext.datastores.budgetsDataStore.updateUsage(totalCost, totalTokens, AiBudgetUsageKind.Image, attrs).map { budgetIds =>
            val _output = resp.toOpenAiJson(env).asObject
            val slug = Json.obj(
              "provider_kind" -> originalModel.provider.toLowerCase,
              "provider" -> originalModel.id,
              "duration" -> (System.currentTimeMillis() - startTime),
            ) ++ _output
            attrs.update(ImageModelClient.ApiUsageKey -> resp.metadata)
            attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
              case Some(obj@JsObject(_)) => {
                val arr = obj.select("ai-image").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                val newArr = arr ++ Seq(slug)
                obj ++ Json.obj("ai-image" -> newArr)
              }
              case None => Json.obj("ai-image" -> Seq(slug))
            }
            AuditEvent.generic("LLMUsageAudit") {
              Json.obj(
                "provider_kind" -> originalModel.provider.toLowerCase,
                "provider" -> originalModel.id,
                "duration" -> (System.currentTimeMillis() - startTime),
                "error" -> JsNull,
                "consumed_using" -> "image_model/edit",
                "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
                "user" -> user.map(_.json).getOrElse(JsNull).asValue,
                "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
                "route" -> route.map(_.json).getOrElse(JsNull).asValue,
                "input_body" -> rawBody,
                "output" -> _output,
                "provider_details" -> originalModel.redactedJson,
                "impacts" -> impacts.map(_.json(ext.llmImpactsSettings.embedDescriptionInJson)).getOrElse(JsNull).asValue,
                "costs" -> costs.map(_.json).getOrElse(JsNull).asValue,
                "budgets" -> budgetIds.json
              ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
            }.toAnalytics()
          }
        }
      }
    )
  }

  override def generate(opts: ImageModelClientGenerationInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ImagesGenResponse]] = {
    val startTime = System.currentTimeMillis()
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    attrs.put(ChatClientWithAuding.ProviderKey -> originalModel)
    attrs.put(ChatClientWithAuding.ModelKey -> opts.model.getOrElse("--"))
    val call = ModelCall.of(originalModel, opts.model, originalModel.config.at("options.generation.model").asOptString)
    ModelCallAdmission.admit(attrs, call)(
      imageModelClient.generate(opts, rawBody, attrs).andThen {
        case Failure(exception) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> Json.obj(
                "exception" -> exception.getMessage
              ),
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "image_model/generate",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Left(err)) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> err,
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "image_model/generate",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Right(resp)) => {
          val impacts = attrs.get(ChatClientWithEcoImpact.key)
          val costs = attrs.get(ChatClientWithCostsTracking.key)
          val ext = env.adminExtensions.extension[AiExtension].get
          val totalCost = costs.map(_.totalCost)
          // read from the response, not from the attrs: the attr below is only set further down, so reading
          // it here always yielded None and the tokens never reached the budget
          val totalTokens: Option[Long] = Some(resp.metadata.usage.totalTokens).filter(_ > 0L)
          LlmTokensRateLimits.count(attrs, call, totalTokens)
          ext.datastores.budgetsDataStore.updateUsage(totalCost, totalTokens, AiBudgetUsageKind.Image, attrs).map { budgetIds =>
            val _output = resp.toOpenAiJson(env).asObject
            val slug = Json.obj(
              "provider_kind" -> originalModel.provider.toLowerCase,
              "provider" -> originalModel.id,
              "duration" -> (System.currentTimeMillis() - startTime),
            ) ++ _output
            attrs.update(ImageModelClient.ApiUsageKey -> resp.metadata)
            attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
              case Some(obj@JsObject(_)) => {
                val arr = obj.select("ai-image").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                val newArr = arr ++ Seq(slug)
                obj ++ Json.obj("ai-image" -> newArr)
              }
              case None => Json.obj("ai-image" -> Seq(slug))
            }
            AuditEvent.generic("LLMUsageAudit") {
              Json.obj(
                "provider_kind" -> originalModel.provider.toLowerCase,
                "provider" -> originalModel.id,
                "duration" -> (System.currentTimeMillis() - startTime),
                "error" -> JsNull,
                "consumed_using" -> "image_model/generate",
                "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
                "user" -> user.map(_.json).getOrElse(JsNull).asValue,
                "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
                "route" -> route.map(_.json).getOrElse(JsNull).asValue,
                "input_body" -> rawBody,
                "output" -> _output,
                "provider_details" -> originalModel.redactedJson,
                "impacts" -> impacts.map(_.json(ext.llmImpactsSettings.embedDescriptionInJson)).getOrElse(JsNull).asValue,
                "costs" -> costs.map(_.json).getOrElse(JsNull).asValue,
                "budgets" -> budgetIds.json
              ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
            }.toAnalytics()
          }
        }
      }
    )
  }
}

object ModerationModelClientWithAuditing {
  def applyIfPossible(tuple: (ModerationModel, ModerationModelClient, Env)): ModerationModelClient = {
    new ModerationModelClientWithAuditing(tuple._1, tuple._2)
  }
}

class ModerationModelClientWithAuditing(originalModel: ModerationModel, val moderationModelClient: ModerationModelClient) extends DecoratorModerationModelClient {

  override def moderate(opts: ModerationModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ModerationResponse]] = {
    val startTime = System.currentTimeMillis()
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    attrs.put(ChatClientWithAuding.ProviderKey -> originalModel)
    attrs.put(ChatClientWithAuding.ModelKey -> opts.model.getOrElse("--"))
    val call = ModelCall.of(originalModel, opts.model, originalModel.config.at("options.model").asOptString)
    ModelCallAdmission.admit(attrs, call)(
      moderationModelClient.moderate(opts, rawBody, attrs).andThen {
        case Failure(exception) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> Json.obj(
                "exception" -> exception.getMessage
              ),
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "moderation_model/moderate",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Left(err)) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> err,
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "moderation_model/moderate",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Right(resp)) => {
          val impacts = attrs.get(ChatClientWithEcoImpact.key)
          val costs = attrs.get(ChatClientWithCostsTracking.key)
          val ext = env.adminExtensions.extension[AiExtension].get
          val totalCost = costs.map(_.totalCost)
          // same as embeddings: the attr is only set below, so the tokens never reached the budget
          val totalTokens: Option[Long] = Some(resp.metadata.usage.total).filter(_ > 0L)
          LlmTokensRateLimits.count(attrs, call, totalTokens)
          ext.datastores.budgetsDataStore.updateUsage(totalCost, totalTokens, AiBudgetUsageKind.Moderation, attrs).map { budgetIds =>
            val _output = resp.toOpenAiJson(env).asObject
            val slug = Json.obj(
              "provider_kind" -> originalModel.provider.toLowerCase,
              "provider" -> originalModel.id,
              "duration" -> (System.currentTimeMillis() - startTime),
            ) ++ _output
            attrs.update(ModerationModelClient.ApiUsageKey -> resp.metadata)
            attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
              case Some(obj@JsObject(_)) => {
                val arr = obj.select("ai-moderation").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                val newArr = arr ++ Seq(slug)
                obj ++ Json.obj("ai-moderation" -> newArr)
              }
              case None => Json.obj("ai-moderation" -> Seq(slug))
            }
            AuditEvent.generic("LLMUsageAudit") {
              Json.obj(
                "provider_kind" -> originalModel.provider.toLowerCase,
                "provider" -> originalModel.id,
                "duration" -> (System.currentTimeMillis() - startTime),
                "error" -> JsNull,
                "consumed_using" -> "moderation_model/moderate",
                "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
                "user" -> user.map(_.json).getOrElse(JsNull).asValue,
                "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
                "route" -> route.map(_.json).getOrElse(JsNull).asValue,
                "input_body" -> rawBody,
                "output" -> _output,
                "provider_details" -> originalModel.redactedJson,
                "impacts" -> impacts.map(_.json(ext.llmImpactsSettings.embedDescriptionInJson)).getOrElse(JsNull).asValue,
                "costs" -> costs.map(_.json).getOrElse(JsNull).asValue,
                "budgets" -> budgetIds.json
              ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
            }.toAnalytics()
          }
        }
      }
    )
  }
}

object DecisionModelClientWithAuditing {
  def applyIfPossible(tuple: (DecisionModel, DecisionModelClient, Env)): DecisionModelClient = {
    new DecisionModelClientWithAuditing(tuple._1, tuple._2)
  }

  // the pictures a state comes with (`images`, TypeSafe `assets`) are megabytes of base64: an event says how many there were
  def auditedBody(rawBody: JsObject): JsObject = rawBody.applyOnWithOpt(rawBody.select("images").asOpt[JsArray]) {
    case (body, images) => body ++ Json.obj("images" -> s"${images.value.size} image(s)")
  }.applyOnWithOpt(rawBody.select("assets").asOpt[JsObject]) {
    case (body, assets) => body ++ Json.obj("assets" -> s"${assets.value.size} asset(s)")
  }
}

class DecisionModelClientWithAuditing(originalModel: DecisionModel, val decisionModelClient: DecisionModelClient) extends DecoratorDecisionModelClient {

  private val consumedUsing = "decision_model/decide"

  override def decide(opts: DecisionModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, DecisionResponse]] = {
    val startTime = System.currentTimeMillis()
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    val inputBody = DecisionModelClientWithAuditing.auditedBody(rawBody)
    attrs.put(ChatClientWithAuding.ProviderKey -> originalModel)
    attrs.put(ChatClientWithAuding.ModelKey -> opts.model.orElse(originalModel.defaultModel).getOrElse("--"))
    val call = ModelCall.of(originalModel, opts.model.filter(_ => originalModel.allowConfigOverride), originalModel.defaultModel)
    def failure(error: JsValue): Unit = {
      AuditEvent.generic("LLMUsageAudit") {
        Json.obj(
          "error" -> error,
          "provider_kind" -> originalModel.provider.toLowerCase,
          "provider" -> originalModel.id,
          "duration" -> (System.currentTimeMillis() - startTime),
          "consumed_using" -> consumedUsing,
          "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
          "user" -> user.map(_.json).getOrElse(JsNull).asValue,
          "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
          "route" -> route.map(_.json).getOrElse(JsNull).asValue,
          "input_body" -> inputBody,
          "output" -> JsNull,
          "provider_details" -> originalModel.redactedJson
        ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
      }.toAnalytics()
    }
    ModelCallAdmission.admit(attrs, call)(
      decisionModelClient.decide(opts, rawBody, attrs).andThen {
        case Failure(exception) => failure(Json.obj("exception" -> exception.getMessage))
        case Success(Left(err)) => failure(err)
        case Success(Right(resp)) => {
          val impacts = attrs.get(ChatClientWithEcoImpact.key)
          val ext = env.adminExtensions.extension[AiExtension].get
          // a decision made by a text provider was billed and counted against budgets by that provider
          val costs = if (resp.metadata.delegated) None else attrs.get(ChatClientWithCostsTracking.key)
          val totalCost = costs.map(_.totalCost)
          val totalTokens: Option[Long] = if (resp.metadata.delegated) None else Some(resp.metadata.usage.total).filter(_ > 0L)
          // the text provider of an emulated decision was called on its behalf: the rate limits count the decision
          LlmTokensRateLimits.count(attrs, call, Some(resp.metadata.usage.total).filter(_ > 0L))
          ext.datastores.budgetsDataStore.updateUsage(totalCost, totalTokens, AiBudgetUsageKind.Decision, attrs, claims = HandOver.claims(attrs, resp.metadata).some).map { budgetIds =>
            val _output = resp.toJson(env)
            val slug = Json.obj(
              "provider_kind" -> originalModel.provider.toLowerCase,
              "provider" -> originalModel.id,
              "duration" -> (System.currentTimeMillis() - startTime),
            ) ++ _output
            attrs.update(DecisionModelClient.ApiUsageKey -> resp.metadata)
            attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
              case Some(obj@JsObject(_)) => {
                val arr = obj.select("ai-decision").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                val newArr = arr ++ Seq(slug)
                obj ++ Json.obj("ai-decision" -> newArr)
              }
              case None => Json.obj("ai-decision" -> Seq(slug))
            }
            AuditEvent.generic("LLMUsageAudit") {
              Json.obj(
                "provider_kind" -> originalModel.provider.toLowerCase,
                "provider" -> originalModel.id,
                "duration" -> (System.currentTimeMillis() - startTime),
                "error" -> JsNull,
                "consumed_using" -> consumedUsing,
                "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
                "user" -> user.map(_.json).getOrElse(JsNull).asValue,
                "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
                "route" -> route.map(_.json).getOrElse(JsNull).asValue,
                "input_body" -> inputBody,
                "output" -> _output,
                "provider_details" -> originalModel.redactedJson,
                "impacts" -> impacts.map(_.json(ext.llmImpactsSettings.embedDescriptionInJson)).getOrElse(JsNull).asValue,
                "costs" -> costs.map(_.json).getOrElse(JsNull).asValue,
                "budgets" -> budgetIds.json
              ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
            }.toAnalytics()
          }
        }
      }
    )
  }
}

object VideoModelClientWithAuditing {
  def applyIfPossible(tuple: (VideoModel, VideoModelClient, Env)): VideoModelClient = {
    new VideoModelClientWithAuditing(tuple._1, tuple._2)
  }
}

class VideoModelClientWithAuditing(originalModel: VideoModel, val videoModelClient: VideoModelClient) extends DecoratorVideoModelClient {

  override def generate(opts: VideoModelClientTextToVideoInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, VideosGenResponse]] = {
    val startTime = System.currentTimeMillis()
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    attrs.put(ChatClientWithAuding.ProviderKey -> originalModel)
    attrs.put(ChatClientWithAuding.ModelKey -> opts.model.getOrElse("--"))
    val call = ModelCall.of(originalModel, opts.model, originalModel.config.at("options.model").asOptString)
    ModelCallAdmission.admit(attrs, call)(
      videoModelClient.generate(opts, rawBody, attrs).andThen {
        case Failure(exception) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> Json.obj(
                "exception" -> exception.getMessage
              ),
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "video_model/generate",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Left(err)) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> err,
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "video_model/generate",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Right(resp)) => {
          val impacts = attrs.get(ChatClientWithEcoImpact.key)
          val costs = attrs.get(ChatClientWithCostsTracking.key)
          val ext = env.adminExtensions.extension[AiExtension].get
          val totalCost = costs.map(_.totalCost)
          // read from the response, not from the attrs: the attr below is only set further down, so reading
          // it here always yielded None and the tokens never reached the budget
          val totalTokens: Option[Long] = Some(resp.metadata.usage.totalTokens).filter(_ > 0L)
          LlmTokensRateLimits.count(attrs, call, totalTokens)
          ext.datastores.budgetsDataStore.updateUsage(totalCost, totalTokens, AiBudgetUsageKind.Video, attrs).map { budgetIds =>
            val _output = resp.toOpenAiJson(env).asObject
            val slug = Json.obj(
              "provider_kind" -> originalModel.provider.toLowerCase,
              "provider" -> originalModel.id,
              "duration" -> (System.currentTimeMillis() - startTime),
            ) ++ _output
            attrs.update(VideoModelClient.ApiUsageKey -> resp.metadata)
            attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
              case Some(obj@JsObject(_)) => {
                val arr = obj.select("ai-video").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                val newArr = arr ++ Seq(slug)
                obj ++ Json.obj("ai-video" -> newArr)
              }
              case None => Json.obj("ai-video" -> Seq(slug))
            }
            AuditEvent.generic("LLMUsageAudit") {
              Json.obj(
                "provider_kind" -> originalModel.provider.toLowerCase,
                "provider" -> originalModel.id,
                "duration" -> (System.currentTimeMillis() - startTime),
                "error" -> JsNull,
                "consumed_using" -> "video_model/generate",
                "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
                "user" -> user.map(_.json).getOrElse(JsNull).asValue,
                "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
                "route" -> route.map(_.json).getOrElse(JsNull).asValue,
                "input_body" -> rawBody,
                "output" -> _output,
                "provider_details" -> originalModel.redactedJson,
                "impacts" -> impacts.map(_.json(ext.llmImpactsSettings.embedDescriptionInJson)).getOrElse(JsNull).asValue,
                "costs" -> costs.map(_.json).getOrElse(JsNull).asValue,
                "budgets" -> budgetIds.json
              ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
            }.toAnalytics()
          }
        }
      }
    )
  }
}

object OcrModelClientWithAuditing {
  def applyIfPossible(tuple: (OcrModel, OcrModelClient, Env)): OcrModelClient = {
    new OcrModelClientWithAuditing(tuple._1, tuple._2)
  }
}

class OcrModelClientWithAuditing(originalModel: OcrModel, val ocrModelClient: OcrModelClient) extends DecoratorOcrModelClient {

  override def ocr(opts: OcrModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, OcrModelClientResponse]] = {
    val startTime = System.currentTimeMillis()
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    attrs.put(ChatClientWithAuding.ProviderKey -> originalModel)
    attrs.put(ChatClientWithAuding.ModelKey -> opts.model.getOrElse("--"))
    val call = ModelCall.of(originalModel, opts.model, originalModel.config.at("options.model").asOptString)
    ModelCallAdmission.admit(attrs, call)(
      ocrModelClient.ocr(opts, rawBody, attrs).andThen {
        case Failure(exception) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> Json.obj(
                "exception" -> exception.getMessage
              ),
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "ocr_model/ocr",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Left(err)) => {
          AuditEvent.generic("LLMUsageAudit") {
            Json.obj(
              "error" -> err,
              "provider_kind" -> originalModel.provider.toLowerCase,
              "consumed_using" -> "ocr_model/ocr",
              "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
              "user" -> user.map(_.json).getOrElse(JsNull).asValue,
              "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
              "route" -> route.map(_.json).getOrElse(JsNull).asValue,
              "input_body" -> rawBody,
              "output" -> JsNull,
              "provider_details" -> originalModel.redactedJson
            ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
          }.toAnalytics()
        }
        case Success(Right(resp)) => {
          val impacts = attrs.get(ChatClientWithEcoImpact.key)
          val costs = attrs.get(ChatClientWithCostsTracking.key)
          val ext = env.adminExtensions.extension[AiExtension].get
          val totalCost = costs.map(_.totalCost)
          val totalPages: Option[Long] = Some(resp.usage.pagesProcessed.toLong).filter(_ > 0L) // OCR is billed per page, not per token
          LlmTokensRateLimits.count(attrs, call, totalPages)
          ext.datastores.budgetsDataStore.updateUsage(totalCost, totalPages, AiBudgetUsageKind.Ocr, attrs).map { budgetIds =>
            val _output = resp.toJson.asObject
            val slug = Json.obj(
              "provider_kind" -> originalModel.provider.toLowerCase,
              "provider" -> originalModel.id,
              "duration" -> (System.currentTimeMillis() - startTime),
            ) ++ _output
            attrs.update(OcrModelClient.ApiUsageKey -> resp.usage)
            attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
              case Some(obj@JsObject(_)) => {
                val arr = obj.select("ai-ocr").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
                val newArr = arr ++ Seq(slug)
                obj ++ Json.obj("ai-ocr" -> newArr)
              }
              case None => Json.obj("ai-ocr" -> Seq(slug))
            }
            AuditEvent.generic("LLMUsageAudit") {
              Json.obj(
                "provider_kind" -> originalModel.provider.toLowerCase,
                "provider" -> originalModel.id,
                "duration" -> (System.currentTimeMillis() - startTime),
                "error" -> JsNull,
                "consumed_using" -> "ocr_model/ocr",
                "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
                "user" -> user.map(_.json).getOrElse(JsNull).asValue,
                "apikey" -> apikey.map(_.json).getOrElse(JsNull).asValue,
                "route" -> route.map(_.json).getOrElse(JsNull).asValue,
                "input_body" -> rawBody,
                "output" -> _output,
                "provider_details" -> originalModel.redactedJson,
                "impacts" -> impacts.map(_.json(ext.llmImpactsSettings.embedDescriptionInJson)).getOrElse(JsNull).asValue,
                "costs" -> costs.map(_.json).getOrElse(JsNull).asValue,
                "budgets" -> budgetIds.json
              ) ++ ProviderTargetAttempts.auditOf(attrs, originalModel.id)
            }.toAnalytics()
          }
        }
      }
    )
  }
}
