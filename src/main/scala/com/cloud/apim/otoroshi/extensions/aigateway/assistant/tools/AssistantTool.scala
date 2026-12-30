package com.cloud.apim.otoroshi.extensions.aigateway.assistant.tools

import com.cloud.apim.otoroshi.extensions.aigateway.assistant.AssistantConfiguration
import otoroshi.env.Env
import otoroshi.models.{BackOfficeUser, TenantId}
import otoroshi.next.models.NgRoute
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*

import scala.concurrent.{ExecutionContext, Future}

// who the tools work for: a user of the backoffice, or whoever calls a route with the mcp endpoint of the assistant
sealed trait AssistantCaller {
  // the organization the calls to the admin api are made in
  def tenant: TenantId
}

object AssistantCaller {
  final case class User(user: BackOfficeUser, tenant: TenantId) extends AssistantCaller
  final case class Route(route: NgRoute) extends AssistantCaller {
    override def tenant: TenantId = if (route.location.tenant == TenantId.all) TenantId.default else route.location.tenant
  }
}

case class ToolCallContext(env: Env, ext: AiExtension, caller: AssistantCaller, config: AssistantConfiguration)

case class ToolDefinition(name: String, description: String, parameters: JsObject)

trait AssistantTool {
  def definition: ToolDefinition
  def call(arguments: JsValue, ctx: ToolCallContext)(using ec: ExecutionContext): Future[String]

  def openaiJson: JsObject = Json.obj(
    "type" -> "function",
    "function" -> Json.obj(
      "name" -> definition.name,
      "description" -> definition.description,
      "parameters" -> definition.parameters,
    ),
  )
}

object AssistantTool {
  val defaultMaxOutput: Int = 24576

  def truncate(text: String, max: Int = defaultMaxOutput): String =
    if (text.length <= max) text
    else s"${text.substring(0, max)}\n\n... (truncated, ${text.length} total chars, limit $max)"
}
