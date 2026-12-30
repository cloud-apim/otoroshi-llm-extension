package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.analytics.LlmUsageProjection
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, ApikeyOwner, EmbeddingModel, EntitySecrets, EventCaller, redactedJson}
import otoroshi.models.{ApiKey, ApiKeyRotation, EntityLocation, PrivateAppsUser, TeamId, TenantId}
import otoroshi.next.models.*
import play.api.libs.json.{JsNull, JsObject, Json}

import java.util.UUID

// Provider entities are serialized whole into the audit events, so their credentials must never make it into
// an event at all - redacting them further down the pipeline would already be too late.
class EntitySecretsSuite extends munit.FunSuite {

  val apiKey = "sk-super-secret-value"

  test("credentials are masked wherever they sit, the rest is untouched") {
    val json = Json.obj(
      "name" -> "prod",
      "connection" -> Json.obj("base_url" -> "https://api.openai.com", "token" -> apiKey, "timeout" -> 30000),
      "nested" -> Json.arr(Json.obj("api_key" -> apiKey), Json.obj("API_KEY" -> apiKey)),
    )
    val redacted = EntitySecrets.redact(json)
    assert(!redacted.toString().contains(apiKey), s"no credential should survive: ${redacted}")
    assertEquals(redacted.\("connection").\("token").as[String], EntitySecrets.marker)
    // matched case insensitively and at any depth, because the shape differs between entity kinds
    assertEquals(redacted.\("nested").\(0).\("api_key").as[String], EntitySecrets.marker)
    assertEquals(redacted.\("nested").\(1).\("API_KEY").as[String], EntitySecrets.marker)
    // everything an audit event is actually for is preserved
    assertEquals(redacted.\("name").as[String], "prod")
    assertEquals(redacted.\("connection").\("base_url").as[String], "https://api.openai.com")
    assertEquals(redacted.\("connection").\("timeout").as[Int], 30000)
  }

  test("a chat provider can be put in an event without leaking its key") {
    val provider = AiProvider(
      id = UUID.randomUUID().toString,
      name = "openai prod",
      provider = "openai",
      connection = Json.obj("base_url" -> "https://api.openai.com", "token" -> apiKey),
      options = Json.obj("model" -> "gpt-4.1-nano"),
    )
    assert(provider.json.toString().contains(apiKey), "precondition: the raw entity does carry the key")
    val redacted = provider.redactedJson
    assert(!redacted.toString().contains(apiKey), s"the key must not reach an event: ${redacted}")
    assertEquals(redacted.\("name").as[String], "openai prod")
    assertEquals(redacted.\("provider").as[String], "openai")
    assertEquals(redacted.\("options").\("model").as[String], "gpt-4.1-nano")
  }

  test("the same holds for the other model kinds, whose credentials sit one level deeper") {
    val model = EmbeddingModel(
      EntityLocation.default, UUID.randomUUID().toString, "embeddings", "", Seq.empty, Map.empty, "openai",
      Json.obj("connection" -> Json.obj("token" -> apiKey, "base_url" -> "https://api.openai.com")),
    )
    assert(model.json.toString().contains(apiKey), "precondition: the raw entity does carry the key")
    val redacted = model.redactedJson
    assert(!redacted.toString().contains(apiKey), s"the key must not reach an event: ${redacted}")
    assertEquals(redacted.\("config").\("connection").\("base_url").as[String], "https://api.openai.com")
  }

  test("a comma separated key rotation pool is redacted as a whole") {
    val pool = "sk-one,sk-two,sk-three"
    val provider = AiProvider(
      id = UUID.randomUUID().toString, name = "rotating", provider = "openai",
      connection = Json.obj("token" -> pool), options = Json.obj(),
    )
    val redacted = provider.redactedJson.toString()
    assert(!redacted.contains("sk-one") && !redacted.contains("sk-two") && !redacted.contains("sk-three"), redacted)
  }

  test("an url keeps its host and loses its credentials") {
    assertEquals(EntitySecrets.redactUrl("redis://admin:p4ss@redis.acme.io:6379/2"), s"redis://${EntitySecrets.marker}@redis.acme.io:6379/2")
    assertEquals(EntitySecrets.redactUrl("rediss://:p@ss@redis.acme.io"), s"rediss://${EntitySecrets.marker}@redis.acme.io")
    assertEquals(EntitySecrets.redactUrl("redis://a:1@one:6379,redis://b:2@two:6379"), s"redis://${EntitySecrets.marker}@one:6379,redis://${EntitySecrets.marker}@two:6379")
    assertEquals(EntitySecrets.redactUrl("postgresql://db.acme.io/llm?user=jane&password=p4ss&ssl=true"), s"postgresql://db.acme.io/llm?user=jane&password=${EntitySecrets.marker}&ssl=true")
    assertEquals(EntitySecrets.redactUrl("https://mcp.acme.io/mcp?API_KEY=$1"), s"https://mcp.acme.io/mcp?API_KEY=${EntitySecrets.marker}")
    Seq("https://api.openai.com", "https://acme.io/@scope/package?q=a@b", "redis://localhost:6379", "https://acme.io/a?b&c=#d").foreach { url =>
      assertEquals(EntitySecrets.redactUrl(url), url)
    }
    val provider = AiProvider(
      id = UUID.randomUUID().toString, name = "cached", provider = "openai", connection = Json.obj(), options = Json.obj(),
    )
    val cached = provider.copy(cache = provider.cache.copy(redisUrl = Some("redis://:p4ss@redis.acme.io:6379")))
    assertEquals(cached.redactedJson.\("cache").\("redis_url").as[String], s"redis://${EntitySecrets.marker}@redis.acme.io:6379")
  }

  test("a field keeps its shape when what it holds is masked") {
    val redacted = EntitySecrets.redact(Json.obj("token" -> Json.obj("type" -> "header", "values" -> Json.arr("one", 2), "strict" -> true), "secret" -> JsNull))
    assertEquals(redacted, Json.obj(
      "token" -> Json.obj("type" -> EntitySecrets.marker, "values" -> Json.arr(EntitySecrets.marker, EntitySecrets.marker), "strict" -> true),
      "secret" -> JsNull,
    ))
  }

  val location = EntityLocation(TenantId("acme"), Seq(TeamId("ai")))

  test("an event tells which api key makes the call, not its secrets") {
    val apikey = ApiKey(
      clientId = "key_1", clientSecret = "current-secret", clientName = "app", authorizedEntities = Seq.empty,
      rotation = ApiKeyRotation(enabled = true, nextSecret = Some("next-secret")),
      metadata = Map(ApikeyOwner.MetadataKey -> "jane@acme.io"), tags = Seq("prod"), location = location,
    )
    assert(apikey.json.toString.contains("next-secret"), "precondition: the raw entity does carry it")
    val event = Json.obj("apikey" -> EventCaller.apikey(Some(apikey)))
    assert(!event.toString.contains("current-secret") && !event.toString.contains("next-secret"), event.toString)
    assertEquals(event.\("apikey").\("tags").as[Seq[String]], Seq("prod"))
    // what the analytics read
    assertEquals(LlmUsageProjection.strip(event).\("apikey").as[JsObject], Json.obj(
      "clientId" -> "key_1", "clientName" -> "app", "_loc" -> Json.obj("tenant" -> "acme", "teams" -> Json.arr("ai")),
      "metadata" -> Json.obj(ApikeyOwner.MetadataKey -> "jane@acme.io"),
    ))
    assertEquals(EventCaller.apikey(None), JsNull)
  }

  test("an event tells which user makes the call, not the tokens of the session") {
    val user = PrivateAppsUser(
      randomId = "session-id", name = "jane", email = "jane@acme.io", profile = Json.obj("sub" -> "jane", "access_token" -> "at-1"),
      token = Json.obj("access_token" -> "at-1", "refresh_token" -> "rt-1", "id_token" -> "it-1"),
      realm = "acme", authConfigId = "oidc", otoroshiData = Some(Json.obj("role" -> "dev")), tags = Seq("team"), metadata = Map.empty, location = location,
    )
    assert(user.json.toString.contains("rt-1"), "precondition: the raw entity does carry them")
    val event = EventCaller.user(Some(user))
    Seq("at-1", "rt-1", "it-1", "session-id").foreach(secret => assert(!event.toString.contains(secret), event.toString))
    assertEquals(event.\("email").as[String], "jane@acme.io")
    assertEquals(event.\("name").as[String], "jane")
    assertEquals(event.\("metadata").as[JsObject], Json.obj("role" -> "dev"))
    assertEquals(EventCaller.user(None), JsNull)
  }

  test("an event tells which route is called, not the credentials of its plugins") {
    val route = NgRoute(
      location = location, id = "route_1", name = "chat", description = "", tags = Seq.empty, metadata = Map.empty, enabled = true,
      debugFlow = false, capture = false, exportReporting = false, groups = Seq("ai"),
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath("chat.oto.tools"))),
      backend = NgBackend.empty.copy(targets = Seq(NgTarget.default)),
      plugins = NgPlugins(Seq(NgPluginInstance(plugin = "cp:some.Plugin", config = NgPluginInstanceConfig(Json.obj(
        "url" -> "https://john:p4ss@acme.io", "clientSecret" -> "s3cr3t", "headers" -> Json.obj("Authorization" -> "Bearer b34r3r"))))))
    )
    val event = EventCaller.route(Some(route))
    Seq("p4ss", "s3cr3t", "b34r3r").foreach(secret => assert(!event.toString.contains(secret), event.toString))
    assertEquals(event.\("plugins").\(0).\("config").\("url").as[String], s"https://${EntitySecrets.marker}@acme.io")
    // the rest is the same as before
    assertEquals(event.as[JsObject] - "plugins", route.json.as[JsObject] - "plugins")
    assertEquals(EventCaller.route(None), JsNull)
  }
}
