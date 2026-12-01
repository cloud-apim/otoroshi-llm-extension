package com.cloud.apim.otoroshi.extensions.aigateway.providers

import otoroshi.utils.TypedMap
import play.api.libs.json.{JsObject, JsValue}
import play.api.libs.typedmap.TypedKey

/**
 * How the options of a provider and the body of a call make the body sent to the model. A provider that allows its
 * config to be overridden takes the body over its options. One that does not keeps its options, and only takes the
 * tools of the body when the call is marked `ClientTools.Key`: what the test chat of MCP Studio does, which runs the
 * tools itself and needs the model to see them. No other call is marked, so nothing else changes.
 */
object ClientTools {

  val Key: TypedKey[Boolean] = TypedKey[Boolean]("cloud-apim.ai-gateway.ClientTools")

  private val Fields = Seq("tools", "tool_choice", "parallel_tool_calls")

  def merged(options: JsObject, body: JsObject, allowOverride: Boolean, attrs: TypedMap): JsObject =
    if (allowOverride) options.deepMerge(body)
    else if (attrs.get(Key).contains(true)) options ++ JsObject(Fields.flatMap(f => body.value.get(f).map(v => f -> (v: JsValue))))
    else options
}
