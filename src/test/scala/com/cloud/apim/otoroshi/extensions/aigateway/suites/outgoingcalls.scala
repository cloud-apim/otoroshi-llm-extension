package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.assistant.logic.DocResource
import com.cloud.apim.otoroshi.extensions.aigateway.assistant.logic.DocResource.FetchResult
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{A2AConnector, A2AConnectorAuth}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.{ElasticsearchEmbeddingStoreClient, OpenSearchEmbeddingStoreClient, WeaviateEmbeddingStoreClient}
import com.cloud.apim.otoroshi.extensions.aigateway.{Embedding, EmbeddingAddOptions, EmbeddingRemoveOptions, EmbeddingStoreClient, LlmExtensionOneOtoroshiServerPerSuite}
import otoroshi.env.Env
import otoroshi.next.models.NgTlsConfig
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.Json
import reactor.core.publisher.{Flux, Mono}

import java.net.URI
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
}
