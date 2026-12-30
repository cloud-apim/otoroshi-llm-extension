package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{GuardrailItem, Guardrails}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import otoroshi.models.EntityLocation
import otoroshi.next.models.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{AiPromptValidator, OpenAiCompletionProxy}
import play.api.libs.json.*
import play.api.libs.ws.WSResponse
import reactor.core.publisher.Mono

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt

// A text completion is given a text to go on from (`prompt`) and, when it fills a gap, the one that comes after it
// (`suffix`). Both are written by the caller: what checks or rewrites the first one does it for the second.
class TextCompletionsSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  val received = new AtomicReference[JsValue](JsNull)

  val (upstreamPort, _) = createTestServerWithRoutes("text-completions", routes => routes
    .post("/v1/completions", (req, response) => req.receive().aggregate().asString().flatMap { body =>
      received.set(Json.parse(body))
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
        "id" -> "cmpl-1", "object" -> "text_completion", "created" -> 1700000000, "model" -> "a-model",
        "choices" -> Json.arr(Json.obj("index" -> 0, "finish_reason" -> "stop", "text" -> "in between")),
        "usage" -> Json.obj("prompt_tokens" -> 1, "completion_tokens" -> 1, "total_tokens" -> 2),
      ).stringify)).`then`()
    })
  )

  def provider(id: String, guardrails: GuardrailItem*): AiProvider = AiProvider(
    id = s"provider_text_completions_$id",
    name = s"text completions $id",
    provider = "openai",
    connection = Json.obj("base_url" -> s"http://localhost:${upstreamPort}/v1", "token" -> "sk-test", "timeout" -> 10000),
    options = Json.obj("model" -> "a-model"),
    guardrailsFailOnDeny = true,
    guardrails = Guardrails(guardrails),
  )

  def route(provider: AiProvider, plugins: NgPluginInstance*): NgRoute = NgRoute(
    location = EntityLocation.default,
    id = s"route_${provider.id}",
    name = provider.name,
    description = provider.name,
    tags = Seq.empty,
    metadata = Map.empty,
    enabled = true,
    debugFlow = false,
    capture = false,
    exportReporting = false,
    frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"${hostOf(provider)}/completions"))),
    backend = NgBackend.empty.copy(targets = Seq(NgTarget.default)),
    plugins = NgPlugins(plugins :+ NgPluginInstance(plugin = s"cp:${classOf[OpenAiCompletionProxy].getName}", config = NgPluginInstanceConfig(Json.obj("refs" -> Json.arr(provider.id))))),
  )

  def hostOf(provider: AiProvider): String = s"${provider.id.replace("provider_text_completions_", "")}-completions.oto.tools"

  private def guardrail(id: String, config: JsObject): GuardrailItem = GuardrailItem(enabled = true, before = true, after = false, guardrailId = id, config = config)

  val open = provider("open")
  val refusing = provider("refusing", guardrail("regex", Json.obj("deny" -> Json.arr(".*banana.*"), "allow" -> Json.arr())))
  val rewriting = provider("rewriting", guardrail("rampart", Json.obj("action" -> "redact")))
  val validated = provider("validated")

  lazy val setup: Unit = {
    val validator = NgPluginInstance(plugin = s"cp:${classOf[AiPromptValidator].getName}", config = NgPluginInstanceConfig(Json.obj("deny" -> Json.arr(".*banana.*"), "allow" -> Json.arr())))
    Seq(open -> Seq.empty, refusing -> Seq.empty, rewriting -> Seq.empty, validated -> Seq(validator)).foreach { case (p, plugins) =>
      client.forLlmEntity("providers").upsertEntity(p).awaitf(10.seconds)
      client.forEntity("proxy.otoroshi.io", "v1", "routes").upsertEntity(route(p, plugins*)).awaitf(10.seconds)
    }
    await(4.seconds)
  }

  def complete(provider: AiProvider, body: JsObject): WSResponse = {
    setup
    received.set(JsNull)
    client.call("POST", s"http://${hostOf(provider)}:${port}/completions", Map.empty, Some(Json.obj("model" -> "a-model") ++ body)).awaitf(30.seconds)
  }

  test("the suffix of a text completion reaches the model as it is written") {
    val resp = complete(open, Json.obj("prompt" -> "once", "suffix" -> "the end, my banana"))
    assertEquals(resp.status, 200, resp.body)
    assertEquals(received.get().select("prompt").asString, "once")
    assertEquals(received.get().select("suffix").asString, "the end, my banana")
    assertEquals(complete(open, Json.obj("prompt" -> "once", "suffix" -> JsNull)).status, 200)
    assertEquals(complete(open, Json.obj("prompt" -> "once", "suffix" -> Json.arr("the end"))).status, 400)
    assertEquals(received.get(), JsNull)
  }

  test("a guardrail judges the prompt and the suffix") {
    assertEquals(complete(refusing, Json.obj("prompt" -> "once", "suffix" -> "the end")).status, 200)
    Seq(Json.obj("prompt" -> "a banana"), Json.obj("prompt" -> "a banana", "suffix" -> "the end"), Json.obj("prompt" -> "once", "suffix" -> "a banana")).foreach { body =>
      val resp = complete(refusing, body)
      assertEquals(resp.status, 400, s"$body: ${resp.body}")
      assertEquals(received.get(), JsNull, body.stringify)
    }
  }

  test("a guardrail rewrites the prompt and the suffix") {
    val resp = complete(rewriting, Json.obj("prompt" -> "write to alex@example.com about it", "suffix" -> "with a copy to sam@example.com."))
    assertEquals(resp.status, 200, resp.body)
    val (prompt, suffix) = (received.get().select("prompt").asString, received.get().select("suffix").asString)
    assert(prompt.startsWith("write to ") && !prompt.contains("alex@example.com"), prompt)
    assert(suffix.startsWith("with a copy to ") && !suffix.contains("sam@example.com"), suffix)
    // only one of them has something to rewrite
    assertEquals(complete(rewriting, Json.obj("prompt" -> "write to alex@example.com about it", "suffix" -> "thanks.")).status, 200)
    assertEquals(received.get().select("suffix").asString, "thanks.")
    assertEquals(complete(rewriting, Json.obj("prompt" -> "write to alex@example.com about it")).status, 200)
    assertEquals(received.get().select("suffix").asOpt[String], None)
  }

  test("a prompt validator reads the prompt and the suffix") {
    assertEquals(complete(validated, Json.obj("prompt" -> "once", "suffix" -> "the end")).status, 200)
    Seq(Json.obj("prompt" -> "a banana"), Json.obj("prompt" -> "once", "suffix" -> "a banana")).foreach { body =>
      assertEquals(complete(validated, body).status, 400, body.stringify)
      assertEquals(received.get(), JsNull, body.stringify)
    }
  }
}
