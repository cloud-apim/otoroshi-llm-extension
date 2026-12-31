package com.cloud.apim.otoroshi.extensions.aigateway.decorators

import org.apache.pekko.stream.scaladsl.{Sink, Source}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import com.cloud.apim.otoroshi.extensions.aigateway.*
import otoroshi.el.GlobalExpressionLanguage
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.{JsObject, JsValue, Json}

import scala.concurrent.{ExecutionContext, Future}

object ChatClientWithPersistentMemory {
  def applyIfPossible(tuple: (AiProvider, ChatClient, Env)): ChatClient = {
    if (tuple._1.memory.isDefined) {
      new ChatClientWithPersistentMemory(tuple._1, tuple._2)
    } else {
      tuple._2
    }
  }
}

/**
 * What the caller gets of an answer the guardrails judged, and what is remembered in its place when it is not as it came
 * from the provider: the message the caller got instead of a refused one, nothing when it got an error, the texts a
 * guardrail rewrote. The values a guardrail put back in an answer are not remembered.
 */
case class JudgedAnswer[T](sent: Either[JsValue, T], instead: Option[Seq[ChatMessage]] = None)

class ChatClientWithPersistentMemory(originalProvider: AiProvider, val chatClient: ChatClient) extends DecoratorChatClient {

  // resolves the memory client and the session id, then hands them to `f`
  private def withMemory[T](attrs: TypedMap)(f: (PersistentMemoryClient, String) => Future[Either[JsValue, T]])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, T]] = {
    val ref = originalProvider.memory.get
    env.adminExtensions.extension[AiExtension].get.states.persistentMemory(ref) match {
      case None => Json.obj("error" -> "memory provider not found").leftf
      case Some(memory) => {
        val opts = memory.config.select("options").asOpt[JsObject].getOrElse(Json.obj())
        val sessionIdValue = opts.select("session_id").asOpt[String].getOrElse("${consumer.id || apikey.id || user.email || token.sub || req.ip :: default}")
        val sessionId: String = GlobalExpressionLanguage.apply(
          value = sessionIdValue,
          req = attrs.get(otoroshi.plugins.Keys.RequestKey),
          service = attrs.get(otoroshi.next.plugins.Keys.RouteKey).map(_.legacy),
          route = attrs.get(otoroshi.next.plugins.Keys.RouteKey),
          apiKey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey),
          user = attrs.get(otoroshi.plugins.Keys.UserKey),
          context = attrs.get(otoroshi.plugins.Keys.ElCtxKey).getOrElse(Map.empty),
          attrs = attrs,
          env = env,
        )
        memory.getPersistentMemoryClient() match {
          case None => Json.obj("error" -> "memory provider client not found").leftf
          case Some(memClient) => f(memClient, sessionId)
        }
      }
    }
  }

  // the messages of the memory are part of what the provider reads: they count. Nothing is written
  override def countTokens(originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Option[Either[JsValue, Long]]] = {
    withMemory[Option[Either[JsValue, Long]]](attrs) { (memClient, sessionId) =>
      memClient.getMessages(sessionId).flatMap {
        case Left(error) => Right(Some(Left(error))).vfuture
        case Right(memoryMessages) =>
          val memoryMessagesForClient = memoryMessages.map(m => InputChatMessage.fromJson(m.raw))
          chatClient.countTokens(originalPrompt.copy(messages = memoryMessagesForClient ++ originalPrompt.messages), attrs, originalBody).map(Right(_))
      }
    }.map {
      case Left(error) => Some(Left(error))
      case Right(count) => count
    }
  }

  // the messages of a call to remember: what the guardrails around the memory left of them
  private def remembered(prompt: ChatPrompt): Seq[PersistedChatMessage] = prompt.messages.map(m => PersistedChatMessage(m.persisted))

  private def remembered(messages: Seq[ChatMessage]): Seq[PersistedChatMessage] = messages.collect {
    case m: OutputChatMessage => PersistedChatMessage.from(m.json.asObject)
    case m: InputChatMessage => PersistedChatMessage(m.persisted)
  }

  override def invoke(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] =
    invokeJudged(kind, originalPrompt, attrs, originalBody)(response => JudgedAnswer(response.right).vfuture)

  // the answer is remembered once `judge` told what the caller gets of it
  def invokeJudged(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(judge: ChatResponse => Future[JudgedAnswer[ChatResponse]])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    // a call counting the tokens of a request reads the memory, and leaves it as it is
    if (TokenCounting.is(attrs)) return withMemory[ChatResponse](attrs) { (memClient, sessionId) =>
      memClient.getMessages(sessionId).flatMap {
        case Left(error) => error.leftf
        case Right(memoryMessages) =>
          val memoryMessagesForClient = memoryMessages.map(m => InputChatMessage.fromJson(m.raw))
          chatClient.invoke(kind, originalPrompt.copy(messages = memoryMessagesForClient ++ originalPrompt.messages), attrs, originalBody).flatMap {
            case Left(error) => error.leftf
            case Right(response) => judge(response).map(_.sent)
          }
      }
    }
    withMemory[ChatResponse](attrs) { (memClient, sessionId) =>
      memClient.getMessages(sessionId).flatMap {
        case Left(error) => error.leftf
        case Right(memoryMessages) => {
          val memoryMessagesForClient = memoryMessages.map(m => InputChatMessage.fromJson(m.raw))
          val addedMessagesForMemory = remembered(originalPrompt)
          chatClient.invoke(kind, originalPrompt.copy(messages = memoryMessagesForClient ++ originalPrompt.messages), attrs, originalBody).flatMap {
            case Left(error) => {
              memClient.addMessages(sessionId, addedMessagesForMemory)
              error.leftf
            }
            case Right(response) => judge(response).map { judged =>
              // the answer as the gateway reads it back: its text, its tool calls and its reasoning, whatever the
              // shape the provider answered in
              memClient.addMessages(sessionId, addedMessagesForMemory ++ remembered(judged.instead.getOrElse(response.generations.map(_.message))))
              judged.sent
            }
          }
        }
      }
    }
  }

  override def invokeStream(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    withMemory[Source[ChatResponseChunk, ?]](attrs) { (memClient, sessionId) =>
      memClient.getMessages(sessionId).flatMap {
        case Left(error) => error.leftf
        case Right(memoryMessages) => {
          val memoryMessagesForClient = memoryMessages.map(m => InputChatMessage.fromJson(m.raw))
          val addedMessagesForMemory = remembered(originalPrompt)
          chatClient.invokeStream(kind, originalPrompt.copy(messages = memoryMessagesForClient ++ originalPrompt.messages), attrs, originalBody).map {
            case Left(error) => {
              memClient.addMessages(sessionId, addedMessagesForMemory)
              error.left
            }
            case Right(source) => {
              // the answer is only known once the stream completes: aggregate the deltas (text, tool calls,
              // reasoning) and persist the resulting assistant message
              val answer = new ResponsesStreamAccumulator()
              source
                .map { chunk =>
                  answer.accumulate(chunk)
                  chunk
                }
                .alsoTo(Sink.onComplete { _ =>
                  memClient.addMessages(sessionId, addedMessagesForMemory :+ PersistedChatMessage.from(answer.chatMessage))
                }).right
            }
          }
        }
      }
    }
  }

  // the same for an answer that is judged once it is whole: `judge` reads the source until its end
  def invokeStreamJudged(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(judge: Source[ChatResponseChunk, ?] => Future[JudgedAnswer[Source[ChatResponseChunk, ?]]])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    withMemory[Source[ChatResponseChunk, ?]](attrs) { (memClient, sessionId) =>
      memClient.getMessages(sessionId).flatMap {
        case Left(error) => error.leftf
        case Right(memoryMessages) =>
          val memoryMessagesForClient = memoryMessages.map(m => InputChatMessage.fromJson(m.raw))
          val addedMessagesForMemory = remembered(originalPrompt)
          chatClient.invokeStream(kind, originalPrompt.copy(messages = memoryMessagesForClient ++ originalPrompt.messages), attrs, originalBody).flatMap {
            case Left(error) =>
              memClient.addMessages(sessionId, addedMessagesForMemory)
              error.leftf
            case Right(source) =>
              val answer = new ResponsesStreamAccumulator()
              judge(source.map { chunk =>
                answer.accumulate(chunk)
                chunk
              }).map { judged =>
                memClient.addMessages(sessionId, addedMessagesForMemory ++ judged.instead.map(remembered(_)).getOrElse(Seq(PersistedChatMessage.from(answer.chatMessage))))
                judged.sent
              }
          }
      }
    }
  }
}
