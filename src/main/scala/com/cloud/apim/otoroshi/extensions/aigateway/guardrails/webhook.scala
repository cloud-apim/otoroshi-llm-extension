package com.cloud.apim.otoroshi.extensions.aigateway.guardrails

import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{Guardrail, GuardrailResult}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, HttpValidationSettings}
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatClient, ChatMessage, ChatMessageContentFlavor, InputChatMessage, OutputChatMessage}
import com.github.blemale.scaffeine.Scaffeine
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.{JsArray, JsObject, Json}

import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ExecutionContext, Future}
import play.api.libs.ws.WSBodyWritables.given

object WebhookGuardrail {
  val cache = Scaffeine()
    .expireAfter[String, (FiniteDuration, Boolean)](
      create = (_, value) => value._1,
      update = (_, _, currentDuration) => currentDuration,
      read = (_, _, currentDuration) => currentDuration
    )
    .maximumSize(5000)
    .build[String, (FiniteDuration, Boolean)]()
}

class WebhookGuardrail extends Guardrail {

  override def isBefore: Boolean = true

  override def isAfter: Boolean = false

  override def manyMessages: Boolean = true

  override def pass(messages: Seq[ChatMessage], config: JsObject, provider: Option[AiProvider], chatClient: Option[ChatClient], attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[GuardrailResult] = {
    val httpValidation = HttpValidationSettings.format.reads(config).getOrElse(HttpValidationSettings())
    def verdict(passed: Boolean): GuardrailResult = if (passed) GuardrailResult.GuardrailPass else GuardrailResult.GuardrailDenied("request content did not pass http validation")
    httpValidation.url match {
      case None => GuardrailResult.GuardrailPass.vfuture
      case Some(url) => {
        val body = JsArray(messages.map {
          case i: InputChatMessage => i.json(ChatMessageContentFlavor.Common)
          case o: OutputChatMessage => o.json
        })
        // a verdict is the one of a webhook, on what was sent to it
        val key = Json.stringify(Json.obj("provider" -> provider.map(_.id), "url" -> url, "headers" -> JsArray(httpValidation.headers.toSeq.sorted.map { case (k, v) => Json.arr(k, v) }), "messages" -> body)).sha512
        WebhookGuardrail.cache.getIfPresent(key) match {
          case Some((_, passed)) => verdict(passed).vfuture
          case None => {
            env.Ws
              .url(url)
              .withHttpHeaders(httpValidation.headers.toSeq*)
              .post(body).map { resp =>
                val passed = resp.status == 200 && resp.json.select("result").asOpt[Boolean].getOrElse(false)
                // no ttl, no cache
                if (httpValidation.ttl.toMillis > 0) WebhookGuardrail.cache.put(key, (httpValidation.ttl, passed))
                verdict(passed)
              }
          }
        }
      }
    }
  }
}
