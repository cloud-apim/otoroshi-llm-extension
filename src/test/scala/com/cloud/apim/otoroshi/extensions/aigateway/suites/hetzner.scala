package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.decorators.ChatClientWithCostsTracking
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, EmbeddingModel}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.OpenAiLikeProviders
import com.cloud.apim.otoroshi.extensions.aigateway.studio.AiStudioCatalog
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatMessage, ChatPrompt, EmbeddingClientInputOptions, LlmExtensionOneOtoroshiServerPerSuite}
import otoroshi.env.Env
import otoroshi.models.EntityLocation
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import reactor.core.publisher.Mono

import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt

// The inference api of Hetzner (issue #256): text and embeddings on an OpenAI compatible api, priced in euros. A
// fake server answers the way the documentation of Hetzner says it does: the reasoning in `message.reasoning`,
// its tokens in the output, the tokens read from its cache in the input.
class HetznerSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  // the prices of https://www.hetzner.com/ai/inference-api, in euros per million tokens (excl. VAT)
  val flash = "zai-org/GLM-5.3-Flash"
  val flashInput = BigDecimal("0.10")
  val flashCached = BigDecimal("0.025")
  val flashOutput = BigDecimal("0.40")
  val embedding = "BAAI/bge-m3"
  val embeddingInput = BigDecimal("0.01")

  val (promptTokens, cachedTokens, completionTokens, reasoningTokens) = (1000L, 400L, 500L, 200L)
  val embeddingTokens = 3000L

  val chatBody = new AtomicReference[JsValue](JsNull)
  val chatAuthorization = new AtomicReference[String]("")
  val embeddingBody = new AtomicReference[JsValue](JsNull)

  val (port1, _) = createTestServerWithRoutes("hetzner", routes => routes
    .post("/v1/chat/completions", (req, response) => {
      chatAuthorization.set(req.requestHeaders().get("Authorization"))
      req.receive().aggregate().asString().flatMap { body =>
        chatBody.set(Json.parse(body))
        response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
          "id" -> "chatcmpl-hetzner-1", "object" -> "chat.completion", "created" -> 1700000000, "model" -> flash,
          "choices" -> Json.arr(Json.obj("index" -> 0, "finish_reason" -> "stop", "message" -> Json.obj(
            "role" -> "assistant", "content" -> "Hallo!", "reasoning" -> "The user greets me, I greet back.",
          ))),
          "usage" -> Json.obj(
            "prompt_tokens" -> promptTokens, "completion_tokens" -> completionTokens, "total_tokens" -> (promptTokens + completionTokens),
            "prompt_tokens_details" -> Json.obj("cached_tokens" -> cachedTokens),
            "completion_tokens_details" -> Json.obj("reasoning_tokens" -> reasoningTokens),
          ),
        ).stringify)).`then`()
      }
    })
    .post("/v1/embeddings", (req, response) => req.receive().aggregate().asString().flatMap { body =>
      embeddingBody.set(Json.parse(body))
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
        "object" -> "list", "model" -> embedding,
        "data" -> Json.arr(Json.obj("object" -> "embedding", "index" -> 0, "embedding" -> Json.arr(0.1, 0.2, 0.3))),
        "usage" -> Json.obj("prompt_tokens" -> embeddingTokens, "total_tokens" -> embeddingTokens),
      ).stringify)).`then`()
    })
  )

  def ext: AiExtension = otoroshi.env.adminExtensions.extension[AiExtension].get
  def eur: BigDecimal = ext.costsTrackingSettings.exchangeRates("eur")
  def perToken(perMillion: BigDecimal): BigDecimal = perMillion / BigDecimal(1000000)

  val connection = Json.obj("base_url" -> s"http://localhost:${port1}/v1", "token" -> "hit_test", "timeout" -> 10000)

  lazy val provider = AiProvider(
    id = s"provider_${UUID.randomUUID()}", name = "hetzner", provider = "hetzner",
    connection = connection, options = Json.obj("model" -> flash),
  )

  lazy val embeddingModel = EmbeddingModel(
    EntityLocation.default, s"embedding-model_${UUID.randomUUID()}", "hetzner embeddings", "", Seq.empty, Map.empty, "hetzner",
    Json.obj("connection" -> connection, "options" -> Json.obj("model" -> embedding)),
  )

  lazy val setup: Unit = {
    assert(client.forLlmEntity("providers").upsertEntity(provider).awaitf(10.seconds).createdOrUpdated, "the provider should be saved")
    assert(client.forLlmEntity("embedding-models").upsertEntity(embeddingModel).awaitf(10.seconds).createdOrUpdated, "the embedding model should be saved")
    await(5.seconds)
  }

  test("hetzner is a provider of text and embeddings, in the admin forms and the AI Studio catalog") {
    val definition = OpenAiLikeProviders.find("hetzner")
    assertEquals(definition.map(_.baseUrl), Some("https://inference.hetzner.com/v1"))
    assertEquals(definition.map(_.supportsEmbeddings), Some(true))
    assert(AiProvider.supportedProviders.contains("hetzner"))
    assert(AiProvider.openAiCompatibleProviders.contains("hetzner"))
    assert(EmbeddingModel.supportedProviders.contains("hetzner"))
    val studio = AiStudioCatalog.json.value.find(_.select("id").asOptString.contains("hetzner"))
    assert(studio.isDefined, "the AI Studio offers it as a connection")
    assertEquals(studio.get.select("label").asOptString, Some("Hetzner"))
    assertEquals(studio.get.select("base_url").asOptString, Some("https://inference.hetzner.com/v1"))
    assertEquals(studio.get.select("capabilities").as[Seq[String]].toSet, Set("text", "embedding"))
    assertEquals(studio.get.select("models").select("embedding").asOptString, Some(embedding))
  }

  test("a chat call gets the limit as max_tokens, gives back the reasoning, and is billed in dollars from the euro prices") {
    setup
    given env: Env = otoroshi.env
    val attrs = TypedMap.empty
    val resp = ext.states.provider(provider.id).flatMap(_.getChatClient()).get
      .call(ChatPrompt(Seq(ChatMessage.userStrInput("Hallo"))), attrs, Json.obj("max_completion_tokens" -> 50))(using ec, env)
      .awaitf(30.seconds)
    assert(resp.isRight, s"the call should succeed, got ${resp}")
    assertEquals(chatAuthorization.get(), "Bearer hit_test")
    // Hetzner documents `max_tokens` only, and ignores the fields it does not know
    assertEquals(chatBody.get().select("max_tokens").asOpt[Int], Some(50))
    assertEquals(chatBody.get().select("max_completion_tokens").asOpt[Int], None)
    assertEquals(chatBody.get().select("model").asOptString, Some(flash))
    val message = resp.toOption.get.headGeneration.message
    assertEquals(message.content, "Hallo!")
    assertEquals(message.reasoningText, Some("The user greets me, I greet back."))
    // the reasoning is in the output, priced as output; the tokens read from the cache are cheaper
    val expected = (
      BigDecimal(promptTokens - cachedTokens) * perToken(flashInput) + BigDecimal(cachedTokens) * perToken(flashCached) +
        BigDecimal(completionTokens) * perToken(flashOutput)
    ) * eur
    assertEquals(attrs.get(ChatClientWithCostsTracking.key).map(_.totalCost), Some(expected))
  }

  test("an embedding call is billed in dollars from the euro price of the model") {
    setup
    given env: Env = otoroshi.env
    val attrs = TypedMap.empty
    val resp = ext.states.embeddingModel(embeddingModel.id).flatMap(_.getEmbeddingModelClient()).get
      .embed(EmbeddingClientInputOptions(input = Seq("Hallo Welt")), Json.obj(), attrs)(using ec, env)
      .awaitf(30.seconds)
    assert(resp.isRight, s"the call should succeed, got ${resp}")
    assertEquals(embeddingBody.get().select("model").asOptString, Some(embedding))
    assertEquals(resp.toOption.get.embeddings.head.vector.toSeq, Seq(0.1f, 0.2f, 0.3f))
    assertEquals(attrs.get(ChatClientWithCostsTracking.key).map(_.totalCost), Some(BigDecimal(embeddingTokens) * perToken(embeddingInput) * eur))
  }

  test("every model is priced, under the names of Hugging Face and the ones the listing of Hetzner adds") {
    val prices = Map(
      "zai-org/GLM-5.3-Flash" -> ("0.10", "0.40"), "z-ai/glm-5.3-flash" -> ("0.10", "0.40"),
      "zai-org/GLM-5.3" -> ("0.63", "2.52"), "z-ai/glm-5.3" -> ("0.63", "2.52"),
      "Aleph-Alpha/Kolibri-1" -> ("0.07", "0.28"),
      "BAAI/bge-m3" -> ("0.01", "0"), "baai/bge-m3" -> ("0.01", "0"),
    )
    prices.foreach { case (model, (input, output)) =>
      val priced = ext.costsTracking.lookupModel("hetzner", model)
      assert(priced.isDefined, s"${model} should have a price")
      assertEquals(priced.get.input_cost_per_token, perToken(BigDecimal(input)) * eur, s"input price of ${model}")
      assertEquals(priced.get.output_cost_per_token, perToken(BigDecimal(output)) * eur, s"output price of ${model}")
    }
  }
}
