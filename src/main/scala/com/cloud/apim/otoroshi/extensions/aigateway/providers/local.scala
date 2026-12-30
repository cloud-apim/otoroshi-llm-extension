package com.cloud.apim.otoroshi.extensions.aigateway.providers

import org.apache.pekko.stream.connectors.s3.scaladsl.S3
import org.apache.pekko.stream.connectors.s3.*
import org.apache.pekko.stream.scaladsl.{Keep, Sink}
import org.apache.pekko.stream.{Attributes, Materializer}
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.*
import com.github.benmanes.caffeine.cache.Scheduler
import com.github.blemale.scaffeine.{Cache, Scaffeine}
import dev.langchain4j.data.segment.TextSegment
import otoroshi.env.Env
import otoroshi.storage.drivers.inmemory.S3Configuration
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.regions.providers.AwsRegionProvider

import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.{DurationInt, DurationLong, FiniteDuration}
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*

class AllMiniLmL6V2EmbeddingModelClient(val options: JsObject, id: String) extends EmbeddingModelClient {

  lazy val embeddingModel = new dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel()

  override def embed(opts: EmbeddingClientInputOptions, rawBody: JsObject, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, EmbeddingResponse]] = {
    val r = embeddingModel.embedAll(opts.input.map(s => TextSegment.from(s)).asJava)
    try {
      Right(EmbeddingResponse(
        model = "all-minilm-l6-v2",
        embeddings = r.content().asScala.toSeq.map(e => Embedding(e.vector())),
        metadata = EmbeddingResponseMetadata(-1L),
      )).vfuture
    } catch {
      case e: Throwable => Left(Json.obj("message" -> e.getMessage)).vfuture
    }
  }
}

object LocalEmbeddingStoreClient {
  lazy val logger = Logger("LocalEmbeddingStoreClient")
  lazy val stores = new TrieMap[String, dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore[TextSegment]]()
}

class LocalEmbeddingStoreClient(val config: JsObject, _storeId: String) extends EmbeddingStoreClient {

  private lazy val connection: JsObject = config.select("connection").asOpt[JsObject].getOrElse(Json.obj())
  private lazy val _sessionId: Option[String] = connection.select("session_id").asOptString

  private def getStore()(using ec: ExecutionContext, env: Env): Future[dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore[TextSegment]] = {
    val id = _sessionId match {
      case Some(sessionId) => s"${_storeId}:${sessionId}"
      case None => _storeId
    }
    LocalEmbeddingStoreClient.stores.get(id) match {
      case Some(store) => store.vfuture
      case None => {
        val headers = connection.asOpt[Map[String, String]].getOrElse(Map.empty)
        connection.select("init_content").asOptString match {
          case None => {
            val s = new dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore[TextSegment]()
            LocalEmbeddingStoreClient.stores.put(id, s)
            s.vfuture
          }
          case Some(path) => getInitialStoreContent(path, headers).map { c =>
            val s = dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore.fromJson(c)
            LocalEmbeddingStoreClient.stores.put(id, s)
            s
          }
        }
      }
    }
  }

  override def add(options: EmbeddingAddOptions, raw: JsObject)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Unit]] = {
    getStore().map { store =>
      val lcEmbedding = new dev.langchain4j.data.embedding.Embedding(options.embedding.vector)
      store.add(options.id, lcEmbedding, TextSegment.from(options.input))
      ().right
    }
  }

  override def remove(options: EmbeddingRemoveOptions, raw: JsObject)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Unit]] = {
    getStore().map { store =>
      store.remove(options.id)
      ().right
    }
  }

  override def search(options: EmbeddingSearchOptions, raw: JsObject)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, EmbeddingSearchResponse]] = {
    getStore().flatMap { store =>
      try {
        val lcEmbedding = new dev.langchain4j.data.embedding.Embedding(options.embedding.vector)
        val relevant = store.search(
          dev.langchain4j.store.embedding.EmbeddingSearchRequest
            .builder()
            .queryEmbedding(lcEmbedding)
            .maxResults(options.maxResults)
            .minScore(options.minScore)
            .build()
        )
        val matches = relevant.matches().asScala
        Right(EmbeddingSearchResponse(
          matches.toSeq.map(m => EmbeddingSearchMatch(
            score = m.score(),
            id = m.embeddingId(),
            embedding = Embedding(m.embedding().vector()),
            embedded = m.embedded().text()
          ))
        )).vfuture
      } catch {
        case e: Throwable => Left(Json.obj("error" -> e.getMessage)).vfuture
      }
    }
  }

  private def s3ClientSettingsAttrs(conf: S3Configuration): Attributes = {
    val awsCredentials = StaticCredentialsProvider.create(
      AwsBasicCredentials.create(conf.access, conf.secret)
    )
    val settings       = S3Settings(
      bufferType = MemoryBufferType,
      credentialsProvider = awsCredentials,
      s3RegionProvider = new AwsRegionProvider {
        override def getRegion: Region = Region.of(conf.region)
      },
      listBucketApiVersion = ApiVersion.ListBucketVersion2
    ).withEndpointUrl(conf.endpoint)
    S3Attributes.settings(settings)
  }

  private def fileContent(key: String, config: S3Configuration)(using
                                                                ec: ExecutionContext,
                                                                mat: Materializer
  ): Future[Option[(ObjectMetadata, ByteString)]] = {
    // S3.download is deprecated in pekko-connectors: getObject streams the bytes and
    // materializes the metadata, and signals a missing object with a NoSuchKey S3Exception
    // instead of an empty Option
    val (metadataF, contentF) = S3
      .getObject(config.bucket, key)
      .withAttributes(s3ClientSettingsAttrs(config))
      .toMat(Sink.fold(ByteString.empty)(_ ++ _))(Keep.both)
      .run()
    metadataF
      .zip(contentF)
      .map(_.some)
      .recover { case e: S3Exception if e.code == "NoSuchKey" => None }
  }

  private def getDefaultCode()(using env: Env, ec: ExecutionContext): Future[String] = {
    """{"entries":[]}""".vfuture
  }

  private def getInitialStoreContent(path: String, headers: Map[String, String])(using env: Env, ec: ExecutionContext): Future[String] = {
    import LocalEmbeddingStoreClient.logger
    if (path.startsWith("https://") || path.startsWith("http://")) {
      env.Ws.url(path)
        .withFollowRedirects(true)
        .withRequestTimeout(30.seconds)
        .withHttpHeaders(headers.toSeq*)
        .get()
        .flatMap { response =>
          if (response.status == 200) {
            (response.body: String).vfuture
          } else {
            getDefaultCode()
          }
        }
    } else if (path.startsWith("file://")) {
      val file = new File(path.replace("file://", ""), "")
      if (file.exists()) {
        val code = Files.readString(file.toPath)
        code.vfuture
      } else {
        getDefaultCode()
      }
    } else if (path.startsWith("s3://")) {
      logger.info(s"fetching from S3: ${path}")
      val config = S3Configuration.format.reads(JsObject(headers.view.mapValues(_.json).toMap)).get
      fileContent(path.replaceFirst("s3://", ""), config)(using env.otoroshiExecutionContext, env.otoroshiMaterializer).flatMap {
        case None => {
          logger.info(s"unable to fetch from S3: ${path}")
          getDefaultCode()
        }
        case Some((_, codeRaw)) => {
          val code = codeRaw.utf8String
          code.vfuture
        }
      }.recoverWith {
        case t: Throwable => {
          logger.error(s"error when fetch from S3: ${path}", t)
          getDefaultCode()
        }
      }
    } else {
      getDefaultCode()
    }
  }
}

// How much a local memory keeps: a number of sessions, the characters of all of them, and for how long after the last
// time a session was used
case class LocalPersistentMemoryLimits(maxSessions: Long, maxTotalSize: Long, sessionTtl: FiniteDuration)

object LocalPersistentMemoryLimits {
  def from(config: JsObject): LocalPersistentMemoryLimits = {
    val options = config.select("options")
    LocalPersistentMemoryLimits(
      maxSessions = options.select("max_sessions").asOpt[Long].filter(_ > 0).getOrElse(10000L),
      maxTotalSize = options.select("max_total_size").asOpt[Long].filter(_ > 0).getOrElse(100000000L),
      sessionTtl = options.select("session_ttl").asOpt[Long].filter(_ > 0).map(_.millis).getOrElse(24.hours),
    )
  }
}

object LocalPersistentMemoryClient {

  private type Sessions = Cache[String, Seq[PersistedChatMessage]]

  // what a message takes besides its characters
  private val messageOverhead = 500L

  private val memories = new ConcurrentHashMap[String, (LocalPersistentMemoryLimits, Sessions)]()

  private def create(limits: LocalPersistentMemoryLimits): Sessions = {
    // a session never weighs less than its share of the whole: there are never more than `maxSessions` of them
    val share = math.max(1L, limits.maxTotalSize / limits.maxSessions)
    Scaffeine()
      .expireAfterAccess(limits.sessionTtl)
      .scheduler(Scheduler.systemScheduler())
      .maximumWeight(limits.maxTotalSize)
      .weigher[String, Seq[PersistedChatMessage]]((_, messages) => messages.map(_.size + messageOverhead).sum.max(share).min(Int.MaxValue.toLong).toInt)
      .build[String, Seq[PersistedChatMessage]]()
  }

  // the sessions of a memory, which follow it when its limits change
  def sessions(id: String, limits: LocalPersistentMemoryLimits): Cache[String, Seq[PersistedChatMessage]] = {
    memories.compute(id, (_, current) => current match {
      case null => (limits, create(limits))
      case (`limits`, _) => current
      case (_, sessions) =>
        val updated = create(limits)
        updated.putAll(sessions.asMap().toMap)
        (limits, updated)
    })._2
  }
}

class LocalPersistentMemoryClient(val config: JsObject, id: String) extends PersistentMemoryClient {

  private lazy val limits = LocalPersistentMemoryLimits.from(config)

  private def sessions = LocalPersistentMemoryClient.sessions(id, limits)

  override def updateMessages(sessionId: String, messages: Seq[PersistedChatMessage])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Unit]] = {
    sessions.put(sessionId, messages)
    ().rightf
  }

  override def getMessages(sessionId: String)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Seq[PersistedChatMessage]]] = {
    sessions.getIfPresent(sessionId).getOrElse(Seq.empty[PersistedChatMessage]).rightf
  }

  override def clearMemory(sessionId: String)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Unit]] = {
    sessions.invalidate(sessionId).rightf
  }
}


