package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import com.cloud.apim.otoroshi.extensions.aigateway.providers.*
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatMessage, ChatPrompt, LlmExtensionOneOtoroshiServerPerSuite}
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import reactor.core.publisher.Mono
import reactor.netty.http.server.{HttpServerRequest, HttpServerResponse}

import java.nio.charset.StandardCharsets
import java.time.{Instant, LocalTime, ZoneId}
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

// What the refusals of the providers say: which quota is used up, and until when
class QuotaDialectsSuite extends munit.FunSuite {

  private val groqMinute = """{"error":{"message":"Rate limit reached for model `openai/gpt-oss-120b` in organization `org_x` service tier `on_demand` on tokens per minute (TPM): Limit 8000, Used 6000, Requested 4000. Please try again in 15s. Need more tokens? Upgrade to Dev Tier today at https://console.groq.com/settings/billing","type":"tokens","code":"rate_limit_exceeded"}}"""
  private val groqDay = """{"error":{"message":"Rate limit reached for model `llama-3.3-70b-versatile` on requests per day (RPD): Limit 1000, Used 1000, Requested 1. Please try again in 1m26.4s. Need more requests? Upgrade to Dev Tier today at https://console.groq.com/settings/billing","code":"rate_limit_exceeded"}}"""
  private def gemini(quota: String) = s"""[{"error":{"code":429,"message":"You exceeded your current quota, please check your plan and billing details.","status":"RESOURCE_EXHAUSTED","details":[{"@type":"type.googleapis.com/google.rpc.QuotaFailure","violations":[{"quotaId":"$quota"}]},{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"34s"}]}}]"""
  private val openAiEmpty = """{"error":{"message":"You exceeded your current quota, please check your plan and billing details.","type":"insufficient_quota","code":"insufficient_quota"}}"""

  private def kindOf(provider: String, body: String): Option[QuotaIncidentKind] = ProviderQuotas.classify(provider, 429, Some(body)).map(_.kind)

  test("a rate limit that speaks of billing is a rate limit for the providers that word it so, and for them only") {
    assertEquals(kindOf("Groq", groqMinute), Some(QuotaIncidentKind.Throttled))
    assertEquals(kindOf("gemini", gemini("GenerateRequestsPerDayPerProjectPerModel-FreeTier")), Some(QuotaIncidentKind.Throttled))
    // the words of the other providers are read as before
    assertEquals(kindOf("OpenAI", openAiEmpty), Some(QuotaIncidentKind.CreditExhausted))
    assertEquals(kindOf("gemini", openAiEmpty), Some(QuotaIncidentKind.CreditExhausted))
    assertEquals(kindOf("OpenAI", groqMinute), ProviderQuotas.classify(429, Some(groqMinute)).map(_.kind))
    // a 402 of any of them is an account without credit
    assertEquals(ProviderQuotas.classify("Groq", 402, Some(groqMinute)).map(_.kind), Some(QuotaIncidentKind.CreditExhausted))
  }

  test("the date of OpenRouter is read in its own header, for it only") {
    val now = System.currentTimeMillis()
    val header: String => Option[String] = name => if (name.equalsIgnoreCase("X-RateLimit-Reset")) Some((now + 3600000L).toString) else None
    val at = ProviderQuotas.retryAtFrom(QuotaDialects.headers("OpenRouter", header), now).get
    assert(math.abs(at - now - 3600000L) < 2000L, (at - now).toString)
    assertEquals(ProviderQuotas.retryAtFrom(QuotaDialects.headers("OpenAI", header), now), None)
    // Retry-After goes first
    val both: String => Option[String] = name => if (name == "Retry-After") Some("10") else header(name)
    assertEquals(ProviderQuotas.retryAtFrom(QuotaDialects.headers("OpenRouter", both), now), Some(now + 10000L))
  }

  test("the wait and the period written in a body") {
    assertEquals(QuotaDialects.waitOf(groqMinute), Some(15000L))
    assertEquals(QuotaDialects.waitOf(groqDay), Some(86400L))
    assertEquals(QuotaDialects.waitOf(gemini("x")), Some(34000L))
    assertEquals(QuotaDialects.waitOf("Please retry after 2 minutes."), Some(120000L))
    assertEquals(QuotaDialects.waitOf("Try again in 30 seconds"), Some(30000L))
    assertEquals(QuotaDialects.waitOf("Please try again later"), None)
    assertEquals(QuotaDialects.periodOf(groqMinute), None)
    assertEquals(QuotaDialects.periodOf(groqDay), Some("day"))
    assertEquals(QuotaDialects.periodOf(gemini("GenerateRequestsPerDayPerProjectPerModel-FreeTier")), Some("day"))
    assertEquals(QuotaDialects.periodOf(gemini("GenerateRequestsPerMinutePerProjectPerModel-FreeTier")), None)
    assertEquals(QuotaDialects.periodOf("You have used up your daily free allocation of 10,000 neurons."), Some("day"))
    assertEquals(QuotaDialects.periodOf("monthly limit reached"), Some("month"))
    assert(QuotaDialects.misleadingWait(gemini("GenerateRequestsPerDayPerProjectPerModel-FreeTier")))
    assert(!QuotaDialects.misleadingWait(groqDay))
    assert(QuotaDialects.busy("""{"errors":[{"code":3040,"message":"Capacity temporarily exceeded, please try again."}]}"""))
    assert(!QuotaDialects.busy("""{"errors":[{"code":3036,"message":"You have used up your daily free allocation"}]}"""))
    assert(QuotaDialects.upstream("""{"error":{"message":"Provider returned error","metadata":{"provider_name":"Chutes"}}}"""))
  }

  test("a quota starts again at the time of its provider") {
    def next(every: String, zone: String, at: String, now: String): Instant =
      Instant.ofEpochMilli(QuotaReset(every, LocalTime.parse(at), ZoneId.of(zone)).next(Instant.parse(now).toEpochMilli))
    assertEquals(next("day", "UTC", "00:00", "2026-12-30T14:00:00Z"), Instant.parse("2026-12-31T00:00:00Z"))
    assertEquals(next("day", "America/Los_Angeles", "00:00", "2026-12-30T14:00:00Z"), Instant.parse("2026-12-31T08:00:00Z"))
    assertEquals(next("day", "UTC", "16:00", "2026-12-30T14:00:00Z"), Instant.parse("2026-12-30T16:00:00Z"))
    assertEquals(next("day", "UTC", "00:00", "2026-12-31T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z"))
    // the day a clock changes has 23 hours
    assertEquals(next("day", "Europe/Paris", "00:00", "2026-03-28T23:30:00Z"), Instant.parse("2026-03-29T22:00:00Z"))
    assertEquals(next("hour", "UTC", "00:00", "2026-12-30T14:20:00Z"), Instant.parse("2026-12-30T15:00:00Z"))
    // a wednesday
    assertEquals(next("week", "UTC", "00:00", "2026-12-30T14:00:00Z"), Instant.parse("2027-01-04T00:00:00Z"))
    assertEquals(next("month", "UTC", "00:00", "2026-12-30T14:00:00Z"), Instant.parse("2027-01-01T00:00:00Z"))
  }
}

// A quota used up is remembered until it starts again, and nobody asks the provider meanwhile
class QuotaMemorySuite extends LlmExtensionOneOtoroshiServerPerSuite {

  private given env: Env = otoroshi.env
  private lazy val ext = otoroshi.env.adminExtensions.extension[AiExtension].get

  // what each token is answered: a refusal, or an answer when there is none
  private case class Refusal(status: Int, body: String, headers: Map[String, String] = Map.empty)
  private val refusals = new TrieMap[String, Refusal]()
  private val calls = new ConcurrentLinkedQueue[(String, String)]()

  private def chat(req: HttpServerRequest, response: HttpServerResponse): org.reactivestreams.Publisher[Void] =
    req.receive().aggregate().asString().flatMap { raw =>
      val token = Option(req.requestHeaders().get("Authorization")).getOrElse("").stripPrefix("Bearer ")
      val body = Json.parse(raw)
      val model = body.select("model").asOptString.getOrElse("")
      calls.add((token, model))
      val publisher: org.reactivestreams.Publisher[Void] = refusals.get(s"$token/$model").orElse(refusals.get(token)) match {
        case Some(r) =>
          r.headers.foreach { case (k, v) => response.addHeader(k, v) }
          response.status(r.status).addHeader("Content-Type", "application/json").sendString(Mono.just(r.body)).`then`()
        case None if body.select("stream").asOpt[Boolean].contains(true) =>
          val chunk = Json.obj("id" -> "c", "object" -> "chat.completion.chunk", "created" -> 1, "model" -> model, "choices" -> Json.arr(Json.obj("index" -> 0, "delta" -> Json.obj("content" -> token), "finish_reason" -> JsNull)))
          response.status(200).addHeader("Content-Type", "text/event-stream").sendString(Mono.just(s"data: ${chunk.stringify}\n\ndata: [DONE]\n\n")).`then`()
        case None =>
          val answer = Json.obj("id" -> "c", "object" -> "chat.completion", "created" -> 1, "model" -> model,
            "choices" -> Json.arr(Json.obj("index" -> 0, "message" -> Json.obj("role" -> "assistant", "content" -> token), "finish_reason" -> "stop")),
            "usage" -> Json.obj("prompt_tokens" -> 1, "completion_tokens" -> 1, "total_tokens" -> 2))
          response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(answer.stringify)).`then`()
      }
      Mono.from(publisher)
    }

  private val (upstream, _) = createTestServerWithRoutes("quota-memory", routes => routes.post("/chat/completions", (req, response) => chat(req, response)))

  private val dayDone = Refusal(429, """{"error":{"message":"daily limit reached"}}""")
  private val minuteDone = Refusal(429, """{"error":{"message":"slow down"}}""", Map("Retry-After" -> "120"))

  private val memory = Json.obj("enabled" -> true, "scope" -> "account", "reset" -> Json.obj("every" -> "day", "zone" -> "UTC"))

  private def provider(id: String, quotaMemory: JsObject = memory, extra: JsObject = Json.obj()): AiProvider = {
    val json = AiProvider(id = id, name = id, provider = "openai", connection = Json.obj("base_url" -> s"http://127.0.0.1:$upstream", "token" -> id), options = Json.obj("model" -> "m1")).json.asObject
    AiProvider.format.reads(json ++ (if (quotaMemory.value.isEmpty) Json.obj() else Json.obj("quota_memory" -> quotaMemory)) ++ extra).get
  }

  private def router(id: String, mode: String, refs: JsValue*): AiProvider = AiProvider(id = id, name = id, provider = "otoroshi", connection = Json.obj(),
    options = Json.obj("mode" -> s"$mode-router", s"${mode}_router_refs" -> refs, "min_coding_score" -> 0))

  private def ref(id: String, score: Int, model: Option[String] = None): JsObject =
    Json.obj("ref" -> id, "score" -> score, "cost" -> 0) ++ model.map(m => Json.obj("model" -> m)).getOrElse(Json.obj())

  private def install(providers: AiProvider*): Unit = {
    refusals.clear()
    calls.clear()
    QuotaMemory.clear()
    ProviderQuotas.reset()
    providers.foreach(p => client.forEntity("ai-gateway.extensions.cloud-apim.com", "v1", "providers").upsertEntity(p).awaitf(10.seconds))
    known(providers*)
  }

  // the state of the extension, at once
  private def known(providers: AiProvider*): Unit = {
    val ids = providers.map(_.id)
    ext.states.updateProviders(ext.states.allProviders().filterNot(p => ids.contains(p.id)) ++ providers)
  }

  private val prompt = ChatPrompt(Seq(ChatMessage.input("user", "hey", None, Json.obj())))
  private def ask(p: AiProvider, body: JsObject = Json.obj()): Either[JsValue, String] =
    p.getChatClient().get.call(prompt, TypedMap.empty, body).awaitf(30.seconds).map(_.headGeneration.message.content)
  private def stream(p: AiProvider): Either[JsValue, Unit] =
    p.getChatClient().get.stream(prompt, TypedMap.empty, Json.obj("stream" -> true)).awaitf(30.seconds).map(s => { s.runWith(org.apache.pekko.stream.scaladsl.Sink.ignore)(using otoroshi.materializer).awaitf(30.seconds); () })
  private def called: Seq[(String, String)] = calls.asScala.toSeq

  private def nextDay: Long = QuotaReset("day", LocalTime.MIDNIGHT, ZoneId.of("UTC")).next(System.currentTimeMillis())

  private def stored(id: String, model: Option[String] = None): Option[JsValue] =
    otoroshi.env.datastores.rawDataStore.get(QuotaMemoryStore.key(id, model)).awaitf(10.seconds).map(b => Json.parse(b.utf8String))

  private def eventually(what: String)(check: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + 10000L
    while (!check && System.currentTimeMillis() < deadline) Thread.sleep(50)
    assert(check, what)
  }

  test("a provider without quota_memory is written, and called, as before") {
    val plain = provider("qm-plain", Json.obj())
    install(plain, provider("qm-other", Json.obj()), router("qm-r0", "code", ref("qm-plain", 90), ref("qm-other", 10)))
    assert(!plain.json.asObject.keys.contains("quota_memory"), plain.json.stringify)
    refusals.put("qm-plain", dayDone)
    assertEquals(ask(ext.states.provider("qm-r0").get), Right("qm-other"))
    assertEquals(ask(ext.states.provider("qm-r0").get), Right("qm-other"))
    assertEquals(called.count(_._1 == "qm-plain"), 2, "it is asked each time")
    assertEquals(QuotaMemory.all(System.currentTimeMillis()), Seq.empty)
  }

  test("a router leaves a used up provider aside until its quota starts again, whatever was asked first") {
    install(provider("qm-a"), provider("qm-b"), router("qm-r1", "code", ref("qm-a", 90), ref("qm-b", 10)))
    val r = ext.states.provider("qm-r1").get
    refusals.put("qm-a", dayDone)
    assertEquals(ask(r), Right("qm-b"))
    assertEquals(ask(r), Right("qm-b"))
    assertEquals(called.map(_._1), Seq("qm-a", "qm-b", "qm-b"))
    val a = ext.states.provider("qm-a").get
    val entry = QuotaMemory.exhausted(a).get
    assertEquals((entry.from, entry.model, entry.status), ("offer", None, 429))
    assert(math.abs(entry.until - nextDay) < 1000L, entry.toString)
    // written for the others, without the key of the account
    eventually("the quota should be stored")(stored("qm-a").isDefined)
    val json = stored("qm-a").get
    assertEquals(json.select("until_from").asString, "offer")
    assertEquals(json.select("account").asString.length, 32)
    // when the last one is used up too, nobody is called and the answer says when to come back
    refusals.put("qm-b", minuteDone)
    assert(ask(r).isLeft)
    calls.clear()
    val refused = ask(r).left.toOption.get
    assertEquals(called, Seq.empty)
    assertEquals(refused.select("status").asOpt[Int], Some(429))
    assert(refused.select("retry_after").asString.toLong.between(100L, 120L), refused.stringify)
    // another key is another account
    known(a.copy(connection = a.connection ++ Json.obj("token" -> "qm-new")))
    assertEquals(ask(r), Right("qm-new"))
  }

  extension (value: Long) private def between(low: Long, high: Long): Boolean = value >= low && value <= high

  test("the refusal of a streamed call is read like the others") {
    install(provider("qm-stream"))
    val p = ext.states.provider("qm-stream").get
    refusals.put("qm-stream", dayDone)
    assert(stream(p).isLeft)
    assertEquals(QuotaMemory.exhausted(p).map(_.from), Some("offer"))
    // asked by name it is still asked: once served, it is not used up any more, here and in the datastore
    eventually("the quota should be stored")(stored("qm-stream").isDefined)
    refusals.clear()
    assert(stream(p).isRight)
    assertEquals(QuotaMemory.exhausted(p), None)
    eventually("the stored quota should be gone")(stored("qm-stream").isEmpty)
  }

  test("a limit of each model leaves the other models of the account alone, no credit stops them all") {
    install(provider("qm-models", memory ++ Json.obj("scope" -> "model")), router("qm-r2", "code", ref("qm-models", 90, Some("big")), ref("qm-models", 50, Some("small"))))
    val r = ext.states.provider("qm-r2").get
    refusals.put("qm-models/big", minuteDone)
    assertEquals(ask(r), Right("qm-models"))
    assertEquals(ask(r), Right("qm-models"))
    assertEquals(called.map(_._2), Seq("big", "small", "small"))
    // the models the routers ask are among the ones read back from the datastore
    val p = ext.states.provider("qm-models").get
    eventually("the quota of the model should be stored")(stored("qm-models", Some("big")).isDefined)
    assertEquals(QuotaMemoryStore.readAll(Seq(p)).awaitf(10.seconds).map(_.model), Seq(Some("big")))
    refusals.put("qm-models/small", Refusal(402, """{"error":{"message":"no credit"}}"""))
    calls.clear()
    assert(ask(r).isLeft)
    assertEquals(QuotaMemory.exhausted(p).map(e => (e.model, e.kind)), Some((None, "credit_exhausted")))
    // a server behind OpenRouter that is full is not a limit of the account
    install(provider("qm-upstream"))
    refusals.put("qm-upstream", Refusal(429, """{"error":{"message":"Provider returned error","metadata":{"provider_name":"Chutes"}}}"""))
    assert(ask(ext.states.provider("qm-upstream").get).isLeft)
    assertEquals(QuotaMemory.of(ext.states.provider("qm-upstream").get, System.currentTimeMillis()).map(_.model), Seq(Some("m1")))
  }

  test("a model called by its name only stays used up when the nodes read each other again") {
    install(provider("qm-named", memory ++ Json.obj("scope" -> "model")))
    val p = ext.states.provider("qm-named").get
    refusals.put("qm-named/other", minuteDone)
    assert(ask(p, Json.obj("model" -> "other")).isLeft)
    val now = System.currentTimeMillis()
    assertEquals(QuotaMemory.exhausted(p, Some("other"), now).flatMap(_.model), Some("other"))
    assertEquals(QuotaMemory.exhausted(p, None, now), None)
    eventually("the quota of the model should be stored")(stored("qm-named", Some("other")).isDefined)
    Thread.sleep(5)
    ProviderStatesAgent.refresh(otoroshi.env, ext).awaitf(10.seconds)
    assert(QuotaMemory.exhausted(p, Some("other"), System.currentTimeMillis()).isDefined)
    // gone from the datastore, another node having forgotten it: it is over here too
    otoroshi.env.datastores.rawDataStore.del(Seq(QuotaMemoryStore.key("qm-named", Some("other")))).awaitf(10.seconds)
    Thread.sleep(5)
    ProviderStatesAgent.refresh(otoroshi.env, ext).awaitf(10.seconds)
    assertEquals(QuotaMemory.exhausted(p, Some("other"), System.currentTimeMillis()), None)
  }

  test("a fallback and a load balancer go to the next provider without asking the used up one") {
    install(provider("qm-main", extra = Json.obj("provider_fallback" -> "qm-spare")), provider("qm-spare"),
      AiProvider(id = "qm-lb", name = "qm-lb", provider = "loadbalancer", connection = Json.obj(), options = Json.obj("loadbalancing" -> "round_robin", "refs" -> Json.arr(Json.obj("ref" -> "qm-lb1"), Json.obj("ref" -> "qm-lb2")))),
      provider("qm-lb1"), provider("qm-lb2"))
    refusals.put("qm-main", dayDone)
    val main = ext.states.provider("qm-main").get
    assertEquals(ask(main), Right("qm-spare"))
    assertEquals(ask(main), Right("qm-spare"))
    assertEquals(called.map(_._1), Seq("qm-main", "qm-spare", "qm-spare"))
    val lb = ext.states.provider("qm-lb").get
    refusals.put("qm-lb1", dayDone)
    (1 to 2).foreach(_ => ask(lb))
    calls.clear()
    (1 to 4).foreach(_ => assertEquals(ask(lb), Right("qm-lb2")))
    assertEquals(called.map(_._1).toSet, Set("qm-lb2"))
  }

  test("without a date, the wait gets longer, and an answer that left before the refusal ends nothing") {
    install(provider("qm-guess", Json.obj("enabled" -> true)))
    val p = ext.states.provider("qm-guess").get
    val err = Json.obj("status" -> 429, "body" -> Json.obj("error" -> "too many requests"))
    def wait_(): Long = QuotaMemory.exhausted(p).map(e => (e.until - System.currentTimeMillis() + 500L) / 60000L).get
    val before = System.currentTimeMillis() - 5000L
    QuotaMemory.refused(p, None, err, System.currentTimeMillis())
    assertEquals((wait_(), QuotaMemory.exhausted(p).get.from), (1L, "guess"))
    // calls that left together count once
    QuotaMemory.refused(p, None, err, before)
    assertEquals(wait_(), 1L)
    Thread.sleep(5)
    QuotaMemory.refused(p, None, err, System.currentTimeMillis())
    assertEquals(wait_(), 5L)
    // a date of the provider is surer than a guess, whichever is the latest
    QuotaMemory.refused(p, None, err ++ Json.obj("retry_after" -> "60"), System.currentTimeMillis())
    assertEquals((wait_(), QuotaMemory.exhausted(p).get.from), (1L, "provider"))
    QuotaMemory.served(p, None, before)
    assert(QuotaMemory.exhausted(p).isDefined, "this answer left before the refusal")
    Thread.sleep(5)
    QuotaMemory.served(p, None, System.currentTimeMillis())
    assertEquals(QuotaMemory.exhausted(p), None)
    // the errors that are not about a quota are not remembered
    Seq(Json.obj("status" -> 500, "body" -> "boom"), Json.obj("status" -> 401, "body" -> "nope"), Json.obj("error" -> "x"), Json.obj("status" -> 429, "body" -> Json.obj("errors" -> Json.arr(Json.obj("code" -> 3040))))).foreach { e =>
      QuotaMemory.refused(p, None, e, System.currentTimeMillis())
      assertEquals(QuotaMemory.exhausted(p), None, e.stringify)
    }
  }

  test("a wait of a few seconds stays on the node") {
    install(provider("qm-short"))
    val p = ext.states.provider("qm-short").get
    QuotaMemory.refused(p, None, Json.obj("status" -> 429, "body" -> "wait", "retry_after" -> "10"), System.currentTimeMillis())
    assert(QuotaMemory.exhausted(p).isDefined)
    assertEquals(QuotaMemory.untold(System.currentTimeMillis())._1, Seq.empty)
    // it survives what the others say, which know nothing of it
    QuotaMemory.replace(Seq.empty, System.currentTimeMillis() + 1000L)
    assert(QuotaMemory.exhausted(p).isDefined)
    assertEquals(stored("qm-short"), None)
  }

  // ---- the admin api

  private val basic: String = Base64.getEncoder.encodeToString("admin-api-apikey-id:admin-api-apikey-secret".getBytes(StandardCharsets.UTF_8))
  private val base = "/api/extensions/cloud-apim/extensions/ai-extension"
  private def api(method: String, path: String, body: JsValue = null) =
    client.call(method, s"http://otoroshi-api.oto.tools:$port$path", Map("Authorization" -> s"Basic $basic"), Option(body)).awaitf(30.seconds)

  test("a worker tells its leader, which tells the other workers, with durations rather than dates") {
    install(provider("qm-cluster"), provider("qm-nomemory", Json.obj()))
    val p = ext.states.provider("qm-cluster").get
    def entry(id: String): JsObject = Json.obj("provider" -> id, "model" -> JsNull, "account" -> QuotaMemory.accountOf(ext.states.provider("qm-cluster").get), "kind" -> "throttled", "status" -> 429, "reason" -> "x",
      // the dates of a clock that is wrong are not read
      "since" -> 1, "until" -> 2, "until_from" -> "provider", "age" -> 1000, "ttl" -> 600000)
    val pushed = api("PUT", s"$base/cluster/provider-quotas", Json.obj("quotas" -> Json.arr(entry("qm-cluster"), entry("qm-nomemory"), entry("qm-unknown"))))
    assertEquals((pushed.status, pushed.json.select("accepted").as[Int]), (200, 1), pushed.body)
    val left = QuotaMemory.exhausted(p).get.until - System.currentTimeMillis()
    assert(left.between(590000L, 600000L), left.toString)
    assert(stored("qm-cluster").isDefined)
    val read = api("GET", s"$base/cluster/provider-states").json
    assertEquals(read.select("states").as[Seq[JsObject]], Seq.empty)
    val wire = read.select("quotas").as[Seq[JsObject]].find(_.select("provider").asString == "qm-cluster").get
    assert(wire.select("ttl").as[Long].between(580000L, 600000L), wire.stringify)
    // another node reads it back
    QuotaMemory.clear()
    ProviderStatesAgent.refresh(otoroshi.env, ext).awaitf(10.seconds)
    assert(QuotaMemory.exhausted(p).isDefined)
    // served by a call older than the refusal: nothing changes. By a later one: it is over for everyone
    api("PUT", s"$base/cluster/provider-quotas", Json.obj("served" -> Json.arr(Json.obj("provider" -> "qm-cluster", "model" -> JsNull, "age" -> 3600000))))
    assert(QuotaMemory.exhausted(p).isDefined)
    api("PUT", s"$base/cluster/provider-quotas", Json.obj("served" -> Json.arr(Json.obj("provider" -> "qm-cluster", "model" -> JsNull, "age" -> 0))))
    assertEquals(QuotaMemory.exhausted(p), None)
    assertEquals(stored("qm-cluster"), None)
  }

  test("what was forgotten does not come back from a refusal read late") {
    install(provider("qm-late"))
    val p = ext.states.provider("qm-late").get
    refusals.put("qm-late", dayDone)
    assert(ask(p).isLeft)
    eventually("the quota should be stored")(stored("qm-late").isDefined)
    val old = QuotaMemoryStore.readAll(Seq(p)).awaitf(10.seconds)
    val quota = api("GET", s"$base/providers/qm-late/quota").json
    assertEquals(quota.select("exhausted").as[Seq[JsObject]].map(_.select("until_from").asString), Seq("offer"))
    val forgotten = api("DELETE", s"$base/providers/qm-late/quota")
    assertEquals((forgotten.status, forgotten.json.select("forgotten").as[Int]), (200, 1))
    assertEquals(stored("qm-late"), None)
    QuotaMemory.replace(old, System.currentTimeMillis() + 1L)
    assertEquals(QuotaMemory.exhausted(p), None)
    assertEquals(api("DELETE", s"$base/providers/nope/quota").status, 404)
  }

  test("a quota_memory that can not work is refused") {
    val path = "/apis/ai-gateway.extensions.cloud-apim.com/v1/providers"
    def write(quotaMemory: JsValue, token: String = "one"): Int = {
      val json = provider("qm-write", Json.obj()).json.asObject
      api("POST", path, json ++ Json.obj("connection" -> (json.select("connection").as[JsObject] ++ Json.obj("token" -> token)), "quota_memory" -> quotaMemory)).status
    }
    assertEquals(write(Json.obj("enabled" -> true, "scope" -> "planet")), 400)
    assertEquals(write(Json.obj("enabled" -> true, "reset" -> Json.obj("every" -> "decade"))), 400)
    assertEquals(write(Json.obj("enabled" -> true, "reset" -> Json.obj("every" -> "day", "zone" -> "Mars/Base"))), 400)
    assertEquals(write(JsString("yes")), 400)
    assertEquals(write(memory, token = "one,two"), 400)
    assertEquals(write(memory), 201)
    val saved = api("GET", s"$path/qm-write").json.select("quota_memory").as[JsObject]
    assertEquals(saved, Json.obj("enabled" -> true, "scope" -> "account", "reset" -> Json.obj("every" -> "day", "at" -> "00:00", "zone" -> "UTC")))
  }
}
