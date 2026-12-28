package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.*
import com.cloud.apim.otoroshi.extensions.aigateway.analytics.LlmUsageProjection
import com.cloud.apim.otoroshi.extensions.aigateway.entities.*
import otoroshi.env.Env
import otoroshi.models.{ApiKey, Entity, EntityLocation}
import otoroshi.next.models.*
import otoroshi.next.plugins.NgCustomThrottling
import otoroshi.plugins.Keys as OtoroshiKeys
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{LlmTokensRateLimitingValidator, LlmTokensRateLimitingValidatorConfig, LlmTokensRateLimits, OpenAiCompatApi}
import play.api.libs.json.*
import play.api.libs.ws.WSResponse
import reactor.core.publisher.Flux
import reactor.netty.http.server.{HttpServerRequest, HttpServerResponse}

import java.util.UUID
import scala.concurrent.duration.DurationInt

// A fake server whose every call consumes 8 tokens (or 8 pages), and routes limited to 10 of them: two calls go over
// the quota, the third one is refused.
abstract class TokensRateLimitRoutes extends LlmExtensionOneOtoroshiServerPerSuite {

  given env: Env = otoroshi.env

  val callTokens = 8L
  val quota = 10L
  val usage: JsObject = Json.obj("prompt_tokens" -> 6, "completion_tokens" -> 2, "total_tokens" -> callTokens)

  private def chunk(choices: JsArray, more: JsObject = Json.obj()): String = "data: " + (Json.obj(
    "id" -> "chatcmpl-1", "object" -> "chat.completion.chunk", "created" -> 1700000000, "model" -> "a-model", "choices" -> choices,
  ) ++ more).stringify + "\n\n"

  private def delta(content: String, reason: JsValue = JsNull): JsArray =
    Json.arr(Json.obj("index" -> 0, "delta" -> Json.obj("role" -> "assistant", "content" -> content), "finish_reason" -> reason))

  private def json(response: HttpServerResponse, status: Int, body: JsValue) =
    response.status(status).addHeader("Content-Type", "application/json").sendString(Flux.just(body.stringify)).`then`()

  // the api of OpenAI, whose streams say what they consumed in a last chunk of their own, and the OCR one of Mistral
  def fakeApi(name: String, status: Int = 200): String = {
    def answering(req: HttpServerRequest, response: HttpServerResponse)(f: JsValue => org.reactivestreams.Publisher[Void]) =
      req.receive().aggregate().asString().flatMapMany { body =>
        if (status == 200) f(Json.parse(body)) else json(response, status, Json.obj("error" -> Json.obj("message" -> "down")))
      }
    val (port, _) = createTestServerWithRoutes(s"tokens-rate-limit-$name", routes => routes
      .post("/v1/chat/completions", (req, response) => answering(req, response) { body =>
        if (body.select("stream").asOpt[Boolean].contains(true)) {
          response.status(200).addHeader("Content-Type", "text/event-stream").sendString(Flux.just(
            chunk(delta("Hello")),
            chunk(delta(" world", JsString("stop"))),
            chunk(Json.arr(), Json.obj("usage" -> usage)),
            "data: [DONE]\n\n",
          )).`then`()
        } else {
          json(response, 200, Json.obj(
            "id" -> "chatcmpl-1", "object" -> "chat.completion", "created" -> 1700000000, "model" -> "a-model", "usage" -> usage,
            "choices" -> Json.arr(Json.obj("index" -> 0, "message" -> Json.obj("role" -> "assistant", "content" -> "Hello world"), "finish_reason" -> "stop")),
          ))
        }
      })
      .post("/v1/embeddings", (req, response) => answering(req, response) { _ =>
        json(response, 200, Json.obj(
          "object" -> "list", "model" -> "an-embedding-model", "usage" -> Json.obj("prompt_tokens" -> callTokens, "total_tokens" -> callTokens),
          "data" -> Json.arr(Json.obj("object" -> "embedding", "index" -> 0, "embedding" -> Json.arr(0.1, 0.2))),
        ))
      })
      .post("/v1/ocr", (req, response) => answering(req, response) { _ =>
        json(response, 200, Json.obj(
          "model" -> "an-ocr-model", "pages" -> Json.arr(Json.obj("index" -> 0, "markdown" -> "Hello")), "usage_info" -> Json.obj("pages_processed" -> callTokens),
        ))
      })
      .post("/v1/audio/speech", (req, response) => answering(req, response) { _ =>
        response.status(200).addHeader("Content-Type", "audio/mpeg").sendString(Flux.just("fake-audio")).`then`()
      })
    )
    s"http://localhost:$port/v1"
  }

  def connectionTo(url: String): JsObject = Json.obj("base_url" -> url, "token" -> "sk-test", "timeout" -> 10000)

  def provider(name: String, url: String, options: JsObject = Json.obj(), connection: JsObject = Json.obj()): AiProvider = AiProvider(
    id = s"provider_${UUID.randomUUID()}", name = name, provider = "openai",
    connection = connectionTo(url) ++ connection, options = Json.obj("model" -> "a-model") ++ options,
  )

  def eventually(what: String)(check: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + 10000L
    while (!check && System.currentTimeMillis() < deadline) Thread.sleep(100)
    assert(check, what)
  }

  def saved(kind: String, entity: Entity): Unit =
    assert(client.forLlmEntity(kind).upsertEntity(entity).awaitf(10.seconds).createdOrUpdated, s"${entity.theName} should be saved")

  // The unified api, with limits whose windows no test sees the end of
  class LimitedRoute(name: String, limits: Seq[JsObject], refs: JsObject, groups: Seq[String] = Seq("default")) {

    val id: String = UUID.randomUUID().toString

    private val route = NgRoute(
      location = EntityLocation.default,
      id = id,
      name = s"tokens rate limit $name",
      description = s"tokens rate limit $name",
      tags = Seq.empty,
      metadata = Map.empty,
      groups = groups,
      enabled = true,
      debugFlow = false,
      capture = false,
      exportReporting = false,
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"$name.tokensratelimit.oto.tools"))),
      backend = NgBackend.empty.copy(targets = Seq(NgTarget.default)),
      plugins = NgPlugins(limits.map(limit => NgPluginInstance(
        plugin = s"cp:${classOf[LlmTokensRateLimitingValidator].getName}",
        config = NgPluginInstanceConfig(Json.obj("window_millis" -> "600000", "throttling_quota" -> quota.toString, "group_expr" -> "${route.id}") ++ limit)
      )) :+ NgPluginInstance(plugin = s"cp:${classOf[OpenAiCompatApi].getName}", config = NgPluginInstanceConfig(refs)))
    )

    assert(client.forEntity("proxy.otoroshi.io", "v1", "routes").upsertEntity(route).awaitf(10.seconds).createdOrUpdated, "the route should be saved")
    eventually(s"the route '$name' is loaded")(env.proxyState.route(id).isDefined)

    // the answer is read to its end
    def post(path: String, body: JsObject): WSResponse =
      client.call("POST", s"http://$name.tokensratelimit.oto.tools:$port/v1$path", Map.empty, Some(body)).awaitf(30.seconds)

    def chat(stream: Boolean = false, model: String = "a-model"): WSResponse = post("/chat/completions", Json.obj(
      "model" -> model, "stream" -> stream, "messages" -> Json.arr(Json.obj("role" -> "user", "content" -> "Say hello")),
    ))

    def embed(): WSResponse = post("/embeddings", Json.obj("model" -> "an-embedding-model", "input" -> Json.arr("hey")))

    // the counter of the limits on requests by default. It gets to `expected` and stays there: a call is counted once
    def assertCounted(expected: Long, group: String = id, name: String = "LlmTokensRateLimitingValidator-usage"): Unit = {
      def counted: Long = env.datastores.rawDataStore.get(NgCustomThrottling.throttlingKey(name, group)).awaitf(5.seconds).map(_.utf8String.toLong).getOrElse(0L)
      val deadline = System.currentTimeMillis() + 5000L
      while (counted < expected && System.currentTimeMillis() < deadline) Thread.sleep(50)
      Thread.sleep(300)
      assertEquals(counted, expected, s"what is counted for $group")
    }
  }

  def loaded(check: AiExtension => Boolean): Unit =
    eventually("the entities are loaded")(check(env.adminExtensions.extension[AiExtension].get))

  def chatRoute(name: String, limits: Seq[JsObject], providers: AiProvider*): LimitedRoute = {
    providers.foreach(p => saved("providers", p))
    loaded(ext => providers.forall(p => ext.states.provider(p.id).isDefined))
    new LimitedRoute(name, limits, Json.obj("language_model_refs" -> Json.arr(providers.head.id)))
  }

  def header(resp: WSResponse, name: String, unit: String = "Tokens"): Option[Long] = resp.header(s"X-Llm-Ratelimit-$name-$unit").map(_.toLong)

  def assertOk(resp: WSResponse): WSResponse = {
    assertEquals(resp.status, 200, resp.body)
    resp
  }
}

// The 'LLM Tokens rate limiting' plugin counts the tokens of a call once it knows them: with the answer of a
// blocking call, at the end of the stream of a streamed one, whose usage comes in its last chunk, long after its
// headers went. Whatever the way it is asked, a call is counted, and counted once.
class TokensRateLimitSuite extends TokensRateLimitRoutes {

  test("blocking calls are counted with their answer, and refused once the quota is exceeded") {
    val route = chatRoute("blocking", Seq(Json.obj()), provider("blocking", fakeApi("blocking")))
    val first = assertOk(route.chat())
    assertEquals((header(first, "Max"), header(first, "Consumed"), header(first, "Remaining")), (Some(quota), Some(callTokens), Some(quota - callTokens)))
    route.assertCounted(callTokens)
    val second = assertOk(route.chat())
    assertEquals((header(second, "Consumed"), header(second, "Remaining")), (Some(2 * callTokens), Some(0L)))
    route.assertCounted(2 * callTokens)
    assertEquals(route.chat().status, 429)
  }

  test("streamed calls are counted at the end of their stream, and refused once the quota is exceeded") {
    val route = chatRoute("streamed", Seq(Json.obj()), provider("streamed", fakeApi("streamed")))
    val first = assertOk(route.chat(stream = true))
    assert(first.body.contains("Hello") && first.body.contains("[DONE]"), first.body)
    // its headers went before its first token: they say what was consumed until then
    assertEquals((header(first, "Max"), header(first, "Consumed"), header(first, "Remaining")), (Some(quota), Some(0L), Some(quota)))
    route.assertCounted(callTokens)
    val second = assertOk(route.chat(stream = true))
    assertEquals((header(second, "Consumed"), header(second, "Remaining")), (Some(callTokens), Some(quota - callTokens)))
    route.assertCounted(2 * callTokens)
    assertEquals(route.chat(stream = true).status, 429)
    assertEquals(route.chat().status, 429, "blocking and streamed calls share the same counter")
  }

  // the first token timeout reads the stream ahead: the usage of a short answer can be known before its headers go
  test("a stream read ahead by the first token timeout is counted once") {
    val route = chatRoute("readahead", Seq(Json.obj()), provider("read ahead", fakeApi("readahead"), connection = Json.obj("ttft_timeout" -> 5000)))
    val resp = assertOk(route.chat(stream = true))
    assert(resp.body.contains("Hello") && resp.body.contains("[DONE]"), resp.body)
    route.assertCounted(callTokens)
  }

  test("a limit that names no type of model leaves the other types alone, as it always did") {
    val model = EmbeddingModel(EntityLocation.default, UUID.randomUUID().toString, "not limited", "", Seq.empty, Map.empty, "openai", Json.obj("connection" -> connectionTo(fakeApi("nottext"))))
    saved("embedding-models", model)
    loaded(_.states.embeddingModel(model.id).isDefined)
    val route = new LimitedRoute("nottext", Seq(Json.obj()), Json.obj("embedding_model_refs" -> Json.arr(model.id)))
    (1 to 3).foreach(_ => assertOk(route.embed()))
    route.assertCounted(0L)
  }

  test("the configuration of a limit is written as before when it names no type of model") {
    val before = Json.obj("window_millis" -> "60000", "throttling_quota" -> "10", "group_expr" -> "${apikey.id}")
    val config = LlmTokensRateLimitingValidatorConfig.format.reads(before).get
    assertEquals(config.json, before)
    assertEquals(config.onModelCalls, false, "its quota is checked before the body of the request is read")
    val typed = before ++ Json.obj("model_types" -> Json.arr("embedding", "ocr"), "reject_uncountable" -> true)
    assertEquals(LlmTokensRateLimitingValidatorConfig.format.reads(typed).get.json, typed)
    assertEquals(LlmTokensRateLimitingValidatorConfig.format.reads(typed).get.onModelCalls, true)
    assertEquals(LlmTokensRateLimitingValidatorConfig.format.reads(before ++ Json.obj("group_expr" -> "${ctx.ai.model}")).get.onModelCalls, true)
  }
}

// A limit keyed on the provider or the model, or set on some types of model, is checked when the model is called:
// that is when the gateway knows which one it is.
class ModelRateLimitSuite extends TokensRateLimitRoutes {

  private def counter(types: String, unit: String = "tokens"): String = s"LlmTokensRateLimitingValidator-usage-$types-600000-$unit"

  test("each model has its own quota, streamed or not, and a refusal says when to come back") {
    val route = chatRoute("permodel", Seq(Json.obj("group_expr" -> "permodel-${ctx.ai.provider.id}-${ctx.ai.model}-${ctx.ai.model.type}")), provider("per model", fakeApi("permodel")))
    val id = env.adminExtensions.extension[AiExtension].get.states.allProviders().find(_.name == "per model").get.id
    val first = assertOk(route.chat(model = "model-a"))
    assertEquals((header(first, "Max"), header(first, "Consumed"), header(first, "Remaining")), (Some(quota), Some(callTokens), Some(quota - callTokens)))
    route.assertCounted(callTokens, s"permodel-$id-model-a-text", counter("text"))
    val second = assertOk(route.chat(stream = true, model = "model-a"))
    assertEquals(header(second, "Consumed"), Some(callTokens), "the headers of a stream go before its usage is known")
    route.assertCounted(2 * callTokens, s"permodel-$id-model-a-text", counter("text"))
    val refused = route.chat(model = "model-a")
    assertEquals(refused.status, 429, refused.body)
    assertEquals(refused.json.select("rate_limit_exceeded").asOpt[Boolean], Some(true))
    assert(refused.header("Retry-After").exists(v => v.toLong > 0L && v.toLong <= 600L), s"unexpected Retry-After ${refused.header("Retry-After")}")
    assertEquals(route.chat(stream = true, model = "model-a").status, 429)
    assertOk(route.chat(model = "model-b"))
  }

  test("the routes of a service group share its quota, for each model") {
    val target = provider("grouped", fakeApi("grouped"))
    val limits = Seq(Json.obj("group_expr" -> "${service.groups['0']}-${ctx.ai.model}"), Json.obj("group_expr" -> "${service.groups['0']}", "throttling_quota" -> "1000"))
    saved("providers", target)
    loaded(_.states.provider(target.id).isDefined)
    val group = s"group-${UUID.randomUUID()}"
    def route(name: String, group: String) = new LimitedRoute(name, limits, Json.obj("language_model_refs" -> Json.arr(target.id)), Seq(group))
    val (first, second, other) = (route("groupedfirst", group), route("groupedsecond", group), route("groupedother", s"other-$group"))
    assertOk(first.chat(model = "model-a"))
    assertOk(second.chat(model = "model-a"))
    first.assertCounted(2 * callTokens, s"$group-model-a", counter("text"))
    assertEquals(first.chat(model = "model-a").status, 429)
    assertEquals(second.chat(model = "model-a").status, 429)
    assertOk(second.chat(model = "model-b"))
    assertOk(other.chat(model = "model-a"))
    // without the model, checked before the request is read
    first.assertCounted(3 * callTokens, group)
  }

  test("a provider that does not let callers choose the model counts the one it calls") {
    val route = chatRoute("pinned", Seq(Json.obj("group_expr" -> "pinned-${ctx.ai.model}")), provider("pinned", fakeApi("pinned"), options = Json.obj("allow_config_override" -> false)))
    assertOk(route.chat(model = "whatever"))
    assertOk(route.chat(model = "something-else"))
    route.assertCounted(2 * callTokens, "pinned-a-model", counter("text"))
    assertEquals(route.chat(model = "yet-another").status, 429, "another name is not another quota")
  }

  test("a call served by a fallback counts for the provider that served it") {
    val fallback = provider("the fallback", fakeApi("fallback"))
    val primary = provider("the primary", fakeApi("primary", status = 500)).copy(providerFallback = fallback.id.some)
    val route = chatRoute("handedover", Seq(Json.obj("group_expr" -> "${ctx.ai.provider.id}")), primary, fallback)
    val resp = assertOk(route.chat())
    assertEquals(header(resp, "Consumed"), Some(callTokens))
    route.assertCounted(callTokens, fallback.id, counter("text"))
    route.assertCounted(0L, primary.id, counter("text"))
    assertOk(route.chat(stream = true))
    route.assertCounted(2 * callTokens, fallback.id, counter("text"))
    assertEquals(route.chat().status, 429)
  }

  test("the fallback of a load balancer takes over a target that is over its quota") {
    val target = provider("the target", fakeApi("target"))
    val other = provider("the other", fakeApi("other"))
    val balancer = AiProvider(
      id = s"provider_${UUID.randomUUID()}", name = "the balancer", provider = "loadbalancer", connection = Json.obj(),
      options = Json.obj("refs" -> Json.arr(target.id)), providerFallback = other.id.some,
    )
    val route = chatRoute("balanced", Seq(Json.obj("group_expr" -> "${ctx.ai.provider.id}")), balancer, target, other)
    assertOk(route.chat())
    assertOk(route.chat(stream = true))
    route.assertCounted(2 * callTokens, target.id, counter("text"))
    val resp = assertOk(route.chat())
    assertEquals(header(resp, "Consumed"), Some(callTokens), "the headers are the ones of the provider that served the call")
    route.assertCounted(callTokens, other.id, counter("text"))
    route.assertCounted(2 * callTokens, target.id, counter("text"))
    route.assertCounted(0L, balancer.id, counter("text"))
  }

  test("a limit is for the types of model it names, each limit of a route counting apart") {
    val url = fakeApi("types")
    val model = EmbeddingModel(EntityLocation.default, UUID.randomUUID().toString, "limited", "", Seq.empty, Map.empty, "openai", Json.obj("connection" -> connectionTo(url)))
    val text = provider("types", url)
    saved("embedding-models", model)
    saved("providers", text)
    loaded(ext => ext.states.embeddingModel(model.id).isDefined && ext.states.provider(text.id).isDefined)
    val route = new LimitedRoute("types", Seq(
      Json.obj("model_types" -> Json.arr("embedding")),
      Json.obj("model_types" -> Json.arr("text"), "throttling_quota" -> "1000"),
    ), Json.obj("embedding_model_refs" -> Json.arr(model.id), "language_model_refs" -> Json.arr(text.id)))
    assertEquals(header(assertOk(route.embed()), "Consumed"), Some(callTokens))
    route.assertCounted(callTokens, name = counter("embedding"))
    assertOk(route.embed())
    route.assertCounted(2 * callTokens, name = counter("embedding"))
    val refused = route.embed()
    assertEquals(refused.status, 429, refused.body)
    assert(refused.header("Retry-After").isDefined, "a refused embedding says when to come back too")
    val chat = assertOk(route.chat())
    assertEquals((header(chat, "Max"), header(chat, "Consumed")), (Some(1000L), Some(callTokens)))
    route.assertCounted(callTokens, name = counter("text"))
  }

  test("OCR counts pages, apart from the tokens of the other types of the same limit") {
    val url = fakeApi("ocr")
    val ocr = OcrModel(EntityLocation.default, UUID.randomUUID().toString, "limited ocr", "", Seq.empty, Map.empty, "mistral", Json.obj("connection" -> connectionTo(url), "options" -> Json.obj("model" -> "an-ocr-model")))
    val text = provider("ocr", url)
    saved("ocr-models", ocr)
    saved("providers", text)
    loaded(ext => ext.states.ocrModel(ocr.id).isDefined && ext.states.provider(text.id).isDefined)
    val route = new LimitedRoute("ocr", Seq(Json.obj("model_types" -> Json.arr("ocr", "text"))), Json.obj("ocr_model_refs" -> Json.arr(ocr.id), "language_model_refs" -> Json.arr(text.id)))
    val body = Json.obj("model" -> "an-ocr-model", "document" -> Json.obj("type" -> "document_url", "document_url" -> "https://example.com/doc.pdf"))
    val first = assertOk(route.post("/ocr", body))
    assertEquals((header(first, "Max", "Pages"), header(first, "Consumed", "Pages"), header(first, "Consumed")), (Some(quota), Some(callTokens), None))
    assertOk(route.post("/ocr", body))
    route.assertCounted(2 * callTokens, name = counter("ocr+text", "pages"))
    assertEquals(route.post("/ocr", body).status, 429)
    assertOk(route.chat())
    route.assertCounted(callTokens, name = counter("ocr+text"))
  }

  test("a call that never says what it consumed goes through uncounted, unless the limit refuses it") {
    val url = fakeApi("speech")
    val audio = AudioModel(EntityLocation.default, UUID.randomUUID().toString, "limited audio", "", Seq.empty, Map.empty, "openai", Json.obj("connection" -> connectionTo(url), "tts" -> Json.obj("enabled" -> true, "model" -> "tts-1", "voice" -> "alloy")))
    saved("audio-models", audio)
    loaded(_.states.audioModel(audio.id).isDefined)
    val body = Json.obj("model" -> "tts-1", "input" -> "hello", "voice" -> "alloy")
    val refs = Json.obj("audio_model_refs" -> Json.arr(audio.id))
    val lenient = new LimitedRoute("speech", Seq(Json.obj("model_types" -> Json.arr("audio"))), refs)
    assertOk(lenient.post("/audio/speech", body))
    lenient.assertCounted(0L, name = counter("audio"))
    val strict = new LimitedRoute("strictspeech", Seq(Json.obj("model_types" -> Json.arr("audio"), "reject_uncountable" -> true)), refs)
    val refused = strict.post("/audio/speech", body)
    assertEquals(refused.status, 403, refused.body)
    assertEquals(refused.json.select("usage_not_countable").asOpt[Boolean], Some(true))
    val others = new LimitedRoute("otherspeech", Seq(Json.obj("model_types" -> Json.arr("text"), "reject_uncountable" -> true)), refs)
    assertOk(others.post("/audio/speech", body))
  }

  test("the quota of a call can be the one the api key has for the kind of provider") {
    val url = fakeApi("dynamic")
    val target = provider("dynamic", url)
    val limits = Seq(Json.obj(
      "group_expr" -> "dynamic-${apikey.id}-${ctx.ai.provider.kind}",
      "throttling_quota" -> "${apikey.metadata.${ctx.ai.provider.kind}.max:7}",
    ))
    val route = chatRoute("dynamic", limits, target)
    def quotaFor(metadata: Map[String, String]): Option[Long] = {
      val key = ApiKey(clientId = UUID.randomUUID().toString, clientSecret = "secret", clientName = "dynamic", authorizedEntities = Seq.empty, metadata = metadata)
      val attrs = TypedMap.empty
      attrs.put(OtoroshiKeys.ApiKeyKey -> key)
      LlmTokensRateLimits.add(attrs, LlmTokensRateLimitingValidatorConfig.format.reads(Json.obj("window_millis" -> "600000") ++ limits.head).get)
      val answer = target.getChatClient().get.call(ChatPrompt(Seq(ChatMessage.userStrInput("hey"))), attrs, Json.obj("model" -> "a-model"))(using ec, env).awaitf(30.seconds)
      assert(answer.isRight, s"$answer")
      LlmTokensRateLimits.headersOf(attrs).get("X-Llm-Ratelimit-Max-Tokens").map(_.toLong)
    }
    assertEquals(quotaFor(Map("openai.max" -> "123", "anthropic.max" -> "456")), Some(123L))
    assertEquals(quotaFor(Map("anthropic.max" -> "456")), Some(7L), "the value after the colon is for the keys that tell nothing")
    assertEquals(header(assertOk(route.chat()), "Max"), Some(7L), "a call without a key gets it too")
  }

  test("an expression can hold others, whose values are never read as expressions") {
    def flat(expr: String, values: (String, String)*): String = LlmTokensRateLimits.flatten(expr)(e => values.toMap.getOrElse(e, s"[$e]"))
    assertEquals(flat("${apikey.metadata.${ctx.ai.provider.kind}.max}", "${ctx.ai.provider.kind}" -> "openai"), "${apikey.metadata.openai.max}")
    assertEquals(flat("${a.${b.${c}}.${d}:5}-${e}", "${c}" -> "1", "${b.1}" -> "2", "${d}" -> "3"), "${a.2.3:5}-${e}")
    assertEquals(flat("${ctx.ai.model}-${apikey.id}"), "${ctx.ai.model}-${apikey.id}", "expressions side by side are left alone")
    assertEquals(flat("1000"), "1000")
    // a model named by its caller can not give the quota a default value, nor an expression of its own
    assertEquals(flat("${apikey.metadata.max-${ctx.ai.model}}", "${ctx.ai.model}" -> "x:999999"), "${apikey.metadata.max-x_999999}")
    assertEquals(flat("${apikey.metadata.${ctx.ai.model}}", "${ctx.ai.model}" -> "x}${env.SECRET || y"), "${apikey.metadata.x___env.SECRET____y}")
  }

  test("the expression language reads the provider, the model and its type once the model is called") {
    val target = provider("published", fakeApi("published"))
    val attrs = TypedMap.empty
    attrs.put(OtoroshiKeys.ElCtxKey -> Map("requestId" -> "1"))
    val answer = target.getChatClient().get.call(ChatPrompt(Seq(ChatMessage.userStrInput("hey"))), attrs, Json.obj("model" -> "model-a"))(using ec, env).awaitf(30.seconds)
    assert(answer.isRight, s"$answer")
    assertEquals(
      "${ctx.requestId} ${ctx.ai.provider.id} ${ctx.ai.provider.name} ${ctx.ai.provider.kind} ${ctx.ai.model} ${ctx.ai.model.type}".evaluateEl(attrs),
      s"1 ${target.id} published openai model-a text"
    )
    // the partitions of the budgets read the same ones
    assertEquals(BudgetPartition.resolve("${ctx.ai.model}/${ctx.ai.model.type}", TypedMap.empty, target.some, "model-b".some), Some("model-b/text"))
  }

  // `rate_limit_exceeded` is a code of OpenAI: a refusal of the gateway must not be mistaken for one of a provider
  test("the analytics tell a refusal of the gateway from a rate limit of a provider") {
    def kind(err: JsObject): Option[String] = LlmUsageProjection.errorKind(err)
    assertEquals(kind(Json.obj("error" -> "too many tokens used", "rate_limit_exceeded" -> true, "status" -> 429)), Some("too_many_tokens_used"))
    assertEquals(kind(Json.obj("error" -> "too many pages used", "rate_limit_exceeded" -> true, "status" -> 429)), Some("too_many_pages_used"))
    assertEquals(kind(Json.obj("error" -> "the usage of this call can not be counted", "usage_not_countable" -> true, "status" -> 403)), Some("the_usage_of_this_call_can_not_be_counted"))
    assertEquals(kind(Json.obj("status" -> 429, "body" -> Json.obj("error" -> Json.obj("code" -> "rate_limit_exceeded")))), Some("rate_limit_exceeded"))
  }

  test("a decision refused by a rate limit is an error of the model, its fallback can take over") {
    val err = Json.obj("error" -> "too many tokens used", "rate_limit_exceeded" -> true, "status" -> 429, "retry_after" -> "12")
    DecisionErrors.classify(err) match {
      case DecisionErrors.Kind.Upstream(status, body, retryAfter) =>
        assertEquals((status, retryAfter), (429, Some("12")))
        assertEquals(body.at("detail.error_type").asOpt[String], Some("rate_limit_exceeded"))
      case other => fail(s"unexpected $other")
    }
    assert(DecisionErrors.retryable(err))
  }
}
