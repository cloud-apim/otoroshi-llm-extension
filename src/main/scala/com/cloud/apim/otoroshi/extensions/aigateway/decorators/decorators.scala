package com.cloud.apim.otoroshi.extensions.aigateway.decorators

import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.entities.*
import com.cloud.apim.otoroshi.extensions.aigateway.*
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import play.api.libs.json.{JsObject, JsValue}

import scala.concurrent.{ExecutionContext, Future}

/**
 * A call made to count the input tokens of a request (`max_tokens: 1`, see `TokenCounter`): it is a call like any
 * other for budgets and audit, but its one token answer must never be cached, nor kept in a persistent memory.
 */
object TokenCounting {
  val Key: play.api.libs.typedmap.TypedKey[Boolean] = play.api.libs.typedmap.TypedKey[Boolean]("cloud-apim.ai-gateway.TokenCounting")
  def mark(attrs: TypedMap): Unit = attrs.put(Key -> true)
  def is(attrs: TypedMap): Boolean = attrs.get(Key).contains(true)
}

object ChatClientDecorators {

  val possibleDecorators: Seq[Function[(AiProvider, ChatClient, Env), ChatClient]] = Seq(
    ChatClientWithMockResponse.applyIfPossible, // first: innermost decorator, stands in for the real provider call
    ChatClientWithQuotaMemory.applyIfPossible, // next to the provider: a refusal for a quota is the one of its account
    ChatClientWithModelConstraints.applyIfPossible,
    ChatClientWithFirstTokenTimeout.applyIfPossible, // just under the fallback, which takes over when the first token is late
    ChatClientWithProviderFallback.applyIfPossible,
    ChatClientWithSemanticCache.applyIfPossible,
    ChatClientWithSimpleCache.applyIfPossible,
    ChatClientWithPersistentMemory.applyIfPossible, // around the caches: they see the whole conversation, and what they answer is remembered
    ChatClientWithGuardrailsValidation.applyIfPossible,
    ChatClientWithQuotaAwareModels.applyIfPossible,
    ChatClientWithCostsTracking.applyIfPossible,
    ChatClientWithEcoImpact.applyIfPossible,
    ChatClientWithAuditing.applyIfPossible,
    ChatClientWithMetrics.applyIfPossible, // live ai.* metrics, just outside auditing (sees final result + usage attrs)
    ChatClientWithContext.applyIfPossible,
    ChatClientWithStreamUsage.applyIfPossible,
    ChatClientWithRequestResponseLogging.applyIfPossible, // must be last: outermost decorator, first to be invoked
  )

  def apply(provider: AiProvider, client: ChatClient, env: Env): ChatClient = {
    possibleDecorators.foldLeft(client) {
      case (client, predicate) => predicate((provider, client, env))
    }
  }
}

/**
 * Base trait of every chat decorator. A decorator implements `invoke` / `invokeStream` (see
 * `KindBasedChatClient`) and therefore applies to chat/completions, completions AND responses at
 * once: no endpoint can silently escape the chain.
 */
trait DecoratorChatClient extends KindBasedChatClient {
  def chatClient: ChatClient
  override def computeModel(payload: JsValue): Option[String] = chatClient.computeModel(payload)
  override def isCohere: Boolean = chatClient.isCohere
  override def isOpenAi: Boolean = chatClient.isOpenAi
  override def isAnthropic: Boolean = chatClient.isAnthropic
  override def supportsStreaming: Boolean = chatClient.supportsStreaming
  override def supportsTools: Boolean = chatClient.supportsTools
  override def supportsCompletion: Boolean = chatClient.supportsCompletion
  override def supportsResponses: Boolean = chatClient.supportsResponses
  override def listModels(raw: Boolean, attrs: TypedMap)(using ec: ExecutionContext): Future[Either[JsValue, List[String]]] = chatClient.listModels(raw, attrs)
  override def countTokens(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Option[Either[JsValue, Long]]] = chatClient.countTokens(prompt, attrs, originalBody)
  override def invoke(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = chatClient.invoke(kind, prompt, attrs, originalBody)
  override def invokeStream(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = chatClient.invokeStream(kind, prompt, attrs, originalBody)
}

object EmbeddingModelClientDecorators {

  val possibleDecorators: Seq[Function[(EmbeddingModel, EmbeddingModelClient, Env), EmbeddingModelClient]] = Seq(
    EmbeddingModelClientWithModels.applyIfPossible,
    EmbeddingModelClientWithRequiredCosts.applyIfPossible,
    EmbeddingModelClientWithCostsTracking.applyIfPossible,
    EmbeddingModelClientWithAuditing.applyIfPossible,
    EmbeddingModelClientWithMetrics.applyIfPossible,
  )

  def apply(provider: EmbeddingModel, client: EmbeddingModelClient, env: Env): EmbeddingModelClient = {
    possibleDecorators.foldLeft(client) {
      case (client, predicate) => predicate((provider, client, env))
    }
  }
}

trait DecoratorEmbeddingModelClient extends EmbeddingModelClient {
  def embeddingModelClient: EmbeddingModelClient
  override def embed(opts: EmbeddingClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, EmbeddingResponse]] = {
    embeddingModelClient.embed(opts, rawBody, attrs)
  }
}

object AudioModelClientDecorators {
  val possibleDecorators: Seq[Function[(AudioModel, AudioModelClient, Env), AudioModelClient]] = Seq(
    AudioModelClientWithModels.applyIfPossible,
    AudioModelClientWithRequiredCosts.applyIfPossible,
    AudioModelClientWithCostsTracking.applyIfPossible,
    AudioModelClientWithAuditing.applyIfPossible,
    AudioModelClientWithMetrics.applyIfPossible,
  )

  def apply(provider: AudioModel, client: AudioModelClient, env: Env): AudioModelClient = {
    possibleDecorators.foldLeft(client) {
      case (client, predicate) => predicate((provider, client, env))
    }
  }
}

trait DecoratorAudioModelClient extends AudioModelClient {
  def audioModelClient: AudioModelClient
  override def supportsStt: Boolean = audioModelClient.supportsStt
  override def supportsTts: Boolean = audioModelClient.supportsTts
  override def supportsTranslation: Boolean = audioModelClient.supportsTranslation
  override def translate(options: AudioModelClientTranslationInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, AudioTranscriptionResponse]] = audioModelClient.translate(options, rawBody, attrs)
  override def speechToText(options: AudioModelClientSpeechToTextInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, AudioTranscriptionResponse]] = audioModelClient.speechToText(options, rawBody, attrs)
  override def textToSpeech(options: AudioModelClientTextToSpeechInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, (Source[ByteString, ?], String)]] = audioModelClient.textToSpeech(options, rawBody, attrs)
  override def listModels(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[AudioGenModel]]] = audioModelClient.listModels(raw)
  override def listVoices(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[AudioGenVoice]]] = audioModelClient.listVoices(raw)
}

object ImageModelClientDecorators {
  val possibleDecorators: Seq[Function[(ImageModel, ImageModelClient, Env), ImageModelClient]] = Seq(
    ImageModelClientWithModels.applyIfPossible,
    ImageModelClientWithRequiredCosts.applyIfPossible,
    ImageModelClientWithCostsTracking.applyIfPossible,
    ImageModelClientWithAuditing.applyIfPossible,
    ImageModelClientWithMetrics.applyIfPossible,
  )

  def apply(provider: ImageModel, client: ImageModelClient, env: Env): ImageModelClient = {
    possibleDecorators.foldLeft(client) {
      case (client, predicate) => predicate((provider, client, env))
    }
  }
}

trait DecoratorImageModelClient extends ImageModelClient {
  def imageModelClient: ImageModelClient
  override def supportsEdit: Boolean = imageModelClient.supportsEdit
  override def supportsGeneration: Boolean = imageModelClient.supportsGeneration
  override def generate(opts: ImageModelClientGenerationInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ImagesGenResponse]] = super.generate(opts, rawBody, attrs)
  override def edit(opts: ImageModelClientEditionInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ImagesGenResponse]] = super.edit(opts, rawBody, attrs)
}

trait DecoratorModerationModelClient extends ModerationModelClient {
  def moderationModelClient: ModerationModelClient
  override def moderate(opts: ModerationModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ModerationResponse]] = moderationModelClient.moderate(opts, rawBody, attrs)
}

object ModerationModelClientDecorators {
  val possibleDecorators: Seq[Function[(ModerationModel, ModerationModelClient, Env), ModerationModelClient]] = Seq(
    ModerationModelClientWithModels.applyIfPossible,
    ModerationModelClientWithRequiredCosts.applyIfPossible,
    ModerationModelClientWithCostsTracking.applyIfPossible,
    ModerationModelClientWithAuditing.applyIfPossible,
    ModerationModelClientWithMetrics.applyIfPossible,
  )

  def apply(provider: ModerationModel, client: ModerationModelClient, env: Env): ModerationModelClient = {
    possibleDecorators.foldLeft(client) {
      case (client, predicate) => predicate((provider, client, env))
    }
  }
}

trait DecoratorDecisionModelClient extends DecisionModelClient {
  def decisionModelClient: DecisionModelClient
  override def decide(opts: DecisionModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, DecisionResponse]] = decisionModelClient.decide(opts, rawBody, attrs)
}

object DecisionModelClientDecorators {
  val possibleDecorators: Seq[Function[(DecisionModel, DecisionModelClient, Env), DecisionModelClient]] = Seq(
    DecisionModelClientWithModels.applyIfPossible,
    DecisionModelClientWithRequiredCosts.applyIfPossible,
    DecisionModelClientWithCostsTracking.applyIfPossible,
    DecisionModelClientWithAuditing.applyIfPossible,
    DecisionModelClientWithMetrics.applyIfPossible,
    DecisionModelClientWithPinnedModel.applyIfPossible, // last: everything inside sees the model actually served
  )

  def apply(provider: DecisionModel, client: DecisionModelClient, env: Env, visited: Set[String] = Set.empty): DecisionModelClient = {
    val decorated = possibleDecorators.foldLeft(client) {
      case (client, predicate) => predicate((provider, client, env))
    }
    // outermost on purpose: the model that could not answer has audited its own failure by then, and the one
    // taking over runs its whole chain, so the call is priced and counted against budgets once, by who served it
    DecisionModelClientWithFallback.applyIfPossible(provider, decorated, visited)
  }
}

trait DecoratorVideoModelClient extends VideoModelClient {
  def videoModelClient: VideoModelClient
  override def supportsTextToVideo: Boolean = videoModelClient.supportsTextToVideo
  override def generate(opts: VideoModelClientTextToVideoInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, VideosGenResponse]] = videoModelClient.generate(opts, rawBody, attrs)
}

object VideosGenModelClientDecorators {
  val possibleDecorators: Seq[Function[(VideoModel, VideoModelClient, Env), VideoModelClient]] = Seq(
    VideoModelClientWithModels.applyIfPossible,
    VideoModelClientWithRequiredCosts.applyIfPossible,
    VideoModelClientWithCostsTracking.applyIfPossible,
    VideoModelClientWithAuditing.applyIfPossible,
    VideoModelClientWithMetrics.applyIfPossible,
  )

  def apply(provider: VideoModel, client: VideoModelClient, env: Env): VideoModelClient = {
    possibleDecorators.foldLeft(client) {
      case (client, predicate) => predicate((provider, client, env))
    }
  }
}

trait DecoratorOcrModelClient extends OcrModelClient {
  def ocrModelClient: OcrModelClient
  override def supportsOcr: Boolean = ocrModelClient.supportsOcr
  override def ocr(options: OcrModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, OcrModelClientResponse]] = ocrModelClient.ocr(options, rawBody, attrs)
  override def listModels(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[OcrGenModel]]] = ocrModelClient.listModels(raw)
}

object OcrModelClientDecorators {
  val possibleDecorators: Seq[Function[(OcrModel, OcrModelClient, Env), OcrModelClient]] = Seq(
    OcrModelClientWithModels.applyIfPossible,
    OcrModelClientWithRequiredCosts.applyIfPossible,
    OcrModelClientWithCostsTracking.applyIfPossible,
    OcrModelClientWithAuditing.applyIfPossible,
  )

  def apply(provider: OcrModel, client: OcrModelClient, env: Env): OcrModelClient = {
    possibleDecorators.foldLeft(client) {
      case (client, predicate) => predicate((provider, client, env))
    }
  }
}

