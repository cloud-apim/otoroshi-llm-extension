package com.cloud.apim.otoroshi.extensions.aigateway.decorators

import com.cloud.apim.otoroshi.extensions.aigateway.*
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import com.cloud.apim.otoroshi.extensions.aigateway.providers.{QuotaMemory, TargetsChatClient}
import org.apache.pekko.stream.scaladsl.Source
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import play.api.libs.json.JsValue

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Success

object ChatClientWithQuotaMemory {
  def applyIfPossible(tuple: (AiProvider, ChatClient, Env)): ChatClient =
    if (tuple._1.quotaMemory.exists(_.enabled)) new ChatClientWithQuotaMemory(tuple._1, tuple._2) else tuple._2
}

/**
 * Tells the memory of the quotas what the provider answers. It stands next to the provider, under the caches and the
 * fallback: what it sees is an answer of the provider. It refuses nothing itself: who asks for this provider alone gets
 * its answer, and an account that serves again earlier than it said is found out.
 */
class ChatClientWithQuotaMemory(provider: AiProvider, val chatClient: ChatClient) extends DecoratorChatClient {

  private def observed[T](originalBody: JsValue)(call: => Future[Either[JsValue, T]])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, T]] = {
    val startedAt = System.currentTimeMillis()
    lazy val model = chatClient.computeModel(originalBody)
    call.andThen {
      case Success(Left(err)) if !TargetsChatClient.isNoTargetAvailable(err) => QuotaMemory.refused(provider, model, err, startedAt)
      case Success(Right(_)) => QuotaMemory.served(provider, model, startedAt)
    }
  }

  override def invoke(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] =
    observed(originalBody)(chatClient.invoke(kind, prompt, attrs, originalBody))

  override def invokeStream(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] =
    observed(originalBody)(chatClient.invokeStream(kind, prompt, attrs, originalBody))
}
