package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import com.cloud.apim.otoroshi.extensions.aigateway.providers.ClientTools
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatMessage, ChatPrompt, LlmExtensionOneOtoroshiServerPerSuite}
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import reactor.core.publisher.Mono

import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt

// The test chat of MCP Studio runs the tools of a server itself: the model has to see them, even on a provider that
// does not let its callers override its config. Only a call marked `ClientTools.Key` gets that, and only its tools.
class ClientToolsSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  val received = new AtomicReference[JsValue](JsNull)
  val (apiPort, _) = createTestServerWithRoutes("client-tools", routes => routes
    .post("/v1/chat/completions", (req, response) => req.receive().aggregate().asString().flatMap { body =>
      received.set(Json.parse(body))
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
        "id" -> "chatcmpl-1", "object" -> "chat.completion", "created" -> 1700000000, "model" -> "a-model",
        "choices" -> Json.arr(Json.obj("index" -> 0, "finish_reason" -> "stop", "message" -> Json.obj("role" -> "assistant", "content" -> "hello"))),
        "usage" -> Json.obj("prompt_tokens" -> 1, "completion_tokens" -> 1, "total_tokens" -> 2),
      ).stringify)).`then`()
    })
    .post("/v1/messages", (req, response) => req.receive().aggregate().asString().flatMap { body =>
      received.set(Json.parse(body))
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
        "id" -> "msg_1", "type" -> "message", "role" -> "assistant", "model" -> "a-model", "stop_reason" -> "end_turn",
        "content" -> Json.arr(Json.obj("type" -> "text", "text" -> "hello")),
        "usage" -> Json.obj("input_tokens" -> 1, "output_tokens" -> 1),
      ).stringify)).`then`()
    })
  )

  def ext: AiExtension = otoroshi.env.adminExtensions.extension[AiExtension].get

  def provider(kind: String, baseUrl: String, allowOverride: Boolean): AiProvider = AiProvider(
    id = s"provider_${UUID.randomUUID()}",
    name = s"client tools $kind $allowOverride",
    provider = kind,
    connection = Json.obj("base_url" -> baseUrl, "token" -> "sk-test", "timeout" -> 10000),
    options = Json.obj("model" -> "a-model", "temperature" -> 0.5, "allow_config_override" -> allowOverride),
  )

  val v1 = s"http://localhost:$apiPort/v1"
  lazy val locked = Seq(provider("openai", v1, false), provider("mistral", v1, false), provider("anthropic", s"http://localhost:$apiPort", false))
  lazy val open = provider("openai", v1, true)

  lazy val setup: Unit = {
    (locked :+ open).foreach { p =>
      assert(client.forLlmEntity("providers").upsertEntity(p).awaitf(10.seconds).createdOrUpdated, s"${p.name} should be saved")
    }
    await(5.seconds)
  }

  val tools = Json.arr(Json.obj("type" -> "function", "function" -> Json.obj(
    "name" -> "get_forecast", "description" -> "the forecast of a city",
    "parameters" -> Json.obj("type" -> "object", "properties" -> Json.obj("city" -> Json.obj("type" -> "string")), "required" -> Json.arr("city")),
  )))
  val body = Json.obj("tools" -> tools, "tool_choice" -> "auto", "temperature" -> 1.5)

  def sent(p: AiProvider, attrs: TypedMap): JsObject = {
    given env: Env = otoroshi.env
    received.set(JsNull)
    val resp = ext.states.provider(p.id).flatMap(_.getChatClient()).get
      .call(ChatPrompt(Seq(ChatMessage.userStrInput("hello"))), attrs, body)(using ec, env)
      .awaitf(30.seconds)
    assert(resp.isRight, s"the call to ${p.provider} should succeed, got $resp")
    received.get().as[JsObject]
  }

  def toolNames(json: JsObject): Seq[String] = json.select("tools").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map { t =>
    t.select("function").select("name").asOptString.orElse(t.select("name").asOptString).getOrElse("")
  }

  test("a provider that does not allow overrides keeps its options and sends no tool of the caller, as before") {
    setup
    locked.foreach { p =>
      val json = sent(p, TypedMap.empty)
      assertEquals(toolNames(json), Seq.empty[String], s"${p.provider}: $json")
      assertEquals(json.select("temperature").asOpt[Double], Some(0.5), s"${p.provider}: $json")
    }
  }

  test("a call of the test chat gets its tools to the model, and nothing else of its body") {
    setup
    locked.foreach { p =>
      val json = sent(p, TypedMap.empty.put(ClientTools.Key -> true))
      assertEquals(toolNames(json), Seq("get_forecast"), s"${p.provider}: $json")
      assertEquals(json.select("temperature").asOpt[Double], Some(0.5), s"${p.provider}: $json")
    }
  }

  test("a provider that allows overrides takes the whole body, marked or not") {
    setup
    Seq(TypedMap.empty, TypedMap.empty.put(ClientTools.Key -> true)).foreach { attrs =>
      val json = sent(open, attrs)
      assertEquals(toolNames(json), Seq("get_forecast"))
      assertEquals(json.select("temperature").asOpt[Double], Some(1.5))
    }
  }

  test("the merge itself") {
    val options = Json.obj("model" -> "m", "temperature" -> 0.5)
    val b = Json.obj("tools" -> Json.arr(Json.obj("x" -> 1)), "tool_choice" -> "auto", "temperature" -> 1.0, "model" -> "other")
    assertEquals(ClientTools.merged(options, b, allowOverride = false, TypedMap.empty), options)
    assertEquals(ClientTools.merged(options, b, allowOverride = false, TypedMap.empty.put(ClientTools.Key -> true)),
      options ++ Json.obj("tools" -> Json.arr(Json.obj("x" -> 1)), "tool_choice" -> "auto"))
    assertEquals(ClientTools.merged(options, b, allowOverride = true, TypedMap.empty), options.deepMerge(b))
  }
}
