package com.cloud.apim.otoroshi.extensions.aigateway.providers

import com.cloud.apim.otoroshi.extensions.aigateway.{DecisionErrors, DecisionModelClient, DecisionModelClientInputOptions, DecisionResponse, EmbeddingClientInputOptions, EmbeddingModelClient, EmbeddingResponse}
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import play.api.libs.json.{JsObject, JsValue}

import scala.concurrent.{ExecutionContext, Future}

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
