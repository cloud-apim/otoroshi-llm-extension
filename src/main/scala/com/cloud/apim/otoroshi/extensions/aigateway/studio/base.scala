package com.cloud.apim.otoroshi.extensions.aigateway.studio

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.api.{Resource, WriteAction}
import otoroshi.env.Env
import otoroshi.events.{AdminApiEvent, Audit}
import otoroshi.models.ApiKey
import otoroshi.next.extensions.*
import otoroshi.security.IdGenerator
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.{RequestHeader, Result, Results}

import java.text.Normalizer
import java.time.Instant
import java.time.temporal.ChronoUnit
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/**
 * What the admin apis of the studios of the extension (AI Studio, MCP Studio) share: the access to the entities
 * through the resource access of the admin api, with the rights of the caller and an audit event for every write,
 * the routes of the api, and the helpers that build ids, slugs and plugin instances.
 *
 * Every entity read or written is checked against the rights of the caller the way the generic admin api checks
 * them (see `AiStudioApiRequest`): what a caller cannot read does not exist for it, what it cannot write is refused.
 */
abstract class StudioApiBase(env: Env, ext: AiExtension) {

  import AiStudioApiError.*

  protected given ec: ExecutionContext = env.otoroshiExecutionContext
  protected given mat: Materializer = env.otoroshiMaterializer
  protected given ev: Env = env

  // for the parts of an api written as traits (see McpStudioApi)
  protected final def environment: Env = env
  protected final def extension: AiExtension = ext

  protected def logger: Logger

  /** where the admin api of the studio is served */
  def apiPath: String

  /** the start of the message of the audit events of its writes (`AI Studio api created a route`) */
  protected def auditLabel: String

  /** the metadata naming the workspace an entity belongs to */
  protected def metaWorkspaceKey: String

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // entities, through the resource access of the admin api
  /////////////////////////////////////////////////////////////////////////////////////////////////

  // `located`: the entity with the location its rights are checked on, when it carries none itself (a team, see
  // `teamLocated`)
  protected final class Entities(group: String, plural: String, located: JsObject => JsObject = identity) {

    private def lookup: Option[Resource] = env.allResources.resources.find(r => r.group == group && r.pluralName == plural)

    private def resource: Resource = lookup.getOrElse(throw AiStudioApiError(500, "internal_error", s"the resource $group/$plural is not available"))

    def idOf(entity: JsValue): String = entity.select(resource.access.idFieldName()).asOptString.getOrElse("")

    // datastore reads, not the in-memory state, so what was just written is always returned. Whatever the
    // caller cannot read is left out, as the generic admin api does
    def all()(using call: AiStudioApiRequest): Future[Seq[JsObject]] = everything().map(_.filter(e => call.canUserReadJson(located(e))))

    // every entity, readable by the caller or not: only to keep what must stay unique unique
    def everything(): Future[Seq[JsObject]] = lookup match {
      case None    => Seq.empty[JsObject].vfuture
      case Some(r) => r.access.findAll(r.version.name).map(_.collect { case o: JsObject => o })
    }

    def list(wsId: String)(using call: AiStudioApiRequest): Future[Seq[JsObject]] = all().map(_.filter(e => metaOf(e, metaWorkspaceKey).contains(wsId)))

    def get(id: String)(using call: AiStudioApiRequest): Future[Option[JsObject]] = {
      val r = resource
      r.access.findOne(r.version.name, id).map(_.collect { case o: JsObject if call.canUserReadJson(located(o)) => o })
    }

    def template(params: Map[String, String] = Map.empty): JsObject = {
      val r = resource
      r.access.template(r.version.name, params, None).asOpt[JsObject].getOrElse(Json.obj())
    }

    def create(entity: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = write(entity, WriteAction.Create)

    def canWrite(entity: JsObject)(using call: AiStudioApiRequest): Boolean = call.canUserWriteJson(located(entity))

    def canRead(entity: JsObject)(using call: AiStudioApiRequest): Boolean = call.canUserReadJson(located(entity))

    def update(entity: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = write(entity, WriteAction.Update)

    private def write(entity: JsObject, action: WriteAction)(using call: AiStudioApiRequest): Future[JsObject] = {
      val r = resource
      val version = r.version.name
      val id = idOf(entity)
      r.access.findOne(version, id).flatMap { old =>
        (action, old) match {
          case (WriteAction.Create, Some(_)) => Future.failed(conflict(s"${r.singularName} '$id' already exists"))
          case (WriteAction.Update, None)    => Future.failed(notFound(s"${r.singularName} '$id' not found"))
          case (WriteAction.Update, Some(o)) if !call.canUserReadJson(located(o.asObject)) => Future.failed(notFound(s"${r.singularName} '$id' not found"))
          case _ if !call.canUserWriteJson(located(entity)) || old.exists(o => !call.canUserWriteJson(located(o.asObject))) =>
            Future.failed(forbidden(s"you cannot write the ${r.singularName} '$id'"))
          case _ =>
            r.access.validateToJson(entity, r.singularName, Right(None)) match {
              case JsError(errors) =>
                Future.failed(badRequest(s"invalid ${r.singularName}: ${errors.map { case (path, errs) => s"$path ${errs.flatMap(_.messages).mkString(", ")}" }.mkString(", ")}"))
              case JsSuccess(_, _) =>
                val update = action == WriteAction.Update
                r.access.create(version, r.singularName, if (update) id.some else None, entity, action, old).flatMap {
                  case Left(err) => Future.failed(badRequest(s"invalid ${r.singularName}: ${err.stringify}"))
                  case Right(saved) =>
                    audit(s"${if (update) "UPDATE" else "CREATE"}_${r.singularName.toUpperCase}", s"$auditLabel ${if (update) "updated" else "created"} a ${r.singularName}", entity)
                    saved.asObject.vfuture
                }
            }
        }
      }
    }

    def delete(id: String)(using call: AiStudioApiRequest): Future[Unit] = {
      val r = resource
      r.access.findOne(r.version.name, id).flatMap {
        case Some(o) if !call.canUserReadJson(located(o.asObject)) => Future.failed(notFound(s"${r.singularName} '$id' not found"))
        case Some(o) if !call.canUserWriteJson(located(o.asObject)) => Future.failed(forbidden(s"you cannot delete the ${r.singularName} '$id'"))
        case _ =>
          r.access.deleteOne(r.version.name, id, r.singularName).flatMap {
            case Left(err) => Future.failed(badRequest(s"unable to delete ${r.singularName} '$id': ${err.stringify}"))
            case Right(_) =>
              audit(s"DELETE_${r.singularName.toUpperCase}", s"$auditLabel deleted a ${r.singularName}", Json.obj("id" -> id))
              ().vfuture
          }
      }
    }
  }

  protected def audit(action: String, message: String, meta: JsValue)(using call: AiStudioApiRequest): Unit = {
    Audit.send(AdminApiEvent(
      env.snowflakeGenerator.nextIdStr(),
      env.env,
      Some(call.apikey),
      // the backoffice user, for a call relayed by the backoffice
      call.user,
      action,
      message,
      call.req.theIpAddress,
      call.req.theUserAgent,
      meta
    ))
  }

  protected val AiGroup = "ai-gateway.extensions.cloud-apim.com"
  protected val Routes = new Entities("proxy.otoroshi.io", "routes")
  protected val Apikeys = new Entities("apim.otoroshi.io", "apikeys")
  // A team has no `_loc`: it is in its tenant, and is its own team. Its rights are checked on that location, or on
  // the one it is created with (the location of the entities of its workspace).
  protected def teamLocated(team: JsObject): JsObject =
    if (team.value.contains("_loc")) team
    else
      team ++ Json.obj(
        "_loc" -> Json.obj(
          "tenant" -> team.select("tenant").asOptString.getOrElse("default"),
          "teams"  -> Json.arr(team.select("id").asOptString.getOrElse(""))
        )
      )

  protected val Teams = new Entities("organize.otoroshi.io", "teams", teamLocated)
  protected val Providers = new Entities(AiGroup, "providers")
  protected val Contexts = new Entities(AiGroup, "prompt-contexts")
  protected val Functions = new Entities(AiGroup, "tool-functions")
  protected val McpConnectors = new Entities(AiGroup, "mcp-connectors")
  protected val McpVirtualServers = new Entities(AiGroup, "mcp-virtual-servers")
  protected val SearchEngines = new Entities(AiGroup, "search-engines")
  protected val Budgets = new Entities(AiGroup, "ai-budgets")

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // helpers
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789".toCharArray.map(_.toString)

  protected def randomId(size: Int): String = IdGenerator.token(alphabet, size)

  protected def stripAccents(value: String): String = Normalizer.normalize(value.toLowerCase, Normalizer.Form.NFD).replaceAll("[\\u0300-\\u036f]", "")

  protected def slugify(value: String): String = stripAccents(value).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "").take(48)

  protected def metaOf(entity: JsValue, key: String): Option[String] = entity.select("metadata").select(key).asOptString

  protected def objOf(value: JsLookupResult): JsObject = value.asOpt[JsObject].getOrElse(Json.obj())

  protected def stringsOf(value: JsLookupResult): Seq[String] = value.asOpt[Seq[String]].getOrElse(Seq.empty)

  protected def optString(value: Option[String]): JsValue = value.map(JsString.apply).getOrElse(JsNull)

  protected def nonEmptyString(value: JsLookupResult): Option[String] = value.asOptString.filter(_.nonEmpty)

  protected def sequentially[A](items: Seq[A])(f: A => Future[Any]): Future[Unit] =
    items.foldLeft(().vfuture) { (acc, item) => acc.flatMap(_ => f(item).map(_ => ())) }

  protected def nowIso(): String = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString

  protected def pluginsOf(route: JsObject): Seq[JsObject] = route.select("plugins").asOpt[Seq[JsObject]].getOrElse(Seq.empty)

  protected def findPlugin(route: JsObject, plugin: String): Option[JsObject] = pluginsOf(route).find(_.select("plugin").asOptString.contains(plugin))

  protected def pluginInstance(plugin: String, config: JsObject, index: JsObject = Json.obj(), enabled: Boolean = true): JsObject = Json.obj(
    "enabled" -> enabled,
    "debug" -> false,
    "plugin" -> plugin,
    "include" -> Json.arr(),
    "exclude" -> Json.arr(),
    "config" -> config,
    "bound_listeners" -> Json.arr(),
    "plugin_index" -> index,
  )

  protected def updatePlugin(route: JsObject, plugin: String)(f: JsObject => JsObject): JsObject =
    route ++ Json.obj("plugins" -> pluginsOf(route).map(p => if (p.select("plugin").asOptString.contains(plugin)) f(p) else p))

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // routes
  /////////////////////////////////////////////////////////////////////////////////////////////////

  protected def route(method: String, path: String, wantsBody: Boolean = false)(handle: AiStudioApiRequest ?=> Future[Result]): AdminExtensionAdminApiRoute =
    AdminExtensionAdminApiRoute(
      method = method,
      path = s"$apiPath$path",
      wantsBody = wantsBody,
      handle = (ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]]) => {
        val fuBody: Future[JsValue] = body match {
          case None => JsNull.vfuture
          case Some(src) => src.runFold(ByteString.empty)(_ ++ _).map { bytes =>
            if (bytes.isEmpty) JsNull else Try(Json.parse(bytes.utf8String)).getOrElse(throw badRequest("the body is not valid json"))
          }
        }
        fuBody.flatMap(json => handle(using AiStudioApiRequest(ctx, req, apikey, json))).recover {
          case e: AiStudioApiError => e.result
          case e: Throwable =>
            logger.error(s"error while handling ${auditLabel.toLowerCase} call $method ${req.path}", e)
            Results.InternalServerError(Json.obj("error" -> "internal_error", "error_description" -> e.getMessage))
        }
      }
    )

  protected def call(using r: AiStudioApiRequest): AiStudioApiRequest = r

  protected def ok(json: JsValue): Result = Results.Ok(json)

  // the build of the extension, when it runs from its jar
  protected val version: String = Option(getClass.getPackage).flatMap(p => Option(p.getImplementationVersion)).getOrElse("dev")
}
