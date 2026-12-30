package com.cloud.apim.otoroshi.extensions.aigateway.decorators

import org.apache.pekko.stream.scaladsl.Source
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import com.cloud.apim.otoroshi.extensions.aigateway.providers.ProviderStates
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatCallKind, ChatClient, ChatPrompt, ChatResponse, ChatResponseChunk, KindBasedChatClient}
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.LlmTokensRateLimits
import play.api.libs.json.{JsBoolean, JsDefined, JsLookupResult, JsNull, JsNumber, JsObject, JsString, JsUndefined, JsValue, Json}

import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}

trait LoadBalancing {
  def select(reqId: String, targets: Seq[AiProvider])(using env: Env): AiProvider
}

object RoundRobin extends LoadBalancing {
  private val reqCounter                   = new AtomicInteger(0)
  override def select(reqId: String, targets: Seq[AiProvider])(using env: Env): AiProvider = {
    val index: Int = reqCounter.incrementAndGet() % (if (targets.nonEmpty) targets.size else 1)
    targets.apply(index)
  }
}

object Random extends LoadBalancing {
  private val random = new scala.util.Random
  override def select(reqId: String, targets: Seq[AiProvider])(using env: Env): AiProvider = {
    val index = random.nextInt(targets.length)
    targets.apply(index)
  }
}

// Sliding, time-decaying window of recent response times for a single provider.
// Old samples age out, so a provider that recovers (or degrades) is reflected within the
// window horizon instead of being penalized/favored forever by a cumulative average.
class LatencyWindow(maxAgeMs: Long, maxSamples: Int) {

  private val samples = scala.collection.mutable.ArrayBuffer.empty[(Long, Long)] // (timestampMs, durationMs)

  def record(now: Long, duration: Long): Unit = synchronized {
    samples.append((now, duration))
    evict(now)
  }

  private def evict(now: Long): Unit = {
    while (samples.nonEmpty && (now - samples.head._1) > maxAgeMs) samples.remove(0)
    while (samples.size > maxSamples) samples.remove(0)
  }

  // p-th percentile of the current window, or None when there is no recent data.
  def percentile(now: Long, p: Double): Option[Long] = synchronized {
    evict(now)
    if (samples.isEmpty) {
      None
    } else {
      val sorted = samples.map(_._2).toArray
      java.util.Arrays.sort(sorted)
      val rank = Math.ceil((p / 100.0) * sorted.length).toInt - 1
      val idx  = Math.min(Math.max(rank, 0), sorted.length - 1)
      Some(sorted(idx))
    }
  }
}

object BestResponseTime extends LoadBalancing {

  private val windowMaxAgeMs = 5 * 60 * 1000L // only consider the last 5 minutes of samples
  private val windowMaxSize  = 100            // ... and at most 100 samples per provider
  private val percentile     = 95.0           // route on p95 to be robust to tail latency
  private val responseTimes  = new UnboundedTrieMap[String, LatencyWindow]()

  def record(desc: AiProvider, responseTime: Long): Unit = {
    val window = responseTimes.getOrElseUpdate(desc.id, new LatencyWindow(windowMaxAgeMs, windowMaxSize))
    window.record(System.currentTimeMillis(), responseTime)
  }

  override def select(reqId: String, targets: Seq[AiProvider])(using env: Env): AiProvider = {
    if (targets.isEmpty) throw new IllegalArgumentException("no targets to load balance on")
    val now = System.currentTimeMillis()
    val scored: Seq[(AiProvider, Option[Long])] = targets.map { t =>
      (t, responseTimes.get(t.id).flatMap(_.percentile(now, percentile)))
    }
    // providers with no recent data are probed first — this also warms up each provider once and
    // re-probes any provider that has been idle longer than the window horizon.
    scored.collectFirst { case (p, None) => p }.getOrElse {
      scored.collect { case (p, Some(p95)) => (p, p95) }.minBy(_._2)._1
    }
  }
}

object LoadBalancerChatClient {
  val counter = new AtomicLong(0L)
}

// `model`: the model of the target provider to use, its default model when empty. The same provider can be a target
// several times with different models.
case class LoadBalancingTarget(ref: String, weight: Int, selector: Option[String], model: Option[String] = None)

class LoadBalancerChatClient(provider: AiProvider, clientEnv: Env) extends KindBasedChatClient {

  override def computeModel(payload: JsValue): Option[String] = None

  override def isCohere: Boolean = false
  override def isOpenAi: Boolean = true
  override def isAnthropic: Boolean = false
  // the load balancer streams by streaming its targets: without it, a streamed request is served as a blocking one,
  // and the target, asked to stream, answers events the blocking path cannot read
  override def supportsStreaming: Boolean = true

  // targets are provider ids or { ref, weight, selector_expected, model } objects, possibly mixed
  private lazy val refs: Seq[LoadBalancingTarget] = provider.options.select("refs").asOpt[Seq[JsValue]].getOrElse(Seq.empty).flatMap {
    case JsString(id) => Some(LoadBalancingTarget(id, 1, None))
    case obj: JsObject => obj.select("ref").asOptString.map { ref =>
      LoadBalancingTarget(
        ref,
        obj.select("weight").asOpt[Int].getOrElse(1),
        obj.select("selector_expected").asOptString,
        obj.select("model").asOptString.map(_.trim).filter(_.nonEmpty),
      )
    }
    case _ => None
  }

  // the models of the targets, each one listed once: a target with a model of its own in the load balancer serves
  // that one, the others list theirs, or their default one when they cannot. A model only some of the targets serve
  // is listed all the same, and fails when another target is picked
  override def listModels(raw: Boolean, attrs: TypedMap)(using ec: ExecutionContext): Future[Either[JsValue, List[String]]] = {
    given env: Env = clientEnv
    val targets = refs.map(r => (r.ref, r.model)).distinct.flatMap { case (ref, model) =>
      env.adminExtensions.extension[AiExtension].flatMap(_.states.provider(ref)).filterNot(_.id == provider.id).map(p => (p, model))
    }
    Future.sequence(targets.map {
      case (_, Some(model)) => Right(List(model)).vfuture
      case (target, None) =>
        val default = target.options.select("model").asOptString.toList
        def orDefault(err: JsValue): Either[JsValue, List[String]] = if (default.nonEmpty) Right(default) else Left(err)
        target.getChatClient() match {
          case None => orDefault(Json.obj("error" -> s"no client for the target '${target.name}'")).vfuture
          case Some(client) => client.listModels(raw, attrs).map {
            case Left(err) => orDefault(err)
            case right => right
          }.recover { case e: Throwable => orDefault(Json.obj("error" -> e.getMessage)) }
        }
    }).map { results =>
      val models = results.collect { case Right(list) => list }.flatten.distinct.toList
      results.collectFirst { case Left(err) if models.isEmpty => err }.toLeft(models)
    }
  }

  def execute[T](prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(f: (AiProvider, ChatClient, JsValue) => Future[Either[JsValue, T]])(using ec: ExecutionContext, env: Env): Future[Either[JsValue, T]] = {
    val loadBalancing: LoadBalancing = provider.options.select("loadbalancing").asOpt[String].map(_.toLowerCase()).getOrElse("round_robin") match {
      case "random" => Random
      case "best_response_time" => BestResponseTime
      case _ => RoundRobin
    }
    if (refs.isEmpty) {
      Json.obj("error" -> "no provider configured").leftf
    } else {
      val selector_expr = provider.options.select("selector_expr").asOpt[String]
      // one provider instance per target (with the model of the target applied), repeated by weight (at least once,
      // a weight of 0 does not take a target out): the strategies pick one of these instances, which tells which
      // target was selected
      val targets: Seq[(LoadBalancingTarget, AiProvider)] = refs
        .flatMap(r => env.adminExtensions.extension[AiExtension].flatMap(_.states.provider(r.ref)).map(v => (r, v.withModel(r.model))))
      val withModel: Seq[AiProvider] = targets.collect { case (r, v) if r.model.isDefined => v }
      val all_providers: Seq[(AiProvider, Option[String])] = targets
        .flatMap { case (r, v) => Seq.fill(r.weight.max(1))((v, r.selector)) }
      // val index = LoadBalancerChatClient.counter.incrementAndGet() % (if (providers.nonEmpty) providers.size else 1)

      def filterAll(body: JsObject, f: (JsObject, Option[String]) => JsLookupResult): Seq[(AiProvider, Option[String])] = {
        all_providers.filter {
          case (p, selector) =>
            val mergedOptions: JsObject = if (p.options.select("allow_config_override").asOptBoolean.getOrElse(true)) p.options.deepMerge(body) else p.options
            f(mergedOptions, selector) match {
              case _ if selector.isEmpty => true
              case JsUndefined() => true
              case JsDefined(JsNull) => true
              case JsDefined(JsString(str)) if selector.contains(str) => true // TODO: handle more complex expressions ?
              case JsDefined(JsBoolean(str)) if selector.contains(str.toString) => true
              case JsDefined(JsNumber(str)) if selector.contains(str.toString) => true
              case _ => false
            }
        }
      }

      val body = originalBody.asObject
      val providers = selector_expr match {
        case None => all_providers
        case Some("*") => all_providers
        case Some(str) if str.startsWith("JsonPointer(") => filterAll(body, (o, _) => o.atPointer(str.substring(12).init))
        case Some(str) if str.startsWith("JsonPath(") => filterAll(body, (o, _) => o.atPath(str.substring(9).init))
        case Some(str) => filterAll(body, (o, _) => o.at(str))
      }
      val settings = CircuitBreakerSettings.fromProvider(provider)
      val allTargets = providers.map(_._1)
      val now = System.currentTimeMillis()
      // the providers whose circuit is open, and those that take no more calls (pushed state, no usable target), are
      // left out. When that leaves none, every one is tried anyway rather than failing
      val healthy = (if (settings.enabled) allTargets.filterNot(p => ProviderCircuitBreaker.isOpen(p.id, now)) else allTargets)
        .filter(p => ProviderStates.selectable(p, now, body.select("model").asOptString.filterNot(_ => withModel.exists(_ eq p))))
      val candidates = if (healthy.nonEmpty) healthy else allTargets
      val selectedProvider = loadBalancing.select(LoadBalancerChatClient.counter.incrementAndGet().toString, candidates)
      selectedProvider.getChatClient() match {
        case None => Json.obj("error" -> "no client found").leftf
        case Some(client) =>
          // a model asked in the request means nothing to a target that has its own model configured
          val body = originalBody match {
            case obj: JsObject if withModel.exists(_ eq selectedProvider) => obj - "model"
            case other => other
          }
          // the target serves the call the consumers made to the load balancer, if they were allowed to
          ModelConstraints.delegate(attrs, ModelTarget.of(provider), originalBody.select("model").asOptString, selectedProvider, client, body)
          HandOver.mark(attrs, provider)
          val result = f(selectedProvider, client, body)
          if (settings.enabled) {
            result.andThen {
              case Success(Right(_)) => ProviderCircuitBreaker.recordSuccess(selectedProvider.id)
              // a rate limit of the route is the one of a consumer, the target is fine
              case Success(Left(err)) if LlmTokensRateLimits.isRefusal(err) => ()
              case Success(Left(_))  => ProviderCircuitBreaker.recordFailure(selectedProvider.id, System.currentTimeMillis(), settings)
              case Failure(_)        => ProviderCircuitBreaker.recordFailure(selectedProvider.id, System.currentTimeMillis(), settings)
            }
          } else {
            result
          }
      }
    }
  }

  override def invoke(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    execute(prompt, attrs, originalBody) { (selected, client, body) =>
      val start = System.currentTimeMillis()
      client.invoke(kind, prompt, attrs, body).map { resp =>
        BestResponseTime.record(selected, System.currentTimeMillis() - start)
        resp
      }
    }
  }

  override def invokeStream(kind: ChatCallKind, prompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    execute(prompt, attrs, originalBody) { (selected, client, body) =>
      val start = System.currentTimeMillis()
      client.tryInvokeStream(kind, prompt, attrs, body).map { resp =>
        BestResponseTime.record(selected, System.currentTimeMillis() - start)
        resp
      }
    }
  }
}
