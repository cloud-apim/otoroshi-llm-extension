package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.{DocumentConverter, DocumentConverterSettings, KreuzbergHelper, LlmExtensionOneOtoroshiServerPerSuite}
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.models.EntityLocation
import otoroshi.next.models.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.ContentToMarkdownPlugin
import play.api.Configuration
import play.api.libs.json.{JsObject, Json}
import play.api.libs.ws.WSBodyWritables.given
import play.api.libs.ws.WSResponse
import reactor.core.publisher.{Flux, Mono}

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import scala.concurrent.Future
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

object FakeConversion {
  val converter = new AtomicReference[Option[DocumentConverter]](None)
}

// the plugin with a conversion that runs on every version of java, kreuzberg needs java 25
class FakeContentToMarkdownPlugin extends ContentToMarkdownPlugin {
  override protected def converter(using env: Env): Option[DocumentConverter] = FakeConversion.converter.get()
}

// The documents to convert are read up to a size, and converted a few at a time by threads of their own
class ContentToMarkdownSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  given env: Env = otoroshi.env

  val maxSize = 5000
  val sent = new AtomicInteger(0)

  val (documentsPort, _) = createTestServerWithRoutes("documents", routes => routes
    .get("/small", (_, response) => response.status(200).addHeader("Content-Type", "text/html; charset=utf-8").sendString(Mono.just("<h1>small</h1>")))
    .get("/large", (_, response) => response.status(200).addHeader("Content-Type", "text/html").addHeader("Content-Length", "20000").sendString(Mono.just("a" * 20000)))
    // does not tell its size
    .get("/endless", (_, response) => response.status(200).addHeader("Content-Type", "text/html").sendString(
      Flux.range(0, 1000000).map[String] { _ => sent.incrementAndGet(); "a" * 1000 }.delayElements(java.time.Duration.ofMillis(1))))
  )

  def route(name: String, plugin: Class[?]): NgRoute = NgRoute(
    location = EntityLocation.default,
    id = s"route_markdown_$name",
    name = s"markdown $name",
    description = "",
    tags = Seq.empty,
    metadata = Map.empty,
    enabled = true,
    debugFlow = false,
    capture = false,
    exportReporting = false,
    frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"markdown-$name.oto.tools"))),
    backend = NgBackend.empty.copy(targets = Seq(NgTarget.default.copy(hostname = "127.0.0.1", port = documentsPort, tls = false))),
    plugins = NgPlugins(Seq(NgPluginInstance(plugin = s"cp:${plugin.getName}", config = NgPluginInstanceConfig(Json.obj("maxBodySize" -> maxSize))))),
  )

  override def beforeAll(): Unit = {
    super.beforeAll()
    Seq(route("fake", classOf[FakeContentToMarkdownPlugin]), route("real", classOf[ContentToMarkdownPlugin]))
      .foreach(r => client.forEntity("proxy.otoroshi.io", "v1", "routes").upsertEntity(r).awaitf(10.seconds))
    await(4.seconds)
  }

  // what was converted, and by which thread
  val conversions = new ConcurrentLinkedQueue[(String, String)]()

  def convertWith(settings: DocumentConverterSettings = DocumentConverterSettings())(work: String => Unit = _ => ()): DocumentConverter = {
    conversions.clear()
    val converter = new DocumentConverter(settings)((bytes, mimeType) => {
      val document = new String(bytes, "UTF-8")
      conversions.add((document, Thread.currentThread().getName))
      work(document)
      s"$mimeType: $document"
    })
    FakeConversion.converter.set(Some(converter))
    converter
  }

  def post(body: String, contentType: String = "text/plain"): Future[WSResponse] =
    client.client.url(s"http://markdown-fake.oto.tools:$port/").withHttpHeaders("Content-Type" -> contentType).withMethod("POST").withBody(ByteString(body)).execute()

  def convert(body: JsObject): WSResponse = post(body.stringify, "application/json").awaitf(20.seconds)
  def fetch(path: String): WSResponse =
    client.call("GET", s"http://markdown-fake.oto.tools:$port/?url=http://127.0.0.1:$documentsPort$path", Map.empty, None).awaitf(20.seconds)

  test("the documents within the size are converted") {
    convertWith()()
    val raw = post("a document").awaitf(10.seconds)
    assertEquals((raw.status, raw.body), (200, "text/plain: a document"))
    assertEquals(raw.header("X-Source-Content-Type"), Some("text/plain"))
    assertEquals(convert(Json.obj("content" -> "YSBkb2N1bWVudA==", "content_type" -> "text/html")).body, "text/html: a document")
    assertEquals(convert(Json.obj("url" -> s"http://127.0.0.1:$documentsPort/small")).body, "text/html: <h1>small</h1>")
    assertEquals(fetch("/small").body, "text/html: <h1>small</h1>")
    assertEquals(convert(Json.obj("nothing" -> "here")).status, 400)
    assert(conversions.asScala.forall(_._2.startsWith("otoroshi-llm-extension-documents-")), s"$conversions")
  }

  test("a body over the size is refused") {
    convertWith()()
    val refused = post("a" * (maxSize + 1)).awaitf(10.seconds)
    assertEquals((refused.status, refused.json), (413, Json.obj("error" -> s"body exceeds max size of $maxSize bytes")))
    assertEquals(post("a" * maxSize).awaitf(10.seconds).status, 200)
    assertEquals(conversions.size(), 1)
  }

  test("a document is not read past the size") {
    val read = new AtomicInteger(0)
    val endless = Source.repeat(ByteString("a" * 100)).map { chunk => read.incrementAndGet(); chunk }
    val result = DocumentConverter.read(endless, 1000).failed.awaitf(10.seconds)
    assert(result.isInstanceOf[DocumentConverter.TooLarge], s"$result")
    assertEquals(read.get(), 11)
  }

  test("a fetched document over the size is refused, whether it tells its size or not") {
    convertWith()()
    Seq("/large", "/endless").foreach { path =>
      val refused = fetch(path)
      assertEquals((refused.status, refused.json), (413, Json.obj("error" -> s"document exceeds max size of $maxSize bytes")), path)
      assertEquals(convert(Json.obj("url" -> s"http://127.0.0.1:$documentsPort$path")).status, 413, path)
    }
    assertEquals(conversions.size(), 0)
    await(1.second)
    val before = sent.get()
    await(1.second)
    assert(sent.get() - before < 10, "the document is not downloaded anymore")
  }

  test("the documents wait for their turn, up to a number of them") {
    val (started, release) = (new CountDownLatch(1), new CountDownLatch(1))
    convertWith(DocumentConverterSettings(threads = 1, queueSize = 1)) { _ => started.countDown(); release.await(20, TimeUnit.SECONDS) }
    val first = post("first")
    assert(started.await(10, TimeUnit.SECONDS))
    val second = post("second")
    await(1.second)
    val third = post("third").awaitf(10.seconds)
    assertEquals(third.status, 503)
    assertEquals(third.header("Retry-After"), Some("5"))
    release.countDown()
    assertEquals(Seq(first, second).map(_.awaitf(10.seconds).body), Seq("text/plain: first", "text/plain: second"))
  }

  test("a conversion that takes too long is not waited for") {
    val release = new CountDownLatch(1)
    convertWith(DocumentConverterSettings(threads = 1, queueSize = 5, timeout = 1.second)) { _ => release.await(20, TimeUnit.SECONDS) }
    val responses = Seq(post("first"), post("second")).map(_.awaitf(10.seconds))
    assertEquals(responses.map(_.status), Seq(504, 504))
    release.countDown()
    await(1.second)
    assertEquals(conversions.size(), 1, "nobody waits for the one that did not start")
  }

  test("a conversion that fails is an error, whatever it fails with") {
    convertWith()(document => if (document == "native") throw new UnsatisfiedLinkError("no library") else sys.error("broken document"))
    Seq("native", "other").foreach(document => assertEquals(post(document).awaitf(10.seconds).status, 500, document))
  }

  test("the settings of the conversions") {
    assertEquals(DocumentConverterSettings.from(Configuration.empty), DocumentConverterSettings())
    assertEquals(
      DocumentConverterSettings.from(Configuration.from(Map("threads" -> 3, "queue-size" -> 7, "timeout" -> "45s", "max-size" -> "2M"))),
      DocumentConverterSettings(threads = 3, queueSize = 7, timeout = 45.seconds, maxSize = 2L * 1024L * 1024L),
    )
  }

  test("without java 25 the plugin says it cannot convert") {
    assume(!KreuzbergHelper.canExecuteKreuzberg, "kreuzberg runs here")
    val refused = client.call("GET", s"http://markdown-real.oto.tools:$port/?url=http://127.0.0.1:$documentsPort/small", Map.empty, None).awaitf(10.seconds)
    assertEquals((refused.status, refused.json), (500, Json.obj("error" -> KreuzbergHelper.errorMsg)))
    assertEquals(KreuzbergHelper.extractFromUrl(s"http://127.0.0.1:$documentsPort/small").failed.awaitf(10.seconds).getMessage, KreuzbergHelper.errorMsg)
  }
}
