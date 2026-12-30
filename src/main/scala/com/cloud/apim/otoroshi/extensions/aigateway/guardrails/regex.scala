package com.cloud.apim.otoroshi.extensions.aigateway.guardrails

import com.cloud.apim.otoroshi.extensions.aigateway.{ChatClient, ChatMessage, ChatMessageContent, InputChatMessage, OutputChatMessage}
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{Guardrail, GuardrailResult}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import otoroshi.env.Env
import otoroshi.utils.syntax.implicits.*
import otoroshi.utils.TypedMap
import play.api.libs.json.JsObject

import scala.concurrent.{ExecutionContext, Future}

class RegexGuardrail extends Guardrail {

  override def isBefore: Boolean = true

  override def isAfter: Boolean = true

  override def manyMessages: Boolean = false

  override def pass(messages: Seq[ChatMessage], config: JsObject, provider: Option[AiProvider], chatClient: Option[ChatClient], attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[GuardrailResult] = {
    val allow = config.select("allow").asOpt[Seq[String]].getOrElse(Seq.empty)
    val deny = config.select("deny").asOpt[Seq[String]].getOrElse(Seq.empty)

    messages.head match {
      case i: InputChatMessage => {
        val texts = i.contentParts.collect { case ChatMessageContent.TextContent(text) => text }
        if (TextPatterns.accepts(texts, allow, deny)) {
          GuardrailResult.GuardrailPass.vfuture
        } else {
          GuardrailResult.GuardrailDenied("message does not match regex").vfuture
        }
      }
      case OutputChatMessage(_, content, _, _) => {
        if (TextPatterns.accepts(Seq(content), allow, deny)) {
          GuardrailResult.GuardrailPass.vfuture
        } else {
          GuardrailResult.GuardrailDenied("message does not match regex").vfuture
        }
      }
    }
  }
}
