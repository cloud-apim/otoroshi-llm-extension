package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import io.netty.handler.ssl.util.InsecureTrustManagerFactory
import io.netty.handler.ssl.{ClientAuth, SslContextBuilder}
import otoroshi.env.Env
import otoroshi.models.EntityLocation
import otoroshi.next.models.*
import otoroshi.ssl.pki.models.{GenCertResponse, GenCsrQuery}
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.MarkdownAcceptPlugin
import play.api.libs.json.Json
import play.api.libs.ws.WSResponse
import reactor.core.publisher.Mono
import reactor.netty.http.server.{HttpServer, HttpServerRequest, HttpServerResponse}

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

// The markdown version of a page is asked to the backend the way otoroshi sends it any other request
class LlmsTxtSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  given env: Env = otoroshi.env

  // the headers the backend was sent for the page, then for its markdown version
  val received = new AtomicReference[Map[String, Map[String, String]]](Map.empty)

  def serve(request: HttpServerRequest, response: HttpServerResponse): org.reactivestreams.Publisher[Void] = {
    received.updateAndGet(_ + (request.uri() -> request.requestHeaders().asScala.map(e => e.getKey.toLowerCase -> e.getValue).toMap))
    request.uri() match {
      case "/page" => response.status(200).addHeader("Content-Type", "text/html").sendString(Mono.just("<h1>page</h1>"))
      case "/page.md" => response.status(200).addHeader("Content-Type", "text/markdown").sendString(Mono.just("# page"))
      case _ => response.status(404).send()
    }
  }

  val (plainPort, _) = createTestServer("llmstxt-backend", serve)

  def selfSigned(host: String): GenCertResponse =
    env.pki.genSelfSignedCert(GenCsrQuery(hosts = Seq(host), subject = Some(s"CN=$host"))).awaitf(30.seconds).toOption.get

  lazy val clientCert = selfSigned("client.oto.tools")

  // only answers to the clients that have a certificate
  lazy val tlsPort: Int = {
    val server = selfSigned("127.0.0.1")
    val context = SslContextBuilder.forServer(server.key, server.cert).clientAuth(ClientAuth.REQUIRE).trustManager(InsecureTrustManagerFactory.INSTANCE).build()
    val tlsPort = freePort
    HttpServer.create().host("0.0.0.0").port(tlsPort).secure(spec => spec.sslContext(context)).handle((req, res) => serve(req, res)).bindNow()
    tlsPort
  }

  def route(name: String, target: NgTarget): NgRoute = NgRoute(
    location = EntityLocation.default,
    id = s"route_llmstxt_$name",
    name = s"llmstxt $name",
    description = "",
    tags = Seq.empty,
    metadata = Map.empty,
    enabled = true,
    debugFlow = false,
    capture = false,
    exportReporting = false,
    frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"llmstxt-$name.oto.tools"))),
    backend = NgBackend.empty.copy(targets = Seq(target)),
    plugins = NgPlugins(Seq(NgPluginInstance(plugin = s"cp:${classOf[MarkdownAcceptPlugin].getName}", config = NgPluginInstanceConfig(Json.obj("cachingEnabled" -> false))))),
  )

  def get(name: String, headers: (String, String)*): WSResponse =
    client.call("GET", s"http://llmstxt-$name.oto.tools:$port/page", headers.toMap, None).awaitf(10.seconds)

  override def beforeAll(): Unit = {
    super.beforeAll()
    val cert = clientCert.toCert.copy(id = "cert_llmstxt_client", name = "llmstxt client")
    env.datastores.certificatesDataStore.set(cert).awaitf(10.seconds)
    val plain = NgTarget.default.copy(hostname = "127.0.0.1", port = plainPort, tls = false)
    val tls = plain.copy(port = tlsPort, tls = true, tlsConfig = NgTlsConfig(certs = Seq(cert.id), enabled = true, trustAll = true))
    Seq(route("plain", plain), route("tls", tls)).foreach(r => client.forEntity("proxy.otoroshi.io", "v1", "routes").upsertEntity(r).awaitf(10.seconds))
    await(8.seconds)
  }

  val markdown = "Accept" -> "text/markdown"

  test("the backend is sent the cookies of its own, not the ones of the otoroshi sessions") {
    val sessions = Seq("oto-papps-1234", env.privateAppsSessionManager.cookieName, env.httpConfiguration.session.cookieName).map(name => s"$name=session")
    def cookies(sent: Seq[String]): Option[Set[String]] = {
      received.set(Map.empty)
      assertEquals(get("plain", markdown, "Cookie" -> sent.mkString("; ")).body, "# page")
      received.get()("/page.md").get("cookie").map(_.split(";").map(_.trim).toSet)
    }
    assertEquals(cookies("theme=dark" +: sessions :+ "lang=fr"), Some(Set("theme=dark", "lang=fr")))
    assertEquals(cookies(sessions), None)
  }

  test("the headers are the ones otoroshi sends for the page, without those of the connection") {
    val headers = Seq("X-Custom" -> "value", "Proxy-Authorization" -> "Basic abc", "Keep-Alive" -> "timeout=5", "TE" -> "trailers")
    get("plain", headers*)
    get("plain", (headers :+ markdown)*)
    val (page, variant) = (received.get()("/page"), received.get()("/page.md"))
    assertEquals(variant.get("x-custom"), Some("value"))
    assertEquals(variant.get("host"), page.get("host"))
    Seq("proxy-authorization", "keep-alive", "te").foreach(name => assertEquals(variant.get(name), None, name))
  }

  test("the tls settings of the target are used") {
    assertEquals(get("tls").body, "<h1>page</h1>")
    assertEquals(get("tls", markdown).body, "# page")
  }
}
