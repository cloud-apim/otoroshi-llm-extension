package com.cloud.apim.otoroshi.extensions.aigateway.assistant.logic

import com.cloud.apim.otoroshi.extensions.aigateway.assistant.tools.{AssistantCaller, ToolCallContext}
import otoroshi.actions.ApiActionContextCapable
import otoroshi.env.Env
import otoroshi.models.{ApiKey, BackOfficeUser, TenantId, UserRights}
import play.api.libs.json.*
import play.api.libs.typedmap.TypedMap
import play.api.mvc.request.{RemoteConnection, RequestFactory, RequestTarget}
import play.api.mvc.{Headers, RequestHeader}

import scala.util.Try

/**
 * What the calls of the assistant to the admin api are made with: the api key of its settings, the organization they
 * work in and, for a user of the backoffice, this user with the rights that both the user and the api key have.
 */
case class AdminCredentials(apikey: ApiKey, tenant: TenantId, user: Option[BackOfficeUser])

object AdminCredentials {

  // the credentials of a call, or why it cannot be made
  def fetch(ctx: ToolCallContext): Either[String, AdminCredentials] = {
    given Env = ctx.env
    val tenant = ctx.caller.tenant
    for {
      apikey <- ctx.config.apikey.flatMap(id => ctx.env.proxyState.apikey(id)).toRight(
        "admin API credentials are not configured: an admin api key has to be named in the settings. The 'execute' tool is unavailable until then. Use 'search' for discovery and answer with concrete payload examples instead."
      )
      rights <- rightsOf(apikey, tenant)
    } yield AdminCredentials(apikey, tenant, ctx.caller match {
      case AssistantCaller.User(user, _) => Some(user.copy(rights = rights.fold(user.rights)(user.rights.intersect)))
      case AssistantCaller.Route(_) => None
    })
  }

  // the rights the admin api gives to the calls made with this api key alone, none when it does not limit them
  private def rightsOf(key: ApiKey, tenant: TenantId)(using env: Env): Either[String, Option[UserRights]] = {
    val call = new ApiActionContextCapable {
      override def apiKey: ApiKey = key
      override def request: RequestHeader = RequestFactory.plain.createRequestHeader(
        RemoteConnection("127.0.0.1", secure = false, None), "GET", RequestTarget("/", "/", Map.empty), "HTTP/1.1",
        Headers("Otoroshi-Tenant" -> tenant.value), TypedMap.empty,
      )
    }
    Try(call.backOfficeUser.map(_.map(_.rights))).getOrElse(Left("the rights of the admin api key cannot be read"))
  }
}

object AdminClient {

  val sensitiveResponseHeaders: Set[String] = Set("authorization", "proxy-authorization", "set-cookie", "www-authenticate", "proxy-authenticate")

  case class CallOptions(
    pathParams: Map[String, String] = Map.empty,
    query: Map[String, String] = Map.empty,
    body: Option[JsValue] = None,
    headers: Map[String, String] = Map.empty,
  )
}
