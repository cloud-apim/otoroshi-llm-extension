package com.cloud.apim.otoroshi.extensions.aigateway

import com.typesafe.config.ConfigMemorySize
import dev.kreuzberg.Kreuzberg
import dev.kreuzberg.config.{ExtractionConfig, OcrConfig}
import org.apache.pekko.stream.scaladsl.{Compression, Sink, Source}
import org.apache.pekko.stream.{Materializer, StreamLimitReachedException}
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.ws.WSResponse
import play.api.{Configuration, Logger}

import java.net.URI
import java.nio.file.Path
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import java.util.concurrent.{ArrayBlockingQueue, RejectedExecutionException, ThreadPoolExecutor, TimeUnit}
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.Try
import scala.util.control.NoStackTrace

object KreuzbergHelper {

  lazy val errorMsg: String = "Kreuzberg cannot run in this environment. Make sure you're using JDK 25 or above"

  private val canExecute = new AtomicBoolean(false)
  private val computed = new AtomicBoolean(false)

  def canExecuteKreuzberg: Boolean = {
    if (!computed.get()) {
      computeCanExecuteKreuzberg(None)
    }
    canExecute.get()
  }

  def computeCanExecuteKreuzberg(logger: Option[Logger]): Unit = {
    val javaVersion = Runtime.version().feature()
    val isAtLeastJava25 = javaVersion >= 25
    canExecute.set(isAtLeastJava25)
    computed.compareAndSet(false, true)
    if (!canExecute.get()) {
      logger.foreach(_.warn(errorMsg))
    }
  }

  private lazy val defaultConfig: ExtractionConfig =
    ExtractionConfig.builder()
      .outputFormat("markdown")
      .ocr(OcrConfig.builder().backend("tesseract").build())
      .forceOcr(false)
      .useCache(false)
      .build()

  def extract(bytes: Array[Byte], mimeType: String)(using env: Env): String =
    env.metrics.withTimer("kreuzberg.extractFromBytes", display = true) {
      Kreuzberg.extractBytes(bytes, mimeType, defaultConfig).getContent
    }

  def converter(using env: Env): Option[DocumentConverter] =
    if (canExecuteKreuzberg) env.adminExtensions.extension[AiExtension].map(_.documentConverter) else None

  def extractFromBytes(bytes: Array[Byte], mimeType: String)(using env: Env, ec: ExecutionContext): Future[String] = converter match {
    case None => Future.failed(new RuntimeException(errorMsg))
    case Some(converter) => converter.fromBytes(bytes, mimeType)
  }

  def extractFromFile(path: Path)(using ec: ExecutionContext): Future[String] = {
    if (!canExecuteKreuzberg) return Future.failed(new RuntimeException(errorMsg))
      val result = Kreuzberg.extractFile(path, defaultConfig)
      result.getContent.vfuture
  }

}

/**
 * @param threads how many documents are converted at the same time
 * @param queueSize how many wait for their turn, the next ones are refused
 * @param timeout how long a caller waits for its document
 * @param maxSize the size of the documents that are fetched, when the caller does not have a limit of its own
 */
case class DocumentConverterSettings(
  threads: Int = (Runtime.getRuntime.availableProcessors() / 2).max(2),
  queueSize: Int = 20,
  timeout: FiniteDuration = 2.minutes,
  maxSize: Long = 50L * 1024L * 1024L,
)

object DocumentConverterSettings {
  def from(configuration: Configuration): DocumentConverterSettings = {
    val default = DocumentConverterSettings()
    DocumentConverterSettings(
      threads = configuration.getOptional[Int]("threads").getOrElse(default.threads).max(1),
      queueSize = configuration.getOptional[Int]("queue-size").getOrElse(default.queueSize).max(1),
      timeout = configuration.getOptional[FiniteDuration]("timeout").getOrElse(default.timeout),
      maxSize = configuration.getOptional[ConfigMemorySize]("max-size").map(_.toBytes).getOrElse(default.maxSize),
    )
  }
}

object DocumentConverter {

  final class TooLarge(maxSize: Long) extends RuntimeException(s"document exceeds max size of ${maxSize} bytes") with NoStackTrace
  final class Busy extends RuntimeException("too many documents are being converted, try again later") with NoStackTrace
  final class TooLong(timeout: FiniteDuration) extends RuntimeException(s"document not converted after ${timeout.toSeconds} seconds") with NoStackTrace
  final class Refused(reason: String) extends RuntimeException(reason) with NoStackTrace

  private val FetchTimeout = 30.seconds
  private val MaxRedirects = 5
  private val Redirects = Set(301, 302, 303, 307, 308)
  // the headers that say nothing of who asks for the document
  private val HeadersForAnyServer = Set("accept", "accept-language", "user-agent")

  private def sameServer(from: URI, to: URI): Boolean =
    from.getHost.equalsIgnoreCase(to.getHost) && (
      (from.getScheme.equalsIgnoreCase(to.getScheme) && from.getPort == to.getPort) ||
        (from.getScheme.equalsIgnoreCase("http") && to.getScheme.equalsIgnoreCase("https") && from.getPort == -1 && to.getPort == -1)
    )

  // stops reading a document as soon as it is over `maxSize`
  def read(document: Source[ByteString, ?], maxSize: Long)(using ec: ExecutionContext, mat: Materializer): Future[ByteString] =
    document
      .limitWeighted(maxSize)(_.size.toLong)
      .runFold(ByteString.empty)(_ ++ _)
      .recoverWith { case _: StreamLimitReachedException => Future.failed(new TooLarge(maxSize)) }

  // a document that was fetched: the status of the answer, what it holds and its content type
  case class Fetched(status: Int, bytes: ByteString, mimeType: String)

  private[aigateway] def fetched(resp: WSResponse, maxSize: Long, timeout: FiniteDuration = FetchTimeout)(using ec: ExecutionContext, env: Env): Future[Fetched] = {
    given mat: Materializer = env.otoroshiMaterializer
    if (resp.header("Content-Length").flatMap(_.toLongOption).exists(_ > maxSize)) {
      resp.bodyAsSource.runWith(Sink.cancelled)
      Future.failed(new TooLarge(maxSize))
    } else {
      val body = resp.bodyAsSource.completionTimeout(timeout)
      // some servers compress without being asked, and not every client unzips
      val document = if (resp.header("Content-Encoding").exists(_.equalsIgnoreCase("gzip"))) body.via(Compression.gzipDecompress()) else body
      read(document, maxSize).map(bytes => Fetched(resp.status, bytes, resp.header("Content-Type").getOrElse("application/octet-stream").split(";").head.trim))
    }
  }

  /**
   * Fetches a document whose url is chosen by a caller or by a model, see `PublicUrls`: where a redirect leads is checked
   * as well, and another server does not get the headers that were for the first one.
   */
  def fetchPublic(url: String, headers: Map[String, String] = Map.empty, allowedHosts: Seq[String] = Seq.empty, maxSize: Long)(using ec: ExecutionContext, env: Env): Future[Fetched] = {
    given mat: Materializer = env.otoroshiMaterializer
    val deadline = FetchTimeout.fromNow
    def fetch(url: String, headers: Map[String, String], redirects: Int): Future[WSResponse] = PublicUrls.destinationOf(url, allowedHosts).flatMap {
      case Left(reason) => Future.failed(new Refused(reason))
      case Right(destination) =>
        // one of the clients ends a body that is over this timeout as if it was complete: `fetched` fails before
        destination.request.withRequestTimeout(deadline.timeLeft.max(0.seconds) + 1.second).withHttpHeaders(headers.toSeq*).withMethod("GET").stream().flatMap { resp =>
          resp.header("Location").filter(_ => Redirects.contains(resp.status)) match {
            case None => resp.vfuture
            case Some(location) =>
              resp.bodyAsSource.runWith(Sink.cancelled)
              Try(destination.uri.resolve(new URI(PublicUrls.escaped(location)))).toOption.filter(_ => redirects < MaxRedirects) match {
                case None => Future.failed(new Refused("the redirects of the url lead nowhere"))
                case Some(next) => fetch(next.toString, if (sameServer(destination.uri, next)) headers else headers.filter { case (name, _) => HeadersForAnyServer.contains(name.toLowerCase) }, redirects + 1)
              }
          }
        }
    }
    fetch(url, headers, 0).flatMap(resp => fetched(resp, maxSize, deadline.timeLeft.max(0.seconds)))
  }
}

/**
 * Converts documents to markdown. An extraction holds its thread until it ends, which can be long for a scanned
 * document: a few threads do nothing else, and the ones that serve the requests never do it.
 */
class DocumentConverter(settings: DocumentConverterSettings)(extract: (Array[Byte], String) => String)(using env: Env) {

  import DocumentConverter.*

  private val counter = new AtomicInteger(0)
  private val executor = {
    val pool = new ThreadPoolExecutor(
      settings.threads, settings.threads, 60L, TimeUnit.SECONDS, new ArrayBlockingQueue[Runnable](settings.queueSize),
      (work: Runnable) => {
        val thread = new Thread(work, s"otoroshi-llm-extension-documents-${counter.incrementAndGet()}")
        thread.setDaemon(true)
        thread
      }
    )
    pool.allowCoreThreadTimeOut(true)
    pool
  }

  def fromBytes(bytes: Array[Byte], mimeType: String)(using ec: ExecutionContext): Future[String] = {
    val result = Promise[String]()
    // nobody waits anymore for a document that was too long to get its turn. The errors of a missing native library are
    // not `NonFatal`
    val work: Runnable = () => if (!result.isCompleted) {
      try result.trySuccess(extract(bytes, mimeType)) catch { case e: Throwable => result.tryFailure(e) }
    }
    try {
      executor.execute(work)
      val timer = env.otoroshiScheduler.scheduleOnce(settings.timeout)(result.tryFailure(new TooLong(settings.timeout)))
      result.future.andThen { case _ => timer.cancel() }
    } catch {
      case _: RejectedExecutionException => Future.failed(new Busy)
    }
  }

  /** the markdown and the content type of a document, whose url is written by the one who configures the gateway */
  def fromUrl(url: String, method: String = "GET", headers: Map[String, String] = Map.empty, maxSize: Long = settings.maxSize)(using ec: ExecutionContext): Future[(String, String)] =
    env.Ws
      .url(url)
      .withFollowRedirects(true)
      .withRequestTimeout(FetchTimeout)
      .withHttpHeaders(headers.toSeq*)
      .withMethod(method)
      .stream()
      .flatMap(resp => fromResponse(resp, maxSize))

  /** The same for a url chosen by a caller or by a model, see `DocumentConverter.fetchPublic` */
  def fromPublicUrl(url: String, headers: Map[String, String] = Map.empty, allowedHosts: Seq[String] = Seq.empty, maxSize: Long = settings.maxSize)(using ec: ExecutionContext): Future[(String, String)] =
    fetchPublic(url, headers, allowedHosts, maxSize).flatMap(converted)

  private[aigateway] def fromResponse(resp: WSResponse, maxSize: Long)(using ec: ExecutionContext): Future[(String, String)] = fetched(resp, maxSize).flatMap(converted)

  private def converted(document: Fetched)(using ec: ExecutionContext): Future[(String, String)] =
    fromBytes(document.bytes.toArray, document.mimeType).map(md => (md, document.mimeType))
}
