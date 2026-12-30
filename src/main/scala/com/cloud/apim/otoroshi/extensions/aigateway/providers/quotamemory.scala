package com.cloud.apim.otoroshi.extensions.aigateway.providers

import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import org.apache.pekko.util.ByteString
import otoroshi.cluster.Cluster
import otoroshi.env.Env
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import play.api.libs.ws.WSAuthScheme
import play.api.libs.ws.WSBodyWritables.given

import java.time.temporal.{ChronoUnit, TemporalAdjusters}
import java.time.{DayOfWeek, Instant, LocalTime, ZoneId}
import java.util.concurrent.TimeUnit
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/** When the quota of an account starts again, for the providers that do not say it when they refuse a call. */
final case class QuotaReset(every: String, at: LocalTime, zone: ZoneId) {
  def next(now: Long): Long = {
    val from = Instant.ofEpochMilli(now).atZone(zone)
    val today = from.toLocalDate.atTime(at).atZone(zone)
    val at_ = every match {
      case "hour" => from.truncatedTo(ChronoUnit.HOURS).plusHours(1)
      case "week" =>
        val monday = today.`with`(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY))
        if (monday.isAfter(from)) monday else monday.plusWeeks(1)
      case "month" =>
        val first = today.withDayOfMonth(1)
        if (first.isAfter(from)) first else first.plusMonths(1)
      case _ => if (today.isAfter(from)) today else today.plusDays(1)
    }
    at_.toInstant.toEpochMilli
  }
  def json: JsObject = Json.obj("every" -> every, "at" -> at.toString, "zone" -> zone.getId)
}

object QuotaReset {
  val periods: Seq[String] = Seq("hour", "day", "week", "month")
  def read(json: JsValue): Either[String, QuotaReset] = for {
    every <- json.select("every").asOptString.filter(periods.contains).toRight(s"quota_memory.reset.every must be one of ${periods.mkString(", ")}")
    at <- Try(LocalTime.parse(json.select("at").asOptString.getOrElse("00:00"))).toOption.toRight("quota_memory.reset.at must be a time as 00:00")
    zone <- Try(ZoneId.of(json.select("zone").asOptString.getOrElse("UTC"))).toOption.toRight("quota_memory.reset.zone must be a time zone as Europe/Paris")
  } yield QuotaReset(every, at, zone)
}

/**
 * `quota_memory` of a text provider: whether a refusal for a quota is remembered, by every node, until the quota starts
 * again. Meanwhile the fallbacks, the load balancers and the routers go to the next provider without asking this one.
 * `scope` says what a refusal is about: the whole account, or the model that was called.
 */
final case class QuotaMemorySettings(enabled: Boolean = false, perModel: Boolean = false, reset: Option[QuotaReset] = None) {
  def json: JsObject = Json.obj("enabled" -> enabled, "scope" -> (if (perModel) "model" else "account")) ++
    reset.map(r => Json.obj("reset" -> r.json)).getOrElse(Json.obj())
}

object QuotaMemorySettings {

  val scopes: Seq[String] = Seq("account", "model")

  def read(json: JsValue): QuotaMemorySettings = QuotaMemorySettings(
    enabled = json.select("enabled").asOpt[Boolean].getOrElse(false),
    perModel = json.select("scope").asOptString.contains("model"),
    reset = json.select("reset").asOpt[JsObject].flatMap(r => QuotaReset.read(r).toOption),
  )

  /** the write validator of a provider: the `quota_memory` of the json written, and what it can not go with */
  def validateJson(provider: AiProvider, body: JsValue): Either[String, Unit] = body.select("quota_memory").asOpt[JsValue] match {
    case None | Some(JsNull) => Right(())
    case Some(o: JsObject) => for {
      _ <- o.select("scope").asOpt[JsValue].filterNot(s => s.asOpt[String].exists(scopes.contains)).map(_ => s"quota_memory.scope must be one of ${scopes.mkString(", ")}").toLeft(())
      _ <- o.select("reset").asOpt[JsValue] match {
        case None | Some(JsNull) => Right(())
        case Some(r: JsObject) => QuotaReset.read(r).map(_ => ())
        case Some(_) => Left("quota_memory.reset must be an object")
      }
      // a refusal is the one of a single token, the others may still serve
      _ <- Either.cond(!(o.select("enabled").asOpt[Boolean].contains(true) && provider.connection.select("token").asOpt[String].exists(_.contains(","))), (), "quota_memory needs a provider with a single token")
    } yield ()
    case Some(_) => Left("quota_memory must be an object")
  }
}

/**
 * A provider, or one of its models, whose quota is used up until `until`. `account` is the fingerprint of the credential
 * that was refused: with another key, it says nothing any more. `from` is where the date comes from, the surest one wins.
 */
final case class ExhaustedQuota(
  providerId: String,
  model: Option[String],
  account: String,
  kind: String,
  status: Int,
  reason: String,
  since: Long,
  until: Long,
  from: String,
  // when this node learnt it, and whether the other nodes know it too
  receivedAt: Long,
  shared: Boolean = false,
) {
  def trust: Int = ExhaustedQuota.origins.indexOf(from)
  // what the api and the studio show
  def json(now: Long): JsObject = Json.obj(
    "model" -> model.map(JsString.apply).getOrElse(JsNull).asValue,
    "kind" -> kind,
    "status" -> status,
    "reason" -> reason,
    "since" -> since,
    "until" -> until,
    "until_from" -> from,
    "retry_in" -> (until - now).max(0L),
  )
  // what is stored and sent from a node to another: how long ago and how long still, the clocks may not agree
  def wire(now: Long): JsObject = Json.obj(
    "provider" -> providerId,
    "model" -> model.map(JsString.apply).getOrElse(JsNull).asValue,
    "account" -> account,
    "kind" -> kind,
    "status" -> status,
    "reason" -> reason,
    "since" -> since,
    "until" -> until,
    "until_from" -> from,
    "age" -> (now - since).max(0L),
    "ttl" -> (until - now).max(0L),
  )
}

object ExhaustedQuota {

  // from the least to the most reliable
  val origins: Seq[String] = Seq("guess", "offer", "provider")

  /** read from another node, `ttl` and `age` being counted on the local clock */
  def fromWire(json: JsValue, now: Long): Option[ExhaustedQuota] =
    for {
      ttl <- json.select("ttl").asOpt[Long].filter(_ > 0L)
      entry <- read(json, now - json.select("age").asOpt[Long].getOrElse(0L).max(0L), now + ttl.min(QuotaMemory.maxWait), now)
    } yield entry

  /** read from the datastore, whose key expires when the quota starts again */
  def fromStore(json: JsValue, ttl: Long, now: Long): Option[ExhaustedQuota] =
    read(json, json.select("since").asOpt[Long].getOrElse(now).min(now), now + ttl, now)

  private def read(json: JsValue, since: Long, until: Long, now: Long): Option[ExhaustedQuota] = for {
    provider <- json.select("provider").asOpt[String]
    account <- json.select("account").asOpt[String]
  } yield ExhaustedQuota(
    providerId = provider,
    model = json.select("model").asOpt[String],
    account = account,
    kind = json.select("kind").asOpt[String].getOrElse(QuotaIncidentKind.Throttled.name),
    status = json.select("status").asOpt[Int].getOrElse(429),
    reason = json.select("reason").asOpt[String].getOrElse(""),
    since = since,
    until = until,
    from = json.select("until_from").asOpt[String].filter(origins.contains).getOrElse(origins.head),
    receivedAt = now,
    shared = true,
  )
}

/**
 * The quotas used up, as this node knows them: calls read them here, in memory. A refusal is taken into account at once by
 * the node that got it, written in the datastore by a leader (a worker sends it to one), and read back by the others
 * with the pushed states (`ProviderStatesAgent`). Everything here is for the providers with `quota_memory` enabled only.
 */
object QuotaMemory {

  val maxWait: Long = 32.days.toMillis
  // a wait shorter than this stays on the node: it would be over before the others know it
  val minShared: Long = 30.seconds.toMillis
  // a date already known is not written again for less than this
  private val minMove: Long = 1.minute.toMillis
  // how long to wait when nothing says it, longer after each refusal in a row
  private val guesses: Seq[Long] = Seq(1.minute, 5.minutes, 15.minutes, 60.minutes).map(_.toMillis)
  // an account without credit does not get some back in a minute
  private val creditGuess: Long = 60.minutes.toMillis
  // how long a success, or an entry removed by hand, keeps an older refusal read late from coming back
  private val forgottenFor: Long = 60.seconds.toMillis

  private type Slot = (String, Option[String])

  private val table = new TrieMap[Slot, ExhaustedQuota]()
  private val strikes = new TrieMap[Slot, Int]()
  // the entries that are over since a date, those a worker still has to tell a leader included
  private final case class Forgotten(startedAt: Long, at: Long, told: Boolean)
  private val forgotten = new TrieMap[Slot, Forgotten]()

  private def settingsOf(provider: AiProvider): Option[QuotaMemorySettings] = provider.quotaMemory.filter(_.enabled)

  /** the account a provider calls: its server and its credential, hashed */
  def accountOf(provider: AiProvider): String = {
    val c = provider.connection
    val parts = Seq("base_url", "base_domain", "account_id", "resource_name", "token").map(k => c.select(k).asOptString.getOrElse(""))
    (provider.provider.toLowerCase +: parts).mkString("\n").sha256.take(32)
  }

  private def modelOf(provider: AiProvider): Option[String] = provider.options.select("model").asOptString.map(_.trim).filter(_.nonEmpty)

  private def live(slot: Slot, account: String, now: Long): Option[ExhaustedQuota] =
    table.get(slot).filter(e => e.until > now && e.account == account)

  /** why a call to a provider would be refused, for its account or for the model asked (its own one by default) */
  def exhausted(provider: AiProvider, requested: Option[String], now: Long): Option[ExhaustedQuota] =
    if (table.isEmpty || settingsOf(provider).isEmpty) None
    else {
      val account = accountOf(provider)
      live((provider.id, None), account, now)
        .orElse(requested.orElse(modelOf(provider)).flatMap(model => live((provider.id, Some(model)), account, now)))
    }

  def exhausted(provider: AiProvider): Option[ExhaustedQuota] = exhausted(provider, None, System.currentTimeMillis())

  /** everything known of a provider, its account first */
  def of(provider: AiProvider, now: Long): Seq[ExhaustedQuota] =
    if (settingsOf(provider).isEmpty) Seq.empty
    else {
      val account = accountOf(provider)
      table.values.filter(e => e.providerId == provider.id && e.until > now && e.account == account).toSeq.sortBy(e => (e.model.isDefined, e.model.getOrElse("")))
    }

  /** the slots of a provider this node has an entry for */
  private[aigateway] def modelsOf(providerId: String): Seq[Option[String]] = table.keys.filter(_._1 == providerId).map(_._2).toSeq

  def all(now: Long): Seq[ExhaustedQuota] = table.values.filter(_.until > now).toSeq

  def clear(): Unit = {
    table.clear()
    strikes.clear()
    forgotten.clear()
  }

  /** the answer when nobody is left to ask: a 429 that says when to come back */
  def refusal(entries: Seq[ExhaustedQuota], now: Long): JsValue = {
    val until = entries.map(_.until).min
    val seconds = ((until - now).max(0L) + 999L) / 1000L
    val message = if (entries.size == 1) "the quota of this provider is used up" else "the quota of every provider is used up"
    Json.obj(
      "status" -> 429,
      "body" -> Json.obj("error" -> Json.obj("message" -> message, "type" -> "rate_limit_error", "code" -> "quota_exhausted", "retry_at" -> until)),
      "retry_after" -> seconds.toString,
    )
  }

  /** when to call again: what the provider says, else the rule of the account, else a wait longer and longer */
  private def untilOf(provider: AiProvider, settings: QuotaMemorySettings, kind: QuotaIncidentKind, err: JsValue, body: String, startedAt: Long, slot: Slot, now: Long): (Long, String) = {
    val period = QuotaDialects.periodOf(body)
    def fromHeaders: Option[Long] = err.select("retry_after").asOptString.flatMap(v => ProviderQuotas.retryAtFrom(name => if (name == "Retry-After") v.some else None, now))
      // the other headers of this refusal were read by the incident it opened, unless it was not observed
      .orElse(ProviderQuotas.episodeForProvider(provider.id).filter(_.lastRefusalAt >= startedAt).flatMap(_.retryAt).filter(_ > now))
    def fromBody: Option[Long] = QuotaDialects.waitOf(body).map(now + _)
    val said = fromHeaders.orElse(fromBody).map(_ -> "provider")
    val ruled = settings.reset.filter(_ => period.isDefined).map(_.next(now) -> "offer")
    // Google gives a few seconds with a quota of the day: it is not when the quota starts again
    val (until, from) = (if (QuotaDialects.misleadingWait(body)) ruled.orElse(said) else said.orElse(ruled)).getOrElse {
      val count = strikes.updateWith(slot)(c => Some(c.getOrElse(0) + 1)).getOrElse(1)
      val wait = if (kind == QuotaIncidentKind.CreditExhausted) creditGuess else guesses((count - 1).min(guesses.size - 1))
      (now + wait, "guess")
    }
    (until.min(now + maxWait), from)
  }

  /** a call that started at `startedAt` was refused: when it is for a quota, it is remembered */
  def refused(provider: AiProvider, model: Option[String], err: JsValue, startedAt: Long)(using ec: ExecutionContext, env: Env): Unit =
    for {
      settings <- settingsOf(provider)
      status <- err.select("status").asOpt[Int]
      raw <- err.select("body").asOpt[JsValue]
      body = (raw match { case JsString(s) => s; case other => other.stringify }).take(16 * 1024)
      if !QuotaDialects.busy(body)
      incident <- ProviderQuotas.classify(provider.provider, status, body.some)
    } {
      val now = System.currentTimeMillis()
      // without credit, no model of the account answers. The limit of a server behind the account is the one of a model
      val byModel = incident.kind == QuotaIncidentKind.Throttled && (settings.perModel || QuotaDialects.upstream(body))
      val slot: Slot = (provider.id, if (byModel) model.orElse(modelOf(provider)) else None)
      val account = accountOf(provider)
      val known = live(slot, account, now)
      // calls that left together are refused together: it is one refusal, the first one said it
      if (!known.exists(e => e.since > startedAt && e.from == "guess" && QuotaDialects.silent(err, body))) {
        val (until, from) = untilOf(provider, settings, incident.kind, err, body, startedAt, slot, now)
        val entry = ExhaustedQuota(provider.id, slot._2, account, incident.kind.name, status, incident.reason, now, until, from, now)
        val better = known.forall(k => entry.trust > k.trust || (entry.trust == k.trust && entry.until > k.until))
        if (better) {
          forgotten.remove(slot)
          val told = known.exists(k => k.shared && math.abs(k.until - until) < minMove && k.trust == entry.trust)
          table.put(slot, entry.copy(since = known.map(_.since).getOrElse(now), shared = told))
          if (!told && until - now >= minShared) QuotaMemoryStore.share(table(slot))
        }
      }
    }

  /** a call that started at `startedAt` was served: what was known of an older refusal is over */
  def served(provider: AiProvider, model: Option[String], startedAt: Long)(using ec: ExecutionContext, env: Env): Unit =
    if (settingsOf(provider).isDefined && (table.nonEmpty || strikes.nonEmpty)) {
      Seq((provider.id, None), (provider.id, model.orElse(modelOf(provider)))).distinct.foreach { slot =>
        strikes.remove(slot)
        table.get(slot).filter(_.since < startedAt).foreach(entry => forget(Seq(entry), startedAt))
      }
    }

  /** what a person decides to forget: the provider is asked again by the next call */
  def forgetProvider(provider: AiProvider)(using ec: ExecutionContext, env: Env): Future[Int] = {
    val now = System.currentTimeMillis()
    val entries = table.values.filter(_.providerId == provider.id).toSeq
    strikes.keys.filter(_._1 == provider.id).foreach(strikes.remove)
    // the datastore may have some this node did not read yet
    val slots = (entries.map(_.model) ++ QuotaMemoryStore.slots(provider)).distinct
    slots.foreach { model =>
      table.remove((provider.id, model))
      forgotten.put((provider.id, model), Forgotten(now, now, told = false))
    }
    QuotaMemoryStore.forget(slots.map(m => (provider.id, m, now))).map(_ => entries.size)
  }

  private def forget(entries: Seq[ExhaustedQuota], startedAt: Long)(using ec: ExecutionContext, env: Env): Unit = {
    val now = System.currentTimeMillis()
    entries.foreach { e =>
      table.remove((e.providerId, e.model), e)
      forgotten.put((e.providerId, e.model), Forgotten(startedAt, now, told = !e.shared))
    }
    val known = entries.filter(_.shared)
    if (known.nonEmpty) QuotaMemoryStore.forget(known.map(e => (e.providerId, e.model, startedAt)))
    ()
  }

  // ---- between the nodes

  private[aigateway] def markShared(entry: ExhaustedQuota): Unit =
    table.updateWith((entry.providerId, entry.model))(_.map(e => if (e.until == entry.until) e.copy(shared = true, receivedAt = System.currentTimeMillis()) else e))

  private[aigateway] def markTold(slot: (String, Option[String])): Unit = forgotten.updateWith(slot)(_.map(_.copy(told = true)))

  /** what a worker has to tell a leader, again until one answers: the waits worth it, and what is over */
  private[aigateway] def untold(now: Long): (Seq[ExhaustedQuota], Seq[(String, Option[String], Long)]) = (
    table.values.filter(e => !e.shared && e.until - now >= minShared).toSeq,
    forgotten.toSeq.collect { case ((id, model), f) if !f.told => (id, model, f.startedAt) },
  )

  /** what another node says: nothing older than what was forgotten here, nor less sure than what is known here */
  def receive(entry: ExhaustedQuota): Boolean = {
    val slot: Slot = (entry.providerId, entry.model)
    val now = System.currentTimeMillis()
    if (entry.until <= now || forgotten.get(slot).exists(_.startedAt > entry.since)) false
    else {
      table.updateWith(slot) {
        case Some(k) if k.until > now && k.account == entry.account && (k.trust > entry.trust || (k.trust == entry.trust && k.until >= entry.until)) => Some(k)
        case _ => Some(entry)
      }
      true
    }
  }

  /** a worker says that a provider serves again, a call started at `startedAt` was: what a leader knows since is kept */
  def receiveForgotten(slot: (String, Option[String]), startedAt: Long): Boolean = {
    forgotten.put(slot, Forgotten(startedAt, System.currentTimeMillis(), told = true))
    table.get(slot) match {
      case Some(e) if e.since > startedAt => false
      case Some(e) => table.remove(slot, e); true
      case None => true
    }
  }

  /** what was read at `startedAt` replaces what the others said, never what this node learnt meanwhile or alone */
  def replace(entries: Seq[ExhaustedQuota], startedAt: Long): Unit = {
    val now = System.currentTimeMillis()
    val fresh = entries.map(e => ((e.providerId, e.model): Slot, e)).toMap
    table.foreach { case (slot, current) =>
      if (current.until <= now || (current.shared && current.receivedAt < startedAt && !fresh.contains(slot))) table.remove(slot, current)
    }
    fresh.values.foreach { entry =>
      val slot: Slot = (entry.providerId, entry.model)
      table.get(slot) match {
        // the same one, read again: its dates are the ones of the store
        case Some(k) if k.shared && k.receivedAt < startedAt && !forgotten.get(slot).exists(_.startedAt > entry.since) => table.put(slot, entry)
        case _ => receive(entry)
      }
    }
    forgotten.foreach { case (slot, f) => if (f.told && f.at < now - forgottenFor) forgotten.remove(slot, f) }
  }
}

/** Where the quotas used up are written: a raw key each, that expires when the quota starts again. */
object QuotaMemoryStore {

  val accountSlot = "@account"
  val clusterPath = "/api/extensions/cloud-apim/extensions/ai-extension/cluster/provider-quotas"

  private def prefix(providerId: String)(using env: Env): String = s"${env.storageRoot}:extensions:${AiExtension.id.cleanup}:provider-quotas:$providerId"

  def key(providerId: String, model: Option[String])(using env: Env): String =
    s"${prefix(providerId)}:${model.fold(accountSlot)(m => ProviderStatesStore.segment(Some(m)))}"

  // a name written in full, not a regular expression: `gemini-2.5-flash`, `\Qa.b\E`
  private val literal = """[A-Za-z0-9@/:._-]+""".r
  private def literalOf(pattern: String): Option[String] =
    if (pattern.startsWith("\\Q") && pattern.endsWith("\\E")) pattern.drop(2).dropRight(2).some
    else literal.findFirstIn(pattern).filter(_ == pattern)

  // The models of a provider that may have an entry: its own one, the ones it is restricted to, and the ones the routers
  // and the load balancers ask it. No scan of the keys: a model called by its name only is read again by the nodes that
  // know its entry (`readAll`), the one it was refused on and its leader
  def slots(provider: AiProvider)(using env: Env): Seq[Option[String]] = {
    val referenced = env.adminExtensions.extension[AiExtension].toSeq.flatMap(_.states.allProviders())
      .filter(p => AiProvider.routingProviders.contains(p.provider.toLowerCase)).flatMap(p => modelsAsked(p.options, provider.id))
    val own = provider.options.select("model").asOptString.toSeq ++ provider.models.include.flatMap(literalOf)
    None +: (own ++ referenced).map(_.trim).filter(_.nonEmpty).distinct.map(_.some)
  }

  private def modelsAsked(json: JsValue, providerId: String): Seq[String] = json match {
    case o: JsObject if o.select("ref").asOptString.contains(providerId) => o.select("model").asOptString.toSeq
    case o: JsObject => o.values.toSeq.flatMap(modelsAsked(_, providerId))
    case a: JsArray => a.value.toSeq.flatMap(modelsAsked(_, providerId))
    case _ => Seq.empty
  }

  def readAll(providers: Seq[AiProvider])(using ec: ExecutionContext, env: Env): Future[Seq[ExhaustedQuota]] = {
    val keys = providers.flatMap(p => (slots(p) ++ QuotaMemory.modelsOf(p.id)).map(m => key(p.id, m))).distinct
    if (keys.isEmpty) Seq.empty.vfuture
    else env.datastores.rawDataStore.mget(keys).flatMap { values =>
      Future.sequence(keys.zip(values).collect { case (k, Some(v)) =>
        env.datastores.rawDataStore.pttl(k).map { ttl =>
          Try(Json.parse(v.utf8String)).toOption.filter(_ => ttl > 0L).flatMap(json => ExhaustedQuota.fromStore(json, ttl, System.currentTimeMillis()))
        }
      }).map(_.flatten)
    }
  }

  def write(entry: ExhaustedQuota)(using ec: ExecutionContext, env: Env): Future[Boolean] = {
    val now = System.currentTimeMillis()
    val ttl = entry.until - now
    if (ttl <= 0L) false.vfuture
    else env.datastores.rawDataStore.set(key(entry.providerId, entry.model), ByteString((entry.wire(now) - "ttl" - "age").stringify), Some(ttl))
  }

  def delete(slots: Seq[(String, Option[String])])(using ec: ExecutionContext, env: Env): Future[Long] =
    if (slots.isEmpty) 0L.vfuture else env.datastores.rawDataStore.del(slots.map(s => key(s._1, s._2)))

  /** tells the other nodes that a quota is used up. A worker that can not does it again later, see `flush` */
  def share(entry: ExhaustedQuota)(using ec: ExecutionContext, env: Env): Future[Unit] =
    (if (env.clusterConfig.mode.isWorker) tellLeader(Seq(entry), Seq.empty)
    else write(entry).map(ok => if (ok) QuotaMemory.markShared(entry))).recover { case e =>
      AiExtension.logger.debug(s"unable to share the quota of the provider ${entry.providerId}: ${e.getMessage}")
    }

  /** tells the other nodes that a provider serves again */
  def forget(entries: Seq[(String, Option[String], Long)])(using ec: ExecutionContext, env: Env): Future[Unit] =
    (if (env.clusterConfig.mode.isWorker) tellLeader(Seq.empty, entries)
    else delete(entries.map(e => (e._1, e._2))).map(_ => entries.foreach(e => QuotaMemory.markTold((e._1, e._2))))).recover { case e =>
      AiExtension.logger.debug(s"unable to forget the quota of a provider: ${e.getMessage}")
    }

  /** what a worker did not manage to tell, or a leader to write */
  def flush()(using ec: ExecutionContext, env: Env): Future[Unit] = {
    val (exhausted, over) = QuotaMemory.untold(System.currentTimeMillis())
    if (exhausted.isEmpty && over.isEmpty) ().vfuture
    else if (env.clusterConfig.mode.isWorker) tellLeader(exhausted, over).recover { case _ => () }
    else for {
      _ <- Future.sequence(exhausted.map(share))
      _ <- if (over.isEmpty) ().vfuture else forget(over)
    } yield ()
  }

  private def tellLeader(exhausted: Seq[ExhaustedQuota], over: Seq[(String, Option[String], Long)])(using ec: ExecutionContext, env: Env): Future[Unit] = {
    import otoroshi.utils.http.Implicits.*
    val now = System.currentTimeMillis()
    val config = env.clusterConfig
    val body: JsValue = Json.obj(
      "quotas" -> exhausted.map(_.wire(now)),
      "served" -> over.map { case (provider, model, startedAt) =>
        Json.obj("provider" -> provider, "model" -> model.map(JsString.apply).getOrElse(JsNull).asValue, "age" -> (now - startedAt).max(0L))
      },
    )
    env.MtlsWs
      .url(ProviderStatesAgent.leaderUrl(env) + clusterPath, config.mtlsConfig)
      .withHttpHeaders("Host" -> config.leader.host, "Content-Type" -> "application/json")
      .withAuth(config.leader.clientId, config.leader.clientSecret, WSAuthScheme.BASIC)
      .withRequestTimeout(Duration(config.worker.timeout, TimeUnit.MILLISECONDS))
      .withMaybeProxyServer(config.proxy)
      .withMethod("PUT")
      .withBody(body)
      .execute()
      .map { resp =>
        // a leader that does not know this route (an older version) keeps answering 404: what this worker knows is its own
        if (resp.status == 200) {
          exhausted.foreach(QuotaMemory.markShared)
          over.foreach(o => QuotaMemory.markTold((o._1, o._2)))
        } else if (Cluster.logger.isDebugEnabled) Cluster.logger.debug(s"unable to send the quotas used up to a leader: ${resp.status}")
      }
  }

  /** what a worker sends: only for the providers there are, with a memory of their quotas */
  def receive(json: JsValue, providerOf: String => Option[AiProvider])(using ec: ExecutionContext, env: Env): Future[Int] = {
    val now = System.currentTimeMillis()
    def known(id: String): Boolean = providerOf(id).exists(_.quotaMemory.exists(_.enabled))
    val quotas = json.select("quotas").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap(ExhaustedQuota.fromWire(_, now)).filter(e => known(e.providerId))
    val served = json.select("served").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap { o =>
      o.select("provider").asOptString.filter(known).map(id => ((id, o.select("model").asOptString), now - o.select("age").asOpt[Long].getOrElse(0L).max(0L)))
    }
    val over = served.filter { case (slot, startedAt) => QuotaMemory.receiveForgotten(slot, startedAt) }.map(_._1)
    val accepted = quotas.filter(QuotaMemory.receive)
    for {
      _ <- delete(over)
      _ <- Future.sequence(accepted.map(write))
    } yield quotas.size + served.size
  }
}
