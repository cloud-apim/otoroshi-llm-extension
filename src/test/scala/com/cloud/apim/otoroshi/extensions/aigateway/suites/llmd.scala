package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.decorators.ChatClientWithCostsTracking
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, AiProvidersCatalog, DecisionModel, EmbeddingModel}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.{OpenAiLikeProviders, SystemOneProviders}
import com.cloud.apim.otoroshi.extensions.aigateway.studio.AiStudioCatalog
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatMessage, ChatPrompt, DecisionModelClientInputOptions, EmbeddingClientInputOptions, LlmExtensionOneOtoroshiServerPerSuite}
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

// ZML LLMD (issue #258): the inference server of ZML, hosted where you run it. One server answers the OpenAI api
// (chat completions, embeddings, models) and decisions on `/v1/systemone`, with the models it was started with. It
// has no api key of its own, reads `max_completion_tokens` and answers the reasoning in `reasoning_content`, the
// way the fake servers below do.
class ZmlLlmdSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  // the names `--model-name` gives the models of the servers
  val textModel = "lfm3"
  val embeddingModelName = "embeddinggemma"
  val decisionModelName = "startlux-decision"

  val chatBody = new AtomicReference[JsValue](JsNull)
  val chatAuthorization = new AtomicReference[String]("")
  val embeddingBody = new AtomicReference[JsValue](JsNull)
  val decisionBody = new AtomicReference[JsValue](JsNull)

  val (openAiPort, _) = createTestServerWithRoutes("llmd", routes => routes
    .post("/v1/chat/completions", (req, response) => {
      chatAuthorization.set(Option(req.requestHeaders().get("Authorization")).getOrElse(""))
      req.receive().aggregate().asString().flatMap { body =>
        chatBody.set(Json.parse(body))
        response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
          "id" -> "chatcmpl-llmd-1", "object" -> "chat.completion", "created" -> 1700000000, "model" -> textModel,
          "choices" -> Json.arr(Json.obj("index" -> 0, "finish_reason" -> "stop", "message" -> Json.obj(
            "role" -> "assistant", "content" -> "Bonjour !", "reasoning_content" -> "The user greets me, I greet back.",
          ))),
          "usage" -> Json.obj(
            "prompt_tokens" -> 12, "completion_tokens" -> 20, "total_tokens" -> 32,
            "prompt_tokens_details" -> Json.obj("cached_tokens" -> 0),
          ),
        ).stringify)).`then`()
      }
    })
    .get("/v1/models", (_, response) => response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
      "object" -> "list",
      "data" -> Json.arr(Json.obj("id" -> textModel, "object" -> "model", "created" -> 1700000000, "owned_by" -> "zml")),
    ).stringify)).`then`())
    .post("/v1/embeddings", (req, response) => req.receive().aggregate().asString().flatMap { body =>
      embeddingBody.set(Json.parse(body))
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
        "object" -> "list", "model" -> embeddingModelName,
        "data" -> Json.arr(Json.obj("object" -> "embedding", "index" -> 0, "embedding" -> Json.arr(0.1, 0.2, 0.3))),
        "usage" -> Json.obj("prompt_tokens" -> 4, "total_tokens" -> 4),
      ).stringify)).`then`()
    })
  )

  val (systemOnePort, _) = createTestServerWithRoutes("llmd-systemone", routes => routes
    .post("/v1/systemone", (req, response) => req.receive().aggregate().asString().flatMap { body =>
      decisionBody.set(Json.parse(body))
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
        "model" -> decisionModelName,
        "answers" -> Json.obj("urgent" -> Json.obj("type" -> "noul", "noul" -> 0.93)),
        "usage" -> Json.obj("input_tokens" -> 210, "output_tokens" -> 3),
      ).stringify)).`then`()
    })
  )

  def ext: AiExtension = otoroshi.env.adminExtensions.extension[AiExtension].get

  // what a server with no key in front of it is given: a base url and nothing else
  val connection = Json.obj("base_url" -> s"http://localhost:${openAiPort}/v1", "timeout" -> 10000)

  lazy val provider = AiProvider(
    id = s"provider_${UUID.randomUUID()}", name = "llmd", provider = "zml-llmd",
    connection = connection, options = Json.obj("model" -> textModel),
  )

  lazy val embeddingModel = EmbeddingModel(
    EntityLocation.default, s"embedding-model_${UUID.randomUUID()}", "llmd embeddings", "", Seq.empty, Map.empty, "zml-llmd",
    Json.obj("connection" -> connection, "options" -> Json.obj("model" -> embeddingModelName)),
  )

  lazy val decisionModel = DecisionModel(
    EntityLocation.default, s"decision-model_${UUID.randomUUID()}", "llmd decisions", "", Seq.empty, Map.empty, "zml-llmd",
    Json.obj(
      "connection" -> Json.obj("base_url" -> s"http://localhost:${systemOnePort}/v1", "timeout" -> 10000),
      "options" -> Json.obj("model" -> decisionModelName),
    ),
  )

  lazy val setup: Unit = {
    assert(client.forLlmEntity("providers").upsertEntity(provider).awaitf(10.seconds).createdOrUpdated, "the provider should be saved")
    assert(client.forLlmEntity("embedding-models").upsertEntity(embeddingModel).awaitf(10.seconds).createdOrUpdated, "the embedding model should be saved")
    assert(client.forLlmEntity("decision-models").upsertEntity(decisionModel).awaitf(10.seconds).createdOrUpdated, "the decision model should be saved")
    await(5.seconds)
  }

  test("LLMD is a provider of text, embeddings and decisions, in the admin forms and the AI Studio catalog") {
    val definition = OpenAiLikeProviders.find("zml-llmd")
    assertEquals(definition.map(_.baseUrl), Some("http://localhost:8000/v1"))
    assertEquals(definition.map(_.supportsEmbeddings), Some(true))
    // it reads `max_completion_tokens` as it is, and has no key to be read from the environment
    assertEquals(definition.map(_.paramMappings), Some(Map.empty[String, String]))
    assertEquals(definition.flatMap(_.apiKeyEnv), None)
    assert(AiProvider.supportedProviders.contains("zml-llmd"))
    assert(AiProvider.openAiCompatibleProviders.contains("zml-llmd"))
    assert(EmbeddingModel.supportedProviders.contains("zml-llmd"))
    assert(DecisionModel.supportedProviders.contains("zml-llmd"))
    assertEquals(SystemOneProviders.find("zml-llmd").map(_.baseUrl), Some("http://localhost:8000/v1"))
    assertEquals(AiProvidersCatalog.labelFor("zml-llmd"), "ZML LLMD")
    // a new decision model of the admin form starts on the server of its default address, with the model to name
    val decisionConfig = DecisionModel.defaultConfig("zml-llmd")
    assertEquals(decisionConfig.at("connection.base_url").asOptString, Some("http://localhost:8000/v1"))
    assertEquals(decisionConfig.at("options.model").asOptString, Some(""))
    val studio = AiStudioCatalog.json.value.find(_.select("id").asOptString.contains("zml-llmd"))
    assert(studio.isDefined, "the AI Studio offers it as a connection")
    assertEquals(studio.get.select("label").asOptString, Some("ZML LLMD"))
    assertEquals(studio.get.select("base_url").asOptString, Some("http://localhost:8000/v1"))
    assertEquals(studio.get.select("token_required").asOpt[Boolean], Some(false))
    assertEquals(studio.get.select("openai_like").asOpt[Boolean], Some(true))
    assertEquals(studio.get.select("capabilities").as[Seq[String]].toSet, Set("text", "embedding", "decision"))
    // the models are the ones the server runs: nothing to suggest
    assertEquals(studio.get.select("models").as[Map[String, String]], Map("text" -> "", "embedding" -> "", "decision" -> ""))
  }

  test("a chat call needs no key, keeps max_completion_tokens and gives back the reasoning of reasoning_content") {
    setup
    given env: Env = otoroshi.env
    val attrs = TypedMap.empty
    val resp = ext.states.provider(provider.id).flatMap(_.getChatClient()).get
      .call(ChatPrompt(Seq(ChatMessage.userStrInput("Bonjour"))), attrs, Json.obj("max_completion_tokens" -> 50))(using ec, env)
      .awaitf(30.seconds)
    assert(resp.isRight, s"the call should succeed, got ${resp}")
    assertEquals(chatBody.get().select("model").asOptString, Some(textModel))
    assertEquals(chatBody.get().select("max_completion_tokens").asOpt[Int], Some(50))
    assertEquals(chatBody.get().select("max_tokens").asOpt[Int], None)
    val message = resp.toOption.get.headGeneration.message
    assertEquals(message.content, "Bonjour !")
    assertEquals(message.reasoningText, Some("The user greets me, I greet back."))
    assertEquals(resp.toOption.get.metadata.usage.promptTokens, 12L)
    // a self hosted model has no price of its own: the call is not billed
    assertEquals(attrs.get(ChatClientWithCostsTracking.key), None)
  }

  test("the models of the server are listed from its /v1/models") {
    setup
    given env: Env = otoroshi.env
    val models = ext.states.provider(provider.id).flatMap(_.getChatClient()).get
      .listModels(false, TypedMap.empty)(using ec)
      .awaitf(30.seconds)
    assertEquals(models, Right(List(textModel)))
  }

  test("an embedding call reaches /v1/embeddings with the model of the server") {
    setup
    given env: Env = otoroshi.env
    val resp = ext.states.embeddingModel(embeddingModel.id).flatMap(_.getEmbeddingModelClient()).get
      .embed(EmbeddingClientInputOptions(input = Seq("Bonjour le monde")), Json.obj(), TypedMap.empty)(using ec, env)
      .awaitf(30.seconds)
    assert(resp.isRight, s"the call should succeed, got ${resp}")
    assertEquals(embeddingBody.get().select("model").asOptString, Some(embeddingModelName))
    assertEquals(embeddingBody.get().select("input").asOpt[Seq[String]], Some(Seq("Bonjour le monde")))
    assertEquals(resp.toOption.get.embeddings.head.vector.toSeq, Seq(0.1f, 0.2f, 0.3f))
  }

  test("a decision is asked on /v1/systemone, pictures included: the server knows whether its model looks at them") {
    setup
    given env: Env = otoroshi.env
    val attrs = TypedMap.empty
    val body = Json.obj(
      "state" -> "The checkout has been failing for every customer for the last hour.",
      "questions" -> Json.obj("urgent" -> Json.obj("type" -> "noul", "instructions" -> "Is this support request urgent ?")),
      "images" -> Json.arr("data:image/png;base64,aGV5"),
    )
    val resp = ext.states.decisionModel(decisionModel.id).flatMap(_.getDecisionModelClient()).get
      .decide(DecisionModelClientInputOptions.format.reads(body).get, body, attrs)(using ec, env)
      .awaitf(30.seconds)
    assert(resp.isRight, s"the call should succeed, got ${resp}")
    assertEquals(decisionBody.get().select("model").asOptString, Some(decisionModelName))
    assertEquals(decisionBody.get().select("questions").asOpt[JsObject], body.select("questions").asOpt[JsObject])
    assertEquals(decisionBody.get().select("images").asOpt[JsArray], Some(Json.arr("data:image/png;base64,aGV5")))
    assertEquals(resp.toOption.get.answers, Json.obj("urgent" -> Json.obj("type" -> "noul", "noul" -> 0.93)))
    assertEquals(resp.toOption.get.metadata.usage.input, 210L)
    assertEquals(attrs.get(ChatClientWithCostsTracking.key), None)
  }
}
