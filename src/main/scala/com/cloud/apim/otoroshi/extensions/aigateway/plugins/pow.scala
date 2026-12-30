package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.cluster.Cluster
import otoroshi.env.Env
import otoroshi.gateway.Retry
import otoroshi.models.{ApiKey, IpFiltering}
import otoroshi.next.extensions.*
import otoroshi.next.plugins.api.*
import otoroshi.utils.http.Implicits.*
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import play.api.libs.ws.WSAuthScheme
import play.api.libs.ws.WSBodyWritables.given
import play.api.mvc.*

import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import scala.concurrent.*
import scala.concurrent.duration.*
import scala.util.{Failure, Random, Success, Try}
import org.apache.pekko.actor.Scheduler

case class PowConfig(
  difficulty: Int = 8,
  tokenTtlSeconds: Int = 300,
  challengeTtlSeconds: Int = 120,
  cookieName: String = "oto_llm_pow",
  cookieDomain: Option[String] = None,
  cookiePath: String = "/",
  cookieSameSite: String = "Lax",
  bindIp: Boolean = true,
  bindUa: Boolean = true,
  secret: Option[String] = None,
  allowedIps: Seq[String] = Seq.empty,
  blockedIps: Seq[String] = Seq.empty,
  allowedUserAgents: Seq[String] = Seq.empty,
  blockedUserAgents: Seq[String] = Seq.empty,
  allowedHeaders: Map[String, String] = Map.empty,
  blockedHeaders: Map[String, String] = Map.empty,
  shareCookie: Boolean = false,
) extends NgPluginConfig {
  
  override def json: JsValue = PowConfig.format.writes(this)

  private def matchesIp(patterns: Seq[String], ip: String): Boolean = patterns.exists { pattern =>
    if (pattern.contains("/")) IpFiltering.cidr(pattern).contains(ip) else otoroshi.utils.RegexPool(pattern).matches(ip)
  }

  private def matchesUserAgent(patterns: Seq[String], ua: String): Boolean = patterns.exists(pattern => otoroshi.utils.RegexPool(pattern).matches(ua))

  private def matchesHeader(patterns: Map[String, String], req: RequestHeader): Boolean = patterns.exists {
    case (key, pattern) => req.headers.getAll(key).exists(value => otoroshi.utils.RegexPool(pattern).matches(value))
  }

  def isIpBypassed(ip: String): Boolean = matchesIp(allowedIps, ip)

  def isUserAgentBypassed(ua: String): Boolean = matchesUserAgent(allowedUserAgents, ua)

  def isHeaderBypassed(req: RequestHeader)(using env: Env): Boolean = matchesHeader(allowedHeaders, req)

  def isBypassed(req: RequestHeader)(using env: Env): Boolean = {
    isIpBypassed(req.theIpAddress) && isUserAgentBypassed(req.theUserAgent) && isHeaderBypassed(req)
  }

  /** refused whatever it solved and whatever allows it: one of the blocked lists is enough */
  def isBlocked(req: RequestHeader)(using env: Env): Boolean = {
    matchesIp(blockedIps, req.theIpAddress) || matchesUserAgent(blockedUserAgents, req.theUserAgent) || matchesHeader(blockedHeaders, req)
  }

  /** signs the challenges and the cookies */
  def signingSecret(using env: Env): String = secret.getOrElse(env.otoroshiSecret)

  /** signs the cookies of a route: they are good for this route only, unless it shares them */
  def cookieSecret(routeId: String)(using env: Env): String = if (shareCookie) signingSecret else Pow.routeSecret(routeId, signingSecret)
}

object PowConfig {
  // the former default value of the secret, read as no secret: the one of otoroshi is used
  private val formerDefaultSecret = "veryveryverysecretysecret"

  val default = PowConfig()
  val format: Format[PowConfig] = new Format[PowConfig] {

    override def reads(json: JsValue): JsResult[PowConfig] = Try {
        PowConfig(
          difficulty = json.select("difficulty").asOptInt.getOrElse(8),
          tokenTtlSeconds = json.select("token_ttl_seconds").asOptInt.getOrElse(300),
          challengeTtlSeconds = json.select("challenge_ttl_seconds").asOptInt.getOrElse(120),
          cookieName = json.select("cookie_name").asOptString.getOrElse("oto_llm_pow"),
          cookieDomain = json.select("cookie_domain").asOptString,
          cookiePath = json.select("cookie_path").asOptString.getOrElse("/"),
          cookieSameSite = json.select("cookie_same_site").asOptString.getOrElse("Lax"),
          bindIp = json.select("bind_ip").asOptBoolean.getOrElse(true),
          bindUa = json.select("bind_ua").asOptBoolean.getOrElse(true),
          secret = json.select("secret").asOptString.filterNot(s => s.isBlank || s == formerDefaultSecret),
          allowedIps = json.select("allowed_ips").asOpt[Seq[String]].getOrElse(Seq.empty),
          blockedIps = json.select("blocked_ips").asOpt[Seq[String]].getOrElse(Seq.empty),
          allowedUserAgents = json.select("allowed_user_agents").asOpt[Seq[String]].getOrElse(Seq.empty),
          blockedUserAgents = json.select("blocked_user_agents").asOpt[Seq[String]].getOrElse(Seq.empty),
          allowedHeaders = json.select("allowed_headers").asOpt[Map[String, String]].getOrElse(Map.empty),
          blockedHeaders = json.select("blocked_headers").asOpt[Map[String, String]].getOrElse(Map.empty),
          shareCookie = json.select("share_cookie").asOptBoolean.getOrElse(false),
        )
    } match {
      case Success(value) => JsSuccess(value)
      case Failure(exception) => JsError(exception.getMessage)
    }
    

    override def writes(o: PowConfig): JsValue = Json.obj(
      "difficulty" -> o.difficulty,
      "token_ttl_seconds" -> o.tokenTtlSeconds,
      "challenge_ttl_seconds" -> o.challengeTtlSeconds,
      "cookie_name" -> o.cookieName,
      "cookie_domain" -> o.cookieDomain,
      "cookie_path" -> o.cookiePath,
      "cookie_same_site" -> o.cookieSameSite,
      "bind_ip" -> o.bindIp,
      "bind_ua" -> o.bindUa,
      "secret" -> o.secret,
      "allowed_ips" -> o.allowedIps,
      "blocked_ips" -> o.blockedIps,
      "allowed_user_agents" -> o.allowedUserAgents,
      "blocked_user_agents" -> o.blockedUserAgents,
      "allowed_headers" -> o.allowedHeaders,
      "blocked_headers" -> o.blockedHeaders,
      "share_cookie" -> o.shareCookie,
    )
  }
  val configFlow = Seq(
    "difficulty",
    "token_ttl_seconds",
    "challenge_ttl_seconds",
    "cookie_name",
    "cookie_domain",
    "cookie_path",
    "cookie_same_site",
    "share_cookie",
    "bind_ip",
    "bind_ua",
    "secret",
    "allowed_ips",
    "blocked_ips",
    "allowed_user_agents",
    "blocked_user_agents",
    "allowed_headers",
    "blocked_headers",
  )
  val configSchema = Some(Json.obj(
    "difficulty" -> Json.obj(
      "type" -> "number",
      "label" -> "Difficulty",
      "suffix" -> "bits",
    ),
    "token_ttl_seconds" -> Json.obj(
      "type" -> "number",
      "label" -> "Cookie TTL",
      "suffix" -> "seconds",
    ),
    "challenge_ttl_seconds" -> Json.obj(
      "type" -> "number",
      "label" -> "Challenge TTL",
      "suffix" -> "seconds",
    ),
    "cookie_name" -> Json.obj(
      "type" -> "string",
      "label" -> "Cookie name",
    ),
    "cookie_domain" -> Json.obj(
      "type" -> "string",
      "label" -> "Cookie domain",
    ),
    "cookie_path" -> Json.obj(
      "type" -> "string",
      "label" -> "Cookie path",
    ),
    "share_cookie" -> Json.obj(
      "type" -> "bool",
      "label" -> "Share cookie",
      "help" -> "The cookie is good for the other routes that share it too, when they have the same secret",
    ),
    "secret" -> Json.obj(
      "type" -> "string",
      "label" -> "Cookie signing secret",
      "props" -> Json.obj(
        "placeholder" -> "If none, using otoroshi secret"
      )
    ),
    "bind_ip" -> Json.obj(
      "type" -> "bool",
      "label" -> "Include client IP",
    ),
    "bind_ua" -> Json.obj(
      "type" -> "bool",
      "label" -> "Include user-agent",
    ),
    "allowed_ips" -> Json.obj(
      "type" -> "array",
      "label" -> "Allowed IPs",
    ),
    "blocked_ips" -> Json.obj(
      "type" -> "array",
      "label" -> "Blocked IPs",
    ),
    "allowed_user_agents" -> Json.obj(
      "type" -> "array",
      "label" -> "Allowed User Agents",
    ),
    "blocked_user_agents" -> Json.obj(
      "type" -> "array",
      "label" -> "Blocked User Agents",
    ),
    "allowed_headers" -> Json.obj(
      "type" -> "object",
      "label" -> "Allowed Headers",
    ),
    "blocked_headers" -> Json.obj(
      "type" -> "object",
      "label" -> "Blocked Headers",
    ),
    "cookie_same_site" -> Json.obj(
      "type" -> "select",
      "label" -> "Cookie Same Site",
      "props" -> Json.obj(
        "options" -> Json.arr(
          Json.obj("label" -> "LAX", "value" -> "lax"),
          Json.obj("label" -> "Strict", "value"   -> "strict"),
          Json.obj("label" -> "None", "value"   -> "none"),
        )
      )
    ),
  ))
}

object Pow {
  private def sha256(bytes: Array[Byte]): Array[Byte] = {
    val md = MessageDigest.getInstance("SHA-256")
    md.digest(bytes)
  }

  def sha256Hex(str: String): String =
    sha256(str.getBytes("UTF-8")).map("%02x".format(_)).mkString

  def leadingZeroBits(hexHash: String): Int = {
    val zeros = hexHash.takeWhile(_ == '0').length
    // a digit is 4 bits, `numberOfLeadingZeros` counts them on 32
    zeros * 4 + hexHash.lift(zeros).map(c => Integer.numberOfLeadingZeros(Integer.parseInt(c.toString, 16)) - 28).getOrElse(0)
  }

  private def hmacSha256(data: String, secret: String): String = {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(secret.getBytes("UTF-8"), "HmacSHA256"))
    mac.doFinal(data.getBytes("UTF-8")).map("%02x".format(_)).mkString
  }

  // the key a route signs its cookies with
  def routeSecret(routeId: String, secret: String): String = hmacSha256(s"pow-cookie:$routeId", secret)

  case class PowToken(exp: Long, ip: Option[String], ua: Option[String])
  object PowToken {
    given f: OFormat[PowToken] = Json.format[PowToken]
  }

  /** What a visitor has to solve. It holds everything needed to check the answer and is signed for the route that gave
    * it, so that nothing is kept for the visitors that never answer: `id.issuedAt.difficulty.signature`. */
  case class PowChallenge(id: String, issuedAt: Long, difficulty: Int) {
    // the prefix keeps the signature of a challenge apart from the one of a cookie, made with the same secret
    private def signature(routeId: String, secret: String): String = hmacSha256(s"pow-challenge:$routeId:$id:$issuedAt:$difficulty", secret)
    def sign(routeId: String, secret: String): String = s"$id.$issuedAt.$difficulty.${signature(routeId, secret)}"
    def isSignedBy(sig: String, routeId: String, secret: String): Boolean =
      MessageDigest.isEqual(signature(routeId, secret).getBytes("UTF-8"), sig.getBytes("UTF-8"))
    /** the seconds this challenge can still be answered for */
    def timeLeft(ttlSeconds: Int): Long = issuedAt + ttlSeconds - Instant.now().getEpochSecond
  }

  object PowChallenge {
    def create(difficulty: Int): PowChallenge = PowChallenge(Random.alphanumeric.take(16).mkString, Instant.now().getEpochSecond, difficulty)
    /** the challenge of a text, when this route signed it */
    def verify(raw: String, routeId: String, secret: String): Option[PowChallenge] = raw.split("\\.", -1) match {
      case Array(id, issuedAt, difficulty, sig) =>
        for {
          at        <- issuedAt.toLongOption
          diff      <- difficulty.toIntOption
          challenge  = PowChallenge(id, at, diff)
          if challenge.isSignedBy(sig, routeId, secret)
        } yield challenge
      case _ => None
    }
  }

  def signToken(tok: PowToken, secret: String): String = {
    val payload = Base64.getUrlEncoder.withoutPadding().encodeToString(Json.stringify(Json.toJson(tok)).getBytes("UTF-8"))
    val sig = hmacSha256(payload, secret)
    s"$payload.$sig"
  }

  def verifyToken(raw: String, secret: String, ip: Option[String], ua: Option[String]): Boolean = {
    raw.split("\\.") match {
      case Array(payload, sig) =>
        val expected = hmacSha256(payload, secret)
        if (!MessageDigest.isEqual(expected.getBytes("UTF-8"), sig.getBytes("UTF-8"))) return false
        val json = new String(Base64.getUrlDecoder.decode(payload), "UTF-8")
        val tok  = Json.parse(json).as[PowToken]
        if (Instant.now().getEpochSecond > tok.exp) return false
        if (tok.ip.exists(_ != ip.getOrElse(""))) return false
        if (tok.ua.exists(_ != ua.getOrElse(""))) return false
        true
      case _ => false
    }
  }
}

object ProofOfWorkPlugin {

  private val counter = new AtomicInteger(0)

  private def prefixKey(using env: Env) = s"${env.storageRoot}:extensions:${AiExtension.id.cleanup}:pow_challenge_tokens:"

  private def otoroshiUrl(env: Env): String = {
    val config = env.clusterConfig
    val count = counter.incrementAndGet() % (if (config.leader.urls.nonEmpty) config.leader.urls.size else 1)
    config.leader.urls.zipWithIndex.find(t => t._2 == count).map(_._1).getOrElse(config.leader.urls.head)
  }

  // POST /api/extensions/cloud-apim/extensions/ai-extension/pow-challenges/:key
  def handlePowChallengeCreate(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]])(using env: Env): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given mat: Materializer = env.otoroshiMaterializer
    ctx.named("key") match {
      case None => Results.BadRequest(Json.obj("error" -> "no key found")).vfuture
      case Some(challengeId) => {
        body match {
          case None => Results.BadRequest(Json.obj("error" -> "no body found")).vfuture
          case Some(body) => body.runFold(ByteString.empty)(_ ++ _).flatMap { body =>
            val bodyJson = body.utf8String.parseJson
            val challenge = bodyJson.select("challenge").asObject
            val conf = PowConfig.format.reads(bodyJson.select("conf").asObject).get
            setChallenge(challengeId, challenge, conf)(using env, ec).map { _ =>
              Results.NoContent
            }
          }
        }
      }
    }
  }

  // GET /api/extensions/cloud-apim/extensions/ai-extension/pow-challenges/:key
  def handlePowChallengeRead(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]])(using env: Env): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    ctx.named("key") match {
      case None => Results.BadRequest(Json.obj("error" -> "no key found")).vfuture
      case Some(challengeId) => {
        getChallenge(challengeId, PowConfig.default)(using env, ec).map {
          case Some(challenge) => Results.Ok(challenge)
          case None => Results.NotFound(Json.obj("error" -> "challenge not found"))
        }
      }
    }
  }

  // DELETE /api/extensions/cloud-apim/extensions/ai-extension/pow-challenges/:key
  def handlePowChallengeDelete(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]])(using env: Env): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    ctx.named("key") match {
      case None => Results.BadRequest(Json.obj("error" -> "no key found")).vfuture
      case Some(challengeId) => {
        deleteChallenge(challengeId)(using env, ec).map { _ =>
          Results.NoContent
        }
      }
    }
  }

  def callLeaderChallengeRead(challengeId: String)(using env: Env, ec: ExecutionContext): Future[Option[JsObject]] = {
    val config = env.clusterConfig
    given sc: Scheduler = env.otoroshiScheduler
    Retry
      .retry(
        times = config.worker.retries,
        delay = config.retryDelay,
        factor = config.retryFactor,
        ctx = "leader-read-challenge-token"
      ) { _ =>
        if (Cluster.logger.isDebugEnabled)
          Cluster.logger.debug(s"Reading challenge $challengeId from Otoroshi leader cluster")
        env.MtlsWs
          .url(
            otoroshiUrl(env) + s"/api/extensions/cloud-apim/extensions/ai-extension/pow-challenges/${challengeId}",
            config.mtlsConfig
          )
          .withHttpHeaders(
            "Host"                                             -> config.leader.host,
          )
          .withAuth(config.leader.clientId, config.leader.clientSecret, WSAuthScheme.BASIC)
          .withRequestTimeout(Duration(config.worker.timeout, TimeUnit.MILLISECONDS))
          .withMaybeProxyServer(config.proxy)
          .get()
          .map { resp =>
            if (resp.status == 200) {
              Json.parse(resp.body).asOpt[JsObject]
            } else {
              None
            }
          }
      }
      .recover { case _ =>
        if (Cluster.logger.isDebugEnabled)
          Cluster.logger.debug(
            s"[${env.clusterConfig.mode.name}] Error while reading challenge $challengeId from Otoroshi leader cluster"
          )
        None
      }
  }

  def callLeaderChallengeDelete(challengeId: String)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    val config = env.clusterConfig
    given sc: Scheduler = env.otoroshiScheduler
    Retry
      .retry(
        times = config.worker.retries,
        delay = config.retryDelay,
        factor = config.retryFactor,
        ctx = "leader-delete-challenge-token"
      ) { _ =>
        if (Cluster.logger.isDebugEnabled)
          Cluster.logger.debug(s"Deleting challenge $challengeId from Otoroshi leader cluster")
        env.MtlsWs
          .url(
            otoroshiUrl(env) + s"/api/extensions/cloud-apim/extensions/ai-extension/pow-challenges/${challengeId}",
            config.mtlsConfig
          )
          .withHttpHeaders(
            "Host"                                             -> config.leader.host,
          )
          .withAuth(config.leader.clientId, config.leader.clientSecret, WSAuthScheme.BASIC)
          .withRequestTimeout(Duration(config.worker.timeout, TimeUnit.MILLISECONDS))
          .withMaybeProxyServer(config.proxy)
          .delete()
          .map { _ =>
            ()
          }
      }
      .recover { case _ =>
        if (Cluster.logger.isDebugEnabled)
          Cluster.logger.debug(
            s"[${env.clusterConfig.mode.name}] Error while deleting challenge $challengeId from Otoroshi leader cluster"
          )
      }
  }

  def callLeaderChallengeWrite(challengeId: String, challenge: JsObject, conf: PowConfig)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    val config = env.clusterConfig
    given sc: Scheduler = env.otoroshiScheduler
    Retry
      .retry(
        times = config.worker.retries,
        delay = config.retryDelay,
        factor = config.retryFactor,
        ctx = "leader-push-challeng-token"
      ) { _ =>
        if (Cluster.logger.isDebugEnabled)
          Cluster.logger.debug(s"Pushing challenge $challengeId to Otoroshi leader cluster")
        env.MtlsWs
          .url(
            otoroshiUrl(env) + s"/api/extensions/cloud-apim/extensions/ai-extension/pow-challenges/${challengeId}",
            config.mtlsConfig
          )
          .withHttpHeaders(
            "Host"                                             -> config.leader.host,
          )
          .withAuth(config.leader.clientId, config.leader.clientSecret, WSAuthScheme.BASIC)
          .withRequestTimeout(Duration(config.worker.timeout, TimeUnit.MILLISECONDS))
          .withMaybeProxyServer(config.proxy)
          .post(Json.obj("challenge" -> challenge, "conf" -> conf.json))
          .map { _ =>
            ()
          }
      }
      .recover { case _ =>
        if (Cluster.logger.isDebugEnabled)
          Cluster.logger.debug(
            s"[${env.clusterConfig.mode.name}] Error while pushing challenge $challengeId to Otoroshi leader cluster"
          )
      }
  }

  def getChallenge(challengeId: String, conf: PowConfig)(using env: Env, ec: ExecutionContext): Future[Option[JsObject]] = {
    val key = s"$prefixKey$challengeId"
    env.datastores.rawDataStore.get(key) flatMap {
      case None if env.clusterConfig.mode.isWorker => ProofOfWorkPlugin.callLeaderChallengeRead(challengeId).map { r =>
        r.foreach { challenge =>
          env.datastores.rawDataStore.set(key, challenge.stringify.byteString, Some(conf.challengeTtlSeconds.seconds.toMillis))
        }
        r
      }
      case None => None.vfuture
      case Some(bytestring) => bytestring.utf8String.parseJson.asObject.some.vfuture
    }
  }

  def setChallenge(challengeId: String, challenge: JsObject, conf: PowConfig)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    val key = s"$prefixKey$challengeId"
    env.datastores.rawDataStore.set(key, challenge.stringify.byteString, Some(conf.challengeTtlSeconds.seconds.toMillis)).flatMap {
      case _ if env.clusterConfig.mode.isWorker => ProofOfWorkPlugin.callLeaderChallengeWrite(challengeId, challenge, conf)
      case _ => ().vfuture
    }
  }

  /** Takes a solved challenge, for the time it could still be answered: true the first time only. This is all that is
    * written for a challenge, on the leader too when there is one. */
  def useChallenge(challenge: Pow.PowChallenge, conf: PowConfig)(using env: Env, ec: ExecutionContext): Future[Boolean] = {
    val left = challenge.timeLeft(conf.challengeTtlSeconds).max(1L)
    val used = Json.obj("used" -> true)
    env.datastores.rawDataStore.setnx(s"$prefixKey${challenge.id}", used.stringify.byteString, Some(left.seconds.toMillis)).flatMap {
      case false => false.vfuture
      case true if env.clusterConfig.mode.isWorker =>
        callLeaderChallengeRead(challenge.id).flatMap {
          case Some(_) => false.vfuture
          case None    => callLeaderChallengeWrite(challenge.id, used, PowConfig(challengeTtlSeconds = left.toInt)).map(_ => true)
        }
      case true => true.vfuture
    }
  }

  def deleteChallenge(challengeId: String)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    val key = s"$prefixKey$challengeId"
    env.datastores.rawDataStore.del(Seq(key)).flatMap {
      case _ if env.clusterConfig.mode.isWorker => ProofOfWorkPlugin.callLeaderChallengeDelete(challengeId)
      case _ => ().vfuture
    }
  }
}

class ProofOfWorkPlugin extends NgRequestTransformer {

  override def name: String = "Cloud APIM - LLM Bots blocker"
  override def description: Option[String] = "Can block request coming from LLM Bots using a JS proof of work".some
  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))

  override def steps: Seq[NgStep] = Seq(NgStep.TransformRequest)
  override def defaultConfigObject: Option[NgPluginConfig] = Some(PowConfig.default)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = PowConfig.configFlow
  override def configSchema: Option[JsObject] = PowConfig.configSchema

  override def transformsError: Boolean = false
  override def transformsResponse: Boolean = false
  override def transformsRequest: Boolean = true

  override def transformRequest(ctx: NgTransformerRequestContext)(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpRequest]] = {
    val config = ctx.cachedConfig(internalName)(PowConfig.format).getOrElse(PowConfig.default)
    if (config.isBlocked(ctx.request)) {
      Results.Forbidden("forbidden").leftf
    } else if (config.isBypassed(ctx.request)) {
      ctx.otoroshiRequest.rightf
    } else {
      val ip = ctx.request.theIpAddress.some
      val ua = ctx.request.headers.get("User-Agent")
      ctx.request.headers.get("Oto-LLm-Pow").filter(_ => ctx.request.method.toLowerCase == "post") match {
        case Some(header) => powVerify(Try(header.parseJson).getOrElse(Json.obj()), config, ctx.route.id, ctx.request).map(r => r.left)
        case None => {
          ctx.request.cookies.get(config.cookieName) match {
            case Some(c) if Pow.verifyToken(c.value, config.cookieSecret(ctx.route.id), if (config.bindIp) ip else None, if (config.bindUa) ua else None) =>
              ctx.otoroshiRequest.rightf
            case _ => {
              val state = java.net.URLEncoder.encode(ctx.request.uri, "UTF-8")
              powPage(state, powChallenge(state, config, ctx.route.id)).leftf
            }
          }
        }
      }
    }
  }

  private def powPage(state: String, challenge: JsObject)(using env: Env): Result = {
    val html =
      s"""<!doctype html>
<meta charset="utf-8">
<title>Checking your browser…</title>
<style>
  body { font-family: system-ui, sans-serif; margin: 0; height: 100vh; display: grid; place-items: center; }
  .card { padding: 1.2rem 1.6rem; border: 1px solid #ddd; border-radius: 12px; max-width: 520px; text-align: center; }
  .small { color: #666; font-size: .9rem; margin-top: .5rem; }
  progress { width: 100%; height: 12px; }
</style>
<div class="card">
  <h1>Pending verification…</h1>
  <p>We are performing a lightweight anti LLM Bot check</p>
  <progress id="p" max="100" value="0"></progress>
  <div class="small">Should take less than 2 seconds.</div>
</div>
<script>
(async function(){
  const state = ${JsString(state).toString()};
  const cRes = ${challenge.stringify};
  const { challenge, difficulty, alg, expiresIn, state: st } = cRes;
  const workerCode = `
    self.onmessage = (e) => {
      const { challenge, difficulty } = e.data;
      function sha256Hex(str) {
        const enc = new TextEncoder();
        return crypto.subtle.digest('SHA-256', enc.encode(str)).then(buf => {
          const a = Array.from(new Uint8Array(buf));
          return a.map(b => b.toString(16).padStart(2,'0')).join('');
        });
      }
      function leadingZeroBits(hex) {
        let bits = 0;
        for (let i=0; i<hex.length; i++) {
          const n = parseInt(hex[i], 16);
          const bin = n.toString(2).padStart(4,'0');
          for (let j=0; j<4; j++) {
            if (bin[j] === '0') bits++; else return bits;
          }
        }
        return bits;
      }
      (async () => {
        let nonce = 0;
        while (true) {
          const h = await sha256Hex(challenge + ':' + nonce);
          if (leadingZeroBits(h) >= difficulty) {
            postMessage({ nonce, hash: h, attempts: nonce });
            break;
          }
          if (nonce % 1000 === 0) postMessage({ attempts: nonce });
          nonce++;
        }
      })();
    };
  `;
  const blob = new Blob([workerCode], { type: 'application/javascript' });
  const worker = new Worker(URL.createObjectURL(blob));

  const prog = document.getElementById('p');
  worker.onmessage = async (ev) => {
    if (ev.data.attempts != null && ev.data.nonce == null) {
      const est = Math.min(99, Math.floor(Math.log2(ev.data.attempts + 2) / difficulty * 100));
      prog.value = est;
      return;
    }
    const payload = JSON.stringify({ challenge, nonce: String(ev.data.nonce), hash: ev.data.hash, state });
    fetch(window.location.pathname, {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'Oto-LLm-Pow': payload },
      credentials: 'same-origin',
      body: ''
    }).then(() => {
      window.location.reload();
    });
  };

  worker.postMessage({ challenge, difficulty });
})();
</script>
"""
    Results.Ok(html).as("text/html")
  }

  private def powChallenge(state: String, conf: PowConfig, routeId: String)(using env: Env): JsObject = {
    Json.obj(
      "challenge" -> Pow.PowChallenge.create(conf.difficulty).sign(routeId, conf.signingSecret),
      "difficulty"-> conf.difficulty,
      "alg"       -> "sha256-leading-zero-bits",
      "expiresIn" -> conf.challengeTtlSeconds,
      "state"     -> state
    )
  }

  private def powVerify(body: JsValue, conf: PowConfig, routeId: String, req: RequestHeader)(using env: Env, ec: ExecutionContext): Future[Result] = {
    val raw   = (body \ "challenge").asOpt[String].getOrElse("")
    val nonce = (body \ "nonce").asOpt[String].getOrElse("")
    val hash  = (body \ "hash").asOpt[String].getOrElse("")
    Pow.PowChallenge.verify(raw, routeId, conf.signingSecret).filter(_.timeLeft(conf.challengeTtlSeconds) > 0L) match {
      case None => Results.Forbidden("invalid or expired challenge").vfuture
      case Some(challenge) =>
        val expected = Pow.sha256Hex(s"$raw:$nonce")
        val ok = (expected == hash) && (Pow.leadingZeroBits(expected) >= challenge.difficulty)
        if (!ok) {
          Results.Forbidden("invalid pow").vfuture
        } else {
          ProofOfWorkPlugin.useChallenge(challenge, conf).flatMap {
            case false => Results.Forbidden("invalid or expired challenge").vfuture
            case true =>
              val now = Instant.now().getEpochSecond
              val exp = now + conf.tokenTtlSeconds
              val ip  = if (conf.bindIp) Some(req.theIpAddress) else None
              val ua  = if (conf.bindUa) req.headers.get("User-Agent") else None
              val tok = Pow.PowToken(exp = exp, ip = ip, ua = ua)
              val cookieValue = Pow.signToken(tok, conf.cookieSecret(routeId))
              val sameSite: Option[Cookie.SameSite] = conf.cookieSameSite.toLowerCase match {
                case "lax"   => Some(Cookie.SameSite.Lax)
                case "strict"=> Some(Cookie.SameSite.Strict)
                case "none"  => Some(Cookie.SameSite.None)
                case _       => Some(Cookie.SameSite.Lax)
              }
              val cookie = Cookie(
                name = conf.cookieName,
                value = cookieValue,
                maxAge = Some(conf.tokenTtlSeconds),
                path = conf.cookiePath,
                domain = conf.cookieDomain,
                secure = true,
                httpOnly = true,
                sameSite = sameSite
              )
              Results.NoContent.withCookies(cookie).vfuture
          }
        }
    }
  }
}
