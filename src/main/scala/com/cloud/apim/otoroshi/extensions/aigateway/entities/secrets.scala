package com.cloud.apim.otoroshi.extensions.aigateway.entities

import otoroshi.models.{ApiKey, EntityLocationSupport, PrivateAppsUser}
import otoroshi.next.models.NgRoute
import play.api.libs.json.{JsArray, JsNull, JsNumber, JsObject, JsString, JsValue}

import scala.util.matching.Regex

/**
 * Provider entities carry the credentials used to reach the provider, and those entities are serialized whole
 * into the audit events (`provider_details`). Anything shipped to a data exporter therefore used to carry the
 * api keys with it.
 *
 * Redacting them downstream - in an exporter transform, say - would be too late and too fragile: the secret
 * would already have been through the event pipeline, and any exporter configured without the transform would
 * leak it. So the credentials never make it into an event in the first place.
 */
object EntitySecrets {

  val marker = "**redacted**"

  // keys whose value is a credential wherever they appear in an entity. Matched case insensitively, at any
  // depth, since the shape differs between entity kinds (`connection.token`, `config.connection.api_key`, ...)
  val secretKeys: Set[String] = Set(
    "token", "access_token", "refresh_token", "id_token", "api_key", "apikey", "api-key",
    "secret", "client_secret", "clientsecret", "nextsecret", "secret_key",
    "password", "access_key", "private_key", "authorization", "x-api-key", "otoroshi-client-id", "otoroshi-client-secret"
  )

  // an url can carry credentials too (`redis_url`, `uri`...): before the host, or in its query
  private val urlCredentials = "://[^/?#\\s]*@".r
  private val urlParam = "([?&])([^=&#\\s]+)=[^&#\\s]+".r

  def redact(json: JsValue): JsValue = json match {
    case JsObject(fields) => JsObject(fields.map {
      case (key, value) if secretKeys.contains(key.toLowerCase) => (key, mask(value))
      case (key, value) => (key, redact(value))
    })
    case JsArray(values) => JsArray(values.map(redact))
    case JsString(value) if value.contains("://") => JsString(redactUrl(value))
    case other => other
  }

  /** the same url without its credentials: the host stays readable */
  def redactUrl(url: String): String = {
    val params = urlParam.replaceAllIn(url, m =>
      Regex.quoteReplacement(if (secretKeys.contains(m.group(2).toLowerCase)) s"${m.group(1)}${m.group(2)}=$marker" else m.matched))
    urlCredentials.replaceAllIn(params, Regex.quoteReplacement(s"://$marker@"))
  }

  // the shape stays the same, a field that is an object in some events must not be a text in others
  private def mask(json: JsValue): JsValue = json match {
    case JsObject(fields) => JsObject(fields.map { case (key, value) => (key, mask(value)) })
    case JsArray(values) => JsArray(values.map(mask))
    case JsString(_) | JsNumber(_) => JsString(marker)
    case other => other
  }
}

/**
 * Who makes a call, and the route it goes through, as they appear in the events. Every event that names them goes through
 * here: what identifies them, their metadata and their tags, never what they sign in with.
 */
object EventCaller {

  def user(user: Option[PrivateAppsUser]): JsValue = user.map(u => EntitySecrets.redact(u.lightJson)).getOrElse(JsNull)

  // with its location: this is where the analytics read the organization of a call that has no route
  def apikey(apikey: Option[ApiKey]): JsValue =
    apikey.map(k => EntitySecrets.redact(k.location.jsonWithKey ++ k.lightJson)).getOrElse(JsNull)

  def route(route: Option[NgRoute]): JsValue = route.map(r => EntitySecrets.redact(r.json)).getOrElse(JsNull)
}

extension (entity: EntityLocationSupport) {
  /** the entity as it can safely appear in an event: same thing, minus the credentials */
  def redactedJson: JsValue = EntitySecrets.redact(entity.json)
}
