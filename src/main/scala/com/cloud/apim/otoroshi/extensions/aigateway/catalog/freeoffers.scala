package com.cloud.apim.otoroshi.extensions.aigateway.catalog

import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import scala.util.Try

/**
 * The free offers of the providers AI Studio can connect, with their conditions. What the providers give, and what they
 * ask for it, comes from the dataset of Free LLM API Hub (MIT license, credited in `NOTICE` and where the studio shows
 * it), bundled in `data/free-offers.json` and refreshed by `scripts/update-data-files.mjs`. What it takes to connect them
 * is ours, in `data/custom-free-offers.json`.
 *
 * An offer is only ever a proposal: someone reads its conditions, accepts them, and gives a key of their own when it
 * needs one.
 */
final case class FreeOffer(id: String, offer: JsObject, setup: JsObject) {

  val name: String = offer.select("name").asOptString.getOrElse(id)
  // `perpetual`, `renewing-quota`, `recurring-credit`: the offer lasts. `trial-credit`: it is spent once
  val kindOfOffer: String = offer.select("type").asOptString.getOrElse("")
  // the models the offer lists as free: an example more than a list, providers change them often
  val models: Seq[String] = offer.select("models").asOpt[Seq[String]].getOrElse(Seq.empty)

  // the provider kind of the gateway that calls it, with the url of the offer when it has no kind of its own
  val provider: String = setup.select("kind").asOptString.getOrElse(FreeOffers.genericKind)
  val rank: Int = setup.select("rank").asOpt[Int].getOrElse(FreeOffers.defaultRank)
  val model: Option[String] = setup.select("model").asOptString.orElse(models.headOption)
  // it answers without an account
  val start: Boolean = setup.select("start").asOptBoolean.getOrElse(false)
  val connect: Option[String] = setup.select("connect").asOptString
  val excluded: Option[String] = setup.select("excluded").asOptString
  val fields: Seq[JsObject] = setup.select("fields").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
  val quota: JsObject = setup.select("quota").asOpt[JsObject].getOrElse(Json.obj())

  /**
   * The models a connection to this offer serves, as the regular expressions of its model settings: none when every model
   * of the account is free, and the free ones only when the same account sells others.
   */
  val include: Seq[String] = setup.select("only").asOpt[JsValue] match {
    case Some(JsString("listed")) => models.map(_.replaceAll("[.+*?()\\[\\]{}|^$\\\\]", "\\\\$0"))
    case Some(list: JsArray)      => list.value.toSeq.flatMap(_.asOpt[String])
    case _                        => Seq.empty
  }

  def serves(model: String): Boolean = include.isEmpty || include.exists(model.matches)

  /** the url of the api for an account, whose id may be part of it. None: the one its provider kind has */
  def baseUrl(values: Map[String, String]): Option[String] =
    setup.select("base_url").asOptString.orElse(offer.select("base_url").asOptString.filter(_ => provider == FreeOffers.genericKind)).map { url =>
      fields.flatMap(_.select("name").asOptString).foldLeft(url.stripSuffix("/"))((acc, field) => acc.replace(s"{$field}", values.getOrElse(field, "")))
    }

  // the environment variables holding a key of this offer in a `.env` file, the usual one of its provider first
  val env: Seq[String] = (offer.select("env_key").asOptString.toSeq ++ setup.select("env").asOpt[Seq[String]].getOrElse(Seq.empty) :+
    s"${id.toUpperCase.replaceAll("[^A-Z0-9]+", "_")}_API_KEY").distinct

  def json: JsObject = (offer - "base_url" - "env_key") ++ Json.obj(
    "kind"       -> provider,
    "rank"       -> rank,
    "model"      -> model.map(JsString.apply).getOrElse(JsNull).as[JsValue],
    "keys_url"   -> setup.select("keys_url").asOptString.orElse(offer.select("keys_url").asOptString).map(JsString.apply).getOrElse(JsNull).as[JsValue],
    "terms_url"  -> setup.select("terms_url").asOptString.map(JsString.apply).getOrElse(JsNull).as[JsValue],
    "conditions" -> setup.select("conditions").asOpt[JsArray].getOrElse(Json.arr()).as[JsArray],
    "tried"      -> setup.select("tried").asOptString.map(JsString.apply).getOrElse(JsNull).as[JsValue],
    "start"      -> start,
    "connect"    -> connect.map(JsString.apply).getOrElse(JsNull).as[JsValue],
    "fields"     -> JsArray(fields),
    "prefixes"   -> setup.select("prefixes").asOpt[JsArray].getOrElse(Json.arr()).as[JsArray],
    "env"        -> env,
  )
}

final class FreeOffers(data: JsValue, setups: JsValue) {

  // the offers proposed, in the order the free router tries them
  val all: Seq[FreeOffer] = {
    val bySlug = setups.select("offers").asOpt[JsObject].getOrElse(Json.obj())
    data.select("offers").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap { offer =>
      offer.select("id").asOptString.map(id => FreeOffer(id, offer, bySlug.select(id).asOpt[JsObject].getOrElse(Json.obj())))
    }.filter(_.excluded.isEmpty).sortBy(o => (o.rank, o.name.toLowerCase))
  }

  def find(id: String): Option[FreeOffer] = all.find(_.id == id)

  // the one that works without an account, for who only wants to try
  val start: Option[FreeOffer] = all.find(_.start)

  val credit: String = data.select("credit").asOptString.getOrElse("")
  // the version of the conditions someone accepted, kept with what they connected
  val version: String = data.select("version").asOptString.getOrElse("")

  def json: JsObject = Json.obj("credit" -> credit, "version" -> version, "offers" -> JsArray(all.map(_.json)))
}

object FreeOffers {

  // on the providers the studio connects: the offer they come from, and on the router that goes from one to the other
  val offerKey = "ai_studio_free_offer"
  val routerKey = "ai_studio_free_router"

  val genericKind = "openai-compatible"
  val defaultRank = 70

  private def read(resource: String): JsValue = {
    val stream = classOf[FreeOffers].getClassLoader.getResourceAsStream(resource)
    try Json.parse(stream) finally stream.close()
  }

  // read once: an extension that cannot read its data files proposes nothing
  lazy val bundled: FreeOffers = Try(new FreeOffers(read("data/free-offers.json"), read("data/custom-free-offers.json")))
    .getOrElse(new FreeOffers(Json.obj(), Json.obj()))

  // the offers of the studio. The suites give their own, whose apis are fake servers
  @volatile private var other: Option[FreeOffers] = None
  def current: FreeOffers = other.getOrElse(bundled)
  private[aigateway] def replaceWith(offers: Option[FreeOffers]): Unit = other = offers
}
