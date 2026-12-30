package com.cloud.apim.otoroshi.extensions.aigateway.a2a

import otoroshi.env.Env
import otoroshi.models.Target
import otoroshi.utils.RegexPool
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.{JsValue, Json}
import play.api.libs.ws.WSBodyWritables.given

import java.net.{InetAddress, URI}
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future, blocking}
import scala.util.Try

// The addresses of the internet, as opposed to the ones of a machine or of a network
object PublicAddresses {

  // the ranges java has no method for: networks of an operator, of a protocol, of a test, not given yet
  private val others = Seq(
    "0.0.0.0" -> 8, "100.64.0.0" -> 10, "192.0.0.0" -> 24, "198.18.0.0" -> 15, "240.0.0.0" -> 4,
    "::" -> 96, "64:ff9b:1::" -> 48, "2001::" -> 23, "2002::" -> 16, "fc00::" -> 7,
  ).map { case (address, bits) => (InetAddress.getByName(address).getAddress, bits) }

  // an IPv4 address, reached from an IPv6 network
  private val nat64 = InetAddress.getByName("64:ff9b::").getAddress

  private def in(address: Array[Byte], range: Array[Byte], bits: Int): Boolean =
    address.length == range.length && (0 until bits).forall { i =>
      val mask = 0x80 >> (i % 8)
      (address(i / 8) & mask) == (range(i / 8) & mask)
    }

  def isPublic(address: InetAddress): Boolean = {
    val bytes = address.getAddress
    if (in(bytes, nat64, 96)) isPublic(InetAddress.getByAddress(bytes.drop(12)))
    else !(address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress) &&
      !others.exists { case (range, bits) => in(bytes, range, bits) }
  }
}

/**
 * The result of a task, sent to the url its client gave. The url is https, on a public address: the call is made to
 * the address that was checked, and no redirect is followed. The hosts the server names (`push_allowed_hosts`, `*`
 * accepted in them) can be in http and on any address.
 */
object A2APush {

  // `address`: where to connect, wherever the name of the host leads now
  case class Destination(uri: URI, address: Option[InetAddress])

  private def read(url: String, allowedHosts: Seq[String]): Either[String, (URI, Boolean)] = {
    Try(new URI(url.trim)).toOption.filter(uri => uri.getHost != null && Set("http", "https").contains(Option(uri.getScheme).getOrElse("").toLowerCase)) match {
      case None => Left("the url of a push notification has to be an http url")
      case Some(uri) if allowedHosts.exists(h => RegexPool(h.trim.toLowerCase).matches(uri.getHost.toLowerCase)) => Right((uri, true))
      case Some(uri) if !uri.getScheme.equalsIgnoreCase("https") => Left("the url of a push notification has to be in https")
      case Some(uri) => Right((uri, false))
    }
  }

  // what the url alone tells
  def refusalOf(url: String, allowedHosts: Seq[String]): Option[String] = read(url, allowedHosts).left.toOption

  private def resolved(host: String): Seq[InetAddress] = Try(InetAddress.getAllByName(host).toSeq).getOrElse(Seq.empty)

  def destinationOf(url: String, allowedHosts: Seq[String], resolve: String => Seq[InetAddress] = resolved)(using ec: ExecutionContext): Future[Either[String, Destination]] = {
    read(url, allowedHosts) match {
      case Left(reason) => Left(reason).vfuture
      case Right((uri, true)) => Right(Destination(uri, None)).vfuture
      case Right((uri, false)) => Future(blocking(resolve(uri.getHost))).map { addresses =>
        if (addresses.isEmpty) Left(s"the host '${uri.getHost}' of a push notification has no address")
        else if (!addresses.forall(PublicAddresses.isPublic)) Left(s"the host '${uri.getHost}' of a push notification is not on a public address")
        else Right(Destination(uri, addresses.headOption))
      }
    }
  }

  def send(destination: Destination, headers: Seq[(String, String)], payload: JsValue, timeout: FiniteDuration)(using env: Env, ec: ExecutionContext): Future[Int] = {
    val uri = destination.uri
    val request = destination.address match {
      case None => env.Ws.url(uri.toString)
      case Some(address) =>
        val port = if (uri.getPort > 0) uri.getPort else if (uri.getScheme.equalsIgnoreCase("https")) 443 else 80
        env.Ws.akkaUrlWithTarget(uri.toString, Target(host = uri.getHost, scheme = uri.getScheme.toLowerCase, ipAddress = address.getHostAddress.some, port = port.some))
    }
    request.withFollowRedirects(false).withMethod("POST").withHttpHeaders(headers*).withRequestTimeout(timeout).withBody(Json.stringify(payload)).execute().map(_.status)
  }

  // fire-and-forget push notification webhook (Phase 4). Payload is a StreamResponse object ({ "task": … }).
  def push(config: A2APushConfig, payload: JsValue, allowedHosts: Seq[String], timeout: FiniteDuration = 10.seconds)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    val authHeader = config.authentication.flatMap(_.header).toSeq
    val tokenHeader = config.token.map(t => "X-A2A-Notification-Token" -> t).toSeq
    val hdrs = Seq("Content-Type" -> A2A.mediaType) ++ authHeader ++ tokenHeader
    destinationOf(config.url, allowedHosts).flatMap {
      case Left(reason) => AiExtension.logger.warn(s"the push notification of the task '${config.taskId}' is not sent: $reason").vfuture
      case Right(destination) => send(destination, hdrs, payload, timeout).map(_ => ())
    }.recover { case _ => () }
  }
}
