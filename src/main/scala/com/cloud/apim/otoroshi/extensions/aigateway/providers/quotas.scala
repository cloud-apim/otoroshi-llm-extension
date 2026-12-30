package com.cloud.apim.otoroshi.extensions.aigateway.providers

import org.apache.pekko.http.scaladsl.model.Uri
import otoroshi.env.Env
import otoroshi.events.{AlertEvent, Alerts}
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.{JsValue, Json}
import play.api.libs.ws.WSResponse

import java.util.concurrent.atomic.AtomicLong
import scala.collection.concurrent.TrieMap
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Success

/**
 * Two very different things hide behind "the provider refused my call":
 *
 *  - being throttled: transient, lasts seconds to minutes, resolves on its own, and the provider usually tells
 *    us when to come back. Nothing to do but wait, and probing it would only add load to something already
 *    rate limited.
 *  - running out of credit: persistent, every single call fails until a human tops the account up. Waiting
 *    achieves nothing, and it is worth finding out before the users do.
 *
 * They are tracked as the same kind of episode but never conflated: the kind drives which alert is raised and,
 * later, what the routing should do about it.
 */
sealed trait QuotaIncidentKind {
  def name: String
  def transient: Boolean
}

object QuotaIncidentKind {

  case object Throttled extends QuotaIncidentKind {
    def name: String = "throttled"
    def transient: Boolean = true
  }

  case object CreditExhausted extends QuotaIncidentKind {
    def name: String = "credit_exhausted"
    def transient: Boolean = false
  }

  val all: Seq[QuotaIncidentKind] = Seq(Throttled, CreditExhausted)
  def fromName(name: String): Option[QuotaIncidentKind] = all.find(_.name == name)
}

// `presumed` when the status alone leaves a doubt on the kind, and the body that would settle it was not read
case class QuotaIncident(kind: QuotaIncidentKind, status: Int, reason: String, presumed: Boolean = false)

case class QuotaEpisode(
  providerKind: String,
  endpoint: String,
  kind: QuotaIncidentKind,
  status: Int,
  reason: String,
  startedAt: Long,
  hits: AtomicLong,
  // when the provider told us to come back, from Retry-After or a rate limit reset header
  retryAt: Option[Long],
  // every provider entity observed being refused on this account, so the routing can ask about one of them
  providerIds: Set[String],
  // those of them served since on another account of theirs (a provider can use several tokens in turn)
  servedElsewhere: Set[String],
  lastRefusalAt: Long,
) {
  def durationMs: Long = System.currentTimeMillis() - startedAt
  // whether this incident is a reason not to use the provider: one that is served on another account can be
  def holds(providerId: String): Boolean = providerIds.contains(providerId) && !servedElsewhere.contains(providerId)
  def json: JsValue = Json.obj(
    "provider_kind" -> providerKind,
    "endpoint" -> endpoint,
    "kind" -> kind.name,
    "transient" -> kind.transient,
    "status" -> status,
    "reason" -> reason,
    "started_at" -> startedAt,
    "refused_calls" -> hits.get(),
    "provider_ids" -> providerIds,
  ).asObject.applyOnWithOpt(retryAt) {
    case (obj, at) => obj ++ Json.obj("retry_at" -> at, "retry_in_ms" -> (at - System.currentTimeMillis()))
  }
}

/**
 * What the refusals of some providers say, where the general rules read them wrong. Only the providers named here are
 * read this way.
 */
object QuotaDialects {

  private def is(providerKind: String, name: String): Boolean = providerKind.toLowerCase == name

  def classify(providerKind: String, status: Int, body: => Option[String]): Option[QuotaIncident] = {
    def throttled(when: String => Boolean): Option[QuotaIncident] =
      body.filter(b => when(b.toLowerCase)).map(_ => QuotaIncident(QuotaIncidentKind.Throttled, status, "rate limit exceeded"))
    // a rate limit of Groq ends with a link to its billing page
    if (is(providerKind, "groq")) throttled(b => b.contains("rate limit reached") || b.contains("rate_limit_exceeded"))
    // Google tells every quota, the ones of a minute included, to check the plan and the billing details: the quota it
    // names, or the wait it gives, is a limit that starts again
    else if (is(providerKind, "gemini")) throttled(b => b.contains("quotaid") || b.contains("retrydelay"))
    else None
  }

  /** the headers of a refusal, with the date of OpenRouter: in ms since the epoch, in a header of its own */
  def headers(providerKind: String, header: String => Option[String]): String => Option[String] =
    if (!is(providerKind, "openrouter")) header
    else name => header(name).orElse {
      if (name != "Retry-After") None
      else header("X-RateLimit-Reset").flatMap(_.trim.toLongOption).map(at => at - System.currentTimeMillis()).filter(_ > 0L).map(ms => ((ms + 999L) / 1000L).toString)
    }

  // the end of the errors of Google is where their quota and their wait are
  def bodySize(providerKind: String): Int = if (is(providerKind, "gemini")) 16 * 1024 else 2048

  // ---- what the memory of the quotas reads in a body (`QuotaMemory`)

  private val dayWords = java.util.regex.Pattern.compile("(?i)per[ _-]?day|\\bdaily\\b|\\b(rpd|tpd)\\b|\\bneurons\\b|for today")
  private val monthWords = java.util.regex.Pattern.compile("(?i)per[ _-]?month|\\bmonthly\\b|this month")
  def periodOf(body: String): Option[String] =
    if (dayWords.matcher(body).find()) Some("day") else if (monthWords.matcher(body).find()) Some("month") else None

  private val waits = Seq(
    """(?i)"?retry_?-?delay"?\s*:\s*"?([0-9.]+(?:ms|s|m|h)?(?:[0-9.]+(?:ms|s|m))*)""".r,
    """(?i)(?:try again|retry) (?:in|after) ([0-9.]+ ?(?:milliseconds|ms|seconds?|s|minutes?|m|hours?|h)\b(?: ?[0-9.]+ ?(?:ms|s|m)\b)*|(?:[0-9.]+(?:ms|h|m|s))+)""".r,
  )
  /** the wait written in a body: `"retryDelay": "17s"`, `try again in 1m26.4s` */
  def waitOf(body: String): Option[Long] = waits.view.flatMap(_.findFirstMatchIn(body)).map(_.group(1)).flatMap { raw =>
    ProviderQuotas.parseDuration(raw.toLowerCase.replace(" ", "").replaceAll("milliseconds?", "ms").replaceAll("seconds?", "s").replaceAll("minutes?", "m").replaceAll("hours?", "h"))
  }.headOption.filter(_ > 0L)

  // the quota of a day of Google comes with the wait of the one of a minute
  def misleadingWait(body: String): Boolean = body.toLowerCase.contains("retrydelay") && periodOf(body).isDefined

  private val busyWords = """(?i)"code"\s*:\s*3040\b|capacity temporarily exceeded""".r
  /** the servers of Cloudflare are full for a moment: the quota of the account has nothing to do with it */
  def busy(body: String): Boolean = busyWords.findFirstIn(body).isDefined

  private val upstreamWords = """(?i)"provider_name"\s*:|rate-limited upstream""".r
  /** a provider behind OpenRouter refused the call: the other models of the account are fine */
  def upstream(body: String): Boolean = upstreamWords.findFirstIn(body).isDefined

  /** whether a refusal says nothing of when to come back */
  def silent(err: JsValue, body: String): Boolean = err.select("retry_after").asOptString.isEmpty && waitOf(body).isEmpty && periodOf(body).isEmpty
}

object ProviderQuotas {

  val throttledAlert = "LLMProviderQuotaExceededAlert"
  val creditExhaustedAlert = "LLMProviderCreditExhaustedAlert"
  val recoveredAlert = "LLMProviderQuotaRecoveredAlert"

  // how long a provider with no credit left is skipped before one call is let through to check for a top up
  val creditExhaustedBackoffMs: Long = 5 * 60 * 1000L

  // a body saying this means the account has no money left, whatever the status code carrying it. OpenAI
  // notably answers 429 with an `insufficient_quota` code when the credit is gone, which is NOT throttling.
  private val creditWords = Seq("insufficient_quota", "insufficient quota", "out of credit", "no credit", "credit balance", "billing", "payment", "exceeded your current quota", "top up", "recharge")
  // a body saying this means a quota problem, used to tell a quota 403 from a credentials 403
  private val quotaWords = Seq("quota", "rate limit", "rate_limit", "ratelimit", "too many requests", "exceeded")

  // A quota is the one of an account: a credential of a provider kind on an endpoint. The providers sharing a
  // credential share the episode, so one incident is one alert, and two accounts of the same endpoint never see the
  // incidents of each other. The credential is only kept hashed, and only here: it is not part of the episode, which
  // goes out in the alerts and in the admin api
  private final case class Account(providerKind: String, endpoint: String, credential: String)

  private object Account {
    // what the clients are given, or make up, when no token is configured
    private val noToken = Set("", "xxx", "token")
    def of(providerKind: String, url: String, credential: String): Account =
      new Account(providerKind, endpointOf(url), if (noToken.contains(credential)) "" else credential.sha256)
  }

  private val episodes = new TrieMap[Account, QuotaEpisode]()

  private def latest(matches: (Account, QuotaEpisode) => Boolean): Option[QuotaEpisode] =
    episodes.iterator.collect { case (account, episode) if matches(account, episode) => episode }.maxByOption(_.lastRefusalAt)

  def all: Seq[QuotaEpisode] = episodes.values.toSeq
  // each of them answers the latest incident when there are several: one per account
  def episodeFor(providerKind: String, endpoint: String): Option[QuotaEpisode] =
    latest((account, _) => account.providerKind == providerKind && account.endpoint == endpoint)
  def episodeForProvider(providerId: String): Option[QuotaEpisode] = latest((_, episode) => episode.holds(providerId))
  def episodeForProvider(providerId: String, endpoint: String): Option[QuotaEpisode] =
    latest((account, episode) => account.endpoint == endpoint && episode.holds(providerId))
  def reset(): Unit = episodes.clear()

  /** The credential of an api whose headers can be configured: the token, and the headers written without it. A key
    * written as is, or an organization, tells an account from another too. */
  def credentialOf(token: String, headers: Map[String, String]): String = {
    val others = headers.toSeq.filterNot { case (_, value) => value.contains("{api_key}") || value.contains("{token}") }
    if (others.isEmpty) token else (token +: others.sorted.map { case (name, value) => s"${name}: ${value}" }).mkString("\n")
  }

  /** the stable part of a call url, where the quota of an account is. The port is part of it, otherwise two local
    * providers would be conflated. */
  def endpointOf(url: String): String = {
    scala.util.Try {
      val uri = Uri(url)
      s"${uri.scheme}://${uri.authority}"
    }.filter(_.nonEmpty).getOrElse(url)
  }

  private def mentions(body: String, words: Seq[String]): Boolean = {
    val lower = body.toLowerCase
    words.exists(lower.contains)
  }

  /**
   * 402 always means the account ran out of credit. 429 is the standard throttling answer, unless the body says
   * the credit is gone. 403 is only a quota problem when the body says so, otherwise it is a plain credentials
   * failure and must not raise anything. A 429 without a body, the one of a streamed call, is presumed to be throttling.
   */
  def classify(providerKind: String, status: Int, body: => Option[String]): Option[QuotaIncident] =
    (if (status == 429) QuotaDialects.classify(providerKind, status, body) else None).orElse(classify(status, body))

  def classify(status: Int, body: => Option[String]): Option[QuotaIncident] = status match {
    case 402 => QuotaIncident(QuotaIncidentKind.CreditExhausted, status, "out of credits").some
    case 429 if body.exists(mentions(_, creditWords)) =>
      QuotaIncident(QuotaIncidentKind.CreditExhausted, status, "quota exhausted for the account").some
    case 429 => QuotaIncident(QuotaIncidentKind.Throttled, status, "rate limit exceeded", presumed = body.isEmpty).some
    case 403 if body.exists(mentions(_, creditWords)) =>
      QuotaIncident(QuotaIncidentKind.CreditExhausted, status, "out of credits").some
    case 403 if body.exists(mentions(_, quotaWords)) =>
      QuotaIncident(QuotaIncidentKind.Throttled, status, "quota exceeded").some
    case _ => None
  }

  /**
   * When to come back, as told by the provider. `Retry-After` is either a number of seconds or an HTTP date;
   * OpenAI-style reset headers use durations like `6m0s` or `1.5s`.
   */
  def retryAtFrom(header: String => Option[String], now: Long): Option[Long] = {
    def fromRetryAfter(raw: String): Option[Long] = {
      raw.trim.toLongOption.map(seconds => now + (seconds * 1000L)).orElse {
        scala.util.Try(org.joda.time.format.DateTimeFormat.forPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'")
          .withZoneUTC().withLocale(java.util.Locale.ENGLISH).parseDateTime(raw.trim).getMillis).toOption
      }
    }
    header("Retry-After").flatMap(fromRetryAfter)
      .orElse(header("x-ratelimit-reset-requests").flatMap(parseDuration).map(now + _))
      .orElse(header("x-ratelimit-reset-tokens").flatMap(parseDuration).map(now + _))
      .filter(_ > now)
  }

  /** `6m0s`, `1.5s`, `250ms` or a bare number of seconds */
  def parseDuration(raw: String): Option[Long] = {
    val value = raw.trim.toLowerCase
    if (value.isEmpty) None
    else value.toDoubleOption.map(seconds => (seconds * 1000).toLong).orElse {
      val pattern = """(\d+(?:\.\d+)?)(ms|s|m|h)""".r
      val matches = pattern.findAllMatchIn(value).toSeq
      if (matches.isEmpty) None else Some(matches.map { m =>
        val amount = m.group(1).toDouble
        m.group(2) match {
          case "ms" => amount
          case "s" => amount * 1000
          case "m" => amount * 60000
          case _ => amount * 3600000 // "h", the only other unit the pattern accepts
        }
      }.sum.toLong)
    }
  }

  private def alertsEnabled(using env: Env): Boolean = {
    env.adminExtensions.extension[AiExtension].forall(_.quotaAlertsEnabled)
  }

  /**
   * Records the outcome of one provider call or probe. `body` is a thunk and is only forced for the statuses
   * that need it, so a streamed response - whose body must never be consumed here - can safely pass None.
   * `credential` is what the call was authenticated with: the account whose quota it says something about.
   */
  def record(
    providerKind: String,
    url: String,
    status: Int,
    body: => Option[String],
    header: String => Option[String] = _ => None,
    providerId: Option[String] = None,
    credential: String = "",
  )(using env: Env): Unit = {
    val account = Account.of(providerKind, url, credential)
    classify(providerKind, status, body) match {
      case Some(incident) => open(account, incident, QuotaDialects.headers(providerKind, header), providerId)
      // only a call that actually bills proves the account is healthy again: a models listing answers 200 on
      // an account with no credit left, and letting it close the episode would clear a real incident and
      // announce a recovery that did not happen
      case None if status > 199 && status < 400 && billable(url) =>
        close(account)
        providerId.foreach(release(_, account))
      // any other error (500, timeouts, credentials failures) says nothing about quotas: leave the episode as is
      case None => ()
    }
  }

  // metadata endpoints: reachable and authenticated, but free, so their success proves nothing about credit.
  // A quota refusal on them is still meaningful and still opens an episode.
  private val freeEndpointSuffixes = Seq("models", "tags", "count_tokens", "tokenize")

  def billable(url: String): Boolean = {
    val path = scala.util.Try(Uri(url).path.toString()).getOrElse(url)
    val lastSegment = path.split('/').filter(_.nonEmpty).lastOption.map(_.toLowerCase).getOrElse("")
    !freeEndpointSuffixes.contains(lastSegment)
  }

  private def open(account: Account, incident: QuotaIncident, header: String => Option[String], providerId: Option[String])(using env: Env): Unit = {
    import account.{endpoint, providerKind}
    val now = System.currentTimeMillis()
    val fresh = QuotaEpisode(
      providerKind = providerKind,
      endpoint = endpoint,
      kind = incident.kind,
      status = incident.status,
      reason = incident.reason,
      startedAt = now,
      hits = new AtomicLong(1L),
      retryAt = retryAtFrom(header, now),
      providerIds = providerId.toSet,
      servedElsewhere = Set.empty,
      lastRefusalAt = now,
    )
    episodes.putIfAbsent(account, fresh) match {
      case None => {
        AiExtension.logger.warn(s"provider '${providerKind}' on ${endpoint} is refusing calls: ${incident.reason} (HTTP ${incident.status})")
        if (alertsEnabled) {
          val alert = if (incident.kind == QuotaIncidentKind.CreditExhausted) creditExhaustedAlert else throttledAlert
          Alerts.send(AlertEvent.generic(alert, providerKind, endpoint)(fresh.json.asObject))
        }
      }
      case Some(existing) => {
        existing.hits.incrementAndGet()
        // a throttling episode that turns out to be a credit problem must be re-qualified: it stops being
        // something we can wait out, and deserves the louder alert
        val escalates = existing.kind == QuotaIncidentKind.Throttled && incident.kind == QuotaIncidentKind.CreditExhausted
        // the other way around, only a refusal that says so tells that an empty account is now merely throttled: one
        // more refusal that was not read is what an empty account answers too, it changes nothing of what is known
        val unsure = existing.kind == QuotaIncidentKind.CreditExhausted && incident.presumed
        val qualified = if (unsure) existing else existing.copy(
          kind = incident.kind,
          status = incident.status,
          reason = incident.reason,
          retryAt = retryAtFrom(header, now).orElse(existing.retryAt),
        )
        val refused = qualified.copy(
          providerIds = existing.providerIds ++ providerId.toSet,
          servedElsewhere = existing.servedElsewhere -- providerId.toSet,
          lastRefusalAt = now,
        )
        episodes.update(account, refused)
        if (escalates) {
          AiExtension.logger.warn(s"provider '${providerKind}' on ${endpoint} is not throttled but out of credits")
          if (alertsEnabled) Alerts.send(AlertEvent.generic(creditExhaustedAlert, providerKind, endpoint)(refused.json.asObject))
        }
      }
    }
  }

  /**
   * A provider was just served on an account, its incidents on other ones may be no reason to leave it aside any more:
   *
   *  - on a server it does not call any more (its url or its kind was changed), it leaves the incident. A provider
   *    that calls several servers keeps the incidents of the others: one target that serves says nothing about another.
   *  - on the same server, with another token: a provider with several tokens uses them in turn, the refused one will be
   *    used again, so the incident goes on without holding the provider. With a single token, the refused one was
   *    replaced: the provider leaves the incident.
   *
   * An incident no provider is left in is over.
   */
  private def release(providerId: String, served: Account)(using env: Env): Unit = {
    lazy val provider = env.adminExtensions.extension[AiExtension].flatMap(ext => ModelEntityTypes.find(ext, providerId))
    episodes.foreach {
      case (account, episode) if account != served && episode.providerIds.contains(providerId) =>
        val sameServer = account.providerKind == served.providerKind && account.endpoint == served.endpoint
        if (sameServer && !provider.exists(hasSingleToken)) {
          episodes.updateWith(account)(_.map(e => e.copy(servedElsewhere = e.servedElsewhere + providerId)))
        } else if (sameServer || provider.exists(p => !calls(p, account, served))) {
          if (episode.providerIds.size == 1) close(account)
          else episodes.updateWith(account)(_.map(e => e.copy(providerIds = e.providerIds - providerId)))
        }
      case _ => ()
    }
  }

  private def hasSingleToken(provider: ModelEntity): Boolean =
    !provider.connection.select("token").asOpt[String].exists(_.contains(","))

  /** whether a provider that was just served by a server also calls the one of another account */
  private def calls(provider: ModelEntity, account: Account, served: Account): Boolean = {
    // one server per model, under the same domain
    def oneServerPerModel = provider.provider.toLowerCase == "ovh-ai-endpoints"
    account.providerKind == served.providerKind &&
      (oneServerPerModel || ProviderTargets.of(provider).exists(_.endpoint == account.endpoint))
  }

  private def close(account: Account)(using env: Env): Unit = {
    import account.{endpoint, providerKind}
    episodes.remove(account).foreach { episode =>
      AiExtension.logger.info(s"provider '${providerKind}' on ${endpoint} serves again after ${episode.durationMs}ms and ${episode.hits.get()} refused calls")
      if (alertsEnabled) {
        Alerts.send(AlertEvent.generic(recoveredAlert, providerKind, endpoint)(
          episode.json.asObject ++ Json.obj("duration_ms" -> episode.durationMs)
        ))
      }
    }
  }
}

extension (f: Future[WSResponse]) {

  /** for materialized responses: the body can be read, so the incident can be qualified precisely */
  def observeQuotas(providerKind: String, url: String, credential: String, providerId: Option[String])(using ec: ExecutionContext, env: Env): Future[WSResponse] = {
    f.andThen {
      case Success(resp) => ProviderQuotas.record(providerKind, url, resp.status, Option(resp.body).map(_.take(QuotaDialects.bodySize(providerKind))), name => resp.header(name), providerId, credential)
    }
  }

  /** for streamed responses: the body belongs to the stream and must not be consumed here, headers are fine */
  def observeStreamQuotas(providerKind: String, url: String, credential: String, providerId: Option[String])(using ec: ExecutionContext, env: Env): Future[WSResponse] = {
    f.andThen {
      case Success(resp) => ProviderQuotas.record(providerKind, url, resp.status, None, name => resp.header(name), providerId, credential)
    }
  }
}
