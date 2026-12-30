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

object ElasticsearchPersistentMemoryClient {
  lazy val logger = Logger("ElasticsearchPersistentMemoryClient")
}

class ElasticsearchPersistentMemoryClient(val config: JsObject, _memoryId: String) extends PersistentMemoryClient {

  private lazy val connection: JsObject = config.select("connection").asOpt[JsObject].getOrElse(Json.obj())
  private lazy val baseUrl: String = connection.select("url").asOptString.getOrElse("http://localhost:9200")
  private lazy val index: String = connection.select("index").asOptString.getOrElse("persistent-memories")
  private lazy val username: Option[String] = connection.select("username").asOptString
  private lazy val password: Option[String] = connection.select("password").asOptString
  private lazy val apiKey: Option[String] = connection.select("api_key").asOptString
  private lazy val timeout = connection.select("timeout").asOpt[Long].map(v => FiniteDuration(v, TimeUnit.MILLISECONDS)).getOrElse(30.seconds)

  private def headers: Seq[(String, String)] = {
    val base = Seq("Content-Type" -> "application/json", "Accept" -> "application/json")
    val auth = apiKey match {
      case Some(key) => Seq("Authorization" -> s"ApiKey $key")
      case None => (username, password) match {
        case (Some(u), Some(p)) =>
          val encoded = java.util.Base64.getEncoder.encodeToString(s"$u:$p".getBytes("UTF-8"))
          Seq("Authorization" -> s"Basic $encoded")
        case _ => Seq.empty
      }
    }
    base ++ auth
  }

  private def withDocument[T](sessionId: String)(f: String => Future[Either[JsValue, T]]): Future[Either[JsValue, T]] = {
    DocumentIds.segment(sessionId).fold(_.leftf, id => f(s"$baseUrl/$index/_doc/${_memoryId}_$id"))
  }

  override def updateMessages(sessionId: String, messages: Seq[PersistedChatMessage])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Unit]] = withDocument(sessionId) { url =>
    env.Ws
      .url(url)
      .withHttpHeaders(headers*)
      .withRequestTimeout(timeout)
      .put(Json.obj(
        "memory_id" -> _memoryId,
        "session_id" -> sessionId,
        "messages" -> JsArray(messages.map(_.raw))
      ))
      .map { resp =>
        if (resp.status == 200 || resp.status == 201) {
          Right(())
        } else {
          Left(Json.obj("error" -> s"Elasticsearch update error: ${resp.status}", "body" -> (resp.body: String)))
        }
      }
  }

  override def getMessages(sessionId: String)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Seq[PersistedChatMessage]]] = withDocument(sessionId) { url =>
    env.Ws
      .url(url)
      .withHttpHeaders(headers*)
      .withRequestTimeout(timeout)
      .get()
      .map { resp =>
        if (resp.status == 200) {
          val source = resp.json.select("_source").as[JsObject]
          val messages = source.select("messages").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
          Right(messages.map(PersistedChatMessage(_)))
        } else if (resp.status == 404) {
          Right(Seq.empty[PersistedChatMessage])
        } else {
          Left(Json.obj("error" -> s"Elasticsearch get error: ${resp.status}", "body" -> (resp.body: String)))
        }
      }
  }

  override def clearMemory(sessionId: String)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Unit]] = withDocument(sessionId) { url =>
    env.Ws
      .url(url)
      .withHttpHeaders(headers*)
      .withRequestTimeout(timeout)
      .delete()
      .map { resp =>
        if (resp.status == 200 || resp.status == 404) {
          Right(())
        } else {
          Left(Json.obj("error" -> s"Elasticsearch delete error: ${resp.status}", "body" -> (resp.body: String)))
        }
      }
  }
}
