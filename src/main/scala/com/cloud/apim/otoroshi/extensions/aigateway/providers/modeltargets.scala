package com.cloud.apim.otoroshi.extensions.aigateway.providers

import com.cloud.apim.otoroshi.extensions.aigateway.*
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.{JsObject, JsValue, Json}

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Success

// The raw clients of the models with targets, other than text (`TargetsChatClient`): each one only wraps the calls of
// its type in the targets pool of the model. Every decorator of the model wraps them: they see one model.

class TargetsEmbeddingModelClient(val pool: TargetsPool[EmbeddingModelClient]) extends EmbeddingModelClient {

  override def embed(opts: EmbeddingClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, EmbeddingResponse]] = {
    pool.call(attrs)(_.embed(opts, rawBody, attrs))
  }
}

object TargetsDecisionModelClient {

  // the rule of the fallback of a decision model: a technical failure, which another copy of the server may not have.
  // A request a server refused would be refused by every copy. No target left is a 503 in the errors of decisions,
  // which the fallback of the model takes over
  val failures: TargetFailures = new TargetFailures {
    def moveOn(err: JsValue): Boolean = DecisionErrors.retryable(err)
    def noTargetAvailable(model: ModelEntity): JsValue = {
      DecisionErrors.gateway(503, "no_target_available", s"no target of ${model.modelEntityType.label} '${model.name}' is available")
    }
  }
}

class TargetsDecisionModelClient(val pool: TargetsPool[DecisionModelClient]) extends DecisionModelClient {

  override def decide(opts: DecisionModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, DecisionResponse]] = {
    pool.call(attrs)(_.decide(opts, rawBody, attrs))
  }
}

class TargetsModerationModelClient(val pool: TargetsPool[ModerationModelClient]) extends ModerationModelClient {

  override def moderate(opts: ModerationModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ModerationResponse]] = {
    pool.call(attrs)(_.moderate(opts, rawBody, attrs))
  }
}

class TargetsImageModelClient(val pool: TargetsPool[ImageModelClient]) extends ImageModelClient {

  // what does not call the server is the same for every target
  override def supportsGeneration: Boolean = pool.first.exists(_.supportsGeneration)
  override def supportsEdit: Boolean = pool.first.exists(_.supportsEdit)

  override def generate(opts: ImageModelClientGenerationInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ImagesGenResponse]] = {
    pool.call(attrs)(_.generate(opts, rawBody, attrs))
  }

  override def edit(opts: ImageModelClientEditionInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ImagesGenResponse]] = {
    pool.call(attrs)(_.edit(opts, rawBody, attrs))
  }
}

class TargetsAudioModelClient(val pool: TargetsPool[AudioModelClient]) extends AudioModelClient {

  override def supportsTts: Boolean = pool.first.exists(_.supportsTts)
  override def supportsStt: Boolean = pool.first.exists(_.supportsStt)
  override def supportsTranslation: Boolean = pool.first.exists(_.supportsTranslation)

  override def translate(options: AudioModelClientTranslationInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, AudioTranscriptionResponse]] = {
    pool.call(attrs)(_.translate(options, rawBody, attrs))
  }

  override def speechToText(options: AudioModelClientSpeechToTextInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, AudioTranscriptionResponse]] = {
    pool.call(attrs)(_.speechToText(options, rawBody, attrs))
  }

  // the speech is streamed: its target is busy until the stream ends, whoever ends it. A target is only taken over
  // before anything was sent, when its future failed
  override def textToSpeech(options: AudioModelClientTextToSpeechInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, (Source[ByteString, ?], String)]] = {
    pool.attempt[(Source[ByteString, ?], String)](attrs) { (target, client) =>
      client.textToSpeech(options, rawBody, attrs).transform {
        case Success(Right((source, contentType))) => Success(Right((source.watchTermination() { (mat, done) =>
          done.onComplete(_ => TargetSelection.ended(pool.model, target))
          mat
        }, contentType)))
        case other =>
          TargetSelection.ended(pool.model, target)
          other
      }
    }
  }

  override def listModels(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[AudioGenModel]]] = {
    pool.usableClient(System.currentTimeMillis()) match {
      case None => Left(Json.obj("error" -> "no target client")).vfuture
      case Some(client) => client.listModels(raw)
    }
  }

  override def listVoices(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[AudioGenVoice]]] = {
    pool.usableClient(System.currentTimeMillis()) match {
      case None => Left(Json.obj("error" -> "no target client")).vfuture
      case Some(client) => client.listVoices(raw)
    }
  }
}

class TargetsVideoModelClient(val pool: TargetsPool[VideoModelClient]) extends VideoModelClient {

  override def supportsTextToVideo: Boolean = pool.first.exists(_.supportsTextToVideo)

  override def generate(opts: VideoModelClientTextToVideoInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, VideosGenResponse]] = {
    pool.call(attrs)(_.generate(opts, rawBody, attrs))
  }
}

class TargetsOcrModelClient(val pool: TargetsPool[OcrModelClient]) extends OcrModelClient {

  override def supportsOcr: Boolean = pool.first.exists(_.supportsOcr)

  override def ocr(options: OcrModelClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, OcrModelClientResponse]] = {
    pool.call(attrs)(_.ocr(options, rawBody, attrs))
  }

  override def listModels(raw: Boolean)(using ec: ExecutionContext): Future[Either[JsValue, List[OcrGenModel]]] = {
    pool.usableClient(System.currentTimeMillis()) match {
      case None => Left(Json.obj("error" -> "no target client")).vfuture
      case Some(client) => client.listModels(raw)
    }
  }
}
