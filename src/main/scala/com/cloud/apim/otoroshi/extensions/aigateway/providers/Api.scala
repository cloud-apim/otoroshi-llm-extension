package com.cloud.apim.otoroshi.extensions.aigateway.providers

import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatErrors, ChatResponseMetadataUsage}
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.CostsOutput
import com.cloud.apim.otoroshi.extensions.aigateway.entities.ProviderMcpTools
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.{JsString, JsValue, Json}
import play.api.libs.ws.WSResponse

import java.util.concurrent.atomic.{AtomicLong, AtomicReference}
import scala.collection.concurrent.TrieMap
import scala.jdk.CollectionConverters.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

trait ApiClient[Resp, Chunk] {

  def supportsTools: Boolean
  def supportsStreaming: Boolean
  def supportsCompletion: Boolean

  def call(method: String, path: String, body: Option[JsValue], acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, Resp]]
  def callWithToolSupport(method: String, path: String, body: Option[JsValue], mcpTools: ProviderMcpTools, attrs: TypedMap, nameToFunction: Map[String, String], maxCalls: Int, currentCallCounter: Int, acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, Resp]] = {
    call(method, path, body, acc)
  }

  def stream(method: String, path: String, body: Option[JsValue], acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, (Source[Chunk, ?], WSResponse)]]
  def streamWithToolSupport(method: String, path: String, body: Option[JsValue], mcpTools: ProviderMcpTools, attrs: TypedMap, nameToFunction: Map[String, String], maxCalls: Int, currentCallCounter: Int, acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, (Source[Chunk, ?], WSResponse)]] = {
    stream(method, path, body, acc)
  }
}

trait NoStreamingApiClient[Resp] {

  def supportsTools: Boolean
  def supportsCompletion: Boolean
  final def supportsStreaming: Boolean = false

  def call(method: String, path: String, body: Option[JsValue], acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, Resp]]
  def callWithToolSupport(method: String, path: String, body: Option[JsValue], mcpTools: ProviderMcpTools, attrs: TypedMap, nameToFunction: Map[String, String], maxCalls: Int, currentCallCounter: Int, acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, Resp]] = {
    call(method, path, body, acc)
  }
}


object ProviderHelpers {

  private val warnedOnce = new TrieMap[String, Unit]()

  // logs a misconfiguration warning once per key, so it stays visible without flooding the logs
  // on every request
  def warnOnce(key: String, message: => String): Unit = {
    if (warnedOnce.putIfAbsent(key, ()).isEmpty) AiExtension.logger.warn(message)
  }

  // default max size of the error body read from a streamed provider response, see `readErrorBody`. Large enough
  // for validation errors echoing a whole conversation
  val defaultMaxErrorBodySize: Int = 4 * 1024 * 1024

  def maxErrorBodySize(env: Env): Int = {
    env.adminExtensions.extension[AiExtension].map(_.maxErrorBodySize).getOrElse(defaultMaxErrorBodySize)
  }

  // the provider error, wrapped with the status when it is not json (an html page from a load balancer, ...)
  def errorBodyJson(status: Int, raw: String): JsValue = {
    Try(Json.parse(raw)).getOrElse(Json.obj("status" -> status, "body" -> raw))
  }

  // the body of a provider error: its json, or its text when it is not json (an html page from a load balancer, ...)
  def errorBody(resp: WSResponse): JsValue = {
    val raw: String = resp.body
    Try {
      if (resp.contentType.contains("application/json")) {
        resp.json
      } else {
        Json.parse(raw)
      }
    }.getOrElse(JsString(raw))
  }

  // what a provider answered with an error status, kept with that status and its Retry-After (see `ChatErrors`)
  def upstreamError(resp: WSResponse, body: JsValue): JsValue = ChatErrors.upstream(resp.status, body, resp.header("Retry-After"))

  // reads and logs the body of a streamed provider response with an error status. `resp.body` / `resp.json` cannot
  // be used there: on a response from `.stream()`, play-ws falls back to a blocking read that fails past 13 chunks
  // or 50 ms, and the provider error is lost (issue #195). The body is read without blocking, truncated past
  // `maxSize` bytes, and always drained to release the connection
  def readErrorBody(from: String, resp: WSResponse, env: Env)(using ec: ExecutionContext): Future[String] = {
    readErrorBody(from, resp, env, maxErrorBodySize(env))
  }

  def readErrorBody(from: String, resp: WSResponse, env: Env, maxSize: Int)(using ec: ExecutionContext): Future[String] = {
    resp.bodyAsSource
      .runFold((ByteString.empty, false)) { case ((acc, truncated), chunk) =>
        if (acc.size + chunk.size <= maxSize) (acc ++ chunk, truncated) else (acc ++ chunk.take(maxSize - acc.size), true)
      }(using env.otoroshiMaterializer)
      .map { case (bytes, truncated) =>
        val raw = bytes.utf8String
        AiExtension.logger.error(s"Response with error from '${from}': ${resp.status} - ${raw}${if (truncated) s" (truncated to ${maxSize} bytes)" else ""}")
        raw
      }
  }
  def logBadResponse(from: String, resp: WSResponse): Unit = {
    AiExtension.logger.error(s"Response with error from '${from}': ${resp.status} - ${resp.body}")
  }
  def logCall(from: String, method: String, url: String, body: Option[JsValue] = None, opts: Map[String, String] = Map.empty)(using env: Env): Unit = {
    if (env.isDev || AiExtension.logger.isDebugEnabled) {
      val msg = s"calling provider '${from}' - ${method} - ${url} - ${opts} - ${body.map(_.prettify).getOrElse("")}"
      if (env.isDev) {
        AiExtension.logger.info(msg)
        // java.nio.file.Files.writeString(new java.io.File(s"req-${System.currentTimeMillis()}.json").toPath, body.map(_.prettify).getOrElse(""), java.nio.charset.StandardCharsets.UTF_8)
      } else if (AiExtension.logger.isDebugEnabled) {
        AiExtension.logger.debug(msg)
      }
    }
  }
  def logStream(from: String, method: String, url: String, body: Option[JsValue] = None, opts: Map[String, String] = Map.empty)(using env: Env): Unit = {
    if (env.isDev || AiExtension.logger.isDebugEnabled) {
      val msg = s"stream provider '${from}' - ${method} - ${url} - ${opts} - ${body.map(_.prettify).getOrElse("")}"
      if (env.isDev) {
        AiExtension.logger.info(msg)
        // java.nio.file.Files.writeString(new java.io.File(s"req-stream-${System.currentTimeMillis()}.json").toPath, body.map(_.prettify).getOrElse(""), java.nio.charset.StandardCharsets.UTF_8)
      } else if (AiExtension.logger.isDebugEnabled) {
        AiExtension.logger.debug(msg)
      }
    }
  }
  def wrapResponse[T](from: String, resp: WSResponse, env: Env)(f: WSResponse => T): Either[JsValue, T] = {
    if (env.isDev || AiExtension.logger.isDebugEnabled) {
      val msg = s"provider response '${from}' - ${resp.status} - ${resp.body}"
      if (env.isDev) {
        AiExtension.logger.info(msg)
        //java.nio.file.Files.writeString(new java.io.File(s"resp-${System.currentTimeMillis()}.json").toPath, resp.body.parseJson.prettify, java.nio.charset.StandardCharsets.UTF_8)
      } else if (AiExtension.logger.isDebugEnabled) {
        AiExtension.logger.debug(msg)
      }
    }
    if (resp.status == 200) {
      f(resp).right
    } else {
      logBadResponse(from, resp)
      upstreamError(resp, errorBody(resp)).left
    }
  }
  def wrapStreamResponse[T](from: String, resp: WSResponse, env: Env)(f: WSResponse => T)(using ec: ExecutionContext): Future[Either[JsValue, T]] = {
    if (env.isDev || AiExtension.logger.isDebugEnabled) {
      // the body of an error is logged by `readErrorBody`, it cannot be read twice
      val msg = s"provider stream response '${from}' - ${resp.status}${if (resp.status == 200) " - stream" else ""}"
      if (env.isDev) {
        AiExtension.logger.info(msg)
        // java.nio.file.Files.writeString(new java.io.File(s"resp-stream-${System.currentTimeMillis()}.json").toPath, resp.body.parseJson.prettify, java.nio.charset.StandardCharsets.UTF_8)
      } else if (AiExtension.logger.isDebugEnabled) {
        AiExtension.logger.debug(msg)
      }
    }
    if (resp.status == 200) {
      f(resp).rightf
    } else {
      readErrorBody(from, resp, env).map(raw => Left(upstreamError(resp, Try(Json.parse(raw)).getOrElse(JsString(raw)))))
    }
  }
}

object UsageAccumulator {

  // what a usage counts for, as the accumulator adds it up
  final case class Counts(prompt: Long, generation: Long, reasoning: Long, cached: Long, written: Long, costs: Option[CostsOutput])

  object Counts {
    // an OpenAI shaped usage: the completion includes the reasoning, unless the total says it does not. The prompt
    // includes the tokens read from the cache of the provider
    def openaiLike(prompt: Long, completion: Long, reasoning: Long, total: Option[Long], raw: JsValue, costs: Option[CostsOutput]): Counts = Counts(
      prompt = prompt,
      generation = ChatResponseMetadataUsage.outputWithReasoning(prompt, completion, reasoning, total),
      reasoning = reasoning,
      cached = ChatResponseMetadataUsage.openaiCachedTokens(raw).max(0L),
      written = ChatResponseMetadataUsage.openaiCacheWriteTokens(raw).max(0L),
      costs = costs,
    )
  }

  /**
   * One round trip of a stream of Gemini with its provider. OpenAI reports the usage of a stream once, in its last
   * chunk, and the gateway adds up every usage a stream reports; Gemini puts a running usage on every chunk, the
   * same prompt tokens on each one and a growing completion, which adding up counts several times (issue #254). The
   * usage a round trip reports replaces the one it reported before, so that it counts once. Each round trip of a tool
   * loop is a round of its own: they add up.
   */
  final class StreamRound {
    private val ref = new AtomicReference[Option[Counts]](None)

    def counts: Option[Counts] = ref.get()

    // a cost reported earlier in the round trip stays when the last usage does not repeat it
    private def replace(next: Counts): Unit = {
      ref.updateAndGet(previous => next.copy(costs = next.costs.orElse(previous.flatMap(_.costs))).some)
      ()
    }

    def updateOpenaiChunk(usageOpt: Option[OpenAiChatResponseChunkUsage]): Unit = usageOpt.foreach { usage =>
      replace(Counts.openaiLike(usage.prompt_tokens.getOrElse(0L), usage.completion_tokens.getOrElse(0L), usage.reasoningTokens.getOrElse(0L), usage.total_tokens, usage.raw, CostsOutput.fromOpenAiLikeUsage(usage.raw)))
    }
  }
}

class UsageAccumulator(initialPromptTokens: Long = 0L, initialGenerationTokens: Long = 0L, initialReasoningTokens: Long = 0L) {
  // the round trips of the streams of the call, each one counted for the last usage it reported
  private val streamRounds = new java.util.concurrent.ConcurrentLinkedQueue[UsageAccumulator.StreamRound]()
  private val promptTokensCounter: AtomicLong = new AtomicLong(initialPromptTokens)
  private val generationTokensCounter: AtomicLong = new AtomicLong(initialGenerationTokens)
  private val reasoningTokensCounter: AtomicLong = new AtomicLong(initialReasoningTokens)
  private val cachedTokensCounter: AtomicLong = new AtomicLong(0L)
  private val cacheWriteTokensCounter: AtomicLong = new AtomicLong(0L)
  // cost the provider reported for the call, when it reports one at all (OpenRouter does). Accumulated like the
  // token counters: a single logical call can span several round-trips when tool calls are involved.
  private val providerCostsRef: AtomicReference[Option[CostsOutput]] = new AtomicReference[Option[CostsOutput]](None)

  def updateProviderReportedCosts(usageOpt: Option[JsValue]): Unit = {
    usageOpt.flatMap(CostsOutput.fromOpenAiLikeUsage).foreach { costs =>
      providerCostsRef.updateAndGet(previous => previous.map(_.plus(costs)).orElse(costs.some))
    }
  }

  def update(promptTokens: Long, generationTokens: Long, reasoningTokens: Long): Unit = {
    promptTokensCounter.addAndGet(promptTokens)
    generationTokensCounter.addAndGet(generationTokens)
    reasoningTokensCounter.addAndGet(reasoningTokens)
  }

  // the prompt tokens the provider read from its cache and wrote to it, a part of the prompt tokens counted
  private def updateCache(cached: Long, written: Long): Unit = {
    cachedTokensCounter.addAndGet(cached.max(0L))
    cacheWriteTokensCounter.addAndGet(written.max(0L))
  }

  // an OpenAI shaped usage: the completion includes the reasoning, unless the total says it does not. The prompt
  // includes the tokens read from the cache of the provider
  private def updateOpenaiLike(prompt: Long, completion: Long, reasoning: Long, total: Option[Long], raw: JsValue): Unit = {
    promptTokensCounter.addAndGet(prompt)
    generationTokensCounter.addAndGet(ChatResponseMetadataUsage.outputWithReasoning(prompt, completion, reasoning, total))
    reasoningTokensCounter.addAndGet(reasoning)
    updateCache(ChatResponseMetadataUsage.openaiCachedTokens(raw), ChatResponseMetadataUsage.openaiCacheWriteTokens(raw))
  }

  def updateOpenai(usageOpt: Option[JsValue]): Unit = {
    usageOpt.foreach { usage =>
      updateOpenaiLike(
        usage.select("prompt_tokens").asOpt[Long].getOrElse(0L),
        usage.select("completion_tokens").asOpt[Long].getOrElse(0L),
        usage.at("completion_tokens_details.reasoning_tokens").asOpt[Long].getOrElse(0L),
        usage.select("total_tokens").asOpt[Long],
        usage,
      )
    }
    updateProviderReportedCosts(usageOpt)
  }

  def updateOllama(usageOpt: Option[JsValue]): Unit = {
    usageOpt.foreach { usage =>
      promptTokensCounter.addAndGet(usage.select("prompt_eval_count").asOpt[Long].getOrElse(0L))
      generationTokensCounter.addAndGet(usage.select("eval_count").asOpt[Long].getOrElse(0L))
      reasoningTokensCounter.addAndGet(usage.select("reasoning_count").asOpt[Long].getOrElse(0L))
    }
  }

  def updateCohere(usageOpt: Option[JsValue]): Unit = {
    usageOpt.foreach { usage =>
      promptTokensCounter.addAndGet(usage.select("tokens").select("input_tokens").asOpt[Long].getOrElse(0L))
      generationTokensCounter.addAndGet(usage.select("tokens").select("output_tokens").asOpt[Long].getOrElse(0L))
      generationTokensCounter.addAndGet(usage.select("tokens.reasoning_tokens").asOpt[Long].getOrElse(0L))
    }
  }

  def updateCohereChunk(usageOpt: Option[CohereChatResponseChunkUsage]): Unit = {
    usageOpt.foreach { usage =>
      promptTokensCounter.addAndGet(usage.input_tokens)
      generationTokensCounter.addAndGet(usage.output_tokens)
      reasoningTokensCounter.addAndGet(usage.reasoningTokens)
    }
  }

  def updateOpenaiChunk(usageOpt: Option[OpenAiChatResponseChunkUsage]): Unit = {
    usageOpt.foreach { usage =>
      updateOpenaiLike(usage.prompt_tokens.getOrElse(0L), usage.completion_tokens.getOrElse(0L), usage.reasoningTokens.getOrElse(0L), usage.total_tokens, usage.raw)
    }
    updateProviderReportedCosts(usageOpt.map(_.raw))
  }

  def updateAzureOpenaiChunk(usageOpt: Option[AzureOpenAiChatResponseChunkUsage]): Unit = {
    usageOpt.foreach { usage =>
      updateOpenaiLike(usage.prompt_tokens.getOrElse(0L), usage.completion_tokens.getOrElse(0L), usage.reasoning_tokens.getOrElse(0L), usage.total_tokens, usage.raw)
    }
  }

  // a stream whose every chunk carries the running usage of its round trip (Gemini) is read round trip by round
  // trip, see `UsageAccumulator.StreamRound`: one to open for each request of the stream, which its chunks update
  def streamRound(): UsageAccumulator.StreamRound = {
    val round = new UsageAccumulator.StreamRound()
    streamRounds.add(round)
    round
  }

  // Anthropic counts the tokens read from its cache and the ones written to it apart from `input_tokens`: they are
  // prompt tokens all the same
  private def updateAnthropicLike(usage: JsValue): Unit = {
    val cached = usage.select("cache_read_input_tokens").asOpt[Long].getOrElse(0L).max(0L)
    val written = usage.select("cache_creation_input_tokens").asOpt[Long].getOrElse(0L).max(0L)
    promptTokensCounter.addAndGet(usage.select("input_tokens").asOpt[Long].getOrElse(0L) + cached + written)
    generationTokensCounter.addAndGet(usage.select("output_tokens").asOpt[Long].getOrElse(0L))
    reasoningTokensCounter.addAndGet(usage.select("reasoning_tokens").asOpt[Long].getOrElse(0L))
    updateCache(cached, written)
  }

  def updateAnthropic(usageOpt: Option[JsValue]): Unit = usageOpt.foreach(updateAnthropicLike)

  def updateAnthropicChunk(usageOpt: Option[AnthropicChatResponseChunkUsage]): Unit = usageOpt.foreach(usage => updateAnthropicLike(usage.raw))

  // usage of the OpenAI Responses API: `input_tokens` / `output_tokens` instead of prompt/completion
  def updateOpenaiResponses(usageOpt: Option[JsValue]): Unit = {
    usageOpt.foreach { usage =>
      promptTokensCounter.addAndGet(usage.select("input_tokens").asOpt[Long].getOrElse(0L))
      generationTokensCounter.addAndGet(usage.select("output_tokens").asOpt[Long].getOrElse(0L))
      reasoningTokensCounter.addAndGet(usage.at("output_tokens_details.reasoning_tokens").asOpt[Long].getOrElse(0L))
      updateCache(usage.at("input_tokens_details.cached_tokens").asOpt[Long].getOrElse(0L), 0L)
    }
  }

  def usage(): ChatResponseMetadataUsage = {
    val rounds = streamRounds.asScala.toSeq.flatMap(_.counts)
    ChatResponseMetadataUsage(
      promptTokens = promptTokensCounter.get() + rounds.map(_.prompt).sum,
      generationTokens = generationTokensCounter.get() + rounds.map(_.generation).sum,
      reasoningTokens = reasoningTokensCounter.get() + rounds.map(_.reasoning).sum,
      providerCosts = (providerCostsRef.get().toSeq ++ rounds.flatMap(_.costs)).reduceOption(_.plus(_)),
      cachedTokens = cachedTokensCounter.get() + rounds.map(_.cached).sum,
      cacheWriteTokens = cacheWriteTokensCounter.get() + rounds.map(_.written).sum,
    )
  }
}
