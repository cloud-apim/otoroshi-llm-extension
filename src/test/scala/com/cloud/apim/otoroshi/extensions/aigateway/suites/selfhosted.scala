package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.decorators.ChatClientWithCostsTracking
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, AiProvidersCatalog, EmbeddingModel}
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

// The inference servers you run yourself: vLLM, SGLang, llama.cpp (llama-server), LM Studio, Docker Model Runner and
// LocalAI. Each one is a provider at the address it listens on by default, with no api key of its own (one can be set
// on the connection when the server asks for it) and the models it was started with. vLLM and SGLang read
// `max_completion_tokens`, the others document `max_tokens` only. The fake servers answer the reasoning in
// `reasoning_content`, the way vLLM, SGLang and llama.cpp do.
class SelfHostedServersSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  // the address each one listens on by default, whether it gets `max_tokens` for `max_completion_tokens`, and what it
  // serves besides text, as its documentation says
  case class Server(id: String, label: String, baseUrl: String, mapsMaxTokens: Boolean, models: Set[String], audioModes: Seq[String])

  val servers = Seq(
    Server("vllm", "vLLM", "http://localhost:8000/v1", mapsMaxTokens = false, Set("text", "embedding", "audio_stt"), Seq("stt")),
    Server("sglang", "SGLang", "http://localhost:30000/v1", mapsMaxTokens = false, Set("text", "embedding"), Seq.empty),
    Server("llama-cpp", "llama.cpp", "http://localhost:9931/v1", mapsMaxTokens = true, Set("text", "embedding", "audio_tts"), Seq("tts")),
    Server("lm-studio", "LM Studio", "http://localhost:1234/v1", mapsMaxTokens = true, Set("text", "embedding"), Seq.empty),
    Server("docker-model-runner", "Docker Model Runner", "http://localhost:12434/engines/v1", mapsMaxTokens = true, Set("text", "embedding"), Seq.empty),
    Server("localai", "LocalAI", "http://localhost:8080/v1", mapsMaxTokens = true, Set("text", "embedding", "image", "audio_stt", "audio_tts"), Seq("tts", "stt")),
  )

  val textModel = "qwen3-8b"
  val embeddingModelName = "embeddinggemma"

  val chatBody = new AtomicReference[JsValue](JsNull)
  val embeddingBody = new AtomicReference[JsValue](JsNull)

  val (openAiPort, _) = createTestServerWithRoutes("self-hosted", routes => routes
    .post("/v1/chat/completions", (req, response) => req.receive().aggregate().asString().flatMap { body =>
      chatBody.set(Json.parse(body))
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
        "id" -> "chatcmpl-self-hosted-1", "object" -> "chat.completion", "created" -> 1700000000, "model" -> textModel,
        "choices" -> Json.arr(Json.obj("index" -> 0, "finish_reason" -> "stop", "message" -> Json.obj(
          "role" -> "assistant", "content" -> "Bonjour !", "reasoning_content" -> "The user greets me, I greet back.",
        ))),
        "usage" -> Json.obj("prompt_tokens" -> 12, "completion_tokens" -> 20, "total_tokens" -> 32),
      ).stringify)).`then`()
    })
  )

  // Docker Model Runner serves the OpenAI api under `/engines/v1`
  val (dockerPort, _) = createTestServerWithRoutes("docker-model-runner", routes => routes
    .post("/engines/v1/embeddings", (req, response) => req.receive().aggregate().asString().flatMap { body =>
      embeddingBody.set(Json.parse(body))
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
        "object" -> "list", "model" -> embeddingModelName,
        "data" -> Json.arr(Json.obj("object" -> "embedding", "index" -> 0, "embedding" -> Json.arr(0.1, 0.2, 0.3))),
        "usage" -> Json.obj("prompt_tokens" -> 4, "total_tokens" -> 4),
      ).stringify)).`then`()
    })
  )

  def ext: AiExtension = otoroshi.env.adminExtensions.extension[AiExtension].get

  // what a server with no key in front of it is given: a base url and nothing else
  def provider(kind: String): AiProvider = AiProvider(
    id = s"provider_${UUID.randomUUID()}", name = kind, provider = kind,
    connection = Json.obj("base_url" -> s"http://localhost:${openAiPort}/v1", "timeout" -> 10000),
    options = Json.obj("model" -> textModel),
  )

  lazy val vllm = provider("vllm")
  lazy val llamaCpp = provider("llama-cpp")

  lazy val dockerEmbeddings = EmbeddingModel(
    EntityLocation.default, s"embedding-model_${UUID.randomUUID()}", "docker model runner embeddings", "", Seq.empty, Map.empty, "docker-model-runner",
    Json.obj("connection" -> Json.obj("base_url" -> s"http://localhost:${dockerPort}/engines/v1", "timeout" -> 10000), "options" -> Json.obj("model" -> embeddingModelName)),
  )

  lazy val setup: Unit = {
    Seq(vllm, llamaCpp).foreach { p =>
      assert(client.forLlmEntity("providers").upsertEntity(p).awaitf(10.seconds).createdOrUpdated, s"${p.name} should be saved")
    }
    assert(client.forLlmEntity("embedding-models").upsertEntity(dockerEmbeddings).awaitf(10.seconds).createdOrUpdated, "the embedding model should be saved")
    await(5.seconds)
  }

  test("each server is a provider at its default address, without a key, in the admin forms and the AI Studio catalog") {
    val studio = AiStudioCatalog.json.value
    servers.foreach { server =>
      val definition = OpenAiLikeProviders.find(server.id)
      assertEquals(definition.map(_.baseUrl), Some(server.baseUrl), s"default address of ${server.id}")
      assertEquals(definition.flatMap(_.apiKeyEnv), None, s"${server.id} has no key to read from the environment")
      val mappings = if (server.mapsMaxTokens) Map("max_completion_tokens" -> "max_tokens") else Map.empty[String, String]
      assertEquals(definition.map(_.paramMappings), Some(mappings), s"limit of ${server.id}")
      assertEquals(definition.map(_.supportsEmbeddings), Some(true), s"embeddings of ${server.id}")
      assert(AiProvider.supportedProviders.contains(server.id), s"${server.id} serves text")
      assert(AiProvider.openAiCompatibleProviders.contains(server.id), s"${server.id} is called on the OpenAI endpoints")
      assert(EmbeddingModel.supportedProviders.contains(server.id), s"${server.id} serves embeddings")
      assertEquals(AiProvidersCatalog.labelFor(server.id), server.label)
      val entry = studio.find(_.select("id").asOptString.contains(server.id))
      assert(entry.isDefined, s"the AI Studio offers ${server.id} as a connection")
      assertEquals(entry.get.select("label").asOptString, Some(server.label))
      assertEquals(entry.get.select("base_url").asOptString, Some(server.baseUrl))
      assertEquals(entry.get.select("token_required").asOpt[Boolean], Some(false), s"${server.id} connects without a key")
      assertEquals(entry.get.select("openai_like").asOpt[Boolean], Some(true))
      assertEquals(entry.get.select("audio_modes").as[Seq[String]], server.audioModes, s"audio of ${server.id}")
      // the models are the ones the server runs: nothing to suggest
      assertEquals(entry.get.select("models").as[Map[String, String]], server.models.map(_ -> "").toMap, s"models of ${server.id}")
    }
  }

  test("vLLM gets max_completion_tokens as is, llama.cpp gets it as max_tokens, both give back the reasoning and are not billed") {
    setup
    given env: Env = otoroshi.env
    def call(p: AiProvider): (JsValue, Option[String], Boolean) = {
      val attrs = TypedMap.empty
      val resp = ext.states.provider(p.id).flatMap(_.getChatClient()).get
        .call(ChatPrompt(Seq(ChatMessage.userStrInput("Bonjour"))), attrs, Json.obj("max_completion_tokens" -> 50))(using ec, env)
        .awaitf(30.seconds)
      assert(resp.isRight, s"the call to ${p.provider} should succeed, got ${resp}")
      (chatBody.get(), resp.toOption.get.headGeneration.message.reasoningText, attrs.get(ChatClientWithCostsTracking.key).isDefined)
    }
    val (vllmBody, vllmReasoning, vllmBilled) = call(vllm)
    assertEquals(vllmBody.select("max_completion_tokens").asOpt[Int], Some(50))
    assertEquals(vllmBody.select("max_tokens").asOpt[Int], None)
    assertEquals(vllmBody.select("model").asOptString, Some(textModel))
    assertEquals(vllmReasoning, Some("The user greets me, I greet back."))
    assert(!vllmBilled, "a self hosted model has no price of its own")
    val (llamaBody, llamaReasoning, llamaBilled) = call(llamaCpp)
    assertEquals(llamaBody.select("max_tokens").asOpt[Int], Some(50))
    assertEquals(llamaBody.select("max_completion_tokens").asOpt[Int], None)
    assertEquals(llamaReasoning, Some("The user greets me, I greet back."))
    assert(!llamaBilled)
  }

  test("Docker Model Runner is reached under /engines/v1") {
    setup
    given env: Env = otoroshi.env
    val resp = ext.states.embeddingModel(dockerEmbeddings.id).flatMap(_.getEmbeddingModelClient()).get
      .embed(EmbeddingClientInputOptions(input = Seq("Bonjour le monde")), Json.obj(), TypedMap.empty)(using ec, env)
      .awaitf(30.seconds)
    assert(resp.isRight, s"the call should succeed, got ${resp}")
    assertEquals(embeddingBody.get().select("model").asOptString, Some(embeddingModelName))
    assertEquals(resp.toOption.get.embeddings.head.vector.toSeq, Seq(0.1f, 0.2f, 0.3f))
  }
}
