package com.cloud.apim.otoroshi.extensions.aigateway.decorators

import org.apache.pekko.stream.scaladsl.{Sink, Source}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import com.cloud.apim.otoroshi.extensions.aigateway.providers.LettuceRedisClientManager
import com.cloud.apim.otoroshi.extensions.aigateway.*
import com.github.benmanes.caffeine.cache.RemovalCause
import com.github.blemale.scaffeine.Scaffeine
import dev.langchain4j.data.document.Metadata
import dev.langchain4j.data.embedding.Embedding
import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.store.embedding.EmbeddingSearchRequest
import dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey
import io.lettuce.core.codec.StringCodec
import io.lettuce.core.output.{IntegerOutput, NestedMultiOutput, StatusOutput}
import io.lettuce.core.protocol.{CommandArgs, ProtocolKeyword}
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.{JsArray, JsObject, JsValue, Json}

import java.nio.charset.StandardCharsets
import java.nio.{ByteBuffer, ByteOrder}
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.{DurationInt, DurationLong, FiniteDuration}
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters.*
import io.lettuce.core.SetArgs

// ---------------------------------------------------------------------------
//  Entry point — picks the right implementation based on redis_url
// ---------------------------------------------------------------------------
object ChatClientWithSemanticCache {

  lazy val localEmbeddingModel = new dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel()

  def applyIfPossible(tuple: (AiProvider, ChatClient, Env)): ChatClient = {
    if (tuple._1.cache.strategy.contains("semantic")) {
      tuple._1.cache.redisUrl match {
        case Some(url) => new ChatClientWithSemanticCacheRedis(tuple._1, tuple._2, url)
        case None      => new ChatClientWithSemanticCacheMemory(tuple._1, tuple._2)
      }
    } else {
      tuple._2
    }
  }

  /**
   * Generate an embedding vector for the given text.
   * If embeddingRef is set and points to a valid EmbeddingModel entity, use it.
   * Otherwise, fall back to the local AllMiniLmL6V2 model.
   * The embedding is a call of its own, made for the caller of the chat call: it carries who that is.
   */
  def embedText(text: String, embeddingRef: Option[String], embeddingModel: Option[String] = None, attrs: TypedMap = TypedMap.empty)(using ec: ExecutionContext, env: Env): Future[Array[Float]] = {
    embeddingRef.flatMap { ref =>
      env.adminExtensions.extension[AiExtension]
        .flatMap(_.states.embeddingModel(ref))
        .flatMap(_.withModel(embeddingModel).getEmbeddingModelClient()(using env))
    } match {
      case Some(client) =>
        client.embed(
          EmbeddingClientInputOptions(input = Seq(text)),
          Json.obj(),
          ChildCall.attrs(attrs)
        ).map {
          case Right(response) if response.embeddings.nonEmpty => response.embeddings.head.vector
          case _ => localEmbeddingModel.embed(text).content().vector() // fallback on error
        }.recover {
          case _ => localEmbeddingModel.embed(text).content().vector() // fallback on exception
        }
      case None =>
        Future.successful(localEmbeddingModel.embed(text).content().vector())
    }
  }
}

// ---------------------------------------------------------------------------
//  What a call asks (shared by both implementations)
// ---------------------------------------------------------------------------

// `key` is the one of the very same call. A call that is only close, by the `text` of its last user message, gets the
// answer of another one when everything else is the same: that is their `partition`
case class SemanticCacheQuery(key: String, partition: String, text: String)

object SemanticCacheQuery {

  // the fields of a body that are read from the messages of the prompt, and those the answer does not depend on
  private val notParameters = Set("messages", "input", "prompt", "model", "stream", "stream_options", "user", "metadata", "session_id", "safety_identifier", "prompt_cache_key")

  def of(kind: ChatCallKind, prompt: ChatPrompt, model: Option[String], body: JsValue): SemanticCacheQuery = {
    val question = prompt.messages.lastIndexWhere(_.role.toLowerCase().trim == "user")
    val conversation = prompt.messages.zipWithIndex.map {
      // its place, and what it holds besides its text (images, files)
      case (message, `question`) => json(message.copy(contentParts = message.contentParts.filterNot(isText)))
      case (message, _) => json(message)
    }
    val parameters = body.asOpt[JsObject].getOrElse(Json.obj()).fields.filterNot(f => notParameters.contains(f._1)).sortBy(_._1)
    // starts with a letter: it is a tag in the queries sent to redis
    val partition = "p" + Json.obj(
      "kind" -> kind.name,
      "model" -> model,
      "parameters" -> JsObject(parameters),
      "conversation" -> JsArray(conversation),
    ).stringify.sha256
    val text = prompt.messages.lift(question).map(_.wholeTextContent).filterNot(_.isBlank).getOrElse("no content")
    SemanticCacheQuery(CacheKeys.forQuery(kind, s"$partition|${CacheKeys.forPrompt(kind, prompt)}"), partition, text)
  }

  private def isText(content: ChatMessageContent): Boolean = content match {
    case _: ChatMessageContent.TextContent => true
    case _ => false
  }

  private def json(message: InputChatMessage): JsObject =
    message.json(ChatMessageContentFlavor.Common).asObject ++ Json.obj("reasoning" -> JsArray(message.reasoning))
}

// ---------------------------------------------------------------------------
//  In-memory implementation (Caffeine + LangChain4j InMemoryEmbeddingStore)
// ---------------------------------------------------------------------------
object ChatClientWithSemanticCacheMemory {
  lazy val embeddingStores = new TrieMap[String, dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore[TextSegment]]()
  lazy val cache = Scaffeine()
    .expireAfter[String, (FiniteDuration, ChatResponse, Long)](
      create = (_, value) => value._1,
      update = (_, _, currentDuration) => currentDuration,
      read = (_, _, currentDuration) => currentDuration
    )
    .maximumSize(5000)
    .build[String, (FiniteDuration, ChatResponse, Long)]()
  lazy val stream_cache = Scaffeine()
    .expireAfter[String, (FiniteDuration, Seq[ChatResponseChunk], Long)](
      create = (_, value) => value._1,
      update = (_, _, currentDuration) => currentDuration,
      read = (_, _, currentDuration) => currentDuration
    )
    .maximumSize(5000)
    .build[String, (FiniteDuration, Seq[ChatResponseChunk], Long)]()
  lazy val cacheEmbeddingCleanup = Scaffeine()
    .expireAfter[String, (FiniteDuration, Function[String, Unit])](
      create = (_, value) => value._1,
      update = (_, _, currentDuration) => currentDuration,
      read = (_, _, currentDuration) => currentDuration
    )
    .removalListener((key: String, value: (FiniteDuration, Function[String, Unit]), _: RemovalCause) => {
      value._2(key)
    })
    .maximumSize(5000)
    .build[String, (FiniteDuration, Function[String, Unit])]()
}

class ChatClientWithSemanticCacheMemory(originalProvider: AiProvider, val chatClient: ChatClient) extends DecoratorChatClient {

  private val ttl = originalProvider.cache.ttl
  private val embeddingRef = originalProvider.cache.embeddingRef
  private val embeddingModel = originalProvider.cache.embeddingModel

  private def getStore = ChatClientWithSemanticCacheMemory.embeddingStores.getOrUpdate(originalProvider.id) {
    new dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore[TextSegment]()
  }

  // the id of the closest question of the same partition
  private def searchSimilar(query: SemanticCacheQuery, vector: Array[Float]): Option[String] = {
    getStore.search(
      EmbeddingSearchRequest.builder()
        .queryEmbedding(new Embedding(vector))
        .filter(metadataKey("partition").isEqualTo(query.partition))
        .maxResults(1)
        .minScore(originalProvider.cache.score)
        .build()
    ).matches().asScala.headOption.map(_.embeddingId())
  }

  private def storeEmbedding(query: SemanticCacheQuery, vector: Array[Float]): Unit = {
    val embeddingStore = getStore
    embeddingStore.add(query.key, new Embedding(vector), TextSegment.from(query.text, Metadata.from("partition", query.partition)))
    ChatClientWithSemanticCacheMemory.cacheEmbeddingCleanup.put(query.key, (ttl, (key) => {
      embeddingStore.remove(key)
    }))
  }

  private def notInCache(kind: ChatCallKind, query: SemanticCacheQuery, vector: Array[Float], originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    chatClient.invoke(kind, originalPrompt, attrs, originalBody).map {
      case Left(err) => err.left
      case Right(resp) =>
        ChatClientWithSemanticCacheMemory.cache.put(query.key, (ttl, resp, System.currentTimeMillis()))
        storeEmbedding(query, vector)
        resp.copy(metadata = resp.metadata.copy(
          cache = Some(ChatResponseCache(ChatResponseCacheStatus.Miss, query.key, ttl, 0.millis))
        )).right
    }
  }

  private def notInCacheStream(kind: ChatCallKind, query: SemanticCacheQuery, vector: Array[Float], originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    val r = chatClient.invokeStream(kind, originalPrompt, attrs, originalBody)
    r.map {
      case Left(err) => err.left
      case Right(resp) =>
        var chunks = Seq.empty[ChatResponseChunk]
        resp
          .alsoTo(Sink.foreach { chunk => chunks = chunks :+ chunk })
          .alsoTo(Sink.onComplete { _ =>
            ChatClientWithSemanticCacheMemory.stream_cache.put(query.key, (ttl, chunks, System.currentTimeMillis()))
            storeEmbedding(query, vector)
          }).right
    }
  }

  override def invoke(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    // its one token answer is no answer to cache, and a cached answer would not count what is sent now
    if (TokenCounting.is(attrs)) return chatClient.invoke(kind, originalPrompt, attrs, originalBody)
    // what was answered for a model is only for the ones who may use it
    if (!ModelConstraints.takes(originalProvider, chatClient, originalBody, attrs)) return chatClient.invoke(kind, originalPrompt, attrs, originalBody)
    val query = SemanticCacheQuery.of(kind, originalPrompt, ModelConstraints.requestedModel(chatClient, originalBody), originalBody)
    val key = query.key
    ChatClientWithSemanticCacheMemory.cache.getIfPresent(key) match {
      case Some((_, response, at)) =>
        response.copy(metadata = response.metadata.copy(
          usage = ChatResponseMetadataUsage.empty,
          cache = Some(ChatResponseCache(ChatResponseCacheStatus.Hit, key, ttl, (System.currentTimeMillis() - at).millis))
        )).rightf
      case None =>
        ChatClientWithSemanticCache.embedText(query.text, embeddingRef, embeddingModel, attrs).flatMap { vector =>
          searchSimilar(query, vector).flatMap(ChatClientWithSemanticCacheMemory.cache.getIfPresent) match {
            case None => notInCache(kind, query, vector, originalPrompt, attrs, originalBody)
            case Some((_, response, at)) =>
              response.copy(metadata = response.metadata.copy(
                usage = ChatResponseMetadataUsage.empty,
                cache = Some(ChatResponseCache(ChatResponseCacheStatus.Hit, key, ttl, (System.currentTimeMillis() - at).millis))
              )).rightf
          }
        }
    }
  }

  override def invokeStream(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    if (!ModelConstraints.takes(originalProvider, chatClient, originalBody, attrs)) return chatClient.invokeStream(kind, originalPrompt, attrs, originalBody)
    val query = SemanticCacheQuery.of(kind, originalPrompt, ModelConstraints.requestedModel(chatClient, originalBody), originalBody)
    val key = query.key
    ChatClientWithSemanticCacheMemory.stream_cache.getIfPresent(key) match {
      case Some((_, response, _)) => Source(response.toList).rightf
      case None =>
        ChatClientWithSemanticCache.embedText(query.text, embeddingRef, embeddingModel, attrs).flatMap { vector =>
          searchSimilar(query, vector).flatMap(ChatClientWithSemanticCacheMemory.stream_cache.getIfPresent) match {
            case None => notInCacheStream(kind, query, vector, originalPrompt, attrs, originalBody)
            case Some((_, response, _)) => Source(response.toList).rightf
          }
        }
    }
  }
}

// ---------------------------------------------------------------------------
//  Redis implementation (Lettuce + RediSearch for vector similarity)
//  Embeddings stored via HSET + FT.SEARCH, responses via GET/PSETEX
//  TTL on both embedding hashes and response keys => auto-expiry
// ---------------------------------------------------------------------------
object ChatClientWithSemanticCacheRedis {

  // index name → dims used at creation time
  private val verifiedIndices = new TrieMap[String, Int]()
  def resetVerifiedIndex(indexName: String): Unit = verifiedIndices.remove(indexName)

  private def cmd(cmdName: String): ProtocolKeyword = new ProtocolKeyword {
    private val bytes = cmdName.getBytes(StandardCharsets.US_ASCII)
    override def getBytes: Array[Byte] = bytes
    override def name(): String = cmdName
  }

  val FT_CREATE: ProtocolKeyword = cmd("FT.CREATE")
  val FT_SEARCH: ProtocolKeyword = cmd("FT.SEARCH")
  val HSET: ProtocolKeyword = cmd("HSET")
}

class ChatClientWithSemanticCacheRedis(originalProvider: AiProvider, val chatClient: ChatClient, redisUrl: String) extends DecoratorChatClient {

  import ChatClientWithSemanticCacheRedis.*

  private val ttl = originalProvider.cache.ttl
  private val minScore = originalProvider.cache.score
  private val embeddingRef = originalProvider.cache.embeddingRef
  private val embeddingModel = originalProvider.cache.embeddingModel
  private val providerId = originalProvider.id
  // v2: the schema of the index has the partition of the questions
  private val indexName = s"sem-cache:v2:$providerId:idx"
  private val embKeyPrefix = s"sem-cache:v2:$providerId:"

  private def conn = LettuceRedisClientManager.getConnection(redisUrl)

  // --- helpers ---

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

  private def floatsToBytes(floats: Array[Float]): Array[Byte] = {
    val buf = ByteBuffer.allocate(floats.length * 4).order(ByteOrder.LITTLE_ENDIAN)
    floats.foreach(buf.putFloat)
    buf.array()
  }

  // --- index lifecycle ---

  private def ensureIndex(dims: Int)(using ec: ExecutionContext): Future[Unit] = {
    if (verifiedIndices.contains(indexName)) {
      Future.successful(())
    } else {
      val args = new CommandArgs[String, String](StringCodec.UTF8)
        .add(indexName)
        .add("ON").add("HASH")
        .add("PREFIX").add("1").add(embKeyPrefix)
        .add("SCHEMA")
        .add("doc_id").add("TAG")
        .add("partition").add("TAG")
        .add("text").add("TEXT")
        .add("embedding").add("VECTOR").add("FLAT")
        .add("6")
        .add("TYPE").add("FLOAT32")
        .add("DIM").add(dims.toString)
        .add("DISTANCE_METRIC").add("COSINE")

      toFuture(conn.async().dispatch(FT_CREATE, new StatusOutput[String, String](StringCodec.UTF8), args))
        .map { _ => verifiedIndices.put(indexName, dims); () }
        .recover {
          case e: Throwable if e.getMessage != null && e.getMessage.contains("Index already exists") =>
            verifiedIndices.put(indexName, dims); ()
        }
    }
  }

  // --- embedding store operations ---

  private def storeEmbedding(query: SemanticCacheQuery, vectorBytes: Array[Byte])(using ec: ExecutionContext): Future[Unit] = {
    val hashKey = s"$embKeyPrefix${query.key}"
    val args = new CommandArgs[String, String](StringCodec.UTF8)
      .addKey(hashKey)
      .add("doc_id").add(query.key)
      .add("partition").add(query.partition)
      .add("text").add(query.text)
      .add("embedding").add(vectorBytes)
    toFuture(conn.async().dispatch(HSET, new IntegerOutput[String, String](StringCodec.UTF8), args))
      .flatMap { _ =>
        // set TTL on the hash so it auto-expires from the index
        toFuture(conn.async().pexpire(hashKey, ttl.toMillis))
      }
      .map(_ => ())
  }

  // the closest question of the same partition
  private def searchSimilar(partition: String, vectorBytes: Array[Byte])(using ec: ExecutionContext): Future[Option[(String, Double)]] = {
    val query = s"(@partition:{$partition})=>[KNN 1 @embedding $$vec AS vector_score]"
    val args = new CommandArgs[String, String](StringCodec.UTF8)
      .add(indexName)
      .add(query)
      .add("PARAMS").add("2").add("vec").add(vectorBytes)
      .add("SORTBY").add("vector_score")
      .add("LIMIT").add("0").add("1")
      .add("RETURN").add("2").add("doc_id").add("vector_score")
      .add("DIALECT").add("2")

    toFuture(conn.async().dispatch(FT_SEARCH, new NestedMultiOutput[String, String](StringCodec.UTF8), args))
      .map { result =>
        val list = result.asScala.toList
        if (list.size < 3) {
          None
        } else {
          // [totalCount, key1, [field, value, ...]]
          val fields = list(2) match {
            case l: java.util.List[?] => l.asScala.map(_.toString).toList
            case _ => List.empty[String]
          }
          val fieldMap = fields.grouped(2).collect { case List(k, v) => k -> v }.toMap
          val distance = fieldMap.get("vector_score").flatMap(s => scala.util.Try(s.toDouble).toOption).getOrElse(Double.MaxValue)
          val score = 1.0 - (distance / 2.0) // COSINE distance → similarity
          val docId = fieldMap.getOrElse("doc_id", "")
          if (score >= minScore && docId.nonEmpty) Some((docId, score)) else None
        }
      }
      .recover { case _ => None }
  }

  // --- response cache operations ---

  private def redisGetResponse(key: String)(using ec: ExecutionContext): Future[Option[(ChatResponse, Long)]] = {
    toFuture(conn.async().get(s"sem-cache:call:$key"))
      .map {
        case null => None
        case value => scala.util.Try(SimpleCacheSerialization.deserializeResponse(value)).toOption
      }
      .recover { case _ => None }
  }

  private def redisPutResponse(key: String, resp: ChatResponse)(using ec: ExecutionContext): Unit = {
    val json = SimpleCacheSerialization.serializeResponse(resp, System.currentTimeMillis())
    toFuture(conn.async().set(s"sem-cache:call:$key", json, SetArgs.Builder.px(ttl.toMillis)))
  }

  private def redisGetChunks(key: String)(using ec: ExecutionContext): Future[Option[(Seq[ChatResponseChunk], Long)]] = {
    toFuture(conn.async().get(s"sem-cache:stream:$key"))
      .map {
        case null => None
        case value => scala.util.Try(SimpleCacheSerialization.deserializeChunks(value)).toOption
      }
      .recover { case _ => None }
  }

  private def redisPutChunks(key: String, chunks: Seq[ChatResponseChunk])(using ec: ExecutionContext): Unit = {
    val json = SimpleCacheSerialization.serializeChunks(chunks, System.currentTimeMillis())
    toFuture(conn.async().set(s"sem-cache:stream:$key", json, SetArgs.Builder.px(ttl.toMillis)))
  }

  // what `get` has for the closest question of the same partition, nothing when redis does not answer
  private def findSimilar[A](query: SemanticCacheQuery, vector: Array[Float])(get: String => Future[Option[A]])(using ec: ExecutionContext): Future[Option[A]] = {
    ensureIndex(vector.length)
      .flatMap(_ => searchSimilar(query.partition, floatsToBytes(vector)))
      .flatMap {
        case Some((id, _)) => get(id)
        case None => Future.successful(None)
      }
      .recover { case _ => None }
  }

  // --- cache miss handlers ---

  private def notInCache(kind: ChatCallKind, query: SemanticCacheQuery, vector: Array[Float], originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    chatClient.invoke(kind, originalPrompt, attrs, originalBody).flatMap {
      case Left(err) => err.leftf
      case Right(resp) =>
        ensureIndex(vector.length)
          .flatMap(_ => storeEmbedding(query, floatsToBytes(vector)))
          .map(_ => redisPutResponse(query.key, resp))
          .recover { case _ => () }
          .map { _ =>
            resp.copy(metadata = resp.metadata.copy(
              cache = Some(ChatResponseCache(ChatResponseCacheStatus.Miss, query.key, ttl, 0.millis))
            )).right
          }
    }
  }

  private def notInCacheStream(kind: ChatCallKind, query: SemanticCacheQuery, vector: Array[Float], originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    val r = chatClient.invokeStream(kind, originalPrompt, attrs, originalBody)
    r.map {
      case Left(err) => err.left
      case Right(resp) =>
        var chunks = Seq.empty[ChatResponseChunk]
        resp
          .alsoTo(Sink.foreach { chunk => chunks = chunks :+ chunk })
          .alsoTo(Sink.onComplete { _ =>
            ensureIndex(vector.length).flatMap(_ => storeEmbedding(query, floatsToBytes(vector))).foreach { _ =>
              redisPutChunks(query.key, chunks)
            }
          }).right
    }
  }

  // --- main logic ---

  override def invoke(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    // its one token answer is no answer to cache, and a cached answer would not count what is sent now
    if (TokenCounting.is(attrs)) return chatClient.invoke(kind, originalPrompt, attrs, originalBody)
    // what was answered for a model is only for the ones who may use it
    if (!ModelConstraints.takes(originalProvider, chatClient, originalBody, attrs)) return chatClient.invoke(kind, originalPrompt, attrs, originalBody)
    val query = SemanticCacheQuery.of(kind, originalPrompt, ModelConstraints.requestedModel(chatClient, originalBody), originalBody)
    val key = query.key
    // 1. exact key lookup
    redisGetResponse(key).flatMap {
      case Some((response, at)) =>
        response.copy(metadata = response.metadata.copy(
          usage = ChatResponseMetadataUsage.empty,
          cache = Some(ChatResponseCache(ChatResponseCacheStatus.Hit, key, ttl, (System.currentTimeMillis() - at).millis))
        )).rightf
      case None =>
        // 2. semantic similarity search
        ChatClientWithSemanticCache.embedText(query.text, embeddingRef, embeddingModel, attrs).flatMap { vector =>
          findSimilar(query, vector)(redisGetResponse).flatMap {
            case Some((cachedResp, at)) =>
              cachedResp.copy(metadata = cachedResp.metadata.copy(
                usage = ChatResponseMetadataUsage.empty,
                cache = Some(ChatResponseCache(ChatResponseCacheStatus.Hit, key, ttl, (System.currentTimeMillis() - at).millis))
              )).rightf
            case None => notInCache(kind, query, vector, originalPrompt, attrs, originalBody)
          }
        }
    }
  }

  override def invokeStream(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    if (!ModelConstraints.takes(originalProvider, chatClient, originalBody, attrs)) return chatClient.invokeStream(kind, originalPrompt, attrs, originalBody)
    val query = SemanticCacheQuery.of(kind, originalPrompt, ModelConstraints.requestedModel(chatClient, originalBody), originalBody)
    val key = query.key
    // 1. exact key lookup
    redisGetChunks(key).flatMap {
      case Some((chunks, _)) => Source(chunks.toList).rightf
      case None =>
        // 2. semantic similarity search
        ChatClientWithSemanticCache.embedText(query.text, embeddingRef, embeddingModel, attrs).flatMap { vector =>
          findSimilar(query, vector)(redisGetChunks).flatMap {
            case Some((cachedChunks, _)) => Source(cachedChunks.toList).rightf
            case None => notInCacheStream(kind, query, vector, originalPrompt, attrs, originalBody)
          }
        }
    }
  }
}
