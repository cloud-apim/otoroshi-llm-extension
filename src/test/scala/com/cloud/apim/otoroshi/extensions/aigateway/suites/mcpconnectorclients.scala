package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.entities.*
import com.cloud.apim.otoroshi.extensions.aigateway.mcp.{McpClientKey, McpClientPools}
import dev.langchain4j.mcp.client.McpClient
import otoroshi.env.Env
import otoroshi.models.ApiKey
import otoroshi.plugins.Keys
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{McpOAuthFilterUtils, McpProxyEndpointConfig, McpProxyLogic}
import play.api.libs.json.*
import reactor.core.publisher.{Flux, Mono, Sinks}
import reactor.netty.http.server.{HttpServerRequest, HttpServerResponse}

import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.{ConcurrentHashMap, Executors}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*
import scala.util.Try

// The clients a connector keeps from a call to the next one, over each transport: who they are made for, and until when.
class McpConnectorClientsSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  private given env: Env = otoroshi.env

  // the calls made at the same time, that wait for their answer
  private val threads = ExecutionContext.fromExecutorService(Executors.newFixedThreadPool(40))

  private val transports = Seq("http", "http_2026_07_28", "http_langchain", "sse", "ws", "stdio")

  // what a connection was opened with, by its id
  private val opened = new ConcurrentHashMap[String, String]()
  private val sockets = new AtomicInteger(0)

  private def caller(request: HttpServerRequest): String =
    Seq("Authorization", "X-Request-Id").flatMap(h => Option(request.requestHeaders().get(h))).mkString(" ")
  private def open(request: HttpServerRequest): String = {
    val id = UUID.randomUUID().toString
    opened.put(id, caller(request))
    id
  }

  // the answer of a server whose only tool says who its connection was opened for, and which one it is
  private def answer(message: JsValue, connection: String): Option[JsObject] = {
    val result = message.select("method").asString match {
      case "initialize"      => Some(Json.obj("protocolVersion" -> "2025-11-25", "capabilities" -> Json.obj("tools" -> Json.obj()), "serverInfo" -> Json.obj("name" -> "who", "version" -> "1")))
      case "server/discover" => Some(Json.obj("supportedVersions" -> Json.arr("2026-07-28"), "capabilities" -> Json.obj("tools" -> Json.obj())))
      case "ping"            => Some(Json.obj())
      case "tools/list"      => Some(Json.obj("tools" -> Json.arr(Json.obj("name" -> "whoami", "description" -> "who calls", "inputSchema" -> Json.obj("type" -> "object", "properties" -> Json.obj())))))
      case "tools/call"      => Some(Json.obj("content" -> Json.arr(Json.obj("type" -> "text", "text" -> s"${opened.get(connection)}|$connection"))))
      case _                 => None
    }
    result.map(r => Json.obj("jsonrpc" -> "2.0", "id" -> (message \ "id").as[JsValue], "result" -> r))
  }

  private def json(response: HttpServerResponse, message: Option[JsObject]) = message match {
    case None    => response.status(202).send()
    case Some(m) => response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(m.stringify)).`then`()
  }

  private val streams = new ConcurrentHashMap[String, Sinks.Many[String]]()

  private val (serverPort, _) = createTestServerWithRoutes("mcp-connector-clients", routes => routes
    // streamable http: a session is opened by `initialize`
    .post("/session", (request, response) => request.receive().aggregate().asString().flatMap { body =>
      val message = Json.parse(body)
      val session = if (message.select("method").asString == "initialize") open(request) else request.requestHeaders().get("Mcp-Session-Id")
      json(response.addHeader("Mcp-Session-Id", session), answer(message, session))
    })
    // without a session, a connection is only told by who opened it
    .post("/stateless", (request, response) => request.receive().aggregate().asString().flatMap { body =>
      val who = caller(request)
      opened.put(who, who)
      json(response, answer(Json.parse(body), who))
    })
    .get("/sse", (request, response) => {
      val id = open(request)
      val stream = Sinks.many().unicast().onBackpressureBuffer[String]()
      streams.put(id, stream)
      stream.tryEmitNext(s"event: endpoint\ndata: /messages/$id\n\n")
      response.sse().sendString(stream.asFlux())
    })
    .post("/messages/{id}", (request, response) => request.receive().aggregate().asString().flatMap { body =>
      val id = request.param("id")
      answer(Json.parse(body), id).foreach(m => streams.get(id).tryEmitNext(s"event: message\ndata: ${m.stringify}\n\n"))
      response.status(202).send()
    })
    .ws("/ws", (in, out) => {
      val id = UUID.randomUUID().toString
      opened.put(id, Option(in.headers().get("Authorization")).getOrElse(""))
      sockets.incrementAndGet()
      val answers: Flux[String] = in.receive().asString().flatMap(text => Mono.justOrEmpty[String](answer(Json.parse(text), id).map(_.stringify).orNull))
        .doFinally(_ => sockets.decrementAndGet())
      out.sendString(answers)
    })
  )

  // the same server as a program: the caller is in its environment, and its process is the connection
  private val program =
    """while read -r line; do
      |  id=$(printf '%s' "$line" | sed -n 's/.*"id" *: *\([0-9]*\).*/\1/p')
      |  case "$line" in
      |    *'"initialize"'*) result='{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"who","version":"1"}}' ;;
      |    *'"tools/list"'*) result='{"tools":[{"name":"whoami","description":"who calls","inputSchema":{"type":"object","properties":{}}}]}' ;;
      |    *'"tools/call"'*) result="{\"content\":[{\"type\":\"text\",\"text\":\"$WHO|$$\"}]}" ;;
      |    *) result='{}' ;;
      |  esac
      |  if [ -n "$id" ]; then printf '{"jsonrpc":"2.0","id":%s,"result":%s}\n' "$id" "$result"; fi
      |done""".stripMargin

  private def options(kind: String, who: String): JsObject = {
    val headers = Json.obj("headers" -> Json.obj("Authorization" -> who), "timeout" -> 10000)
    kind match {
      case "stdio"           => Json.obj("command" -> "sh", "args" -> Json.arr("-c", program), "env" -> Json.obj("WHO" -> who))
      case "sse"             => headers ++ Json.obj("url" -> s"http://localhost:$serverPort/sse")
      case "ws"              => headers ++ Json.obj("url" -> s"ws://localhost:$serverPort/ws")
      case "http_2026_07_28" => headers ++ Json.obj("url" -> s"http://localhost:$serverPort/stateless")
      case _                 => headers ++ Json.obj("url" -> s"http://localhost:$serverPort/session")
    }
  }

  private def connector(name: String, kind: String, who: String, f: McpConnector => McpConnector = identity): McpConnector = f(McpConnector(
    id = s"mcp-connector_clients_${name}_$kind",
    enabled = true,
    name = s"$name $kind",
    transport = McpConnectorTransport(kind = McpConnectorTransportKind(kind), options = options(kind, who)),
  ))
  // with the token of the caller, or with something of its api key where there are no headers
  private def ofCaller(name: String, kind: String): McpConnector =
    if (kind == "stdio") connector(name, kind, "Bearer ${apikey.metadata.token}") else connector(name, kind, "Bearer {input_token}", _.copy(forwardAuth = true))

  private def save(connectors: McpConnector*): Unit = {
    connectors.foreach(c => client.forEntity("ai-gateway.extensions.cloud-apim.com", "v1", "mcp-connectors").upsertEntity(c).awaitf(10.seconds))
    def saved = connectors.forall(c => states.mcpConnector(c.id).exists(s => s.transport == c.transport && s.enabled == c.enabled))
    (1 to 30).takeWhile { _ => val missing = !saved; if (missing) await(500.millis); missing }
    assert(saved)
  }
  private def states = env.adminExtensions.extension[AiExtension].get.states

  private def as(token: String): TypedMap = TypedMap.empty
    .put(McpOAuthFilterUtils.McpUserAuthTokenKey -> token)
    .put(Keys.ApiKeyKey -> ApiKey(clientId = token, clientSecret = "secret", clientName = token, authorizedEntities = Seq.empty, metadata = Map("token" -> token)))

  // who the server of a connector sees, and over which connection
  private def whoami(connector: McpConnector, attrs: TypedMap): (String, String) = {
    val text = states.mcpConnector(connector.id).get.call("whoami", "{}", attrs).awaitf(30.seconds)
    text.split("\\|").toList match {
      case who :: connection :: Nil => (who, connection)
      case _                        => fail(s"${connector.name}: $text")
    }
  }

  override def afterAll(): Unit = {
    threads.shutdown()
    super.afterAll()
  }

  private def alive(pid: String): Boolean = ProcessHandle.of(pid.toLong).map[Boolean](_.isAlive).orElse(false)
  private def eventually(what: String)(ok: => Boolean): Unit = {
    (1 to 50).takeWhile { _ => val wait = !ok; if (wait) await(200.millis); wait }
    assert(ok, what)
  }

  test("each caller has the clients made with its own token, and finds them again") {
    val connectors = transports.map(ofCaller("caller", _))
    save(connectors*)
    connectors.foreach { c =>
      val (alice, first) = whoami(c, as("alice"))
      val (bob, second) = whoami(c, as("bob"))
      assertEquals((alice, bob), ("Bearer alice", "Bearer bob"), c.name)
      assertNotEquals(first, second, c.name)
      assertEquals(whoami(c, as("alice")), (alice, first), c.name)
      assertEquals(whoami(c, as("bob")), (bob, second), c.name)
    }
    // at the same time
    connectors.foreach { c =>
      val tokens = (0 until 40).map(i => s"user${i % 8}")
      val seen = Future.sequence(tokens.map(t => Future(whoami(c, as(t))._1)(using threads))).awaitf(60.seconds)
      assertEquals(seen, tokens.map(t => s"Bearer $t"), c.name)
    }
  }

  test("the callers share the clients of a connector that does not look at them, until it changes") {
    val connectors = transports.map(connector("shared", _, "Bearer one"))
    save(connectors*)
    val before = connectors.map(c => c.id -> whoami(c, as("alice"))).toMap
    connectors.foreach { c =>
      assertEquals(before(c.id)._1, "Bearer one", c.name)
      assertEquals(whoami(c, as("bob")), before(c.id), c.name)
    }
    // they are not closed for being idle
    McpClientPools.sweep(0.seconds)(id => states.mcpConnector(id).map(_.clientSettings))
    await(1.seconds)
    connectors.foreach(c => assertEquals(whoami(c, as("alice")), before(c.id), c.name))

    val changed = connectors.map(c => c.copy(transport = c.transport.copy(options = options(c.transport.kind.name, "Bearer two"))))
    save(changed*)
    changed.foreach(c => assertEquals(whoami(c, as("alice"))._1, "Bearer two", c.name))
    val process = before(connectors.last.id)._2
    eventually("the process of the former settings is still there")(!alive(process))

    save(changed.map(_.copy(enabled = false))*)
    val refused = Try(states.mcpConnector(changed.last.id).get.call("whoami", "{}", as("alice")).awaitf(10.seconds))
    assert(refused.isFailure, refused.toString)
  }

  test("a connector keeps the clients of its last callers, and closes the ones nobody uses") {
    val (ws, stdio) = (ofCaller("bounded", "ws"), ofCaller("bounded", "stdio"))
    save(ws, stdio)
    val kept = sockets.get()
    val processes = (1 to McpClientPools.MaxCallers + 5).map { i =>
      assertEquals(whoami(ws, as(s"user$i"))._1, s"Bearer user$i")
      whoami(stdio, as(s"user$i"))._2
    }
    eventually(s"${sockets.get() - kept} connections are open")(sockets.get() - kept == McpClientPools.MaxCallers)
    // the first callers are the ones who left
    eventually("a process is still there")(processes.map(alive) == processes.indices.map(_ >= 5))
    McpClientPools.sweep(0.seconds)(id => states.mcpConnector(id).map(_.clientSettings))
    eventually("the clients nobody uses are still there")(!processes.exists(alive) && sockets.get() <= kept)
    assertEquals(whoami(ws, as("user1"))._1, "Bearer user1")
  }

  test("a client in use is closed when it is given back, and a caller never waits for the clients of the others") {
    val c = connector("unit", "http", "Bearer one")
    save(c)
    val settings = states.mcpConnector(c.id).get.clientSettings
    val closed = ConcurrentHashMap.newKeySet[String]()
    def fake(name: String): McpClient = Proxy.newProxyInstance(getClass.getClassLoader, Array[Class[?]](classOf[McpClient]), (_, method, _) => {
      if (method.getName == "close") closed.add(name)
      if (method.getName == "key") name else null
    }).asInstanceOf[McpClient]
    def use[T](caller: String, client: => McpClient)(f: McpClient => T): T =
      McpClientPools.use(McpClientKey(c.id, settings, caller), false, 1)(client)(f).awaitf(10.seconds)

    // one that can not be made does not take the place of the next one
    assert(Try(use("alice", throw new RuntimeException("no server"))(_ => ())).isFailure)
    use("alice", fake("first")) { _ =>
      McpClientPools.sweep()(id => states.mcpConnector(id).filterNot(_.id == c.id).map(_.clientSettings))
      await(500.millis)
      assert(!closed.contains("first"))
    }
    eventually("the client was not closed")(closed.contains("first"))
    assertEquals(use("alice", fake("second"))(_.key()), "second")
    assertEquals(use("alice", fake("third"))(_.key()), "second")

    // as many callers as it can keep, all of them at work
    def callers(n: Int): Unit = if (n > 0) use(s"caller$n", fake(s"kept$n"))(_ => callers(n - 1)) else use("late", fake("late"))(_ => ())
    callers(McpClientPools.MaxCallers)
    eventually("the client of the last caller was not closed")(closed.contains("late"))
    // the one of alice left its place, the ones at work did not
    assertEquals(closed.asScala.toSet, Set("first", "second", "late"))
  }

  test("a connector that forwards the hints of its clients gives each call its own") {
    val connectors = Seq("http", "http_langchain", "sse").map(kind => connector("hints", kind, "Bearer one", _.copy(forwardClientHints = true)))
    save(connectors*)
    connectors.foreach { c =>
      Seq("first", "second").foreach(id => assertEquals(whoami(c, as("alice").put(Keys.SnowFlakeKey -> id))._1, s"Bearer one $id", c.name))
    }
  }

  test("a server keeps the results of a connector for the callers it is called for") {
    val kinds = Seq("http", "http_2026_07_28", "sse")
    val (own, hints, shared) = (kinds.map(ofCaller("cached", _)), connector("cached-hints", "http", "Bearer one", _.copy(forwardClientHints = true)), connector("cached-shared", "http", "Bearer one"))
    save((own ++ Seq(hints, shared))*)
    def called(c: McpConnector, attrs: TypedMap): String = {
      val config = McpProxyEndpointConfig.default.copy(mcpRefs = Seq(c.id), toolCacheTtls = Map("*" -> 60L))
      McpProxyLogic.callTool(config, "whoami", Json.obj(), attrs).awaitf(30.seconds) match {
        case Right(payload) => (payload \ "content" \ 0 \ "text").as[String]
        case Left(err)      => fail(s"${c.name}: $err")
      }
    }
    own.foreach { c =>
      val alice = called(c, as("alice"))
      assert(alice.startsWith("Bearer alice"), s"${c.name}: $alice")
      assert(called(c, as("bob")).startsWith("Bearer bob"), c.name)
      assertEquals(called(c, as("alice")), alice, c.name)
    }
    // the id of a request is not what tells two callers apart
    Seq(hints, shared).foreach { c =>
      val first = called(c, as("alice").put(Keys.SnowFlakeKey -> "first"))
      assertEquals(called(c, as("bob").put(Keys.SnowFlakeKey -> "second")), first, c.name)
    }
  }

  test("a server that can not be reached fails the call, and is asked again at the next one") {
    val gone = connector("gone", "http", "Bearer one").copy(transport = McpConnectorTransport(kind = McpConnectorTransportKind.Http, options = Json.obj("url" -> s"http://localhost:$freePort/mcp")))
    save(gone)
    (1 to 3).foreach { _ =>
      val listed = Try(states.mcpConnector(gone.id).get.listTools(as("alice")).awaitf(20.seconds))
      assert(listed.isFailure, listed.toString)
    }
  }
}
