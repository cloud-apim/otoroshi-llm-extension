package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, DecisionModel, EmbeddingModel, ModerationModel, ProviderHealthcheck}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.{ProviderHealthchecks, ProviderQuotas, QuotaIncidentKind}
import otoroshi.env.Env
import otoroshi.models.EntityLocation
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import reactor.core.publisher.Mono

import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.DurationInt

// The health check of the embedding, moderation and decision models: the same probe on a slow schedule as the one of
// text providers, a word to embed or to moderate, a yes / no question, which finds out an account has no credit left
// before the users do.
class ModelHealthchecksSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  // a server answering `status` with `body` on `path`, counting its calls. One per case
  class Upstream(name: String, path: String, status: Int, body: JsValue) {
    val calls = new AtomicInteger(0)
    val (port, _) = createTestServerWithRoutes(s"healthchecks-$name", routes => routes
      .post(path, (req, response) => req.receive().aggregate().asString().flatMap { _ =>
        calls.incrementAndGet()
        response.status(status).addHeader("Content-Type", "application/json").sendString(Mono.just(body.stringify)).`then`()
      })
    )
    def url: String = s"http://localhost:${port}/v1"
  }

  // an account at zero, as OpenAI says it
  val noCredit: JsValue = Json.obj("error" -> Json.obj("code" -> "insufficient_quota", "message" -> "You exceeded your current quota"))

  val enabled: ProviderHealthcheck = ProviderHealthcheck(enabled = true)

  def connection(urls: String*): JsObject = Json.obj("token" -> "sk-test", "timeout" -> 10000, "base_url" -> urls.head) ++ (
    if (urls.size > 1) Json.obj("targets" -> JsArray(urls.zipWithIndex.map { case (u, i) => Json.obj("id" -> s"t$i", "base_url" -> u) })) else Json.obj()
  )

  def embeddingModel(name: String, healthcheck: Option[ProviderHealthcheck], urls: String*): EmbeddingModel = EmbeddingModel(
    location = EntityLocation.default, id = s"embedding-model_${UUID.randomUUID()}", name = name, description = "", tags = Seq.empty,
    metadata = Map.empty, provider = "openai",
    config = Json.obj("connection" -> connection(urls*), "options" -> Json.obj("model" -> "text-embedding-3-small")),
    healthcheck = healthcheck,
  )

  def moderationModel(name: String, healthcheck: Option[ProviderHealthcheck], urls: String*): ModerationModel = ModerationModel(
    location = EntityLocation.default, id = s"moderation-model_${UUID.randomUUID()}", name = name, description = "", tags = Seq.empty,
    metadata = Map.empty, provider = "openai",
    config = Json.obj("connection" -> connection(urls*), "options" -> Json.obj("model" -> "omni-moderation-latest")),
    healthcheck = healthcheck,
  )

  def decisionModel(name: String, kind: String, healthcheck: Option[ProviderHealthcheck], conn: JsObject): DecisionModel = DecisionModel(
    location = EntityLocation.default, id = s"decision-model_${UUID.randomUUID()}", name = name, description = "", tags = Seq.empty,
    metadata = Map.empty, provider = kind,
    config = Json.obj("connection" -> conn, "options" -> Json.obj("model" -> "jev-1.13.0")),
    healthcheck = healthcheck,
  )

  def ext: AiExtension = otoroshi.env.adminExtensions.extension[AiExtension].get

  def eventually(what: String)(check: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + 10000L
    while (!check && System.currentTimeMillis() < deadline) Thread.sleep(100)
    assert(check, what)
  }

  test("the health check of a model is written only when set, is opt-in and never hammers a server") {
    val without = embeddingModel("without health check", None, "http://localhost:1/v1")
    assert(without.json.select("healthcheck").isEmpty, "no healthcheck is written when there is none")
    assertEquals(EmbeddingModel.format.reads(without.json).get.json, without.json)
    assertEquals(without.healthcheckSettings.enabled, false, "health checks are opt-in")
    val raw = moderationModel("with health check", None, "http://localhost:1/v1").json.asObject ++ Json.obj("healthcheck" -> Json.obj("enabled" -> true, "every" -> 100))
    val parsed = ModerationModel.format.reads(raw).get
    assertEquals(parsed.healthcheckSettings.enabled, true)
    assertEquals(parsed.healthcheckSettings.everyMs, 60000L, "the interval is floored to one minute")
    val decision = decisionModel("with health check", "systemone-compatible", Some(enabled), connection("http://localhost:1/v1"))
    assertEquals(DecisionModel.format.reads(decision.json).get.healthcheck, Some(enabled))
  }

  test("the probe of an embedding model sees an exhausted account, on each of its targets") {
    given env: Env = otoroshi.env
    val a = new Upstream("embeddings-a", "/v1/embeddings", 429, noCredit)
    val b = new Upstream("embeddings-b", "/v1/embeddings", 429, noCredit)
    val model = embeddingModel("broke embeddings", Some(enabled), a.url, b.url)
    // no user call at all, just the probe
    ProviderHealthchecks.probe(model).awaitf(30.seconds)
    assertEquals((a.calls.get(), b.calls.get()), (1, 1), "each target is probed: their quotas are per endpoint")
    val episode = ProviderQuotas.episodeForProvider(model.id)
    assert(episode.isDefined, s"the probe should have opened an episode, got ${ProviderQuotas.all}")
    assertEquals(episode.get.kind, QuotaIncidentKind.CreditExhausted)
  }

  test("the probes of moderation and decision models see an exhausted account") {
    given env: Env = otoroshi.env
    val moderation = new Upstream("moderation", "/v1/moderations", 402, noCredit)
    val decision = new Upstream("decision", "/v1/systemone", 402, Json.obj("detail" -> Json.obj("error_type" -> "payment_required", "message" -> "no credit left")))
    val m = moderationModel("broke moderation", Some(enabled), moderation.url)
    val d = decisionModel("broke decisions", "systemone-compatible", Some(enabled), connection(decision.url))
    ProviderHealthchecks.probe(m).awaitf(30.seconds)
    ProviderHealthchecks.probe(d).awaitf(30.seconds)
    assertEquals((moderation.calls.get(), decision.calls.get()), (1, 1))
    assertEquals(ProviderQuotas.episodeForProvider(m.id).map(_.kind), Some(QuotaIncidentKind.CreditExhausted), s"${ProviderQuotas.all}")
    assertEquals(ProviderQuotas.episodeForProvider(d.id).map(_.kind), Some(QuotaIncidentKind.CreditExhausted), s"${ProviderQuotas.all}")
  }

  test("the scheduler probes the models whose health check is enabled, once per interval, never an emulated decision") {
    val ok = Json.obj("object" -> "list", "model" -> "text-embedding-3-small", "data" -> Json.arr(Json.obj("object" -> "embedding", "index" -> 0, "embedding" -> Json.arr(0.1))))
    val probed = new Upstream("scheduled-embeddings", "/v1/embeddings", 200, ok)
    val disabled = new Upstream("scheduled-moderation", "/v1/moderations", 200, Json.obj("id" -> "modr-1", "model" -> "omni-moderation-latest", "results" -> Json.arr()))
    val text = new Upstream("scheduled-text", "/v1/chat/completions", 200, Json.obj("choices" -> Json.arr()))
    val provider = AiProvider(id = s"provider_${UUID.randomUUID()}", name = "text behind an emulated decision", provider = "openai",
      connection = Json.obj("base_url" -> text.url, "token" -> "sk-test", "timeout" -> 10000), options = Json.obj("model" -> "gpt-4o-mini"))
    val embeddings = embeddingModel("scheduled embeddings", Some(enabled), probed.url)
    val moderation = moderationModel("moderation without health check", Some(ProviderHealthcheck()), disabled.url)
    val emulated = decisionModel("emulated decisions", "llm-emulation", Some(enabled), Json.obj("provider" -> provider.id))
    assert(client.forLlmEntity("providers").upsertEntity(provider).awaitf(10.seconds).createdOrUpdated)
    assert(client.forLlmEntity("embedding-models").upsertEntity(embeddings).awaitf(10.seconds).createdOrUpdated)
    assert(client.forLlmEntity("moderation-models").upsertEntity(moderation).awaitf(10.seconds).createdOrUpdated)
    assert(client.forLlmEntity("decision-models").upsertEntity(emulated).awaitf(10.seconds).createdOrUpdated)
    eventually("the models should be in the state of the extension") {
      ext.states.embeddingModel(embeddings.id).isDefined && ext.states.decisionModel(emulated.id).isDefined && ext.states.moderationModel(moderation.id).isDefined
    }

    ProviderHealthchecks.runDue(otoroshi.env, ext)
    ProviderHealthchecks.runDue(otoroshi.env, ext)
    eventually(s"the embedding model should have been probed, got ${probed.calls.get()} calls")(probed.calls.get() >= 1)
    await(1.second)
    assertEquals(probed.calls.get(), 1, "a model is probed once per interval")
    assertEquals(disabled.calls.get(), 0, "a model whose health check is off is never probed")
    assertEquals(text.calls.get(), 0, "a decision answered by a text provider is left to the health check of that provider")
  }
}
