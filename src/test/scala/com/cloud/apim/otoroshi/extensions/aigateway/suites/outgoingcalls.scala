package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.assistant.logic.DocResource
import com.cloud.apim.otoroshi.extensions.aigateway.assistant.logic.DocResource.FetchResult
import com.cloud.apim.otoroshi.extensions.aigateway.a2a.{A2AErrors, A2APush, A2APushConfig, AgentCapabilities, AuthenticationInfo}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.*
import com.cloud.apim.otoroshi.extensions.aigateway.mcp.OpenApiMcpClient
import com.cloud.apim.otoroshi.extensions.aigateway.providers.*
import com.cloud.apim.otoroshi.extensions.aigateway.*
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.models.EntityLocation
import otoroshi.next.models.*
import otoroshi.next.proxy.NgProxyEngineError
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{A2AServerPlugin, ChatErrorResults, ModelErrorResults}
import play.api.libs.json.*
import reactor.core.publisher.{Flux, Mono}

import java.net.{InetAddress, URI}
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

// Where the calls the extension makes on its own go: the document of a store, the token of an agent, a page of the
// documentation.
class OutgoingCallsSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  given env: Env = otoroshi.env

  private val stored = new ConcurrentLinkedQueue[String]()
  private val (storePort, _) = createTestServer("outgoing-store", (req, response) => req.receive().aggregate().asString().defaultIfEmpty("").flatMap { _ =>
    if (req.method().name() != "HEAD" && req.uri() != "/docs" && !req.uri().startsWith("/v1/schema")) stored.add(s"${req.method().name()} ${req.uri()}")
    response.status(if (req.method().name() == "DELETE" && req.uri().startsWith("/v1/")) 204 else 200).sendString(Mono.just("{}")).`then`()
  })

  private def called(f: => Any): Seq[String] = { stored.clear(); f; stored.asScala.toSeq }

  private val ids = Seq(
    "doc-1"                  -> "doc-1",
    "a doc"                  -> "a%20doc",
    "guides/setup"           -> "guides%2Fsetup",
    "../../other/_doc/1"     -> "..%2F..%2Fother%2F_doc%2F1",
    "1?refresh=true"         -> "1%3Frefresh=true",
    "1#2"                    -> "1%232",
    "50%"                    -> "50%25",
  )

  test("a document is written and removed under its id, whatever it is made of") {
    val connection = Json.obj("connection" -> Json.obj("url" -> s"http://localhost:$storePort", "index" -> "docs"))
    Seq[EmbeddingStoreClient](new ElasticsearchEmbeddingStoreClient(connection, "es"), new OpenSearchEmbeddingStoreClient(connection, "os")).foreach { store =>
      ids.foreach { case (id, segment) =>
        assertEquals(called(assert(store.add(EmbeddingAddOptions(id, "a text", Embedding(Array(0.1f, 0.2f))), Json.obj()).awaitf(10.seconds).isRight, id)), Seq(s"PUT /docs/_doc/$segment"))
        assertEquals(called(assert(store.remove(EmbeddingRemoveOptions(id), Json.obj()).awaitf(10.seconds).isRight, id)), Seq(s"DELETE /docs/_doc/$segment"))
      }
      Seq("", " ", ".", "..").foreach { id =>
        assertEquals(called(assert(store.add(EmbeddingAddOptions(id, "a text", Embedding(Array(0.1f, 0.2f))), Json.obj()).awaitf(10.seconds).isLeft, id)), Seq.empty)
        assertEquals(called(assert(store.remove(EmbeddingRemoveOptions(id), Json.obj()).awaitf(10.seconds).isLeft, id)), Seq.empty)
      }
    }
  }

  test("a document of weaviate is removed by its uuid") {
    val store = new WeaviateEmbeddingStoreClient(Json.obj("connection" -> Json.obj("url" -> s"http://localhost:$storePort", "class_name" -> "Docs")), "wv")
    val id = "3f2a1c9e-5b7d-4e8f-9a0b-1c2d3e4f5a6b"
    assertEquals(called(assert(store.remove(EmbeddingRemoveOptions(id), Json.obj()).awaitf(10.seconds).isRight)), Seq(s"DELETE /v1/objects/Docs/$id"))
    Seq("doc-1", s"../Other/$id", s"$id?tenant=other", "").foreach { other =>
      assertEquals(called(assert(store.remove(EmbeddingRemoveOptions(other), Json.obj()).awaitf(10.seconds).isLeft, other)), Seq.empty)
    }
  }

  private val asked = new ConcurrentLinkedQueue[String]()
  private val (tokenPort, _) = createTestServerWithRoutes("outgoing-tokens", routes => routes
    .post("/token", (req, response) => req.receive().aggregate().asString().flatMap { body =>
      val secret = body.split("&").map(_.split("=", 2)).collectFirst { case Array("client_secret", s) => s }.getOrElse("")
      asked.add(secret)
      if (secret == "wrong") response.status(401).sendString(Mono.just(Json.obj("error" -> "invalid_client").stringify)).`then`()
      else response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj("access_token" -> s"token-${asked.size()}", "expires_in" -> 3600).stringify)).`then`()
    })
  )

  test("a connector to an agent uses the token it got with its own credentials") {
    def connector(id: String, secret: String, tls: NgTlsConfig = NgTlsConfig()) = A2AConnector(id = id, name = id, url = "http://localhost", tls = tls, authentication = A2AConnectorAuth(
      kind = "oauth2_client_credentials", tokenUrl = s"http://localhost:$tokenPort/token".some, clientId = "a-client".some, clientSecret = secret.some, scope = "agents".some))
    def headers(c: A2AConnector) = c.resolveHeaders().awaitf(10.seconds).toMap.get("Authorization")
    assertEquals(headers(connector("one", "right")), Some("Bearer token-1"))
    assertEquals(headers(connector("one", "right")), Some("Bearer token-1"), "kept for the next calls")
    assertEquals(headers(connector("two", "wrong")), None)
    assertEquals(headers(connector("one", "wrong")), None)
    assertEquals(headers(connector("two", "right")), Some("Bearer token-4"))
    assertEquals(headers(connector("one", "right", NgTlsConfig(trustAll = true))), Some("Bearer token-5"))
    assertEquals(headers(connector("one", "right")), Some("Bearer token-1"))
    assertEquals(asked.size(), 5)
  }

  private val sent = new AtomicLong(0L)
  private val chunk = "x" * 10000
  private val (docPort, _) = createTestServer("outgoing-docs", (req, response) => {
    def redirect(to: String) = response.status(302).addHeader("Location", to).send()
    req.uri() match {
      case "/docs"          => redirect("/docs/")
      case "/docs/"         => response.status(200).addHeader("Content-Type", "text/html; charset=utf-8").sendString(Mono.just("<html><script>no()</script><p>été</p></html>"))
      case "/text"          => response.status(200).addHeader("Content-Type", "text/markdown").sendString(Mono.just("# é"))
      case "/other-site"    => redirect("https://maif.github.io/docs/")
      case "/elsewhere"     => redirect("https://example.com/docs/")
      case "/inside"        => redirect("http://127.0.0.1/docs/")
      case "/not-https"     => redirect("http://www.otoroshi.io/docs/")
      case "/loop"          => redirect("/loop")
      case "/nowhere"       => response.status(302).send()
      case "/huge"          => response.status(200).addHeader("Content-Type", "text/plain").sendString(Flux.range(0, 20000).map[String](_ => { sent.addAndGet(chunk.length.toLong); chunk }))
      case _                => response.status(404).send()
    }
  })

  // the pages asked for, on the server of the suite
  private def page(url: String): (FetchResult, Seq[String]) = {
    val urls = new ConcurrentLinkedQueue[String]()
    val result = DocResource.fetchWith(url) { u =>
      urls.add(u)
      env.Ws.url(s"http://localhost:$docPort${new URI(u).getPath}").withFollowRedirects(false).withRequestTimeout(20.seconds).withMethod("GET").stream()
    }.awaitf(30.seconds)
    (result, urls.asScala.toSeq)
  }

  test("a page of the documentation is read where it is, on the documentation sites only") {
    assertEquals(page("https://www.otoroshi.io/docs"), (FetchResult.Ok("été"), Seq("https://www.otoroshi.io/docs", "https://www.otoroshi.io/docs/")))
    assertEquals(page("https://www.otoroshi.io/text")._1, FetchResult.Ok("# é"))
    assertEquals(page("https://www.otoroshi.io/other-site"), (FetchResult.Ok("été"), Seq("https://www.otoroshi.io/other-site", "https://maif.github.io/docs/")))
    // never called
    assertEquals(page("https://www.otoroshi.io/elsewhere"), (FetchResult.NotAllowed("example.com"), Seq("https://www.otoroshi.io/elsewhere")))
    Seq("inside", "not-https").foreach { path =>
      val (result, urls) = page(s"https://www.otoroshi.io/$path")
      assert(result.isInstanceOf[FetchResult.InvalidUrl], s"$path: $result")
      assertEquals(urls.size, 1, path)
    }
    assertEquals(page("https://example.com/docs/"), (FetchResult.NotAllowed("example.com"), Seq.empty))
    val (looping, urls) = page("https://www.otoroshi.io/loop")
    assert(looping.isInstanceOf[FetchResult.Failed], looping.toString)
    assertEquals(urls.size, 1 + DocResource.maxRedirects)
    Seq("nowhere", "missing").foreach(path => assert(page(s"https://www.otoroshi.io/$path")._1.isInstanceOf[FetchResult.Failed], path))
  }

  test("a page of the documentation is not read further than what is kept") {
    page("https://www.otoroshi.io/huge")._1 match {
      case FetchResult.Ok(content) => assertEquals(content.length, DocResource.maxHtmlBytes)
      case other => fail(other.toString)
    }
    await(1.second)
    val total = 20000L * chunk.length
    assert(sent.get() < total / 2, s"${sent.get()} bytes sent out of $total")
  }

  private val named = new ConcurrentLinkedQueue[String]()
  private val (namesPort, _) = createTestServer("outgoing-names", (req, response) => req.receive().aggregate().asString().defaultIfEmpty("").flatMap { _ =>
    named.add(req.uri())
    response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj("text" -> "ok", "output" -> Json.arr(), "answers" -> Json.obj()).stringify)).`then`()
  })

  // the url called, if any, and the answer
  private def naming(f: => scala.concurrent.Future[Either[JsValue, ?]]): (Seq[String], Either[JsValue, ?]) = {
    named.clear()
    val result = f.awaitf(10.seconds)
    (named.asScala.toSeq, result)
  }

  private def statusOf(err: NgProxyEngineError): Int = err match {
    case NgProxyEngineError.NgResultProxyEngineError(result) => result.header.status
    case other => fail(other.toString)
  }

  test("a model or a voice is a name in the url of its provider") {
    given ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    val base = s"http://localhost:$namesPort"
    val bytes = "file".byteString
    val hive = new HiveImageModelClient(new HiveApi(base, "token", env = env), HiveImageModelClientOptions.fromJson(Json.obj()), "hive")
    val eleven = new ElevenLabsAudioModelClient(new ElevenLabsApi(base, "token", env = env), ElevenLabsAudioModelClientTtsOptions.fromJson(Json.obj()), ElevenLabsAudioModelClientSttOptions.fromJson(Json.obj()), "eleven")
    val alpha = new AlphaEdgeApi(base, "token", env = env)
    val alphaAudio = new AlphaEdgeAudioModelClient(alpha, AlphaEdgeAudioModelClientSttOptions.fromJson(Json.obj()), "alpha")
    val alphaOcr = new AlphaEdgeOcrModelClient(alpha, AlphaEdgeOcrModelClientOptions.fromJson(Json.obj()), "alpha")
    val alphaChat = new AlphaEdgeChatClient(alpha, AlphaEdgeChatClientOptions.fromJson(Json.obj()), "alpha")
    val cloudflare = new CloudflareDecisionModelClient(new SystemOneApi("token", 10.seconds, "Cloudflare", env = env), base, "acc", DecisionModelClientOptions.fromJson(Json.obj()))
    val document = ChatPrompt(Seq(InputChatMessage("user", Seq(ChatMessageContent.ImageContent("image/png", None, bytes.some)), None, None, Json.obj())))

    def image(model: String) = naming(hive.generate(ImageModelClientGenerationInputOptions("a cat", model = model.some), Json.obj(), TypedMap.empty))
    def speech(voice: String, format: String = "mp3_44100_128") = naming(eleven.textToSpeech(AudioModelClientTextToSpeechInputOptions("hello", voice = voice.some, responseFormat = format.some), Json.obj(), TypedMap.empty))
    def transcript(model: String) = naming(alphaAudio.speechToText(AudioModelClientSpeechToTextInputOptions(Source.single(bytes), "a.wav".some, "audio/wav", bytes.size, model = model.some), Json.obj(), TypedMap.empty))
    def ocr(model: String) = naming(alphaOcr.ocr(OcrModelClientInputOptions(bytes = bytes.some, model = model.some), Json.obj(), TypedMap.empty))
    def chat(model: String) = naming(alphaChat.call(document, TypedMap.empty, Json.obj("model" -> model)))
    def decision(model: String) = naming(cloudflare.decide(DecisionModelClientInputOptions(JsString("s"), Json.obj(), model = model.some), Json.obj("state" -> "s", "questions" -> Json.obj()), TypedMap.empty))

    // the names of these two are paths
    assertEquals(image("black-forest-labs/flux-schnell")._1, Seq("/black-forest-labs/flux-schnell"))
    assertEquals(decision("@cf/cloudflare/clef-flash")._1, Seq("/accounts/acc/ai/run/@cf/cloudflare/clef-flash"))
    assertEquals(speech("21m00Tcm4TlvDq8ikWAM")._1, Seq("/v1/text-to-speech/21m00Tcm4TlvDq8ikWAM?output_format=mp3_44100_128"))
    assertEquals(speech("voice", "mp3&other=1#x")._1, Seq("/v1/text-to-speech/voice?output_format=mp3%26other%3D1%23x"))
    assertEquals(transcript("speech_v1.2")._1, Seq("/models/speech_v1.2/transcript"))
    assertEquals(transcript("team/speech")._1, Seq("/models/team%2Fspeech/transcript"))
    assertEquals(ocr("ocr:v1")._1, Seq("/models/ocr:v1/ocr"))
    assertEquals(chat("ocr:v1")._1, Seq("/models/ocr:v1/ocr"))

    Seq("", " ", ".", "..", "a/../b", "../models", "a//b", "/a", "a/", "a?b=1", "a#b", "a%2e", "a b", "a\\b", "é").foreach { name =>
      Seq("image" -> image(name), "speech" -> speech(name), "transcript" -> transcript(name), "ocr" -> ocr(name)).foreach { case (kind, (urls, answer)) =>
        assertEquals(urls, Seq.empty, s"$kind '$name'")
        assertEquals(answer.left.toOption.map(err => statusOf(ModelErrorResults.of(err))), Some(400), s"$kind '$name'")
      }
      val (chatUrls, chatAnswer) = chat(name)
      assertEquals(chatUrls, Seq.empty, s"chat '$name'")
      assertEquals(chatAnswer.left.toOption.map(err => statusOf(ChatErrorResults.openai(err))), Some(400), s"chat '$name'")
      val (decisionUrls, decisionAnswer) = decision(name)
      assertEquals(decisionUrls, Seq.empty, s"decision '$name'")
      assertEquals(decisionAnswer.left.toOption.flatMap(_.select("status").asOpt[Int]), Some(400), s"decision '$name'")
    }
    // a call that failed is still one
    assertEquals(statusOf(ModelErrorResults.of(Json.obj("error" -> "Bad response"))), 500)
  }

  private val documents = new ConcurrentLinkedQueue[String]()
  private val uploaded = new ConcurrentLinkedQueue[String]()
  private val (documentsPort, _) = createTestServer("outgoing-documents", (req, response) => req.receive().aggregate().asString().defaultIfEmpty("").flatMap { body =>
    if (req.uri().startsWith("/models/")) {
      uploaded.add(body)
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj("text" -> "read").stringify)).`then`()
    } else {
      documents.add(req.uri())
      req.uri() match {
        case "/scan.png"    => response.status(200).addHeader("Content-Type", "image/png").sendString(Mono.just("a scan")).`then`()
        case "/large.png"   => response.status(200).addHeader("Content-Type", "image/png").sendString(Flux.range(0, 100).map[String](_ => "a" * 100)).`then`()
        case "/moved.png"   => response.status(302).addHeader("Location", "/scan.png").send()
        case "/outside.png" => response.status(302).addHeader("Location", s"http://localhost:${req.hostPort()}/scan.png").send()
        case _              => response.status(404).sendString(Mono.just("not a scan")).`then`()
      }
    }
  })

  test("the document of an ocr is fetched from a public address, or from a host of its model") {
    given ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    val api = new AlphaEdgeApi(s"http://localhost:$documentsPort", "token", env = env)
    // the documents that were asked, the ones that were sent, and the answer
    def reading(options: JsObject, url: String): Seq[(Seq[String], Seq[String], Either[JsValue, String])] = {
      val model = new AlphaEdgeOcrModelClient(api, AlphaEdgeOcrModelClientOptions.fromJson(options), "ocr")
      val chat = new AlphaEdgeChatClient(api, AlphaEdgeChatClientOptions.fromJson(options), "chat")
      val prompt = ChatPrompt(Seq(InputChatMessage("user", Seq(ChatMessageContent.ImageContent("image/png", Some(url), None)), None, None, Json.obj())))
      Seq(
        () => model.ocr(OcrModelClientInputOptions(url = url.some), Json.obj(), TypedMap.empty).map(_.map(_ => "read")),
        // the options of a request do not replace the ones of the provider
        () => chat.call(prompt, TypedMap.empty, Json.obj("allowed_hosts" -> Json.arr("*"), "max_document_size" -> 1000000)).map(_.map(_.headGeneration.message.content)),
      ).map { call =>
        documents.clear()
        uploaded.clear()
        val answer = call().awaitf(20.seconds)
        (documents.asScala.toSeq, uploaded.asScala.toSeq, answer)
      }
    }
    val allowed = Json.obj("allowed_hosts" -> Json.arr("127.0.0.1"), "max_document_size" -> 5000)
    val base = s"http://127.0.0.1:$documentsPort"
    Seq("/scan.png" -> Seq("/scan.png"), "/moved.png" -> Seq("/moved.png", "/scan.png")).foreach { case (path, asked) =>
      reading(allowed, base + path).foreach { case (urls, sent, answer) =>
        assertEquals(urls, asked)
        assert(sent.size == 1 && sent.head.contains("a scan"), sent.toString)
        assertEquals(answer, Right("read"))
      }
    }
    Seq(
      (Json.obj(), "/scan.png", Seq.empty, "no public address"),
      (allowed, "/outside.png", Seq("/outside.png"), "no public address"),
      (allowed, "/large.png", Seq("/large.png"), "exceeds max size"),
      (allowed, "/missing.png", Seq("/missing.png"), "404"),
    ).foreach { case (options, path, asked, reason) =>
      reading(options, base + path).foreach { case (urls, sent, answer) =>
        assertEquals(urls, asked, path)
        assertEquals(sent, Seq.empty, path)
        assert(answer.left.toOption.exists(_.stringify.contains(reason)), s"$path: $answer")
      }
    }
  }

  private case class Notified(uri: String, host: String, authorization: Option[String], contentType: Option[String], body: String)
  private val notified = new ConcurrentLinkedQueue[Notified]()
  private val asks = new AtomicLong(0L)
  private val (hooksPort, _) = createTestServer("outgoing-hooks", (req, response) => req.receive().aggregate().asString().defaultIfEmpty("").flatMap { body =>
    def header(name: String) = Option(req.requestHeaders().get(name))
    if (req.uri() == "/v1/chat/completions") {
      asks.incrementAndGet()
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
        "id" -> "chatcmpl-1", "object" -> "chat.completion", "created" -> 1700000000, "model" -> "a-model",
        "choices" -> Json.arr(Json.obj("index" -> 0, "finish_reason" -> "stop", "message" -> Json.obj("role" -> "assistant", "content" -> "forty two"))),
        "usage" -> Json.obj("prompt_tokens" -> 1, "completion_tokens" -> 1, "total_tokens" -> 2),
      ).stringify)).`then`()
    } else {
      notified.add(Notified(req.uri(), header("Host").getOrElse(""), header("Authorization"), header("Content-Type"), body))
      if (req.uri() == "/moved") response.status(307).addHeader("Location", "/elsewhere").send()
      else response.status(204).send()
    }
  })

  private def notifications(f: => Any): Seq[Notified] = { notified.clear(); f; await(500.millis); notified.asScala.toSeq }

  private def addresses(literals: String*): Seq[InetAddress] = literals.map(InetAddress.getByName)

  test("a public address is one of the internet") {
    Seq("8.8.8.8", "100.63.0.1", "100.128.0.1", "172.15.0.1", "172.32.0.1", "192.169.0.1", "2a00:1450:4007::1", "2606:4700::1111", "64:ff9b::808:808", "::ffff:8.8.8.8").foreach { a =>
      assert(PublicAddresses.isPublic(InetAddress.getByName(a)), a)
    }
    Seq("127.0.0.1", "127.8.8.8", "0.0.0.0", "0.1.2.3", "10.1.2.3", "172.16.0.1", "172.31.255.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "100.127.0.1",
      "192.0.0.8", "198.18.0.1", "224.0.0.1", "240.0.0.1", "255.255.255.255",
      "::", "::1", "::7f00:1", "fe80::1", "fec0::1", "fc00::1", "fd12::1", "ff02::1", "2002:7f00:1::", "2001::1", "64:ff9b::7f00:1", "64:ff9b::a00:1", "64:ff9b:1::1",
      "::ffff:127.0.0.1", "::ffff:10.0.0.1").foreach { a =>
      assert(!PublicAddresses.isPublic(InetAddress.getByName(a)), a)
    }
  }

  test("a push notification goes to a public https url, or to a host of the server") {
    given ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    val asked = new ConcurrentLinkedQueue[String]()
    def destination(url: String, allowed: Seq[String] = Seq.empty, found: Seq[InetAddress] = addresses("8.8.8.8")) =
      PublicUrls.destinationOf(url, allowed, httpsOnly = true, host => { asked.add(host); found }).awaitf(10.seconds)

    assertEquals(destination("https://hooks.example.com/done?a=1"), Right(PublicUrls.Destination(new URI("https://hooks.example.com/done?a=1"), addresses("8.8.8.8").headOption)))
    assertEquals(asked.asScala.toSeq, Seq("hooks.example.com"))
    Seq(Seq.empty, addresses("10.0.0.1"), addresses("8.8.8.8", "10.0.0.1"), addresses("::1")).foreach { found =>
      assert(destination("https://hooks.example.com/", found = found).isLeft, found.toString)
    }
    Seq("127.0.0.1", "[::1]", "2130706433", "localhost", "169.254.169.254").foreach { host =>
      assert(PublicUrls.destinationOf(s"https://$host/", Seq.empty).awaitf(10.seconds).isLeft, host)
    }
    asked.clear()
    Seq("http://hooks.example.com/", "ftp://hooks.example.com/", "file:///etc/hosts", "hooks.example.com", "/done", "", "https://", "https://a b/").foreach { url =>
      assert(destination(url).isLeft, url)
      assert(A2APush.refusalOf(url, Seq.empty).isDefined, url)
    }
    // the hosts of the server are taken as they are
    Seq("http://hooks.internal/", "https://HOOKS.internal:8443/", "http://a.jobs.internal/").foreach { url =>
      assertEquals(destination(url, Seq("Hooks.internal", "*.jobs.internal")), Right(PublicUrls.Destination(new URI(url), None)), url)
    }
    Seq("http://jobs.internal/", "http://hooks.internal.example.com/", "ftp://hooks.internal/", "http://hooks.internal@other.internal/").foreach { url =>
      assert(destination(url, Seq("hooks.internal", "*.jobs.internal")).isLeft, url)
    }
    assertEquals(asked.size(), 0)
  }

  test("a url that does not have to be in https leads to a public address too") {
    given ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    def destination(url: String, found: Seq[InetAddress] = addresses("8.8.8.8")) = PublicUrls.destinationOf(url, Seq.empty, resolve = _ => found).awaitf(10.seconds)
    Seq(
      "http://docs.example.com/a.pdf" -> "http://docs.example.com/a.pdf",
      " https://docs.example.com/a b.pdf?q={x}|\"y\" " -> "https://docs.example.com/a%20b.pdf?q=%7Bx%7D%7C%22y%22",
      "http://docs.example.com/%C3%A9t%C3%A9.pdf" -> "http://docs.example.com/%C3%A9t%C3%A9.pdf",
      "http://docs.example.com/été.pdf" -> "http://docs.example.com/%C3%A9t%C3%A9.pdf",
    ).foreach { case (url, called) =>
      assertEquals(destination(url).toOption.map(d => (d.uri.toASCIIString, d.address)), Some((called, addresses("8.8.8.8").headOption)), url)
      assert(destination(url, addresses("10.0.0.1")).isLeft, url)
    }
    // the same answer for a name of the network and for a name that does not exist
    assertEquals(destination("http://docs.internal/", addresses("10.0.0.1")), destination("http://docs.internal/", Seq.empty))
    assert(destination("http://docs.example.com\\@docs.internal/", addresses("10.0.0.1")).isLeft)
    Seq("ftp://docs.example.com/", "file:///etc/hosts", "docs.example.com", "").foreach(url => assert(destination(url).isLeft, url))
  }

  test("a push notification is sent to the address that was checked, without going further") {
    given ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    // a name that leads nowhere: only the address is used
    val sent = notifications(assertEquals(
      A2APush.send(PublicUrls.Destination(new URI(s"http://hooks.example.invalid:$hooksPort/done?a=1"), addresses("127.0.0.1").headOption), Seq("Content-Type" -> "application/a2a+json", "Authorization" -> "Bearer t"), Json.obj("a" -> 1), 10.seconds).awaitf(15.seconds), 204))
    assertEquals(sent, Seq(Notified("/done?a=1", s"hooks.example.invalid:$hooksPort", "Bearer t".some, "application/a2a+json".some, """{"a":1}""")))

    def push(url: String, allowed: Seq[String]) = notifications(
      A2APush.push(A2APushConfig("id", "task", url, authentication = AuthenticationInfo("Bearer", "t".some).some), Json.obj("a" -> 1), allowed).awaitf(15.seconds)).map(n => (n.uri, n.authorization))
    assertEquals(push(s"http://localhost:$hooksPort/done", Seq("localhost")), Seq("/done" -> "Bearer t".some))
    assertEquals(push(s"http://localhost:$hooksPort/moved", Seq("localhost")), Seq("/moved" -> "Bearer t".some))
    assertEquals(push(s"http://localhost:$hooksPort/done", Seq.empty), Seq.empty)
    assertEquals(push(s"https://localhost:$hooksPort/done", Seq.empty), Seq.empty)
  }

  test("the clients of an a2a server are told when they can not be notified") {
    val provider = AiProvider(id = s"provider_${UUID.randomUUID()}", name = "hooks", provider = "openai",
      connection = Json.obj("base_url" -> s"http://localhost:$hooksPort/v1", "token" -> "sk-test", "timeout" -> 10000), options = Json.obj("model" -> "a-model"))
    def server(name: String, allowed: Seq[String]) = A2AServer(id = s"a2a-server_$name", name = name,
      agentCard = A2AServerCard(capabilities = AgentCapabilities(streaming = true, pushNotifications = true)),
      backend = A2AServerBackend(agent = Json.obj("name" -> "agent", "description" -> "", "instructions" -> Json.arr("answer"), "provider" -> provider.id).some),
      pushAllowedHosts = allowed)
    def route(server: A2AServer) = NgRoute(
      location = EntityLocation.default, id = s"route_${server.id}", name = server.name, description = "", tags = Seq.empty, metadata = Map.empty,
      enabled = true, debugFlow = false, capture = false, exportReporting = false,
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"${server.name}.oto.tools"))),
      backend = NgBackend.empty.copy(targets = Seq(NgTarget.default)),
      plugins = NgPlugins(Seq(NgPluginInstance(plugin = s"cp:${classOf[A2AServerPlugin].getName}", config = NgPluginInstanceConfig(Json.obj("ref" -> server.id))))),
    )
    val closed = server("a2a-closed", Seq.empty)
    val open = server("a2a-open", Seq("localhost"))
    val routes = client.forEntity("proxy.otoroshi.io", "v1", "routes")
    assert(client.forLlmEntity("providers").upsertEntity(provider).awaitf(10.seconds).createdOrUpdated)
    Seq(closed, open).foreach { s =>
      assert(client.forLlmEntity("a2a-servers").upsertEntity(s).awaitf(10.seconds).createdOrUpdated)
      assert(routes.upsertEntity(route(s)).awaitf(10.seconds).createdOrUpdated)
    }
    await(3.seconds)

    def rpc(server: A2AServer, method: String, params: JsObject) =
      client.call("POST", s"http://${server.name}.oto.tools:$port/", Map("Content-Type" -> "application/json"), Json.obj("jsonrpc" -> "2.0", "id" -> 1, "method" -> method, "params" -> params).some).awaitf(20.seconds).json
    val url = s"http://localhost:$hooksPort/done"
    def message(url: Option[String]) = Json.obj("message" -> Json.obj("messageId" -> "m", "role" -> "ROLE_USER", "parts" -> Json.arr(Json.obj("text" -> "what is it?")))) ++
      url.map(u => Json.obj("configuration" -> Json.obj("taskPushNotificationConfig" -> Json.obj("url" -> u)))).getOrElse(Json.obj())

    // before the agent is asked anything
    Seq("SendMessage", "SendStreamingMessage").foreach { method =>
      assertEquals(rpc(closed, method, message(url.some)).at("error.code").asOpt[Int], A2AErrors.InvalidParams.some, method)
    }
    assertEquals(asks.get(), 0L)
    assertEquals(rpc(closed, "CreateTaskPushNotificationConfig", Json.obj("taskId" -> "t", "url" -> url)).at("error.code").asOpt[Int], A2AErrors.InvalidParams.some)
    def task(server: A2AServer) = {
      val answer = rpc(server, "SendMessage", message(None))
      assertEquals(answer.at("result.task.status.state").asOpt[String], "TASK_STATE_COMPLETED".some)
      answer.at("result.task.id").asString
    }
    assertEquals(rpc(closed, "CreateTaskPushNotificationConfig", Json.obj("taskId" -> task(closed), "url" -> "https://hooks.example.com/")).at("result.url").asOpt[String], "https://hooks.example.com/".some)

    assertEquals(rpc(open, "CreateTaskPushNotificationConfig", Json.obj("taskId" -> task(open), "url" -> url)).at("result.url").asOpt[String], url.some)
    val sent = notifications(assertEquals(rpc(open, "SendMessage", message(url.some)).at("result.task.status.state").asOpt[String], "TASK_STATE_COMPLETED".some))
    assertEquals(sent.map(_.uri), Seq("/done"))
    assert(sent.head.body.contains("forty two"), sent.head.body)
  }

  private val specSent = new AtomicLong(0L)
  private val spec = Json.obj("openapi" -> "3.0.0", "servers" -> Json.arr(Json.obj("url" -> "https://api.example.com")),
    "paths" -> Json.obj("/pets" -> Json.obj("get" -> Json.obj("operationId" -> "listPets", "summary" -> "les bêtes")))).stringify
  private val (specPort, _) = createTestServer("outgoing-specs", (req, response) => req.uri() match {
    case "/spec.json" => response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(spec))
    case _ => response.status(200).addHeader("Content-Type", "application/json").sendString(Flux.range(0, 10000).map[String](_ => { specSent.addAndGet(chunk.length.toLong); chunk }))
  })

  test("an openapi document is not read further than its limit") {
    def tools(path: String) = new OpenApiMcpClient(McpConnector(id = s"spec-$path", enabled = true, name = path,
      transport = McpConnectorTransport(McpConnectorTransportKind.Openapi, Json.obj("spec_url" -> s"http://localhost:$specPort/$path", "timeout" -> 20000))), env, env.otoroshiExecutionContext).listTools().asScala.toSeq
    assertEquals(tools("spec.json").map(t => (t.name(), t.description())), Seq("listPets" -> "les bêtes\nHTTP GET /pets"))
    assertEquals(tools("huge.json"), Seq.empty)
    await(1.second)
    assert(specSent.get() < 10000L * chunk.length / 2, s"${specSent.get()} bytes sent")
  }
}
