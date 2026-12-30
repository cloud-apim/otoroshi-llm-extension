package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.agents.{AgentBuiltInTools, AgentConfig, AgentRunConfig, AgentScratchpad, BuiltInToolsFactory}
import com.cloud.apim.otoroshi.extensions.aigateway.{ContentToMarkdownFunction, DocumentConverter, DocumentConverterSettings, KreuzbergHelper, LlmExtensionOneOtoroshiServerPerSuite, PublicUrls}
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.models.EntityLocation
import otoroshi.next.models.*
import otoroshi.next.workflow.WorkflowRun
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{ContentToMarkdownConfig, ContentToMarkdownPlugin}
import play.api.Configuration
import play.api.libs.json.{JsObject, JsValue, Json}
import play.api.libs.ws.WSBodyWritables.given
import play.api.libs.ws.WSResponse
import reactor.core.publisher.{Flux, Mono}

import java.io.ByteArrayOutputStream
import java.net.{InetAddress, URI}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.zip.GZIPOutputStream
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

// the same for the function of the workflows
class FakeContentToMarkdownFunction extends ContentToMarkdownFunction {
  override protected def converter(using env: Env): Option[DocumentConverter] = FakeConversion.converter.get()
}

// The documents to convert are read up to a size, and converted a few at a time by threads of their own
class ContentToMarkdownSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  given env: Env = otoroshi.env

  val maxSize = 5000
  val sent = new AtomicInteger(0)

  // the documents that were asked, with the headers of the request
  val asked = new ConcurrentLinkedQueue[(String, Map[String, String])]()

  private def zipped(text: String): Array[Byte] = {
    val bytes = new ByteArrayOutputStream()
    val zip = new GZIPOutputStream(bytes)
    zip.write(text.getBytes("UTF-8"))
    zip.close()
    bytes.toByteArray
  }

  val (documentsPort, _) = createTestServer("documents", (request, response) => {
    asked.add((request.uri(), request.requestHeaders().asScala.map(h => h.getKey.toLowerCase -> h.getValue).toMap))
    def html = response.status(200).addHeader("Content-Type", "text/html; charset=utf-8")
    def moved(to: String) = response.status(302).addHeader("Location", to).send()
    request.uri().takeWhile(_ != '?') match {
      case "/small" => html.sendString(Mono.just("<h1>small</h1>"))
      case "/large" => html.addHeader("Content-Length", "20000").sendString(Mono.just("a" * 20000))
      // does not tell its size
      case "/endless" => html.sendString(Flux.range(0, 1000000).map[String] { _ => sent.incrementAndGet(); "a" * 1000 }.delayElements(java.time.Duration.ofMillis(1)))
      case "/zipped" => html.addHeader("Content-Encoding", "gzip").sendByteArray(Mono.just(zipped("a document")))
      case "/moved" => moved("/small")
      case "/moved-to-localhost" => moved(s"http://localhost:${request.hostPort()}/small?from=moved")
      case _ => moved(request.uri())
    }
  })

  def route(name: String, plugin: Class[?], config: JsObject = Json.obj()): NgRoute = NgRoute(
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
    plugins = NgPlugins(Seq(NgPluginInstance(plugin = s"cp:${plugin.getName}", config = NgPluginInstanceConfig(Json.obj("maxBodySize" -> maxSize) ++ config)))),
  )

  override def beforeAll(): Unit = {
    super.beforeAll()
    val fake = classOf[FakeContentToMarkdownPlugin]
    Seq(
      route("fake", fake, Json.obj("allowedHosts" -> Json.arr("127.0.0.1"))), route("default", fake), route("no-url", fake, Json.obj("allowUrls" -> false, "allowedHosts" -> Json.arr("*"))),
      route("real", classOf[ContentToMarkdownPlugin]),
    )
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

  def post(body: String, contentType: String = "text/plain", route: String = "fake"): Future[WSResponse] =
    client.client.url(s"http://markdown-$route.oto.tools:$port/").withHttpHeaders("Content-Type" -> contentType).withMethod("POST").withBody(ByteString(body)).execute()

  def convert(body: JsObject, route: String = "fake"): WSResponse = post(body.stringify, "application/json", route).awaitf(20.seconds)
  def fetch(path: String, route: String = "fake"): WSResponse =
    client.call("GET", s"http://markdown-$route.oto.tools:$port/?url=http://127.0.0.1:$documentsPort$path", Map.empty, None).awaitf(20.seconds)
  def askedBy(f: => Any): Seq[String] = { asked.clear(); f; asked.asScala.toSeq.map(_._1) }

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

  test("the documents are fetched from public addresses, or from the allowed hosts") {
    convertWith()()
    val calls = askedBy {
      Seq("127.0.0.1", "localhost", "[::1]", "2130706433").foreach { host =>
        val refused = convert(Json.obj("url" -> s"http://$host:$documentsPort/small"), "default")
        assertEquals((refused.status, refused.json), (400, Json.obj("error" -> s"the host '$host' has no public address")), host)
      }
      assertEquals(fetch("/small", "default").status, 400)
      assertEquals(convert(Json.obj("url" -> s"http://localhost:$documentsPort/small")).status, 400, "not the allowed host")
      assertEquals(convert(Json.obj("url" -> "file:///etc/hosts")).json, Json.obj("error" -> "the url has to be an http url"))
    }
    assertEquals(calls, Seq.empty)
    assertEquals(askedBy(assertEquals(fetch("/small").status, 200)), Seq("/small"))
  }

  test("where a redirect leads is checked too") {
    convertWith()()
    assertEquals(askedBy(assertEquals(fetch("/moved").body, "text/html: <h1>small</h1>")), Seq("/moved", "/small"))
    val calls = askedBy {
      val refused = fetch("/moved-to-localhost")
      assertEquals((refused.status, refused.json), (400, Json.obj("error" -> "the host 'localhost' has no public address")))
    }
    assertEquals(calls, Seq("/moved-to-localhost"))
    assertEquals(askedBy(assertEquals(fetch("/moved-in-circles").status, 400)).size, 6)
  }

  test("a document is asked with GET and the allowed headers") {
    val converter = convertWith()()
    val headers = Json.obj("authorization" -> "Bearer t", "Accept" -> "text/html", "X-Other" -> "o", "Host" -> "other.internal", "X-Forwarded-For" -> "8.8.8.8")
    def sent(path: String, names: String*): Seq[Seq[Option[String]]] = asked.asScala.toSeq.collect { case (uri, all) if uri == path => names.map(all.get) }
    val names = Seq("authorization", "accept", "x-other", "host", "x-forwarded-for")
    val url = s"http://127.0.0.1:$documentsPort"
    assertEquals(askedBy(assertEquals(convert(Json.obj("url" -> s"$url/small", "headers" -> headers, "method" -> "get")).status, 200)), Seq("/small"))
    assertEquals(sent("/small", names*), Seq(Seq("Bearer t".some, "text/html".some, None, s"127.0.0.1:$documentsPort".some, None)))
    assertEquals(askedBy(Seq("POST", "DELETE").foreach(method => assertEquals(convert(Json.obj("url" -> s"$url/small", "method" -> method)).status, 400, method))), Seq.empty)

    // the credentials stay with the server they are for
    def follow(path: String) = askedBy(converter.fromPublicUrl(s"$url$path", Map("Authorization" -> "Bearer t", "Accept" -> "text/html"), Seq("127.0.0.1", "localhost")).awaitf(10.seconds))
    follow("/moved")
    assertEquals(sent("/small", "authorization", "accept"), Seq(Seq("Bearer t".some, "text/html".some)))
    follow("/moved-to-localhost")
    assertEquals(sent("/moved-to-localhost", "authorization"), Seq(Seq("Bearer t".some)))
    assertEquals(sent("/small?from=moved", "authorization", "accept"), Seq(Seq(None, "text/html".some)))
  }

  test("the urls can be turned off") {
    convertWith()()
    val calls = askedBy {
      Seq(fetch("/small", "no-url"), convert(Json.obj("url" -> s"http://127.0.0.1:$documentsPort/small"), "no-url")).foreach { refused =>
        assertEquals((refused.status, refused.json), (400, Json.obj("error" -> "urls are not accepted here, send the document")))
      }
    }
    assertEquals(calls, Seq.empty)
    assertEquals(post("a document", route = "no-url").awaitf(10.seconds).body, "text/plain: a document")
  }

  test("the settings of the plugin") {
    val default = ContentToMarkdownConfig.format.reads(Json.obj("maxBodySize" -> 10)).get
    assertEquals(default, ContentToMarkdownConfig(maxBodySize = 10))
    assertEquals((default.allowUrls, default.allowedHosts), (true, Seq.empty))
    val config = ContentToMarkdownConfig(maxBodySize = 10, allowUrls = false, allowedHosts = Seq("*.docs.internal"), allowedHeaders = Seq("X-*"))
    assertEquals(ContentToMarkdownConfig.format.reads(config.json).get, config)
    assertEquals(config.headersOf(Map("x-team" -> "a", "Authorization" -> "b")), Map("x-team" -> "a"))
    assertEquals(default.headersOf(Map("x-team" -> "a", "authorization" -> "b")), Map("authorization" -> "b"))
  }

  // the client of a checked address is not the one of an allowed host
  test("a document is read from the address that was checked") {
    val converter = convertWith()()
    def from(path: String) = PublicUrls.Destination(new URI(s"http://docs.example.invalid:$documentsPort$path"), Some(InetAddress.getByName("127.0.0.1")))
      .request.withRequestTimeout(10.seconds).withHttpHeaders("Authorization" -> "Bearer t").stream().flatMap(converter.fromResponse(_, maxSize))
    val calls = askedBy(assertEquals(from("/small").awaitf(10.seconds), ("text/html: <h1>small</h1>", "text/html")))
    assertEquals(calls, Seq("/small"))
    assertEquals(asked.peek()._2.get("host"), s"docs.example.invalid:$documentsPort".some)
    assertEquals(asked.peek()._2.get("authorization"), "Bearer t".some)
    assertEquals(from("/zipped").awaitf(10.seconds)._1, "text/html: a document")
    assertEquals(fetch("/zipped").body, "text/html: a document")
    Seq("/large", "/endless").foreach(path => assert(from(path).failed.awaitf(10.seconds).isInstanceOf[DocumentConverter.TooLarge], path))
  }

  test("the tool of the agents fetches the documents the same way") {
    convertWith()()
    def call(options: JsObject, args: JsObject): JsValue = {
      val config = AgentBuiltInTools.from(Json.obj("content_to_markdown" -> true) ++ options)
      val agent = AgentConfig(name = "agent", instructions = Seq.empty, mcpConnectors = Seq.empty)
      val tools = BuiltInToolsFactory.createBuiltInTools(config, new AtomicReference(AgentScratchpad()), agent, AgentRunConfig(), env, None, documents = _ => FakeConversion.converter.get())
      Json.parse(tools.find(_.declaration.name == "content_to_markdown").get.call(args.stringify, TypedMap.empty, env, ec).awaitf(10.seconds))
    }
    val url = Json.obj("url" -> s"http://127.0.0.1:$documentsPort/small")
    assertEquals(askedBy(assertEquals(call(Json.obj(), url), Json.obj("error" -> "the host '127.0.0.1' has no public address"))), Seq.empty)
    val allowed = Json.obj("content_to_markdown_allowed_hosts" -> Json.arr("127.0.0.1"))
    assertEquals(call(allowed, url), Json.obj("content" -> "text/html: <h1>small</h1>", "source_type" -> "text/html"))
    assertEquals(call(Json.obj(), Json.obj("content" -> "YSBkb2N1bWVudA==", "content_type" -> "text/html")), Json.obj("content" -> "text/html: a document", "source_type" -> "text/html"))
  }

  test("a workflow fetches the urls it holds, and can ask for public ones") {
    convertWith()()
    given run: WorkflowRun = WorkflowRun(id = "run", attrs = TypedMap.empty, env = env, workflow_ref = "test", workflow = Json.obj())
    def call(options: JsObject) =
      new FakeContentToMarkdownFunction().callWithRun(Json.obj("url" -> s"http://127.0.0.1:$documentsPort/small") ++ options).awaitf(10.seconds).left.map(_.message)
    assertEquals(call(Json.obj()), Right(Json.obj("content" -> "text/html: <h1>small</h1>", "source_type" -> "text/html")))
    val refused = askedBy(assertEquals(call(Json.obj("public_only" -> true)), Left("error converting content to markdown: the host '127.0.0.1' has no public address")))
    assertEquals(refused, Seq.empty)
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
    assertEquals(KreuzbergHelper.extractFromBytes("a document".getBytes, "text/plain").failed.awaitf(10.seconds).getMessage, KreuzbergHelper.errorMsg)
  }
}
