package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.{ChatMessage, ChatPrompt, LlmExtensionOneOtoroshiServerPerSuite}
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.ProviderCircuitBreaker
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, ProviderHealthcheck}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.{ProviderHealthchecks, ProviderQuotas, QuotaIncidentKind}
import otoroshi.env.Env
import otoroshi.models.EntityLocation
import otoroshi.utils.TypedMap
import otoroshi.next.models.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.OpenAiCompatProxy
import play.api.libs.json.Json
import reactor.core.publisher.Mono
import reactor.netty.NettyOutbound
import reactor.netty.http.server.{HttpServerRequest, HttpServerResponse}

import java.util.UUID
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.DurationInt

// Knowing a provider is refusing calls is only half the point: the gateway should stop walking into it.
class QuotaRoutingSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  val primaryCalls = new AtomicInteger(0)
  val fallbackCalls = new AtomicInteger(0)
  val primaryThrottled = new AtomicBoolean(true)

  def ollamaOk(content: String): String =
    s"""{
       |  "model": "llama2",
       |  "created_at": "2023-12-12T14:13:43.416799Z",
       |  "message": { "role": "assistant", "content": "${content}" },
       |  "done": true,
       |  "prompt_eval_count": 26,
       |  "eval_count": 298
       |}""".stripMargin

  val listingCalls = new AtomicInteger(0)

  val (primaryPort, _) = createTestServerWithRoutes("primary", routes => routes
    // a models listing is free: it answers 200 even on an account with no credit left
    .get("/api/tags", (req, response) => {
      listingCalls.incrementAndGet()
      response.status(200).addHeader("Content-Type", "application/json")
        .sendString(Mono.just("""{"models":[{"name":"llama2"},{"name":"mistral"}]}"""))
    })
    .post("/api/chat", (req, response) => {
      primaryCalls.incrementAndGet()
      req.receiveContent().ignoreElements().subscribe()
      if (primaryThrottled.get()) {
        response.status(429)
          .addHeader("Content-Type", "application/json")
          .addHeader("Retry-After", "60")
          .sendString(Mono.just("""{"error":"rate limit reached"}"""))
      } else {
        response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(ollamaOk("primary")))
      }
    })
  )

  val (fallbackPort, _) = createTestServerWithRoutes("fallback", routes => routes
    .post("/api/chat", (req, response) => {
      fallbackCalls.incrementAndGet()
      req.receiveContent().ignoreElements().subscribe()
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(ollamaOk("fallback")))
    })
  )

  // an account with no credit left: persistent, and nothing to wait for
  val (brokePort, _) = createTestServerWithRoutes("broke", routes => routes
    .post("/api/chat", (req, response) => {
      req.receiveContent().ignoreElements().subscribe()
      response.status(429)
        .addHeader("Content-Type", "application/json")
        .sendString(Mono.just("""{"error":{"code":"insufficient_quota","message":"You exceeded your current quota"}}"""))
    })
  )

  // one endpoint, several accounts: what it answers depends on the token of the call
  val refusedTokens = new TrieMap[String, String]() // token -> what is said to it, anything else is served
  val lastToken = new AtomicReference[String]("")
  val outOfCredit = """{"error":{"code":"insufficient_quota","message":"You exceeded your current quota"}}"""
  val rateLimited = """{"error":"rate limit reached"}"""

  def openAiOk(content: String): String =
    s"""{"id":"1","object":"chat.completion","created":1,"model":"llama2","choices":[{"index":0,"message":{"role":"assistant","content":"${content}"},"finish_reason":"stop"}]}"""

  // the ollama api and the openai one, on the same accounts
  def answerAccount(answer: String => String)(req: HttpServerRequest, response: HttpServerResponse): NettyOutbound = {
    val token = Option(req.requestHeaders().get("Authorization")).map(_.stripPrefix("Bearer ")).getOrElse("")
    lastToken.set(token)
    req.receiveContent().ignoreElements().subscribe()
    refusedTokens.get(token) match {
      case None => response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(answer(token)))
      case Some(body) =>
        val refusal = response.status(429).addHeader("Content-Type", "application/json")
        (if (body == rateLimited) refusal.addHeader("Retry-After", "60") else refusal).sendString(Mono.just(body))
    }
  }

  val (sharedPort, _) = createTestServerWithRoutes("shared", routes => routes
    .get("/api/tags", (req, response) => response.status(200).addHeader("Content-Type", "application/json")
      .sendString(Mono.just("""{"models":[{"name":"llama2"}]}""")))
    .get("/v1/models", (req, response) => response.status(200).addHeader("Content-Type", "application/json")
      .sendString(Mono.just("""{"object":"list","data":[{"id":"llama2","object":"model"}]}""")))
    .post("/api/chat", (req, response) => answerAccount(ollamaOk)(req, response))
    .post("/v1/chat/completions", (req, response) => answerAccount(openAiOk)(req, response))
  )

  def ext = otoroshi.env.adminExtensions.extension[AiExtensionAlias].get
  type AiExtensionAlias = otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension

  def ollamaProvider(name: String, port: Int, fallback: Option[String] = None, healthcheck: ProviderHealthcheck = ProviderHealthcheck.disabled): AiProvider = AiProvider(
    id = UUID.randomUUID().toString,
    name = name,
    provider = "ollama",
    connection = Json.obj("base_url" -> s"http://localhost:${port}", "timeout" -> 30000),
    options = Json.obj("model" -> "llama2"),
    providerFallback = fallback,
    healthcheck = healthcheck,
  )

  lazy val fallbackProvider: AiProvider = ollamaProvider("fallback provider", fallbackPort)
  lazy val primaryProvider: AiProvider = ollamaProvider("primary provider", primaryPort, fallbackProvider.id.some)

  lazy val setup: Unit = {
    val route = NgRoute(
      location = EntityLocation.default,
      id = UUID.randomUUID().toString,
      name = "quota routing route",
      description = "quota routing route",
      tags = Seq.empty,
      metadata = Map.empty,
      enabled = true,
      debugFlow = false,
      capture = false,
      exportReporting = false,
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath("routing.oto.tools/chat"))),
      backend = NgBackend.empty.copy(targets = Seq(NgTarget.default)),
      plugins = NgPlugins(Seq(NgPluginInstance(
        plugin = s"cp:${classOf[OpenAiCompatProxy].getName}",
        config = NgPluginInstanceConfig(Json.obj("refs" -> Json.arr(primaryProvider.id)))
      )))
    )
    client.forEntity("ai-gateway.extensions.cloud-apim.com", "v1", "providers").upsertEntity(fallbackProvider).awaitf(10.seconds)
    client.forEntity("ai-gateway.extensions.cloud-apim.com", "v1", "providers").upsertEntity(primaryProvider).awaitf(10.seconds)
    client.forEntity("proxy.otoroshi.io", "v1", "routes").upsertEntity(route).awaitf(10.seconds)
    await(10.seconds)
  }

  def eventually(what: String)(check: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + 10000L
    while (!check && System.currentTimeMillis() < deadline) Thread.sleep(100)
    assert(check, what)
  }

  def chat(): (Int, String) = {
    val resp = client.call("POST", s"http://routing.oto.tools:${port}/chat", Map.empty, Some(Json.obj(
      "model" -> "llama2",
      "messages" -> Json.arr(Json.obj("role" -> "user", "content" -> "hey")),
    ))).awaitf(30.seconds)
    (resp.status, resp.json.at("choices.0.message.content").asOptString.getOrElse(""))
  }

  test("a throttled provider is skipped on the next calls instead of being hammered") {
    setup
    ProviderQuotas.reset()
    ProviderCircuitBreaker.reset()
    primaryThrottled.set(true)
    primaryCalls.set(0)
    fallbackCalls.set(0)

    // first call: the primary is tried, refuses, and the fallback answers
    val (status1, content1) = chat()
    assertEquals(status1, 200, "the fallback should have answered")
    assertEquals(content1, "fallback")
    assertEquals(primaryCalls.get(), 1, "the primary should have been tried once")

    // the episode carries what the provider told us about when to come back
    val episode = ProviderQuotas.episodeForProvider(primaryProvider.id)
    assert(episode.isDefined, s"the episode should be tied to the provider entity, got ${ProviderQuotas.all}")
    assertEquals(episode.get.kind, QuotaIncidentKind.Throttled)
    assert(episode.get.retryAt.isDefined, "Retry-After should have been read")
    assert(ProviderCircuitBreaker.isOpen(primaryProvider.id, System.currentTimeMillis()), "the circuit should be open at once, without waiting for a streak")

    // next calls do not touch the primary at all
    val (status2, content2) = chat()
    val (status3, content3) = chat()
    assertEquals((status2, content2), (200, "fallback"))
    assertEquals((status3, content3), (200, "fallback"))
    assertEquals(primaryCalls.get(), 1, "the throttled primary must not be called again while its window lasts")
    assertEquals(fallbackCalls.get(), 3, "every call should have been served by the fallback")
  }

  test("the backoff is bounded, so a recovered provider is used again") {
    setup
    ProviderQuotas.reset()
    ProviderCircuitBreaker.reset()
    primaryThrottled.set(false)
    primaryCalls.set(0)

    val (status, content) = chat()
    assertEquals(status, 200)
    assertEquals(content, "primary", "with a clean state the primary should serve")
    assertEquals(ProviderQuotas.episodeForProvider(primaryProvider.id), None, "a success closes any episode")
    assert(!ProviderCircuitBreaker.isOpen(primaryProvider.id, System.currentTimeMillis()), "the circuit should be closed")
  }

  test("the probe sees an exhausted account without waiting for user traffic") {
    given env: Env = otoroshi.env
    ProviderQuotas.reset()
    val broke = ollamaProvider("broke provider", brokePort, healthcheck = ProviderHealthcheck(enabled = true))

    // no user call at all, just the probe
    ProviderHealthchecks.probe(broke)(using ec, otoroshi.env).awaitf(30.seconds)

    val episode = ProviderQuotas.episodeForProvider(broke.id)
    assert(episode.isDefined, s"the probe should have opened an episode, got ${ProviderQuotas.all}")
    // a 429 carrying insufficient_quota is an empty account, not throttling: waiting would not help
    assertEquals(episode.get.kind, QuotaIncidentKind.CreditExhausted)
    assert(!episode.get.kind.transient)
    assertEquals(episode.get.providerIds, Set(broke.id))
  }

  def listModels(provider: AiProvider): List[String] =
    provider.getChatClient()(using otoroshi.env).get.listModels(false, TypedMap.empty)(using ec).awaitf(30.seconds).toOption.get

  test("a free models listing must not clear a real incident") {
    given env: Env = otoroshi.env
    ProviderQuotas.reset()
    // the provider is throttled, so its models are still listed and the listing does reach the provider
    ProviderQuotas.record("Ollama", s"http://localhost:${primaryPort}/api/chat", 429, None, _ => None, primaryProvider.id.some)
    assert(ProviderQuotas.episodeForProvider(primaryProvider.id).isDefined, "precondition: an episode is open")

    listingCalls.set(0)
    assertEquals(listModels(primaryProvider).sorted, List("llama2", "mistral"))
    assertEquals(listingCalls.get(), 1, "the listing should have reached the provider")

    // it answered 200, but a listing is free: it proves nothing about the account and must not close anything
    assert(ProviderQuotas.episodeForProvider(primaryProvider.id).isDefined, "a free listing must not announce a recovery")
    assert(!ProviderQuotas.billable(s"http://x/api/tags"), "a models listing is not billable")
    assert(!ProviderQuotas.billable(s"http://x/v1/models"), "a models listing is not billable")
    assert(ProviderQuotas.billable(s"http://x/v1/chat/completions"), "an inference call is billable")
  }

  test("a provider with no credit left stops advertising its models") {
    given env: Env = otoroshi.env
    ProviderQuotas.reset()
    // throttling is transient: the catalog must not flap, models stay listed
    ProviderQuotas.record("Ollama", s"http://localhost:${primaryPort}/api/chat", 429, None, _ => None, primaryProvider.id.some)
    assertEquals(listModels(primaryProvider).sorted, List("llama2", "mistral"), "a throttled provider still lists its models")

    // an exhausted account is not: serving a catalog we cannot honour would mislead every consumer
    ProviderQuotas.reset()
    ProviderQuotas.record("Ollama", s"http://localhost:${primaryPort}/api/chat", 429,
      Some("""{"error":{"code":"insufficient_quota"}}"""), _ => None, primaryProvider.id.some)
    assertEquals(ProviderQuotas.episodeForProvider(primaryProvider.id).map(_.kind), QuotaIncidentKind.CreditExhausted.some)
    listingCalls.set(0)
    assertEquals(listModels(primaryProvider), List.empty[String], "no model should be advertised")
    assertEquals(listingCalls.get(), 0, "and the provider should not even be asked")

    // and it comes back on its own once the incident is over
    ProviderQuotas.reset()
    assertEquals(listModels(primaryProvider).sorted, List("llama2", "mistral"))
  }

  def accountProvider(name: String, token: String): AiProvider = {
    val provider = ollamaProvider(name, sharedPort)
    provider.copy(connection = provider.connection ++ Json.obj("token" -> token))
  }

  def openAiAccountProvider(name: String, token: String): AiProvider = {
    val provider = accountProvider(name, token)
    provider.copy(provider = "ollama-openai", connection = provider.connection ++ Json.obj("base_url" -> s"http://localhost:${sharedPort}/v1"))
  }

  def probe(provider: AiProvider): Unit = ProviderHealthchecks.probe(provider)(using ec, otoroshi.env).awaitf(30.seconds)

  def heldBy(provider: AiProvider): Option[QuotaIncidentKind] = ProviderQuotas.episodeForProvider(provider.id).map(_.kind)

  def resetAccounts(): Unit = {
    ProviderQuotas.reset()
    ProviderCircuitBreaker.reset()
    refusedTokens.clear()
  }

  test("the calls of an account say nothing about another account of the same endpoint") {
    resetAccounts()
    val a = accountProvider("account a", "sk-account-a")
    val b = accountProvider("account b", "sk-account-b")

    refusedTokens.put("sk-account-a", outOfCredit)
    probe(a)
    assertEquals(heldBy(a), QuotaIncidentKind.CreditExhausted.some)
    assertEquals(listModels(a), List.empty[String])

    // b is served: a still has no credit
    probe(b)
    assertEquals(heldBy(a), QuotaIncidentKind.CreditExhausted.some, "the success of b must not close the incident of a")
    assertEquals(listModels(a), List.empty[String], "a still cannot serve its models")
    assertEquals(heldBy(b), None)
    assertEquals(listModels(b), List("llama2"))

    // b is throttled: that is not what happens to a, and what b was told is not for a
    refusedTokens.put("sk-account-b", rateLimited)
    probe(b)
    val episodeOfA = ProviderQuotas.episodeForProvider(a.id).get
    val episodeOfB = ProviderQuotas.episodeForProvider(b.id).get
    assertEquals(episodeOfA.kind, QuotaIncidentKind.CreditExhausted, "the refusal of b must not re-qualify the incident of a")
    assertEquals((episodeOfA.hits.get(), episodeOfA.retryAt, episodeOfA.providerIds), (1L, None, Set(a.id)))
    assertEquals(episodeOfB.kind, QuotaIncidentKind.Throttled)
    assertEquals((episodeOfB.hits.get(), episodeOfB.retryAt.isDefined, episodeOfB.providerIds), (1L, true, Set(b.id)))

    // each one recovers on its own
    refusedTokens.remove("sk-account-b")
    probe(b)
    assertEquals((heldBy(a), heldBy(b)), (QuotaIncidentKind.CreditExhausted.some, None))
    refusedTokens.remove("sk-account-a")
    probe(a)
    assertEquals(heldBy(a), None)
    assertEquals(ProviderQuotas.all.size, 0)
  }

  test("the providers of one account share its incident") {
    resetAccounts()
    val first = accountProvider("first of the account", "sk-shared")
    val second = accountProvider("second of the account", "sk-shared")

    refusedTokens.put("sk-shared", outOfCredit)
    probe(first)
    probe(second)
    assertEquals(ProviderQuotas.all.size, 1, "one account, one episode, so one alert")
    assertEquals(ProviderQuotas.all.head.hits.get(), 2L)
    assertEquals(ProviderQuotas.all.head.providerIds, Set(first.id, second.id))
    // nothing of the token goes out with the episode
    assert(!ProviderQuotas.all.head.json.stringify.contains("sk-shared"), ProviderQuotas.all.head.json.stringify)
    assertEquals(ProviderQuotas.all.head.json.asObject.keys.toSet,
      Set("provider_kind", "endpoint", "kind", "transient", "status", "reason", "started_at", "refused_calls", "provider_ids"))

    // topped up: the account serves again for both
    refusedTokens.clear()
    probe(second)
    assertEquals((heldBy(first), heldBy(second)), (None, None))
    assertEquals(ProviderQuotas.all.size, 0)
  }

  test("a provider with several tokens can be used again as soon as another one of them serves") {
    given env: Env = otoroshi.env
    resetAccounts()
    val provider = accountProvider("two accounts", "sk-empty, sk-full")
    client.forEntity("ai-gateway.extensions.cloud-apim.com", "v1", "providers").upsertEntity(provider).awaitf(10.seconds)
    eventually("the provider should be in the state of the extension")(ext.states.provider(provider.id).isDefined)

    // the tokens are used in turn, one per client
    def callWith(token: String): Unit = {
      lastToken.set("")
      (1 to 2).foreach { _ =>
        if (lastToken.get() != token) {
          provider.getChatClient().get.call(ChatPrompt(Seq(ChatMessage.input("user", "hey", None, Json.obj()))), TypedMap.empty, Json.obj())(using ec, env).awaitf(30.seconds)
        }
      }
      assertEquals(lastToken.get(), token)
    }

    refusedTokens.put("sk-empty", outOfCredit)
    callWith("sk-empty")
    assertEquals(heldBy(provider), QuotaIncidentKind.CreditExhausted.some)
    val startedAt = ProviderQuotas.all.head.startedAt

    // the other account serves: the provider can be used again, the first account is as empty as before
    callWith("sk-full")
    assertEquals(heldBy(provider), None, "a provider that was just served is not held back")
    assertEquals(listModels(provider), List("llama2"))
    assertEquals(ProviderQuotas.all.map(_.kind), Seq(QuotaIncidentKind.CreditExhausted), "the incident of the empty account goes on")

    callWith("sk-empty")
    assertEquals(heldBy(provider), QuotaIncidentKind.CreditExhausted.some)
    assertEquals(ProviderQuotas.all.map(_.startedAt), Seq(startedAt), "still the same episode, so no other alert")
    assertEquals(ProviderQuotas.all.head.providerIds, Set(provider.id))

    refusedTokens.clear()
    callWith("sk-empty")
    assertEquals(ProviderQuotas.all.size, 0, "the account serves again")
  }

  test("replacing the token of a provider ends the incident of the old one") {
    resetAccounts()
    val provider = accountProvider("replaced token", "sk-old")
    client.forEntity("ai-gateway.extensions.cloud-apim.com", "v1", "providers").upsertEntity(provider).awaitf(10.seconds)
    eventually("the provider should be in the state of the extension")(ext.states.provider(provider.id).isDefined)

    refusedTokens.put("sk-old", outOfCredit)
    probe(provider)
    assertEquals(heldBy(provider), QuotaIncidentKind.CreditExhausted.some)

    probe(provider.copy(connection = provider.connection ++ Json.obj("token" -> "sk-new")))
    assertEquals(heldBy(provider), None)
    assertEquals(ProviderQuotas.all.size, 0, "no provider uses the old account any more, its incident is over")
  }

  test("a streamed refusal, whose body is not read, does not turn an empty account into a throttled one") {
    given env: Env = otoroshi.env
    resetAccounts()
    val provider = openAiAccountProvider("streamed", "sk-streamed")
    def stream(): Unit = {
      val answer = provider.getChatClient().get.stream(ChatPrompt(Seq(ChatMessage.input("user", "hey", None, Json.obj()))), TypedMap.empty, Json.obj())(using ec, env).awaitf(30.seconds)
      assert(answer.isLeft, "the call should have been refused")
    }

    refusedTokens.put("sk-streamed", outOfCredit)
    probe(provider)
    val before = ProviderQuotas.all.head
    assertEquals(before.kind, QuotaIncidentKind.CreditExhausted)
    // the server says when to come back, as for a rate limit: it is not what the account waits for
    refusedTokens.put("sk-streamed", rateLimited)
    stream()
    val after = ProviderQuotas.all.head
    assertEquals((after.kind, after.reason, after.retryAt), (before.kind, before.reason, before.retryAt))
    assertEquals(after.hits.get(), 2L, "the streamed refusal is counted all the same")
    assertEquals(listModels(provider), List.empty[String])

    // a refusal that was read and only speaks of a rate limit does
    probe(provider)
    assertEquals(heldBy(provider), QuotaIncidentKind.Throttled.some)

    // alone, a streamed refusal is still throttling
    resetAccounts()
    refusedTokens.put("sk-streamed", rateLimited)
    stream()
    assertEquals(heldBy(provider), QuotaIncidentKind.Throttled.some)
    assert(ProviderQuotas.all.head.retryAt.isDefined, "Retry-After should have been read")
  }

  // writes a provider and waits for the extension to know this version of it
  def save(provider: AiProvider): AiProvider = {
    client.forEntity("ai-gateway.extensions.cloud-apim.com", "v1", "providers").upsertEntity(provider).awaitf(10.seconds)
    eventually("the provider should be in the state of the extension")(
      ext.states.provider(provider.id).exists(p => p.connection == provider.connection && p.provider == provider.provider))
    provider
  }

  test("changing the url or the kind of a provider ends the incident of the server it left") {
    resetAccounts()
    refusedTokens.put("sk-moved", outOfCredit)
    val elsewhere = s"http://localhost:${fallbackPort}"

    val moved = save(accountProvider("moved", "sk-moved"))
    probe(moved)
    assertEquals(heldBy(moved), QuotaIncidentKind.CreditExhausted.some)
    probe(save(moved.copy(connection = moved.connection ++ Json.obj("base_url" -> elsewhere))))
    assertEquals(heldBy(moved), None, "the provider is served by its new server")
    assertEquals(ProviderQuotas.all.size, 0, "no provider uses the old one any more, its incident is over")

    // the same server, asked another way
    val converted = save(accountProvider("converted", "sk-moved"))
    probe(converted)
    assertEquals(heldBy(converted), QuotaIncidentKind.CreditExhausted.some)
    refusedTokens.clear()
    probe(save(openAiAccountProvider("converted", "sk-moved").copy(id = converted.id)))
    assertEquals(heldBy(converted), None)
    assertEquals(ProviderQuotas.all.size, 0)
  }

  test("a target that is served does not end the incident of another target") {
    resetAccounts()
    refusedTokens.put("sk-targets", outOfCredit)
    val shared = s"http://localhost:${sharedPort}"
    val elsewhere = s"http://localhost:${fallbackPort}"
    val base = accountProvider("targets", "sk-targets")
    val provider = save(base.copy(connection = (base.connection - "base_url") ++ Json.obj("targets" -> Json.arr(
      Json.obj("id" -> "refused", "base_url" -> shared),
      Json.obj("id" -> "served", "base_url" -> elsewhere),
    ))))

    // one probe per target, twice: whichever answers last, the refusal of the first one stands
    probe(provider)
    probe(provider)
    assertEquals(ProviderQuotas.all.map(e => (e.endpoint, e.kind)), Seq((shared, QuotaIncidentKind.CreditExhausted)))
    assertEquals(ProviderQuotas.all.head.providerIds, Set(provider.id))
    assert(ProviderQuotas.episodeForProvider(provider.id, shared).isDefined)
    assertEquals(ProviderQuotas.episodeForProvider(provider.id, elsewhere), None)

    // the refused target is taken out of the provider
    probe(save(provider.copy(connection = provider.connection ++ Json.obj("targets" -> Json.arr(Json.obj("id" -> "served", "base_url" -> elsewhere))))))
    assertEquals(ProviderQuotas.all.size, 0)
  }

  test("a model of a kind that has one server per model does not end the incident of another model") {
    given env: Env = otoroshi.env
    resetAccounts()
    val provider = save(AiProvider(
      id = UUID.randomUUID().toString,
      name = "one server per model",
      provider = "ovh-ai-endpoints",
      connection = Json.obj("token" -> "sk-models", "unified" -> false),
      options = Json.obj("model" -> "a"),
    ))
    def answered(model: String, status: Int): Unit =
      ProviderQuotas.record("OVH", s"https://${model}.endpoints.example.com/api/openai_compat/v1/chat/completions", status, None, _ => None, provider.id.some, "sk-models")

    answered("a", 402)
    answered("b", 200)
    assertEquals(heldBy(provider), QuotaIncidentKind.CreditExhausted.some)
    answered("a", 200)
    assertEquals(heldBy(provider), None)
  }

  test("a healthcheck can never be configured to hammer a provider") {
    val parsed = ProviderHealthcheck.format.reads(Json.obj("enabled" -> true, "every" -> 100)).get
    assertEquals(parsed.everyMs, 60000L, "the interval is floored to one minute")
    assertEquals(ProviderHealthcheck.format.reads(Json.obj("enabled" -> true, "max_tokens" -> 0)).get.maxTokens, 1)
    assertEquals(ProviderHealthcheck.disabled.enabled, false, "healthchecks are opt-in")
  }
}
