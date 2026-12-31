package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.*
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{ChatClientDecorators, ChatClientWithSemanticCache, ChatClientWithSimpleCache, GuardrailFilter, GuardrailItem, Guardrails}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, CacheSettings, PersistentMemory}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.{ElasticsearchPersistentMemoryClient, HttpPersistentMemoryClient, LocalPersistentMemoryClient, OpenSearchPersistentMemoryClient}
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import otoroshi.env.Env
import otoroshi.models.{ApiKey, EntityLocation}
import otoroshi.plugins.Keys
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.{JsObject, JsValue, Json}
import reactor.core.publisher.Mono

import java.io.{BufferedInputStream, BufferedOutputStream}
import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.{ByteBuffer, ByteOrder}
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.DurationInt
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*
import scala.util.Try

// What a conversation leaves behind it: the messages of a persistent memory, the answers of the caches.
class MemoriesAndCachesSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  given env: Env = otoroshi.env

  // ------------------------------------------------------------------------------------------------ the memories

  private def message(role: String, content: String) = PersistedChatMessage(Json.obj("role" -> role, "content" -> content))
  private def local(id: String, options: JsObject) = new LocalPersistentMemoryClient(Json.obj("options" -> options), id)
  private def newId(name: String) = s"${name}_${UUID.randomUUID()}"

  extension (memory: PersistentMemoryClient) {
    private def add(session: String, messages: PersistedChatMessage*): Unit = assert(memory.addMessages(session, messages).awaitf(10.seconds).isRight)
    private def contents(session: String): Seq[String] = memory.getMessages(session).awaitf(10.seconds).toOption.get.map(_.raw.select("content").asString)
  }

  // the entries of a local memory go away a little after they are too many
  private def eventually(what: String)(check: => Boolean): Unit = {
    val until = System.currentTimeMillis() + 10000
    while (!check && System.currentTimeMillis() < until) Thread.sleep(50)
    assert(check, what)
  }

  test("a system message sent with each call is remembered once") {
    val memory = local(newId("same-system"), Json.obj("max_messages" -> 5))
    (1 to 20).foreach(i => memory.add("s", message("system", "be nice"), message("user", s"question $i"), message("assistant", s"answer $i")))
    assertEquals(memory.contents("s"), Seq("be nice", "question 19", "answer 19", "question 20", "answer 20"))
  }

  test("the system messages are part of the window, and leave room for the conversation") {
    val memory = local(newId("other-systems"), Json.obj("max_messages" -> 6))
    (1 to 20).foreach(i => memory.add("s", message("system", s"it is $i o'clock"), message("user", s"question $i"), message("assistant", s"answer $i")))
    assertEquals(memory.contents("s"), Seq("it is 18 o'clock", "it is 19 o'clock", "it is 20 o'clock", "answer 19", "question 20", "answer 20"))
    // a system message of the start of the session stays as long as no others take its place
    val once = local(newId("one-system"), Json.obj("max_messages" -> 3))
    once.add("s", message("system", "be nice"))
    (1 to 20).foreach(i => once.add("s", message("user", s"question $i"), message("assistant", s"answer $i")))
    assertEquals(once.contents("s"), Seq("be nice", "question 20", "answer 20"))
  }

  test("the messages of a session have a maximum size") {
    val memory = local(newId("size"), Json.obj("max_size" -> 1000))
    (1 to 20).foreach(i => memory.add("s", message("user", s"$i " + "a" * 200)))
    assertEquals(memory.contents("s").map(_.takeWhile(_ != ' ')), Seq("17", "18", "19", "20"))
    // one that does not fit is not remembered, the others are
    memory.add("s", message("user", "b" * 2000), message("assistant", "ok"))
    assertEquals(memory.contents("s").map(_.takeWhile(_ != ' ')), Seq("17", "18", "19", "20", "ok"))
    memory.add("s", message("user", "21 " + "a" * 200))
    assertEquals(memory.contents("s").map(_.takeWhile(_ != ' ')), Seq("18", "19", "20", "ok", "21"))
  }

  test("a local memory has a maximum number of sessions") {
    val memory = local(newId("sessions"), Json.obj("max_sessions" -> 10))
    (1 to 300).foreach(i => memory.add(s"s$i", message("user", s"question $i")))
    def remembered = (1 to 300).count(i => memory.contents(s"s$i").nonEmpty)
    eventually(s"$remembered sessions")(remembered <= 10)
    assert(remembered > 0, "the others are still there")
  }

  test("a local memory has a maximum size") {
    val memory = local(newId("total-size"), Json.obj("max_total_size" -> 100000))
    (1 to 50).foreach(i => memory.add(s"s$i", message("user", "a" * 20000)))
    def remembered = (1 to 50).count(i => memory.contents(s"s$i").nonEmpty)
    eventually(s"$remembered sessions")(remembered <= 5)
    assert(remembered > 0, "the others are still there")
  }

  test("a local memory forgets the sessions nobody uses") {
    val memory = local(newId("ttl"), Json.obj("session_ttl" -> 3000))
    memory.add("used", message("user", "hello"))
    memory.add("unused", message("user", "hello"))
    (1 to 9).foreach { _ =>
      Thread.sleep(500)
      assertEquals(memory.contents("used"), Seq("hello"))
    }
    assertEquals(memory.contents("unused"), Seq.empty)
  }

  test("the sessions of a local memory are kept when its options change, and cleared one by one") {
    val id = newId("options")
    val before = local(id, Json.obj("max_sessions" -> 100))
    before.add("a", message("user", "from a"))
    before.add("b", message("user", "from b"))
    val after = local(id, Json.obj("max_sessions" -> 200))
    assertEquals(after.contents("a"), Seq("from a"))
    assert(after.clearMemory("a").awaitf(10.seconds).isRight)
    assertEquals(after.contents("a"), Seq.empty)
    assertEquals(after.contents("b"), Seq("from b"))
    assertEquals(local(newId("options"), Json.obj()).contents("b"), Seq.empty, "another memory has its own sessions")
  }

  private val stored = new ConcurrentLinkedQueue[String]()
  private val (storePort, _) = createTestServer("memories-store", (req, response) => req.receive().aggregate().asString().defaultIfEmpty("").flatMap { _ =>
    stored.add(s"${req.method().name()} ${req.uri()}")
    response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just("""{"messages":[],"_source":{"messages":[]}}""")).`then`()
  })

  test("a session is read, written and cleared under its id, whatever it is made of") {
    val connection = Json.obj("connection" -> Json.obj("url" -> s"http://localhost:$storePort", "index" -> "memories"))
    Seq[(PersistentMemoryClient, String)](
      new HttpPersistentMemoryClient(connection, "m1") -> "/m1/",
      new ElasticsearchPersistentMemoryClient(connection, "m1") -> "/memories/_doc/m1_",
      new OpenSearchPersistentMemoryClient(connection, "m1") -> "/memories/_doc/m1_",
    ).foreach { case (memory, path) =>
      def called(session: String): (Seq[Boolean], Seq[String]) = {
        stored.clear()
        val done = Seq(
          memory.getMessages(session).awaitf(10.seconds).isRight,
          memory.updateMessages(session, Seq(message("user", "hello"))).awaitf(10.seconds).isRight,
          memory.clearMemory(session).awaitf(10.seconds).isRight,
        )
        (done, stored.asScala.toSeq)
      }
      Seq(
        "user-1"             -> "user-1",
        "user@oto.tools"     -> "user@oto.tools",
        "2001:db8::1"        -> "2001:db8::1",
        "a user"             -> "a%20user",
        "../m2/user-1"       -> "..%2Fm2%2Fuser-1",
        "1?routing=a"        -> "1%3Frouting=a",
        "1#2"                -> "1%232",
        "%2e%2e"             -> "%252e%252e",
      ).foreach { case (session, segment) =>
        assertEquals(called(session), (Seq(true, true, true), Seq(s"GET $path$segment", s"PUT $path$segment", s"DELETE $path$segment")))
      }
      Seq("", " ", ".", "..").foreach { session =>
        assertEquals(called(session), (Seq(false, false, false), Seq.empty), s"'$session'")
      }
    }
  }

  // ------------------------------------------------------------------------------------------ the semantic cache

  // a model that never answers the same thing twice
  class Model extends KindBasedChatClient {
    private val calls = new AtomicInteger(0)
    private def answer(): String = s"answer ${calls.incrementAndGet()}"
    override def computeModel(payload: JsValue): Option[String] = payload.select("model").asOptString.orElse(Some("a-model"))
    override def invoke(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] =
      ChatResponse(
        Seq(ChatGeneration(OutputChatMessage("assistant", answer(), None, Json.obj()))),
        ChatResponseMetadata(ChatResponseMetadataRateLimit.empty, ChatResponseMetadataUsage.empty, None),
        Json.obj(),
      ).rightf
    override def invokeStream(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] =
      Source(List(ChatResponseChunk("1", 1L, "a-model", Seq(ChatResponseChunkChoice(0L, ChatResponseChunkChoiceDelta(Some(answer())), Some("stop")))))).rightf
  }

  private val redis = new FakeRedisStack()
  override def afterAll(): Unit = {
    redis.close()
    super.afterAll()
  }

  private def provider(redisUrl: Option[String]): AiProvider = AiProvider(
    id = newId("provider_semantic"), name = "semantic", provider = "openai", connection = Json.obj(), options = Json.obj(),
    cache = CacheSettings(strategy = "semantic", ttl = 1.minute, redisUrl = redisUrl),
  )

  private def cached(redisUrl: Option[String]): ChatClient = ChatClientWithSemanticCache.applyIfPossible((provider(redisUrl), new Model(), env))

  private def ask(client: ChatClient, stream: Boolean, body: JsObject, messages: Seq[JsObject], attrs: TypedMap = TypedMap.empty): String = {
    val prompt = ChatPrompt(messages.map(InputChatMessage.fromJson))
    val withMessages = body ++ Json.obj("messages" -> messages)
    if (stream) {
      val answer = client.stream(prompt, attrs, withMessages).awaitf(30.seconds).toOption.get
        .runWith(Sink.seq).awaitf(30.seconds).flatMap(_.choices).flatMap(_.delta.content).mkString
      Thread.sleep(300) // a stream is written in the cache once it is over
      answer
    } else {
      client.call(prompt, attrs, withMessages).awaitf(30.seconds).toOption.get.headGeneration.message.content
    }
  }

  private def msg(role: String, content: String): JsObject = Json.obj("role" -> role, "content" -> content)

  Seq(("in memory", false), ("in redis", true)).foreach { case (where, inRedis) =>
    Seq(("a call", false), ("a stream", true)).foreach { case (what, stream) =>

      test(s"$what gets a cached answer when only its question is close ($where)") {
        val salt = UUID.randomUUID().toString // the exact answers in memory are shared
        def client = cached(if (inRedis) Some(redis.url) else None)
        val conversation = Seq(msg("system", s"you help jane $salt"), msg("user", "hi"), msg("assistant", "hello jane"))
        val asked = conversation :+ msg("user", "How an llm works ?")
        val body = Json.obj("model" -> "a-model", "temperature" -> 0.2)

        val c = client
        val first = ask(c, stream, body, asked)
        assertEquals(ask(c, stream, body, asked), first, "the same call")
        assertEquals(ask(c, stream, body, conversation :+ msg("user", "How an LLM works man ?")), first, "a close question")
        assertEquals(ask(c, stream, body ++ Json.obj("user" -> "jane", "stream" -> stream), conversation :+ msg("user", "how an llm works?")), first, "what the answer does not depend on")
        assertNotEquals(ask(c, stream, body, conversation :+ msg("user", "What is the best recipe of apple pie ?")), first, "another question")

        def tool(result: String) = asked ++ Seq(
          Json.obj("role" -> "assistant", "content" -> "", "tool_calls" -> Json.arr(Json.obj("id" -> "1", "type" -> "function", "function" -> Json.obj("name" -> "search", "arguments" -> "{}")))),
          Json.obj("role" -> "tool", "tool_call_id" -> "1", "content" -> result),
        )
        val others = Seq(
          "another system message"    -> ask(c, stream, body, msg("system", s"you help john $salt") +: asked.tail),
          "no system message"         -> ask(c, stream, body, msg("user", s"hi $salt") +: asked.drop(2)),
          "another answer before"     -> ask(c, stream, body, asked.updated(2, msg("assistant", "hello, you owe us 10 euros"))),
          "another question before"   -> ask(c, stream, body, asked.updated(1, msg("user", "hello"))),
          "the result of a tool"      -> ask(c, stream, body, tool("sunny")),
          "another result of a tool"  -> ask(c, stream, body, tool("rainy")),
          "another model"             -> ask(c, stream, body ++ Json.obj("model" -> "another-model"), asked),
          "another temperature"       -> ask(c, stream, body ++ Json.obj("temperature" -> 1), asked),
          "another format"            -> ask(c, stream, body ++ Json.obj("response_format" -> Json.obj("type" -> "json_object")), asked),
        )
        others.foreach { case (name, answer) => assertNotEquals(answer, first, name) }
        assertEquals(others.map(_._2).distinct.size, others.size, "each has its own answer")
        // they are all still there
        assertEquals(ask(c, stream, body, asked), first)
        assertEquals(ask(c, stream, body, conversation :+ msg("user", "How does an llm works ?")), first)
        assertEquals(ask(c, stream, body, tool("rainy")), others.toMap.apply("another result of a tool"))
      }

      test(s"$what about an image does not get the answer made for another one ($where)") {
        val c = cached(if (inRedis) Some(redis.url) else None)
        val salt = UUID.randomUUID().toString
        def about(image: String, question: String) = Seq(Json.obj("role" -> "user", "content" -> Json.arr(
          Json.obj("type" -> "text", "text" -> question),
          Json.obj("type" -> "image_url", "image_url" -> Json.obj("url" -> s"data:image/png;base64,${s"$salt $image".getBytes(UTF_8).encodeBase64}")),
        )))
        val cat = ask(c, stream, Json.obj(), about("a cat", "What is this animal ?"))
        assertEquals(ask(c, stream, Json.obj(), about("a cat", "what is this animal?")), cat)
        assertNotEquals(ask(c, stream, Json.obj(), about("a dog", "What is this animal ?")), cat)
        assertNotEquals(ask(c, stream, Json.obj(), about("a cat", "How many people live in the city of Paris ?")), cat)
      }
    }
  }

  // ---------------------------------------------------------------------------------------- what separates two answers

  private val target = AiProvider(id = "provider_caches_target", name = "target", provider = "openai", connection = Json.obj(), options = Json.obj("model" -> "a-model"))
  private val withTools = target.copy(id = "provider_caches_tools", options = Json.obj("mcp_connectors" -> Json.arr("mcp-connector_caches")))
  private val nested = target.copy(id = "provider_caches_nested", provider = "loadbalancer", options = Json.obj("refs" -> Json.arr(Json.obj("ref" -> withTools.id))))
  private val filtered = target.copy(id = "provider_caches_filtered", guardrails = Guardrails(Seq(
    GuardrailItem(enabled = true, before = true, after = false, guardrailId = "regex", config = Json.obj("deny" -> Json.arr("nothing")), filters = Seq(GuardrailFilter("${apikey.id}", "key-of-jane"))))))
  private val memory = PersistentMemory(location = EntityLocation.default, id = "persistent-memory_caches", name = "caches", description = "", tags = Seq.empty, metadata = Map.empty, provider = "local", config = Json.obj("options" -> Json.obj("max_messages" -> 100)))
  private val remembering = target.copy(id = "provider_caches_memory", memory = Some(memory.id))

  override def beforeAll(): Unit = {
    super.beforeAll()
    client.forLlmEntity("persistent-memories").upsertEntity(memory).awaitf(10.seconds)
    Seq(target, withTools, nested, filtered, remembering).foreach(p => client.forLlmEntity("providers").upsertEntity(p).awaitf(10.seconds))
    await(2.seconds)
  }

  private def apikey(name: String): TypedMap = TypedMap.empty.put(Keys.ApiKeyKey ->
    ApiKey(clientId = s"key-of-$name", clientSecret = "secret", clientName = name, authorizedEntities = Seq.empty, metadata = Map("team" -> (if (name == "john") "sales" else "tech"))))

  private def refs(ids: String*): JsObject = Json.obj("refs" -> ids.map(id => Json.obj("ref" -> id)))

  for {
    strategy         <- Seq("simple", "semantic")
    (where, inRedis) <- Seq(("in memory", false), ("in redis", true))
    (what, stream)   <- Seq(("a call", false), ("a stream", true))
  } {
    def settings = CacheSettings(strategy = strategy, ttl = 1.minute, redisUrl = if (inRedis) Some(redis.url) else None)
    def newProvider(f: AiProvider => AiProvider = identity): AiProvider = f(target.copy(id = newId("provider"), cache = settings))
    def question = Seq(msg("user", s"How an llm works ? ${UUID.randomUUID()}"))

    test(s"$what gets the answers of its provider, model, options and parameters ($strategy, $where)") {
      val model = new Model()
      def on(p: AiProvider) = ChatClientDecorators(p, model, env)
      val provider = newProvider()
      val asked = question
      val body = Json.obj("model" -> "a-model")
      val first = ask(on(provider), stream, body, asked)
      assertEquals(ask(on(provider), stream, body, asked), first, "the same call")
      val others = Seq(
        "another provider"    -> ask(on(newProvider()), stream, body, asked),
        "other options"       -> ask(on(provider.copy(options = Json.obj("model" -> "a-model", "temperature" -> 1))), stream, body, asked),
        "another model"       -> ask(on(provider), stream, Json.obj("model" -> "another-model"), asked),
        "another temperature" -> ask(on(provider), stream, body ++ Json.obj("temperature" -> 1), asked),
      )
      assertEquals((first +: others.map(_._2)).distinct.size, others.size + 1, others.toString)
      assertEquals(ask(on(provider), stream, body, asked), first, "still there")
    }

    test(s"$what is shared by the callers unless the answer depends on them ($strategy, $where)") {
      def shared(p: AiProvider): Boolean = {
        val cached = ChatClientDecorators(p, new Model(), env)
        val asked = question
        def as(name: String) = ask(cached, stream, Json.obj(), asked, apikey(name))
        val jane = as("jane")
        val john = as("john")
        assertEquals(Seq(as("jane"), as("john")), Seq(jane, john), s"each caller has its answer ${p.json}")
        jane == john
      }
      val tools = withTools.options
      assertEquals(shared(newProvider()), true, "a model alone")
      assertEquals(shared(newProvider(_.copy(options = tools))), false, "tools")
      assertEquals(shared(newProvider(_.copy(providerFallback = Some(target.id)))), true, "the fallback is a model alone")
      assertEquals(shared(newProvider(_.copy(providerFallback = Some(withTools.id)))), false, "the fallback has tools")
      assertEquals(shared(newProvider(_.copy(provider = "loadbalancer", options = refs(target.id)))), true, "a target that is a model alone")
      assertEquals(shared(newProvider(_.copy(provider = "loadbalancer", options = refs(target.id, withTools.id)))), false, "a target that has tools")
      assertEquals(shared(newProvider(_.copy(provider = "loadbalancer", options = refs(nested.id)))), false, "a target of a target")
      assertEquals(shared(newProvider(_.copy(provider = "loadbalancer", options = refs(filtered.id)))), false, "a target whose guardrail reads the caller")
      assertEquals(shared(newProvider(_.copy(provider = "otoroshi", options = Json.obj("endpoints" -> Json.obj("fast" -> Json.obj("smart_router_refs" -> Json.arr(withTools.id))))))), false, "a candidate that has tools")
      // the choice of the provider
      assertEquals(shared(newProvider(p => p.copy(options = tools, cache = p.cache.copy(caller = Some("everyone"))))), true, "everyone")
      assertEquals(shared(newProvider(p => p.copy(cache = p.cache.copy(caller = Some("${apikey.metadata.team}"))))), false, "two teams")
      // a caller without a value has answers of its own
      Seq("${apikey.metadata.unknown}", "team ${apikey.metadata.unknown}", "${user.email}").foreach { caller =>
        assertEquals(shared(newProvider(p => p.copy(cache = p.cache.copy(caller = Some(caller))))), false, caller)
      }
    }

    test(s"$what reads the memory of its session before the cache ($strategy, $where)") {
      val cached = ChatClientDecorators(newProvider(_.copy(memory = Some(memory.id))), new Model(), env)
      val Seq(jane, john) = Seq("jane", "john").map(name => apikey(newId(name)))
      def say(text: String, caller: TypedMap) = ask(cached, stream, Json.obj(), Seq(msg("user", text)), caller)
      val salt = UUID.randomUUID().toString
      val hello = say(s"hello $salt", jane)
      assertEquals(say(s"hello $salt", john), hello, "two sessions that start the same way")
      say(s"i sell cars", jane)
      say(s"i sell boats", john)
      assertNotEquals(say("what do i sell ?", jane), say("what do i sell ?", john))
      assertNotEquals(say("go on", jane), say("go on", jane), "the conversation went on")
      val johns = new LocalPersistentMemoryClient(memory.config, memory.id).getMessages(john.get(Keys.ApiKeyKey).get.clientId).awaitf(10.seconds).toOption.get
      assertEquals(johns.map(_.raw.select("content").asString).take(2), Seq(s"hello $salt", hello), "an answer of the cache is remembered")
    }

    test(s"$what is not cached when a provider behind it remembers ($strategy, $where)") {
      val asked = question
      Seq[AiProvider => AiProvider](_.copy(provider = "loadbalancer", options = refs(target.id, remembering.id)), _.copy(providerFallback = Some(remembering.id)), _.copy(options = Json.obj("tool_functions" -> Json.arr("__inline_search")))).foreach { f =>
        val client = ChatClientDecorators(newProvider(f), new Model(), env)
        assertNotEquals(ask(client, stream, Json.obj(), asked), ask(client, stream, Json.obj(), asked))
      }
    }
  }

  // ------------------------------------------------------------------------------ the memories behind the guardrails

  // a model that says what it is told to, and keeps what it was asked
  private class Scripted(says: String) extends Model {
    val asked = new ConcurrentLinkedQueue[Seq[InputChatMessage]]()
    def last: String = asked.asScala.last.map(_.json(ChatMessageContentFlavor.Common).stringify).mkString("\n")
    override def invoke(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
      asked.add(prompt.messages)
      super.invoke(kind, prompt, attrs, originalBody).map(_.map(r => r.copy(generations = r.generations.map(g => g.copy(message = g.message.copy(content = says))))))
    }
    override def invokeStream(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
      asked.add(prompt.messages)
      super.invokeStream(kind, prompt, attrs, originalBody).map(_.map(_.map(c => c.copy(choices = c.choices.map(choice => choice.copy(delta = choice.delta.copy(content = Some(says))))))))
    }
  }

  private def redact(before: Boolean, after: Boolean, config: JsObject = Json.obj()) =
    GuardrailItem(enabled = true, before = before, after = after, guardrailId = "rampart", config = Json.obj("action" -> "redact") ++ config)
  private val refusing = GuardrailItem(enabled = true, before = false, after = true, guardrailId = "contains", config = Json.obj("operation" -> "contains_none", "values" -> Json.arr("a secret")))

  private def remembers(model: Model, guardrails: GuardrailItem*): AiProvider => ChatClient =
    f => ChatClientDecorators(f.copy(id = newId("provider"), memory = Some(memory.id), guardrails = Guardrails(guardrails)), model, env)
  private def rememberedOf(caller: TypedMap): Seq[JsObject] = {
    Thread.sleep(300) // nobody waits for the messages to be written
    new LocalPersistentMemoryClient(memory.config, memory.id).getMessages(caller.get(Keys.ApiKeyKey).get.clientId).awaitf(10.seconds).toOption.get.map(_.raw)
  }

  test("a message is kept with what is not in its texts") {
    val call = Json.obj("id" -> "1", "type" -> "function", "function" -> Json.obj("name" -> "search", "arguments" -> "{}"))
    def rewritten(message: JsObject): JsObject = InputChatMessage.fromJson(message).transformContent(_.replace("alex", "[NAME_1]")).persisted
    Seq(
      Json.obj("role" -> "tool", "tool_call_id" -> "1", "content" -> "alex"),
      Json.obj("role" -> "assistant", "content" -> "alex", "tool_calls" -> Json.arr(call)),
      Json.obj("role" -> "user", "content" -> "alex", "name" -> "me"),
    ).foreach(m => assertEquals(rewritten(m), m ++ Json.obj("content" -> "[NAME_1]")))
    // nothing to rewrite in these
    Seq(
      Json.obj("role" -> "assistant", "content" -> play.api.libs.json.JsNull, "tool_calls" -> Json.arr(call)),
      Json.obj("role" -> "assistant", "tool_calls" -> Json.arr(call)),
      Json.obj("role" -> "user", "content" -> Json.arr()),
    ).foreach(m => assertEquals(rewritten(m), m))
  }

  for ((what, stream) <- Seq(("a call", false), ("a stream", true))) {

    test(s"what a guardrail takes out of the messages of $what is not remembered") {
      val model = new Scripted("ok")
      val client = remembers(model, redact(before = true, after = false))(target)
      val image = Json.obj("type" -> "image_url", "image_url" -> Json.obj("url" -> s"data:image/png;base64,${"a cat".getBytes(UTF_8).encodeBase64}"))
      Seq(
        "a text"      -> Seq(msg("user", "write to alex@example.com")),
        "parts"       -> Seq(Json.obj("role" -> "user", "content" -> Json.arr(Json.obj("type" -> "text", "text" -> "write to alex@example.com"), image))),
        "a reasoning" -> Seq(msg("user", "who is it ?"), Json.obj("role" -> "assistant", "content" -> "alex@example.com", "reasoning_content" -> "it is alex@example.com")),
      ).foreach { case (name, messages) =>
        val caller = apikey(newId("caller"))
        ask(client, stream, Json.obj(), messages, caller)
        val kept = rememberedOf(caller)
        assertEquals(kept.size, messages.size + 1, name)
        assertEquals(kept.map(_.select("role").asString), messages.map(_.select("role").asString) :+ "assistant", name)
        assert(!kept.exists(_.stringify.contains("alex@example.com")), s"$name: $kept")
        assert(kept.exists(_.stringify.contains("[EMAIL_1]")), s"$name: $kept")
        // the rest of the message is still there
        assertEquals(kept.exists(_.stringify.contains("a cat".getBytes(UTF_8).encodeBase64)), name == "parts", name)
        // and the next call reads them
        ask(client, stream, Json.obj(), Seq(msg("user", "go on")), caller)
        assertEquals(model.asked.asScala.last.size, messages.size + 2, name)
        assert(model.last.contains("[EMAIL_1]") && !model.last.contains("alex@example.com"), s"$name: ${model.last}")
      }
    }

    test(s"the messages of $what are remembered as they came when nothing rewrites them") {
      val caller = apikey(newId("caller"))
      val messages = Seq(
        Json.obj("role" -> "system", "content" -> "be nice", "name" -> "me"),
        Json.obj("role" -> "user", "content" -> Json.arr(Json.obj("type" -> "text", "text" -> "hello", "cache_control" -> Json.obj("type" -> "ephemeral")), Json.obj("type" -> "text", "text" -> "you"))),
      )
      ask(remembers(new Scripted("ok"), redact(before = true, after = false))(target), stream, Json.obj(), messages, caller)
      assertEquals(rememberedOf(caller).take(2), messages)
      // the text the guardrails and the model read, when it is not the one of the message
      val other = apikey(newId("caller"))
      val client = remembers(new Scripted("ok"))(target)
      val read = ChatPrompt(Seq(ChatMessage.input("user", "hello", None, Json.obj("content" -> Json.arr(Json.obj("type" -> "text", "text" -> "something else"))))))
      if (stream) client.stream(read, other, Json.obj()).awaitf(10.seconds).toOption.get.runWith(Sink.ignore).awaitf(10.seconds) else client.call(read, other, Json.obj()).awaitf(10.seconds)
      assertEquals(rememberedOf(other).head, msg("user", "hello"))
    }

    test(s"the answer to $what is remembered with what a guardrail took out of it, not with what it put back") {
      def answered(says: String, guardrails: GuardrailItem*): (String, String) = {
        val caller = apikey(newId("caller"))
        val sent = ask(remembers(new Scripted(says), guardrails*)(target), stream, Json.obj(), Seq(msg("user", "write to alex@example.com")), caller)
        (sent, rememberedOf(caller).last.select("content").asString)
      }
      val putBack = redact(before = true, after = true, Json.obj("reinflate" -> true))
      val ssn = redact(before = false, after = true, Json.obj("entities" -> Json.arr("SSN")))
      assertEquals(answered("sent to [EMAIL_1]", putBack), ("sent to alex@example.com", "sent to [EMAIL_1]"))
      assertEquals(answered("their number is 472-81-0094", ssn), ("their number is [SSN_1]", "their number is [SSN_1]"))
      Seq(Seq(putBack, ssn), Seq(ssn, putBack)).foreach { both =>
        assertEquals(answered("[EMAIL_1] has 472-81-0094", both*), ("alex@example.com has [SSN_1]", "[EMAIL_1] has [SSN_1]"))
      }
    }

    test(s"the refused answer of $what is not remembered") {
      val caller = apikey(newId("caller"))
      val model = new Scripted("here is a secret")
      val client = remembers(model, refusing)(target)
      val denial = ask(client, stream, Json.obj(), Seq(msg("user", "tell me")), caller)
      assert(denial.contains("blocked"), denial)
      assertEquals(rememberedOf(caller).map(_.select("content").asString), Seq("tell me", denial))
      ask(client, stream, Json.obj(), Seq(msg("user", "go on")), caller)
      assert(model.last.contains(denial) && !model.last.contains("a secret"), model.last)

      // with an error in its place, the caller got no message
      val other = apikey(newId("caller"))
      val failing = remembers(model, refusing)(target.copy(guardrailsFailOnDeny = true))
      val prompt = ChatPrompt(Seq(InputChatMessage.fromJson(msg("user", "tell me"))))
      val result = if (stream) failing.stream(prompt, other, Json.obj()).awaitf(10.seconds) else failing.call(prompt, other, Json.obj()).awaitf(10.seconds)
      assert(result.isLeft, result.toString)
      assertEquals(rememberedOf(other).map(_.select("content").asString), Seq("tell me"))
    }
  }

  for (strategy <- Seq("simple", "semantic"); (where, inRedis) <- Seq(("in memory", false), ("in redis", true))) {
    test(s"a stream is cached once it was read until its end, without its usage ($strategy, $where)") {
      val usage = ChatResponseMetadataUsage(12L, 34L, 0L)
      var ends: Source[ChatResponseChunk, ?] = Source.failed(new RuntimeException("connection reset"))
      val model = new Model() {
        override def invokeStream(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] =
          super.invokeStream(kind, prompt, attrs, originalBody).map(_.map(_.map(_.copy(usage = Some(usage))).concatLazy(Source.lazySource(() => ends))))
      }
      val provider = target.copy(id = newId("provider"), cache = CacheSettings(strategy = strategy, ttl = 1.minute, redisUrl = if (inRedis) Some(redis.url) else None))
      // the caches alone: the usage of a stream is added around them
      val cached = ChatClientWithSemanticCache.applyIfPossible((provider, ChatClientWithSimpleCache.applyIfPossible((provider, model, env)), env))
      val prompt = ChatPrompt(Seq(ChatMessage.userStrInput(s"How an llm works ? ${UUID.randomUUID()}")))
      def read(limit: Long): Seq[ChatResponseChunk] = {
        val chunks = new ConcurrentLinkedQueue[ChatResponseChunk]()
        Try(cached.stream(prompt, TypedMap.empty, Json.obj()).awaitf(30.seconds).toOption.get.take(limit).runForeach(c => { chunks.add(c); () }).awaitf(30.seconds))
        Thread.sleep(300)
        chunks.asScala.toSeq
      }
      def text(chunks: Seq[ChatResponseChunk]) = chunks.flatMap(_.choices).flatMap(_.delta.content).mkString
      assertEquals(text(read(10)), "answer 1", "it failed")
      ends = Source.single(ChatResponseChunk("1", 1L, "a-model", Seq(ChatResponseChunkChoice(0L, ChatResponseChunkChoiceDelta(Some(" !")), Some("stop"))), usage = Some(usage)))
      assertEquals(text(read(1)), "answer 2", "its client left")
      val whole = read(10)
      assertEquals(text(whole), "answer 3 !")
      assertEquals(whole.flatMap(_.usage).distinct, Seq(usage))
      val again = read(10)
      assertEquals(text(again), "answer 3 !")
      assertEquals(again.flatMap(_.usage), Seq.empty, "nothing was consumed")
    }
  }

  extension (bytes: Array[Byte]) private def encodeBase64: String = java.util.Base64.getEncoder.encodeToString(bytes)
}

// The few commands of a redis stack the semantic cache uses, on a local port: strings, hashes, and the search of the
// closest vector, among the hashes having the tag the query asks for, if any
class FakeRedisStack {

  private val server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress)
  private val strings = new TrieMap[String, String]()
  private val hashes = new TrieMap[String, Map[String, String]]()
  private val prefixes = new TrieMap[String, String]()

  val url: String = s"redis://${InetAddress.getLoopbackAddress.getHostAddress}:${server.getLocalPort}"

  private def daemon(f: => Unit): Unit = {
    val thread = new Thread(() => { Try(f); () })
    thread.setDaemon(true)
    thread.start()
  }

  daemon { while (!server.isClosed) { val socket = server.accept(); daemon(serve(socket)) } }

  def close(): Unit = server.close()

  // binary values are kept as latin1 strings
  private def bulk(value: String): String = s"$$${value.length}\r\n$value\r\n"
  private def array(values: String*): String = s"*${values.size}\r\n${values.mkString}"

  private def serve(socket: Socket): Unit = {
    val in = new BufferedInputStream(socket.getInputStream)
    val out = new BufferedOutputStream(socket.getOutputStream)
    def line(): String = {
      val chars = new StringBuilder()
      var c = in.read()
      while (c != '\n') { if (c == -1) throw new java.io.EOFException(); if (c != '\r') chars.append(c.toChar); c = in.read() }
      chars.toString
    }
    while (true) {
      val args = (1 to line().drop(1).toInt).map { _ =>
        val value = new String(in.readNBytes(line().drop(1).toInt), ISO_8859_1)
        line()
        value
      }
      out.write(answer(args).getBytes(ISO_8859_1))
      out.flush()
    }
  }

  private def answer(args: Seq[String]): String = args.head.toUpperCase match {
    case "PING" => "+PONG\r\n"
    case "CLIENT" => "+OK\r\n"
    case "SET" => strings.put(args(1), args(2)); "+OK\r\n"
    case "GET" => strings.get(args(1)).map(bulk).getOrElse("$-1\r\n")
    case "HSET" => hashes.put(args(1), args.drop(2).grouped(2).map(kv => kv(0) -> kv(1)).toMap); ":1\r\n"
    case "PEXPIRE" => ":1\r\n"
    case "FT.CREATE" => prefixes.put(args(1), args(args.indexOf("PREFIX") + 2)); "+OK\r\n"
    case "FT.SEARCH" =>
      val tag = """@(\w+):\{(\w+)\}""".r.findFirstMatchIn(args(2)).map(m => m.group(1) -> m.group(2))
      val vector = floats(args(args.indexOf("PARAMS") + 3))
      val found = hashes.toSeq.collect {
        case (key, hash) if key.startsWith(prefixes(args(1))) && tag.forall((name, value) => hash.get(name).contains(value)) => (key, hash, distance(vector, floats(hash("embedding"))))
      }.sortBy(_._3).headOption
      found match {
        case None => array(":0\r\n")
        case Some((key, hash, score)) => array(":1\r\n", bulk(key), array(bulk("doc_id"), bulk(hash("doc_id")), bulk("vector_score"), bulk(score.toString)))
      }
    case other => s"-ERR unknown command '$other'\r\n"
  }

  private def floats(value: String): Seq[Float] = {
    val buffer = ByteBuffer.wrap(value.getBytes(ISO_8859_1)).order(ByteOrder.LITTLE_ENDIAN)
    Seq.fill(value.length / 4)(buffer.getFloat)
  }

  private def distance(a: Seq[Float], b: Seq[Float]): Double = {
    def dot(x: Seq[Float], y: Seq[Float]): Double = x.zip(y).map((i, j) => i.toDouble * j).sum
    1.0 - dot(a, b) / math.sqrt(dot(a, a) * dot(b, b))
  }
}
