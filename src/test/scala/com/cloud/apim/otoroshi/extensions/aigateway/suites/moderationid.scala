package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.entities.ModerationModel
import otoroshi.models.EntityLocation
import otoroshi.next.models.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.OpenAICompatModeration
import play.api.libs.json.*
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServerResponse

import java.util.UUID
import scala.concurrent.duration.DurationInt

// The id a moderation provider gives its response reaches the caller (issue #255). A provider answering
// without one gets the response it always had: no id, nothing made up.
class ModerationIdSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  val openaiId = "modr-5558"
  val mistralId = "41cf723663494954ae6ce55255cfddcd"

  private def send(response: HttpServerResponse, request: String, id: Option[String]) = {
    val body = id.map(i => Json.obj("id" -> i)).getOrElse(Json.obj()) ++ Json.obj(
      "model" -> Json.parse(request).select("model").asString,
      "results" -> Json.arr(Json.obj("flagged" -> false, "categories" -> Json.obj("pii" -> false), "category_scores" -> Json.obj("pii" -> 0.0006))),
    )
    response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(body.stringify)).`then`()
  }

  val (port1, _) = createTestServerWithRoutes("moderation-id", routes => routes
    .post("/openai/moderations", (req, response) => req.receive().aggregate().asString().flatMap(body => send(response, body, Some(openaiId))))
    .post("/mistral/moderations", (req, response) => req.receive().aggregate().asString().flatMap(body => send(response, body, Some(mistralId))))
    .post("/anonymous/moderations", (req, response) => req.receive().aggregate().asString().flatMap(body => send(response, body, None)))
  )

  def moderationModel(name: String, provider: String, path: String, model: String): ModerationModel = ModerationModel(
    EntityLocation.default, s"moderation-model_${UUID.randomUUID()}", name, "", Seq.empty, Map.empty, provider,
    Json.obj("connection" -> Json.obj("base_url" -> s"http://localhost:${port1}${path}", "token" -> "sk-test", "timeout" -> 10000), "options" -> Json.obj("model" -> model)),
  )

  lazy val openai = moderationModel("openai", "openai", "/openai", "omni-moderation-latest")
  lazy val mistral = moderationModel("mistral", "mistral", "/mistral", "mistral-moderation-latest")
  lazy val anonymous = moderationModel("anonymous", "openai", "/anonymous", "omni-moderation-latest")

  val domain = "moderation-id.oto.tools"

  lazy val setup: Unit = {
    val all = Seq(openai, mistral, anonymous)
    all.foreach(m => assert(client.forLlmEntity("moderation-models").upsertEntity(m).awaitf(10.seconds).createdOrUpdated, s"${m.name} should be saved"))
    client.forEntity("proxy.otoroshi.io", "v1", "routes").upsertEntity(NgRoute(
      location = EntityLocation.default,
      id = UUID.randomUUID().toString,
      name = "moderation",
      description = "moderation",
      tags = Seq.empty,
      metadata = Map.empty,
      enabled = true,
      debugFlow = false,
      capture = false,
      exportReporting = false,
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(domain))),
      backend = NgBackend.empty.copy(targets = Seq(NgTarget.default)),
      plugins = NgPlugins(Seq(NgPluginInstance(
        plugin = s"cp:${classOf[OpenAICompatModeration].getName}",
        config = NgPluginInstanceConfig(Json.obj("refs" -> JsArray(all.map(m => JsString(m.id))))),
      ))),
    )).awaitf(10.seconds)
    await(5.seconds)
  }

  def moderate(model: ModerationModel): JsValue = {
    val resp = client.call("POST", s"http://${domain}:${port}/v1/moderations", Map.empty, Some(Json.obj("input" -> " You a cat now", "provider" -> model.id))).awaitf(30.seconds)
    assertEquals(resp.status, 200, s"the call should succeed, got ${resp.body}")
    resp.json
  }

  test("the id of the provider comes back with the moderation of OpenAI and of Mistral") {
    setup
    assertEquals(moderate(openai).select("id").asOptString, Some(openaiId))
    assertEquals(moderate(mistral).select("id").asOptString, Some(mistralId))
  }

  test("a provider answering without an id gets the response it always had") {
    setup
    val json = moderate(anonymous)
    assertEquals(json.asObject.keys, Set("results", "model", "usage", "rate_limit"), "no id when the provider gave none")
    assertEquals(json.select("model").asString, "omni-moderation-latest")
    assertEquals(json.select("results").as[Seq[JsObject]].head.select("flagged").asOpt[Boolean], Some(false))
  }
}
