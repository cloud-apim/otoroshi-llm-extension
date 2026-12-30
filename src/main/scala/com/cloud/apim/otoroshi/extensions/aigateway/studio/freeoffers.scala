package com.cloud.apim.otoroshi.extensions.aigateway.studio

import com.cloud.apim.otoroshi.extensions.aigateway.{ChatMessage, ChatPrompt}
import com.cloud.apim.otoroshi.extensions.aigateway.catalog.FreeOffer
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import otoroshi.env.Env
import otoroshi.security.IdGenerator
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.libs.ws.writeableOf_JsValue

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import scala.concurrent.duration.DurationInt
import scala.concurrent.{ExecutionContext, Future}

/**
 * Tries the account someone gives for a free offer before it is kept, with one very short call: a key that was mistyped
 * is told right away, and the model the account starts with is one its provider serves today.
 */
object FreeOfferTrial {

  sealed trait Outcome
  /** it answers. `notice`: what is worth knowing, a limit already reached for instance */
  final case class Works(model: String, notice: Option[String] = None) extends Outcome
  /** the provider does not accept the key */
  final case class Refused(message: String) extends Outcome
  /** nothing can be said of the key: the provider does not answer, or serves none of its free models */
  final case class Unavailable(message: String) extends Outcome

  // long enough for a model that is loaded on its first call, short enough for who is waiting in front of a form
  val timeout = 30.seconds

  private val otherPurposes = "(?i)(embed|rerank|whisper|tts|speech|transcri|asr|moderation|guard|image|ocr|video|lyria|imagen|veo)".r

  // what the provider says of an error, whatever its format, without the key it may repeat
  private def messageOf(err: JsValue, token: String): String = {
    val body = err.select("body").asOpt[JsValue].getOrElse(err)
    val text = Seq(body.at("error.message"), body.select("message"), body.select("detail"), body.select("error_description"), body.select("error"))
      .flatMap(_.asOpt[String]).find(_.trim.nonEmpty)
      .orElse(body.asOpt[JsArray].flatMap(_.value.headOption).flatMap(_.at("error.message").asOpt[String]))
      .getOrElse(body.asOpt[String].getOrElse(body.stringify))
    (if (token.length > 5) text.replace(token, "•••") else text).trim.take(300)
  }

  private def statusOf(err: JsValue): Int = err.select("status").asOpt[Int].getOrElse(0)

  // some providers answer a bad key with a 400
  private def keyRefused(err: JsValue): Boolean = statusOf(err) match {
    case 401 | 403 => true
    case 400       => messageOf(err, "").toLowerCase.matches("(?s).*(api[ _-]?key|token|credential).*(invalid|not valid|incorrect).*|(?s).*(invalid|incorrect).*(api[ _-]?key|credential).*")
    case _         => false
  }

  /** The models worth trying, the best guess first, from the ones the account lists (none when it lists nothing). */
  def candidates(offer: FreeOffer, listed: Seq[String]): Seq[String] = {
    // an api naming its models with a prefix of its own (`models/gemini-…`) lists them as it is called with them
    val served = listed.filter(m => offer.serves(m) || offer.serves(m.stripPrefix("models/")))
    def find(model: String): Option[String] = served.find(m => m == model || m.stripPrefix("models/") == model)
    if (served.isEmpty) (if (listed.isEmpty) offer.model.toSeq ++ offer.models else Seq.empty).distinct
    else (offer.model.flatMap(find).toSeq ++ offer.models.flatMap(find) ++ served.filter(m => otherPurposes.findFirstIn(m).isEmpty)).distinct
  }

  def run(offer: FreeOffer, provider: AiProvider)(using ec: ExecutionContext, env: Env): Future[Outcome] = {
    val token = provider.connection.select("token").asOptString.getOrElse("")
    val draft = provider.copy(connection = provider.connection ++ Json.obj("timeout" -> timeout.toMillis))
    // `limited`: the first model whose limit is reached. The key is good, but another model may answer now
    def ask(models: Seq[String], failure: Option[JsValue], limited: Option[(String, JsValue)]): Future[Outcome] = models match {
      case Seq() => (limited, failure) match {
        case (Some((model, err)), _) => Works(model, s"the key is accepted, but its limit is reached for now: ${messageOf(err, token)}".some).vfuture
        case (_, Some(err))          => Unavailable(s"${offer.name} answers: ${messageOf(err, token)}").vfuture
        case _                       => Unavailable(s"${offer.name} serves none of its free models at the moment").vfuture
      }
      case model +: others =>
        val prompt = ChatPrompt(Seq(ChatMessage.input("user", "Say ok", None, Json.obj())))
        draft.withModel(model.some).getRawChatClient() match {
          case None => Unavailable(s"no client for ${offer.name}").vfuture
          case Some(client) =>
            client.call(prompt, TypedMap.empty, Json.obj("max_tokens" -> 16, "max_completion_tokens" -> 16)).flatMap {
              case Right(_)                       => Works(model).vfuture
              case Left(err) if keyRefused(err)   => Refused(s"${offer.name} refuses this key: ${messageOf(err, token)}").vfuture
              case Left(err) if Set(402, 429).contains(statusOf(err)) => ask(others, failure, limited.orElse((model, err).some))
              // a model that is listed and not served, or no longer: another one is
              case Left(err) => ask(others, err.some, limited)
            }
        }
    }
    val listing: Future[Seq[String]] = draft.getRawChatClient() match {
      case None => Seq.empty[String].vfuture
      // not every provider lists its models, nor to a free account: the call decides
      case Some(client) => client.listModels(false, TypedMap.empty).map(_.getOrElse(Seq.empty)).recover { case _ => Seq.empty }
    }
    listing.flatMap(listed => ask(candidates(offer, listed).take(3), None, None)).recover { case e: Throwable =>
      Unavailable(s"${offer.name} does not answer: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName).take(300)}")
    }
  }
}

/**
 * The sign in of OpenRouter, which gives an application a key of the account of who accepts (OAuth with PKCE,
 * https://openrouter.ai/docs/guides/overview/auth/oauth): nothing to register, and no key to copy. The verifier stays in
 * the browser that asked for it until the code comes back. Without a callback, the page shows the code to paste.
 */
object OpenRouterSignIn {

  val authorizeUrl = "https://openrouter.ai/auth"
  // the api of the provider, so that a test can stand for it
  def exchangeUrl(baseUrl: String): String = s"${baseUrl.stripSuffix("/")}/auth/keys"

  def challengeOf(verifier: String): String =
    Base64.getUrlEncoder.withoutPadding.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)))

  // The page of the studio the code comes back to. OpenRouter sends the browser there with the code, that only who
  // holds the verifier can use, but an address that is not a web page of ours has no reason to be there
  private def validCallback(url: String): Boolean = scala.util.Try(new java.net.URI(url)).toOption.exists { uri =>
    Option(uri.getHost).exists(_.nonEmpty) && uri.getUserInfo == null && uri.getFragment == null &&
      (uri.getScheme == "https" || (uri.getScheme == "http" && Set("localhost", "127.0.0.1").contains(uri.getHost)))
  }

  def authorize(callback: Option[String], label: String): Either[String, JsObject] = callback match {
    case Some(url) if !validCallback(url) => Left("'callback_url' must be an https url, or a page of localhost")
    case _ =>
      val verifier = IdGenerator.token(64)
      val state = IdGenerator.token(32)
      def enc(v: String): String = java.net.URLEncoder.encode(v, StandardCharsets.UTF_8)
      val params = callback.toSeq.flatMap(url => Seq("callback_url" -> url, "state" -> state)) ++ Seq("code_challenge" -> challengeOf(verifier), "code_challenge_method" -> "S256", "key_label" -> label)
      Right(Json.obj(
        "url" -> s"$authorizeUrl?${params.map { case (k, v) => s"$k=${enc(v)}" }.mkString("&")}",
        "code_verifier" -> verifier,
        // comes back with the code: what does not carry it was not asked by this browser
        "state" -> state,
        // without a callback, the page of OpenRouter shows the code
        "paste_code" -> callback.isEmpty,
      ))
  }

  def exchange(baseUrl: String, code: String, verifier: String)(using ec: ExecutionContext, env: Env): Future[Either[String, String]] = {
    env.Ws.url(exchangeUrl(baseUrl))
      .withHttpHeaders("Content-Type" -> "application/json", "Accept" -> "application/json")
      .withRequestTimeout(20.seconds)
      .post(Json.obj("code" -> code, "code_verifier" -> verifier, "code_challenge_method" -> "S256"): JsValue)
      .map { resp =>
        val json = scala.util.Try(resp.json).getOrElse(Json.obj())
        json.select("key").asOptString.filter(_.nonEmpty) match {
          case Some(key) if resp.status == 200 => Right(key)
          case _ => Left(s"OpenRouter gave no key (${json.at("error.message").asOptString.getOrElse(s"HTTP ${resp.status}")}): start again, a code is used once and lasts ten minutes")
        }
      }
      .recover { case e: Throwable => Left(s"OpenRouter does not answer: ${e.getMessage}") }
  }
}
