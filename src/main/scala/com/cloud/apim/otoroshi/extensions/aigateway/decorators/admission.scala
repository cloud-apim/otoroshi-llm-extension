package com.cloud.apim.otoroshi.extensions.aigateway.decorators

import com.cloud.apim.otoroshi.extensions.aigateway.entities.*
import com.cloud.apim.otoroshi.extensions.aigateway.providers.ModelEntity
import otoroshi.env.Env
import otoroshi.models.Entity
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.LlmTokensRateLimits
import play.api.libs.json.{JsValue, Json}

import scala.concurrent.{ExecutionContext, Future}

/**
 * A call to a model: the entity it is made on, and the model that entity calls, its own one when the request names
 * none. The expression language reads them in the context of the call: `${ctx.ai.provider.id}`,
 * `${ctx.ai.provider.name}`, `${ctx.ai.provider.kind}`, `${ctx.ai.model}` and `${ctx.ai.model.type}`.
 */
final case class ModelCall(provider: Entity, model: String) {

  def modelType: String = ModelCall.typeOf(provider)

  def context: Map[String, String] = ModelCall.contextOf(provider.some, model.some)

  // a call handed over to another provider ends up with the context of the one that served it
  def publish(attrs: TypedMap): Unit =
    attrs.update(otoroshi.plugins.Keys.ElCtxKey)(current => current.getOrElse(Map.empty[String, String]) ++ context)
}

object ModelCall {

  def of(provider: Entity, requested: Option[String], default: => Option[String]): ModelCall =
    ModelCall(provider, requested.filter(_.nonEmpty).orElse(default.filter(_.nonEmpty)).getOrElse("--"))

  // the types of the catalog of providers
  def typeOf(entity: Entity): String = entity match {
    case _: EmbeddingModel  => AiProvidersCatalog.Embedding
    case _: ModerationModel => AiProvidersCatalog.Moderation
    case _: ImageModel      => AiProvidersCatalog.Image
    case _: AudioModel      => AiProvidersCatalog.Audio
    case _: VideoModel      => AiProvidersCatalog.Video
    case _: OcrModel        => AiProvidersCatalog.Ocr
    case _: DecisionModel   => AiProvidersCatalog.Decision
    case _                  => AiProvidersCatalog.Text
  }

  // the kind of server it calls: `openai`, `anthropic`, `mistral`...
  private def kindOf(entity: Entity): Option[String] = entity match {
    case e: ModelEntity => e.provider.toLowerCase.some
    case _              => None
  }

  def contextOf(provider: Option[Entity], model: Option[String]): Map[String, String] =
    provider.map { p =>
      Map("ai.provider.id" -> p.theId, "ai.provider.name" -> p.theName, "ai.model.type" -> typeOf(p)) ++ kindOf(p).map(kind => "ai.provider.kind" -> kind)
    }.getOrElse(Map.empty[String, String]) ++
      model.map(m => Map("ai.model" -> m)).getOrElse(Map.empty[String, String])
}

/** What a call goes through before its model is reached, whatever the type of model: the rate limits, then the budgets */
object ModelCallAdmission {

  /** `countable` is false for the calls whose answer never tells what they consumed */
  def admit[T](attrs: TypedMap, call: ModelCall, countable: Boolean = true)(run: => Future[Either[JsValue, T]])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, T]] = {
    def withinBudgets(): Future[Either[JsValue, T]] = AiBudgetsDataStore.handleWithinBudget(attrs)(
      errStr => Json.obj("error" -> errStr, "budget_exceeded" -> true).leftf,
      run
    )
    call.publish(attrs)
    if (LlmTokensRateLimits.concern(attrs, call)) {
      LlmTokensRateLimits.refusalOf(attrs, call, countable).flatMap {
        case Some(err) => err.leftf
        case None      => withinBudgets()
      }
    } else {
      withinBudgets()
    }
  }
}
