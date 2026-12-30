package com.cloud.apim.otoroshi.extensions.aigateway.providers

import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{CircuitBreakerSettings, FirstTokenTimeout, ModelConstraints, ProviderCircuitBreaker}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, AudioModel, DecisionModel, EmbeddingModel, ImageModel, ModerationModel, OcrModel, VideoModel}
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatCallKind, ChatClient, ChatPrompt, ChatResponse, ChatResponseChunk, KindBasedChatClient}
import org.apache.pekko.stream.scaladsl.Source
import otoroshi.env.Env
import otoroshi.events.{AlertEvent, Alerts}
import otoroshi.utils.TypedMap
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import play.api.libs.typedmap.TypedKey

import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

/**
 * A model entity of any type (a text provider, an embedding model, a decision model...) as its targets, the states
 * the monitoring tools push and their admin api see it: an id, a kind, a connection. Each type of model only wraps
 * its own calls in a `TargetsPool`.
 */
trait ModelEntity {
  def id: String
  def name: String
  // the kind of server the entity calls (`openai`, `ollama`, `system-one`...)
  def provider: String
  def json: JsValue
  def connection: JsObject
  def pushedState: Option[PushedStateSettings]
  def modelEntityType: ModelEntityType
  // what the circuit of each of its targets follows
  def targetsCircuitBreaker: CircuitBreakerSettings
  // whether its quota is known to be used up, for a model or its own one (see `QuotaMemory`)
  def quotaExhausted(model: Option[String], now: Long): Boolean = false
}

/** A type of model entity: what its entities are called, which of their kinds take targets, where they are. */
trait ModelEntityType {
  // how messages and errors name an entity of this type
  def label: String
  // the segment of the admin api routes of its states (`providers/:id/states`)
  def path: String
  def supportsTargets(kind: String): Boolean
  // every kind of its entities: the forms leave the targets out of those that do not take them
  def kinds: Set[String]
  def kindsWithoutTargets: Set[String] = kinds.filterNot(supportsTargets)
  def all(ext: AiExtension): Seq[ModelEntity]
  def find(ext: AiExtension, id: String): Option[ModelEntity]
}

object ModelEntityTypes {

  object Text extends ModelEntityType {
    val label: String = "provider"
    val path: String = "providers"
    def supportsTargets(kind: String): Boolean = ProviderTargets.supports(kind)
    def kinds: Set[String] = AiProvider.chatClientBuilders.keySet
    def all(ext: AiExtension): Seq[ModelEntity] = ext.states.allProviders()
    def find(ext: AiExtension, id: String): Option[ModelEntity] = ext.states.provider(id)
  }

  object Embedding extends ModelEntityType {
    val label: String = "embedding model"
    val path: String = "embedding-models"
    // a resource and a deployment (azure), a base domain (ovh), a model run in process
    private val unsupportedKinds: Set[String] = Set("azure-openai", "ovh-ai-endpoints", "all-minilm-l6-v2")
    def supportsTargets(kind: String): Boolean = {
      val k = kind.toLowerCase
      EmbeddingModel.clientBuilders.contains(k) && !unsupportedKinds.contains(k)
    }
    def kinds: Set[String] = EmbeddingModel.clientBuilders.keySet
    def all(ext: AiExtension): Seq[ModelEntity] = ext.states.allEmbeddingModels()
    def find(ext: AiExtension, id: String): Option[ModelEntity] = ext.states.embeddingModel(id)
  }

  object Decision extends ModelEntityType {
    val label: String = "decision model"
    val path: String = "decision-models"
    // an account (cloudflare), a text provider answering the questions
    private val unsupportedKinds: Set[String] = Set(SystemOneProviders.Cloudflare, SystemOneProviders.LlmEmulation)
    def supportsTargets(kind: String): Boolean = {
      val k = kind.toLowerCase
      DecisionModel.clientBuilders.contains(k) && !unsupportedKinds.contains(k)
    }
    def kinds: Set[String] = DecisionModel.clientBuilders.keySet
    def all(ext: AiExtension): Seq[ModelEntity] = ext.states.allDecisionModels()
    def find(ext: AiExtension, id: String): Option[ModelEntity] = ext.states.decisionModel(id)
  }

  /** a type whose kinds all build their client on a base url, but those of `unsupportedKinds` */
  final class OnBaseUrl(
    val label: String,
    val path: String,
    allKinds: => Set[String],
    unsupportedKinds: Set[String],
    entities: AiExtension => Seq[ModelEntity],
    entity: (AiExtension, String) => Option[ModelEntity],
  ) extends ModelEntityType {
    def kinds: Set[String] = allKinds
    def supportsTargets(kind: String): Boolean = {
      val k = kind.toLowerCase
      allKinds.contains(k) && !unsupportedKinds.contains(k)
    }
    def all(ext: AiExtension): Seq[ModelEntity] = entities(ext)
    def find(ext: AiExtension, id: String): Option[ModelEntity] = entity(ext, id)
  }

  val Moderation = new OnBaseUrl("moderation model", "moderation-models", ModerationModel.clientBuilders.keySet, Set.empty,
    _.states.allModerationModels(), (ext, id) => ext.states.moderationModel(id))

  // a resource and a deployment (azure), a base domain (ovh)
  val Image = new OnBaseUrl("image model", "image-models", ImageModel.clientBuilders.keySet, Set("azure-openai", "ovh-ai-endpoints"),
    _.states.allImageModels(), (ext, id) => ext.states.imageModel(id))

  // a resource and a deployment (azure), a base domain (ovh)
  val Audio = new OnBaseUrl("audio model", "audio-models", AudioModel.clientBuilders.keySet, Set("azure-openai", "ovh-ai-endpoints"),
    _.states.allAudioModel(), (ext, id) => ext.states.audioModel(id))

  val Video = new OnBaseUrl("video model", "video-models", VideoModel.clientBuilders.keySet, Set.empty,
    _.states.allVideoModels(), (ext, id) => ext.states.videoModel(id))

  val Ocr = new OnBaseUrl("ocr model", "ocr-models", OcrModel.clientBuilders.keySet, Set.empty,
    _.states.allOcrModels(), (ext, id) => ext.states.ocrModel(id))

  val all: Seq[ModelEntityType] = Seq(Text, Embedding, Decision, Moderation, Image, Audio, Video, Ocr)

  def allEntities(ext: AiExtension): Seq[ModelEntity] = all.flatMap(_.all(ext))

  def find(ext: AiExtension, id: String): Option[ModelEntity] = all.iterator.flatMap(_.find(ext, id)).nextOption()

  // what the admin forms get: the kinds of each type that take no targets, by the segment of its routes
  def kindsWithoutTargetsJson: JsObject = JsObject(all.map(t => t.path -> JsArray(t.kindsWithoutTargets.toSeq.sorted.map(JsString.apply))))
}

/** A copy of the server of a model entity: same kind, same token, same options, another url. */
final case class ProviderTarget(id: String, baseUrl: String, weight: Int) {
  lazy val endpoint: String = ProviderQuotas.endpointOf(baseUrl)
  def json: JsObject = Json.obj("id" -> id, "base_url" -> baseUrl, "weight" -> weight)
}

final case class ProviderTargetsOptions(strategy: String, maxAttempts: Int, whenNoneAvailable: String) {
  def trySaturated: Boolean = whenNoneAvailable == ProviderTargetsOptions.TrySaturated
}

object ProviderTargetsOptions {

  val RoundRobin = "round_robin"
  val Random = "random"
  val LeastLoaded = "least_loaded"
  val Reject = "reject"
  val TrySaturated = "try_saturated"

  val strategies: Set[String] = Set(RoundRobin, Random, LeastLoaded)
  val whenNoneAvailable: Set[String] = Set(Reject, TrySaturated)

  val default: ProviderTargetsOptions = ProviderTargetsOptions(RoundRobin, 2, Reject)

  // `connection.targets_options`, read on a provider without targets too: `when_none_available` also says whether a
  // saturated provider is still worth a call (fallback, load balancer)
  def from(connection: JsObject): ProviderTargetsOptions = connection.select("targets_options").asOpt[JsObject] match {
    case None => default
    case Some(o) => ProviderTargetsOptions(
      strategy = o.select("strategy").asOpt[String].map(_.trim.toLowerCase).filter(strategies.contains).getOrElse(RoundRobin),
      maxAttempts = o.select("max_attempts").asOpt[Int].getOrElse(2).max(1),
      whenNoneAvailable = o.select("when_none_available").asOpt[String].map(_.trim.toLowerCase).filter(whenNoneAvailable.contains).getOrElse(Reject),
    )
  }
}

object ProviderTargets {

  // the kinds that do not build their client on `base_url`: a resource and a deployment (azure), an account
  // (cloudflare), a local model (jlama), a base domain (ovh), other providers (load balancer, router)
  private val unsupportedKinds: Set[String] = Set("azure-openai", "cloudflare", "jlama", "ovh-ai-endpoints") ++ AiProvider.routingProviders

  // the text kinds that take targets
  def supports(kind: String): Boolean = {
    val k = kind.toLowerCase
    AiProvider.chatClientBuilders.contains(k) && !unsupportedKinds.contains(k)
  }

  // read once per version of the entity: the state keeps the same connection object until the entity changes
  private val cache = new UnboundedTrieMap[String, (JsObject, String, Seq[ProviderTarget])]()

  def has(model: ModelEntity): Boolean = of(model).nonEmpty

  def of(model: ModelEntity): Seq[ProviderTarget] = cache.get(model.id) match {
    case Some((connection, kind, targets)) if (connection eq model.connection) && kind == model.provider => targets
    case _ =>
      val targets = read(model.modelEntityType, model.provider, model.connection)
      cache.put(model.id, (model.connection, model.provider, targets))
      targets
  }

  def read(kind: String, connection: JsObject): Seq[ProviderTarget] = read(ModelEntityTypes.Text, kind, connection)

  // the connection the client of a target is built on: the one of its entity, on the url of the target
  def connectionOf(connection: JsObject, target: ProviderTarget): JsObject = {
    connection - "targets" - "targets_options" ++ Json.obj("base_url" -> target.baseUrl)
  }

  /**
   * The targets of a connection: its `targets` list, or else the urls of a `base_url` holding commas, each one a
   * target of weight 1 named by its url. A `base_url` without a comma is one url, as it always was.
   */
  def read(modelType: ModelEntityType, kind: String, connection: JsObject): Seq[ProviderTarget] = {
    if (!modelType.supportsTargets(kind)) Seq.empty
    else connection.select("targets").asOpt[JsArray].map(_.value.toSeq).filter(_.nonEmpty) match {
      case Some(items) => items.flatMap(parse).distinctBy(_.id)
      case None => connection.select("base_url").asOpt[String].filter(_.contains(",")) match {
        case None => Seq.empty
        case Some(raw) => raw.split(",").toSeq.map(_.trim).filter(_.nonEmpty).distinct.map(url => ProviderTarget(url, url, 1))
      }
    }
  }

  private def parse(item: JsValue): Option[ProviderTarget] = for {
    id <- item.select("id").asOpt[String].map(_.trim).filter(_.nonEmpty)
    url <- item.select("base_url").asOpt[String].map(_.trim).filter(_.nonEmpty)
  } yield ProviderTarget(id, url, item.select("weight").asOpt[Int].getOrElse(1).max(0))

  private def absoluteHttpUrl(url: String): Boolean = Try(new java.net.URI(url)).toOption.exists { uri =>
    uri.isAbsolute && Option(uri.getScheme).exists(s => s == "http" || s == "https") && Option(uri.getHost).exists(_.nonEmpty)
  }

  /** the write validator of a model entity: its targets, and the `pushed_state` of the json written */
  def validateWrite(model: ModelEntity, body: JsValue): Either[String, Unit] = for {
    _ <- validate(model)
    _ <- PushedStateSettings.validateJson(body)
  } yield ()

  /** what is refused when a model entity is written: everything the call path would otherwise read leniently */
  def validate(model: ModelEntity): Either[String, Unit] = {
    val connection = model.connection
    val targets: Either[String, Unit] = connection.select("targets").asOpt[JsValue] match {
      case None | Some(JsNull) => Right(())
      case Some(JsArray(items)) if items.isEmpty => Right(())
      case Some(JsArray(_)) if !model.modelEntityType.supportsTargets(model.provider) =>
        Left(s"the provider kind '${model.provider}' does not build its client on a base url, it cannot have targets")
      case Some(JsArray(items)) =>
        val errors = items.toSeq.zipWithIndex.flatMap { case (item, idx) =>
          val id = item.select("id").asOpt[String].map(_.trim).getOrElse("")
          val url = item.select("base_url").asOpt[String].map(_.trim).getOrElse("")
          val weight = item.select("weight").asOpt[JsValue]
          Seq(
            if (id.isEmpty || id.length > 512) Some(s"connection.targets[$idx].id must be a string of 1 to 512 characters") else None,
            if (!absoluteHttpUrl(url)) Some(s"connection.targets[$idx].base_url must be an absolute http or https url") else None,
            weight match {
              case None | Some(JsNull) => None
              case Some(JsNumber(n)) if n.isValidInt && n >= 0 => None
              case _ => Some(s"connection.targets[$idx].weight must be an integer greater or equal to 0")
            },
          ).flatten
        }
        val ids = items.toSeq.flatMap(_.select("id").asOpt[String].map(_.trim))
        val duplicates = ids.diff(ids.distinct).distinct
        (errors ++ duplicates.map(d => s"the target id '$d' is used twice")).headOption.toLeft(())
      case Some(_) => Left("connection.targets must be an array")
    }
    val options: Either[String, Unit] = connection.select("targets_options").asOpt[JsValue] match {
      case None | Some(JsNull) => Right(())
      case Some(o: JsObject) =>
        Seq(
          o.select("strategy").asOpt[String].filterNot(s => ProviderTargetsOptions.strategies.contains(s.trim.toLowerCase))
            .map(s => s"unknown targets strategy '$s'"),
          o.select("when_none_available").asOpt[String].filterNot(s => ProviderTargetsOptions.whenNoneAvailable.contains(s.trim.toLowerCase))
            .map(s => s"unknown when_none_available '$s'"),
          o.select("max_attempts").asOpt[JsValue].collect {
            case JsNumber(n) if !(n.isValidInt && n >= 1) => "connection.targets_options.max_attempts must be an integer greater or equal to 1"
          },
        ).flatten.headOption.toLeft(())
      case Some(_) => Left("connection.targets_options must be an object")
    }
    for {
      _ <- targets
      _ <- options
    } yield ()
  }
}

/** The target that served a call (or the last one tried), and how many were tried: what the audit reports. */
object ProviderTargetAttempts {

  private val Key = TypedKey[java.util.Map[String, JsObject]]("cloud-apim.ai-gateway.ProviderTarget")

  def record(attrs: TypedMap, providerId: String, target: ProviderTarget, attempts: Int): Unit = {
    attrs.putIfAbsent(Key -> new java.util.concurrent.ConcurrentHashMap[String, JsObject]())
    attrs.get(Key).foreach(_.put(providerId, Json.obj("id" -> target.id, "base_url" -> target.baseUrl, "attempts" -> attempts)))
  }

  // kept by provider: the fallback of a provider, served with the same attributes, has targets of its own, or none
  def of(attrs: TypedMap, providerId: String): Option[JsObject] = attrs.get(Key).flatMap(m => Option(m.get(providerId)))

  def clear(attrs: TypedMap, providerId: String): Unit = attrs.get(Key).foreach(_.remove(providerId))

  // what the audit event of a model of another type than text gets: nothing when it has no targets
  def auditOf(attrs: TypedMap, modelId: String): JsObject = of(attrs, modelId).map(t => Json.obj("provider_target" -> t)).getOrElse(Json.obj())
}

/** Which target serves a call: every read here is in memory, nothing goes to the datastore on the path of a call. */
object TargetSelection {

  private val counters = new UnboundedTrieMap[String, AtomicLong]()
  private val inFlight = new UnboundedTrieMap[String, AtomicInteger]()

  def breakerKey(providerId: String, targetId: String): String = s"${providerId}#${targetId}"

  def inFlightOf(model: ModelEntity, target: ProviderTarget): Int = inFlight.get(breakerKey(model.id, target.id)).map(_.get()).getOrElse(0)

  def started(model: ModelEntity, target: ProviderTarget): Unit = {
    val key = breakerKey(model.id, target.id)
    inFlight.getOrElseUpdate(key, new AtomicInteger(0)).incrementAndGet()
  }

  def ended(model: ModelEntity, target: ProviderTarget): Unit = {
    inFlight.get(breakerKey(model.id, target.id)).foreach(c => if (c.decrementAndGet() < 0) c.set(0))
  }

  // a quota episode on the endpoint of a target keeps it out while the provider said not to come back. Without a
  // date, the circuit of the target, opened on the refusal, keeps it out for a bounded time
  def quotaOf(model: ModelEntity, target: ProviderTarget): Option[QuotaEpisode] = {
    ProviderQuotas.episodeForProvider(model.id, target.endpoint)
  }

  private def quotaHolds(model: ModelEntity, target: ProviderTarget, now: Long): Boolean = {
    quotaOf(model, target).exists(_.retryAt.exists(_ > now))
  }

  /** usable for a call: in rotation, `available` (or `saturated` when allowed), circuit closed, no quota refusal */
  def usable(model: ModelEntity, target: ProviderTarget, now: Long, allowSaturated: Boolean = false): Boolean = {
    def accepted(status: TargetStatus): Boolean = status == TargetStatus.Available || (allowSaturated && status == TargetStatus.Saturated)
    target.weight > 0 &&
      accepted(ProviderStates.statusOf(model, Some(target.id), now)) &&
      accepted(ProviderStates.statusOf(model, None, now)) &&
      !ProviderCircuitBreaker.isOpen(breakerKey(model.id, target.id), now) &&
      !quotaHolds(model, target, now)
  }

  def anyUsable(model: ModelEntity, now: Long): Boolean = {
    val targets = ProviderTargets.of(model)
    val trySaturated = ProviderTargetsOptions.from(model.connection).trySaturated
    targets.exists(t => usable(model, t, now)) || (trySaturated && targets.exists(t => usable(model, t, now, allowSaturated = true)))
  }

  def loadOf(model: ModelEntity, target: ProviderTarget, now: Long): Double = {
    ProviderStates.get(model.id, Some(target.id), now).flatMap(_.load)
      .getOrElse(inFlightOf(model, target).toDouble / target.weight.max(1).toDouble)
  }

  // weighted: a target of weight 2 is picked twice as often as one of weight 1
  def pick(model: ModelEntity, candidates: Seq[ProviderTarget], strategy: String, now: Long): Option[ProviderTarget] = {
    val total = candidates.map(_.weight.toLong).sum
    if (candidates.isEmpty || total <= 0L) None
    else strategy match {
      case ProviderTargetsOptions.LeastLoaded =>
        val loads = candidates.map(t => (t, loadOf(model, t, now)))
        val min = loads.map(_._2).min
        val lightest = loads.collect { case (t, l) if l <= min => t }
        weighted(lightest, counters.getOrElseUpdate(model.id, new AtomicLong(0L)).getAndIncrement())
      case ProviderTargetsOptions.Random => weighted(candidates, scala.util.Random.nextLong(total))
      case _ => weighted(candidates, counters.getOrElseUpdate(model.id, new AtomicLong(0L)).getAndIncrement())
    }
  }

  private def weighted(candidates: Seq[ProviderTarget], n: Long): Option[ProviderTarget] = {
    val total = candidates.map(_.weight.toLong).sum
    if (total <= 0L) candidates.headOption
    else {
      val position = Math.floorMod(n, total)
      var acc = 0L
      candidates.find { t =>
        acc = acc + t.weight
        position < acc
      }
    }
  }

  def reset(): Unit = {
    counters.clear()
    inFlight.clear()
  }
}

/**
 * One alert when no target of a model entity can take a call any more, one when a call is served again. Per node,
 * like the quota episodes.
 */
object ProviderTargetsAlerts {

  val noTargetAlert = "LLMProviderNoTargetAvailable"
  val recoveredAlert = "LLMProviderTargetsRecovered"

  private val since = new UnboundedTrieMap[String, Long]()

  private def alertsEnabled(using env: Env): Boolean = env.adminExtensions.extension[AiExtension].forall(_.quotaAlertsEnabled)

  private def payload(model: ModelEntity)(using env: Env): JsObject = Json.obj(
    "provider_id" -> model.id,
    "provider_name" -> model.name,
    "provider_kind" -> model.provider,
    "targets" -> JsArray(ProviderTargets.of(model).map(_.json)),
  )

  def noneAvailable(model: ModelEntity)(using env: Env): Unit = {
    if (since.putIfAbsent(model.id, System.currentTimeMillis()).isEmpty) {
      AiExtension.logger.warn(s"no target of ${model.modelEntityType.label} '${model.name}' is available")
      if (alertsEnabled) Alerts.send(AlertEvent.generic(noTargetAlert, model.provider, model.id)(payload(model)))
    }
  }

  def served(model: ModelEntity)(using env: Env): Unit = {
    if (since.nonEmpty) since.remove(model.id).foreach { start =>
      val duration = System.currentTimeMillis() - start
      AiExtension.logger.info(s"a target of ${model.modelEntityType.label} '${model.name}' serves again after ${duration}ms")
      if (alertsEnabled) Alerts.send(AlertEvent.generic(recoveredAlert, model.provider, model.id)(payload(model) ++ Json.obj("duration_ms" -> duration)))
    }
  }

  def reset(): Unit = since.clear()
}

/** How a type of model reads the errors of its calls: which ones another target may not have, and what says none is left. */
trait TargetFailures {
  // whether another target may answer where this one failed
  def moveOn(err: JsValue): Boolean
  def noTargetAvailable(model: ModelEntity): JsValue
}

object TargetFailures {

  def noTargetAvailable(model: ModelEntity): JsObject = Json.obj(
    "error" -> Json.obj(
      "type" -> "no_target_available",
      "code" -> "no_target_available",
      "message" -> s"no target of ${model.modelEntityType.label} '${model.name}' is available",
    ),
    "status" -> 503,
  )

  def isNoTargetAvailable(err: JsValue): Boolean = err.select("error").select("code").asOpt[String].contains("no_target_available")

  // the rule of the fallback of a text provider: any error but a model the entity refuses
  val anyError: TargetFailures = new TargetFailures {
    def moveOn(err: JsValue): Boolean = !ModelConstraints.isDenied(err)
    def noTargetAvailable(model: ModelEntity): JsValue = TargetFailures.noTargetAvailable(model)
  }
}

/**
 * The targets of a model entity and a client for each. It picks a target for each call among those it can use, calls
 * the client built for it, and tries another one when it fails, up to `max_attempts` targets. Each type of model
 * wraps its own calls in it, and every decorator of the entity wraps that client: they see one entity.
 */
class TargetsPool[C](
  val model: ModelEntity,
  val targets: Seq[ProviderTarget],
  options: ProviderTargetsOptions,
  failures: TargetFailures,
  build: ProviderTarget => Option[C],
) {

  private val clients = new scala.collection.concurrent.TrieMap[String, Option[C]]()

  def clientOf(target: ProviderTarget): Option[C] = clients.getOrElseUpdate(target.id, build(target))

  // one client per target, for the probe of the health check
  def targetClients: Seq[(ProviderTarget, C)] = targets.flatMap(t => clientOf(t).map(c => (t, c)))

  // what does not call the server is the same for every target
  def first: Option[C] = targets.headOption.flatMap(clientOf)

  // for what calls the server without being a call of the model (a models list): a target that can take a call
  def usableClient(now: Long): Option[C] = targets.find(t => TargetSelection.usable(model, t, now)).orElse(targets.headOption).flatMap(clientOf)

  def choose(tried: Set[String], now: Long): Option[ProviderTarget] = {
    val remaining = targets.filterNot(t => tried.contains(t.id))
    val available = remaining.filter(t => TargetSelection.usable(model, t, now))
    if (available.nonEmpty) TargetSelection.pick(model, available, options.strategy, now)
    else if (options.trySaturated) TargetSelection.pick(model, remaining.filter(t => TargetSelection.usable(model, t, now, allowSaturated = true)), options.strategy, now)
    else None
  }

  private def recordFailure(target: ProviderTarget, settings: CircuitBreakerSettings)(using env: Env): Unit = {
    val now = System.currentTimeMillis()
    val key = TargetSelection.breakerKey(model.id, target.id)
    TargetSelection.quotaOf(model, target).filter(_ => settings.openOnQuota) match {
      case Some(episode) => ProviderCircuitBreaker.openUntil(key, ProviderCircuitBreaker.quotaBackoffUntil(episode, settings, now))
      case None => if (settings.enabled) ProviderCircuitBreaker.recordFailure(key, now, settings)
    }
  }

  /** a call that is over once its future is: its target takes one call less as soon as it is */
  def call[T](attrs: TypedMap)(op: C => Future[Either[JsValue, T]])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, T]] = {
    attempt[T](attrs)((target, client) => op(client).andThen { case _ => TargetSelection.ended(model, target) })
  }

  // The same rule as the fallback of the type: an error it would hand over, and any exception, lead to the next
  // target. `op` calls `TargetSelection.ended` once the call is over: a stream is only taken over before anything
  // was sent to the caller, when its future failed
  def attempt[T](attrs: TypedMap)(op: (ProviderTarget, C) => Future[Either[JsValue, T]])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, T]] = {
    val settings = model.targetsCircuitBreaker
    ProviderTargetAttempts.clear(attrs, model.id)

    def loop(tried: Set[String], attempts: Int, last: Option[Either[Throwable, JsValue]]): Future[Either[JsValue, T]] = {
      def giveUp(): Future[Either[JsValue, T]] = last match {
        case Some(Left(e)) => Future.failed(e)
        case Some(Right(err)) => err.leftf
        case None =>
          ProviderTargetsAlerts.noneAvailable(model)
          failures.noTargetAvailable(model).leftf
      }
      if (attempts >= options.maxAttempts) giveUp()
      else choose(tried, System.currentTimeMillis()) match {
        case None => giveUp()
        case Some(target) => clientOf(target) match {
          case None =>
            loop(tried + target.id, attempts + 1, Some(Right(Json.obj("error" -> s"unable to build the client of target '${target.id}'"))))
          case Some(client) =>
            ProviderTargetAttempts.record(attrs, model.id, target, attempts + 1)
            TargetSelection.started(model, target)
            Try(op(target, client)).fold(e => {
              TargetSelection.ended(model, target)
              Future.failed(e)
            }, identity).transformWith {
              case Success(Left(err)) if !failures.moveOn(err) => err.leftf
              case Success(Left(err)) =>
                recordFailure(target, settings)
                loop(tried + target.id, attempts + 1, Some(Right(err)))
              case Success(Right(value)) =>
                if (settings.active) ProviderCircuitBreaker.recordSuccess(TargetSelection.breakerKey(model.id, target.id))
                ProviderTargetsAlerts.served(model)
                value.rightf
              case Failure(e) =>
                recordFailure(target, settings)
                loop(tried + target.id, attempts + 1, Some(Left(e)))
            }
        }
      }
    }

    loop(Set.empty, 0, None)
  }
}

object TargetsChatClient {

  def noTargetAvailable(provider: AiProvider): JsObject = TargetFailures.noTargetAvailable(provider)

  def isNoTargetAvailable(err: JsValue): Boolean = TargetFailures.isNoTargetAvailable(err)

  // the rule of the fallback of a provider: any error but a model the provider refuses
  val failures: TargetFailures = TargetFailures.anyError
}

/** The raw client of a provider with targets: its calls go through the targets pool of the provider. */
class TargetsChatClient(
  val provider: AiProvider,
  val targets: Seq[ProviderTarget],
  options: ProviderTargetsOptions,
  build: ProviderTarget => Option[ChatClient],
) extends KindBasedChatClient {

  val pool = new TargetsPool[ChatClient](provider, targets, options, TargetsChatClient.failures, build)

  def clientOf(target: ProviderTarget): Option[ChatClient] = pool.clientOf(target)

  // one client per target, for the probe of the health check
  def targetClients: Seq[(ProviderTarget, ChatClient)] = pool.targetClients

  // what does not call the provider is the same for every target
  private def first: Option[ChatClient] = pool.first

  override def isAnthropic: Boolean = first.exists(_.isAnthropic)
  override def isCohere: Boolean = first.exists(_.isCohere)
  override def isOpenAi: Boolean = first.forall(_.isOpenAi)
  override def supportsStreaming: Boolean = first.exists(_.supportsStreaming)
  override def supportsTools: Boolean = first.exists(_.supportsTools)
  override def supportsCompletion: Boolean = first.exists(_.supportsCompletion)
  override def supportsResponses: Boolean = first.exists(_.supportsResponses)
  override def computeModel(payload: JsValue): Option[String] = first.flatMap(_.computeModel(payload))
  override def transformOpenAIInputBodyToProviderInputBody(inputBody: JsObject): JsObject = first.map(_.transformOpenAIInputBodyToProviderInputBody(inputBody)).getOrElse(inputBody)

  override def listModels(raw: Boolean, attrs: TypedMap)(using ec: ExecutionContext): Future[Either[JsValue, List[String]]] = {
    pool.usableClient(System.currentTimeMillis()) match {
      case None => Left(Json.obj("error" -> "no target client")).vfuture
      case Some(client) => client.listModels(raw, attrs)
    }
  }

  // counted by a target that can take a call: they serve the same model
  override def countTokens(prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Option[Either[JsValue, Long]]] = {
    pool.choose(Set.empty, System.currentTimeMillis()).orElse(targets.headOption).flatMap(clientOf) match {
      case None => Future.successful(None)
      case Some(client) => client.countTokens(prompt, attrs, originalBody)
    }
  }

  override def invoke(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    pool.call(attrs)(_.invoke(kind, prompt, attrs, originalBody))
  }

  override def invokeStream(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    pool.attempt[Source[ChatResponseChunk, ?]](attrs) { (target, client) =>
      // the deadline of the first token is per target: one that does not answer in time leaves the call to the next
      val call = FirstTokenTimeout.of(provider.connection) match {
        case Some(ttft) => FirstTokenTimeout.guard(s"target '${target.id}' of provider '${provider.name}'", ttft, attrs)(client.invokeStream(kind, prompt, attrs, originalBody))
        case None => client.invokeStream(kind, prompt, attrs, originalBody)
      }
      call.transform {
        // a stream is in progress until it ends, whoever ends it
        case Success(Right(source)) => Success(Right(source.watchTermination() { (mat, done) =>
          done.onComplete(_ => TargetSelection.ended(provider, target))
          mat
        }))
        case other =>
          TargetSelection.ended(provider, target)
          other
      }
    }
  }
}
