package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.*
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import com.cloud.apim.otoroshi.extensions.aigateway.providers.{OpenAiChatResponseChunkUsage, UsageAccumulator}
import org.apache.pekko.stream.scaladsl.Sink
import otoroshi.env.Env
import otoroshi.models.EntityLocation
import otoroshi.next.models.*
import otoroshi.plugins.Keys as OtoroshiKeys
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.OpenAiCompatProxy
import play.api.libs.json.*
import reactor.core.publisher.Flux

import java.util.UUID
import scala.concurrent.duration.DurationInt

// A streamed answer keeps its text whatever chunk carries the `usage`. OpenAI sends it alone, in a last chunk
// with `choices: []`; Gemini's OpenAI compatible endpoint puts it on every chunk, its text chunks included. A
// chunk is read for the consumption, then dropped only when the usage is all it carries. Gemini's usage is a
// running one, the same prompt and a growing completion on each chunk: a Gemini stream counts for the last usage
// of each round trip, never for their sum (issue #254), and the round trips of a tool loop add up. The other apis
// report it once, and are read as they always were.
class StreamUsageChunksSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  private def chunk(choices: JsArray, usage: Option[Int]): String = "data: " + Json.obj(
    "id" -> "chatcmpl-1", "object" -> "chat.completion.chunk", "created" -> 1700000000, "model" -> "a-model",
    "choices" -> choices,
  ).applyOnWithOpt(usage) {
    case (obj, completion) => obj ++ Json.obj("usage" -> Json.obj("prompt_tokens" -> 6, "completion_tokens" -> completion, "total_tokens" -> (6 + completion)))
  }.stringify + "\n\n"

  private def choice(delta: JsObject, reason: Option[String] = None): JsArray = Json.arr(Json.obj(
    "index" -> 0, "delta" -> delta, "finish_reason" -> reason.map(JsString.apply).getOrElse(JsNull).asValue
  ))

  // Gemini: a usage on each text chunk
  val (geminiPort, _) = createTestServerWithRoutes("stream-usage-gemini", routes => routes
    .post("/v1beta/openai/chat/completions", (req, response) => req.receive().aggregate().asString().flatMap { _ =>
      response.status(200).addHeader("Content-Type", "text/event-stream").sendString(Flux.just(
        chunk(choice(Json.obj("role" -> "assistant", "content" -> "Hello")), Some(1)),
        chunk(choice(Json.obj("content" -> " world"), Some("stop")), Some(2)),
        "data: [DONE]\n\n",
      )).`then`()
    })
  )

  // OpenAI: text chunks without usage, then a usage only chunk
  val (openaiPort, _) = createTestServerWithRoutes("stream-usage-openai", routes => routes
    .post("/v1/chat/completions", (req, response) => req.receive().aggregate().asString().flatMap { _ =>
      response.status(200).addHeader("Content-Type", "text/event-stream").sendString(Flux.just(
        chunk(choice(Json.obj("role" -> "assistant", "content" -> "Hello")), None),
        chunk(choice(Json.obj("content" -> " world"), Some("stop")), None),
        chunk(Json.arr(), Some(2)),
        "data: [DONE]\n\n",
      )).`then`()
    })
  )

  lazy val gemini: AiProvider = AiProvider(
    id = s"provider_${UUID.randomUUID()}",
    name = "stream usage gemini",
    provider = "gemini",
    connection = Json.obj("base_url" -> s"http://localhost:${geminiPort}/v1beta/openai", "token" -> "test", "timeout" -> 10000),
    options = Json.obj("model" -> "a-model"),
  )

  lazy val openai: AiProvider = AiProvider(
    id = s"provider_${UUID.randomUUID()}",
    name = "stream usage openai",
    provider = "openai",
    connection = Json.obj("base_url" -> s"http://localhost:${openaiPort}/v1", "token" -> "sk-test", "timeout" -> 10000),
    options = Json.obj("model" -> "a-model"),
  )

  def route(name: String, target: AiProvider): NgRoute = NgRoute(
    location = EntityLocation.default,
    id = UUID.randomUUID().toString,
    name = s"stream usage ${name}",
    description = s"stream usage ${name}",
    tags = Seq.empty,
    metadata = Map.empty,
    enabled = true,
    debugFlow = false,
    capture = false,
    exportReporting = false,
    frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"${name}.streamusage.oto.tools"))),
    backend = NgBackend.empty.copy(targets = Seq(NgTarget.default)),
    plugins = NgPlugins(Seq(NgPluginInstance(
      plugin = s"cp:${classOf[OpenAiCompatProxy].getName}",
      config = NgPluginInstanceConfig(Json.obj("refs" -> Json.arr(target.id)))
    )))
  )

  lazy val setup: Unit = {
    Seq(gemini, openai).foreach { p =>
      assert(client.forLlmEntity("providers").upsertEntity(p).awaitf(10.seconds).createdOrUpdated, s"${p.name} should be saved")
    }
    Seq("gemini" -> gemini, "openai" -> openai).foreach { case (name, target) =>
      client.forEntity("proxy.otoroshi.io", "v1", "routes").upsertEntity(route(name, target)).awaitf(10.seconds)
    }
    await(5.seconds)
  }

  // the text of a streamed answer, put back together from the deltas
  def streamedText(name: String): String = {
    setup
    val body = Json.obj("model" -> "a-model", "stream" -> true, "messages" -> Json.arr(Json.obj("role" -> "user", "content" -> "Say hello")))
    val resp = client.call("POST", s"http://${name}.streamusage.oto.tools:${port}/", Map.empty, Some(body)).awaitf(30.seconds)
    assertEquals(resp.status, 200, resp.body)
    resp.body.split("\n").toSeq
      .filter(_.startsWith("data: {"))
      .map(l => Json.parse(l.stripPrefix("data: ")))
      .flatMap(_.select("choices").asOpt[Seq[JsObject]].getOrElse(Seq.empty))
      .flatMap(_.at("delta.content").asOpt[String])
      .mkString
  }

  test("a Gemini stream keeps the text of the chunks that carry a usage") {
    assertEquals(streamedText("gemini"), "Hello world")
  }

  test("an OpenAI stream still streams its text, its usage only chunk read and dropped") {
    assertEquals(streamedText("openai"), "Hello world")
  }

  // what the call is billed and audited on, once its stream has been read to the end: the usage auditing reads and
  // the analytics slug the costs are computed from
  def streamedUsage(provider: AiProvider): (ChatResponseMetadataUsage, Seq[JsObject]) = {
    setup
    given env: Env = otoroshi.env
    val attrs = TypedMap.empty
    val source = env.adminExtensions.extension[AiExtension].get.states.provider(provider.id).flatMap(_.getChatClient()).get
      .stream(ChatPrompt(Seq(ChatMessage.userStrInput("Say hello"))), attrs, Json.obj())(using ec, env).awaitf(30.seconds)
    assert(source.isRight, s"the stream should start, got ${source}")
    source.toOption.get.runWith(Sink.ignore)(using mat).awaitf(30.seconds)
    val slugs = attrs.get(OtoroshiKeys.ExtraAnalyticsDataKey).flatMap(_.select("ai").asOpt[Seq[JsObject]]).getOrElse(Seq.empty)
    (attrs.get(ChatClient.ApiUsageKey).map(_.usage).getOrElse(fail("no usage was recorded")), slugs)
  }

  test("a Gemini stream is counted on its last running usage, not on the sum of the usages of its chunks") {
    val (usage, slugs) = streamedUsage(gemini)
    assertEquals((usage.promptTokens, usage.generationTokens), (6L, 2L), "the prompt once, the completion as it ended")
    assertEquals(slugs.size, 1, "one analytics entry for the call")
    assertEquals(slugs.head.at("usage.prompt_tokens").asOpt[Long], Some(6L))
    assertEquals(slugs.head.at("usage.generation_tokens").asOpt[Long], Some(2L))
  }

  test("an OpenAI stream is counted on its usage only chunk, as before") {
    val (usage, slugs) = streamedUsage(openai)
    assertEquals((usage.promptTokens, usage.generationTokens), (6L, 2L))
    assertEquals(slugs.size, 1)
    assertEquals(slugs.head.at("usage.generation_tokens").asOpt[Long], Some(2L))
  }

  private def usageOf(json: JsObject): Option[OpenAiChatResponseChunkUsage] = Some(OpenAiChatResponseChunkUsage(json))

  test("each round trip of a stream counts for its last usage, and the round trips of a tool loop add up") {
    val acc = new UsageAccumulator()
    // the round trip asking for the tools, its usage running on every chunk
    val tools = acc.streamRound()
    tools.updateOpenaiChunk(usageOf(Json.obj("prompt_tokens" -> 10, "completion_tokens" -> 1, "total_tokens" -> 11)))
    tools.updateOpenaiChunk(None)
    tools.updateOpenaiChunk(usageOf(Json.obj("prompt_tokens" -> 10, "completion_tokens" -> 4, "total_tokens" -> 14, "prompt_tokens_details" -> Json.obj("cached_tokens" -> 8))))
    assertEquals((acc.usage().promptTokens, acc.usage().generationTokens, acc.usage().cachedTokens), (10L, 4L, 8L))
    // the round trip answering with what the tools gave, its usage in a last chunk
    val answer = acc.streamRound()
    answer.updateOpenaiChunk(None)
    answer.updateOpenaiChunk(usageOf(Json.obj("prompt_tokens" -> 30, "completion_tokens" -> 5, "total_tokens" -> 35, "completion_tokens_details" -> Json.obj("reasoning_tokens" -> 2))))
    val usage = acc.usage()
    assertEquals((usage.promptTokens, usage.generationTokens, usage.reasoningTokens, usage.cachedTokens), (40L, 9L, 2L, 8L))
  }

  test("the cost a provider reports for a stream counts once per round trip, the ones of the round trips add up") {
    val acc = new UsageAccumulator()
    val first = acc.streamRound()
    first.updateOpenaiChunk(usageOf(Json.obj("prompt_tokens" -> 10, "completion_tokens" -> 1, "cost" -> 0.001)))
    first.updateOpenaiChunk(usageOf(Json.obj("prompt_tokens" -> 10, "completion_tokens" -> 2, "cost" -> 0.002)))
    // a last usage without its cost keeps the one reported before
    first.updateOpenaiChunk(usageOf(Json.obj("prompt_tokens" -> 10, "completion_tokens" -> 3)))
    assertEquals(acc.usage().providerCosts.map(_.totalCost), Some(BigDecimal("0.002")))
    val second = acc.streamRound()
    second.updateOpenaiChunk(usageOf(Json.obj("prompt_tokens" -> 20, "completion_tokens" -> 1, "cost" -> 0.003)))
    assertEquals(acc.usage().providerCosts.map(_.totalCost), Some(BigDecimal("0.005")))
    // a round trip that reported nothing counts for nothing
    acc.streamRound()
    assertEquals((acc.usage().promptTokens, acc.usage().generationTokens), (30L, 4L))
  }
}
