package com.cloud.apim.otoroshi.extensions.aigateway.a2a

import com.cloud.apim.otoroshi.extensions.aigateway.PublicUrls
import otoroshi.env.Env
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.{JsValue, Json}
import play.api.libs.ws.WSBodyWritables.given

import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}

/**
 * The result of a task, sent to the url its client gave: a public https url, or one of the hosts the server names
 * (`push_allowed_hosts`). No redirect is followed.
 */
object A2APush {

  // what the url alone tells
  def refusalOf(url: String, allowedHosts: Seq[String]): Option[String] =
    PublicUrls.refusalOf(url, allowedHosts, httpsOnly = true).map(reason => s"push notification: $reason")

  def send(destination: PublicUrls.Destination, headers: Seq[(String, String)], payload: JsValue, timeout: FiniteDuration)(using env: Env, ec: ExecutionContext): Future[Int] =
    destination.request.withMethod("POST").withHttpHeaders(headers*).withRequestTimeout(timeout).withBody(Json.stringify(payload)).execute().map(_.status)

  // fire-and-forget push notification webhook (Phase 4). Payload is a StreamResponse object ({ "task": … }).
  def push(config: A2APushConfig, payload: JsValue, allowedHosts: Seq[String], timeout: FiniteDuration = 10.seconds)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    val authHeader = config.authentication.flatMap(_.header).toSeq
    val tokenHeader = config.token.map(t => "X-A2A-Notification-Token" -> t).toSeq
    val hdrs = Seq("Content-Type" -> A2A.mediaType) ++ authHeader ++ tokenHeader
    PublicUrls.destinationOf(config.url, allowedHosts, httpsOnly = true).flatMap {
      case Left(reason) => AiExtension.logger.warn(s"the push notification of the task '${config.taskId}' is not sent: $reason").vfuture
      case Right(destination) => send(destination, hdrs, payload, timeout).map(_ => ())
    }.recover { case _ => () }
  }
}
