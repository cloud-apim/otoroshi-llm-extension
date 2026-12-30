package com.cloud.apim.otoroshi.extensions.aigateway.assistant.logic

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import play.api.libs.ws.WSResponse

import java.net.URI
import java.nio.charset.{Charset, StandardCharsets}
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

object DocResource {

  case class StartingPoint(topic: String, title: String, url: String, description: String)

  val allowlist: Set[String] = Set("www.otoroshi.io", "cloud-apim.github.io", "maif.github.io")
  val fetchTimeout: FiniteDuration = 10.seconds
  val maxHtmlBytes: Int = 1000000
  val maxRedirects: Int = 3

  val startingPoints: Seq[StartingPoint] = Seq(
    StartingPoint("overview", "Otoroshi documentation", "https://www.otoroshi.io/docs/index.html",
      "Entry point to the Otoroshi documentation (concepts, architecture, tutorials)."),
    StartingPoint("entities", "Otoroshi entities", "https://www.otoroshi.io/docs/entities/index.html",
      "Core entities: routes, services, apikeys, certificates, auth modules."),
    StartingPoint("admin-api", "Admin API usage", "https://www.otoroshi.io/docs/api",
      "How to authenticate and call the Otoroshi Admin API."),
    StartingPoint("admin-api-features-and-capabilities", "Admin API features & capabilities", "https://maif.github.io/otoroshi/devmanual/docs/topics/generic-resource-api",
      "Features and capabilities the Otoroshi Admin API with all default endpoints, etc"),
    StartingPoint("detailed-topics", "Detailed topics", "https://www.otoroshi.io/docs/topics",
      "Deep dive on specific otoroshi topics and how things works"),
    StartingPoint("tutorials", "Tutorials", "https://www.otoroshi.io/docs/tutorials",
      "Learn how to do things on specific topics"),
    StartingPoint("basic-route-setup", "Basic route setup", "https://www.otoroshi.io/docs/getting-started", "Learn how to setup a basic route with apikeys support"),
    StartingPoint("features", "Otoroshi Features", "https://www.otoroshi.io/docs/features", "List all the features of otoroshi"),
    StartingPoint("faq", "Otoroshi FAQ", "https://www.otoroshi.io/docs/faq", "List all the question new users might want to know about otoroshi"),
    StartingPoint("plugins", "Plugins & extensions", "https://www.otoroshi.io/docs/plugins/index.html",
      "Built-in plugins and how to write your own."),
    StartingPoint("llm-extension", "Otoroshi LLM Extension", "https://cloud-apim.github.io/otoroshi-llm-extension/docs/overview",
      "Cloud-APIM's LLM extension: providers, prompts, guardrails, semantic cache."),
    StartingPoint("biscuit", "Otoroshi Biscuit Studio", "https://cloud-apim.github.io/otoroshi-biscuit-studio/docs/overview",
      "Biscuit tokens: forges, verifiers, attenuators, key-pairs."),
  )

  def listStartingPoints(topic: Option[String]): Seq[StartingPoint] = {
    topic.map(_.toLowerCase) match {
      case None | Some("") => startingPoints
      case Some(t) => startingPoints.filter(sp => s"${sp.topic} ${sp.title} ${sp.description}".toLowerCase.contains(t))
    }
  }

  sealed trait FetchResult
  object FetchResult {
    case class Ok(content: String) extends FetchResult
    case class InvalidUrl(message: String) extends FetchResult
    case class NotAllowed(host: String) extends FetchResult
    case class Failed(message: String) extends FetchResult
  }

  def fetch(url: String)(using ec: ExecutionContext, env: Env): Future[FetchResult] = {
    given Materializer = env.otoroshiMaterializer
    fetchWith(url) { checked =>
      env.Ws.url(checked)
        .withHttpHeaders("Accept" -> "text/markdown, text/html;q=0.9, */*;q=0.1")
        .withFollowRedirects(false)
        .withRequestTimeout(fetchTimeout)
        .withMethod("GET")
        .stream()
    }
  }

  // a url of one of the documentation sites, or why it is not one
  private def checked(url: String): Either[FetchResult, URI] = Try(new URI(url)).toOption match {
    case None => Left(FetchResult.InvalidUrl(s"Invalid URL: $url"))
    case Some(uri) if uri.getScheme != "https" => Left(FetchResult.InvalidUrl(s"Only https:// URLs are allowed (got ${uri.getScheme})"))
    case Some(uri) =>
      val host = Option(uri.getHost).map(_.toLowerCase).getOrElse("")
      if (allowlist.contains(host)) Right(uri) else Left(FetchResult.NotAllowed(host))
  }

  // `get` is only given urls of the documentation sites: the one asked for, then the ones they redirect to
  private[aigateway] def fetchWith(url: String, redirects: Int = maxRedirects)(get: String => Future[WSResponse])(using ec: ExecutionContext, mat: Materializer): Future[FetchResult] =
    checked(url) match {
      case Left(refused) => Future.successful(refused)
      case Right(uri) => get(uri.toString).flatMap { resp =>
        def dropped(result: => Future[FetchResult]): Future[FetchResult] = { resp.bodyAsSource.runWith(Sink.cancelled); result }
        if (resp.status >= 300 && resp.status < 400) dropped {
          resp.header("Location").flatMap(l => Try(uri.resolve(l.trim).toString).toOption) match {
            case None => Future.successful(FetchResult.Failed(s"Unexpected redirect (HTTP ${resp.status}) fetching $url"))
            case Some(_) if redirects <= 0 => Future.successful(FetchResult.Failed(s"Too many redirects fetching $url"))
            case Some(next) => fetchWith(next, redirects - 1)(get)
          }
        }
        else if (resp.status < 200 || resp.status >= 400) dropped(Future.successful(FetchResult.Failed(s"HTTP ${resp.status} fetching $url")))
        else {
          val ct = resp.contentType
          // not read further than what is kept
          resp.bodyAsSource
            .scan(ByteString.empty)(_ ++ _)
            .takeWhile(_.size < maxHtmlBytes, inclusive = true)
            .runWith(Sink.last)
            .map { bytes =>
              val raw = bytes.take(maxHtmlBytes).decodeString(charsetOf(ct))
              FetchResult.Ok(if (ct.contains("text/html")) htmlToText(raw) else raw)
            }
        }
      }.recover { case t: Throwable => FetchResult.Failed(s"fetch failed: ${t.getMessage}") }
    }

  private def charsetOf(contentType: String): Charset =
    contentType.split(";").map(_.trim).find(_.toLowerCase.startsWith("charset="))
      .flatMap(c => Try(Charset.forName(c.drop("charset=".length).replace("\"", "").trim)).toOption)
      .getOrElse(StandardCharsets.UTF_8)

  def htmlToText(html: String): String = {
    html
      .replaceAll("(?is)<script[^>]*>.*?</script>", "")
      .replaceAll("(?is)<style[^>]*>.*?</style>", "")
      .replaceAll("(?is)<nav[^>]*>.*?</nav>", "")
      .replaceAll("(?is)<header[^>]*>.*?</header>", "")
      .replaceAll("(?is)<footer[^>]*>.*?</footer>", "")
      .replaceAll("(?i)<br\\s*/?>", "\n")
      .replaceAll("(?i)</p>", "\n\n")
      .replaceAll("(?i)</h[1-6]>", "\n\n")
      .replaceAll("(?i)</li>", "\n")
      .replaceAll("<[^>]+>", "")
      .replace("&nbsp;", " ")
      .replace("&amp;", "&")
      .replace("&lt;", "<")
      .replace("&gt;", ">")
      .replace("&quot;", "\"")
      .replace("&#39;", "'")
      .replaceAll("\n{3,}", "\n\n")
      .trim
  }
}
