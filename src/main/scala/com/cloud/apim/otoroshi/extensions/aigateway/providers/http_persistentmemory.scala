package com.cloud.apim.otoroshi.extensions.aigateway.providers

import com.cloud.apim.otoroshi.extensions.aigateway.*
import otoroshi.env.Env
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*

import java.util.concurrent.TimeUnit
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.concurrent.{ExecutionContext, Future}
import play.api.libs.ws.WSBodyWritables.given

// Generic HTTP backend for persistent memory
// The remote API is expected to support:
//   GET    {baseUrl}/{memoryId}/{sessionId}  -> { "messages": [...] }
//   PUT    {baseUrl}/{memoryId}/{sessionId}  <- { "messages": [...] }
//   DELETE {baseUrl}/{memoryId}/{sessionId}
object HttpPersistentMemoryClient {
  lazy val logger = Logger("HttpPersistentMemoryClient")
}

class HttpPersistentMemoryClient(val config: JsObject, _memoryId: String) extends PersistentMemoryClient {

  private lazy val connection: JsObject = config.select("connection").asOpt[JsObject].getOrElse(Json.obj())
  private lazy val baseUrl: String = connection.select("url").asString
  private lazy val extraHeaders: Map[String, String] = connection.select("headers").asOpt[Map[String, String]].getOrElse(Map.empty)
  private lazy val apiKey: Option[String] = connection.select("api_key").asOptString
  private lazy val timeout = connection.select("timeout").asOpt[Long].map(v => FiniteDuration(v, TimeUnit.MILLISECONDS)).getOrElse(30.seconds)

  private def headers: Seq[(String, String)] = {
    val base = Seq("Content-Type" -> "application/json", "Accept" -> "application/json")
    val auth = apiKey match {
      case Some(key) => Seq("Authorization" -> s"Bearer $key")
      case None => Seq.empty
    }
    base ++ auth ++ extraHeaders.toSeq
  }

  private def withSession[T](sessionId: String)(f: String => Future[Either[JsValue, T]]): Future[Either[JsValue, T]] = {
    DocumentIds.segment(sessionId).fold(_.leftf, id => f(s"$baseUrl/${_memoryId}/$id"))
  }

  override def updateMessages(sessionId: String, messages: Seq[PersistedChatMessage])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Unit]] = withSession(sessionId) { url =>
    env.Ws
      .url(url)
      .withHttpHeaders(headers*)
      .withRequestTimeout(timeout)
      .put(Json.obj(
        "messages" -> JsArray(messages.map(_.raw))
      ))
      .map { resp =>
        if (resp.status >= 200 && resp.status < 300) {
          Right(())
        } else {
          Left(Json.obj("error" -> s"HTTP memory update error: ${resp.status}", "body" -> (resp.body: String)))
        }
      }
  }

  override def getMessages(sessionId: String)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Seq[PersistedChatMessage]]] = withSession(sessionId) { url =>
    env.Ws
      .url(url)
      .withHttpHeaders(headers*)
      .withRequestTimeout(timeout)
      .get()
      .map { resp =>
        if (resp.status == 200) {
          val messages = resp.json.select("messages").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
          Right(messages.map(PersistedChatMessage(_)))
        } else if (resp.status == 404) {
          Right(Seq.empty[PersistedChatMessage])
        } else {
          Left(Json.obj("error" -> s"HTTP memory get error: ${resp.status}", "body" -> (resp.body: String)))
        }
      }
  }

  override def clearMemory(sessionId: String)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Unit]] = withSession(sessionId) { url =>
    env.Ws
      .url(url)
      .withHttpHeaders(headers*)
      .withRequestTimeout(timeout)
      .delete()
      .map { resp =>
        if (resp.status >= 200 && resp.status < 300 || resp.status == 404) {
          Right(())
        } else {
          Left(Json.obj("error" -> s"HTTP memory delete error: ${resp.status}", "body" -> (resp.body: String)))
        }
      }
  }
}
