package com.cloud.apim.otoroshi.extensions.aigateway

import otoroshi.env.Env
import otoroshi.models.Target
import otoroshi.utils.RegexPool
import otoroshi.utils.syntax.implicits.*
import play.api.libs.ws.WSRequest

import java.net.{InetAddress, URI}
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
 * The urls chosen by a client or by a model. They lead to a public address, and the call is made to the address that was
 * checked. The hosts allowed by the one who configures the gateway (`*` accepted in them) can be in http and on any address.
 */
object PublicUrls {

  // `address`: where to connect, wherever the name of the host leads now
  case class Destination(uri: URI, address: Option[InetAddress]) {
    // follows no redirect: where it leads has to be checked as well
    def request(using env: Env): WSRequest = {
      val url = uri.toASCIIString
      (address match {
        case None => env.Ws.url(url)
        case Some(address) =>
          val port = if (uri.getPort > 0) uri.getPort else if (uri.getScheme.equalsIgnoreCase("https")) 443 else 80
          env.Ws.akkaUrlWithTarget(url, Target(host = uri.getHost, scheme = uri.getScheme.toLowerCase, ipAddress = address.getHostAddress.some, port = port.some))
      }).withFollowRedirects(false)
    }
  }

  // the characters that people and models leave as they are in a url
  def escaped(url: String): String = url.trim.flatMap(c => if (" \"<>\\^`{|}".contains(c)) f"%%${c.toInt}%02X" else c.toString)

  private def read(url: String, allowedHosts: Seq[String], httpsOnly: Boolean): Either[String, (URI, Boolean)] = {
    Try(new URI(escaped(url))).toOption.filter(uri => uri.getHost != null && Set("http", "https").contains(Option(uri.getScheme).getOrElse("").toLowerCase)) match {
      case None => Left("the url has to be an http url")
      case Some(uri) if allowedHosts.exists(h => RegexPool(h.trim.toLowerCase).matches(uri.getHost.toLowerCase)) => Right((uri, true))
      case Some(uri) if httpsOnly && !uri.getScheme.equalsIgnoreCase("https") => Left("the url has to be in https")
      case Some(uri) => Right((uri, false))
    }
  }

  // what the url alone tells
  def refusalOf(url: String, allowedHosts: Seq[String], httpsOnly: Boolean = false): Option[String] = read(url, allowedHosts, httpsOnly).left.toOption

  private def resolved(host: String): Seq[InetAddress] = Try(InetAddress.getAllByName(host).toSeq).getOrElse(Seq.empty)

  def destinationOf(url: String, allowedHosts: Seq[String], httpsOnly: Boolean = false, resolve: String => Seq[InetAddress] = resolved)(using ec: ExecutionContext): Future[Either[String, Destination]] = {
    read(url, allowedHosts, httpsOnly) match {
      case Left(reason) => Left(reason).vfuture
      case Right((uri, true)) => Right(Destination(uri, None)).vfuture
      case Right((uri, false)) => Future(blocking(resolve(uri.getHost))).map { addresses =>
        if (addresses.isEmpty || !addresses.forall(PublicAddresses.isPublic)) Left(s"the host '${uri.getHost}' has no public address")
        else Right(Destination(uri, addresses.headOption))
      }
    }
  }
}
