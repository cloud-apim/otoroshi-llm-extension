package com.cloud.apim.otoroshi.extensions.aigateway.studio

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatErrors, ChatPrompt, InputChatMessage}
import com.cloud.apim.otoroshi.extensions.aigateway.catalog.{ModelEndpoints, ModelsMetadata}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, AiProvidersCatalog}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.ClientTools
import otoroshi.env.Env
import otoroshi.models.{BackOfficeUser, EntityLocation}
import otoroshi.next.extensions.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import play.api.mvc.{RequestHeader, Result, Results}

import scala.concurrent.{ExecutionContext, Future}

/**
 * The test chat of MCP Studio, served as backoffice routes for the signed-in user (they stream): a model of the
 * extension talks with the user and uses the tools of a server, the studio being its MCP host.
 *
 * The loop runs in the browser: it asks the model (`/chat/completions` here, the tools of the server given as
 * client tools), runs the tool calls it answers with through the playground of the server (`_rpc` of the admin api,
 * marked `mcp-studio-chat`), shows their apps, and asks the model again. A completion is served by the chat client of
 * the provider with its whole decorator chain (guardrails, budgets, costs, audit), for the backoffice user as the
 * request user, so its budgets apply and the usage is his. Conversations are kept in the conversations store of AI
 * Studio (Redis or PostgreSQL), in a namespace of their own.
 */
class McpStudioChat(env: Env, ext: AiExtension, apiPath: String) {

  private given ec: ExecutionContext = env.otoroshiExecutionContext
  private given mat: Materializer = env.otoroshiMaterializer
  private given ev: Env = env

  private def error(status: Int, err: String, description: String): Future[Result] =
    Results.Status(status)(Json.obj("error" -> err, "error_description" -> description)).vfuture

  private def canRead(user: BackOfficeUser, location: EntityLocation): Boolean = user.rights.canReadTeams(location.tenant, location.teams)
  private def canWrite(user: BackOfficeUser, location: EntityLocation): Boolean = user.rights.canWriteTeams(location.tenant, location.teams)

  // the conversations of a workspace of MCP Studio never meet the ones of an AI Studio workspace
  private def storeKey(wsId: String): String = s"mcp-studio:$wsId"
  private def userKey(user: BackOfficeUser): String = user.email.sha256.take(24)

  private def bodyJson(body: Option[Source[ByteString, ?]]): Future[JsValue] = body match {
    case None      => JsNull.vfuture
    case Some(src) => src.runFold(ByteString.empty)(_ ++ _).map(b => if (b.isEmpty) JsNull else b.utf8String.parseJson)
  }

  // the workspace, read from the datastore (a workspace just created is not in the states yet)
  private def withWorkspace(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], user: Option[BackOfficeUser], write: Boolean)(f: (String, BackOfficeUser) => Future[Result]): Future[Result] =
    user match {
      case None => error(401, "unauthorized", "you're not logged in")
      case Some(u) =>
        val wsId = ctx.named("id").getOrElse("--")
        ext.datastores.mcpStudioWorkspacesDataStore.findById(wsId).flatMap {
          case None => error(404, "not_found", "workspace not found")
          case Some(ws) if !canRead(u, ws.location) || (write && !canWrite(u, ws.location)) => error(403, "forbidden", "you cannot use the chat of this workspace")
          case Some(_) => f(wsId, u)
        }.recoverWith { case e: Throwable => error(500, "internal_error", e.getMessage) }
    }

  // the text providers the user can read: what the chat can talk with
  private def providersOf(u: BackOfficeUser): Seq[AiProvider] = ext.states.allProviders().filter(p => canRead(u, p.location))

  // whether the calls of the chat may choose the model: the provider lets its callers override its options
  private def canChooseModel(p: AiProvider): Boolean = p.options.select("allow_config_override").asOpt[Boolean].getOrElse(true)

  def providerJson(p: AiProvider): JsObject = Json.obj(
    "id" -> p.id,
    "name" -> p.name,
    "description" -> p.description,
    "provider" -> p.provider,
    "model" -> p.options.select("model").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
    "can_choose_model" -> canChooseModel(p),
  )

  /**
   * The models a provider serves, for the model picker of the chat: what the provider lists, and its own model first.
   * A provider that does not list them, or that does not let its callers choose, gives its own model only.
   */
  // the listed models that chat: a provider lists its image, speech or embedding models too, which the chat can not use
  private def chats(provider: AiProvider, model: String): Boolean = {
    val description = ModelsMetadata.describe(provider, model)
    description.kinds.contains(AiProvidersCatalog.Text) &&
      (description.endpoints.isEmpty || description.endpoints.exists(ModelEndpoints.conversational.contains))
  }

  def handleProviderModels(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] =
    withWorkspace(ctx, user, write = false) { (_, u) =>
      ctx.named("pid").flatMap(id => ext.states.provider(id)) match {
        case None => error(404, "not_found", "provider not found")
        case Some(p) if !canRead(u, p.location) => error(403, "forbidden", "you cannot use this provider")
        case Some(p) => providerModels(p, Some(ext.studio.studioUser(u.email, u.name))).map(Results.Ok(_))
      }
    }

  /**
   * The models the chat can pick on a provider: its own model first, then the ones it lists, when it lets its
   * callers choose (`allow_config_override`), without the ones that do not chat.
   */
  def providerModels(p: AiProvider, user: Option[otoroshi.models.PrivateAppsUser]): Future[JsObject] = {
    val own = p.options.select("model").asOptString.filter(_.nonEmpty)
    val listed: Future[Either[String, Seq[String]]] =
      if (!canChooseModel(p)) Future.successful(Right(Seq.empty))
      else p.getChatClient() match {
        case None => Future.successful(Left("this provider can not chat"))
        case Some(client) =>
          val attrs = otoroshi.utils.TypedMap.empty
          user.foreach(u => attrs.put(otoroshi.plugins.Keys.UserKey -> u))
          client.listModels(raw = false, attrs)
            .map(_.left.map(e => e.select("error").asOptString.getOrElse("models list not supported")).map(_.toSeq))
            .recover { case e: Throwable => Left(e.getMessage) }
      }
    listed.map { res =>
      val models = (own.toSeq ++ res.toOption.getOrElse(Seq.empty).filter(chats(p, _))).distinct
      Json.obj(
        "default" -> own.map(JsString.apply).getOrElse(JsNull).as[JsValue],
        "models" -> models,
        "can_choose_model" -> canChooseModel(p),
        "error" -> res.left.toOption.map(JsString.apply).getOrElse(JsNull).as[JsValue],
      )
    }
  }

  def handleModels(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] =
    withWorkspace(ctx, user, write = false) { (_, u) =>
      Results.Ok(JsArray(providersOf(u).sortBy(_.name.toLowerCase).map(providerJson))).vfuture
    }

  /**
   * A completion of the chat, streamed in the format of the OpenAI api (`chat.completion.chunk`, with the usage and
   * the costs of the call in the last chunks). The body is a chat completion request with the id of a provider
   * (`provider`): its `tools` reach the model whatever the provider allows callers to override, the model and the
   * other options stay the ones of the provider.
   */
  def handleCompletions(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] =
    withWorkspace(ctx, user, write = true) { (_, u) =>
      bodyJson(body).flatMap {
        case form: JsObject =>
          form.select("provider").asOptString.flatMap(id => ext.states.provider(id)) match {
            case None => error(404, "not_found", "provider not found")
            case Some(p) if !canRead(u, p.location) => error(403, "forbidden", "you cannot use this provider")
            case Some(p) => complete(form, p, ext.studio.studioUser(u.email, u.name), req)
          }
        case _ => error(400, "bad_request", "the body must be a chat completion request")
      }
    }

  /**
   * The completion itself, for the backoffice route and for the admin api (on behalf of the user it names, see
   * McpStudioChatApi): the provider is one the caller can read.
   */
  def complete(form: JsObject, provider: AiProvider, requestUser: otoroshi.models.PrivateAppsUser, req: RequestHeader): Future[Result] =
    provider.getChatClient() match {
      case None => error(400, "bad_request", "this provider can not chat")
      case Some(client) =>
        val messages = form.select("messages").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map(InputChatMessage.fromJson)
        if (messages.isEmpty) error(400, "bad_request", "'messages' is required")
        else {
          // the model of the call when the chat picked one, which the provider takes only when it lets its callers
          // override its options
          val model = form.select("model").asOptString.map(_.trim).filter(_.nonEmpty)
          val callBody = (form - "provider" - "model" - "messages") ++ Json.obj("stream" -> true, "stream_options" -> Json.obj("include_usage" -> true)) ++
            model.map(m => Json.obj("model" -> m)).getOrElse(Json.obj())
          val snowflake = env.snowflakeGenerator.nextIdStr()
          val attrs = otoroshi.utils.TypedMap.empty.put(
            otoroshi.plugins.Keys.RequestKey -> req,
            otoroshi.plugins.Keys.SnowFlakeKey -> snowflake,
            otoroshi.plugins.Keys.RequestTimestampKey -> org.joda.time.DateTime.now(),
            otoroshi.plugins.Keys.RequestStartKey -> System.currentTimeMillis(),
            otoroshi.plugins.Keys.ElCtxKey -> Map("requestId" -> snowflake, "requestSnowflake" -> snowflake),
            otoroshi.plugins.Keys.UserKey -> requestUser,
            ClientTools.Key -> true,
          )
          client.tryStream(ChatPrompt(messages), attrs, callBody).map {
            case Left(err) =>
              val answer = ChatErrors.answer(err)
              Results.Status(answer.status)(answer.body)
            case Right(source) =>
              val events = source
                .map(_.openaiEventSource(env))
                .recover { case e: Throwable => s"data: ${Json.obj("error" -> Json.obj("message" -> e.getMessage)).stringify}\n\n".byteString }
                .concat(Source.single("data: [DONE]\n\n".byteString))
              Results.Ok.chunked(events).as("text/event-stream").withHeaders("Cache-Control" -> "no-cache", "X-Request-Id" -> snowflake)
          }.recoverWith { case e: Throwable => error(502, "provider_error", e.getMessage) }
        }
    }

  def handleConversations(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] =
    withWorkspace(ctx, user, write = req.method != "GET") { (wsId, u) =>
      ext.studio.conversations.flatMap { store =>
        (req.method, ctx.named("cid")) match {
          case ("GET", None) => store.list(storeKey(wsId), userKey(u)).map(list => Results.Ok(JsArray(list)))
          case ("GET", Some(cid)) =>
            store.get(storeKey(wsId), userKey(u), cid).map {
              case None    => Results.NotFound(Json.obj("error" -> "not_found"))
              case Some(c) => Results.Ok(c)
            }
          case ("PUT", Some(cid)) if cid.matches("^[A-Za-z0-9_-]{1,64}$") =>
            bodyJson(body).flatMap {
              case obj: JsObject =>
                val conversation = obj ++ Json.obj("id" -> cid, "updated_at" -> System.currentTimeMillis())
                store.save(storeKey(wsId), userKey(u), cid, conversation).map(_ => Results.Ok(conversation))
              case _ => error(400, "bad_request", "a conversation is a json object")
            }
          case ("PUT", Some(_)) => error(400, "bad_request", "invalid conversation id")
          case ("DELETE", Some(cid)) => store.delete(storeKey(wsId), userKey(u), cid).map(_ => Results.NoContent)
          case _ => error(405, "method_not_allowed", "method not allowed")
        }
      }.recoverWith { case e: Throwable => error(500, "conversations_store_error", e.getMessage) }
    }

  def routes: Seq[AdminExtensionBackofficeAuthRoute] = Seq(
    AdminExtensionBackofficeAuthRoute("GET", s"$apiPath/workspaces/:id/chat/models", wantsBody = false, handle = handleModels),
    AdminExtensionBackofficeAuthRoute("GET", s"$apiPath/workspaces/:id/chat/models/:pid", wantsBody = false, handle = handleProviderModels),
    AdminExtensionBackofficeAuthRoute("POST", s"$apiPath/workspaces/:id/chat/completions", wantsBody = true, handle = handleCompletions),
    AdminExtensionBackofficeAuthRoute("GET", s"$apiPath/workspaces/:id/chat/conversations", wantsBody = false, handle = handleConversations),
    AdminExtensionBackofficeAuthRoute("GET", s"$apiPath/workspaces/:id/chat/conversations/:cid", wantsBody = false, handle = handleConversations),
    AdminExtensionBackofficeAuthRoute("PUT", s"$apiPath/workspaces/:id/chat/conversations/:cid", wantsBody = true, handle = handleConversations),
    AdminExtensionBackofficeAuthRoute("DELETE", s"$apiPath/workspaces/:id/chat/conversations/:cid", wantsBody = false, handle = handleConversations),
  )
}

/**
 * The completion of the test chat on the admin api, on behalf of the user the `AI-Studio-User-Email` header names
 * (AI Studio Enterprise, tests): served like the backoffice route, with that user as the request user. Naming
 * someone is attributing calls to them, so only who can write the workspace can, as for AI Studio.
 */
trait McpStudioChatApi extends McpStudioApps {

  import AiStudioApiError.*
  import StudioForm.*

  private val Email = "^[^@\\s]+@[^@\\s]+$".r

  protected def chatRoutes: Seq[AdminExtensionAdminApiRoute] = Seq(
    // the models the chat can pick on a provider, as the backoffice route lists them
    route("GET", "/workspaces/:id/chat/models/:pid", wantsBody = false) {
      withWorkspace { _ =>
        val pid = call.param("pid")
        // the user the listing is made for, when named (some providers list per user)
        val user = call.req.headers.get("AI-Studio-User-Email").map(_.trim).filter(e => Email.matches(e)).map(e => extension.studio.studioUser(e, e))
        Providers.get(pid).flatMap {
          case None => Future.failed(notFound("provider not found"))
          case Some(_) => extension.states.provider(pid) match {
            case None    => Future.failed(notFound("provider not found"))
            case Some(p) => extension.mcpStudio.chat.providerModels(p, user).map(ok(_))
          }
        }
      }
    },
    route("POST", "/workspaces/:id/chat/completions", wantsBody = true) {
      withWorkspace { ws =>
        writable(ws)
        val email = call.req.headers.get("AI-Studio-User-Email").map(_.trim).filter(_.nonEmpty).getOrElse(throw badRequest("the 'AI-Studio-User-Email' header is required"))
        if (!Email.matches(email)) throw badRequest("the 'AI-Studio-User-Email' header must be an email")
        val name = call.req.headers.get("AI-Studio-User-Name")
          .map(n => scala.util.Try(java.net.URLDecoder.decode(n, java.nio.charset.StandardCharsets.UTF_8)).getOrElse(n).trim)
          .filter(_.nonEmpty)
          .getOrElse(email)
        val pid = string(call.form, "provider").getOrElse(throw badRequest("'provider' is required"))
        Providers.get(pid).flatMap {
          case None => Future.failed(notFound("provider not found"))
          case Some(_) => extension.states.provider(pid) match {
            case None    => Future.failed(notFound("provider not found"))
            case Some(p) => extension.mcpStudio.chat.complete(call.form, p, extension.studio.studioUser(email, name), call.req)
          }
        }
      }
    },
  )
}
