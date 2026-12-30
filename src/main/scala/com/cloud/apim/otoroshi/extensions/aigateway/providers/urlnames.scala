package com.cloud.apim.otoroshi.extensions.aigateway.providers

import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.{JsValue, Json}
import play.utils.UriEncoding

// The name of a model or of a voice, in the path of the api of its provider: the caller can choose it
object UrlNames {

  private val part = "[A-Za-z0-9@._:-]+".r
  private val invalid = "invalid_name"

  private def parts(kind: String, name: String): Either[JsValue, Seq[String]] = {
    val all = name.split("/", -1).toSeq
    if (all.forall(p => part.matches(p) && p != "." && p != "..")) Right(all.map(p => UriEncoding.encodePathSegment(p, "UTF-8")))
    else Left(Json.obj("status" -> 400, "error" -> invalid, "error_details" -> message(kind, name)))
  }

  private def message(kind: String, name: String): String = s"'${name.take(100)}' can not be the name of a $kind"

  // one segment of the path, a `/` of the name being encoded
  def segment(kind: String, name: String): Either[JsValue, String] = parts(kind, name).map(_.mkString("%2F"))

  // for the providers whose names are a path themselves (`@cf/cloudflare/clef-flash`)
  def path(kind: String, name: String): Either[JsValue, String] = parts(kind, name).map(_.mkString("/"))

  // a name of the caller that can not be used, and not a call that failed
  def isRefusal(err: JsValue): Boolean = err.select("error").asOptString.contains(invalid)

  def messageOf(err: JsValue): String = err.select("error_details").asOptString.getOrElse("invalid name")
}
