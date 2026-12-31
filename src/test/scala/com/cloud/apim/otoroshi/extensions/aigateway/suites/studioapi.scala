package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.{JsNull, JsObject, JsValue, Json}
import play.api.libs.ws.WSResponse
import reactor.core.publisher.Mono

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import scala.concurrent.duration.DurationInt

// The admin api of AI Studio drives a whole workspace (providers, keys, budgets, guardrails, routing, presets,
// tools) and must leave the same entities the studio front creates.
class StudioApiSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  val (ollamaPort, _) = createTestServerWithRoutes("ollama-studio", routes => routes
    .get("/api/tags", (_, response) => {
      response
        .status(200)
        .addHeader("Content-Type", "application/json")
        .sendString(Mono.just("""{"models":[{"name":"llama3.2"},{"name":"qwen3"}]}"""))
    })
  )

  // a provider whose key is not accepted: the most common reason a workspace shows no model
  val (unauthorizedPort, _) = createTestServerWithRoutes("openai-unauthorized", routes => routes
    .get("/v1/models", (_, response) => {
      response
        .status(401)
        .addHeader("Content-Type", "application/json")
        .sendString(Mono.just("""{"error":{"message":"Incorrect API key provided"}}"""))
    })
  )

  // a chat provider, for the calls made on behalf of a user
  val (openaiPort, _) = createTestServerWithRoutes("openai-studio", routes => routes
    .post("/v1/chat/completions", (req, response) => req.receive().aggregate().asString().flatMap { _ =>
      response
        .status(200)
        .addHeader("Content-Type", "application/json")
        .sendString(Mono.just(
          """{"id":"chatcmpl-studio","object":"chat.completion","created":1700000000,"model":"gpt-4o-mini",
            |"choices":[{"index":0,"message":{"role":"assistant","content":"hello from the workspace"},"finish_reason":"stop"}],
            |"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}""".stripMargin))
        .`then`()
    })
  )

  def basicOf(id: String, secret: String): String = Base64.getEncoder.encodeToString(s"$id:$secret".getBytes(StandardCharsets.UTF_8))

  val basic: String = basicOf("admin-api-apikey-id", "admin-api-apikey-secret")

  def studioAs(auth: String, method: String, path: String, body: JsValue = null, headers: Map[String, String] = Map.empty): WSResponse =
    client.call(method, s"http://otoroshi-api.oto.tools:$port/api/extensions/cloud-apim/extensions/ai-extension/studio$path", Map("Authorization" -> s"Basic $auth") ++ headers, Option(body)).awaitf(30.seconds)

  def studio(method: String, path: String, body: JsValue = null): WSResponse = studioAs(basic, method, path, body)

  // an api key of the admin api with the rights of its `otoroshi-access-rights` metadata
  def adminApikey(id: String, rights: JsValue): String = {
    val url = s"http://otoroshi-api.oto.tools:$port/apis/apim.otoroshi.io/v1/apikeys"
    val template = client.call("GET", s"$url/_template", Map("Authorization" -> s"Basic $basic"), None).awaitf(30.seconds).json.as[JsObject]
    val created = client.call("POST", url, Map("Authorization" -> s"Basic $basic"), Some(template ++ Json.obj(
      "clientId" -> id,
      "clientSecret" -> s"$id-secret",
      "clientName" -> id,
      "authorizedEntities" -> Json.arr("group_admin-api-group"),
      "metadata" -> Json.obj("otoroshi-access-rights" -> rights.stringify),
    ))).awaitf(30.seconds)
    assert(created.status == 200 || created.status == 201, created.body)
    basicOf(id, s"$id-secret")
  }

  def entity(group: String, plural: String, id: String): Option[JsObject] = {
    val resp = client.call("GET", s"http://otoroshi-api.oto.tools:$port/apis/$group/v1/$plural/$id", Map("Authorization" -> s"Basic $basic"), None).awaitf(30.seconds)
    if (resp.status == 200) resp.json.asOpt[JsObject] else None
  }

  def aiEntity(plural: String, id: String): Option[JsObject] = entity("ai-gateway.extensions.cloud-apim.com", plural, id)

  def route(wsId: String): JsObject = entity("proxy.otoroshi.io", "routes", s"route_ai_studio_$wsId").get

  def compat(wsId: String): JsValue = route(wsId).select("plugins").as[Seq[JsObject]]
    .find(_.select("plugin").asString.endsWith("OpenAiCompatApi")).get.select("config").as[JsValue]

  def expect(resp: WSResponse, status: Int): JsValue = {
    assertEquals(resp.status, status, resp.body)
    if (resp.body.isEmpty) Json.obj() else resp.json
  }

  test("a workspace is fully managed through the studio admin api") {

    assert(expect(studio("GET", "/catalog"), 200).select("providers").as[Seq[JsObject]].exists(_.select("id").asString == "ollama"))

    // workspace
    val ws = expect(studio("POST", "/workspaces", Json.obj("name" -> "Studio API", "description" -> "created from the api")), 201)
    val wsId = ws.select("id").asString
    assertEquals(ws.select("slug").asString, "studio-api")
    assertEquals(route(wsId).select("frontend").select("domains").as[Seq[String]], Seq("studio-api.oto.tools/v1"))
    assertEquals(route(wsId).select("_loc").select("teams").as[Seq[String]], Seq(s"team_ai_studio_$wsId"))
    assert(entity("organize.otoroshi.io", "teams", s"team_ai_studio_$wsId").isDefined)
    assertEquals(route(wsId).select("plugins").as[Seq[JsObject]].map(_.select("plugin").asString.split("\\.").last), Seq("IpAddressAllowedList", "IpAddressBlockList", "MandatoryConsumerPreset", "OpenAiCompatApi"))
    expect(studio("POST", "/workspaces", Json.obj("name" -> "Studio  API!")), 409)
    expect(studio("GET", "/workspaces/nope"), 404)

    // providers
    expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj("kind" -> "openai")), 400) // token required
    val ollama = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj(
      "kind" -> "ollama",
      "base_url" -> s"http://localhost:$ollamaPort",
      "modalities" -> Json.obj("text" -> Json.obj("model" -> "llama3.2")),
    )), 201)
    assertEquals(ollama.select("name").asString, "ollama")
    val ollamaText = ollama.select("entities").select("text").asString
    assert(ollamaText.startsWith("provider_ais_"))
    val ollamaEntity = aiEntity("providers", ollamaText).get
    assertEquals(ollamaEntity.select("metadata").select("ai_studio_workspace").asString, wsId)
    assertEquals(ollamaEntity.select("metadata").select("ai_studio_connection").asString, ollama.select("id").asString)
    assertEquals(ollamaEntity.select("options").select("model").asString, "llama3.2")
    assertEquals(compat(wsId).select("language_model_refs").as[Seq[String]], Seq(ollamaText))
    assertEquals(expect(studio("GET", s"/workspaces/$wsId/providers/${ollama.select("id").asString}/models"), 200).select("models").as[Seq[String]], Seq("llama3.2", "qwen3"))
    assertEquals(expect(studio("GET", s"/workspaces/$wsId/models"), 200).select("models").as[Seq[JsObject]].map(_.select("id").asString), Seq("llama3.2", "qwen3"))
    // what the gateway knows of the models and of the providers
    assert(expect(studio("GET", s"/workspaces/$wsId/models"), 200).select("models").as[Seq[JsObject]].forall(_.select("metadata").select("kinds").asOpt[Seq[String]].contains(Seq("text"))))
    assertEquals(expect(studio("GET", s"/workspaces/$wsId/providers/${ollama.select("id").asString}/models?enriched=true"), 200).select("details").select("qwen3").select("has_cost").asOpt[Boolean], Some(false))
    val openaiInsights = expect(studio("GET", "/catalog"), 200).select("providers").as[Seq[JsObject]].find(_.select("id").asString == "openai").get.select("insights")
    assertEquals(openaiInsights.select("openai_compatible").asOpt[Boolean], Some(true))
    assert(openaiInsights.select("catalog").select("priced").asOpt[Int].exists(_ > 0))

    // a provider can refuse, and stop listing, the models it cannot price
    assertEquals(ollama.select("require_known_costs").asBoolean, false)
    assertEquals(ollamaEntity.select("models").select("require_known_costs").asOpt[Boolean], Some(false))
    val strict = expect(studio("PUT", s"/workspaces/$wsId/providers/${ollama.select("id").asString}", Json.obj("require_known_costs" -> true)), 200)
    assertEquals(strict.select("require_known_costs").asBoolean, true)
    assertEquals(strict.select("modalities").select("text").select("model").asString, "llama3.2")
    assertEquals(aiEntity("providers", ollamaText).get.select("models").select("require_known_costs").asOpt[Boolean], Some(true))
    await(2.seconds)
    assertEquals(expect(studio("GET", s"/workspaces/$wsId/models?force=true"), 200).select("models").as[Seq[JsObject]], Seq.empty[JsObject])
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/providers/${ollama.select("id").asString}", Json.obj("require_known_costs" -> false)), 200).select("require_known_costs").asBoolean, false)
    await(2.seconds)
    assertEquals(expect(studio("GET", s"/workspaces/$wsId/models?force=true"), 200).select("models").as[Seq[JsObject]].map(_.select("id").asString), Seq("llama3.2", "qwen3"))

    // a provider that rejects the key says so, instead of a bare status code nobody can act on
    val refused = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj(
      "kind" -> "openai",
      "name" -> "openai",
      "token" -> "sk-wrong",
      "base_url" -> s"http://localhost:$unauthorizedPort/v1",
      "modalities" -> Json.obj("text" -> Json.obj("model" -> "gpt-4o-mini")),
    )), 201)
    val refusedInfo = expect(studio("GET", s"/workspaces/$wsId/models?force=true"), 200).select("providers").as[Seq[JsObject]]
      .find(_.select("name").asOptString.contains("openai")).get
    assertEquals(refusedInfo.select("error").asString, "the provider rejected the credentials, check the API key")
    assertEquals(refusedInfo.select("error_details").select("error").asString, "bad response code: 401")
    // its default model stays listed, so the workspace is still usable
    assertEquals(refusedInfo.select("default_model").asString, "gpt-4o-mini")
    expect(studio("DELETE", s"/workspaces/$wsId/providers/${refused.select("id").asString}"), 204)

    // api key with a credit limit
    val key = expect(studio("POST", s"/workspaces/$wsId/apikeys", Json.obj("name" -> "my app", "credit_limit" -> Json.obj("usd" -> 10, "period" -> "monthly"))), 201)
    val clientId = key.select("client_id").asString
    assertEquals(key.select("uses_workspace_quotas").asBoolean, true)
    val keyBudgetId = key.select("credit_limit").select("budget_id").asString
    val keyEntity = entity("apim.otoroshi.io", "apikeys", clientId).get
    assertEquals(keyEntity.select("authorizations").as[Seq[JsObject]], Seq(Json.obj("kind" -> "route", "id" -> s"route_ai_studio_$wsId")))
    assert(keyEntity.select("tags").as[Seq[String]].contains(s"ai_studio_ws_$wsId"))
    val keyBudget = aiEntity("ai-budgets", keyBudgetId).get
    assertEquals(keyBudget.select("scope").select("apikeys").as[Seq[String]], Seq(clientId))
    assertEquals(keyBudget.select("duration").as[JsValue], Json.obj("value" -> 30, "unit" -> "day"))
    assertEquals(keyBudget.select("metadata").select("ai_studio_key_limit").asString, clientId)
    expect(studio("POST", s"/workspaces/$wsId/apikeys", Json.obj("name" -> "bad", "credit_limit" -> Json.obj("usd" -> 1, "period" -> "custom"))), 400)
    assertEquals(expect(studio("GET", s"/workspaces/$wsId/apikeys"), 200).as[Seq[JsObject]].map(_.select("name").asString), Seq("my app"))
    // the owner of a key: kept when absent, removed by null, never anything but an email
    assertEquals(key.select("owner").asOpt[String], None)
    expect(studio("POST", s"/workspaces/$wsId/apikeys", Json.obj("name" -> "bad", "owner" -> "jane' OR '1'='1")), 400)
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("owner" -> "jane@acme.io")), 200).select("owner").asString, "jane@acme.io")
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("description" -> "the app")), 200).select("owner").asString, "jane@acme.io")
    assertEquals(entity("apim.otoroshi.io", "apikeys", clientId).get.select("metadata").select("ai_studio_owner").asString, "jane@acme.io")
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("owner" -> JsNull)), 200).select("owner").asOpt[String], None)
    assertEquals(entity("apim.otoroshi.io", "apikeys", clientId).get.select("metadata").select("ai_studio_owner").asOpt[String], None)
    assert(key.select("bearer").asString.nonEmpty)
    // the expiration of a key: kept when absent, removed by null, and a new date enables an expired key again
    assertEquals(key.select("valid_until").asOpt[String], None)
    assertEquals(key.select("expired").asBoolean, false)
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("valid_until" -> "2099-01-31")), 200).select("valid_until").asString, "2099-01-31T23:59:59.999Z")
    assertEquals(entity("apim.otoroshi.io", "apikeys", clientId).get.select("validUntil").asOpt[Long], Some(Instant.parse("2099-01-31T23:59:59.999Z").toEpochMilli))
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("description" -> "the app")), 200).select("valid_until").asString, "2099-01-31T23:59:59.999Z")
    expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("valid_until" -> "next year")), 400)
    val lapsed = expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("valid_until" -> "2020-01-01T00:00:00Z")), 200)
    assertEquals(lapsed.select("expired").asBoolean, true)
    assertEquals(lapsed.select("enabled").asBoolean, false)
    val revived = expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("valid_until" -> JsNull)), 200)
    assertEquals(revived.select("valid_until").asOpt[String], None)
    assertEquals(revived.select("expired").asBoolean, false)
    assertEquals(revived.select("enabled").asBoolean, true)
    assertEquals(entity("apim.otoroshi.io", "apikeys", clientId).get.select("validUntil").asOpt[Long], None)
    // the models of a key: kept when absent, removed by null, and valid regular expressions only
    assertEquals(revived.select("models").as[JsObject], Json.obj("include" -> Json.arr(), "exclude" -> Json.arr()))
    val restricted = expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("models" -> Json.obj("include" -> Json.arr("llama3\\.2", " ollama/qwen.* ", "")))), 200)
    assertEquals(restricted.select("models").as[JsObject], Json.obj("include" -> Json.arr("llama3\\.2", "ollama/qwen.*"), "exclude" -> Json.arr()))
    assertEquals(entity("apim.otoroshi.io", "apikeys", clientId).get.select("metadata").select("ai_models_include").asString, "llama3\\.2,ollama/qwen.*")
    assertEquals(entity("apim.otoroshi.io", "apikeys", clientId).get.select("metadata").select("ai_models_exclude").asOpt[String], None)
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("models" -> Json.obj("exclude" -> Json.arr("ollama###.*preview")))), 200).select("models").as[JsObject],
      Json.obj("include" -> Json.arr("llama3\\.2", "ollama/qwen.*"), "exclude" -> Json.arr("ollama###.*preview")))
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("name" -> "my app")), 200).select("models").select("exclude").as[Seq[String]], Seq("ollama###.*preview"))
    expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("models" -> Json.obj("include" -> Json.arr("a{1,2}")))), 400)
    expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("models" -> Json.obj("include" -> Json.arr("gpt-(4")))), 400)
    expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("models" -> "gpt-4o")), 400)
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/apikeys/$clientId", Json.obj("models" -> JsNull)), 200).select("models").as[JsObject], Json.obj("include" -> Json.arr(), "exclude" -> Json.arr()))
    assert(entity("apim.otoroshi.io", "apikeys", clientId).get.select("metadata").select("ai_models_include").asOpt[String].isEmpty)
    assertEquals(entity("apim.otoroshi.io", "apikeys", clientId).get.select("metadata").select("ai_studio_workspace").asString, wsId)
    // a new secret, which also drops a pending rotation secret
    val pending = entity("apim.otoroshi.io", "apikeys", clientId).get
    val previousSecret = pending.select("clientSecret").asString
    val withRotation = pending ++ Json.obj("rotation" -> (pending.select("rotation").as[JsObject] ++ Json.obj("nextSecret" -> "pending-secret")))
    assertEquals(client.call("PUT", s"http://otoroshi-api.oto.tools:$port/apis/apim.otoroshi.io/v1/apikeys/$clientId", Map("Authorization" -> s"Basic $basic"), Some(withRotation)).awaitf(30.seconds).status, 200)
    assertEquals(entity("apim.otoroshi.io", "apikeys", clientId).get.select("rotation").select("nextSecret").asOpt[String], Some("pending-secret"))
    val renewed = expect(studio("POST", s"/workspaces/$wsId/apikeys/$clientId/_reset-secret"), 200)
    val renewedEntity = entity("apim.otoroshi.io", "apikeys", clientId).get
    val renewedSecret = renewedEntity.select("clientSecret").asString
    assertNotEquals(renewedSecret, previousSecret)
    assert(renewedSecret.matches("^[a-z0-9]{64}$"), renewedSecret)
    assertEquals(renewedEntity.select("rotation").select("nextSecret").asOpt[String], None)
    assertEquals(renewed.select("client_secret").asString, renewedSecret)
    assert(renewed.select("bearer").asString.nonEmpty)
    assertNotEquals(renewed.select("bearer").asString, key.select("bearer").asString)
    assertEquals(renewed.select("name").asString, "my app")
    assertEquals(renewed.select("enabled").asBoolean, true)
    assertEquals(renewedEntity.select("metadata").select("ai_studio_workspace").asString, wsId)
    expect(studio("POST", s"/workspaces/$wsId/apikeys/nope/_reset-secret"), 404)

    // a second provider with two capabilities, then one of them disabled
    val openai = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj(
      "kind" -> "openai",
      "token" -> "sk-test",
      "modalities" -> Json.obj("embedding" -> Json.obj("enabled" -> true)),
    )), 201)
    val openaiText = openai.select("entities").select("text").asString
    val openaiEmbedding = openai.select("entities").select("embedding").asString
    assertEquals(openai.select("modalities").select("embedding").select("model").asString, "text-embedding-3-small")
    assertEquals(compat(wsId).select("language_model_refs").as[Seq[String]], Seq(ollamaText, openaiText))
    assertEquals(compat(wsId).select("embedding_model_refs").as[Seq[String]], Seq(openaiEmbedding))
    expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj("kind" -> "ollama", "name" -> "ollama")), 409)
    val updated = expect(studio("PUT", s"/workspaces/$wsId/providers/${openai.select("id").asString}", Json.obj("modalities" -> Json.obj("embedding" -> Json.obj("enabled" -> false)))), 200)
    assert(updated.select("entities").select("embedding").isEmpty)
    assert(aiEntity("embedding-models", openaiEmbedding).isEmpty)
    assertEquals(compat(wsId).select("embedding_model_refs").as[Seq[String]], Seq.empty[String])
    assertEquals(aiEntity("providers", openaiText).get.select("connection").select("token").asString, "sk-test")

    // budgets
    val budget = expect(studio("POST", s"/workspaces/$wsId/budgets", Json.obj("name" -> "workspace budget", "usd" -> 100)), 201)
    assertEquals(budget.select("scope").asString, "workspace")
    assertEquals(budget.select("period").asString, "monthly")
    val budgetEntity = aiEntity("ai-budgets", budget.select("id").asString).get
    assertEquals(budgetEntity.select("scope").select("rules").as[Seq[JsObject]].map(r => (r.select("path").asString, r.select("value").asString)), Seq(("$.provider.metadata.ai_studio_workspace", wsId)))
    expect(studio("POST", s"/workspaces/$wsId/budgets", Json.obj("name" -> "no limit")), 400)
    expect(studio("POST", s"/workspaces/$wsId/budgets", Json.obj("name" -> "bad key", "usd" -> 1, "scope" -> "apikey", "apikeys" -> Json.arr("unknown"))), 400)
    val narrowed = expect(studio("PUT", s"/workspaces/$wsId/budgets/${budget.select("id").asString}", Json.obj("scope" -> "custom", "users" -> Json.arr("john@oto.tools"), "tokens" -> 1000)), 200)
    assertEquals(narrowed.select("users").as[Seq[String]], Seq("john@oto.tools"))
    assertEquals(narrowed.select("usd").as[BigDecimal], BigDecimal(100))
    assertEquals(narrowed.select("tokens").as[BigDecimal], BigDecimal(1000))
    assertEquals(expect(studio("GET", s"/workspaces/$wsId/budgets"), 200).as[Seq[JsObject]].size, 2)

    // guardrails and model access apply to every provider of the workspace
    val guardrails = expect(studio("PUT", s"/workspaces/$wsId/guardrails", Json.obj("items" -> Json.arr(
      Json.obj("id" -> "regex", "config" -> Json.obj("deny" -> Json.arr(".*forbidden.*")),
        // this one only applies to the calls of two api keys
        "filters" -> Json.arr(Json.obj("from" -> "${apikey.id}", "value" -> "ContainedIn(key_a, key_b)"))),
      Json.obj("id" -> "prompt_injection"),
    ))), 200)
    assertEquals(guardrails.select("mixed").asBoolean, false)
    Seq(ollamaText, openaiText).foreach { id =>
      val items = aiEntity("providers", id).get.select("guardrails").as[Seq[JsObject]]
      assertEquals(items.map(_.select("id").asString), Seq("regex", "prompt_injection"))
      assert(Seq(ollamaText, openaiText).contains(items(1).select("config").select("provider").asString))
      assertEquals(items(1).select("config").select("max_injection_score").as[Int], 90)
      assertEquals(items.head.select("before").asBoolean, true)
      assertEquals(items.head.select("filters").as[Seq[JsObject]], Seq(Json.obj("from" -> "${apikey.id}", "value" -> "ContainedIn(key_a, key_b)")))
      // a guardrail without filters applies to every call
      assertEquals(items(1).select("filters").as[Seq[JsObject]], Seq.empty)
    }
    expect(studio("PUT", s"/workspaces/$wsId/guardrails", Json.obj("items" -> Json.arr(Json.obj("id" -> "nope")))), 400)
    expect(studio("PUT", s"/workspaces/$wsId/guardrails", Json.obj("items" -> Json.arr(
      Json.obj("id" -> "regex", "filters" -> Json.arr(Json.obj("from" -> "${apikey.id}")))
    ))), 400)
    expect(studio("PUT", s"/workspaces/$wsId/model-access", Json.obj("include" -> Json.arr("llama*"))), 200)
    assertEquals(aiEntity("providers", openaiText).get.select("models").select("include").as[Seq[String]], Seq("llama*"))

    // routing
    val balancer = expect(studio("POST", s"/workspaces/$wsId/load-balancers", Json.obj("name" -> "Balanced Pool")), 201)
    assertEquals(balancer.select("name").asString, "balanced_pool")
    assertEquals(balancer.select("targets").as[Seq[JsObject]].map(_.select("ref").asString).toSet, Set(ollamaText, openaiText))
    expect(studio("POST", s"/workspaces/$wsId/load-balancers", Json.obj("name" -> "balanced_pool")), 409)
    val twoModels = expect(studio("PUT", s"/workspaces/$wsId/load-balancers/${balancer.select("id").asString}", Json.obj("targets" -> Json.arr(
      Json.obj("ref" -> openaiText, "model" -> "gpt-4o-mini"), Json.obj("ref" -> openaiText, "model" -> "gpt-4o"),
    ))), 200)
    assertEquals(twoModels.select("targets").as[Seq[JsObject]].map(_.select("model").asString), Seq("gpt-4o-mini", "gpt-4o"))
    assertEquals(aiEntity("providers", balancer.select("id").asString).get.select("options").select("refs").as[Seq[JsObject]].map(_.select("model").asString), Seq("gpt-4o-mini", "gpt-4o"))
    val router = expect(studio("POST", s"/workspaces/$wsId/routers", Json.obj("auto_router_refs" -> Json.arr(ollamaText, openaiText), "cost_quality_tradeoff" -> 42)), 201)
    assertEquals(router.select("modes").as[Seq[String]], Seq("auto"))
    // a candidate given with a model keeps it when the candidates are later given as ids
    expect(studio("PUT", s"/workspaces/$wsId/routers/${router.select("id").asString}", Json.obj("auto_router_refs" -> Json.arr(Json.obj("ref" -> openaiText, "model" -> "gpt-4o-mini"), ollamaText), "auto_router_classifier_model" -> "gpt-4o-mini")), 200)
    val kept = expect(studio("PUT", s"/workspaces/$wsId/routers/${router.select("id").asString}", Json.obj("auto_router_refs" -> Json.arr(openaiText, ollamaText))), 200)
    assertEquals(kept.select("auto_router_refs").as[Seq[JsValue]], Seq(Json.obj("ref" -> openaiText, "model" -> "gpt-4o-mini"), play.api.libs.json.JsString(ollamaText)))
    assertEquals(kept.select("auto_router_classifier_model").asString, "gpt-4o-mini")
    assertEquals(router.select("cost_quality_tradeoff").as[BigDecimal], BigDecimal(10))
    // a candidate ranked on a score and a cost of its own keeps them when it is given again as an id
    val routerId = router.select("id").asString
    val ranked = Json.obj("ref" -> openaiText, "model" -> "gpt-4o-mini", "score" -> 42, "cost" -> 2)
    expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("auto_router_refs" -> Json.arr(ranked, ollamaText))), 200)
    val rankedKept = expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("auto_router_refs" -> Json.arr(openaiText, ollamaText))), 200)
    assertEquals(rankedKept.select("auto_router_refs").as[Seq[JsValue]].head, ranked)
    assertEquals(aiEntity("providers", routerId).get.at("options.auto_router_refs").as[Seq[JsValue]].head, ranked)
    // a router set to one routing model answers any model it is asked for
    expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("mode" -> "nope")), 400)
    expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("mode" -> "smart")), 400)
    val moded = expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("mode" -> "auto-router")), 200)
    assertEquals(moded.select("mode").asOptString, Some("auto"))
    assertEquals(aiEntity("providers", routerId).get.at("options.mode").asOptString, Some("auto-router"))
    // named endpoints: each one a routing model, its own options over the ones of the router
    expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("endpoints" -> Json.arr(Json.obj("name" -> "a/b", "mode" -> "code")))), 400)
    expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("endpoints" -> Json.arr(Json.obj("name" -> "helper")))), 400)
    expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("endpoints" -> Json.arr(Json.obj("name" -> "helper", "mode" -> "intent")))), 400)
    expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("endpoints" -> Json.arr(Json.obj("name" -> "helper", "mode" -> "code", "code_router_refs" -> Json.arr("provider_of_another_workspace"))))), 400)
    expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("endpoints" -> Json.arr(Json.obj("name" -> "helper", "mode" -> "auto"), Json.obj("name" -> "helper", "mode" -> "auto")))), 400)
    val named = expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("endpoints" -> Json.arr(
      Json.obj("name" -> "support", "mode" -> "auto-router"),
      Json.obj("name" -> "assistant", "mode" -> "code", "code_router_refs" -> Json.arr(Json.obj("ref" -> ollamaText, "score" -> 10, "cost" -> 1)), "min_coding_score" -> 3),
    ))), 200)
    assertEquals(named.select("endpoints").as[Seq[JsObject]].map(e => (e.select("name").asString, e.select("mode").asString)), Seq("assistant" -> "code", "support" -> "auto"))
    val storedEndpoints = aiEntity("providers", routerId).get.at("options.endpoints").as[JsObject]
    assertEquals(storedEndpoints.select("assistant").as[JsObject], Json.obj("mode" -> "code-router", "code_router_refs" -> Json.arr(Json.obj("ref" -> ollamaText, "score" -> 10, "cost" -> 1)), "min_coding_score" -> 1))
    assertEquals(storedEndpoints.select("support").as[JsObject], Json.obj("mode" -> "auto-router"), "an endpoint giving no candidates routes on the ones of the router")
    // the models of the workspace are the named ones of the router
    val listedModels = expect(studio("GET", s"/workspaces/$wsId/models?force=true"), 200).select("models").as[Seq[JsObject]].map(_.select("id").asString)
    assert(Seq("assistant", "support").forall(m => listedModels.exists(_.endsWith(s"/$m"))), s"the named models of the router should be listed, got $listedModels")
    assert(!listedModels.exists(_.endsWith("-router")), s"a router with named models answers their names only, got $listedModels")
    // what an endpoint is not given it keeps, an empty value gives it the option of the router back
    val keptEndpoints = expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("endpoints" -> Json.arr(
      Json.obj("name" -> "assistant", "min_coding_score" -> JsNull), Json.obj("name" -> "support", "cost_quality_tradeoff" -> 2),
    ))), 200)
    assertEquals(keptEndpoints.select("endpoints").as[Seq[JsObject]], Seq(
      Json.obj("name" -> "assistant", "mode" -> "code", "code_router_refs" -> Json.arr(Json.obj("ref" -> ollamaText, "score" -> 10, "cost" -> 1))),
      Json.obj("name" -> "support", "mode" -> "auto", "cost_quality_tradeoff" -> 2),
    ))
    assertEquals(keptEndpoints.select("auto_router_refs").as[Seq[JsValue]].head, ranked, "the router keeps its own options")
    val cleared = expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("endpoints" -> JsNull, "mode" -> JsNull)), 200)
    assertEquals((cleared.select("endpoints").as[Seq[JsObject]], cleared.select("mode").asOptString), (Seq.empty, None))
    assertEquals(aiEntity("providers", routerId).get.at("options.endpoints").asOpt[JsValue], Some(JsNull))
    expect(studio("POST", s"/workspaces/$wsId/routers", Json.obj("name" -> "empty")), 400)
    assertEquals(compat(wsId).select("language_model_refs").as[Seq[String]], Seq(ollamaText, openaiText, balancer.select("id").asString, router.select("id").asString))
    val routing = expect(studio("PUT", s"/workspaces/$wsId/routing", Json.obj("default_provider" -> openaiText, "fallbacks" -> Json.obj(openaiText -> ollamaText))), 200)
    assertEquals(routing.select("default_provider").asString, openaiText)
    assertEquals(routing.select("providers").as[Seq[JsObject]].find(_.select("id").asString == openaiText).get.select("chain").as[Seq[JsObject]].map(_.select("id").asString), Seq(openaiText, ollamaText))
    assertEquals(compat(wsId).select("language_model_refs").as[Seq[String]].head, openaiText)
    assertEquals(aiEntity("providers", openaiText).get.select("provider_fallback").asString, ollamaText)
    expect(studio("DELETE", s"/workspaces/$wsId/routers/${router.select("id").asString}"), 204)
    assert(!compat(wsId).select("language_model_refs").as[Seq[String]].contains(router.select("id").asString))

    // presets
    val preset = expect(studio("POST", s"/workspaces/$wsId/presets", Json.obj("name" -> "support assistant", "system" -> "You are concise")), 201)
    assertEquals(preset.select("name").asString, "support-assistant")
    val presetId = preset.select("id").asString
    assertEquals(aiEntity("prompt-contexts", presetId).get.select("pre_messages").as[Seq[JsObject]], Seq(Json.obj("role" -> "system", "content" -> "You are concise")))
    assert(aiEntity("providers", ollamaText).get.select("context").select("contexts").as[Seq[String]].contains(presetId))
    assertEquals(compat(wsId).select("context_refs").as[Seq[String]], Seq(presetId))
    expect(studio("PUT", s"/workspaces/$wsId/presets/$presetId", Json.obj("providers" -> Json.arr(openaiText))), 200)
    assert(!aiEntity("providers", ollamaText).get.select("context").select("contexts").as[Seq[String]].contains(presetId))

    // tools
    val search = expect(studio("POST", s"/workspaces/$wsId/tools/search", Json.obj("name" -> "web", "search_provider" -> "tavily", "token" -> "tvly-test")), 201)
    val searchEntity = aiEntity("search-engines", search.select("id").asString).get
    assertEquals(searchEntity.select("provider").asString, "tavily")
    assert(searchEntity.select("config").select("connection").select("base_url").asString.contains("tavily"))
    assertEquals(searchEntity.select("config").select("connection").select("token").asString, "tvly-test")
    assert(aiEntity("providers", openaiText).get.select("options").select("search_engines").as[Seq[String]].contains(search.select("id").asString))
    val function = expect(studio("POST", s"/workspaces/$wsId/tools/functions", Json.obj(
      "name" -> "weather",
      "url" -> "https://weather.oto.tools",
      "providers" -> Json.arr(ollamaText),
      "parameters" -> Json.obj("type" -> "object", "properties" -> Json.obj("city" -> Json.obj("type" -> "string")), "required" -> Json.arr("city")),
    )), 201)
    val functionEntity = aiEntity("tool-functions", function.select("id").asString).get
    assertEquals(functionEntity.select("backend").select("options").select("url").asString, "https://weather.oto.tools")
    assertEquals(function.select("providers").as[Seq[String]], Seq(ollamaText))
    // a provider connected after the tools is given all of them, unless the body picks some
    val searchId = search.select("id").asString
    val functionId = function.select("id").asString
    val late = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj("kind" -> "ollama", "name" -> "late", "base_url" -> s"http://localhost:$ollamaPort")), 201)
    val lateId = late.select("id").asString
    assertEquals(late.select("tools").as[Seq[String]].toSet, Set(searchId, functionId))
    val lateOptions = aiEntity("providers", late.select("entities").select("text").asString).get.select("options")
    assertEquals(lateOptions.select("tool_functions").as[Seq[String]], Seq(functionId))
    assertEquals(lateOptions.select("search_engines").as[Seq[String]], Seq(searchId))
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/providers/$lateId", Json.obj("tools" -> Json.arr(searchId))), 200).select("tools").as[Seq[String]], Seq(searchId))
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/providers/$lateId", Json.obj("description" -> "kept")), 200).select("tools").as[Seq[String]], Seq(searchId))
    expect(studio("PUT", s"/workspaces/$wsId/providers/$lateId", Json.obj("tools" -> Json.arr("tool-function_nope"))), 400)
    val picked = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj("kind" -> "ollama", "name" -> "picked", "base_url" -> s"http://localhost:$ollamaPort", "tools" -> Json.arr())), 201)
    assertEquals(picked.select("tools").as[Seq[String]], Seq.empty[String])
    expect(studio("DELETE", s"/workspaces/$wsId/providers/$lateId"), 204)
    expect(studio("DELETE", s"/workspaces/$wsId/providers/${picked.select("id").asString}"), 204)
    // the form speaks json schema, the entity stores the properties and the required ones next to them,
    // so what models and MCP clients are given is a valid schema and not a schema nested in a schema
    assertEquals(functionEntity.select("parameters").as[JsObject], Json.obj("city" -> Json.obj("type" -> "string")))
    assertEquals(functionEntity.select("required").as[Seq[String]], Seq("city"))
    assertEquals(function.select("parameters").select("properties").select("city").select("type").asString, "string")
    // the studio only writes the fields it shows: the rest of the backend options survives an update
    client.call("PUT", s"http://otoroshi-api.oto.tools:$port/apis/ai-gateway.extensions.cloud-apim.com/v1/tool-functions/${function.select("id").asString}",
      Map("Authorization" -> s"Basic $basic", "Content-Type" -> "application/json"),
      Some(functionEntity ++ Json.obj("backend" -> (functionEntity.select("backend").as[JsObject] ++ Json.obj(
        "options" -> (functionEntity.select("backend").select("options").as[JsObject] ++ Json.obj("response_at" -> "data.result"))
      ))))).awaitf(10.seconds)
    expect(studio("PUT", s"/workspaces/$wsId/tools/functions/${function.select("id").asString}", Json.obj("description" -> "renamed")), 200)
    assertEquals(aiEntity("tool-functions", function.select("id").asString).get.select("backend").select("options").select("response_at").asString, "data.result")
    expect(studio("POST", s"/workspaces/$wsId/tools/mcp", Json.obj("name" -> "no url")), 400)
    expect(studio("GET", s"/workspaces/$wsId/tools/nope"), 404)

    // the ready-made web_fetch function: one template name instead of the whole form
    expect(studio("POST", s"/workspaces/$wsId/tools/functions", Json.obj("template" -> "nope")), 400)
    val webFetch = expect(studio("POST", s"/workspaces/$wsId/tools/functions", Json.obj("template" -> "web_fetch")), 201)
    assertEquals(webFetch.select("name").asString, "web_fetch")
    assertEquals(webFetch.select("kreuzberg").asBoolean, true)
    val webFetchEntity = aiEntity("tool-functions", webFetch.select("id").asString).get
    val webFetchOptions = webFetchEntity.select("backend").select("options")
    assertEquals(webFetchOptions.select("url").asString, "${url}")
    assertEquals(webFetchOptions.select("kreuzberg").asBoolean, true)
    assertEquals(webFetchEntity.select("required").as[Seq[String]], Seq("url"))
    // a template only makes sense on creation
    expect(studio("PUT", s"/workspaces/$wsId/tools/functions/${webFetch.select("id").asString}", Json.obj("template" -> "web_fetch")), 400)
    expect(studio("DELETE", s"/workspaces/$wsId/tools/functions/${webFetch.select("id").asString}"), 204)
    // mcp connectors are created on the stateless revision of the protocol
    val connector = expect(studio("POST", s"/workspaces/$wsId/tools/mcp", Json.obj("name" -> "github", "url" -> "https://mcp.oto.tools/mcp")), 201)
    assertEquals(connector.select("transport").asString, "http_2026_07_28")
    val connectorId = connector.select("id").asString
    assertEquals(aiEntity("mcp-connectors", connectorId).get.select("transport").select("kind").asString, "http_2026_07_28")
    // and an update does not change the transport of a connector created elsewhere
    expect(studio("PUT", s"/workspaces/$wsId/tools/mcp/$connectorId", Json.obj("name" -> "github renamed")), 200)
    assertEquals(aiEntity("mcp-connectors", connectorId).get.select("transport").select("kind").asString, "http_2026_07_28")
    expect(studio("DELETE", s"/workspaces/$wsId/tools/mcp/$connectorId"), 204)

    // mcp server: a virtual server exposed on /mcp of the workspace route
    val noServer = expect(studio("GET", s"/workspaces/$wsId/mcp-server"), 200)
    assertEquals(noServer.select("served").asBoolean, false)
    assert(noServer.select("url").asString.endsWith("/v1/mcp"), noServer.select("url").asString)
    expect(studio("PUT", s"/workspaces/$wsId/mcp-server", Json.obj("name" -> "")), 400)
    expect(studio("PUT", s"/workspaces/$wsId/mcp-server", Json.obj("name" -> "tools", "functions" -> Json.arr("not-of-this-workspace"))), 400)
    val mcpServer = expect(studio("PUT", s"/workspaces/$wsId/mcp-server", Json.obj(
      "name" -> "Studio tools",
      "functions" -> Json.arr(function.select("id").asString),
    )), 200)
    assertEquals(mcpServer.select("served").asBoolean, true)
    assertEquals(mcpServer.select("functions").as[Seq[String]], Seq(function.select("id").asString))
    val serverId = mcpServer.select("id").asString
    assertEquals(compat(wsId).select("mcp_server_ref").asString, serverId)
    val serverEntity = aiEntity("mcp-virtual-servers", serverId).get
    assertEquals(serverEntity.select("config").select("refs").as[Seq[String]], Seq(function.select("id").asString))
    // the activity of the workspace needs the audit events, whatever the caller asked for
    assertEquals(serverEntity.select("config").select("emit_audit_events").asBoolean, true)
    assertEquals(serverEntity.select("metadata").select("ai_studio_workspace").asString, wsId)
    // a partial update keeps what it does not name, on the entity as on the form
    expect(studio("PUT", s"/workspaces/$wsId/mcp-server", Json.obj("enabled" -> false)), 200)
    val disabledServer = aiEntity("mcp-virtual-servers", serverId).get
    assertEquals(disabledServer.select("enabled").asBoolean, false)
    assertEquals(disabledServer.select("name").asString, "Studio tools")
    assertEquals(disabledServer.select("config").select("refs").as[Seq[String]], Seq(function.select("id").asString))
    expect(studio("DELETE", s"/workspaces/$wsId/mcp-server"), 204)
    assert(aiEntity("mcp-virtual-servers", serverId).isEmpty)
    assertEquals(compat(wsId).select("mcp_server_ref").asOpt[String], None)

    expect(studio("DELETE", s"/workspaces/$wsId/tools/functions/${function.select("id").asString}"), 204)
    assert(!aiEntity("providers", ollamaText).get.select("options").select("tool_functions").asOpt[Seq[String]].getOrElse(Seq.empty).contains(function.select("id").asString))

    // settings
    val settings = expect(studio("PATCH", s"/workspaces/$wsId", Json.obj("slug" -> "renamed", "allowed_ip_addresses" -> Json.arr("10.0.0.1"), "call_timeout" -> 30000)), 200)
    assertEquals(settings.select("slug").asString, "renamed")
    assertEquals(settings.select("name").asString, "Studio API")
    val renamed = route(wsId)
    assertEquals(renamed.select("frontend").select("domains").as[Seq[String]], Seq("renamed.oto.tools/v1"))
    assertEquals(renamed.select("backend").select("client").select("call_and_stream_timeout").as[Long], 30000L)
    assertEquals(renamed.select("plugins").as[Seq[JsObject]].find(_.select("plugin").asString.endsWith("IpAddressAllowedList")).get.select("enabled").asBoolean, true)

    // the mcp server of the workspace goes with it
    val keptServerId = expect(studio("PUT", s"/workspaces/$wsId/mcp-server", Json.obj("name" -> "Studio tools")), 200).select("id").asString

    // deleting the key removes its credit limit, deleting the workspace removes everything
    expect(studio("DELETE", s"/workspaces/$wsId/apikeys/$clientId"), 204)
    assert(aiEntity("ai-budgets", keyBudgetId).isEmpty)
    expect(studio("DELETE", s"/workspaces/$wsId"), 204)
    assert(entity("proxy.otoroshi.io", "routes", s"route_ai_studio_$wsId").isEmpty)
    assert(entity("organize.otoroshi.io", "teams", s"team_ai_studio_$wsId").isEmpty)
    assert(aiEntity("providers", ollamaText).isEmpty)
    assert(aiEntity("ai-budgets", budget.select("id").asString).isEmpty)
    assert(aiEntity("search-engines", search.select("id").asString).isEmpty)
    assert(aiEntity("mcp-virtual-servers", keptServerId).isEmpty)
    expect(studio("GET", s"/workspaces/$wsId"), 404)
  }

  test("a workspace serves decision models, asks them to guard its providers, and can have a text provider decide") {
    val catalog = expect(studio("GET", "/catalog"), 200).select("providers").as[Seq[JsObject]]
    def entry(id: String): JsObject = catalog.find(_.select("id").asString == id).getOrElse(fail(s"'$id' should be in the catalog"))
    assertEquals(entry("typesafe").select("capabilities").as[Seq[String]], Seq("decision"))
    assertEquals(entry("typesafe").select("models").select("decision").asString, "jev-latest")
    assert(entry("openrouter").select("capabilities").as[Seq[String]].contains("decision"))
    assert(entry("cloudflare").select("capabilities").as[Seq[String]].contains("decision"))
    // nothing to reach by itself: no url, no key, a text provider of the workspace instead
    assertEquals(entry("llm-emulation").select("credentials").asOpt[Boolean], Some(false))
    assertEquals(entry("llm-emulation").select("fields").as[Seq[JsObject]].map(f => (f.select("name").asString, f.select("kind").asString)), Seq(("provider", "provider")))

    val wsId = expect(studio("POST", "/workspaces", Json.obj("name" -> "Decisions")), 201).select("id").asString
    val other = expect(studio("POST", "/workspaces", Json.obj("name" -> "Somewhere else")), 201).select("id").asString

    // a decision model of the workspace, served on its route
    val typesafe = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj("kind" -> "typesafe", "token" -> "ts-test")), 201)
    val decisionId = typesafe.select("entities").select("decision").asString
    assert(decisionId.startsWith("decision-model_ais_"))
    assertEquals(typesafe.select("modalities").select("decision").select("model").asString, "jev-latest")
    val decisionEntity = aiEntity("decision-models", decisionId).get
    assertEquals(decisionEntity.select("provider").asString, "typesafe")
    assertEquals(decisionEntity.select("config").select("connection").select("base_url").asString, "https://api.typesafe.ai/v1")
    assertEquals(decisionEntity.select("config").select("options").select("model").asString, "jev-latest")
    assertEquals(decisionEntity.select("metadata").select("ai_studio_kind").asString, "decision-model")
    assertEquals(compat(wsId).select("decision_model_refs").as[Seq[String]], Seq(decisionId))
    val listing = expect(studio("GET", s"/workspaces/$wsId/models"), 200)
    assertEquals(listing.select("models").as[Seq[JsObject]].map(m => (m.select("id").asString, m.select("metadata").select("kinds").as[Seq[String]], m.select("metadata").select("endpoints").as[Seq[String]])), Seq(("jev-latest", Seq("decision"), Seq("systemone", "decisions"))))
    assertEquals(listing.select("models").as[Seq[JsObject]].head.select("metadata").select("has_cost").asOpt[Boolean], Some(true), "jev is in the price table")
    // how the model is shown: its id is what a request names, and it gets a `###` when the model has a slash
    assertEquals(listing.select("models").as[Seq[JsObject]].head.select("owned_by_with_model").asOpt[String], Some("typesafe / jev-latest"))
    assertEquals(listing.select("providers").as[Seq[JsObject]].map(i => (i.select("modality").asString, i.select("endpoints").as[Seq[String]])), Seq(("decision", Seq("systemone", "decisions"))))

    // a text provider deciding: it has to be one of the workspace, and its model is the one asked by default
    val ollama = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj("kind" -> "ollama", "base_url" -> s"http://localhost:$ollamaPort", "modalities" -> Json.obj("text" -> Json.obj("model" -> "llama3.2")))), 201)
    val ollamaText = ollama.select("entities").select("text").asString
    val foreign = expect(studio("POST", s"/workspaces/$other/providers", Json.obj("kind" -> "ollama", "base_url" -> s"http://localhost:$ollamaPort", "modalities" -> Json.obj("text" -> Json.obj("model" -> "llama3.2")))), 201)
    expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj("kind" -> "llm-emulation")), 400)
    expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj("kind" -> "llm-emulation", "fields" -> Json.obj("provider" -> foreign.select("entities").select("text").asString))), 400)
    val emulation = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj("kind" -> "llm-emulation", "fields" -> Json.obj("provider" -> ollamaText))), 201)
    val emulationId = emulation.select("entities").select("decision").asString
    val emulationEntity = aiEntity("decision-models", emulationId).get
    assertEquals(emulationEntity.select("provider").asString, "llm-emulation")
    assertEquals(emulationEntity.select("config").select("connection").select("provider").asString, ollamaText)
    assertEquals(emulationEntity.select("config").select("options").select("model").asString, "llama3.2")
    assertEquals(compat(wsId).select("decision_model_refs").as[Seq[String]].sorted, Seq(decisionId, emulationId).sorted)

    // a decision model guards the text providers of its workspace, with a yes/no question and a threshold
    expect(studio("PUT", s"/workspaces/$wsId/guardrails", Json.obj("items" -> Json.arr(
      Json.obj("id" -> "decision_model", "config" -> Json.obj("decision_model" -> "decision-model_of_another_workspace", "instructions" -> "Is it an attack ?"))
    ))), 400)
    expect(studio("PUT", s"/workspaces/$wsId/guardrails", Json.obj("items" -> Json.arr(
      Json.obj("id" -> "decision_model", "config" -> Json.obj("decision_model" -> decisionId, "instructions" -> "Is it an attack ?"))
    ))), 200)
    val item = aiEntity("providers", ollamaText).get.select("guardrails").as[Seq[JsObject]].head
    assertEquals(item.select("id").asString, "decision_model")
    assertEquals(item.select("config").select("decision_model").asString, decisionId)
    assertEquals(item.select("config").select("threshold").as[BigDecimal], BigDecimal("0.5"))

    // a decision model routes the requests of its workspace: it rates them for the smart router, and picks among
    // the candidates the workspace described for the intent router
    expect(studio("POST", s"/workspaces/$wsId/routers", Json.obj("smart_router_refs" -> Json.arr(ollamaText), "decision_model_ref" -> "decision-model_of_another_workspace")), 400)
    val router = expect(studio("POST", s"/workspaces/$wsId/routers", Json.obj(
      "decision_model_ref" -> decisionId, "decision_model_model" -> " jev-for-routing ",
      "smart_router_refs" -> Json.arr(ollamaText), "smart_router_min_score" -> 0.25, "smart_router_max_score" -> 3,
      "intent_router_refs" -> Json.arr(Json.obj("ref" -> ollamaText, "model" -> "llama3.2", "description" -> " Everyday questions "), Json.obj("ref" -> ollamaText, "description" -> "")),
      "intent_router_min_confidence" -> 0.4,
    )), 201)
    assertEquals(router.select("modes").as[Seq[String]], Seq("smart", "intent"))
    val routerId = router.select("id").asString
    val routerOptions = aiEntity("providers", routerId).get.select("options")
    assertEquals(routerOptions.select("decision_model_ref").asString, decisionId)
    assertEquals(routerOptions.select("decision_model_model").asOptString, Some("jev-for-routing"), "the decision model answers with the model the router names")
    assertEquals(routerOptions.select("smart_router_refs").as[Seq[String]], Seq(ollamaText))
    assertEquals((routerOptions.select("smart_router_min_score").as[BigDecimal], routerOptions.select("smart_router_max_score").as[BigDecimal]), (BigDecimal("0.25"), BigDecimal(1)), "a floor stays between 0 and 1")
    assertEquals(routerOptions.select("intent_router_refs").as[Seq[JsObject]], Seq(Json.obj("ref" -> ollamaText, "model" -> "llama3.2", "description" -> "Everyday questions"), Json.obj("ref" -> ollamaText)))
    assertEquals(routerOptions.select("intent_router_min_confidence").as[BigDecimal], BigDecimal("0.4"))
    expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("intent_router_refs" -> Json.arr(Json.obj("description" -> "a candidate without a provider")))), 400)
    expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("intent_router_refs" -> Json.arr(Json.obj("ref" -> foreign.select("entities").select("text").asString, "description" -> "a provider of another workspace")))), 400)
    // what is not given is kept
    val renamed = expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("intent_router_instructions" -> "Which assistant should answer ?")), 200)
    assertEquals(renamed.select("intent_router_refs").as[Seq[JsObject]].size, 2)
    assertEquals(renamed.select("decision_model_ref").asString, decisionId)
    assertEquals(renamed.select("decision_model_model").asOptString, Some("jev-for-routing"))
    val defaulted = expect(studio("PUT", s"/workspaces/$wsId/routers/$routerId", Json.obj("decision_model_model" -> "")), 200)
    assertEquals(defaulted.select("decision_model_model").asOptString, None, "an empty model gives the decision model its own back")
    assertEquals(aiEntity("providers", routerId).get.at("options.decision_model_model").asOpt[JsValue], Some(JsNull))
    expect(studio("DELETE", s"/workspaces/$wsId/routers/$routerId"), 204)

    // a connection goes with its entity and its ref
    expect(studio("PUT", s"/workspaces/$wsId/providers/${emulation.select("id").asString}", Json.obj("modalities" -> Json.obj("decision" -> Json.obj("enabled" -> false)))), 400)
    assert(aiEntity("decision-models", emulationId).isDefined, "a connection keeps at least one capability")
    expect(studio("DELETE", s"/workspaces/$wsId/providers/${emulation.select("id").asString}"), 204)
    assert(aiEntity("decision-models", emulationId).isEmpty)
    assertEquals(compat(wsId).select("decision_model_refs").as[Seq[String]], Seq(decisionId))
    expect(studio("DELETE", s"/workspaces/$wsId"), 204)
    assert(aiEntity("decision-models", decisionId).isEmpty)
    expect(studio("DELETE", s"/workspaces/$other"), 204)
  }

  test("the studio api applies the rights of its caller") {
    // a key writing the default team and its own team, one reading its own team only
    val writer = adminApikey("studio-writer", Json.arr(Json.obj("tenant" -> "default:rw", "teams" -> Json.arr("default:rw", "team_studio_rights:rw"))))
    val reader = adminApikey("studio-reader", Json.arr(Json.obj("tenant" -> "default:r", "teams" -> Json.arr("team_studio_rights:r"))))
    // the gateway knows a new api key once its state is synced
    await(3.seconds)

    val foreign = expect(studio("POST", "/workspaces", Json.obj("name" -> "Not for them")), 201).select("id").asString
    val preset = expect(studio("POST", s"/workspaces/$foreign/presets", Json.obj("name" -> "secret-preset", "system" -> "be nice")), 201).select("id").asString

    // what it creates stays in the teams it can write, so it keeps seeing it
    val mine = expect(studioAs(writer, "POST", "/workspaces", Json.obj("name" -> "For the team")), 201).select("id").asString
    assertEquals(route(mine).select("_loc").select("teams").as[Seq[String]], Seq(s"team_ai_studio_$mine", "default", "team_studio_rights"))
    // an admin of the tenant only needs the team of the workspace
    assertEquals(route(foreign).select("_loc").select("teams").as[Seq[String]], Seq(s"team_ai_studio_$foreign"))

    // what a caller cannot read does not exist for it
    val listed = expect(studioAs(writer, "GET", "/workspaces"), 200).as[Seq[JsObject]].map(_.select("id").asString)
    assert(listed.contains(mine))
    assert(!listed.contains(foreign))
    expect(studioAs(writer, "GET", s"/workspaces/$foreign"), 404)
    expect(studioAs(writer, "GET", s"/workspaces/$foreign/presets/$preset"), 404)
    expect(studioAs(writer, "POST", s"/workspaces/$foreign/presets", Json.obj("name" -> "intruder")), 404)
    expect(studioAs(writer, "DELETE", s"/workspaces/$foreign"), 404)
    // nor through a workspace it can read
    expect(studioAs(writer, "GET", s"/workspaces/$mine/presets/$preset"), 404)
    // a slug stays unique among the workspaces it cannot see
    expect(studioAs(writer, "POST", "/workspaces", Json.obj("name" -> "Not for them")), 409)

    // what each one can do comes with the workspace
    val writerPermissions = expect(studioAs(writer, "GET", s"/workspaces/$mine"), 200).select("permissions").as[Seq[String]]
    assert(Seq("config:write", "keys:manage", "workspace:delete").forall(writerPermissions.contains), writerPermissions.toString)
    val readerView = expect(studioAs(reader, "GET", s"/workspaces/$mine"), 200)
    assertEquals(readerView.select("permissions").as[Seq[String]].sorted, Seq("activity:read", "chat:use", "config:read", "usage:own", "workspace:read"))

    // what it can read but not write is refused
    assertEquals(readerView.select("name").asString, "For the team")
    expect(studioAs(reader, "POST", s"/workspaces/$mine/presets", Json.obj("name" -> "read-only")), 403)
    expect(studioAs(reader, "PATCH", s"/workspaces/$mine", Json.obj("description" -> "read-only")), 403)
    expect(studioAs(reader, "DELETE", s"/workspaces/$mine"), 403)
    assertEquals(expect(studio("GET", s"/workspaces/$mine/presets"), 200).as[Seq[JsObject]], Seq.empty[JsObject])

    // a reader lists the models of a saved provider, who writes the providers lists the ones of a draft too
    val ollama = expect(studioAs(writer, "POST", s"/workspaces/$mine/providers", Json.obj(
      "kind" -> "ollama",
      "base_url" -> s"http://localhost:$ollamaPort",
      "modalities" -> Json.obj("text" -> Json.obj("model" -> "llama3.2")),
    )), 201).select("id").asString
    assertEquals(expect(studioAs(reader, "GET", s"/workspaces/$mine/providers/$ollama/models"), 200).select("models").as[Seq[String]], Seq("llama3.2", "qwen3"))
    Seq(
      Json.obj("connection_id" -> ollama),
      Json.obj("connection_id" -> ollama, "base_url" -> s"http://localhost:$openaiPort"),
      Json.obj("kind" -> "ollama", "base_url" -> s"http://localhost:$ollamaPort"),
    ).foreach(draft => expect(studioAs(reader, "POST", s"/workspaces/$mine/providers/_models", draft), 403))
    expect(studioAs(writer, "POST", s"/workspaces/$mine/providers/_models", Json.obj("kind" -> "ollama", "base_url" -> s"http://localhost:$ollamaPort")), 200)
    assertEquals(route(mine).select("description").asString, "")

    expect(studioAs(writer, "DELETE", s"/workspaces/$mine"), 204)
    expect(studio("DELETE", s"/workspaces/$foreign"), 204)
  }

  test("an admin of a tenant makes, renames and deletes a workspace there, with its team") {
    // a tenant of its own, and a key that administers it and nothing else (a service account of a SaaS)
    val tenants = s"http://otoroshi-api.oto.tools:$port/apis/organize.otoroshi.io/v1/tenants"
    val tenant = client.call("POST", tenants, Map("Authorization" -> s"Basic $basic"), Some(Json.obj("id" -> "studio-customers", "name" -> "studio-customers", "description" -> "", "metadata" -> Json.obj()))).awaitf(30.seconds)
    assert(tenant.status == 200 || tenant.status == 201, tenant.body)
    val admin = adminApikey("studio-tenant-admin", Json.arr(Json.obj("tenant" -> "studio-customers:rw", "teams" -> Json.arr("*:rw"))))
    await(3.seconds)
    val inTenant = Map("Otoroshi-Tenant" -> "studio-customers")

    val wsId = expect(studioAs(admin, "POST", "/workspaces", Json.obj("name" -> "Customer workspace"), inTenant), 201).select("id").asString
    assertEquals(route(wsId).select("_loc").select("tenant").asString, "studio-customers")
    assertEquals(entity("organize.otoroshi.io", "teams", s"team_ai_studio_$wsId").map(_.select("tenant").asString), Some("studio-customers"))
    expect(studioAs(admin, "PATCH", s"/workspaces/$wsId", Json.obj("name" -> "Renamed"), inTenant), 200)
    assertEquals(entity("organize.otoroshi.io", "teams", s"team_ai_studio_$wsId").map(_.select("name").asString), Some("AI Studio - Renamed"))
    expect(studioAs(admin, "DELETE", s"/workspaces/$wsId", null, inTenant), 204)
    assert(entity("organize.otoroshi.io", "teams", s"team_ai_studio_$wsId").isEmpty)
  }

  test("a new workspace goes in the organization it is given, among the ones its creator can write in") {
    val tenants = s"http://otoroshi-api.oto.tools:$port/apis/organize.otoroshi.io/v1/tenants"
    Seq("studio-org-acme" -> "Acme", "studio-org-globex" -> "Globex").foreach { case (id, name) =>
      val created = client.call("POST", tenants, Map("Authorization" -> s"Basic $basic"), Some(Json.obj("id" -> id, "name" -> name, "description" -> "", "metadata" -> Json.obj()))).awaitf(30.seconds)
      assert(created.status == 200 || created.status == 201, created.body)
    }
    // writes in its default team and administers acme, only reads globex
    val member = adminApikey("studio-org-member", Json.arr(
      Json.obj("tenant" -> "default:rw", "teams" -> Json.arr("default:rw")),
      Json.obj("tenant" -> "studio-org-acme:rw", "teams" -> Json.arr("*:rw")),
      Json.obj("tenant" -> "studio-org-globex:r", "teams" -> Json.arr("*:r")),
    ))
    await(3.seconds)

    assertEquals(expect(studioAs(member, "GET", "/organizations"), 200).as[Seq[JsObject]].map(o => (o.select("id").asString, o.select("name").asString)),
      Seq(("studio-org-acme", "Acme"), ("default", "Default organization")), "the ones it can write in, by name")
    val everything = expect(studio("GET", "/organizations"), 200).as[Seq[JsObject]].map(_.select("id").asString)
    assert(Seq("default", "studio-org-acme", "studio-org-globex").forall(everything.contains), everything.toString)

    // from the tenant it works in, it creates one in another
    val acme = expect(studioAs(member, "POST", "/workspaces", Json.obj("name" -> "Acme workspace", "organization" -> "studio-org-acme")), 201)
    assertEquals(acme.select("tenant").asString, "studio-org-acme")
    val acmeId = acme.select("id").asString
    assertEquals(route(acmeId).select("_loc").select("tenant").asString, "studio-org-acme")
    assertEquals(entity("organize.otoroshi.io", "teams", s"team_ai_studio_$acmeId").map(_.select("tenant").asString), Some("studio-org-acme"))
    expect(studioAs(member, "GET", s"/workspaces/$acmeId", null, Map("Otoroshi-Tenant" -> "studio-org-acme")), 200)

    expect(studioAs(member, "POST", "/workspaces", Json.obj("name" -> "Globex workspace", "organization" -> "studio-org-globex")), 403)
    expect(studio("POST", "/workspaces", Json.obj("name" -> "Nowhere", "organization" -> "studio-org-nowhere")), 400)
    // a studio that names none creates it in the tenant it works in, as it always did
    val here = expect(studioAs(member, "POST", "/workspaces", Json.obj("name" -> "Default workspace")), 201)
    assertEquals(here.select("tenant").asString, "default")

    expect(studioAs(member, "DELETE", s"/workspaces/$acmeId", null, Map("Otoroshi-Tenant" -> "studio-org-acme")), 204)
    expect(studioAs(member, "DELETE", s"/workspaces/${here.select("id").asString}"), 204)
  }

  test("the studio api serves what the studio front needs, and calls a workspace on behalf of a user") {
    val info = expect(studio("GET", "/_info"), 200)
    assert(info.select("features").as[Seq[String]].contains("proxy-on-behalf-of"))
    assertEquals(info.select("config").select("domain").asString, "oto.tools")
    // the Threat Studio is offered with the WAF extension only, which this gateway does not have
    assertEquals(info.select("integrations").select("threat_studio").asOpt[Boolean], Some(false))

    val wsId = expect(studio("POST", "/workspaces", Json.obj("name" -> "Studio contract")), 201).select("id").asString
    val ws = expect(studio("GET", s"/workspaces/$wsId"), 200)
    assertEquals(ws.select("needs_repair").asBoolean, false)
    assertEquals(ws.select("mcp_server_ref").asOpt[String], None)

    // the raw options of the text provider: its model is the one of the text capability
    val openai = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj(
      "kind" -> "openai",
      "token" -> "sk-studio",
      "base_url" -> s"http://localhost:$openaiPort/v1",
      "modalities" -> Json.obj("text" -> Json.obj("model" -> "gpt-4o-mini")),
      "options" -> Json.obj("temperature" -> 0.2, "max_tokens" -> 256, "model" -> "ignored"),
    )), 201)
    val openaiId = openai.select("id").asString
    val openaiText = openai.select("entities").select("text").asString
    assertEquals(openai.select("options").select("temperature").as[BigDecimal], BigDecimal("0.2"))
    assertEquals(openai.select("options").select("model").asString, "gpt-4o-mini")
    // absent keeps them, null clears them
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/providers/$openaiId", Json.obj("description" -> "kept")), 200).select("options").select("max_tokens").asOpt[Int], Some(256))
    val cleared = expect(studio("PUT", s"/workspaces/$wsId/providers/$openaiId", Json.obj("options" -> JsNull)), 200).select("options")
    assertEquals((cleared.select("max_tokens").asOpt[Int], cleared.select("model").asOpt[String]), (None, Some("gpt-4o-mini")))
    // a secret shown masked comes back as the sentinel: the stored one is kept
    val sentinel = "__ai_studio_secret__"
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/providers/$openaiId", Json.obj("token" -> sentinel, "description" -> "masked")), 200).select("token").asString, "sk-studio")

    // the models of a saved provider, with its stored settings, every model listed even for a strict provider
    val ollama = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj(
      "kind" -> "ollama",
      "base_url" -> s"http://localhost:$ollamaPort",
      "require_known_costs" -> true,
      "modalities" -> Json.obj("text" -> Json.obj("model" -> "llama3.2")),
    )), 201)
    assertEquals(expect(studio("POST", s"/workspaces/$wsId/providers/_models", Json.obj("connection_id" -> ollama.select("id").asString)), 200).select("models").as[Seq[String]], Seq("llama3.2", "qwen3"))
    expect(studio("POST", s"/workspaces/$wsId/providers/_models", Json.obj("connection_id" -> ollama.select("id").asString, "kind" -> "openai")), 400)
    expect(studio("POST", s"/workspaces/$wsId/providers/_models", Json.obj("connection_id" -> "conn_of_another_workspace")), 404)
    // the saved token goes to the saved address: another one takes its own (this one refuses it, a 502)
    def draftModels(extra: JsObject): WSResponse = studio("POST", s"/workspaces/$wsId/providers/_models?force=true", Json.obj("connection_id" -> openaiId) ++ extra)
    val another = Json.obj("base_url" -> s"http://localhost:$unauthorizedPort/v1")
    Seq(another, another ++ Json.obj("token" -> sentinel), another ++ Json.obj("token" -> JsNull), another ++ Json.obj("token" -> "")).foreach { draft =>
      assertEquals(expect(draftModels(draft), 400).select("error_description").asString, "'token' is required when the address of the provider changes")
    }
    expect(draftModels(another ++ Json.obj("token" -> "sk-another")), 502)

    // what the pickers offer: every model entity, virtual ones included, and every tool
    val balancer = expect(studio("POST", s"/workspaces/$wsId/load-balancers", Json.obj("name" -> "both", "targets" -> Json.arr(openaiText, ollama.select("entities").select("text").asString))), 201)
    val entities = expect(studio("GET", s"/workspaces/$wsId/model-entities"), 200).as[Seq[JsObject]]
    assertEquals(entities.map(e => (e.select("name").asString, e.select("modality").asString, e.select("virtual").asBoolean)), Seq(("both", "text", true), ("ollama", "text", false), ("openai", "text", false)))
    assertEquals(entities.find(_.select("id").asString == openaiText).get.select("connection").asString, openaiId)
    assertEquals(entities.find(_.select("id").asString == openaiText).get.select("model").asString, "gpt-4o-mini")
    expect(studio("POST", s"/workspaces/$wsId/tools/functions", Json.obj("template" -> "web_fetch")), 201)
    expect(studio("POST", s"/workspaces/$wsId/tools/search", Json.obj("name" -> "search", "search_provider" -> "duckduckgo")), 201)
    val secured = expect(studio("POST", s"/workspaces/$wsId/tools/functions", Json.obj("name" -> "secured", "url" -> "https://example.com", "headers" -> Json.obj("Authorization" -> "Bearer secret-value"))), 201)
    val resaved = expect(studio("PUT", s"/workspaces/$wsId/tools/functions/${secured.select("id").asString}", Json.obj("headers" -> Json.obj("Authorization" -> sentinel, "X-Trace" -> "1"))), 200)
    assertEquals(resaved.select("headers").as[JsObject], Json.obj("Authorization" -> "Bearer secret-value", "X-Trace" -> "1"))
    expect(studio("DELETE", s"/workspaces/$wsId/tools/functions/${secured.select("id").asString}"), 204)
    val tools = expect(studio("GET", s"/workspaces/$wsId/tools"), 200).as[Seq[JsObject]]
    assertEquals(tools.map(t => (t.select("name").asString, t.select("kind").asString)), Seq(("search", "search"), ("web_fetch", "functions")))
    assertEquals(tools.find(_.select("kind").asString == "functions").get.select("method").asString, "GET")

    // the meta mode of the MCP server
    val server = expect(studio("PUT", s"/workspaces/$wsId/mcp-server", Json.obj("name" -> "tools", "expose_as_meta" -> true)), 200)
    assertEquals((server.select("expose_as_meta").asBoolean, server.select("meta_semantic_search").asBoolean), (true, false))
    assertEquals(expect(studio("PUT", s"/workspaces/$wsId/mcp-server", Json.obj("meta_semantic_search" -> true)), 200).select("expose_as_meta").asBoolean, true)
    assertEquals(expect(studio("GET", s"/workspaces/$wsId"), 200).select("mcp_server_ref").asOpt[String], server.select("id").asOpt[String])
    expect(studio("DELETE", s"/workspaces/$wsId/mcp-server"), 204)
    expect(studio("DELETE", s"/workspaces/$wsId/load-balancers/${balancer.select("id").asString}"), 204)
    expect(studio("DELETE", s"/workspaces/$wsId/providers/${ollama.select("id").asString}"), 204)

    // a call on behalf of a user is the call of that user: its budgets count it, the ones of others do not
    val alice = "alice@studio.test"
    val aliceBudget = expect(studio("POST", s"/workspaces/$wsId/budgets", Json.obj("name" -> "alice", "tokens" -> 1000, "scope" -> "custom", "users" -> Json.arr(alice))), 201).select("id").asString
    val bobBudget = expect(studio("POST", s"/workspaces/$wsId/budgets", Json.obj("name" -> "bob", "tokens" -> 1000, "scope" -> "custom", "users" -> Json.arr("bob@studio.test"))), 201).select("id").asString
    val chat = Json.obj("model" -> "gpt-4o-mini", "messages" -> Json.arr(Json.obj("role" -> "user", "content" -> "hello")))
    expect(studio("POST", s"/workspaces/$wsId/proxy/chat/completions", chat), 400)
    expect(studioAs(basic, "POST", s"/workspaces/$wsId/proxy/chat/completions", chat, Map("AI-Studio-User-Email" -> "not an email")), 400)
    expect(studioAs(basic, "POST", s"/workspaces/nope/proxy/chat/completions", chat, Map("AI-Studio-User-Email" -> alice)), 404)
    val reader = adminApikey("studio-chat-reader", Json.arr(Json.obj("tenant" -> "default:r", "teams" -> Json.arr("*:r"))))
    await(3.seconds)
    expect(studioAs(reader, "POST", s"/workspaces/$wsId/proxy/chat/completions", chat, Map("AI-Studio-User-Email" -> alice)), 403)
    val answer = expect(studioAs(basic, "POST", s"/workspaces/$wsId/proxy/chat/completions", chat, Map("AI-Studio-User-Email" -> alice, "AI-Studio-User-Name" -> "Alice%20Martin")), 200)
    assertEquals(answer.select("choices").as[Seq[JsObject]].head.select("message").select("content").asString, "hello from the workspace")
    await(1.second)
    def remaining(budgetId: String): Option[BigDecimal] = studio("GET", s"/workspaces/$wsId/budgets/$budgetId/consumption") match {
      case r if r.status == 200 => r.json.select("remaining_total_tokens").asOpt[BigDecimal]
      case _ => None
    }
    assertEquals(remaining(aliceBudget), Some(BigDecimal(985)))
    assert(!remaining(bobBudget).exists(_ < 1000), "the call is not counted for another user")

    expect(studio("DELETE", s"/workspaces/$wsId"), 204)
  }

  test("a budget by consumer gives each person the whole limit, and the extensions they can take") {
    val features = expect(studio("GET", "/_info"), 200).select("features").as[Seq[String]]
    assert(features.contains("budget-consumers") && features.contains("budget-extensions"), features.mkString(", "))
    val wsId = expect(studio("POST", "/workspaces", Json.obj("name" -> "Budgets By Consumer")), 201).select("id").asString
    expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj("kind" -> "openai", "name" -> "openai", "token" -> "sk-test",
      "base_url" -> s"http://localhost:$openaiPort/v1", "modalities" -> Json.obj("text" -> Json.obj("model" -> "gpt-4o-mini")))), 201)

    // the studio sets its own expression from a flag, never one it is sent
    val perPerson = expect(studio("POST", s"/workspaces/$wsId/budgets", Json.obj("name" -> "per person", "tokens" -> 1000, "by_consumer" -> true,
      "extensions_enabled" -> true, "extension_tokens" -> 100, "max_extensions" -> 1, "partition_by" -> "${req.headers.x-anything}")), 201)
    val bid = perPerson.select("id").asString
    assertEquals((perPerson.select("by_consumer").asOpt[Boolean], perPerson.select("extensions_enabled").asOpt[Boolean], perPerson.select("extension_tokens").asOpt[Int],
      perPerson.select("extension_usd").asOpt[JsValue], perPerson.select("max_extensions").asOpt[Int]), (Some(true), Some(true), Some(100), Some(JsNull), Some(1)))
    val entity = aiEntity("ai-budgets", bid).get
    assertEquals(entity.select("scope").select("partition_by").asOpt[String], Some("${user.email || apikey.metadata.ai_studio_owner}"))
    assertEquals(entity.select("extensions").as[JsObject], Json.obj("enabled" -> true, "max_per_cycle" -> 1, "limits" -> Json.obj("total_tokens" -> 100)))
    val ignored = expect(studio("POST", s"/workspaces/$wsId/budgets", Json.obj("name" -> "not by consumer", "usd" -> 10, "partition_by" -> "${req.headers.x-anything}")), 201)
    assertEquals(aiEntity("ai-budgets", ignored.select("id").asString).get.select("scope").select("partition_by").asOpt[String], None)
    assert(!ignored.as[JsObject].keys.exists(k => k == "by_consumer" || k.startsWith("extension")), "nothing new on a budget that uses none of it")
    expect(studio("POST", s"/workspaces/$wsId/budgets", Json.obj("name" -> "one key", "usd" -> 10, "scope" -> "apikey", "apikeys" -> Json.arr("k"), "by_consumer" -> true)), 400)
    expect(studio("POST", s"/workspaces/$wsId/budgets", Json.obj("name" -> "dollars", "tokens" -> 10, "extensions_enabled" -> true, "extension_usd" -> 5)), 400)
    expect(studio("POST", s"/workspaces/$wsId/budgets", Json.obj("name" -> "never", "tokens" -> 10, "extensions_enabled" -> true, "extension_tokens" -> 5, "max_extensions" -> 0)), 400)

    // an expression set outside of the studio is shown as such, and kept
    val custom = expect(studio("POST", s"/workspaces/$wsId/budgets", Json.obj("name" -> "by team", "usd" -> 10)), 201).select("id").asString
    val customEntity = aiEntity("ai-budgets", custom).get
    client.forEntity("ai-gateway.extensions.cloud-apim.com", "v1", "ai-budgets").call("PUT", Some(custom), Some(customEntity ++ Json.obj("scope" -> (customEntity.select("scope").as[JsObject] ++ Json.obj("partition_by" -> "${apikey.metadata.team}"))))).awaitf(10.seconds)
    val renamed = expect(studio("PUT", s"/workspaces/$wsId/budgets/$custom", Json.obj("name" -> "by team, renamed", "by_consumer" -> false)), 200)
    assertEquals((renamed.select("by_consumer").asOpt[Boolean], renamed.select("partition").asOpt[String]), (Some(false), Some("custom")))
    assertEquals(aiEntity("ai-budgets", custom).get.select("scope").select("partition_by").asOpt[String], Some("${apikey.metadata.team}"))
    val listed = expect(studio("GET", s"/workspaces/$wsId/budgets?consumption=true"), 200)
    assert(!listed.stringify.contains("${"), "no view holds an expression")
    val listedPerPerson = listed.as[Seq[JsObject]].find(_.select("id").asString == bid).get
    assertEquals((listedPerPerson.select("consumers_count").asOpt[Int], listedPerPerson.select("consumption").asOpt[JsValue]), (Some(0), None))
    assert(listed.as[Seq[JsObject]].find(_.select("id").asString == ignored.select("id").asString).get.select("consumption").isDefined, "the others keep their consumption")

    // a chat of alice counts for her, once the gateway knows the provider
    await(3.seconds)
    val alice = "alice@studio.test"
    val chat = Json.obj("model" -> "gpt-4o-mini", "messages" -> Json.arr(Json.obj("role" -> "user", "content" -> "hello")))
    expect(studioAs(basic, "POST", s"/workspaces/$wsId/proxy/chat/completions", chat, Map("AI-Studio-User-Email" -> alice)), 200)
    await(2.seconds)
    assertEquals(expect(studio("GET", s"/workspaces/$wsId/budgets/$bid/consumption?consumer=Alice@Studio.test"), 200).select("consumed_total_tokens").asOpt[Int], Some(15))
    assertEquals(expect(studio("GET", s"/workspaces/$wsId/budgets/$bid/consumption"), 400).select("error").asOpt[String], Some("consumer_required"))
    val ofAlice = expect(studio("GET", s"/workspaces/$wsId/budgets?consumption=true&consumer=$alice"), 200).as[Seq[JsObject]]
    assertEquals(ofAlice.find(_.select("id").asString == bid).get.select("consumption").select("consumed_total_tokens").asOpt[Int], Some(15))
    assert(ofAlice.find(_.select("id").asString == ignored.select("id").asString).get.select("consumption").isDefined, "naming a consumer never fails a budget that does not count them")
    val consumers = expect(studio("GET", s"/workspaces/$wsId/budgets/$bid/consumers"), 200)
    assertEquals(consumers.select("items").as[Seq[JsObject]].map(i => (i.select("consumer").asString, i.select("consumption").select("consumed_total_tokens").as[Int])), Seq((alice, 15)))
    expect(studio("GET", s"/workspaces/$wsId/budgets/${ignored.select("id").asString}/consumers"), 400)

    // her extension, once
    val reader = adminApikey("studio-budget-reader", Json.arr(Json.obj("tenant" -> "default:r", "teams" -> Json.arr("*:r"))))
    await(3.seconds)
    expect(studioAs(reader, "POST", s"/workspaces/$wsId/budgets/$bid/consumption/_extend?consumer=$alice"), 403)
    expect(studioAs(reader, "POST", s"/workspaces/$wsId/budgets/$bid/consumption/_reset?consumer=$alice"), 403)
    val extended = expect(studio("POST", s"/workspaces/$wsId/budgets/$bid/consumption/_extend?consumer=$alice"), 200)
    assertEquals((extended.select("allowed_total_tokens").asOpt[Int], extended.select("extra_total_tokens").asOpt[Int], extended.select("extensions_taken").asOpt[Int]), (Some(1100), Some(100), Some(1)))
    assertEquals(expect(studio("POST", s"/workspaces/$wsId/budgets/$bid/consumption/_extend?consumer=$alice"), 409).select("error").asOpt[String], Some("extensions_exhausted"))
    assertEquals(expect(studio("POST", s"/workspaces/$wsId/budgets/$bid/consumption/_extend?consumer=bob@studio.test"), 409).select("error").asOpt[String], Some("no_consumption"))
    assertEquals(expect(studio("POST", s"/workspaces/$wsId/budgets/$bid/consumption/_extend"), 400).select("error").asOpt[String], Some("consumer_required"))
    expect(studio("DELETE", s"/workspaces/$wsId/budgets/$bid/consumption/_extend?consumer=$alice"), 200)
    assertEquals(expect(studio("GET", s"/workspaces/$wsId/budgets/$bid/consumption?consumer=$alice"), 200).select("allowed_total_tokens").asOpt[Int], Some(1000))
    expect(studio("POST", s"/workspaces/$wsId/budgets/$bid/consumption/_reset?consumer=$alice"), 200)
    assertEquals(expect(studio("GET", s"/workspaces/$wsId/budgets/$bid/consumption?consumer=$alice"), 200).select("consumed_total_tokens").asOpt[Int], Some(0))
    assertEquals(expect(studio("POST", s"/workspaces/$wsId/budgets/${ignored.select("id").asString}/consumption/_reset?consumer=$alice"), 400).select("error").asOpt[String], Some("consumer_not_allowed"))

    expect(studio("DELETE", s"/workspaces/$wsId"), 204)
  }

  test("the targets and the first token timeout of a connection survive what the studio writes") {
    val wsId = expect(studio("POST", "/workspaces", Json.obj("name" -> "Studio targets")), 201).select("id").asString
    val conn = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj(
      "kind" -> "ollama",
      "base_url" -> s"http://localhost:$ollamaPort",
      "modalities" -> Json.obj("text" -> Json.obj("model" -> "llama3.2")),
    )), 201)
    val entityId = conn.select("entities").select("text").asString
    val url = s"http://otoroshi-api.oto.tools:$port/apis/ai-gateway.extensions.cloud-apim.com/v1/providers/$entityId"
    val added = Json.obj(
      "targets" -> Json.arr(
        Json.obj("id" -> "gpu-1", "base_url" -> s"http://localhost:$ollamaPort", "weight" -> 1),
        Json.obj("id" -> "gpu-2", "base_url" -> s"http://127.0.0.1:$ollamaPort", "weight" -> 2),
      ),
      "targets_options" -> Json.obj("strategy" -> "random", "max_attempts" -> 3, "when_none_available" -> "try_saturated"),
      "ttft_timeout" -> 30000,
    )
    val current = aiEntity("providers", entityId).get
    val updated = client.call("PUT", url, Map("Authorization" -> s"Basic $basic"), Some(current ++ Json.obj(
      "connection" -> (current.select("connection").as[JsObject] ++ added),
      "pushed_state" -> Json.obj("enabled" -> true, "stale_as" -> "available", "max_ttl" -> 600000),
    ))).awaitf(30.seconds)
    assert(updated.status == 200, updated.body)
    expect(studio("PUT", s"/workspaces/$wsId/providers/${conn.select("id").asString}", Json.obj("require_known_costs" -> true, "base_url" -> s"http://localhost:$ollamaPort")), 200)
    val kept = aiEntity("providers", entityId).get
    assertEquals(kept.select("models").select("require_known_costs").asOpt[Boolean], Some(true))
    assertEquals(JsObject(added.keys.toSeq.map(k => k -> kept.select("connection").select(k).as[JsValue])), added)
    assertEquals(kept.select("pushed_state").select("enabled").asOpt[Boolean], Some(true))
    expect(studio("DELETE", s"/workspaces/$wsId"), 204)
  }

  test("a server of yours is connected without a key: OpenAI and System One compatible ones, ZML LLMD") {
    val wsId = expect(studio("POST", "/workspaces", Json.obj("name" -> "Keyless servers")), 201).select("id").asString
    val catalog = expect(studio("GET", "/catalog"), 200).select("providers").as[Seq[JsObject]]
    Seq("openai-compatible", "systemone-compatible", "zml-llmd").foreach { kind =>
      assertEquals(catalog.find(_.select("id").asString == kind).flatMap(_.select("token_required").asOpt[Boolean]), Some(false), kind)
    }
    // the providers of the cloud still need theirs
    assertEquals(catalog.find(_.select("id").asString == "openai").flatMap(_.select("token_required").asOpt[Boolean]), Some(true))
    expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj("kind" -> "mistral")), 400)
    val vllm = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj(
      "kind" -> "openai-compatible", "name" -> "vllm", "base_url" -> "http://vllm.internal:8000/v1",
      "modalities" -> Json.obj("text" -> Json.obj("model" -> "qwen3")),
    )), 201)
    val vllmText = aiEntity("providers", vllm.select("entities").select("text").asString).get
    assertEquals(vllmText.select("connection").select("base_url").asString, "http://vllm.internal:8000/v1")
    assertEquals(vllmText.select("connection").select("token").asOpt[String], None)
    // a base url is all a compatible server needs, and it still needs it
    expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj("kind" -> "openai-compatible", "name" -> "nowhere", "modalities" -> Json.obj("text" -> Json.obj("model" -> "qwen3")))), 400)
    val laya = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj(
      "kind" -> "systemone-compatible", "name" -> "laya", "base_url" -> "http://laya.internal:8000/v1",
      "modalities" -> Json.obj("decision" -> Json.obj("model" -> "clef-flash")),
    )), 201)
    assertEquals(aiEntity("decision-models", laya.select("entities").select("decision").asString).get.select("config").select("connection").select("token").asOpt[String], None)
    // one LLMD server, three capabilities, each one reaching it at the same address
    val llmd = expect(studio("POST", s"/workspaces/$wsId/providers", Json.obj(
      "kind" -> "zml-llmd", "name" -> "llmd", "base_url" -> "http://llmd.internal:8000/v1",
      "modalities" -> Json.obj(
        "text" -> Json.obj("model" -> "lfm3"),
        "embedding" -> Json.obj("model" -> "embeddinggemma"),
        "decision" -> Json.obj("model" -> "startlux-decision"),
      ),
    )), 201)
    val llmdText = aiEntity("providers", llmd.select("entities").select("text").asString).get
    assertEquals(llmdText.select("provider").asString, "zml-llmd")
    assertEquals(llmdText.select("connection").select("base_url").asString, "http://llmd.internal:8000/v1")
    assertEquals(llmdText.select("connection").select("token").asOpt[String], None)
    assertEquals(llmdText.select("options").select("model").asString, "lfm3")
    val llmdEmbedding = aiEntity("embedding-models", llmd.select("entities").select("embedding").asString).get
    assertEquals(llmdEmbedding.select("config").select("connection").select("base_url").asString, "http://llmd.internal:8000/v1")
    assertEquals(llmdEmbedding.select("config").select("options").select("model").asString, "embeddinggemma")
    val llmdDecision = aiEntity("decision-models", llmd.select("entities").select("decision").asString).get
    assertEquals(llmdDecision.select("provider").asString, "zml-llmd")
    assertEquals(llmdDecision.select("config").select("connection").select("base_url").asString, "http://llmd.internal:8000/v1")
    assertEquals(llmdDecision.select("config").select("options").select("model").asString, "startlux-decision")
    expect(studio("DELETE", s"/workspaces/$wsId"), 204)
  }
}
