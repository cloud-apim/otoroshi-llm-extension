package com.cloud.apim.otoroshi.extensions.aigateway.decorators

import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import otoroshi.utils.TypedMap
import play.api.libs.json.{JsObject, Json}
import play.api.libs.typedmap.TypedKey

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{ExecutionContext, Future}

// A provider can hand the call it received over to another provider: its fallback, the target of a load
// balancer, the candidate of a router. The whole chain of that provider then runs inside its own, and prices
// the call, counts it against budgets and audits it. On the way back, the provider that handed the call over
// must not price it and count it a second time, with its own price.
object HandOver {

  private val Key = TypedKey[java.util.Set[String]]("cloud-apim.ai-gateway.HandedOver")

  // a call to `provider` starts: what an earlier call sharing these attributes did is not about this one
  def start(attrs: TypedMap, provider: AiProvider): Unit = attrs.get(Key).foreach(_.remove(provider.id))

  // `provider` hands the call over to another provider
  def mark(attrs: TypedMap, provider: AiProvider): Unit = {
    attrs.putIfAbsent(Key -> java.util.concurrent.ConcurrentHashMap.newKeySet[String]())
    attrs.get(Key).foreach(_.add(provider.id))
  }

  // whether `provider` handed the call at hand over, the provider that took it being the one that accounts for it
  def by(attrs: TypedMap, provider: AiProvider): Boolean = attrs.get(Key).exists(_.contains(provider.id))

  private val ClaimsKey = TypedKey[java.util.Map[AnyRef, java.util.Set[String]]]("cloud-apim.ai-gateway.HandedOverClaims")

  // The budgets `usage` was already counted against. A call handed over counts for the budgets of the provider
  // that served it and for those of the provider that received it, and a budget both are in the scope of counts
  // it once: whoever gets to a budget first claims it. Kept by usage, the very object the provider client wrote
  // for the call, so the calls sharing these attributes do not see the claims of one another
  def claims(attrs: TypedMap, usage: AnyRef): java.util.Set[String] = {
    attrs.putIfAbsent(ClaimsKey -> java.util.Collections.synchronizedMap(new java.util.IdentityHashMap[AnyRef, java.util.Set[String]]()))
    attrs.get(ClaimsKey).get.computeIfAbsent(usage, _ => java.util.concurrent.ConcurrentHashMap.newKeySet[String]())
  }
}

// The load balancers and the routers a call is going through. One of them can be the target of another, and none is
// asked again by the ones it handed the call over to: the targets that lead back to a load balancer or a router the
// call already goes through are left aside. What a router asks on its way (its classifier, its decision model, its
// panel), what a guardrail asks and the fallback of a target go on from the same path.
object RoutingPath {

  // how many of them a call goes through, one behind the other, and how many times one of them is asked in all
  val maxDepth = 10
  val maxHops = 100

  // `next` is the provider the last one handed the call over to, when it is known: the path means nothing to a call
  // made to another provider with the same attributes (an agent its tools call)
  private final case class Hop(path: Path, next: Option[String])

  private val Key = TypedKey[Hop]("cloud-apim.ai-gateway.RoutingPath")

  final class Path private[RoutingPath] (ids: Seq[String], hops: AtomicInteger) {

    def contains(provider: AiProvider): Boolean = ids.contains(provider.id)

    def tooLong: Boolean = ids.size > maxDepth || hops.get() > maxHops

    // the call goes on to `to`
    def handOver(attrs: TypedMap, to: AiProvider): Unit = attrs.put(Key -> Hop(this, Some(to.id)))

    // the same until `to` answered: the call is then where it was before
    def through[A](attrs: TypedMap, to: AiProvider)(call: => Future[A])(using ec: ExecutionContext): Future[A] = {
      val before = attrs.get(Key)
      handOver(attrs, to)
      call.andThen { case _ => before match {
        case Some(hop) => attrs.put(Key -> hop)
        case None      => attrs.remove(Key)
      } }
    }

    // a call made on behalf of the one at hand, whatever provider it ends up asking
    def onBehalf(child: TypedMap): Unit = child.put(Key -> Hop(this, None))

    private[RoutingPath] def add(provider: AiProvider): Path = {
      hops.incrementAndGet()
      new Path(ids :+ provider.id, hops)
    }
  }

  // the path of the call `provider` is given, when it went through some of them
  def of(attrs: TypedMap, provider: AiProvider): Option[Path] = attrs.get(Key).filter(_.next.forall(_ == provider.id)).map(_.path)

  // `provider`, a load balancer or a router, is given a call: the path of this call, `provider` included
  def enter(attrs: TypedMap, provider: AiProvider): Path = of(attrs, provider).getOrElse(new Path(Seq.empty, new AtomicInteger(0))).add(provider)

  def inherit(outer: TypedMap, child: TypedMap): Unit = outer.get(Key).foreach(_.path.onBehalf(child))

  val tooLongError: JsObject = Json.obj("error" -> "too many load balancers and routers calling each other")
}

// The opposite of a hand over: a call made on behalf of another one, which stays the call of its provider. A
// guardrail asking a model what it thinks of the messages, a workflow, a model emulated by another one. Auditing
// a model writes the provider and the model budgets are scoped on, its usage and its cost in the attributes of
// its call: with the attributes of the outer call, the outer call would be counted for the inner model.
object ChildCall {

  // who is calling, and nothing of what the decorators of the outer call wrote
  def attrs(outer: TypedMap): TypedMap = {
    val child = TypedMap.empty
    outer.get(otoroshi.plugins.Keys.ApiKeyKey).foreach(v => child.put(otoroshi.plugins.Keys.ApiKeyKey -> v))
    outer.get(otoroshi.plugins.Keys.UserKey).foreach(v => child.put(otoroshi.plugins.Keys.UserKey -> v))
    outer.get(otoroshi.next.plugins.Keys.RouteKey).foreach(v => child.put(otoroshi.next.plugins.Keys.RouteKey -> v))
    outer.get(otoroshi.plugins.Keys.RequestKey).foreach(v => child.put(otoroshi.plugins.Keys.RequestKey -> v))
    outer.get(otoroshi.plugins.Keys.SnowFlakeKey).foreach(v => child.put(otoroshi.plugins.Keys.SnowFlakeKey -> v))
    ModelConstraints.inherit(outer, child)
    RoutingPath.inherit(outer, child)
    ChatClientWithProviderFallback.inherit(outer, child)
    child
  }
}
