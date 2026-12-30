package com.cloud.apim.otoroshi.extensions.aigateway

import com.typesafe.config.ConfigMemorySize
import dev.kreuzberg.Kreuzberg
import dev.kreuzberg.config.{ExtractionConfig, OcrConfig}
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.stream.{Materializer, StreamLimitReachedException}
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.{Configuration, Logger}

import java.nio.file.Path
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import java.util.concurrent.{ArrayBlockingQueue, RejectedExecutionException, ThreadPoolExecutor, TimeUnit}
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future, Promise}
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

  def extractFromUrl(url: String, method: String = "GET", headers: Map[String, String] = Map.empty)(using env: Env, ec: ExecutionContext): Future[(String, String)] = converter match {
    case None => Future.failed(new RuntimeException(errorMsg))
    case Some(converter) => converter.fromUrl(url, method, headers)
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

  // stops reading a document as soon as it is over `maxSize`
  def read(document: Source[ByteString, ?], maxSize: Long)(using ec: ExecutionContext, mat: Materializer): Future[ByteString] =
    document
      .limitWeighted(maxSize)(_.size.toLong)
      .runFold(ByteString.empty)(_ ++ _)
      .recoverWith { case _: StreamLimitReachedException => Future.failed(new TooLarge(maxSize)) }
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

  /** the markdown and the content type of the document */
  def fromUrl(url: String, method: String = "GET", headers: Map[String, String] = Map.empty, maxSize: Long = settings.maxSize)(using ec: ExecutionContext): Future[(String, String)] = {
    given mat: Materializer = env.otoroshiMaterializer
    env.Ws
      .url(url)
      .withFollowRedirects(true)
      .withRequestTimeout(30.seconds)
      .withHttpHeaders(headers.toSeq*)
      .withMethod(method)
      .stream()
      .flatMap { resp =>
        val mimeType = resp.header("Content-Type").getOrElse("application/octet-stream").split(";").head.trim
        if (resp.header("Content-Length").flatMap(_.toLongOption).exists(_ > maxSize)) {
          resp.bodyAsSource.runWith(Sink.cancelled)
          Future.failed(new TooLarge(maxSize))
        } else {
          read(resp.bodyAsSource, maxSize).flatMap(bytes => fromBytes(bytes.toArray, mimeType)).map(md => (md, mimeType))
        }
      }
  }
}
