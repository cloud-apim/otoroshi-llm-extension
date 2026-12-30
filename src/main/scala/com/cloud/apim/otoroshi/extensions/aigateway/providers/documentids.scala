package com.cloud.apim.otoroshi.extensions.aigateway.providers

import play.api.libs.json.{JsValue, Json}
import play.utils.UriEncoding

// The id of a document, in the path of the api of the store it is in
object DocumentIds {

  private val uuid = "(?i)[0-9a-f]{8}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{12}".r

  // one segment of the path, whatever the id is made of
  def segment(id: String): Either[JsValue, String] =
    if (id.isBlank || id == "." || id == "..") Left(Json.obj("error" -> s"'$id' can not be the id of a document"))
    else Right(UriEncoding.encodePathSegment(id, "UTF-8"))

  // for the stores that know no other id
  def uuidSegment(id: String): Either[JsValue, String] =
    if (uuid.matches(id)) Right(id)
    else Left(Json.obj("error" -> s"'$id' can not be the id of a document, it has to be a uuid"))
}
