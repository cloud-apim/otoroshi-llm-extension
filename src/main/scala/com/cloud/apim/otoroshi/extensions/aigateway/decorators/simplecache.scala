package com.cloud.apim.otoroshi.extensions.aigateway.decorators

import org.apache.pekko.stream.scaladsl.Source
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, BudgetPartition, ToolsSelection}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.LettuceRedisClientManager
import com.cloud.apim.otoroshi.extensions.aigateway.*
import com.github.blemale.scaffeine.Scaffeine
import otoroshi.el.GlobalExpressionLanguage
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*

import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future, Promise}
import io.lettuce.core.SetArgs

// ---------------------------------------------------------------------------
//  Entry point — picks the right implementation based on redis_url
// ---------------------------------------------------------------------------
object ChatClientWithSimpleCache {

  def applyIfPossible(tuple: (AiProvider, ChatClient, Env)): ChatClient = {
    if (tuple._1.cache.strategy.contains("simple")) {
      tuple._1.cache.redisUrl match {
        case Some(url) => new ChatClientWithSimpleCacheRedis(tuple._1, tuple._2, url)
        case None      => new ChatClientWithSimpleCacheMemory(tuple._1, tuple._2)
      }
    } else {
      tuple._2
    }
  }
}

// ---------------------------------------------------------------------------
//  Cache keys (shared by the simple and semantic caches)
// ---------------------------------------------------------------------------
object CacheKeys {

  def forPrompt(kind: ChatCallKind, prompt: ChatPrompt): String = {
    forQuery(kind, prompt.messages.map(forMessage).mkString(","))
  }

  // the role and the text of a message, and what else makes two conversations different: the parts of a message
  // that is not a single text (images, files), its tool calls, the result of which it holds, its reasoning. A
  // message made of a text alone keeps the key it always had
  private def forMessage(m: InputChatMessage): String = {
    val content = if (m.isSingleTextContent || !m.hasContent) m.content else JsArray(m.contentParts.map(_.json(ChatMessageContentFlavor.Common))).stringify.sha256
    s"${m.role}:${content}" +
      m.tool_calls.map(calls => s"|tool_calls:${JsArray(calls).stringify}").getOrElse("") +
      m.tool_call_id.map(id => s"|tool_call_id:${id}").getOrElse("") +
      (if (m.hasReasoning) s"|reasoning:${JsArray(m.reasoning).stringify.sha256}" else "")
  }

  // the endpoint is part of the key: a /responses answer is not interchangeable with a chat one
  def forQuery(kind: ChatCallKind, query: String): String = s"${kind.name}|${query}".sha512
}

// `key` is the one of the very same call. A call that is only close, by the `text` of its last user message, gets the
// answer of another one when everything else is the same: that is their `partition`
case class CacheQuery(key: String, partition: String, text: String)

object CacheQuery {

  // the fields of a body that are read from the messages of the prompt, and those the answer does not depend on
  private val notParameters = Set("messages", "input", "prompt", "model", "stream", "stream_options", "user", "metadata", "session_id", "safety_identifier", "prompt_cache_key")

  // nothing when the call goes on to `client` without the cache
  def of(kind: ChatCallKind, prompt: ChatPrompt, provider: AiProvider, client: ChatClient, body: JsValue, attrs: TypedMap)(using env: Env): Option[CacheQuery] = {
    // its one token answer is no answer to cache, and a cached answer would not count what is sent now
    if (TokenCounting.is(attrs)) None
    // what was answered for a model is only for the ones who may use it
    else if (!ModelConstraints.takes(provider, client, body, attrs)) None
    else CacheScope.of(provider, attrs).map { scope =>
      val question = prompt.messages.lastIndexWhere(_.role.toLowerCase().trim == "user")
      val conversation = prompt.messages.zipWithIndex.map {
        // its place, and what it holds besides its text (images, files)
        case (message, `question`) => json(message.copy(contentParts = message.contentParts.filterNot(isText)))
        case (message, _) => json(message)
      }
      val parameters = body.asOpt[JsObject].getOrElse(Json.obj()).fields.filterNot(f => notParameters.contains(f._1)).sortBy(_._1)
      // starts with a letter: it is a tag in the queries sent to redis
      val partition = "p" + (scope ++ Json.obj(
        "kind" -> kind.name,
        "model" -> ModelConstraints.requestedModel(client, body),
        "parameters" -> JsObject(parameters),
        "conversation" -> JsArray(conversation),
      )).stringify.sha256
      val text = prompt.messages.lift(question).map(_.wholeTextContent).filterNot(_.isBlank).getOrElse("no content")
      CacheQuery(CacheKeys.forQuery(kind, s"$partition|${CacheKeys.forPrompt(kind, prompt)}"), partition, text)
    }
  }

  private def isText(content: ChatMessageContent): Boolean = content match {
    case _: ChatMessageContent.TextContent => true
    case _ => false
  }

  private def json(message: InputChatMessage): JsObject =
    message.json(ChatMessageContentFlavor.Common).asObject ++ Json.obj("reasoning" -> JsArray(message.reasoning))
}

// Who shares the answers of a provider: everybody, unless its answers depend on who asks
object CacheScope {

  // nothing when an answer depends on more than the call and its caller: it is not to be given again
  def of(provider: AiProvider, attrs: TypedMap)(using env: Env): Option[JsObject] = {
    val behind = answering(provider)
    val tools = behind.flatMap(ToolsSelection.attached)
    // the inline functions of an agent are the ones of its run, and the messages a provider behind this one remembers
    // are not in the prompt
    if (tools.exists(_.startsWith("__inline_")) || behind.tail.exists(_.memory.isDefined)) None
    else {
      val caller: Option[JsValue] = provider.cache.caller match {
        case Some(expression) => sharedBy(expression, attrs).map(JsString(_)).orElse(callerOf(attrs).some)
        case None => Option.when(tools.nonEmpty || behind.tail.exists(_.guardrails.items.exists(readsCaller)))(callerOf(attrs))
      }
      Json.obj("provider" -> provider.id, "options" -> provider.options, "caller" -> caller).some
    }
  }

  // who `expression` shares the answers between. Nothing when the call does not have one of the values it reads: this
  // caller has answers of its own, it does not share them with all those who miss the same value
  private def sharedBy(expression: String, attrs: TypedMap)(using env: Env): Option[String] =
    BudgetPartition.evaluate(expression, attrs).map(_ => GlobalExpressionLanguage.apply(expression, attrs, env))

  // the provider, then the ones that may answer in its place: its fallback, the targets of a load balancer, the
  // candidates of a router, and what is behind them
  private def answering(provider: AiProvider)(using env: Env): Seq[AiProvider] = {
    val states = env.adminExtensions.extension[AiExtension].map(_.states)
    def next(p: AiProvider): Seq[AiProvider] = {
      val named = if (AiProvider.routingProviders.contains(p.provider.toLowerCase)) strings(p.options) else Seq.empty
      (p.providerFallback.toSeq ++ named).distinct.flatMap(id => states.flatMap(_.provider(id)))
    }
    @scala.annotation.tailrec
    def walk(todo: Seq[AiProvider], found: Seq[AiProvider]): Seq[AiProvider] = {
      val others = todo.flatMap(next).distinctBy(_.id).filterNot(p => found.exists(_.id == p.id))
      if (others.isEmpty) found else walk(others, found ++ others)
    }
    walk(Seq(provider), Seq(provider))
  }

  private def strings(json: JsValue): Seq[String] = json match {
    case JsString(value) => Seq(value)
    case JsArray(values) => values.toSeq.flatMap(strings)
    case JsObject(fields) => fields.values.toSeq.flatMap(strings)
    case _ => Seq.empty
  }

  private def readsCaller(item: GuardrailItem): Boolean = item.enabled && (item.filters.nonEmpty || Guardrails.programmable.contains(item.guardrailId))

  // who a tool is called for: the api key, the user and the token of the call, its address when it has none of them
  private def callerOf(attrs: TypedMap)(using env: Env): JsObject = {
    val known = Seq(
      "apikey" -> attrs.get(otoroshi.plugins.Keys.ApiKeyKey).map(_.clientId),
      "user" -> attrs.get(otoroshi.plugins.Keys.UserKey).map(user => s"${user.realm}|${user.email}"),
      "token" -> attrs.get(otoroshi.plugins.Keys.ElCtxKey).flatMap(_.get("sub")),
      "authorization" -> attrs.get(otoroshi.plugins.Keys.RequestKey).flatMap(_.headers.get("Authorization")),
    ).collect { case (name, Some(value)) => name -> JsString(value) }
    if (known.nonEmpty) JsObject(known) else Json.obj("ip" -> attrs.get(otoroshi.plugins.Keys.RequestKey).map(_.theIpAddress))
  }
}

object CachedStream {

  // the chunks as they come, all given to `keep` once the answer is over. One that failed or that nobody read until its
  // end is not kept, and what the others consumed was counted once
  def keeping(source: Source[ChatResponseChunk, ?])(keep: Seq[ChatResponseChunk] => Unit): Source[ChatResponseChunk, ?] = {
    val chunks = Seq.newBuilder[ChatResponseChunk]
    source.map { chunk =>
      if (chunk.choices.nonEmpty) chunks += chunk.copy(usage = None, costs = None, impacts = None, budget = None)
      chunk
    }.concatLazy(Source.lazySource { () =>
      keep(chunks.result())
      Source.empty[ChatResponseChunk]
    })
  }
}

// ---------------------------------------------------------------------------
//  JSON serialization helpers (shared by both implementations)
// ---------------------------------------------------------------------------
object SimpleCacheSerialization {

  def serializeResponse(resp: ChatResponse, at: Long): String = {
    Json.stringify(Json.obj(
      "generations" -> JsArray(resp.generations.map(g => Json.obj(
        "role" -> g.message.role,
        "content" -> g.message.content,
        "prefix" -> g.message.prefix.map(JsBoolean.apply).getOrElse(JsNull).asValue,
        "raw" -> g.message.raw
      ))),
      "usage" -> resp.metadata.usage.json,
      "raw" -> resp.raw,
      "at" -> at
    ))
  }

  def deserializeResponse(value: String): (ChatResponse, Long) = {
    val json = Json.parse(value)
    val at = json.select("at").as[Long]
    val generations = json.select("generations").as[Seq[JsObject]].map { g =>
      ChatGeneration(OutputChatMessage(
        role = g.select("role").asString,
        content = g.select("content").asString,
        prefix = g.select("prefix").asOpt[Boolean],
        raw = g.select("raw").asOpt[JsObject].getOrElse(g)
      ))
    }
    val usage = json.select("usage").asOpt[JsObject].map { u =>
      ChatResponseMetadataUsage(
        promptTokens = u.select("prompt_tokens").asOpt[Long].getOrElse(0L),
        generationTokens = u.select("generation_tokens").asOpt[Long].getOrElse(0L),
        reasoningTokens = u.select("reasoning_tokens").asOpt[Long].getOrElse(0L),
        cachedTokens = u.select("cached_tokens").asOpt[Long].getOrElse(0L),
        cacheWriteTokens = u.select("cache_write_tokens").asOpt[Long].getOrElse(0L),
      )
    }.getOrElse(ChatResponseMetadataUsage.empty)
    val raw = json.select("raw").asOpt[JsValue].getOrElse(Json.obj())
    val resp = ChatResponse(generations, ChatResponseMetadata(ChatResponseMetadataRateLimit.empty, usage, None), raw)
    (resp, at)
  }

  def serializeChunks(chunks: Seq[ChatResponseChunk], at: Long): String = {
    Json.stringify(Json.obj(
      "chunks" -> JsArray(chunks.map { c =>
        Json.obj(
          "id" -> c.id,
          "created" -> c.created,
          "model" -> c.model,
          "choices" -> JsArray(c.choices.map(_.json))
        )
      }),
      "at" -> at
    ))
  }

  def deserializeChunks(value: String): (Seq[ChatResponseChunk], Long) = {
    val json = Json.parse(value)
    val at = json.select("at").as[Long]
    val chunks = json.select("chunks").as[Seq[JsObject]].map { c =>
      ChatResponseChunk(
        id = c.select("id").asString,
        created = c.select("created").as[Long],
        model = c.select("model").asString,
        choices = c.select("choices").as[Seq[JsObject]].map { ch =>
          val delta = ch.select("delta").as[JsObject]
          ChatResponseChunkChoice(
            index = ch.select("index").asOpt[Long].getOrElse(0L),
            delta = ChatResponseChunkChoiceDelta.fromJson(delta),
            finishReason = ch.select("finish_reason").asOptString
          )
        }
      )
    }
    (chunks, at)
  }
}

// ---------------------------------------------------------------------------
//  In-memory implementation (Caffeine)
// ---------------------------------------------------------------------------
object ChatClientWithSimpleCacheMemory {

  val cache = Scaffeine()
    .expireAfter[String, (FiniteDuration, ChatResponse, Long)](
      create = (_, value) => value._1,
      update = (_, _, currentDuration) => currentDuration,
      read = (_, _, currentDuration) => currentDuration
    )
    .maximumSize(5000)
    .build[String, (FiniteDuration, ChatResponse, Long)]()

  val stream_cache = Scaffeine()
    .expireAfter[String, (FiniteDuration, Seq[ChatResponseChunk], Long)](
      create = (_, value) => value._1,
      update = (_, _, currentDuration) => currentDuration,
      read = (_, _, currentDuration) => currentDuration
    )
    .maximumSize(5000)
    .build[String, (FiniteDuration, Seq[ChatResponseChunk], Long)]()
}

class ChatClientWithSimpleCacheMemory(originalProvider: AiProvider, val chatClient: ChatClient) extends DecoratorChatClient {

  private val ttl = originalProvider.cache.ttl

  override def invoke(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    val key = CacheQuery.of(kind, originalPrompt, originalProvider, chatClient, originalBody, attrs) match {
      case None => return chatClient.invoke(kind, originalPrompt, attrs, originalBody)
      case Some(query) => query.key
    }
    ChatClientWithSimpleCacheMemory.cache.getIfPresent(key) match {
      case Some((_, response, at)) =>
        val age = (System.currentTimeMillis() - at).millis
        response.copy(metadata = response.metadata.copy(
          usage = ChatResponseMetadataUsage.empty,
          cache = Some(ChatResponseCache(ChatResponseCacheStatus.Hit, key, ttl, age))
        )).rightf
      case None =>
        chatClient.invoke(kind, originalPrompt, attrs, originalBody).map {
          case Left(err) => err.left
          case Right(resp) =>
            ChatClientWithSimpleCacheMemory.cache.put(key, (ttl, resp, System.currentTimeMillis()))
            resp.copy(metadata = resp.metadata.copy(
              cache = Some(ChatResponseCache(ChatResponseCacheStatus.Miss, key, ttl, 0.millis))
            )).right
        }
    }
  }

  override def invokeStream(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    val key = CacheQuery.of(kind, originalPrompt, originalProvider, chatClient, originalBody, attrs) match {
      case None => return chatClient.invokeStream(kind, originalPrompt, attrs, originalBody)
      case Some(query) => query.key
    }
    ChatClientWithSimpleCacheMemory.stream_cache.getIfPresent(key) match {
      case Some((_, response, _)) => Source(response.toList).rightf
      case None =>
        chatClient.invokeStream(kind, originalPrompt, attrs, originalBody).map {
          case Left(err) => err.left
          case Right(resp) =>
            CachedStream.keeping(resp) { chunks =>
              ChatClientWithSimpleCacheMemory.stream_cache.put(key, (ttl, chunks, System.currentTimeMillis()))
            }.right
        }
    }
  }
}

// ---------------------------------------------------------------------------
//  Redis implementation (Lettuce via LettuceRedisClientManager)
// ---------------------------------------------------------------------------
class ChatClientWithSimpleCacheRedis(originalProvider: AiProvider, val chatClient: ChatClient, redisUrl: String) extends DecoratorChatClient {

  private val ttl = originalProvider.cache.ttl

  private def toFuture[T](stage: java.util.concurrent.CompletionStage[T]): Future[T] = {
    val promise = Promise[T]()
    stage.whenComplete(new java.util.function.BiConsumer[T, Throwable] {
      override def accept(result: T, error: Throwable): Unit = {
        if (error != null) promise.failure(error)
        else promise.success(result)
      }
    })
    promise.future
  }

  private def redisGet(key: String)(using ec: ExecutionContext): Future[Option[String]] = {
    toFuture(LettuceRedisClientManager.getConnection(redisUrl).async().get(key))
      .map(Option(_))
      .recover { case _ => None }
  }

  private def redisPut(key: String, value: String)(using ec: ExecutionContext): Unit = {
    toFuture(LettuceRedisClientManager.getConnection(redisUrl).async().set(key, value, SetArgs.Builder.px(ttl.toMillis)))
  }

  override def invoke(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    val key = CacheQuery.of(kind, originalPrompt, originalProvider, chatClient, originalBody, attrs) match {
      case None => return chatClient.invoke(kind, originalPrompt, attrs, originalBody)
      case Some(query) => query.key
    }
    redisGet(s"simple-cache:call:$key").flatMap {
      case Some(value) =>
        scala.util.Try(SimpleCacheSerialization.deserializeResponse(value)).toOption match {
          case Some((response, at)) =>
            val age = (System.currentTimeMillis() - at).millis
            response.copy(metadata = response.metadata.copy(
              usage = ChatResponseMetadataUsage.empty,
              cache = Some(ChatResponseCache(ChatResponseCacheStatus.Hit, key, ttl, age))
            )).rightf
          case None => callAndCache(kind, key, originalPrompt, attrs, originalBody)
        }
      case None => callAndCache(kind, key, originalPrompt, attrs, originalBody)
    }
  }

  private def callAndCache(kind: ChatCallKind, key: String, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    chatClient.invoke(kind, originalPrompt, attrs, originalBody).map {
      case Left(err) => err.left
      case Right(resp) =>
        redisPut(s"simple-cache:call:$key", SimpleCacheSerialization.serializeResponse(resp, System.currentTimeMillis()))
        resp.copy(metadata = resp.metadata.copy(
          cache = Some(ChatResponseCache(ChatResponseCacheStatus.Miss, key, ttl, 0.millis))
        )).right
    }
  }

  override def invokeStream(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    val key = CacheQuery.of(kind, originalPrompt, originalProvider, chatClient, originalBody, attrs) match {
      case None => return chatClient.invokeStream(kind, originalPrompt, attrs, originalBody)
      case Some(query) => query.key
    }
    redisGet(s"simple-cache:stream:$key").flatMap {
      case Some(value) =>
        scala.util.Try(SimpleCacheSerialization.deserializeChunks(value)).toOption match {
          case Some((chunks, _)) => Source(chunks.toList).rightf
          case None => streamAndCache(kind, key, originalPrompt, attrs, originalBody)
        }
      case None => streamAndCache(kind, key, originalPrompt, attrs, originalBody)
    }
  }

  private def streamAndCache(kind: ChatCallKind, key: String, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    chatClient.invokeStream(kind, originalPrompt, attrs, originalBody).map {
      case Left(err) => err.left
      case Right(resp) =>
        CachedStream.keeping(resp) { chunks =>
          redisPut(s"simple-cache:stream:$key", SimpleCacheSerialization.serializeChunks(chunks, System.currentTimeMillis()))
        }.right
    }
  }
}
