package com.cloud.apim.otoroshi.extensions.aigateway.studio

import com.cloud.apim.otoroshi.extensions.aigateway.catalog.{FreeOffer, FreeOffers, ModelsMetadata}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiBudget, AiProvider, ApikeyOwner, BudgetPartition}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.{QuotaMemory, SystemOneProviders}
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.actions.ApiActionContextCapable
import otoroshi.api.{Resource, WriteAction}
import otoroshi.env.Env
import otoroshi.events.{AdminApiEvent, Audit}
import otoroshi.models.{ApiKey, TenantId}
import otoroshi.next.analytics.queries.{AnalyticsRuntime, Filters}
import otoroshi.next.extensions.*
import otoroshi.security.IdGenerator
import otoroshi.utils.TypedMap
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.{RequestHeader, Result, Results}

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.time.{Instant, LocalDate, ZoneOffset}
import java.time.temporal.ChronoUnit
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try
import scala.util.control.NoStackTrace

final case class AiStudioApiError(status: Int, error: String, description: String) extends RuntimeException(description) with NoStackTrace {
  def result: Result = Results.Status(status)(Json.obj("error" -> error, "error_description" -> description))
}

object AiStudioApiError {
  def badRequest(description: String): AiStudioApiError = AiStudioApiError(400, "bad_request", description)
  def forbidden(description: String): AiStudioApiError = AiStudioApiError(403, "forbidden", description)
  def notFound(description: String): AiStudioApiError = AiStudioApiError(404, "not_found", description)
  def conflict(description: String): AiStudioApiError = AiStudioApiError(409, "conflict", description)
}

/**
 * A call of the studio api, with the rights of its caller. Otoroshi checks nothing on the admin api routes of an
 * extension: the rights are the ones the generic admin api applies, read the same way. An api key gets the rights
 * of its `otoroshi-access-rights` metadata (none at all means no restriction), a call relayed by the backoffice
 * (`/bo/api/proxy`) the rights of its user, and `Otoroshi-Tenant` is the tenant the caller works in.
 */
final case class AiStudioApiRequest(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: JsValue) extends ApiActionContextCapable {
  override def apiKey: ApiKey = apikey
  override def request: RequestHeader = req
  def param(name: String): String = ctx.named(name).getOrElse("--")
  def flag(name: String): Boolean = req.getQueryString(name).contains("true")
  // the same call, made by a caller who works in another tenant
  def inTenant(tenant: String): AiStudioApiRequest = copy(req = req.withHeaders(req.headers.replace("Otoroshi-Tenant" -> tenant)))
  def form: JsObject = body match {
    case o: JsObject => o
    case JsNull      => Json.obj()
    case _           => throw AiStudioApiError.badRequest("the body must be a json object")
  }
}

/**
 * Reads the fields of an api body the way the studio forms read their inputs: absent means "keep the
 * current value", `null` means "no value".
 */
private object StudioForm {

  import AiStudioApiError.badRequest

  def has(o: JsObject, key: String): Boolean = o.value.contains(key)

  def string(o: JsObject, key: String): Option[String] = o.value.get(key).flatMap {
    case JsString(s)  => Some(s)
    case JsNumber(n)  => Some(n.toString)
    case JsBoolean(b) => Some(b.toString)
    case JsNull       => None
    case _            => throw badRequest(s"'$key' must be a string")
  }

  def boolean(o: JsObject, key: String): Option[Boolean] = o.value.get(key).flatMap {
    case JsBoolean(b)     => Some(b)
    case JsString("true")  => Some(true)
    case JsString("false") => Some(false)
    case JsNull           => None
    case _                => throw badRequest(s"'$key' must be a boolean")
  }

  def number(o: JsObject, key: String): Option[BigDecimal] = o.value.get(key).flatMap {
    case JsNumber(n)                 => Some(n)
    case JsString(s) if s.trim.isEmpty => None
    case JsString(s)                 => Some(Try(BigDecimal(s.trim)).getOrElse(throw badRequest(s"'$key' must be a number")))
    case JsNull                      => None
    case _                           => throw badRequest(s"'$key' must be a number")
  }

  def strings(o: JsObject, key: String): Option[Seq[String]] = o.value.get(key).map {
    case JsArray(values) => values.toSeq.map {
      case JsString(s) => s
      case _           => throw badRequest(s"'$key' must be an array of strings")
    }
    case JsNull          => Seq.empty
    case _               => throw badRequest(s"'$key' must be an array of strings")
  }

  def obj(o: JsObject, key: String): Option[JsObject] = o.value.get(key).flatMap {
    case v: JsObject => Some(v)
    case JsNull      => None
    case _           => throw badRequest(s"'$key' must be an object")
  }
}

/**
 * Admin api of AI Studio, scoped by workspace, served under `/api/extensions/cloud-apim/extensions/ai-extension/studio`.
 *
 * It produces exactly the entities the studio front (`ui/ai-studio/src/lib`) creates through the generic admin
 * api: every write goes through the same resource access (json format, write validation, audit event), with the
 * same ids, metadata, locations and plugin configs. Every entity read or written is checked against the rights
 * of the caller the way the generic admin api checks them (see `AiStudioApiRequest`): what a caller cannot read
 * does not exist for it, what it cannot write is refused.
 */
class AiStudioApi(env: Env, ext: AiExtension) extends StudioApiBase(env, ext) {

  import AiStudioApiError.*
  import StudioForm.*

  override protected val logger: Logger = Logger("otoroshi-extension-ai-studio-api")

  val apiPath = "/api/extensions/cloud-apim/extensions/ai-extension/studio"

  // the entities, the audit events and the routes are the ones of StudioApiBase (studio/base.scala)
  override protected def auditLabel: String = "AI Studio api"
  override protected def metaWorkspaceKey: String = MetaWorkspace


  private final case class Modality(id: String, entities: Entities, refs: Option[String], kind: String)

  private val modalities: Seq[Modality] = Seq(
    Modality("text", Providers, Some("language_model_refs"), "provider"),
    Modality("embedding", new Entities(AiGroup, "embedding-models"), Some("embedding_model_refs"), "embedding-model"),
    Modality("image", new Entities(AiGroup, "image-models"), Some("image_model_refs"), "image-model"),
    Modality("audio", new Entities(AiGroup, "audio-models"), Some("audio_model_refs"), "audio-model"),
    Modality("moderation", new Entities(AiGroup, "moderation-models"), Some("moderation_model_refs"), "moderation-model"),
    Modality("ocr", new Entities(AiGroup, "ocr-models"), Some("ocr_model_refs"), "ocr-model"),
    Modality("video", new Entities(AiGroup, "video-models"), None, "video-model"),
    Modality("decision", new Entities(AiGroup, "decision-models"), Some("decision_model_refs"), "decision-model"),
  )

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // helpers (same as ui/ai-studio/src/lib/entities.js and workspaces.js)
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private val MetaFlag = "ai_studio"
  private val MetaWorkspace = "ai_studio_workspace"
  private val MetaKind = "ai_studio_kind"
  private val MetaConnection = "ai_studio_connection"
  private val MetaDisabled = "ai_studio_disabled"
  private val MetaKeyLimit = "ai_studio_key_limit"
  // the free offer a provider was connected from, with who accepted its conditions, when, and which version of them
  private val MetaFreeOffer = FreeOffers.offerKey
  private val MetaFreeAcceptedBy = "ai_studio_free_offer_accepted_by"
  private val MetaFreeAcceptedAt = "ai_studio_free_offer_accepted_at"
  private val MetaFreeVersion = "ai_studio_free_offer_version"
  // the router over the free offers of a workspace, and the workspace made to try them
  private val MetaFreeRouter = FreeOffers.routerKey
  private val MetaFreeWorkspace = "ai_studio_free_workspace"
  // the person the usage of an api key counts for, in the analytics and the budgets scoped to users
  private val MetaOwner = ApikeyOwner.MetadataKey
  private val OwnerPattern = "^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+$".r
  // the models an api key may use, comma separated regular expressions (see decorators/models.scala)
  private val MetaModelsInclude = "ai_models_include"
  private val MetaModelsExclude = "ai_models_exclude"

  // A secret a client was shown masked (AI Studio Enterprise masks them) comes back as this sentinel: it stands for
  // the value already stored
  val SecretSentinel = "__ai_studio_secret__"

  private def unmasked(form: JsObject, current: JsValue): JsObject = JsObject(form.fields.flatMap {
    case (key, JsString(SecretSentinel)) => current.select(key).asOpt[JsValue].map(key -> _)
    case (key, o: JsObject)              => Some(key -> unmasked(o, current.select(key).asOpt[JsValue].getOrElse(Json.obj())))
    case other                           => Some(other)
  })

  private val OpenAiCompatPlugin = "cp:otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.OpenAiCompatApi"
  private val ConsumerPresetPlugin = "cp:otoroshi.next.plugins.MandatoryConsumerPreset"
  private val IpAllowPlugin = "cp:otoroshi.next.plugins.IpAddressAllowedList"
  private val IpBlockPlugin = "cp:otoroshi.next.plugins.IpAddressBlockList"
  private val LegacyStudioConsumerPlugin = "cp:otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.AiStudioConsumer"

  private val VirtualKinds = Seq("loadbalancer", "otoroshi")

  // connection names become the model prefix (`<name>/<model>`)
  private def connectionName(value: String): String =
    stripAccents(value).replaceAll("[^a-z0-9_]+", "_").replaceAll("_+", "_").replaceAll("^_+|_+$", "").take(40)

  private def teamIdOf(wsId: String): String = s"team_ai_studio_$wsId"
  private def routeIdOf(wsId: String): String = s"route_ai_studio_$wsId"
  private def consumerTagOf(wsId: String): String = s"ai_studio_ws_$wsId"

  private def workspaceMetadata(wsId: String, kind: String, extra: (String, String)*): JsObject =
    Json.obj(MetaFlag -> "true", MetaWorkspace -> wsId, MetaKind -> kind) ++ JsObject(extra.map { case (k, v) => k -> JsString(v) })

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // workspaces
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private final case class Workspace(id: String, route: JsObject) {
    // entities of the workspace get the location of its route (the workspace team and the teams of its creator)
    def location: JsObject = route.select("_loc").asOpt[JsObject].getOrElse(Json.obj("tenant" -> "default", "teams" -> Json.arr(teamIdOf(id))))
    def tenant: String = location.select("tenant").asOptString.getOrElse("default")
    def compat: JsObject = compatConfigOf(route)
  }

  private def workspace(wsId: String)(using call: AiStudioApiRequest): Future[Workspace] = Routes.get(routeIdOf(wsId)).flatMap {
    case Some(route) if metaOf(route, MetaWorkspace).contains(wsId) => Workspace(wsId, route).vfuture
    case _ => Future.failed(notFound("workspace not found"))
  }

  private def isWorkspaceRoute(route: JsObject): Boolean = metaOf(route, MetaKind).contains("workspace")

  private def workspaceRoutes()(using call: AiStudioApiRequest): Future[Seq[JsObject]] = Routes.all().map(_.filter(isWorkspaceRoute))

  // The location of the entities of a new workspace (see `workspaceLocation` in lib/workspaces.js): its team, and
  // for a caller who is not an admin of the tenant, the teams it can write in that tenant, so it still sees what it
  // creates.
  private def locationOf(wsId: String, tenant: String)(using call: AiStudioApiRequest): JsObject = {
    val teams = call.backOfficeUser match {
      case Right(Some(user)) if !(user.rights.superAdmin || user.rights.tenantAdmin(TenantId(tenant))) =>
        user.rights.rights
          .filter(r => r.tenant.value == "*" || r.tenant.value == tenant)
          .flatMap(_.teams)
          .filter(t => t.canWrite && !t.value.startsWith("*"))
          .map(_.value)
      case _ => Seq.empty
    }
    Json.obj("tenant" -> tenant, "teams" -> (teamIdOf(wsId) +: teams).distinct)
  }

  // Whether the caller can create a workspace in a tenant: write there the team of a new workspace, with the rights
  // its creation is checked with, as if it worked in that tenant
  private def canCreateWorkspaceIn(tenant: String)(using call: AiStudioApiRequest): Boolean = {
    val there = call.inTenant(tenant)
    val probe = "probe"
    Teams.canWrite(Json.obj("id" -> teamIdOf(probe), "tenant" -> tenant, "_loc" -> locationOf(probe, tenant)(using there)))(using there)
  }

  // the organizations (tenants) the caller can create a workspace in, by name
  private def organizations()(using call: AiStudioApiRequest): Future[Seq[JsObject]] =
    env.datastores.tenantDataStore.findAll().map { tenants =>
      tenants.filter(t => canCreateWorkspaceIn(t.id.value)).sortBy(_.name.toLowerCase).map(t => Json.obj("id" -> t.id.value, "name" -> t.name))
    }

  private def compatConfigOf(route: JsObject): JsObject = findPlugin(route, OpenAiCompatPlugin).map(p => objOf(p.select("config"))).getOrElse(Json.obj())

  // the plugins every workspace route carries, the ip lists being only enabled with at least one address
  private def ensureStudioPlugins(route: JsObject): JsObject = {
    val plugins = pluginsOf(route).filterNot(_.select("plugin").asOptString.contains(LegacyStudioConsumerPlugin))
    def has(plugin: String) = plugins.exists(_.select("plugin").asOptString.contains(plugin))
    val head = Seq(
      Option.when(!has(IpAllowPlugin))(pluginInstance(IpAllowPlugin, Json.obj("addresses" -> Json.arr()), Json.obj("validate_access" -> 0), enabled = false)),
      Option.when(!has(IpBlockPlugin))(pluginInstance(IpBlockPlugin, Json.obj("addresses" -> Json.arr()), Json.obj("validate_access" -> 1), enabled = false)),
    ).flatten
    route ++ Json.obj("plugins" -> (head ++ plugins))
  }

  // a route created by an earlier version of the studio: its next update repairs it (see ensureStudioPlugins)
  private def needsRepair(route: JsObject): Boolean = {
    def has(plugin: String) = findPlugin(route, plugin).isDefined
    !has(IpAllowPlugin) || !has(IpBlockPlugin) || has(LegacyStudioConsumerPlugin)
  }

  private def ipAddressesOf(route: JsObject, plugin: String): Seq[String] = findPlugin(route, plugin).map(p => stringsOf(p.select("config").select("addresses"))).getOrElse(Seq.empty)

  private def setIpAddresses(route: JsObject, plugin: String, addresses: Seq[String]): JsObject =
    updatePlugin(ensureStudioPlugins(route), plugin) { p =>
      p ++ Json.obj("config" -> (objOf(p.select("config")) ++ Json.obj("addresses" -> addresses)), "enabled" -> addresses.nonEmpty)
    }

  private def setOpenAiConfig(route: JsObject, patch: JsObject): JsObject =
    updatePlugin(route, OpenAiCompatPlugin)(p => p ++ Json.obj("config" -> (objOf(p.select("config")) ++ patch)))

  private def exposureFor(slug: String, config: AiStudioConfig): (String, String) =
    if (config.exposure == "path") (config.domain(env), s"/$slug${config.routePath}")
    else (s"$slug.${config.domain(env)}", config.routePath)

  private def domainOf(route: JsObject): String = route.select("frontend").select("domains").asOpt[Seq[String]].flatMap(_.headOption).getOrElse("")

  private def baseUrlOf(route: JsObject, config: AiStudioConfig): String = {
    val domain = domainOf(route)
    val idx = domain.indexOf('/')
    val (host, path) = if (idx > -1) (domain.substring(0, idx), domain.substring(idx)) else (domain, "")
    s"${config.publicScheme(env)}://$host${config.publicPort(env)}$path"
  }

  private def slugOf(route: JsObject, config: AiStudioConfig): String = {
    val domain = domainOf(route)
    if (config.exposure == "path") domain.split("/").lift(1).getOrElse("")
    else domain.split("/").headOption.getOrElse("").split("\\.").headOption.getOrElse("")
  }

  // What the caller can do on a workspace, in the permissions of AI Studio (see ui/ai-studio/src/core/ops.js):
  // who can read its route reads it, chats and sees its usage, who can write it does everything else
  private val readPermissions = Seq("workspace:read", "chat:use", "usage:own", "config:read", "activity:read")
  private val writePermissions = readPermissions ++ Seq("config:write", "keys:own", "keys:manage", "workspace:delete")

  private def permissionsOn(route: JsObject)(using call: AiStudioApiRequest): Seq[String] =
    if (call.canUserWriteJson(route)) writePermissions else if (call.canUserReadJson(route)) readPermissions else Seq.empty

  private def workspaceJson(route: JsObject, config: AiStudioConfig)(using call: AiStudioApiRequest): JsObject = {
    val wsId = metaOf(route, MetaWorkspace).getOrElse("")
    val compat = compatConfigOf(route)
    val client = route.select("backend").select("client")
    Json.obj(
      "id" -> wsId,
      "name" -> route.select("name").asOptString.getOrElse(wsId),
      "description" -> route.select("description").asOptString.getOrElse(""),
      "enabled" -> route.select("enabled").asOptBoolean.getOrElse(true),
      "slug" -> slugOf(route, config),
      "base_url" -> baseUrlOf(route, config),
      "tenant" -> route.select("_loc").select("tenant").asOptString.getOrElse("default"),
      "route_id" -> routeIdOf(wsId),
      "team_id" -> teamIdOf(wsId),
      // the virtual MCP server the route serves on `<base url>/mcp`, if any
      "mcp_server_ref" -> optString(mcpServerRefOf(route)),
      // an empty PATCH repairs it
      "needs_repair" -> needsRepair(route),
      "permissions" -> permissionsOn(route),
      "settings" -> Json.obj(
        "call_timeout" -> client.select("call_timeout").asOpt[Long].filter(_ > 0).getOrElse(600000L),
        "global_timeout" -> client.select("global_timeout").asOpt[Long].filter(_ > 0).getOrElse(600000L),
        "max_size_upload" -> compat.select("max_size_upload").asOpt[Long].filter(_ > 0).getOrElse(104857600L),
        "decode_images" -> compat.select("decode_images").asOpt[Boolean].getOrElse(false),
        "allowed_ip_addresses" -> ipAddressesOf(route, IpAllowPlugin),
        "blocked_ip_addresses" -> ipAddressesOf(route, IpBlockPlugin),
      ),
    )
  }

  // A new workspace goes in the organization (tenant) named by `organization`, the caller being able to write there.
  // A studio that names none creates it in the tenant it works in (`Otoroshi-Tenant`), as it always did
  private def createWorkspace(form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] =
    string(form, "organization").map(_.trim).filter(_.nonEmpty) match {
      case None => createWorkspaceInCurrentTenant(form)
      case Some(organization) =>
        env.datastores.tenantDataStore.findById(organization).flatMap {
          case None => Future.failed(badRequest(s"the organization '$organization' does not exist"))
          case Some(_) if !canCreateWorkspaceIn(organization) => Future.failed(forbidden(s"you cannot create a workspace in the organization '$organization'"))
          case Some(_) => createWorkspaceInCurrentTenant(form)(using call.inTenant(organization))
        }
    }

  private def createWorkspaceInCurrentTenant(form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    val config = AiStudioConfig.current(env)
    val name = string(form, "name").map(_.trim).filter(_.nonEmpty).getOrElse(throw badRequest("'name' is required"))
    val description = string(form, "description").getOrElse("")
    val wsId = randomId(12)
    val finalSlug = Some(slugify(string(form, "slug").map(_.toLowerCase).filter(_.nonEmpty).getOrElse(name))).filter(_.nonEmpty).getOrElse(wsId)
    val tenant = call.currentTenant.value
    val location = locationOf(wsId, tenant)
    val (host, path) = exposureFor(finalSlug, config)
    // two workspaces cannot share a slug, whoever can see them: they would answer on the same domain
    Routes.everything().map(_.filter(isWorkspaceRoute)).flatMap { existing =>
      if (existing.exists(r => slugOf(r, config) == finalSlug)) {
        Future.failed(conflict(s"a workspace already uses '$finalSlug'"))
      } else {
        Teams.create(Json.obj(
          "_loc" -> location,
          "id" -> teamIdOf(wsId),
          "tenant" -> tenant,
          "name" -> s"AI Studio - $name",
          "description" -> description,
          "tags" -> Json.arr(),
          "metadata" -> workspaceMetadata(wsId, "team"),
        )).flatMap { _ =>
          val template = Routes.template()
          val frontend = objOf(template.select("frontend"))
          val backend = objOf(template.select("backend"))
          val route = template ++ Json.obj(
            "_loc" -> location,
            "id" -> routeIdOf(wsId),
            "name" -> name,
            "description" -> description,
            "tags" -> Json.arr(),
            "metadata" -> workspaceMetadata(wsId, "workspace"),
            "enabled" -> true,
            "debug_flow" -> false,
            "capture" -> false,
            "export_reporting" -> false,
            "groups" -> Json.arr("default"),
            "frontend" -> (frontend ++ Json.obj("domains" -> Json.arr(s"$host$path"), "strip_path" -> true, "exact" -> false)),
            "backend" -> (backend ++ Json.obj(
              "targets" -> Json.arr(Json.obj(
                "id" -> "target_1",
                "hostname" -> "request.otoroshi.io",
                "port" -> 443,
                "tls" -> true,
                "weight" -> 1,
                "backup" -> false,
                "predicate" -> Json.obj("type" -> "AlwaysMatch"),
                "protocol" -> "HTTP/1.1",
                "ip_address" -> JsNull,
                "tls_config" -> Json.obj("certs" -> Json.arr(), "trusted_certs" -> Json.arr(), "enabled" -> false, "loose" -> false, "trust_all" -> false),
              )),
              "root" -> "/",
              "rewrite" -> false,
              "load_balancing" -> Json.obj("type" -> "RoundRobin"),
              "client" -> (objOf(backend.select("client")) ++ Json.obj(
                "call_timeout" -> 600000,
                "call_and_stream_timeout" -> 600000,
                "global_timeout" -> 600000,
                "idle_timeout" -> 600000,
              )),
            )),
            "plugins" -> Json.arr(
              pluginInstance(IpAllowPlugin, Json.obj("addresses" -> Json.arr()), Json.obj("validate_access" -> 0), enabled = false),
              pluginInstance(IpBlockPlugin, Json.obj("addresses" -> Json.arr()), Json.obj("validate_access" -> 1), enabled = false),
              pluginInstance(ConsumerPresetPlugin, Json.obj("ref" -> JsNull, "tags" -> Json.arr(consumerTagOf(wsId)))),
              pluginInstance(OpenAiCompatPlugin, Json.obj(
                "language_model_refs" -> Json.arr(),
                "audio_model_refs" -> Json.arr(),
                "image_model_refs" -> Json.arr(),
                "ocr_model_refs" -> Json.arr(),
                "embedding_model_refs" -> Json.arr(),
                "moderation_model_refs" -> Json.arr(),
                "decision_model_refs" -> Json.arr(),
                "context_refs" -> Json.arr(),
                "max_size_upload" -> 104857600,
                "decode_images" -> false,
                "use_open_response_for_responses" -> false,
                "response_headers" -> false,
                "response_headers_include_costs" -> true,
              )),
            ),
          )
          Routes.create(route).recoverWith { case e: Throwable =>
            Teams.delete(teamIdOf(wsId)).recover { case _ => () }.flatMap(_ => Future.failed(e))
          }.map(created => workspaceJson(created, config))
        }
      }
    }
  }

  private def updateWorkspaceRoute(wsId: String)(mutate: JsObject => JsObject)(using call: AiStudioApiRequest): Future[JsObject] =
    workspace(wsId).flatMap(ws => Routes.update(ensureStudioPlugins(mutate(ws.route))))

  private def updateWorkspace(wsId: String, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    val config = AiStudioConfig.current(env)
    for {
      ws <- workspace(wsId)
      others <- Routes.everything().map(_.filter(r => isWorkspaceRoute(r) && !metaOf(r, MetaWorkspace).contains(wsId)))
      current = workspaceJson(ws.route, config)
      settings = current.select("settings")
      name = string(form, "name").getOrElse(current.select("name").asString).trim
      _ = if (name.isEmpty) throw badRequest("'name' cannot be empty")
      description = if (has(form, "description")) string(form, "description").getOrElse("") else current.select("description").asString
      currentSlug = slugOf(ws.route, config)
      slug = Some(slugify(string(form, "slug").getOrElse(currentSlug))).filter(_.nonEmpty).getOrElse(currentSlug)
      _ = if (slug != currentSlug && others.exists(r => slugOf(r, config) == slug)) throw conflict(s"a workspace already uses '$slug'")
      callTimeout = number(form, "call_timeout").map(_.toLong).getOrElse(settings.select("call_timeout").as[Long])
      globalTimeout = number(form, "global_timeout").map(_.toLong).getOrElse(settings.select("global_timeout").as[Long])
      maxSizeUpload = number(form, "max_size_upload").map(_.toLong).getOrElse(settings.select("max_size_upload").as[Long])
      decodeImages = boolean(form, "decode_images").getOrElse(settings.select("decode_images").as[Boolean])
      allowed = strings(form, "allowed_ip_addresses").getOrElse(stringsOf(settings.select("allowed_ip_addresses")))
      blocked = strings(form, "blocked_ip_addresses").getOrElse(stringsOf(settings.select("blocked_ip_addresses")))
      (host, path) = exposureFor(slug, config)
      route <- updateWorkspaceRoute(wsId) { r =>
        val backend = objOf(r.select("backend"))
        val updated = r ++ Json.obj(
          "name" -> name,
          "description" -> description,
          "enabled" -> boolean(form, "enabled").getOrElse(current.select("enabled").as[Boolean]),
          "frontend" -> (objOf(r.select("frontend")) ++ Json.obj("domains" -> Json.arr(s"$host$path"))),
          "backend" -> (backend ++ Json.obj("client" -> (objOf(backend.select("client")) ++ Json.obj(
            "call_timeout" -> callTimeout,
            "call_and_stream_timeout" -> callTimeout,
            "global_timeout" -> globalTimeout,
          )))),
        )
        val withCompat = setOpenAiConfig(updated, Json.obj("max_size_upload" -> maxSizeUpload, "decode_images" -> decodeImages))
        setIpAddresses(setIpAddresses(withCompat, IpAllowPlugin, allowed), IpBlockPlugin, blocked)
      }
      team <- Teams.get(teamIdOf(wsId)).recover { case _ => None }
      _ <- team match {
        case None => ().vfuture
        case Some(t) => Teams.update(t ++ Json.obj("name" -> s"AI Studio - $name", "description" -> description))
      }
    } yield workspaceJson(route, config)
  }

  private def deleteWorkspace(wsId: String)(using call: AiStudioApiRequest): Future[Unit] = {
    val kinds = Seq(Apikeys, Budgets) ++ modalities.map(_.entities) ++ Seq(Contexts, McpVirtualServers, Functions, McpConnectors, SearchEngines)
    for {
      ws <- workspace(wsId)
      // the route is removed whatever happens to it below: who cannot write it removes nothing at all
      _ = if (!call.canUserWriteJson(ws.route)) throw forbidden("you cannot delete this workspace")
      // the route first so nothing can be served while the rest is removed
      _ <- Routes.delete(routeIdOf(wsId)).recover { case _ => () }
      _ <- sequentially(kinds) { kind =>
        kind.list(wsId).flatMap(items => Future.sequence(items.map(item => kind.delete(kind.idOf(item)))))
      }
      _ <- Teams.delete(teamIdOf(wsId)).recover { case _ => () }
    } yield ()
  }

  // recompute the refs of the OpenAI compatible plugin from the entities tagged for this workspace
  private def syncWorkspaceRefs(wsId: String)(using call: AiStudioApiRequest): Future[JsObject] = {
    val withRefs = modalities.filter(_.refs.isDefined)
    for {
      lists <- Future.sequence(withRefs.map(_.entities.list(wsId)))
      contexts <- Contexts.list(wsId)
      route <- updateWorkspaceRoute(wsId) { route =>
        val current = compatConfigOf(route)
        // keep the existing order (the first text provider serves requests without an explicit model)
        def merge(existing: Seq[String], ids: Seq[String]): Seq[String] = existing.filter(ids.contains) ++ ids.filterNot(existing.contains)
        val refs = withRefs.zip(lists).map { case (m, list) =>
          val enabled = list.filterNot(e => metaOf(e, MetaDisabled).contains("true"))
          m.refs.get -> Json.toJson(merge(stringsOf(current.select(m.refs.get)), enabled.map(m.entities.idOf)))
        }
        setOpenAiConfig(route, JsObject(refs) ++ Json.obj("context_refs" -> merge(stringsOf(current.select("context_refs")), contexts.map(Contexts.idOf))))
      }
    } yield route
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // providers (connections, see ui/ai-studio/src/lib/connections.js)
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private final case class ModalityConf(enabled: Boolean, model: String, sttModel: Option[String])

  private final case class Connection(
    id: String,
    name: String,
    kind: String,
    description: String,
    connection: JsObject,
    baseUrl: String,
    token: String,
    timeout: BigDecimal,
    enabled: Boolean,
    // `models.require_known_costs` of every entity: the models the gateway cannot bill - no known price, or a
    // price in a unit it does not measure - are refused and not listed
    requireKnownCosts: Boolean,
    fields: Map[String, JsValue],
    modalities: Map[String, ModalityConf],
    entities: Map[String, JsObject],
    // the tool options to write on the text provider, `None` to keep the ones it has
    tools: Option[JsObject] = None,
    // the raw options of the text provider (temperature, max tokens…), `None` to keep the ones it has. Its model
    // is the one of the text capability, its tools the ones of `tools`
    options: Option[JsObject] = None,
    // what the entities of a new connection start with: what comes with a free offer
    seed: JsObject = Json.obj(),
  )

  private def catalogEntry(kind: String): Option[JsObject] = AiStudioCatalog.json.value.collectFirst {
    case o: JsObject if o.select("id").asOptString.contains(kind) => o
  }

  private def capabilitiesOf(entry: JsObject): Seq[String] = stringsOf(entry.select("capabilities"))

  private def catalogFields(entry: Option[JsObject]): Seq[JsObject] = entry.flatMap(_.select("fields").asOpt[Seq[JsObject]]).getOrElse(Seq.empty)

  private def modelOfEntity(modality: String, entity: JsObject): Option[String] = {
    val config = entity.select("config")
    val options = config.select("options")
    modality match {
      case "text"  => nonEmptyString(entity.select("options").select("model"))
      case "image" => nonEmptyString(options.select("generation").select("model")).orElse(nonEmptyString(options.select("model")))
      case "audio" => nonEmptyString(config.select("tts").select("model")).orElse(nonEmptyString(options.select("tts").select("model")))
      case _       => nonEmptyString(options.select("model"))
    }
  }

  private def sttModelOfEntity(entity: JsObject): Option[String] = {
    val config = entity.select("config")
    nonEmptyString(config.select("stt").select("model"))
      .orElse(nonEmptyString(config.select("stt").select("model_id")))
      .orElse(nonEmptyString(config.select("options").select("stt").select("model")))
  }

  private def connectionOfEntity(modality: String, entity: JsObject): JsObject =
    if (modality == "text") objOf(entity.select("connection")) else objOf(entity.select("config").select("connection"))

  private def listConnections(wsId: String)(using call: AiStudioApiRequest): Future[Seq[Connection]] =
    Future.sequence(modalities.map(m => m.entities.list(wsId).map(list => (m, list)))).map { lists =>
      val byId = scala.collection.mutable.LinkedHashMap.empty[String, Connection]
      lists.foreach { case (m, list) =>
        list.foreach { entity =>
          val id = metaOf(entity, MetaConnection).getOrElse(m.entities.idOf(entity))
          val base = byId.getOrElse(id, Connection(
            id = id,
            name = entity.select("name").asOptString.getOrElse(id),
            kind = entity.select("provider").asOptString.getOrElse("--"),
            description = entity.select("description").asOptString.getOrElse(""),
            connection = Json.obj(),
            baseUrl = "",
            token = "",
            timeout = BigDecimal(180000),
            enabled = true,
            requireKnownCosts = false,
            fields = Map.empty,
            modalities = Map.empty,
            entities = Map.empty,
          ))
          val conf = ModalityConf(true, modelOfEntity(m.id, entity).getOrElse(""), Option.when(m.id == "audio")(sttModelOfEntity(entity).getOrElse("")))
          val withModality = base.copy(entities = base.entities + (m.id -> entity), modalities = base.modalities + (m.id -> conf))
          // the text provider (or the first entity found) carries the connection settings
          val conn = if (m.id == "text" || base.entities.isEmpty) {
            val c = connectionOfEntity(m.id, entity)
            withModality.copy(
              connection = c,
              baseUrl = nonEmptyString(c.select("base_url")).orElse(nonEmptyString(c.select("base_domain"))).getOrElse(""),
              token = nonEmptyString(c.select("token")).orElse(nonEmptyString(c.select("api_key"))).getOrElse(""),
              timeout = c.select("timeout").asOpt[BigDecimal].filter(_ != 0).getOrElse(BigDecimal(180000)),
              enabled = !metaOf(entity, MetaDisabled).contains("true"),
              requireKnownCosts = entity.select("models").select("require_known_costs").asOptBoolean.getOrElse(false),
            )
          } else withModality
          byId.put(id, conn)
        }
      }
      byId.values.toSeq.map { conn =>
        val entry = catalogEntry(conn.kind)
        conn.copy(fields = catalogFields(entry).map { f =>
          val name = f.select("name").asString
          name -> conn.connection.select(name).asOpt[JsValue].filter(v => v != JsNull && v != JsString("")).getOrElse(JsString(f.select("default").asOptString.getOrElse("")))
        }.toMap)
      }.sortBy(_.name)
    }

  private def connectionJson(conn: Connection): JsObject = Json.obj(
    "id" -> conn.id,
    "name" -> conn.name,
    "kind" -> conn.kind,
    "description" -> conn.description,
    "enabled" -> conn.enabled,
    "require_known_costs" -> conn.requireKnownCosts,
    "base_url" -> conn.baseUrl,
    "token" -> conn.token,
    "timeout" -> conn.timeout,
    "fields" -> JsObject(conn.fields),
    "modalities" -> JsObject(conn.modalities.toSeq.sortBy(m => modalities.indexWhere(_.id == m._1)).map { case (id, m) =>
      id -> (Json.obj("enabled" -> m.enabled, "model" -> m.model) ++ m.sttModel.map(s => Json.obj("stt_model" -> s)).getOrElse(Json.obj()))
    }),
    "entities" -> JsObject(conn.entities.toSeq.map { case (id, entity) => id -> JsString(modalities.find(_.id == id).get.entities.idOf(entity)) }),
    "tools" -> conn.entities.get("text").map(t => toolKinds.flatMap(k => stringsOf(t.select("options").select(k.option)))).getOrElse(Seq.empty[String]),
    "options" -> conn.entities.get("text").map(t => objOf(t.select("options"))).getOrElse(Json.obj()).as[JsValue],
  ) ++ freeOfferOf(conn).map(id => Json.obj("free_offer" -> id)).getOrElse(Json.obj()) ++ exhaustedJson(conn)

  // the quotas of a connection that are used up, when there are: until when, and for which model
  private def exhaustedJson(conn: Connection): JsObject = {
    val now = System.currentTimeMillis()
    textProvider(conn).map(QuotaMemory.of(_, now)).filter(_.nonEmpty)
      .map(list => Json.obj("exhausted" -> JsArray(list.map(_.json(now))))).getOrElse(Json.obj())
  }

  private def textProvider(conn: Connection): Option[AiProvider] = conn.entities.get("text").flatMap(e => ext.states.provider(Providers.idOf(e)))

  private def freeOfferOf(conn: Connection): Option[String] = conn.entities.get("text").flatMap(metaOf(_, MetaFreeOffer))

  private def buildConnection(conn: Connection, entry: Option[JsObject]): JsObject = {
    val kind = conn.kind
    var c = Json.obj("timeout" -> (if (conn.timeout != 0) conn.timeout else BigDecimal(180000)))
    if (conn.baseUrl.nonEmpty) c = c ++ Json.obj("base_url" -> conn.baseUrl)
    else entry.flatMap(e => nonEmptyString(e.select("base_url"))).foreach(url => c = c ++ Json.obj("base_url" -> url))
    if (conn.token.nonEmpty) c = c ++ Json.obj("token" -> conn.token)
    catalogFields(entry).foreach { f =>
      val name = f.select("name").asString
      conn.fields.get(name).filter(v => v != JsNull && v != JsString("")) match {
        case Some(v) => c = c ++ Json.obj(name -> v)
        case None => nonEmptyString(f.select("default")).foreach(d => c = c ++ Json.obj(name -> d))
      }
    }
    if (kind == "azure-openai") {
      // pre-v1 azure apis use the `api-key` header, v1 uses a bearer token
      c = c ++ Json.obj(
        "api_key" -> conn.token,
        "resource_name" -> c.select("resource_name").asOpt[JsValue].getOrElse(JsString("")).as[JsValue],
        "deployment_id" -> c.select("deployment_id").asOpt[JsValue].getOrElse(JsString("")).as[JsValue],
      )
    }
    if (kind == "anthropic") c = c ++ Json.obj("version" -> nonEmptyString(conn.connection.select("version")).getOrElse("2023-06-01"))
    if (kind == "openai-compatible") {
      val kept = Seq("supports_completion", "supports_tools", "supports_streaming", "models_path", "headers", "param_mappings", "additional_body_params")
        .flatMap(k => conn.connection.value.get(k).map(k -> _))
      c = c ++ Json.obj(
        "supports_completion" -> true,
        "supports_tools" -> true,
        "supports_streaming" -> true,
        "models_path" -> "/models",
        "headers" -> Json.obj("Authorization" -> "Bearer {api_key}"),
      ) ++ JsObject(kept)
    }
    c
  }

  private def buildEntity(modality: String, ws: Workspace, conn: Connection, entry: Option[JsObject], existing: Option[JsObject]): JsObject = {
    val kind = conn.kind
    val mod = conn.modalities.getOrElse(modality, ModalityConf(false, "", None))
    val model = mod.model.trim
    val connection = buildConnection(conn, entry)
    val prev = existing.getOrElse(conn.seed)
    val metadata = {
      val m = objOf(prev.select("metadata")) ++ workspaceMetadata(ws.id, modalities.find(_.id == modality).get.kind, MetaConnection -> conn.id)
      if (!conn.enabled) m ++ Json.obj(MetaDisabled -> "true") else m - MetaDisabled
    }
    val base = prev ++ Json.obj(
      "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
      "id" -> prev.select("id").asOptString.getOrElse(s"${modalities.find(_.id == modality).get.kind}_ais_${randomId(20)}"),
      "name" -> conn.name,
      "description" -> conn.description,
      "tags" -> prev.select("tags").asOpt[JsArray].getOrElse(Json.arr()).as[JsArray],
      "metadata" -> metadata,
      "provider" -> kind,
    )
    // the model access of the workspace (include / exclude) is kept, the known costs requirement is the connection's
    val models = Json.obj("models" -> (
      Json.obj("include" -> Json.arr(), "exclude" -> Json.arr()) ++ objOf(prev.select("models")) ++ Json.obj("require_known_costs" -> conn.requireKnownCosts)
    ))
    if (modality == "text") {
      val prevOptions = conn.options.getOrElse(objOf(prev.select("options")))
      val options = (if (model.nonEmpty) prevOptions ++ Json.obj("model" -> model) else prevOptions - "model") ++ conn.tools.getOrElse(Json.obj())
      Json.obj("guardrails" -> Json.arr(), "guardrails_fail_on_deny" -> false) ++ base ++ models ++ Json.obj(
        "connection" -> (objOf(prev.select("connection")) ++ connection),
        "options" -> options,
      )
    } else {
      val prevConfig = objOf(prev.select("config"))
      val prevOptions = objOf(prevConfig.select("options"))
      val config = modality match {
        case "image" =>
          prevConfig ++ Json.obj(
            "connection" -> connection,
            "options" -> (prevOptions ++ Json.obj(
              "generation" -> (Json.obj("enabled" -> true) ++ objOf(prevOptions.select("generation")) ++ Json.obj("model" -> model)),
              // the image capability of a connection draws and edits: its client knows whether the provider can edit
              "edition" -> (objOf(prevOptions.select("edition")) ++ Json.obj("enabled" -> true, "model" -> model)),
            )),
          )
        case "audio" =>
          val tts = mod.model.trim
          val stt = mod.sttModel.getOrElse("").trim
          val ttsConf =
            if (kind == "elevenlabs") Json.obj("enabled" -> tts.nonEmpty, "model_id" -> tts, "voice_id" -> "21m00Tcm4TlvDq8ikWAM", "output_format" -> "mp3_44100_128")
            else Json.obj("enabled" -> tts.nonEmpty, "model" -> tts, "voice" -> "alloy", "response_format" -> "mp3")
          val sttConf = if (kind == "elevenlabs") Json.obj("enabled" -> stt.nonEmpty, "model_id" -> stt) else Json.obj("enabled" -> stt.nonEmpty, "model" -> stt)
          // a connection that transcribes also translates: its client knows whether the provider can
          val translate = Json.obj("enabled" -> stt.nonEmpty)
          // the audio client reads tts/stt at the root of the config, the admin ui writes them in options: write both
          prevConfig ++ Json.obj(
            "connection" -> connection,
            "tts" -> (objOf(prevConfig.select("tts")) ++ ttsConf),
            "stt" -> (objOf(prevConfig.select("stt")) ++ sttConf),
            "translate" -> (objOf(prevConfig.select("translate")) ++ translate),
            "options" -> (prevOptions ++ Json.obj(
              "tts" -> (objOf(prevOptions.select("tts")) ++ ttsConf),
              "stt" -> (objOf(prevOptions.select("stt")) ++ sttConf),
              "translation" -> (objOf(prevOptions.select("translation")) ++ translate),
            )),
          )
        case "video" =>
          prevConfig ++ Json.obj("connection" -> connection, "options" -> (Json.obj("enabled" -> true) ++ prevOptions ++ Json.obj("model" -> model)))
        case _ =>
          prevConfig ++ Json.obj("connection" -> connection, "options" -> (prevOptions ++ Json.obj("model" -> model)))
      }
      base ++ models ++ Json.obj("config" -> config)
    }
  }

  private def saveConnection(ws: Workspace, conn: Connection, entry: Option[JsObject])(using call: AiStudioApiRequest): Future[Unit] = {
    val capabilities = entry.map(capabilitiesOf).getOrElse(conn.modalities.keys.toSeq)
    sequentially(modalities) { m =>
      val existing = conn.entities.get(m.id)
      val wanted = capabilities.contains(m.id) && conn.modalities.get(m.id).exists(_.enabled)
      if (wanted) {
        val entity = buildEntity(m.id, ws, conn, entry, existing)
        if (existing.isDefined) m.entities.update(entity) else m.entities.create(entity)
      } else existing match {
        case Some(e) => m.entities.delete(m.entities.idOf(e))
        case None    => ().vfuture
      }
    }.flatMap(_ => syncWorkspaceRefs(ws.id)).map(_ => ())
  }

  private def defaultModalityConf(entry: JsObject, capability: String): ModalityConf = {
    val models = entry.select("models")
    if (capability == "audio") ModalityConf(false, models.select("audio_tts").asOptString.getOrElse(""), Some(models.select("audio_stt").asOptString.getOrElse("")))
    else ModalityConf(false, models.select(capability).asOptString.getOrElse(""), None)
  }

  private def newConnection(entry: JsObject, existingNames: Seq[String]): Connection = {
    val kind = entry.select("id").asString
    var name = connectionName(kind)
    var i = 2
    while (existingNames.contains(name)) {
      name = s"${connectionName(kind)}_$i"
      i = i + 1
    }
    val capabilities = capabilitiesOf(entry)
    val confs = capabilities.map(cap => cap -> defaultModalityConf(entry, cap).copy(enabled = cap == "text")).toMap
    // providers without text capability: enable their first modality
    val withDefault = if (confs.contains("text")) confs else capabilities.headOption.map(first => confs + (first -> confs(first).copy(enabled = true))).getOrElse(confs)
    Connection(
      id = s"conn_${randomId(12)}",
      name = name,
      kind = kind,
      description = "",
      connection = Json.obj(),
      baseUrl = entry.select("base_url").asOptString.getOrElse(""),
      token = "",
      timeout = BigDecimal(180000),
      enabled = true,
      requireKnownCosts = false,
      fields = catalogFields(Some(entry)).map(f => f.select("name").asString -> JsString(f.select("default").asOptString.getOrElse(""))).toMap,
      modalities = withDefault,
      entities = Map.empty,
    )
  }

  // the tools of a workspace, by kind
  private def workspaceTools(wsId: String)(using call: AiStudioApiRequest): Future[Seq[(ToolKind, String)]] =
    Future.sequence(toolKinds.map(k => k.entities.list(wsId).map(_.map(t => (k, k.entities.idOf(t)))))).map(_.flatten)

  // The tool options of a text provider carrying the `selected` tools of the workspace: the ids the workspace
  // does not list (a tool attached from the Otoroshi admin) stay where they are.
  private def toolOptions(options: JsObject, tools: Seq[(ToolKind, String)], selected: Seq[String]): JsObject =
    JsObject(toolKinds.map { k =>
      val known = tools.collect { case (kind, id) if kind.id == k.id => id }
      k.option -> Json.toJson(stringsOf(options.select(k.option)).filterNot(known.contains) ++ known.filter(selected.contains))
    })

  // applies an api body on a connection, then checks it the way the provider form does
  private def connectionFromForm(base: Connection, form: JsObject, entry: Option[JsObject], initialName: Option[String], existingNames: Seq[String], tools: Seq[(ToolKind, String)]): Connection = {
    val isNew = base.entities.isEmpty
    val capabilities = entry.map(capabilitiesOf).getOrElse(Seq("text", "embedding", "image", "audio", "moderation", "ocr", "video", "decision"))
    val formModalities = obj(form, "modalities").getOrElse(Json.obj())
    val mods = formModalities.value.foldLeft(base.modalities) { case (acc, (id, value)) =>
      if (!capabilities.contains(id)) throw badRequest(s"the provider '${base.kind}' does not support the '$id' capability")
      val patch = value match {
        case o: JsObject => o
        case JsBoolean(b) => Json.obj("enabled" -> b)
        case _ => throw badRequest(s"'modalities.$id' must be an object")
      }
      val current = acc.get(id).orElse(entry.map(e => defaultModalityConf(e, id))).getOrElse(ModalityConf(false, "", Option.when(id == "audio")("")))
      // a capability listed in the body is enabled unless it says `enabled: false`
      acc + (id -> current.copy(
        enabled = boolean(patch, "enabled").getOrElse(true),
        model = if (has(patch, "model")) string(patch, "model").getOrElse("") else current.model,
        sttModel = if (id == "audio") Some(if (has(patch, "stt_model")) string(patch, "stt_model").getOrElse("") else current.sttModel.getOrElse("")) else None,
      ))
    }
    val conn = base.copy(
      name = string(form, "name").map(connectionName).getOrElse(base.name),
      description = if (has(form, "description")) string(form, "description").getOrElse("") else base.description,
      baseUrl = if (has(form, "base_url")) string(form, "base_url").getOrElse("") else base.baseUrl,
      token = if (has(form, "token")) string(form, "token").getOrElse("") else base.token,
      timeout = number(form, "timeout").getOrElse(base.timeout),
      enabled = boolean(form, "enabled").getOrElse(base.enabled),
      requireKnownCosts = boolean(form, "require_known_costs").getOrElse(base.requireKnownCosts),
      fields = base.fields ++ obj(form, "fields").map(_.value.toMap).getOrElse(Map.empty),
      modalities = mods,
      // null clears them, absent keeps them
      options = Option.when(has(form, "options"))(obj(form, "options").getOrElse(Json.obj())),
    )
    // a new provider is given every tool of the workspace, the way a new tool is given every provider
    val selectedTools = strings(form, "tools").orElse(Option.when(isNew)(tools.map(_._2)))
    selectedTools.getOrElse(Seq.empty).filterNot(id => tools.exists(_._2 == id)).headOption.foreach(id => throw badRequest(s"the tool '$id' does not belong to this workspace"))
    if (strings(form, "tools").exists(_.nonEmpty) && !mods.get("text").exists(_.enabled)) throw badRequest("'tools' are called by the text models: enable the text capability")
    val textOptions = base.entities.get("text").map(t => objOf(t.select("options"))).getOrElse(Json.obj())
    val nameTaken = existingNames.contains(conn.name) && !initialName.contains(conn.name)
    if (conn.name.isEmpty) throw badRequest("'name' is required")
    if (nameTaken) throw conflict(s"the name '${conn.name}' is already used in this workspace")
    if (!conn.modalities.values.exists(_.enabled)) throw badRequest("at least one capability must be enabled")
    if (entry.exists(_.select("token_required").asOpt[Boolean].contains(true)) && conn.token.isEmpty && isNew) throw badRequest("'token' is required for this provider")
    if (entry.exists(_.select("base_url_required").asOpt[Boolean].contains(true)) && conn.baseUrl.isEmpty) throw badRequest("'base_url' is required for this provider")
    conn.copy(tools = selectedTools.map(toolOptions(textOptions, tools, _)))
  }

  private def realConnections(wsId: String)(using call: AiStudioApiRequest): Future[Seq[Connection]] = listConnections(wsId).map(_.filterNot(c => VirtualKinds.contains(c.kind)))

  private def connection(wsId: String, connId: String)(using call: AiStudioApiRequest): Future[Connection] =
    realConnections(wsId).map(_.find(_.id == connId).getOrElse(throw notFound("provider not found")))

  private def createConnection(ws: Workspace, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    val kind = string(form, "kind").getOrElse(throw badRequest("'kind' is required"))
    val entry = catalogEntry(kind).getOrElse(throw badRequest(s"unknown provider kind '$kind', see the catalog"))
    realConnections(ws.id).zip(workspaceTools(ws.id)).flatMap { case (existing, tools) =>
      val names = existing.map(_.name)
      val fresh = newConnection(entry, names)
      val conn = connectionFromForm(fresh, form, Some(entry), Some(fresh.name), names, tools)
      emulated(ws, conn).flatMap(checked => saveConnection(ws, checked, Some(entry))).flatMap(_ => connection(ws.id, conn.id)).map(connectionJson)
    }
  }

  /**
   * A decision model answered by a text provider (`llm-emulation`) has no credentials of its own: its
   * connection names a text provider, which has to be one of the workspace. The model it asks is the one of
   * that provider, unless another one is given.
   */
  private def emulated(ws: Workspace, conn: Connection)(using call: AiStudioApiRequest): Future[Connection] = {
    if (conn.kind != SystemOneProviders.LlmEmulation) conn.vfuture
    else Providers.list(ws.id).map { providers =>
      val ref = conn.fields.get("provider").flatMap(_.asOpt[String]).map(_.trim).filter(_.nonEmpty)
        .getOrElse(throw badRequest("'fields.provider' is required: the text provider answering the questions"))
      val provider = providers.find(p => Providers.idOf(p) == ref).getOrElse(throw badRequest(s"the provider '$ref' does not belong to this workspace"))
      val mod = conn.modalities.getOrElse("decision", ModalityConf(true, "", None))
      val model = if (mod.model.trim.nonEmpty) mod.model else provider.select("options").select("model").asOptString.getOrElse("")
      conn.copy(modalities = conn.modalities + ("decision" -> mod.copy(model = model)))
    }
  }

  private def updateConnection(ws: Workspace, connId: String, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] =
    realConnections(ws.id).zip(workspaceTools(ws.id)).flatMap { case (existing, tools) =>
      val current = existing.find(_.id == connId).getOrElse(throw notFound("provider not found"))
      if (string(form, "kind").exists(_ != current.kind)) throw badRequest("the kind of a provider cannot be changed")
      val entry = catalogEntry(current.kind)
      val conn = connectionFromForm(current, unmasked(form, connectionJson(current)), entry, Some(current.name), existing.map(_.name), tools)
      emulated(ws, conn).flatMap(checked => saveConnection(ws, checked, entry)).flatMap(_ => connection(ws.id, conn.id)).map(connectionJson)
    }

  private def deleteConnection(ws: Workspace, connId: String)(using call: AiStudioApiRequest): Future[Unit] =
    connection(ws.id, connId).flatMap { conn =>
      sequentially(modalities) { m =>
        conn.entities.get(m.id).map(e => m.entities.delete(m.entities.idOf(e))).getOrElse(().vfuture)
      }.flatMap(_ => if (freeOfferOf(conn).isDefined) syncFreeRouter(ws, Seq.empty).map(_ => ()) else ().vfuture)
    }.flatMap(_ => syncWorkspaceRefs(ws.id)).map(_ => ())

  // asks the provider for its models, using the draft text provider built from the connection
  private def fetchProviderModels(ws: Workspace, conn: Connection, force: Boolean, enriched: Boolean): Future[Result] = {
    val entry = catalogEntry(conn.kind)
    val draftConn = conn.copy(modalities = conn.modalities + ("text" -> ModalityConf(true, "x", None)))
    val draft = buildEntity("text", ws, draftConn, entry, conn.entities.get("text"))
    val providerId = draft.select("id").asString
    env.vaults.fillSecretsAsync(providerId, draft.stringify).flatMap { filled =>
      AiProvider.format.reads(filled.parseJson) match {
        case JsError(_) => Results.BadRequest(Json.obj("error" -> "bad_request", "error_description" -> "bad provider format")).vfuture
        case JsSuccess(provider, _) =>
          val token = provider.connection.select("token").asOptString.getOrElse("--")
          // the listing is filtered by the model settings of the provider (access, known costs)
          val key = s"${provider.id}-$token-${provider.models.json.stringify}".sha256
          // the same details as the extension route the studio front calls
          def details(models: Seq[String]): JsObject = {
            if (!enriched) Json.obj()
            else Json.obj("details" -> JsObject(models.map(m => m -> ModelsMetadata.describe(provider, m).metadata)))
          }
          (if (enriched) ext.modelsCatalog.load() else None.vfuture).flatMap(_ => ext.modelsCache.getIfPresent(key).filterNot(_ => force) match {
            case Some(models) => Results.Ok(Json.obj("from_cache" -> true, "models" -> JsArray(models.map(JsString.apply))) ++ details(models)).vfuture
            case None =>
              provider.getChatClient() match {
                case None => Results.BadRequest(Json.obj("error" -> "bad_request", "error_description" -> "no client for this provider")).vfuture
                case Some(client) =>
                  client.listModels(false, TypedMap.empty).map {
                    case Left(err) =>
                      val explained = ext.studio.modelsListingError(err)
                      Results.BadGateway(Json.obj("error" -> "bad_gateway", "error_description" -> explained.select("error").asString, "error_details" -> err))
                    case Right(models) =>
                      ext.modelsCache.put(key, models)
                      Results.Ok(Json.obj("from_cache" -> false, "models" -> JsArray(models.map(JsString.apply))) ++ details(models))
                  }
              }
          })
      }
    }
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // budgets (see ui/ai-studio/src/lib/budgets.js)
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private final case class Period(value: String, amount: Int, unit: String) {
    def duration: JsObject = Json.obj("value" -> amount, "unit" -> unit)
  }

  private val periods = Seq(
    Period("lifetime", 100, "year"),
    Period("daily", 1, "day"),
    Period("weekly", 7, "day"),
    Period("monthly", 30, "day"),
    Period("yearly", 1, "year"),
  )

  private val WorkspaceRulePath = "$.provider.metadata.ai_studio_workspace"

  // A budget "by consumer" gives each person the whole limit: their chats and the calls of the api keys they own count
  // together. The studio sets this expression and only this one: a budget counted apart by another expression, set
  // outside of the studio, is shown as such and never changed
  val ByConsumerExpr = "${user.email || apikey.metadata.ai_studio_owner}"

  private def partitionOf(budget: JsValue): Option[String] = budget.select("scope").select("partition_by").asOptString.map(_.trim).filter(_.nonEmpty)

  private def byConsumer(budget: JsValue): Boolean = partitionOf(budget).contains(ByConsumerExpr)

  private def periodOf(budget: JsObject): String = {
    val d = budget.select("duration")
    periods.find(p => d.select("value").asOpt[Int].contains(p.amount) && d.select("unit").asOptString.contains(p.unit)).map(_.value).getOrElse("custom")
  }

  private def extraRulesOf(budget: JsObject): Seq[JsObject] =
    budget.select("scope").select("rules").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
      .filterNot(_.select("path").asOptString.contains(WorkspaceRulePath))
      .map(r => Json.obj("path" -> r.select("path").asOpt[JsValue].getOrElse(JsNull).as[JsValue], "value" -> r.select("value").asOpt[JsValue].getOrElse(JsNull).as[JsValue]))

  private def scopeModeOf(budget: JsObject): String = {
    val keys = stringsOf(budget.select("scope").select("apikeys"))
    val users = stringsOf(budget.select("scope").select("users"))
    if (users.isEmpty && extraRulesOf(budget).isEmpty && keys.size <= 1) (if (keys.isEmpty) "workspace" else "apikey") else "custom"
  }

  private final case class BudgetForm(
    name: String,
    description: String,
    enabled: Boolean,
    usd: Option[BigDecimal],
    tokens: Option[BigDecimal],
    period: String,
    mode: String,
    alert: BigDecimal,
    apikeys: Seq[String],
    // None: keep the users / extra rules of the existing budget
    users: Option[Seq[String]],
    models: Seq[String],
    rules: Option[Seq[JsObject]],
    metadata: JsObject = Json.obj(),
    // None: keep what the existing budget does
    byConsumer: Option[Boolean] = None,
    extensions: Option[ExtensionsForm] = None,
  )

  // the extensions of a budget as the studio sets them: on its dollar and token limits. Absent: keep, `null`: none
  private final case class ExtensionsForm(enabled: Option[Boolean], usd: Option[Option[BigDecimal]], tokens: Option[Option[BigDecimal]], max: Option[Int])

  // every budget of a workspace is scoped to the workspace first (a rule the user cannot remove), then optionally
  // narrowed with consumers (api keys, studio users), models and extra json path conditions
  private def buildBudget(ws: Workspace, form: BudgetForm, existing: Option[JsObject]): JsObject = {
    val prev = existing.getOrElse(Json.obj())
    val period = periods.find(_.value == form.period).getOrElse(periods.head)
    val limits = (objOf(prev.select("limits")) - "total_usd" - "total_tokens") ++
      form.usd.map(v => Json.obj("total_usd" -> v)).getOrElse(Json.obj()) ++
      form.tokens.map(v => Json.obj("total_tokens" -> v)).getOrElse(Json.obj())
    val prevScope = objOf(prev.select("scope"))
    val rules = form.rules.getOrElse(existing.map(extraRulesOf).getOrElse(Seq.empty))
      .filter(r => r.select("path").asOptString.exists(p => p.trim.nonEmpty && p.trim != WorkspaceRulePath))
      .map(r => Json.obj("path" -> r.select("path").asString.trim, "value" -> r.select("value").asOpt[JsValue].getOrElse(JsNull).as[JsValue]))
    prev ++ Json.obj(
      "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
      "id" -> prev.select("id").asOptString.getOrElse(s"ai-budget_ais_${randomId(20)}"),
      "name" -> form.name,
      "description" -> form.description,
      "tags" -> prev.select("tags").asOpt[JsArray].getOrElse(Json.arr()).as[JsArray],
      "metadata" -> (objOf(prev.select("metadata")) ++ form.metadata ++ workspaceMetadata(ws.id, "budget")),
      "enabled" -> form.enabled,
      "start_at" -> prev.select("start_at").asOptString.getOrElse(nowIso()),
      "end_at" -> prev.select("end_at").asOptString.filter(_ => existing.exists(e => periodOf(e) == form.period))
        .getOrElse(Instant.now().plus(100L * 365, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS).toString),
      "duration" -> (if (form.period == "custom" && existing.isDefined) prev.select("duration").asOpt[JsValue].getOrElse(period.duration).as[JsValue] else period.duration),
      "limits" -> limits,
      "scope" -> withPartition(form, Json.obj(
        "extract_from_apikey_meta" -> false,
        "extract_from_apikey_group_meta" -> false,
        "extract_from_user_meta" -> false,
        "extract_from_user_auth_module_meta" -> false,
        "extract_from_provider_meta" -> false,
        "groups" -> Json.arr(),
        "providers" -> Json.arr(),
      ) ++ prevScope ++ Json.obj(
        "apikeys" -> form.apikeys,
        "users" -> form.users.getOrElse(stringsOf(prevScope.select("users"))),
        "models" -> form.models,
        "always_apply_rules" -> true,
        "rules" -> (Json.obj("path" -> WorkspaceRulePath, "value" -> ws.id) +: rules),
        "rules_match_mode" -> "all",
      )),
      "action_on_exceed" -> (objOf(prev.select("action_on_exceed")) ++ Json.obj(
        "mode" -> form.mode,
        "alert_on_exceed" -> true,
        "alert_on_almost_exceed" -> true,
        "alert_on_almost_exceed_percentage" -> (if (form.alert != 0) form.alert else BigDecimal(80)),
      )),
    ) ++ extensionsOf(form, prev)
  }

  // the studio sets its own expression, or removes it, and leaves any other one as it is
  private def withPartition(form: BudgetForm, scope: JsObject): JsObject = form.byConsumer match {
    case Some(true)                                                                  => scope ++ Json.obj("partition_by" -> ByConsumerExpr)
    case Some(false) if scope.select("partition_by").asOptString.contains(ByConsumerExpr) => scope - "partition_by"
    case _                                                                           => scope
  }

  private def extensionsOf(form: BudgetForm, prev: JsObject): JsObject = form.extensions match {
    case None => Json.obj()
    case Some(e) =>
      val current = objOf(prev.select("extensions"))
      val limits = objOf(current.select("limits"))
      def amount(key: String, value: Option[Option[BigDecimal]]): JsObject =
        value.getOrElse(limits.select(key).asOpt[BigDecimal]).map(v => Json.obj(key -> v)).getOrElse(Json.obj())
      Json.obj("extensions" -> Json.obj(
        "enabled" -> e.enabled.getOrElse(current.select("enabled").asOptBoolean.getOrElse(false)),
        "max_per_cycle" -> e.max.getOrElse(current.select("max_per_cycle").asOpt[Int].getOrElse(1)),
        "limits" -> ((limits - "total_usd" - "total_tokens") ++ amount("total_usd", e.usd) ++ amount("total_tokens", e.tokens)),
      ))
  }

  private def saveBudget(ws: Workspace, form: BudgetForm, existing: Option[JsObject])(using call: AiStudioApiRequest): Future[JsObject] = {
    val budget = buildBudget(ws, form, existing)
    if (existing.isDefined) Budgets.update(budget) else Budgets.create(budget)
  }

  private def keyBudgetOf(budgets: Seq[JsObject], clientId: String): Option[JsObject] = budgets.find(b => metaOf(b, MetaKeyLimit).contains(clientId))

  // the consumption of the current cycle: of the budget, or of a consumer for a budget counting its consumers apart,
  // which has no consumption of its own
  private def consumptionOf(budgetId: String, consumer: Option[String] = None): Future[Option[JsValue]] =
    ext.datastores.budgetsDataStore.findById(budgetId).flatMap {
      case None => None.vfuture
      case Some(budget) if budget.partitioned => consumer match {
        case None    => None.vfuture
        case Some(c) => budget.getConsumptions(Some(c)).map(c => Some(c.jsonWithRemaining(budget)))
      }
      case Some(budget) => budget.getConsumptions().map(c => Some(c.jsonWithRemaining(budget)))
    }.recover { case _ => None }

  // how many consumers a budget counting its consumers apart counted in the current cycle
  private def consumersCountOf(budgetId: String): Future[Option[Int]] =
    ext.datastores.budgetsDataStore.findById(budgetId).flatMap {
      case Some(budget) if budget.partitioned => budget.partitionConsumptions().map(c => Some(c.size))
      case _ => None.vfuture
    }.recover { case _ => None }

  // the consumer a call names, the way the counters compare them
  private def consumerOf(using call: AiStudioApiRequest): Option[String] =
    call.req.getQueryString("consumer").map(BudgetPartition.normalize).filter(_.nonEmpty)

  // what is shown of a budget in a list: its consumption, or how many consumers it counted when it counts them apart
  private def budgetListed(b: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    if (!call.flag("consumption")) budgetJson(b, None).vfuture
    else if (partitionOf(b).isDefined && consumerOf.isEmpty) consumersCountOf(Budgets.idOf(b)).map(count => budgetJson(b, None, count))
    else consumptionOf(Budgets.idOf(b), consumerOf).map(c => budgetJson(b, c))
  }

  // who takes or cancels an extension: the backoffice user, the api key calling, and the person AI Studio names
  private def extensionActor(using call: AiStudioApiRequest): JsObject = {
    val who = call.backOfficeUser match {
      case Right(Some(user)) => Json.obj("kind" -> "backoffice", "email" -> user.email, "name" -> user.name)
      case _                 => Json.obj("kind" -> "apikey", "client_id" -> call.apikey.clientId, "name" -> call.apikey.clientName)
    }
    who ++ call.req.headers.get(UserEmailHeader).map(_.trim).filter(_.nonEmpty).map(e => Json.obj("on_behalf_of" -> e)).getOrElse(Json.obj())
  }

  // the errors of the budgets, named after the consumers of the studio
  private def studioError(status: Int, error: JsObject): Result = {
    val renamed = error.select("error").asOptString.map(_.replace("partition", "consumer")).getOrElse("bad_request")
    val description = error.select("error_description").asOptString.map(_.replace("'partition'", "'consumer'")).getOrElse("")
    Results.Status(status)(error ++ Json.obj("error" -> renamed, "error_description" -> description))
  }

  private def budgetJson(budget: JsObject, consumption: Option[JsValue], consumersCount: Option[Int] = None): JsObject = {
    val scope = budget.select("scope")
    val action = budget.select("action_on_exceed")
    val extensions = budget.select("extensions").asOpt[JsObject]
    // what is shown only for a budget using it: the view of any other budget stays the same
    val partition = partitionOf(budget) match {
      case None                                => Json.obj()
      case Some(ByConsumerExpr)                => Json.obj("by_consumer" -> true)
      case Some(_)                             => Json.obj("by_consumer" -> false, "partition" -> "custom")
    }
    val extensionsView = extensions.map { e =>
      Json.obj(
        "extensions_enabled" -> e.select("enabled").asOptBoolean.getOrElse(false),
        "extension_usd" -> e.select("limits").select("total_usd").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
        "extension_tokens" -> e.select("limits").select("total_tokens").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
        "max_extensions" -> e.select("max_per_cycle").asOpt[Int].getOrElse(1),
      )
    }.getOrElse(Json.obj())
    Json.obj(
      "id" -> Budgets.idOf(budget),
      "name" -> budget.select("name").asOptString.getOrElse(""),
      "description" -> budget.select("description").asOptString.getOrElse(""),
      "enabled" -> budget.select("enabled").asOptBoolean.getOrElse(true),
      "usd" -> budget.select("limits").select("total_usd").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "tokens" -> budget.select("limits").select("total_tokens").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "period" -> periodOf(budget),
      "duration" -> budget.select("duration").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "mode" -> action.select("mode").asOptString.getOrElse("block"),
      "alert" -> action.select("alert_on_almost_exceed_percentage").asOpt[JsValue].getOrElse(JsNumber(80)).as[JsValue],
      "scope" -> scopeModeOf(budget),
      "apikeys" -> stringsOf(scope.select("apikeys")),
      "users" -> stringsOf(scope.select("users")),
      "models" -> stringsOf(scope.select("models")),
      "rules" -> extraRulesOf(budget),
      "key_limit" -> optString(metaOf(budget, MetaKeyLimit)),
      "start_at" -> budget.select("start_at").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "end_at" -> budget.select("end_at").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
    ) ++ partition ++ extensionsView ++
      consumption.map(c => Json.obj("consumption" -> c)).getOrElse(Json.obj()) ++
      consumersCount.map(c => Json.obj("consumers_count" -> c)).getOrElse(Json.obj())
  }

  private def rulesFromForm(form: JsObject): Option[Seq[JsObject]] = form.value.get("rules").map {
    case JsArray(values) => values.toSeq.map {
      case o: JsObject => Json.obj("path" -> o.select("path").asOptString.getOrElse(""), "value" -> o.select("value").asOpt[JsValue].getOrElse(JsNull).as[JsValue])
      case _ => throw badRequest("'rules' must be an array of { path, value } objects")
    }
    case JsNull => Seq.empty
    case _ => throw badRequest("'rules' must be an array of { path, value } objects")
  }

  // the budget form (components/BudgetModal.jsx): the scope mode decides which consumers are kept
  private def budgetFromForm(form: JsObject, existing: Option[JsObject], workspaceKeys: Seq[String]): BudgetForm = {
    val prev = existing.getOrElse(Json.obj())
    val scope = prev.select("scope")
    val action = prev.select("action_on_exceed")
    def limit(key: String, current: JsLookupResult): Option[BigDecimal] = if (has(form, key)) number(form, key) else current.asOpt[BigDecimal]
    val apikeys = strings(form, "apikeys").getOrElse(stringsOf(scope.select("apikeys")))
    val users = strings(form, "users").getOrElse(stringsOf(scope.select("users")))
    val rules = rulesFromForm(form).getOrElse(existing.map(extraRulesOf).getOrElse(Seq.empty))
    val mode = string(form, "scope").getOrElse {
      if (existing.isDefined && !has(form, "apikeys") && !has(form, "users") && !has(form, "rules")) scopeModeOf(prev)
      else if (users.isEmpty && rules.isEmpty && apikeys.size <= 1) (if (apikeys.isEmpty) "workspace" else "apikey")
      else "custom"
    }
    val (scopedKeys, scopedUsers, scopedRules) = mode match {
      case "workspace" => (Seq.empty, Seq.empty, Seq.empty)
      case "apikey" =>
        if (apikeys.size != 1) throw badRequest("a budget scoped to an api key needs exactly one api key in 'apikeys'")
        (apikeys.take(1), Seq.empty, Seq.empty)
      case "custom" => (apikeys, users, rules)
      case other => throw badRequest(s"unknown scope '$other', expected workspace, apikey or custom")
    }
    scopedKeys.filterNot(workspaceKeys.contains).headOption.foreach(k => throw badRequest(s"the api key '$k' does not belong to this workspace"))
    val period = string(form, "period").getOrElse(if (existing.isDefined) periodOf(prev) else "monthly")
    if (period == "custom" && !existing.exists(e => periodOf(e) == "custom")) throw badRequest(s"unknown period 'custom', expected ${periods.map(_.value).mkString(", ")}")
    if (period != "custom" && !periods.exists(_.value == period)) throw badRequest(s"unknown period '$period', expected ${periods.map(_.value).mkString(", ")}")
    val budgetMode = string(form, "mode").getOrElse(action.select("mode").asOptString.getOrElse("block"))
    if (budgetMode != "block" && budgetMode != "soft") throw badRequest("'mode' must be block or soft")
    val byConsumerForm = boolean(form, "by_consumer")
    if (byConsumerForm.getOrElse(byConsumer(prev)) && mode == "apikey") throw badRequest("a budget scoped to an api key is already the one of a single consumer: it cannot be by consumer")
    val extensionKeys = Seq("extensions_enabled", "extension_usd", "extension_tokens", "max_extensions")
    val extensionsForm = if (!extensionKeys.exists(has(form, _))) None else {
      def amount(key: String): Option[Option[BigDecimal]] = if (!has(form, key)) None else Some(number(form, key).filter(_ != 0)).map { a =>
        if (a.exists(_ < 0)) throw badRequest(s"'$key' must be a positive amount")
        a
      }
      val max = number(form, "max_extensions").map { m =>
        if (m < 1 || !m.isWhole) throw badRequest("'max_extensions' must be a whole number of at least 1")
        m.toInt
      }
      Some(ExtensionsForm(boolean(form, "extensions_enabled"), amount("extension_usd"), amount("extension_tokens"), max))
    }
    val result = BudgetForm(
      name = string(form, "name").getOrElse(prev.select("name").asOptString.getOrElse("")).trim,
      description = if (has(form, "description")) string(form, "description").getOrElse("") else prev.select("description").asOptString.getOrElse(""),
      enabled = boolean(form, "enabled").getOrElse(prev.select("enabled").asOptBoolean.getOrElse(true)),
      usd = limit("usd", prev.select("limits").select("total_usd")),
      tokens = limit("tokens", prev.select("limits").select("total_tokens")),
      period = period,
      mode = budgetMode,
      alert = number(form, "alert").getOrElse(action.select("alert_on_almost_exceed_percentage").asOpt[BigDecimal].getOrElse(BigDecimal(80))),
      apikeys = scopedKeys,
      users = Some(scopedUsers),
      models = strings(form, "models").getOrElse(stringsOf(scope.select("models"))),
      rules = Some(scopedRules),
      byConsumer = byConsumerForm,
      extensions = extensionsForm,
    )
    if (result.name.isEmpty) throw badRequest("'name' is required")
    if (result.usd.isEmpty && result.tokens.isEmpty) throw badRequest("a budget needs a 'usd' or a 'tokens' limit")
    // an extension adds to a limit the budget has
    val extensionLimits = objOf(prev.select("extensions").select("limits"))
    val extensionUsd = extensionsForm.flatMap(_.usd).getOrElse(extensionLimits.select("total_usd").asOpt[BigDecimal])
    val extensionTokens = extensionsForm.flatMap(_.tokens).getOrElse(extensionLimits.select("total_tokens").asOpt[BigDecimal])
    if (extensionUsd.isDefined && result.usd.isEmpty) throw badRequest("a budget without a dollar limit cannot be extended in dollars")
    if (extensionTokens.isDefined && result.tokens.isEmpty) throw badRequest("a budget without a token limit cannot be extended in tokens")
    result
  }

  private def workspaceBudget(ws: Workspace, budgetId: String)(using call: AiStudioApiRequest): Future[JsObject] =
    Budgets.get(budgetId).map {
      case Some(b) if metaOf(b, MetaWorkspace).contains(ws.id) => b
      case _ => throw notFound("budget not found")
    }

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // api keys (see ui/ai-studio/src/lib/apikeys.js and pages/Keys.jsx)
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private def usesWorkspaceQuotas(apikey: JsObject, config: AiStudioConfig): Boolean =
    apikey.select("throttlingQuota").asOpt[Long].contains(config.quota("default_throttling_quota")) &&
      apikey.select("dailyQuota").asOpt[Long].contains(config.quota("default_daily_quota")) &&
      apikey.select("monthlyQuota").asOpt[Long].contains(config.quota("default_monthly_quota"))

  // `validUntil` is the epoch millis date the key stops working: otoroshi refuses it and reads it as disabled
  private def validUntilOf(apikey: JsValue): Option[Long] = apikey.select("validUntil").asOpt[Long]

  private def expired(apikey: JsValue): Boolean = validUntilOf(apikey).exists(_ <= System.currentTimeMillis())

  // `valid_until`: an ISO-8601 instant, epoch millis, or a date, valid through the end of that day (UTC)
  private def validUntilFrom(form: JsObject): Option[Long] = form.value.get("valid_until") match {
    case None | Some(JsNull) => None
    case Some(JsNumber(n)) => Some(n.toLong)
    case Some(JsString(s)) if s.trim.isEmpty => None
    case Some(JsString(s)) =>
      Some(Try(Instant.parse(s.trim).toEpochMilli)
        .orElse(Try(LocalDate.parse(s.trim).plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant.toEpochMilli - 1))
        .getOrElse(throw badRequest("'valid_until' must be an ISO-8601 date, like 2027-01-31 or 2027-01-31T18:00:00Z")))
    case Some(_) => throw badRequest("'valid_until' must be an ISO-8601 date or null")
  }

  private def modelPatternsOf(apikey: JsValue, key: String): Seq[String] =
    metaOf(apikey, key).toSeq.flatMap(_.split(",")).map(_.trim).filter(_.nonEmpty)

  private def modelPatternsFrom(o: JsObject, key: String): Option[Seq[String]] = strings(o, key).map { patterns =>
    patterns.map(_.trim).filter(_.nonEmpty).map { p =>
      if (p.contains(",")) throw badRequest(s"'models.$key' patterns cannot contain commas: '$p'")
      Try(java.util.regex.Pattern.compile(p)).getOrElse(throw badRequest(s"'models.$key' contains an invalid regular expression: '$p'"))
      p
    }
  }

  private def apikeyJson(apikey: JsObject, budgets: Seq[JsObject], config: AiStudioConfig): JsObject = {
    val clientId = apikey.select("clientId").asString
    Json.obj(
      "client_id" -> clientId,
      "client_secret" -> apikey.select("clientSecret").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "bearer" -> apikey.select("bearer").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "name" -> apikey.select("clientName").asOptString.getOrElse(clientId),
      "description" -> apikey.select("description").asOptString.getOrElse(""),
      "enabled" -> apikey.select("enabled").asOptBoolean.getOrElse(true),
      "valid_until" -> validUntilOf(apikey).map(v => JsString(Instant.ofEpochMilli(v).toString)).getOrElse(JsNull).as[JsValue],
      "expired" -> expired(apikey),
      "owner" -> optString(metaOf(apikey, MetaOwner)),
      "models" -> Json.obj("include" -> modelPatternsOf(apikey, MetaModelsInclude), "exclude" -> modelPatternsOf(apikey, MetaModelsExclude)),
      "uses_workspace_quotas" -> usesWorkspaceQuotas(apikey, config),
      "quotas" -> Json.obj(
        "throttling_quota" -> apikey.select("throttlingQuota").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
        "daily_quota" -> apikey.select("dailyQuota").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
        "monthly_quota" -> apikey.select("monthlyQuota").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      ),
      "credit_limit" -> keyBudgetOf(budgets, clientId).map { b =>
        Json.obj("budget_id" -> Budgets.idOf(b), "usd" -> b.select("limits").select("total_usd").asOpt[JsValue].getOrElse(JsNull).as[JsValue], "period" -> periodOf(b))
      }.getOrElse(JsNull).as[JsValue],
    )
  }

  private def workspaceApikey(ws: Workspace, clientId: String)(using call: AiStudioApiRequest): Future[JsObject] =
    Apikeys.get(clientId).map {
      case Some(k) if metaOf(k, MetaWorkspace).contains(ws.id) => k
      case _ => throw notFound("api key not found")
    }

  private def saveApikey(ws: Workspace, form: JsObject, existing: Option[JsObject])(using call: AiStudioApiRequest): Future[JsObject] = {
    val config = AiStudioConfig.current(env)
    val prev = existing.getOrElse(Json.obj())
    val name = string(form, "name").getOrElse(prev.select("clientName").asOptString.getOrElse("")).trim
    if (name.isEmpty) throw badRequest("'name' is required")
    val defaults = (config.quota("default_throttling_quota"), config.quota("default_daily_quota"), config.quota("default_monthly_quota"))
    val current = existing.filterNot(k => usesWorkspaceQuotas(k, config)).map(k => (
      k.select("throttlingQuota").asOpt[Long].getOrElse(defaults._1),
      k.select("dailyQuota").asOpt[Long].getOrElse(defaults._2),
      k.select("monthlyQuota").asOpt[Long].getOrElse(defaults._3),
    ))
    // `quotas`: an object overrides the workspace defaults, null goes back to them, absent keeps the current ones
    val quotas = form.value.get("quotas") match {
      case None => current.getOrElse(defaults)
      case Some(JsNull) => defaults
      case Some(q: JsObject) =>
        val base = current.getOrElse(defaults)
        (number(q, "throttling_quota").map(_.toLong).getOrElse(base._1), number(q, "daily_quota").map(_.toLong).getOrElse(base._2), number(q, "monthly_quota").map(_.toLong).getOrElse(base._3))
      case Some(_) => throw badRequest("'quotas' must be an object or null")
    }
    // `owner`: the email the usage of the key is attributed to, null makes it a workspace key, absent keeps the current one
    val owner = if (has(form, "owner")) string(form, "owner").map(_.trim).filter(_.nonEmpty) else metaOf(prev, MetaOwner)
    if (owner.exists(o => !OwnerPattern.matches(o))) throw badRequest("'owner' must be an email")
    // `valid_until`: the date the key stops working, null for a key that never expires, absent keeps the current one
    val validUntil = if (has(form, "valid_until")) validUntilFrom(form) else validUntilOf(prev)
    // an expired key reads as disabled: a new date enables it again, unless `enabled` says otherwise
    val revived = existing.exists(expired) && has(form, "valid_until") && !validUntil.exists(_ <= System.currentTimeMillis())
    val enabled = boolean(form, "enabled").getOrElse(revived || prev.select("enabled").asOptBoolean.getOrElse(true))
    // `models`: { include, exclude } regular expressions on `model`, `provider/model` or `provider###model`,
    // null for every model, absent keeps the current ones (and so does an absent list)
    val currentModels = (modelPatternsOf(prev, MetaModelsInclude), modelPatternsOf(prev, MetaModelsExclude))
    val (modelsInclude, modelsExclude) = form.value.get("models") match {
      case None => currentModels
      case Some(JsNull) => (Seq.empty, Seq.empty)
      case Some(m: JsObject) => (modelPatternsFrom(m, "include").getOrElse(currentModels._1), modelPatternsFrom(m, "exclude").getOrElse(currentModels._2))
      case Some(_) => throw badRequest("'models' must be an object or null")
    }
    val modelsMetadata = Seq(MetaModelsInclude -> modelsInclude, MetaModelsExclude -> modelsExclude).collect {
      case (k, patterns) if patterns.nonEmpty => k -> JsString(patterns.mkString(","))
    }
    val tag = consumerTagOf(ws.id)
    for {
      budgets <- Budgets.list(ws.id)
      keyBudget = existing.flatMap(k => keyBudgetOf(budgets, Apikeys.idOf(k)))
      // `credit_limit`: { usd, period } sets the credit limit budget of the key, null removes it, absent keeps it
      credit = form.value.get("credit_limit") match {
        case None => None
        case Some(JsNull) => Some(None)
        case Some(c: JsObject) =>
          val usd = if (has(c, "usd")) number(c, "usd") else keyBudget.flatMap(_.select("limits").select("total_usd").asOpt[BigDecimal])
          val period = string(c, "period").orElse(keyBudget.map(periodOf)).getOrElse("lifetime")
          if (period != "custom" && !periods.exists(_.value == period)) throw badRequest(s"unknown period '$period', expected ${periods.map(_.value).mkString(", ")}")
          if (period == "custom" && !keyBudget.exists(b => periodOf(b) == "custom")) throw badRequest(s"unknown period 'custom', expected ${periods.map(_.value).mkString(", ")}")
          Some(usd.map(v => (v, period)))
        case Some(_) => throw badRequest("'credit_limit' must be an object or null")
      }
      base = existing.getOrElse(Apikeys.template())
      apikey = (base ++ Json.obj(
        "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
        "clientName" -> name,
        "description" -> (if (has(form, "description")) string(form, "description").getOrElse("") else prev.select("description").asOptString.getOrElse("")),
        "enabled" -> enabled,
        "validUntil" -> validUntil.map(v => JsNumber(v)).getOrElse(JsNull).as[JsValue],
        // only this workspace route, never the defaults of the template
        "authorizations" -> Json.arr(Json.obj("kind" -> "route", "id" -> routeIdOf(ws.id))),
        "authorizedEntities" -> Json.arr(),
        "authorizedGroup" -> JsNull,
        "tags" -> (stringsOf(prev.select("tags")) :+ tag).distinct,
        "metadata" -> ((objOf(prev.select("metadata")) - MetaOwner - MetaModelsInclude - MetaModelsExclude) ++ workspaceMetadata(ws.id, "apikey") ++
          JsObject(owner.map(o => MetaOwner -> JsString(o)).toSeq) ++ JsObject(modelsMetadata)),
        "throttlingQuota" -> quotas._1,
        "dailyQuota" -> quotas._2,
        "monthlyQuota" -> quotas._3,
        "readOnly" -> false,
        "allowClientIdOnly" -> false,
      )) - "bearer"
      saved <- if (existing.isDefined) Apikeys.update(apikey) else Apikeys.create(apikey)
      clientId = Apikeys.idOf(saved)
      _ <- credit match {
        case None => ().vfuture
        case Some(None) => keyBudget.map(b => Budgets.delete(Budgets.idOf(b))).getOrElse(().vfuture)
        case Some(Some((usd, period))) =>
          saveBudget(ws, BudgetForm(
            name = s"$name limit",
            description = s"Credit limit of the api key $name",
            enabled = true,
            usd = Some(usd),
            tokens = None,
            period = period,
            mode = "block",
            alert = BigDecimal(80),
            apikeys = Seq(clientId),
            users = None,
            models = Seq.empty,
            rules = None,
            metadata = Json.obj(MetaKeyLimit -> clientId),
          ), keyBudget)
      }
      fresh <- Apikeys.get(clientId).map(_.getOrElse(saved))
      budgetsAfter <- Budgets.list(ws.id)
    } yield apikeyJson(fresh, budgetsAfter, config)
  }

  // a new secret, drawn like the ones of the api key template, and no pending rotation secret: the
  // previous bearer and basic credentials of the key stop working
  private def resetApikeySecret(ws: Workspace, clientId: String)(using call: AiStudioApiRequest): Future[JsObject] = {
    for {
      key <- workspaceApikey(ws, clientId)
      rotation = objOf(key.select("rotation")) - "nextSecret" - "bearer"
      saved <- Apikeys.update((key ++ Json.obj("clientSecret" -> randomId(64), "rotation" -> rotation)) - "bearer")
      fresh <- Apikeys.get(clientId).map(_.getOrElse(saved))
      budgets <- Budgets.list(ws.id)
    } yield apikeyJson(fresh, budgets, AiStudioConfig.current(env))
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // guardrails and model access (see pages/Guardrails.jsx and lib/guardrails.js)
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private val moderationCategories = Seq("hate", "hate/threatening", "harassment", "harassment/threatening", "self-harm", "self-harm/intent", "self-harm/instructions", "sexual", "sexual/minors", "violence", "violence/graphic", "profanity")
  private val personalInformations = Seq("EMAIL_ADDRESS", "PHONE_NUMBER", "LOCATION_ADDRESS", "NAME", "IP_ADDRESS", "CREDIT_CARD", "SSN")
  private val secrets = Seq("APIKEYS", "PASSWORDS", "TOKENS", "JWT_TOKENS", "PRIVATE_KEYS", "HUGE_RANDOM_VALUES")
  private val rampartEntities = Seq("GIVEN_NAME", "SURNAME", "PHONE", "TAX_ID", "BANK_ACCOUNT", "ROUTING_NUMBER", "GOVERNMENT_ID", "PASSPORT", "DRIVERS_LICENSE", "BUILDING_NUMBER", "STREET_NAME", "SECONDARY_ADDRESS", "EMAIL", "URL", "SSN", "CREDIT_CARD", "IP_ADDRESS")

  // guardrail kinds offered by the studio: (defaults of the config, judged by a text provider of the workspace)
  private val guardrailKinds: Map[String, (JsObject, Boolean)] = Map(
    "regex" -> (Json.obj(), false),
    "contains" -> (Json.obj("operation" -> "contains_none", "values" -> Json.arr()), false),
    "characters" -> (Json.obj(), false),
    "rampart" -> (Json.obj("action" -> "redact", "min_score" -> 0.4, "entities" -> rampartEntities), false),
    "prompt_injection" -> (Json.obj("max_injection_score" -> 90), true),
    "pif" -> (Json.obj("pif_items" -> personalInformations), true),
    "secrets_leakage" -> (Json.obj("secrets_leakage_items" -> secrets), true),
    "moderation" -> (Json.obj("moderation_items" -> moderationCategories), true),
    "toxic_language" -> (Json.obj(), true),
    "gibberish" -> (Json.obj(), true),
    "moderation_model" -> (Json.obj(), false),
    // a yes/no question asked to a decision model of the workspace: denied when the probability reaches the threshold
    "decision_model" -> (Json.obj("threshold" -> 0.5), false),
    "webhook" -> (Json.obj(), false),
  )

  private def guardrailsJson(providers: Seq[JsObject]): JsObject = {
    val first = providers.headOption
    Json.obj(
      "items" -> first.flatMap(_.select("guardrails").asOpt[JsArray]).getOrElse(Json.arr()).as[JsArray],
      "fail_on_deny" -> first.forall(p => !p.select("guardrails_fail_on_deny").asOpt[Boolean].contains(false)),
      "mixed" -> providers.exists(p => p.select("guardrails").asOpt[JsValue].getOrElse(Json.arr()) != first.flatMap(_.select("guardrails").asOpt[JsValue]).getOrElse(Json.arr())),
    )
  }

  private def saveGuardrails(ws: Workspace, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      providers <- Providers.list(ws.id)
      moderationModels <- modalities.find(_.id == "moderation").get.entities.list(ws.id)
      decisionModels <- modalities.find(_.id == "decision").get.entities.list(ws.id)
      current = guardrailsJson(providers)
      providerIds = providers.map(Providers.idOf)
      items = form.value.get("items") match {
        case None => current.select("items").as[Seq[JsObject]]
        case Some(JsArray(values)) => values.toSeq.zipWithIndex.map {
          case (item: JsObject, idx) =>
            val id = item.select("id").asOptString.getOrElse(throw badRequest(s"'items[$idx].id' is required"))
            val (defaults, llm) = guardrailKinds.getOrElse(id, throw badRequest(s"unknown guardrail '$id', expected ${guardrailKinds.keys.toSeq.sorted.mkString(", ")}"))
            val provided = obj(item, "config").getOrElse(Json.obj())
            val judge = if (llm && !has(provided, "provider")) providerIds.headOption.map(p => Json.obj("provider" -> p)).getOrElse(Json.obj()) else Json.obj()
            val config = defaults ++ judge ++ provided
            if (llm) config.select("provider").asOptString.filterNot(providerIds.contains).foreach(p => throw badRequest(s"the provider '$p' of 'items[$idx]' does not belong to this workspace"))
            if (id == "moderation_model") config.select("moderation_model").asOptString.filterNot(moderationModels.map(_.select("id").asString).contains).foreach(m => throw badRequest(s"the moderation model '$m' of 'items[$idx]' does not belong to this workspace"))
            if (id == "decision_model") config.select("decision_model").asOptString.filterNot(decisionModels.map(_.select("id").asString).contains).foreach(m => throw badRequest(s"the decision model '$m' of 'items[$idx]' does not belong to this workspace"))
            // the calls a guardrail applies to, none of them meaning every call (see GuardrailFilter)
            val filters: JsArray = item.value.get("filters") match {
              case None => Json.arr()
              case Some(JsArray(values)) => JsArray(values.zipWithIndex.map {
                case (filter: JsObject, fidx) =>
                  def field(name: String): String = filter.select(name).asOptString.map(_.trim).filter(_.nonEmpty)
                    .getOrElse(throw badRequest(s"'items[$idx].filters[$fidx].$name' is required"))
                  Json.obj("from" -> field("from"), "value" -> field("value"))
                case (_, fidx) => throw badRequest(s"'items[$idx].filters[$fidx]' must be an object")
              })
              case Some(_) => throw badRequest(s"'items[$idx].filters' must be an array")
            }
            Json.obj("enabled" -> true, "before" -> true, "after" -> false) ++ item ++ Json.obj("config" -> config, "filters" -> filters)
          case (_, idx) => throw badRequest(s"'items[$idx]' must be an object")
        }
        case Some(_) => throw badRequest("'items' must be an array")
      }
      failOnDeny = boolean(form, "fail_on_deny").getOrElse(current.select("fail_on_deny").as[Boolean])
      _ <- sequentially(providers)(p => Providers.update(p ++ Json.obj("guardrails" -> items, "guardrails_fail_on_deny" -> failOnDeny)))
      updated <- Providers.list(ws.id)
    } yield guardrailsJson(updated)

  private def allModelEntities(wsId: String)(using call: AiStudioApiRequest): Future[Seq[(Modality, JsObject)]] =
    Future.sequence(modalities.map(m => m.entities.list(wsId).map(_.map(e => (m, e))))).map(_.flatten)

  // What the pickers of the studio offer: every model entity of the workspace, load balancers and routers included,
  // the way a guardrail, a preset, a tool or a router refers to it (by entity id)
  private def modelEntityJson(m: Modality, entity: JsObject): JsObject = {
    val kind = entity.select("provider").asOptString.getOrElse("")
    Json.obj(
      "id" -> m.entities.idOf(entity),
      "name" -> entity.select("name").asOptString.getOrElse(""),
      "modality" -> m.id,
      "kind" -> kind,
      "model" -> optString(modelOfEntity(m.id, entity)),
      "connection" -> optString(metaOf(entity, MetaConnection)),
      "virtual" -> VirtualKinds.contains(kind),
      "enabled" -> !metaOf(entity, MetaDisabled).contains("true"),
    )
  }

  private def modelAccessJson(entities: Seq[(Modality, JsObject)]): JsObject = {
    def access(e: JsObject) = (e.select("models").select("include").asOpt[JsValue].getOrElse(Json.arr()), e.select("models").select("exclude").asOpt[JsValue].getOrElse(Json.arr()))
    val first = entities.headOption.map(e => access(e._2)).getOrElse((Json.arr(), Json.arr()))
    Json.obj("include" -> first._1, "exclude" -> first._2, "mixed" -> entities.exists(e => access(e._2) != first))
  }

  private def saveModelAccess(ws: Workspace, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      entities <- allModelEntities(ws.id)
      current = modelAccessJson(entities)
      include = strings(form, "include").getOrElse(stringsOf(current.select("include")))
      exclude = strings(form, "exclude").getOrElse(stringsOf(current.select("exclude")))
      _ <- sequentially(entities) { case (m, e) =>
        m.entities.update(e ++ Json.obj("models" -> (objOf(e.select("models")) ++ Json.obj("include" -> include, "exclude" -> exclude))))
      }
      updated <- allModelEntities(ws.id)
    } yield modelAccessJson(updated)

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // routing (see pages/Routing.jsx)
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private val strategies = Seq("round_robin", "random", "best_response_time")

  private final case class RouterMode(id: String, refs: String)

  private val routerModes = Seq(
    RouterMode("code", "code_router_refs"), RouterMode("auto", "auto_router_refs"), RouterMode("smart", "smart_router_refs"),
    RouterMode("intent", "intent_router_refs"), RouterMode("fusion", "fusion_router_refs"),
  )

  private def refsOf(value: JsLookupResult): Seq[String] = value.asOpt[Seq[JsValue]].getOrElse(Seq.empty).flatMap {
    case JsString(s) => Some(s)
    case o: JsObject => o.select("ref").asOptString
    case _ => None
  }.filter(_.nonEmpty)

  // router candidates as stored: a provider id, or { ref, model, score, cost } when the candidate uses another model
  // than the default model of its provider, or is ranked on a score and a cost of its own
  private def candidateEntries(value: JsLookupResult): Seq[JsValue] = value.asOpt[Seq[JsValue]].getOrElse(Seq.empty).flatMap {
    case JsString(s) if s.nonEmpty => Some(JsString(s))
    case o: JsObject => o.select("ref").asOptString.filter(_.nonEmpty).map { ref =>
      val own = JsObject(
        o.select("model").asOptString.map(_.trim).filter(_.nonEmpty).map(m => "model" -> JsString(m)).toSeq ++
          Seq("score", "cost").flatMap(k => o.select(k).asOpt[BigDecimal].filter(_ >= 0).map(v => k -> JsNumber(v)))
      )
      if (own.value.isEmpty) JsString(ref) else Json.obj("ref" -> ref) ++ own
    }
    case _ => None
  }

  // candidates given as ids keep the entry already stored for them (their model, score and cost), objects set it
  private def candidatesGiven(key: String, values: Seq[JsValue], previous: Seq[JsValue]): Seq[JsValue] = values.map {
    case JsString(id) => previous.find(e => e.isInstanceOf[JsObject] && entryRef(e) == id).getOrElse(JsString(id))
    case o: JsObject => candidateEntries(JsDefined(Json.arr(o))).headOption.getOrElse(throw badRequest(s"'$key' entries need a 'ref'"))
    case _ => throw badRequest(s"'$key' must be an array of provider ids or { ref, model } objects")
  }

  // the routing model a router or one of its endpoints is set to (`options.mode`), by its id. The router reads the
  // id in the value, as it reads it in a model name
  private def modeIdOf(value: JsLookupResult): Option[String] =
    nonEmptyString(value).map(_.toLowerCase).flatMap(m => routerModes.find(r => m.contains(r.id)).map(_.id))

  // a routing model a form names, by its id or its model name, as the router stores it
  private def modeGiven(value: String): String = {
    val m = value.trim.toLowerCase
    routerModes.find(r => m == r.id || m == s"${r.id}-router").map(r => s"${r.id}-router").getOrElse(throw badRequest(s"'$value' is not a routing model (code, auto, smart, intent or fusion)"))
  }

  private def refsKeyOf(modeId: String): String = routerModes.find(_.id == modeId).map(_.refs).getOrElse("smart_router_refs")

  // the options an endpoint can set over the ones of its router
  private val endpointLists = Seq("code_router_refs", "auto_router_refs", "smart_router_refs", "fusion_router_refs")
  private val endpointRefs = Seq("decision_model_ref", "auto_router_classifier_ref", "fusion_router_judge_ref", "fusion_router_synthesizer_ref")
  private val endpointTexts = Seq("decision_model_model", "auto_router_classifier_model", "fusion_router_judge_model", "fusion_router_synthesizer_model", "intent_router_instructions")
  private val endpointNumbers = Seq(("min_coding_score", 0, 1), ("cost_quality_tradeoff", 0, 10), ("smart_router_min_score", 0, 1), ("smart_router_max_score", 0, 1), ("intent_router_min_confidence", 0, 1))

  // what an endpoint sets of its own: the options it carries, the others being the ones of its router
  private def endpointFields(cfg: JsObject): JsObject = JsObject(
    endpointLists.flatMap(k => cfg.value.get(k).map(v => k -> JsArray(candidateEntries(JsDefined(v))))) ++
      cfg.value.get("intent_router_refs").map(v => "intent_router_refs" -> JsArray(describedEntries(JsDefined(v)))).toSeq ++
      (endpointRefs ++ endpointTexts).flatMap(k => nonEmptyString(cfg.select(k)).map(v => k -> JsString(v))) ++
      endpointNumbers.flatMap { case (k, _, _) => cfg.select(k).asOpt[BigDecimal].map(v => k -> JsNumber(v)) } ++
      cfg.value.get("allowed_models").map(v => "allowed_models" -> JsArray(stringsOf(JsDefined(v)).map(JsString.apply))).toSeq
  )

  private def storedEndpoints(options: JsLookupResult): Seq[(String, JsObject)] =
    options.select("endpoints").asOpt[JsObject].toSeq.flatMap(_.value.toSeq).collect { case (name, cfg: JsObject) => (name, cfg) }

  // the named endpoints of a router, by name: an endpoint without a mode is a smart router, as the router reads it
  private def endpointsJson(options: JsLookupResult): Seq[JsObject] = storedEndpoints(options).sortBy(_._1).map { case (name, cfg) =>
    Json.obj("name" -> name, "mode" -> modeIdOf(cfg.select("mode")).getOrElse("smart")) ++ endpointFields(cfg)
  }

  // an endpoint as a form gives it: its name, its mode and the options it sets over the ones of its router. What it
  // does not give is kept, an empty value gives the option of the router back
  private def endpointGiven(e: JsObject, stored: Map[String, JsObject]): (String, JsObject) = {
    val name = string(e, "name").map(_.trim).filter(_.nonEmpty).getOrElse(throw badRequest("an endpoint needs a 'name'"))
    if (name.contains("/") || name.contains("###") || name == "_default") throw badRequest(s"'$name' can not name an endpoint: it is a model name, without '/'")
    val current = stored.getOrElse(name, Json.obj())
    val mode = string(e, "mode").map(_.trim).filter(_.nonEmpty).map(modeGiven).orElse(nonEmptyString(current.select("mode")))
      .getOrElse(throw badRequest(s"the endpoint '$name' needs a 'mode' (code, auto, smart, intent or fusion)"))
    def keyed(key: String)(read: JsValue => Option[JsValue]): Option[(String, JsValue)] = e.value.get(key) match {
      case None => current.value.get(key).map(key -> _)
      case Some(JsNull) => None
      case Some(v) => read(v).map(key -> _)
    }
    val lists = endpointLists.flatMap(k => keyed(k) {
      case JsArray(values) => Some(JsArray(candidatesGiven(k, values.toSeq, candidateEntries(current.select(k)))))
      case _ => throw badRequest(s"'$k' must be an array of provider ids or { ref, model } objects")
    })
    val intent = keyed("intent_router_refs") {
      case values: JsArray =>
        val entries = describedEntries(JsDefined(values))
        if (entries.size != values.value.size) throw badRequest("'intent_router_refs' entries need a 'ref'")
        Some(JsArray(entries))
      case _ => throw badRequest("'intent_router_refs' must be an array of { ref, model, description } objects")
    }
    val texts = (endpointRefs ++ endpointTexts).flatMap(k => keyed(k)(v => v.asOpt[String].map(_.trim).filter(_.nonEmpty).map(JsString.apply)))
    val numbers = endpointNumbers.flatMap { case (k, min, max) => keyed(k)(v => v.asOpt[BigDecimal].map(n => JsNumber(n.max(BigDecimal(min)).min(BigDecimal(max))))) }
    val allowed = keyed("allowed_models")(v => Some(JsArray(stringsOf(JsDefined(v)).map(_.trim).filter(_.nonEmpty).map(JsString.apply))))
    (name, JsObject(Seq("mode" -> JsString(mode)) ++ lists ++ intent.toSeq ++ texts ++ numbers ++ allowed.toSeq))
  }

  // the candidates of the intent router: a provider, the model it serves, what it is good at and the name of its option
  private def describedEntries(value: JsLookupResult): Seq[JsObject] = value.asOpt[Seq[JsValue]].getOrElse(Seq.empty).flatMap {
    case JsString(s) if s.nonEmpty => Some(Json.obj("ref" -> s))
    case o: JsObject => o.select("ref").asOptString.filter(_.nonEmpty).map { ref =>
      Json.obj("ref" -> ref) ++ JsObject(Seq("model", "description", "name").flatMap(k => o.select(k).asOptString.map(_.trim).filter(_.nonEmpty).map(v => k -> JsString(v))))
    }
    case _ => None
  }

  private def entryRef(entry: JsValue): String = entry match {
    case JsString(s) => s
    case o => o.select("ref").asOptString.getOrElse("")
  }

  private def chainOf(provider: JsObject, byId: Map[String, JsObject]): Seq[JsObject] = {
    var chain = Seq(Json.obj("id" -> Providers.idOf(provider), "name" -> provider.select("name").asOptString.getOrElse("")))
    var seen = Set(Providers.idOf(provider))
    var current = provider
    var next = nonEmptyString(current.select("provider_fallback"))
    while (next.exists(id => byId.contains(id) && !seen.contains(id))) {
      current = byId(next.get)
      seen = seen + next.get
      chain = chain :+ Json.obj("id" -> next.get, "name" -> current.select("name").asOptString.getOrElse(""))
      next = nonEmptyString(current.select("provider_fallback"))
    }
    chain
  }

  private def balancerJson(b: JsObject): JsObject = Json.obj(
    "id" -> Providers.idOf(b),
    "name" -> b.select("name").asOptString.getOrElse(""),
    "strategy" -> b.select("options").select("loadbalancing").asOptString.getOrElse("round_robin"),
    "targets" -> b.select("options").select("refs").asOpt[Seq[JsValue]].getOrElse(Seq.empty).map {
      case JsString(ref) => Json.obj("ref" -> ref, "weight" -> 1, "model" -> JsNull)
      case o => Json.obj(
        "ref" -> o.select("ref").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
        "weight" -> o.select("weight").asOpt[BigDecimal].filter(_ != 0).getOrElse(BigDecimal(1)),
        "model" -> optString(nonEmptyString(o.select("model"))),
      )
    },
  )

  private def routerJson(r: JsObject): JsObject = {
    val o = r.select("options")
    Json.obj(
      "id" -> Providers.idOf(r),
      "name" -> r.select("name").asOptString.getOrElse(""),
      "modes" -> routerModes.filter(m => refsOf(o.select(m.refs)).nonEmpty).map(_.id),
      // the routing model the router is set to, whatever model it is asked for, and its named endpoints: a router
      // with endpoints answers their names only
      "mode" -> optString(modeIdOf(o.select("mode"))),
      "endpoints" -> endpointsJson(o),
      "code_router_refs" -> candidateEntries(o.select("code_router_refs")),
      "min_coding_score" -> o.select("min_coding_score").asOpt[BigDecimal].getOrElse(BigDecimal(0.5)),
      "auto_router_refs" -> candidateEntries(o.select("auto_router_refs")),
      "auto_router_classifier_ref" -> optString(nonEmptyString(o.select("auto_router_classifier_ref"))),
      "auto_router_classifier_model" -> optString(nonEmptyString(o.select("auto_router_classifier_model"))),
      "cost_quality_tradeoff" -> o.select("cost_quality_tradeoff").asOpt[BigDecimal].getOrElse(BigDecimal(7)),
      "allowed_models" -> stringsOf(o.select("allowed_models")),
      "decision_model_ref" -> optString(nonEmptyString(o.select("decision_model_ref"))),
      "decision_model_model" -> optString(nonEmptyString(o.select("decision_model_model"))),
      "smart_router_refs" -> candidateEntries(o.select("smart_router_refs")),
      "smart_router_min_score" -> o.select("smart_router_min_score").asOpt[BigDecimal].getOrElse(BigDecimal(0)),
      "smart_router_max_score" -> o.select("smart_router_max_score").asOpt[BigDecimal].getOrElse(BigDecimal(1)),
      "intent_router_refs" -> describedEntries(o.select("intent_router_refs")),
      "intent_router_instructions" -> optString(nonEmptyString(o.select("intent_router_instructions"))),
      "intent_router_min_confidence" -> o.select("intent_router_min_confidence").asOpt[BigDecimal].map(JsNumber.apply).getOrElse(JsNull).as[JsValue],
      "fusion_router_refs" -> candidateEntries(o.select("fusion_router_refs")),
      "fusion_router_judge_ref" -> optString(nonEmptyString(o.select("fusion_router_judge_ref"))),
      "fusion_router_judge_model" -> optString(nonEmptyString(o.select("fusion_router_judge_model"))),
      "fusion_router_synthesizer_ref" -> optString(nonEmptyString(o.select("fusion_router_synthesizer_ref"))),
      "fusion_router_synthesizer_model" -> optString(nonEmptyString(o.select("fusion_router_synthesizer_model"))),
    )
  }

  private def routingJson(ws: Workspace, providers: Seq[JsObject]): JsObject = {
    val byId = providers.map(p => Providers.idOf(p) -> p).toMap
    val real = providers.filterNot(p => p.select("provider").asOptString.exists(VirtualKinds.contains))
    val order = stringsOf(ws.compat.select("language_model_refs")).filter(byId.contains)
    Json.obj(
      "default_provider" -> optString(order.headOption),
      "order" -> order,
      "providers" -> real.map { p =>
        Json.obj(
          "id" -> Providers.idOf(p),
          "name" -> p.select("name").asOptString.getOrElse(""),
          "kind" -> p.select("provider").asOptString.getOrElse(""),
          "model" -> optString(nonEmptyString(p.select("options").select("model"))),
          "fallback" -> optString(nonEmptyString(p.select("provider_fallback"))),
          "chain" -> chainOf(p, byId),
        )
      },
      "load_balancers" -> providers.filter(_.select("provider").asOptString.contains("loadbalancer")).map(balancerJson),
      "routers" -> providers.filter(_.select("provider").asOptString.contains("otoroshi")).map(routerJson),
    )
  }

  private def saveRouting(ws: Workspace, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      providers <- Providers.list(ws.id)
      byId = providers.map(p => Providers.idOf(p) -> p).toMap
      real = providers.filterNot(p => p.select("provider").asOptString.exists(VirtualKinds.contains))
      fallbacks = obj(form, "fallbacks").getOrElse(Json.obj()).value.toSeq.map { case (providerId, value) =>
        val provider = real.find(p => Providers.idOf(p) == providerId).getOrElse(throw badRequest(s"the provider '$providerId' does not belong to this workspace"))
        val fallback = value match {
          case JsString(s) if s.nonEmpty => Some(s)
          case JsString(_) | JsNull => None
          case _ => throw badRequest(s"'fallbacks.$providerId' must be a provider id or null")
        }
        fallback.foreach { f =>
          if (f == providerId || !byId.contains(f)) throw badRequest(s"'$f' cannot be the fallback of '$providerId'")
        }
        (provider, fallback)
      }
      defaultProvider = string(form, "default_provider")
      order = stringsOf(ws.compat.select("language_model_refs")).filter(byId.contains)
      _ = defaultProvider.filterNot(order.contains).foreach(p => throw badRequest(s"the provider '$p' is not served by this workspace"))
      _ <- sequentially(fallbacks) { case (provider, fallback) =>
        Providers.update(provider ++ Json.obj("provider_fallback" -> optString(fallback)))
      }
      route <- defaultProvider match {
        case None => ws.route.vfuture
        case Some(id) => updateWorkspaceRoute(ws.id) { route =>
          val current = stringsOf(compatConfigOf(route).select("language_model_refs"))
          setOpenAiConfig(route, Json.obj("language_model_refs" -> (id +: current.filterNot(_ == id))))
        }
      }
      updated <- Providers.list(ws.id)
    } yield routingJson(ws.copy(route = route), updated)

  private def virtualProvider(ws: Workspace, id: String, kind: String)(using call: AiStudioApiRequest): Future[JsObject] =
    Providers.get(id).map {
      case Some(p) if metaOf(p, MetaWorkspace).contains(ws.id) && p.select("provider").asOptString.contains(kind) => p
      case _ => throw notFound(if (kind == "loadbalancer") "load balancer not found" else "router not found")
    }

  private def virtualEntity(ws: Workspace, existing: Option[JsObject], name: String, description: String, kind: String, options: JsObject): JsObject = {
    val prev = existing.getOrElse(Json.obj())
    val id = prev.select("id").asOptString.getOrElse(s"provider_ais_${randomId(20)}")
    Json.obj("models" -> Json.obj("include" -> Json.arr(), "exclude" -> Json.arr()), "guardrails" -> Json.arr(), "guardrails_fail_on_deny" -> false) ++ prev ++ Json.obj(
      "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
      "id" -> id,
      "name" -> name,
      "description" -> description,
      "tags" -> prev.select("tags").asOpt[JsArray].getOrElse(Json.arr()).as[JsArray],
      "metadata" -> (objOf(prev.select("metadata")) ++ workspaceMetadata(ws.id, "provider", MetaConnection -> id)),
      "provider" -> kind,
      "connection" -> Json.obj(),
      "options" -> (objOf(prev.select("options")) ++ options),
    )
  }

  private def checkVirtualName(name: String, providers: Seq[JsObject], existing: Option[JsObject]): Unit = {
    if (name.isEmpty) throw badRequest("'name' is required")
    val taken = providers.exists(_.select("name").asOptString.contains(name)) && !existing.exists(_.select("name").asOptString.contains(name))
    if (taken) throw conflict(s"the name '$name' is already used in this workspace")
  }

  private def saveBalancer(ws: Workspace, form: JsObject, existing: Option[JsObject])(using call: AiStudioApiRequest): Future[JsObject] =
    Providers.list(ws.id).flatMap { providers =>
      val real = providers.filterNot(p => p.select("provider").asOptString.exists(VirtualKinds.contains)).map(Providers.idOf)
      val current = existing.map(balancerJson)
      val name = string(form, "name").map(connectionName).orElse(current.map(_.select("name").asString)).getOrElse("balanced")
      val strategy = string(form, "strategy").orElse(current.map(_.select("strategy").asString)).getOrElse("round_robin")
      val targets: Seq[(String, BigDecimal, Option[String])] = form.value.get("targets") match {
        case None => current.map(_.select("targets").as[Seq[JsObject]].map(t => (t.select("ref").asOptString.getOrElse(""), t.select("weight").asOpt[BigDecimal].getOrElse(BigDecimal(1)), nonEmptyString(t.select("model"))))).getOrElse(real.take(2).map(r => (r, BigDecimal(1), None)))
        case Some(JsArray(values)) => values.toSeq.map {
          case JsString(ref) => (ref, BigDecimal(1), None)
          case t: JsObject => (t.select("ref").asOptString.getOrElse(""), number(t, "weight").filter(_ != 0).getOrElse(BigDecimal(1)), string(t, "model").map(_.trim).filter(_.nonEmpty))
          case _ => throw badRequest("'targets' must be an array of { ref, weight, model } objects")
        }
        case Some(_) => throw badRequest("'targets' must be an array of { ref, weight, model } objects")
      }
      checkVirtualName(name, providers, existing)
      if (!strategies.contains(strategy)) throw badRequest(s"'strategy' must be one of ${strategies.mkString(", ")}")
      val valid = targets.filter(_._1.nonEmpty)
      if (valid.isEmpty) throw badRequest("a load balancer needs at least one target")
      valid.map(_._1).filterNot(real.contains).headOption.foreach(r => throw badRequest(s"the target '$r' is not a provider of this workspace"))
      val entity = virtualEntity(ws, existing, name, "Load balancer", "loadbalancer", Json.obj(
        "refs" -> valid.map { case (ref, weight, model) => Json.obj("ref" -> ref, "weight" -> weight) ++ model.map(m => Json.obj("model" -> m)).getOrElse(Json.obj()) },
        "loadbalancing" -> strategy,
      ))
      (if (existing.isDefined) Providers.update(entity) else Providers.create(entity))
        .flatMap(saved => syncWorkspaceRefs(ws.id).map(_ => balancerJson(saved)))
    }

  // `marks`: metadata set on the router
  private def saveRouter(ws: Workspace, form: JsObject, existing: Option[JsObject], marks: JsObject = Json.obj())(using call: AiStudioApiRequest): Future[JsObject] =
    modalities.find(_.id == "decision").get.entities.list(ws.id).zip(Providers.list(ws.id)).flatMap { case (decisionModels, providers) =>
      val real = providers.filterNot(p => p.select("provider").asOptString.exists(VirtualKinds.contains)).map(Providers.idOf)
      val current = existing.map(routerJson).getOrElse(Json.obj(
        "name" -> "router", "code_router_refs" -> Json.arr(), "min_coding_score" -> 0.5, "auto_router_refs" -> Json.arr(), "auto_router_classifier_ref" -> JsNull,
        "cost_quality_tradeoff" -> 7, "allowed_models" -> Json.arr(), "fusion_router_refs" -> Json.arr(), "fusion_router_judge_ref" -> JsNull, "fusion_router_synthesizer_ref" -> JsNull,
      ))
      // candidates given as ids keep the entry already configured for them, { ref, model, score, cost } objects set it
      def refs(key: String): Seq[JsValue] = {
        val previous = current.select(key).asOpt[Seq[JsValue]].getOrElse(Seq.empty)
        form.value.get(key) match {
          case None => previous
          case Some(JsNull) => Seq.empty
          case Some(JsArray(values)) => candidatesGiven(key, values.toSeq, previous)
          case Some(_) => throw badRequest(s"'$key' must be an array of provider ids or { ref, model } objects")
        }
      }
      def ref(key: String): Option[String] = if (has(form, key)) string(form, key).map(_.trim).filter(_.nonEmpty) else current.select(key).asOptString
      def clamped(key: String, min: Int, max: Int, default: BigDecimal): BigDecimal =
        number(form, key).orElse(current.select(key).asOpt[BigDecimal]).getOrElse(default).max(BigDecimal(min)).min(BigDecimal(max))
      val name = string(form, "name").map(connectionName).getOrElse(current.select("name").asString)
      val code = refs("code_router_refs")
      val auto = refs("auto_router_refs")
      val fusion = refs("fusion_router_refs").take(8)
      val smart = refs("smart_router_refs")
      val intent: Seq[JsObject] = form.value.get("intent_router_refs") match {
        case None => describedEntries(current.select("intent_router_refs"))
        case Some(JsNull) => Seq.empty
        case Some(values: JsArray) =>
          val entries = describedEntries(JsDefined(values))
          if (entries.size != values.value.size) throw badRequest("'intent_router_refs' entries need a 'ref'")
          entries
        case Some(_) => throw badRequest("'intent_router_refs' must be an array of { ref, model, description } objects")
      }
      val decisionModel = ref("decision_model_ref")
      decisionModel.filterNot(decisionModels.map(_.select("id").asString).contains).foreach(m => throw badRequest(s"the decision model '$m' does not belong to this workspace"))
      val minConfidence = (if (has(form, "intent_router_min_confidence")) number(form, "intent_router_min_confidence") else current.select("intent_router_min_confidence").asOpt[BigDecimal])
        .map(_.max(BigDecimal(0)).min(BigDecimal(1)))
      val singles = Seq("auto_router_classifier_ref", "fusion_router_judge_ref", "fusion_router_synthesizer_ref").map(k => k -> ref(k))
      // the routing model the router is set to, and its named endpoints, kept when the form does not give them
      val stored = existing.map(e => storedEndpoints(e.select("options"))).getOrElse(Seq.empty)
      val mode: Option[JsValue] = if (has(form, "mode")) Some(optString(string(form, "mode").map(_.trim).filter(_.nonEmpty).map(modeGiven))) else None
      val endpoints: Option[Seq[(String, JsObject)]] = form.value.get("endpoints") match {
        case None => None
        case Some(JsNull) => Some(Seq.empty)
        case Some(JsArray(values)) =>
          val named = values.toSeq.map {
            case e: JsObject => endpointGiven(e, stored.toMap)
            case _ => throw badRequest("'endpoints' entries must be { name, mode, ... } objects")
          }
          named.groupBy(_._1).collectFirst { case (n, same) if same.size > 1 => n }.foreach(n => throw badRequest(s"two endpoints are named '$n'"))
          Some(named)
        case Some(_) => throw badRequest("'endpoints' must be an array of { name, mode, ... } objects")
      }
      val effectiveEndpoints = endpoints.getOrElse(stored)
      val effectiveMode = mode.map(_.asOptString).getOrElse(existing.flatMap(e => nonEmptyString(e.at("options.mode")))).flatMap(m => modeIdOf(JsDefined(JsString(m))))
      val lists: Map[String, Seq[JsValue]] = Map("code_router_refs" -> code, "auto_router_refs" -> auto, "smart_router_refs" -> smart, "intent_router_refs" -> intent, "fusion_router_refs" -> fusion)
      checkVirtualName(name, providers, existing)
      if (effectiveEndpoints.nonEmpty) {
        // an endpoint routes on its own candidates, or on the ones of its router
        effectiveEndpoints.foreach { case (n, cfg) =>
          val key = refsKeyOf(modeIdOf(cfg.select("mode")).getOrElse("smart"))
          if (refsOf(cfg.select(key)).isEmpty && lists(key).isEmpty) throw badRequest(s"the endpoint '$n' needs candidates: in its own '$key', or in the one of the router")
        }
      } else effectiveMode match {
        case Some(m) => if (lists(refsKeyOf(m)).isEmpty) throw badRequest(s"a router set to the $m-router needs candidates in '${refsKeyOf(m)}'")
        case None => if (code.isEmpty && auto.isEmpty && fusion.isEmpty && smart.isEmpty && intent.isEmpty) throw badRequest("a router needs candidates in 'code_router_refs', 'auto_router_refs', 'smart_router_refs', 'intent_router_refs' or 'fusion_router_refs'")
      }
      val endpointProviders = endpoints.getOrElse(Seq.empty).flatMap { case (_, cfg) =>
        (endpointLists :+ "intent_router_refs").flatMap(k => refsOf(cfg.select(k))) ++ endpointRefs.filterNot(_ == "decision_model_ref").flatMap(k => nonEmptyString(cfg.select(k)))
      }
      ((code ++ auto ++ fusion ++ smart ++ intent).map(entryRef) ++ singles.flatMap(_._2) ++ endpointProviders).filterNot(real.contains).headOption.foreach(r => throw badRequest(s"'$r' is not a provider of this workspace"))
      endpoints.getOrElse(Seq.empty).flatMap { case (_, cfg) => nonEmptyString(cfg.select("decision_model_ref")) }
        .filterNot(decisionModels.map(_.select("id").asString).contains).headOption.foreach(m => throw badRequest(s"the decision model '$m' does not belong to this workspace"))
      val entity = virtualEntity(ws, existing, name, "Otoroshi router", "otoroshi", Json.obj(
        "code_router_refs" -> code,
        "min_coding_score" -> clamped("min_coding_score", 0, 1, BigDecimal(0.5)),
        "auto_router_refs" -> auto,
        "auto_router_classifier_ref" -> optString(singles(0)._2),
        "auto_router_classifier_model" -> optString(ref("auto_router_classifier_model")),
        "cost_quality_tradeoff" -> clamped("cost_quality_tradeoff", 0, 10, BigDecimal(7)),
        "allowed_models" -> strings(form, "allowed_models").getOrElse(stringsOf(current.select("allowed_models"))).map(_.trim).filter(_.nonEmpty),
        "decision_model_ref" -> optString(decisionModel),
        "decision_model_model" -> optString(ref("decision_model_model")),
        "smart_router_refs" -> smart,
        "smart_router_min_score" -> clamped("smart_router_min_score", 0, 1, BigDecimal(0)),
        "smart_router_max_score" -> clamped("smart_router_max_score", 0, 1, BigDecimal(1)),
        "intent_router_refs" -> intent,
        "intent_router_instructions" -> optString(ref("intent_router_instructions")),
        "intent_router_min_confidence" -> minConfidence.map(JsNumber.apply).getOrElse(JsNull).as[JsValue],
        "fusion_router_refs" -> fusion,
        "fusion_router_judge_ref" -> optString(singles(1)._2),
        "fusion_router_judge_model" -> optString(ref("fusion_router_judge_model")),
        "fusion_router_synthesizer_ref" -> optString(singles(2)._2),
        "fusion_router_synthesizer_model" -> optString(ref("fusion_router_synthesizer_model")),
      ) ++ JsObject(
        mode.map("mode" -> _).toSeq ++
          endpoints.map(e => "endpoints" -> (if (e.isEmpty) JsNull else JsObject(e))).toSeq
      ))
      val marked = if (marks.value.isEmpty) entity else entity ++ Json.obj("metadata" -> (objOf(entity.select("metadata")) ++ marks))
      (if (existing.isDefined) Providers.update(marked) else Providers.create(marked))
        .flatMap(saved => syncWorkspaceRefs(ws.id).map(_ => routerJson(saved)))
    }

  private def deleteVirtual(ws: Workspace, id: String, kind: String)(using call: AiStudioApiRequest): Future[Unit] =
    virtualProvider(ws, id, kind).flatMap(_ => Providers.delete(id)).flatMap(_ => syncWorkspaceRefs(ws.id)).map(_ => ())

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // free offers (see catalog/freeoffers.scala)
  /////////////////////////////////////////////////////////////////////////////////////////////////

  // An offer becomes a provider like the others, with the models that are free and who accepted its conditions, and one
  // router goes from an account to the next. Nothing is connected without `accept`, and an offer has one account in a
  // workspace: giving another key replaces the first one, several accounts being what most providers forbid.

  private val FreeEndpoint = "auto"

  private def freeOffers: FreeOffers = {
    if (!AiStudioConfig.current(env).freeOffers) throw forbidden("the free offers are turned off on this gateway")
    FreeOffers.current
  }

  private def checkAccepted(form: JsObject): Unit =
    if (!boolean(form, "accept").contains(true)) throw badRequest("the conditions of a free offer have to be accepted: 'accept' must be true")

  // an account given for an offer: its key, none for an offer that works without one, and the fields of its url
  private final case class FreeAccount(offer: FreeOffer, token: String, fields: Map[String, String])

  private def freeAccountFrom(form: JsObject): FreeAccount = {
    val id = string(form, "offer").getOrElse(throw badRequest("'offer' is required"))
    val offer = freeOffers.find(id).getOrElse(throw badRequest(s"unknown free offer '$id'"))
    val token = string(form, "token").map(_.trim).getOrElse("")
    if (token.isEmpty && !offer.start) throw badRequest(s"${offer.name} needs an api key")
    if (token.exists(c => c.isWhitespace || c.isControl)) throw badRequest(s"the key of ${offer.name} is not an api key: it has spaces")
    // each comma separated part would be an account of its own
    if (token.contains(",")) throw badRequest(s"give one key for ${offer.name}")
    val given_ = obj(form, "fields").getOrElse(Json.obj())
    val fields = offer.fields.map { f =>
      val name = f.select("name").asString
      val label = f.select("label").asOptString.getOrElse(name)
      val value = string(given_, name).map(_.trim).filter(_.nonEmpty).getOrElse(throw badRequest(s"${offer.name} needs its ${label.toLowerCase}"))
      if (!value.matches(f.select("pattern").asOptString.getOrElse("^[A-Za-z0-9_.-]+$"))) throw badRequest(s"the ${label.toLowerCase} of ${offer.name} is not valid")
      name -> value
    }.toMap
    FreeAccount(offer, token, fields)
  }

  private def freeConnection(account: FreeAccount, entry: JsObject, names: Seq[String])(using call: AiStudioApiRequest): Connection = {
    val offer = account.offer
    val base = connectionName(if (offer.provider == FreeOffers.genericKind) offer.id else offer.provider)
    val name = LazyList.from(1).map(i => if (i == 1) base else s"${base}_$i").find(n => !names.contains(n)).get
    newConnection(entry, names).copy(
      name = name,
      description = s"${offer.name}, free offer",
      baseUrl = offer.baseUrl(account.fields).getOrElse(entry.select("base_url").asOptString.getOrElse("")),
      token = account.token,
      seed = Json.obj(
        "metadata" -> Json.obj(
          MetaFreeOffer -> offer.id,
          MetaFreeAcceptedBy -> call.user.flatMap(_.select("email").asOptString).getOrElse(call.apikey.clientName),
          MetaFreeAcceptedAt -> nowIso(),
          MetaFreeVersion -> freeOffers.version,
        ),
        "models" -> Json.obj("include" -> offer.include, "exclude" -> Json.arr()),
        // a limit that is reached is remembered until it starts again, the router goes to the next account meanwhile
        "quota_memory" -> (Json.obj("enabled" -> true, "scope" -> "account") ++ offer.quota),
      ),
    )
  }

  // The provider a connection would be, to try it before it is one
  private def tryFree(account: FreeAccount, conn: Connection, entry: JsObject): Future[FreeOfferTrial.Outcome] = {
    val id = s"free_${account.offer.id}"
    val draft = Json.obj(
      "id" -> id, "name" -> conn.name, "provider" -> conn.kind, "connection" -> buildConnection(conn, Some(entry)), "options" -> Json.obj(),
      "models" -> Json.obj("include" -> account.offer.include),
    )
    // the key may be a reference to a vault
    env.vaults.fillSecretsAsync(id, draft.stringify).flatMap(filled => AiProvider.format.reads(filled.parseJson) match {
      case JsError(_)             => FreeOfferTrial.Unavailable("the provider is not valid").vfuture
      case JsSuccess(provider, _) => FreeOfferTrial.run(account.offer, provider)
    })
  }

  private def freeResult(offer: FreeOffer, status: String, message: Option[String] = None, conn: Option[Connection] = None): JsObject =
    Json.obj("offer" -> offer.id, "name" -> offer.name, "status" -> status) ++
      message.map(m => Json.obj("message" -> m)).getOrElse(Json.obj()) ++
      conn.map(c => Json.obj("connection" -> Json.obj("id" -> c.id, "name" -> c.name))).getOrElse(Json.obj())

  // the kind of the gateway that calls an offer
  private def freeEntry(offer: FreeOffer): JsObject = catalogEntry(offer.provider).getOrElse(throw AiStudioApiError(500, "internal_error", s"unknown provider kind '${offer.provider}'"))

  /**
   * Connects accounts: each one is tried first, all at once, then the ones that answer are saved one after the other. What
   * comes of each is told apart, so a file with one bad key still connects the others.
   */
  private def connectFree(ws: Workspace, accounts: Seq[FreeAccount])(using call: AiStudioApiRequest): Future[Seq[JsObject]] = {
    if (!Providers.canWrite(Json.obj("_loc" -> ws.location))) throw forbidden("you cannot write the providers of this workspace")
    accounts.groupBy(_.offer.id).collectFirst { case (_, same) if same.size > 1 => same.head.offer }.foreach { offer =>
      throw badRequest(s"give one account for ${offer.name}: a workspace has one for each offer")
    }
    realConnections(ws.id).flatMap { before =>
      def current(all: Seq[Connection], account: FreeAccount): Option[Connection] = all.find(c => freeOfferOf(c).contains(account.offer.id))
      // the connection of an account as it would be: the one of its offer with the new key, or a new one
      def draftOf(all: Seq[Connection], account: FreeAccount): Connection = current(all, account) match {
        case Some(conn) => conn.copy(token = account.token, baseUrl = account.offer.baseUrl(account.fields).getOrElse(conn.baseUrl), enabled = true)
        case None       => freeConnection(account, freeEntry(account.offer), all.map(_.name))
      }
      Future.sequence(accounts.map(a => tryFree(a, draftOf(before, a), freeEntry(a.offer)).map(a -> _))).flatMap { tried =>
        tried.foldLeft((Seq.empty[JsObject], Seq.empty[String]).vfuture) { case (acc, (account, outcome)) =>
          acc.flatMap { case (results, added) => outcome match {
            case FreeOfferTrial.Refused(message)     => (results :+ freeResult(account.offer, "refused", message.some), added).vfuture
            case FreeOfferTrial.Unavailable(message) => (results :+ freeResult(account.offer, "unavailable", message.some), added).vfuture
            case FreeOfferTrial.Works(model, notice) =>
              realConnections(ws.id).flatMap { all =>
                val known = current(all, account)
                val draft = draftOf(all, account)
                // the default model of who already has the account is theirs
                val text = known.flatMap(_.modalities.get("text")).filter(_.model.nonEmpty).getOrElse(ModalityConf(true, model, None))
                val conn = draft.copy(modalities = draft.modalities + ("text" -> text.copy(enabled = true)))
                saveConnection(ws, conn, Some(freeEntry(account.offer))).flatMap(_ => connection(ws.id, conn.id)).map { saved =>
                  val id = saved.entities.get("text").map(Providers.idOf).toSeq
                  (results :+ freeResult(account.offer, if (known.isDefined) "updated" else "added", notice, saved.some), if (known.isDefined) added else added ++ id)
                }
              }
          }}
        }
      }.flatMap { case (results, added) => (if (added.isEmpty) None.vfuture else syncFreeRouter(ws, added)).flatMap(_ => refreshProviders()).map(_ => results) }
    }
  }

  // what was just connected answers at once on this node, without waiting for the next refresh of its state: a chat
  // opened from the form comes before it
  private def refreshProviders(): Future[Unit] =
    ext.datastores.providersDatastore.findAllAndFillSecrets().map(all => ext.states.updateProviders(all))

  private def freeRouterOf(providers: Seq[JsObject]): Option[JsObject] = providers.find(metaOf(_, MetaFreeRouter).contains("true"))

  // the model of the free router, as a request names it (see AiStudio.workspaceModels)
  private def freeModelOf(router: JsObject): Option[String] = AiProvider.format.reads(router).asOpt
    .filter(p => storedEndpoints(JsDefined(p.options)).exists(_._1 == FreeEndpoint))
    .map(p => s"${p.slugName}/$FreeEndpoint")

  /**
   * The router over the free offers of a workspace: it tries them in the order of the catalog, whatever they cost, all of
   * them being free. The providers `added` join its candidates and the ones that are gone leave them. The rest is as the
   * workspace has it: a candidate that was removed, moved or added by hand stays so.
   */
  private def syncFreeRouter(ws: Workspace, added: Seq[String])(using call: AiStudioApiRequest): Future[Option[JsObject]] = Providers.list(ws.id).flatMap { providers =>
    val real = providers.filterNot(p => p.select("provider").asOptString.exists(VirtualKinds.contains))
    def rankOf(p: JsObject): Int = metaOf(p, MetaFreeOffer).flatMap(FreeOffers.current.find).map(_.rank).getOrElse(FreeOffers.defaultRank)
    def candidate(p: JsObject): JsObject = Json.obj("ref" -> Providers.idOf(p), "score" -> (100 - rankOf(p)), "cost" -> 0)
    // listed in the order they are tried
    def insert(entries: Seq[JsValue], entry: JsObject): Seq[JsValue] = {
      val score = entry.select("score").as[BigDecimal]
      val (before, after) = entries.span(e => e.select("score").asOpt[BigDecimal].forall(_ >= score))
      before ++ (entry +: after)
    }
    val free = real.filter(p => metaOf(p, MetaFreeOffer).isDefined).sortBy(rankOf)
    freeRouterOf(providers) match {
      case None if added.isEmpty || free.isEmpty => None.vfuture
      case None =>
        val names = providers.flatMap(_.select("name").asOptString)
        val name = LazyList.from(1).map(i => if (i == 1) "free" else s"free_$i").find(n => !names.contains(n)).get
        saveRouter(ws, Json.obj(
          "name" -> name,
          "endpoints" -> Json.arr(Json.obj("name" -> FreeEndpoint, "mode" -> "code", "min_coding_score" -> 0, "code_router_refs" -> free.map(candidate))),
        ), None, Json.obj(MetaFreeRouter -> "true")).map(_.some)
      case Some(router) =>
        val endpoints = storedEndpoints(router.select("options"))
        val live = real.map(Providers.idOf)
        val updated = endpoints.map {
          case (FreeEndpoint, cfg) =>
            val entries = candidateEntries(cfg.select("code_router_refs")).filter(e => live.contains(entryRef(e)))
            val missing = free.filter(p => added.contains(Providers.idOf(p)) && !entries.exists(e => entryRef(e) == Providers.idOf(p)))
            (FreeEndpoint, cfg ++ Json.obj("code_router_refs" -> JsArray(missing.map(candidate).foldLeft(entries)(insert))))
          case other => other
        }
        if (updated == endpoints) router.some.vfuture
        else if (updated.exists { case (name, cfg) => name == FreeEndpoint && refsOf(cfg.select("code_router_refs")).isEmpty }) {
          Providers.delete(Providers.idOf(router)).flatMap(_ => syncWorkspaceRefs(ws.id)).map(_ => None)
        } else {
          val forms = updated.map { case (name, cfg) => Json.obj("name" -> name, "mode" -> nonEmptyString(cfg.select("mode")).getOrElse("smart")) ++ endpointFields(cfg) }
          saveRouter(ws, Json.obj("endpoints" -> forms), Some(router)).map(_.some)
        }
    }
  }

  private def signInOffer(id: String): FreeOffer = freeOffers.find(id).filter(_.connect.contains("openrouter")).getOrElse(throw notFound(s"no sign in for the free offer '$id'"))

  // the offers, and what this workspace has of them
  private def freeOffersJson(ws: Workspace)(using call: AiStudioApiRequest): Future[JsObject] = {
    val offers = freeOffers
    realConnections(ws.id).zip(Providers.list(ws.id)).map { case (connections, providers) =>
      offers.json ++ Json.obj(
        "offers" -> offers.all.map { offer =>
          offer.json ++ connections.find(c => freeOfferOf(c).contains(offer.id)).map { c =>
            val text = c.entities("text")
            Json.obj("connection" -> (Json.obj(
              "id" -> c.id,
              "name" -> c.name,
              "enabled" -> c.enabled,
              "model" -> c.modalities.get("text").map(_.model).getOrElse("").json,
              "accepted_by" -> optString(metaOf(text, MetaFreeAcceptedBy)),
              "accepted_at" -> optString(metaOf(text, MetaFreeAcceptedAt)),
            ) ++ exhaustedJson(c)))
          }.getOrElse(Json.obj())
        },
        "model" -> optString(freeRouterOf(providers).flatMap(freeModelOf)),
      )
    }
  }

  /**
   * Trying the studio with nothing: the offer that works without an account, in the workspace that is given, or in one of
   * its own. The offer is tried before anything is created. Asked twice, it answers with what is already there.
   */
  private def startFree(form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    checkAccepted(form)
    val offer = freeOffers.start.getOrElse(throw notFound("no free offer works without an account at the moment"))
    val config = AiStudioConfig.current(env)
    val existing: Future[Option[Workspace]] = string(form, "workspace").map(_.trim).filter(_.nonEmpty) match {
      case Some(id) => workspace(id).map { ws =>
        if (!Routes.canWrite(ws.route)) throw forbidden("you cannot write this workspace")
        ws.some
      }
      case None => workspaceRoutes().map(_.find(r => metaOf(r, MetaFreeWorkspace).contains("true") && Routes.canWrite(r))
        .flatMap(r => metaOf(r, MetaWorkspace).map(id => Workspace(id, r))))
    }
    def created(): Future[Workspace] = {
      def attempt(i: Int): Future[JsObject] = createWorkspace(Json.obj(
        "name" -> (if (i == 1) "Free playground" else s"Free playground $i"),
        "description" -> "Free models, to try AI Studio",
      ) ++ JsObject(string(form, "organization").map(o => "organization" -> JsString(o)).toSeq)).recoverWith {
        case e: AiStudioApiError if e.status == 409 && i < 20 => attempt(i + 1)
      }
      attempt(1).flatMap { json =>
        val id = json.select("id").asString
        updateWorkspaceRoute(id)(route => route ++ Json.obj("metadata" -> (objOf(route.select("metadata")) ++ Json.obj(MetaFreeWorkspace -> "true"))))
          .map(route => Workspace(id, route))
      }
    }
    val account = FreeAccount(offer, "", Map.empty)
    for {
      found    <- existing
      ready    <- found.map(ws => realConnections(ws.id).map(_.exists(c => freeOfferOf(c).contains(offer.id) && c.enabled))).getOrElse(false.vfuture)
      // before a workspace is created for it
      outcome  <- if (ready || found.isDefined) None.vfuture else tryFree(account, freeConnection(account, freeEntry(offer), Seq.empty), freeEntry(offer)).map(_.some)
      _         = outcome.foreach {
        case FreeOfferTrial.Works(_, _)       => ()
        case FreeOfferTrial.Refused(m)        => throw AiStudioApiError(502, "bad_gateway", m)
        case FreeOfferTrial.Unavailable(m)    => throw AiStudioApiError(502, "bad_gateway", m)
      }
      ws       <- found.map(_.vfuture).getOrElse(created())
      results  <- if (ready) Seq(freeResult(offer, "ready")).vfuture else connectFree(ws, Seq(account))
      _         = results.find(r => Set("refused", "unavailable").contains(r.select("status").asString)).foreach { r =>
        throw AiStudioApiError(502, "bad_gateway", r.select("message").asOptString.getOrElse(s"${offer.name} does not answer"))
      }
      router   <- Providers.list(ws.id).map(freeRouterOf).flatMap {
        case None    => Providers.list(ws.id).flatMap(all => syncFreeRouter(ws, all.filter(p => metaOf(p, MetaFreeOffer).isDefined).map(Providers.idOf))).flatMap(_ => Providers.list(ws.id).map(freeRouterOf))
        case router  => router.vfuture
      }
      _        <- refreshProviders()
      route    <- workspace(ws.id).map(_.route)
    } yield Json.obj(
      "workspace" -> workspaceJson(route, config),
      "model"     -> optString(router.flatMap(freeModelOf)),
      "results"   -> results,
    )
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // presets (see pages/Presets.jsx)
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private def messageOf(list: JsLookupResult, role: String): String =
    list.asOpt[Seq[JsObject]].getOrElse(Seq.empty).find(_.select("role").asOptString.contains(role)).flatMap(_.select("content").asOptString).getOrElse("")

  private def presetJson(preset: JsObject, providers: Seq[JsObject]): JsObject = {
    val id = Contexts.idOf(preset)
    Json.obj(
      "id" -> id,
      "name" -> preset.select("name").asOptString.getOrElse(""),
      "description" -> preset.select("description").asOptString.getOrElse(""),
      "system" -> messageOf(preset.select("pre_messages"), "system"),
      "trailing" -> messageOf(preset.select("post_messages"), "user"),
      "providers" -> providers.filter(p => stringsOf(p.select("context").select("contexts")).contains(id)).map(Providers.idOf),
    )
  }

  private def attachPreset(providers: Seq[JsObject], presetId: String, selected: Seq[String])(using call: AiStudioApiRequest): Future[Unit] =
    sequentially(providers) { p =>
      val contexts = stringsOf(p.select("context").select("contexts"))
      val has = contexts.contains(presetId)
      val wants = selected.contains(Providers.idOf(p))
      if (has == wants) ().vfuture
      else {
        val current = objOf(p.select("context"))
        val next = if (wants) contexts :+ presetId else contexts.filterNot(_ == presetId)
        val default = current.select("default").asOptString.filterNot(d => !wants && d == presetId)
        Providers.update(p ++ Json.obj("context" -> (current ++ Json.obj("default" -> optString(default), "contexts" -> next))))
      }
    }

  private def workspacePreset(ws: Workspace, id: String)(using call: AiStudioApiRequest): Future[JsObject] =
    Contexts.get(id).map {
      case Some(c) if metaOf(c, MetaWorkspace).contains(ws.id) => c
      case _ => throw notFound("preset not found")
    }

  private def savePreset(ws: Workspace, form: JsObject, existing: Option[JsObject])(using call: AiStudioApiRequest): Future[JsObject] =
    Providers.list(ws.id).flatMap { providers =>
      val providerIds = providers.map(Providers.idOf)
      val current = existing.map(e => presetJson(e, providers))
      val prev = existing.getOrElse(Json.obj())
      val name = string(form, "name").map(_.replaceAll("\\s+", "-")).orElse(current.map(_.select("name").asString)).getOrElse("")
      if (name.trim.isEmpty) throw badRequest("'name' is required")
      val system = if (has(form, "system")) string(form, "system").getOrElse("") else current.map(_.select("system").asString).getOrElse("")
      val trailing = if (has(form, "trailing")) string(form, "trailing").getOrElse("") else current.map(_.select("trailing").asString).getOrElse("")
      val selected = strings(form, "providers").getOrElse(current.map(c => stringsOf(c.select("providers"))).getOrElse(providerIds))
      selected.filterNot(providerIds.contains).headOption.foreach(p => throw badRequest(s"the provider '$p' does not belong to this workspace"))
      val entity = prev ++ Json.obj(
        "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
        "id" -> prev.select("id").asOptString.getOrElse(s"context_ais_${randomId(20)}"),
        "name" -> name,
        "description" -> (if (has(form, "description")) string(form, "description").getOrElse("") else current.map(_.select("description").asString).getOrElse("")),
        "tags" -> prev.select("tags").asOpt[JsArray].getOrElse(Json.arr()).as[JsArray],
        "metadata" -> (objOf(prev.select("metadata")) ++ workspaceMetadata(ws.id, "context")),
        "pre_messages" -> (if (system.nonEmpty) Json.arr(Json.obj("role" -> "system", "content" -> system)) else Json.arr()),
        "post_messages" -> (if (trailing.nonEmpty) Json.arr(Json.obj("role" -> "user", "content" -> trailing)) else Json.arr()),
      )
      for {
        saved <- if (existing.isDefined) Contexts.update(entity) else Contexts.create(entity)
        _ <- attachPreset(providers, Contexts.idOf(saved), selected)
        _ <- syncWorkspaceRefs(ws.id)
        updated <- Providers.list(ws.id)
      } yield presetJson(saved, updated)
    }

  private def deletePreset(ws: Workspace, id: String)(using call: AiStudioApiRequest): Future[Unit] =
    for {
      _ <- workspacePreset(ws, id)
      providers <- Providers.list(ws.id)
      _ <- attachPreset(providers, id, Seq.empty)
      _ <- Contexts.delete(id)
      _ <- syncWorkspaceRefs(ws.id)
    } yield ()

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // tools (see lib/tools.js and pages/Tools.jsx)
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private final case class ToolKind(id: String, entities: Entities, option: String, kind: String)

  private val toolKinds = Seq(
    ToolKind("functions", Functions, "tool_functions", "tool-function"),
    ToolKind("mcp", McpConnectors, "mcp_connectors", "mcp-connector"),
    ToolKind("search", SearchEngines, "search_engines", "search-engine"),
  )

  private val searchProviders = Seq("tavily", "brave", "exa", "searchapi", "google", "staan", "searxng", "duckduckgo")

  // The studio only creates MCP connectors speaking the stateless Streamable HTTP revision: every request is
  // self-contained, so no session survives a restart or hops to another Otoroshi instance.
  private val McpTransportKind = "http_2026_07_28"

  private val defaultParameters = Json.obj("type" -> "object", "properties" -> Json.obj("city" -> Json.obj("type" -> "string", "description" -> "The city name")), "required" -> Json.arr("city"))

  // A tool function entity stores the *properties* of its json schema, and the required ones next to them
  // (that is what the providers and the MCP endpoint wrap into an `inputSchema`). The form speaks the whole
  // schema, which is what everybody writes, so it is unwrapped on the way in and rebuilt on the way out.
  private def schemaOf(parameters: JsObject, required: Seq[String]): JsObject =
    if (parameters.select("type").asOptString.contains("object") && parameters.select("properties").asOpt[JsObject].isDefined) parameters
    else Json.obj("type" -> "object", "properties" -> parameters, "required" -> (if (required.nonEmpty) required else parameters.keys.toSeq))

  private def propertiesOf(schema: JsObject): JsObject =
    if (schema.select("type").asOptString.contains("object")) schema.select("properties").asOpt[JsObject].getOrElse(schema) else schema

  private def requiredOf(schema: JsObject): Seq[String] =
    schema.select("required").asOpt[Seq[String]].getOrElse(propertiesOf(schema).keys.toSeq)

  private def toolKind(id: String): ToolKind = toolKinds.find(_.id == id).getOrElse(throw notFound(s"unknown tool kind '$id', expected ${toolKinds.map(_.id).mkString(", ")}"))

  // Ready-made http functions, offered in one click by the studio (see lib/tools.js). `template` on creation
  // fills the whole form; anything sent alongside overrides it.
  private val functionTemplates: Map[String, JsObject] = Map(
    "web_fetch" -> Json.obj(
      "name" -> "web_fetch",
      "description" -> "Fetch a web page or a document at a given URL and return its content as markdown",
      "parameters" -> Json.obj(
        "type" -> "object",
        "properties" -> Json.obj("url" -> Json.obj("type" -> "string", "description" -> "The absolute URL to fetch, for instance https://example.com/article")),
        "required" -> Json.arr("url"),
      ),
      "url" -> "${url}",
      "method" -> "GET",
      "timeout" -> 30000,
      "kreuzberg" -> true,
    )
  )

  private def attachedProviders(providers: Seq[JsObject], kind: ToolKind, id: String): Seq[String] =
    providers.filter(p => stringsOf(p.select("options").select(kind.option)).contains(id)).map(Providers.idOf)

  private def attachTool(providers: Seq[JsObject], kind: ToolKind, id: String, selected: Seq[String])(using call: AiStudioApiRequest): Future[Unit] =
    sequentially(providers) { p =>
      val list = stringsOf(p.select("options").select(kind.option))
      val has = list.contains(id)
      val wants = selected.contains(Providers.idOf(p))
      if (has == wants) ().vfuture
      else Providers.update(p ++ Json.obj("options" -> (objOf(p.select("options")) ++ Json.obj(kind.option -> (if (wants) list :+ id else list.filterNot(_ == id))))))
    }

  // the tool form of the studio, read from an existing entity
  private def toolFormOf(kind: ToolKind, tool: JsObject, providers: Seq[JsObject]): JsObject = {
    val common = Json.obj(
      "id" -> kind.entities.idOf(tool),
      "name" -> tool.select("name").asOptString.getOrElse(""),
      "description" -> tool.select("description").asOptString.getOrElse(""),
      "providers" -> attachedProviders(providers, kind, kind.entities.idOf(tool)),
    )
    kind.id match {
      case "functions" =>
        val backend = tool.select("backend").select("options")
        common ++ Json.obj(
          "parameters" -> tool.select("parameters").asOpt[JsObject].map(p => schemaOf(p, stringsOf(tool.select("required")))).getOrElse(defaultParameters),
          "url" -> backend.select("url").asOptString.getOrElse(""),
          // what the gateway calls a function with when it names no method
          "method" -> nonEmptyString(backend.select("method")).getOrElse("POST"),
          "headers" -> objOf(backend.select("headers")),
          "body" -> backend.select("body").asOptString.getOrElse(""),
          "timeout" -> backend.select("timeout").asOpt[BigDecimal].filter(_ != 0).getOrElse(BigDecimal(30000)),
          "kreuzberg" -> backend.select("kreuzberg").asOpt[Boolean].getOrElse(false),
        )
      case "mcp" =>
        val transport = tool.select("transport").select("options")
        common ++ Json.obj(
          "transport" -> nonEmptyString(tool.select("transport").select("kind")).getOrElse(McpTransportKind),
          "enabled" -> !tool.select("enabled").asOpt[Boolean].contains(false),
          "url" -> transport.select("url").asOptString.getOrElse(""),
          "headers" -> objOf(transport.select("headers")),
          "timeout" -> transport.select("timeout").asOpt[BigDecimal].filter(_ != 0).getOrElse(BigDecimal(30000)),
        )
      case _ =>
        val connection = tool.select("config").select("connection")
        common ++ Json.obj(
          "search_provider" -> tool.select("provider").asOptString.getOrElse(""),
          "token" -> connection.select("token").asOptString.getOrElse(""),
          "base_url" -> connection.select("base_url").asOptString.getOrElse(""),
        )
    }
  }

  private def workspaceTool(ws: Workspace, kind: ToolKind, id: String)(using call: AiStudioApiRequest): Future[JsObject] =
    kind.entities.get(id).map {
      case Some(t) if metaOf(t, MetaWorkspace).contains(ws.id) => t
      case _ => throw notFound("tool not found")
    }

  private def saveTool(ws: Workspace, kind: ToolKind, rawForm: JsObject, existing: Option[JsObject])(using call: AiStudioApiRequest): Future[JsObject] =
    Providers.list(ws.id).flatMap { providers =>
      val form = string(rawForm, "template") match {
        case None        => existing.map(t => unmasked(rawForm, toolFormOf(kind, t, providers))).getOrElse(rawForm)
        case Some(_) if kind.id != "functions" || existing.isDefined =>
          throw badRequest("'template' only applies when creating an http function")
        case Some(id)    =>
          functionTemplates.getOrElse(id, throw badRequest(s"unknown template '$id', expected ${functionTemplates.keys.mkString(", ")}")) ++ rawForm
      }
      val providerIds = providers.map(Providers.idOf)
      val current = existing.map(t => toolFormOf(kind, t, providers))
      def text(key: String, default: String = ""): String =
        if (has(form, key)) string(form, key).getOrElse("") else current.flatMap(_.select(key).asOptString).getOrElse(default)
      def headers: JsObject = if (has(form, "headers")) obj(form, "headers").getOrElse(Json.obj()) else current.map(c => objOf(c.select("headers"))).getOrElse(Json.obj())
      def timeout: BigDecimal = number(form, "timeout").orElse(current.flatMap(_.select("timeout").asOpt[BigDecimal])).getOrElse(BigDecimal(30000))
      val name = text("name")
      val description = text("description")
      if (name.trim.isEmpty) throw badRequest("'name' is required")
      val selected = strings(form, "providers").getOrElse(current.map(c => stringsOf(c.select("providers"))).getOrElse(providerIds))
      selected.filterNot(providerIds.contains).headOption.foreach(p => throw badRequest(s"the provider '$p' does not belong to this workspace"))
      val (base, patch) = kind.id match {
        case "functions" =>
          val url = text("url")
          if (url.trim.isEmpty) throw badRequest("'url' is required")
          val parameters = if (has(form, "parameters")) obj(form, "parameters").getOrElse(defaultParameters) else current.map(c => objOf(c.select("parameters"))).getOrElse(defaultParameters)
          val body = text("body")
          (existing.getOrElse(Functions.template()), Json.obj(
            "name" -> name,
            "description" -> description,
            "strict" -> false,
            "parameters" -> propertiesOf(parameters),
            "required" -> requiredOf(parameters),
            "backend" -> Json.obj(
              "kind" -> "Http",
              // what the studio does not show (tls, proxy, response selection…) is kept as it was set
              "options" -> (existing.map(e => objOf(e.select("backend").select("options"))).getOrElse(Json.obj()) ++
                Json.obj(
                  "url" -> url,
                  "method" -> text("method", "GET"),
                  "headers" -> headers,
                  "timeout" -> timeout,
                  "kreuzberg" -> boolean(form, "kreuzberg").orElse(current.flatMap(_.select("kreuzberg").asOpt[Boolean])).getOrElse(false),
                ) ++ (if (body.nonEmpty) Json.obj("body" -> body) else Json.obj())),
            ),
          ))
        case "mcp" =>
          val url = text("url")
          if (url.trim.isEmpty) throw badRequest("'url' is required")
          (existing.getOrElse(McpConnectors.template()), Json.obj(
            "name" -> name,
            "description" -> description,
            "enabled" -> boolean(form, "enabled").orElse(current.flatMap(_.select("enabled").asOpt[Boolean])).getOrElse(true),
            // an existing connector keeps the transport it was given, whoever created it
            "transport" -> Json.obj(
              "kind" -> existing.flatMap(t => nonEmptyString(t.select("transport").select("kind"))).getOrElse(McpTransportKind),
              "options" -> Json.obj("url" -> url, "headers" -> headers, "timeout" -> timeout),
            ),
          ))
        case _ =>
          val provider = text("search_provider", "tavily")
          if (!searchProviders.contains(provider)) throw badRequest(s"'search_provider' must be one of ${searchProviders.mkString(", ")}")
          val base = existing.filter(_.select("provider").asOptString.contains(provider)).getOrElse(SearchEngines.template(Map("kind" -> provider)))
          val prev = objOf(base.select("config").select("connection"))
          val baseUrl = text("base_url")
          val token = text("token")
          (base, Json.obj(
            "name" -> name,
            "description" -> description,
            "provider" -> provider,
            "config" -> (objOf(base.select("config")) ++ Json.obj("connection" -> (prev ++
              (if (baseUrl.nonEmpty) Json.obj("base_url" -> baseUrl) else Json.obj()) ++
              (if (token.nonEmpty) Json.obj("token" -> token) else Json.obj())))),
          ))
      }
      val prev = existing.getOrElse(Json.obj())
      val entity = base ++ patch ++ Json.obj(
        "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
        "id" -> prev.select("id").asOptString.getOrElse(s"${kind.kind}_ais_${randomId(20)}"),
        "tags" -> prev.select("tags").asOpt[JsArray].getOrElse(Json.arr()).as[JsArray],
        "metadata" -> (objOf(prev.select("metadata")) ++ workspaceMetadata(ws.id, kind.kind)),
      )
      for {
        saved <- if (existing.isDefined) kind.entities.update(entity) else kind.entities.create(entity)
        _ <- attachTool(providers, kind, kind.entities.idOf(saved), selected)
        updated <- Providers.list(ws.id)
      } yield toolFormOf(kind, saved, updated)
    }

  private def deleteTool(ws: Workspace, kind: ToolKind, id: String)(using call: AiStudioApiRequest): Future[Unit] =
    for {
      _ <- workspaceTool(ws, kind, id)
      providers <- Providers.list(ws.id)
      _ <- attachTool(providers, kind, id, Seq.empty)
      _ <- kind.entities.delete(id)
    } yield ()

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // mcp server (see lib/mcpserver.js and pages/McpServer.jsx)
  /////////////////////////////////////////////////////////////////////////////////////////////////

  // The MCP server of a workspace is one virtual server entity, referenced by the unified plugin of the
  // workspace route, which serves it on `<base url>/mcp`: same endpoint and same api keys as the models.

  private val McpPath = "/mcp"
  private val MetaMcpServer = "mcp-server"

  private def mcpServerIdOf(wsId: String): String = s"mcp-virtual-server_ais_$wsId"

  private def mcpServerRefOf(route: JsObject): Option[String] =
    nonEmptyString(compatConfigOf(route).select("mcp_server_ref"))

  private def mcpServer(ws: Workspace)(using call: AiStudioApiRequest): Future[Option[JsObject]] = mcpServerRefOf(ws.route) match {
    case None      => None.vfuture
    case Some(ref) => McpVirtualServers.get(ref)
  }

  private def mcpServerJson(ws: Workspace, server: Option[JsObject]): JsObject = {
    val config = server.map(s => objOf(s.select("config"))).getOrElse(Json.obj())
    Json.obj(
      "served" -> server.isDefined,
      "url" -> s"${baseUrlOf(ws.route, AiStudioConfig.current(env))}$McpPath",
      "id" -> optString(server.map(McpVirtualServers.idOf)),
      "name" -> server.flatMap(s => s.select("name").asOptString).getOrElse(""),
      "description" -> server.flatMap(s => s.select("description").asOptString).getOrElse(""),
      "enabled" -> !server.exists(_.select("enabled").asOpt[Boolean].contains(false)),
      "functions" -> stringsOf(config.select("refs")),
      "connectors" -> stringsOf(config.select("mcp_refs")),
      // the tools are exposed behind a few meta tools (list, search, schema, execute) instead of one by one, and
      // their search can be semantic
      "expose_as_meta" -> config.select("expose_as_meta").asOpt[Boolean].getOrElse(false),
      "meta_semantic_search" -> config.select("meta_semantic_search").asOpt[Boolean].getOrElse(false),
    )
  }

  private def saveMcpServer(ws: Workspace, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    for {
      existing <- mcpServer(ws)
      functions <- Functions.list(ws.id)
      connectors <- McpConnectors.list(ws.id)
      current = mcpServerJson(ws, existing)
      base = existing.getOrElse(McpVirtualServers.template())
      name = (if (has(form, "name")) string(form, "name") else current.select("name").asOptString).getOrElse("")
      _ = if (name.trim.isEmpty) throw badRequest("'name' is required")
      selectedFunctions = strings(form, "functions").getOrElse(stringsOf(current.select("functions")))
      selectedConnectors = strings(form, "connectors").getOrElse(stringsOf(current.select("connectors")))
      _ = selectedFunctions.filterNot(functions.map(Functions.idOf).contains).headOption
        .foreach(f => throw badRequest(s"the tool function '$f' does not belong to this workspace"))
      _ = selectedConnectors.filterNot(connectors.map(McpConnectors.idOf).contains).headOption
        .foreach(c => throw badRequest(s"the mcp connector '$c' does not belong to this workspace"))
      entity = base ++ Json.obj(
        "_loc" -> existing.flatMap(_.select("_loc").asOpt[JsObject]).getOrElse(ws.location).as[JsValue],
        "id" -> existing.map(McpVirtualServers.idOf).getOrElse(mcpServerIdOf(ws.id)),
        "name" -> name,
        "description" -> (if (has(form, "description")) string(form, "description").getOrElse("") else current.select("description").asOptString.getOrElse("")),
        "enabled" -> boolean(form, "enabled").getOrElse(current.select("enabled").asOpt[Boolean].getOrElse(true)),
        "tags" -> existing.flatMap(_.select("tags").asOpt[JsArray]).getOrElse(Json.arr()).as[JsValue],
        "metadata" -> (existing.map(e => objOf(e.select("metadata"))).getOrElse(Json.obj()) ++ workspaceMetadata(ws.id, MetaMcpServer)),
        // only the fields the studio owns are rewritten: anything else set on the entity from the otoroshi
        // console (oauth, scopes, zero-trust, overlays, registry publication…) is left as it is
        "config" -> (objOf(base.select("config")) ++ Json.obj(
          "name" -> name,
          "refs" -> selectedFunctions,
          "mcp_refs" -> selectedConnectors,
          "expose_as_meta" -> boolean(form, "expose_as_meta").getOrElse(current.select("expose_as_meta").as[Boolean]),
          "meta_semantic_search" -> boolean(form, "meta_semantic_search").getOrElse(current.select("meta_semantic_search").as[Boolean]),
          // what the activity of the workspace reads
          "emit_audit_events" -> true,
        )),
      )
      saved <- if (existing.isDefined) McpVirtualServers.update(entity) else McpVirtualServers.create(entity)
      _ <- updateWorkspaceRoute(ws.id)(route => setOpenAiConfig(route, Json.obj("mcp_server_ref" -> McpVirtualServers.idOf(saved))))
      route <- workspace(ws.id)
    } yield mcpServerJson(route, Some(saved))
  }

  private def deleteMcpServer(ws: Workspace)(using call: AiStudioApiRequest): Future[Unit] =
    for {
      existing <- mcpServer(ws)
      _ <- updateWorkspaceRoute(ws.id)(route => setOpenAiConfig(route, Json.obj("mcp_server_ref" -> JsNull)))
      _ <- existing.map(s => McpVirtualServers.delete(McpVirtualServers.idOf(s))).getOrElse(().vfuture)
    } yield ()

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // analytics (see lib/analytics.js)
  /////////////////////////////////////////////////////////////////////////////////////////////////

  // the llm queries of the extension, always narrowed to the route and the tenant of the workspace
  private def runAnalyticsQuery(ws: Workspace, form: JsObject): Future[Result] = {
    val queryId = string(form, "query").getOrElse(throw badRequest("'query' is required"))
    if (!queryId.startsWith("cloudapim_llm_") && !queryId.startsWith("cloudapim_mcp_")) throw badRequest("only the llm and mcp queries of the extension (cloudapim_llm_*, cloudapim_mcp_*) can be run on a workspace")
    if (!(env.clusterConfig.mode.isOff || env.clusterConfig.mode.isLeader)) throw notFound("leader-only endpoint")
    val filters = Filters.fromJson(obj(form, "filters").getOrElse(Json.obj()) ++ Json.obj("route_id" -> routeIdOf(ws.id))).copy(tenant = Some(ws.tenant))
    AnalyticsRuntime.executor match {
      case None => Results.InternalServerError(Json.obj("error" -> "internal_error", "error_description" -> "analytics runtime not initialized")).vfuture
      case Some(executor) =>
        executor.run(queryId, filters, obj(form, "params").getOrElse(Json.obj()), string(form, "bucket"), boolean(form, "compare").getOrElse(false), boolean(form, "nocache").getOrElse(false)).map {
          case Left(err) if err.contains("no active") => Results.PreconditionFailed(Json.obj("error" -> "precondition_failed", "error_description" -> err))
          case Left(err) if err.startsWith("unknown") => Results.NotFound(Json.obj("error" -> "not_found", "error_description" -> err))
          case Left(err) => Results.BadRequest(Json.obj("error" -> "bad_request", "error_description" -> err))
          case Right(res) => Results.Ok(res)
        }
    }
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // routes
  /////////////////////////////////////////////////////////////////////////////////////////////////

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // information and calls on behalf of a user
  /////////////////////////////////////////////////////////////////////////////////////////////////

  // What this api offers beyond the routes of its first version: a client built against it (AI Studio Enterprise)
  // checks the ones it needs before starting
  private val features = Seq(
    "caller-rights",
    "budget-consumers",
    "budget-extensions",
    "proxy-on-behalf-of",
    "providers-draft-models",
    "provider-options",
    "model-entities",
    "tools-listing",
    "mcp-server-meta",
    "workspace-permissions",
    "secret-sentinel",
    "free-offers",
  )

  // the Threat Studio of the WAF extension, when it is installed and enabled: the studio offers to cover the route
  // of a workspace with it, by a workspace of the Threat Studio claiming that route (nothing is put on the route)
  private def threatStudioAvailable: Boolean =
    env.adminExtensions.enabledExtensions().select("cloud-apim.extensions.Waf").asOpt[Boolean].contains(true)

  val UserEmailHeader = "AI-Studio-User-Email"
  val UserNameHeader = "AI-Studio-User-Name"

  // A call of the chat of a workspace for the user the headers name, served like the one of the backoffice studio
  // (see AiStudio.callWorkspace): the usage, the budgets scoped to users and the audit events are the ones of that
  // user. Naming someone else is attributing calls to them, which only who can write the workspace can already do
  // (an api key given to anyone), so only they can.
  private def onBehalfOf(body: Option[Source[ByteString, ?]])(using call: AiStudioApiRequest): Future[Result] = {
    val email = call.req.headers.get(UserEmailHeader).map(_.trim).filter(_.nonEmpty).getOrElse(throw badRequest(s"the '$UserEmailHeader' header is required"))
    if (!OwnerPattern.matches(email)) throw badRequest(s"the '$UserEmailHeader' header must be an email")
    val name = call.req.headers.get(UserNameHeader)
      .map(n => Try(URLDecoder.decode(n, StandardCharsets.UTF_8)).getOrElse(n).trim)
      .filter(_.nonEmpty)
      .getOrElse(email)
    withWorkspace { ws =>
      if (!call.canUserWriteJson(ws.route)) throw forbidden("calling a workspace on behalf of a user needs the right to write it")
      env.datastores.routeDataStore.findById(routeIdOf(ws.id)).flatMap {
        case None        => Future.failed(notFound("workspace not found"))
        case Some(route) => ext.studio.callWorkspace(route, ws.id, call.req, ext.studio.studioUser(email, name), body)
      }
    }
  }

  private def proxyRoute(method: String): AdminExtensionAdminApiRoute =
    AdminExtensionAdminApiRoute(
      method = method,
      path = s"$apiPath/workspaces/:id/proxy/*",
      // the body is relayed as it comes (uploads of audio files, images…), never parsed
      wantsBody = method == "POST",
      handle = (ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]]) => {
        given AiStudioApiRequest = AiStudioApiRequest(ctx, req, apikey, JsNull)
        ().vfuture.flatMap(_ => onBehalfOf(body)).recover {
          case e: AiStudioApiError => e.result
          case e: Throwable =>
            logger.error(s"error while calling a workspace on behalf of a user $method ${req.path}", e)
            Results.InternalServerError(Json.obj("error" -> "internal_error", "error_description" -> e.getMessage))
        }
      }
    )

  private def withWorkspace(f: Workspace => Future[Result])(using r: AiStudioApiRequest): Future[Result] = workspace(r.param("id")).flatMap(f)

  val routes: Seq[AdminExtensionAdminApiRoute] = Seq(

    route("GET", "/_info") {
      ok(Json.obj(
        "version" -> version,
        "features" -> features,
        // the exposure of the workspaces, set in the danger zone
        "config" -> AiStudioConfig.current(env).frontendJson(env),
        // what the gateway offers around the studio
        "integrations" -> Json.obj("threat_studio" -> threatStudioAvailable),
      )).vfuture
    },

    route("GET", "/catalog") {
      AiStudioCatalog.enrichedJson.map(providers => ok(Json.obj("providers" -> providers)))
    },

    // free offers, for who has no workspace yet

    route("GET", "/free-offers") {
      ok(freeOffers.json).vfuture
    },
    route("POST", "/free-offers/_start", wantsBody = true) {
      startFree(call.form).map(ok)
    },

    // workspaces

    route("GET", "/workspaces") {
      val config = AiStudioConfig.current(env)
      workspaceRoutes().map(routes => ok(JsArray(routes.map(r => workspaceJson(r, config)).sortBy(_.select("name").asString.toLowerCase))))
    },
    route("POST", "/workspaces", wantsBody = true) {
      createWorkspace(call.form).map(ws => Results.Created(ws))
    },
    route("GET", "/organizations") {
      organizations().map(all => ok(JsArray(all)))
    },
    route("GET", "/workspaces/:id") {
      withWorkspace(ws => ok(workspaceJson(ws.route, AiStudioConfig.current(env))).vfuture)
    },
    route("PUT", "/workspaces/:id", wantsBody = true) {
      updateWorkspace(call.param("id"), call.form).map(ok)
    },
    route("PATCH", "/workspaces/:id", wantsBody = true) {
      updateWorkspace(call.param("id"), call.form).map(ok)
    },
    route("DELETE", "/workspaces/:id") {
      deleteWorkspace(call.param("id")).map(_ => Results.NoContent)
    },
    route("GET", "/workspaces/:id/models") {
      withWorkspace(ws => ext.studio.workspaceModels(ws.compat, call.flag("force")).map(ok))
    },

    // providers

    route("GET", "/workspaces/:id/providers") {
      withWorkspace(ws => realConnections(ws.id).map(list => ok(JsArray(list.map(connectionJson)))))
    },
    route("POST", "/workspaces/:id/providers", wantsBody = true) {
      withWorkspace(ws => createConnection(ws, call.form).map(c => Results.Created(c)))
    },
    // The models of a provider being edited, before it is saved: from a fresh connection of `kind`, or from the
    // saved connection `connection_id` (its token and settings are used unless the body gives others). Every model
    // is listed, the ones with no known price included: the form tells which ones a strict provider refuses. The body
    // chooses the server that is called, so it takes the rights to save it.
    route("POST", "/workspaces/:id/providers/_models", wantsBody = true) {
      withWorkspace { ws =>
        if (!Providers.canWrite(Json.obj("_loc" -> ws.location))) throw forbidden("you cannot write the providers of this workspace")
        val raw = call.form
        val base: Future[Connection] = string(raw, "connection_id") match {
          case Some(connId) =>
            connection(ws.id, connId).map { current =>
              if (string(raw, "kind").exists(_ != current.kind)) throw badRequest("the kind of a provider cannot be changed")
              current
            }
          case None =>
            val kind = string(raw, "kind").getOrElse(throw badRequest("'kind' or 'connection_id' is required"))
            val entry = catalogEntry(kind).getOrElse(throw badRequest(s"unknown provider kind '$kind', see the catalog"))
            newConnection(entry, Seq.empty).vfuture
        }
        base.flatMap { current =>
          val form = if (current.entities.isEmpty) raw else unmasked(raw, connectionJson(current))
          val conn = current.copy(
            baseUrl = if (has(form, "base_url")) string(form, "base_url").getOrElse("") else current.baseUrl,
            token = if (has(form, "token")) string(form, "token").getOrElse("") else current.token,
            fields = current.fields ++ obj(form, "fields").map(_.value.toMap).getOrElse(Map.empty),
            requireKnownCosts = false,
          )
          if (!conn.entities.get("text").forall(Providers.canWrite)) throw forbidden("you cannot write this provider")
          val moved = conn.baseUrl != current.baseUrl || conn.fields != current.fields
          // the saved token is the one of the saved address
          if (moved && current.token.nonEmpty && string(raw, "token").forall(t => t.isEmpty || t == SecretSentinel)) throw badRequest("'token' is required when the address of the provider changes")
          fetchProviderModels(ws, conn, call.flag("force"), call.flag("enriched"))
        }
      }
    },
    route("GET", "/workspaces/:id/providers/:cid") {
      withWorkspace(ws => connection(ws.id, call.param("cid")).map(c => ok(connectionJson(c))))
    },
    route("PUT", "/workspaces/:id/providers/:cid", wantsBody = true) {
      withWorkspace(ws => updateConnection(ws, call.param("cid"), call.form).map(ok))
    },
    route("DELETE", "/workspaces/:id/providers/:cid") {
      withWorkspace(ws => deleteConnection(ws, call.param("cid")).map(_ => Results.NoContent))
    },
    // a provider whose quota is used up is asked again by the next call
    route("DELETE", "/workspaces/:id/providers/:cid/quota") {
      withWorkspace(ws => connection(ws.id, call.param("cid")).flatMap { conn =>
        if (!conn.entities.get("text").forall(Providers.canWrite)) throw forbidden("you cannot write this provider")
        textProvider(conn).map(p => QuotaMemory.forgetProvider(p)).getOrElse(0.vfuture).map(_ => Results.NoContent)
      })
    },
    route("GET", "/workspaces/:id/model-entities") {
      withWorkspace { ws =>
        allModelEntities(ws.id).map { entities =>
          val sorted = entities.sortBy { case (m, e) => (modalities.indexOf(m), e.select("name").asOptString.getOrElse("").toLowerCase) }
          ok(JsArray(sorted.map { case (m, e) => modelEntityJson(m, e) }))
        }
      }
    },
    route("GET", "/workspaces/:id/providers/:cid/models") {
      withWorkspace(ws => connection(ws.id, call.param("cid")).flatMap(c => fetchProviderModels(ws, c, call.flag("force"), call.flag("enriched"))))
    },

    // free offers of a workspace: the accounts are given with `accept`, the acceptance of their conditions

    route("GET", "/workspaces/:id/free-offers") {
      withWorkspace(ws => freeOffersJson(ws).map(ok))
    },
    route("POST", "/workspaces/:id/free-offers", wantsBody = true) {
      withWorkspace { ws =>
        checkAccepted(call.form)
        val accounts = call.form.select("accounts").asOpt[Seq[JsObject]].filter(_.nonEmpty).getOrElse(throw badRequest("'accounts' must be a list of { offer, token, fields }"))
        connectFree(ws, accounts.map(freeAccountFrom)).map(results => ok(Json.obj("results" -> results)))
      }
    },
    // a sign in at the provider instead of a key to copy: where to go, then the code it gave
    route("POST", "/workspaces/:id/free-offers/:offer/_authorize", wantsBody = true) {
      withWorkspace { ws =>
        if (!Routes.canWrite(ws.route)) throw forbidden("you cannot write this workspace")
        val offer = signInOffer(call.param("offer"))
        OpenRouterSignIn.authorize(string(call.form, "callback_url").map(_.trim).filter(_.nonEmpty), "AI Studio") match {
          case Left(error)  => throw badRequest(error)
          case Right(json)  => ok(json ++ Json.obj("offer" -> offer.id)).vfuture
        }
      }
    },
    route("POST", "/workspaces/:id/free-offers/:offer/_exchange", wantsBody = true) {
      withWorkspace { ws =>
        checkAccepted(call.form)
        if (!Routes.canWrite(ws.route)) throw forbidden("you cannot write this workspace")
        val offer = signInOffer(call.param("offer"))
        val code = string(call.form, "code").map(_.trim).filter(_.nonEmpty).getOrElse(throw badRequest("'code' is required"))
        val verifier = string(call.form, "code_verifier").filter(_.nonEmpty).getOrElse(throw badRequest("'code_verifier' is required"))
        val baseUrl = freeEntry(offer).select("base_url").asOptString.getOrElse("")
        OpenRouterSignIn.exchange(baseUrl, code, verifier).flatMap {
          case Left(error)  => throw AiStudioApiError(502, "bad_gateway", error)
          case Right(token) => connectFree(ws, Seq(FreeAccount(offer, token, Map.empty))).map(results => ok(Json.obj("results" -> results)))
        }
      }
    },

    // api keys

    route("GET", "/workspaces/:id/apikeys") {
      withWorkspace { ws =>
        val config = AiStudioConfig.current(env)
        for {
          keys <- Apikeys.list(ws.id)
          budgets <- Budgets.list(ws.id)
        } yield ok(JsArray(keys.sortBy(_.select("clientName").asOptString.getOrElse("")).map(k => apikeyJson(k, budgets, config))))
      }
    },
    route("POST", "/workspaces/:id/apikeys", wantsBody = true) {
      withWorkspace(ws => saveApikey(ws, call.form, None).map(k => Results.Created(k)))
    },
    route("GET", "/workspaces/:id/apikeys/:kid") {
      withWorkspace { ws =>
        for {
          key <- workspaceApikey(ws, call.param("kid"))
          budgets <- Budgets.list(ws.id)
        } yield ok(apikeyJson(key, budgets, AiStudioConfig.current(env)))
      }
    },
    route("PUT", "/workspaces/:id/apikeys/:kid", wantsBody = true) {
      withWorkspace(ws => workspaceApikey(ws, call.param("kid")).flatMap(key => saveApikey(ws, call.form, Some(key))).map(ok))
    },
    route("POST", "/workspaces/:id/apikeys/:kid/_reset-secret") {
      withWorkspace(ws => resetApikeySecret(ws, call.param("kid")).map(ok))
    },
    route("DELETE", "/workspaces/:id/apikeys/:kid") {
      withWorkspace { ws =>
        for {
          key <- workspaceApikey(ws, call.param("kid"))
          budgets <- Budgets.list(ws.id)
          _ <- keyBudgetOf(budgets, Apikeys.idOf(key)).map(b => Budgets.delete(Budgets.idOf(b))).getOrElse(().vfuture)
          _ <- Apikeys.delete(Apikeys.idOf(key))
        } yield Results.NoContent
      }
    },

    // budgets

    route("GET", "/workspaces/:id/budgets") {
      withWorkspace { ws =>
        Budgets.list(ws.id).flatMap { budgets =>
          Future.sequence(budgets.sortBy(_.select("name").asOptString.getOrElse("")).map(budgetListed))
        }.map(list => ok(JsArray(list)))
      }
    },
    route("POST", "/workspaces/:id/budgets", wantsBody = true) {
      withWorkspace { ws =>
        Apikeys.list(ws.id).flatMap { keys =>
          saveBudget(ws, budgetFromForm(call.form, None, keys.map(Apikeys.idOf)), None)
        }.map(b => Results.Created(budgetJson(b, None)))
      }
    },
    route("GET", "/workspaces/:id/budgets/:bid") {
      withWorkspace(ws => workspaceBudget(ws, call.param("bid")).flatMap(b => consumptionOf(Budgets.idOf(b), consumerOf).map(c => ok(budgetJson(b, c)))))
    },
    route("PUT", "/workspaces/:id/budgets/:bid", wantsBody = true) {
      withWorkspace { ws =>
        for {
          existing <- workspaceBudget(ws, call.param("bid"))
          keys <- Apikeys.list(ws.id)
          saved <- saveBudget(ws, budgetFromForm(call.form, Some(existing), keys.map(Apikeys.idOf)), Some(existing))
        } yield ok(budgetJson(saved, None))
      }
    },
    route("DELETE", "/workspaces/:id/budgets/:bid") {
      withWorkspace(ws => workspaceBudget(ws, call.param("bid")).flatMap(b => Budgets.delete(Budgets.idOf(b))).map(_ => Results.NoContent))
    },
    route("GET", "/workspaces/:id/budgets/:bid/consumption") {
      withWorkspace { ws =>
        workspaceBudget(ws, call.param("bid")).flatMap { b =>
          if (partitionOf(b).isDefined && consumerOf.isEmpty) {
            Results.BadRequest(Json.obj("error" -> "consumer_required", "error_description" -> "this budget counts its consumers apart: name one with the 'consumer' query param")).vfuture
          } else consumptionOf(Budgets.idOf(b), consumerOf).map {
            case None => Results.NotFound(Json.obj("error" -> "not_found", "error_description" -> "no consumption for this budget yet"))
            case Some(c) => ok(c)
          }
        }
      }
    },
    // the consumers a budget counting its consumers apart counted in the current cycle, the ones that consumed most first
    route("GET", "/workspaces/:id/budgets/:bid/consumers") {
      withWorkspace { ws =>
        workspaceBudget(ws, call.param("bid")).flatMap { b =>
          ext.datastores.budgetsDataStore.findById(Budgets.idOf(b)).flatMap {
            case Some(budget) if budget.partitioned =>
              val limit = call.req.getQueryString("limit").flatMap(_.toIntOption).getOrElse(50).max(1).min(1000)
              val offset = call.req.getQueryString("offset").flatMap(_.toIntOption).getOrElse(0).max(0)
              val q = call.req.getQueryString("q").map(_.trim.toLowerCase).filter(_.nonEmpty)
              budget.partitionConsumptions().map { all =>
                val matching = all.filter(c => q.forall(f => c.partition.exists(_.contains(f))))
                ok(Json.obj(
                  "total" -> matching.size,
                  "items" -> JsArray(matching.slice(offset, offset + limit).map(c => Json.obj("consumer" -> c.partition, "consumption" -> c.jsonWithRemaining(budget)))),
                ))
              }
            case _ => Results.BadRequest(Json.obj("error" -> "not_by_consumer", "error_description" -> "this budget does not count its consumers apart")).vfuture
          }
        }
      }
    },
    route("POST", "/workspaces/:id/budgets/:bid/consumption/_reset") {
      withWorkspace { ws =>
        workspaceBudget(ws, call.param("bid")).flatMap { b =>
          if (!Budgets.canWrite(b)) throw forbidden("you cannot reset this budget")
          ext.datastores.budgetsDataStore.findById(Budgets.idOf(b)).flatMap {
            case None => Results.NotFound(Json.obj("error" -> "not_found", "error_description" -> "budget not found")).vfuture
            case Some(budget) if consumerOf.isDefined && !budget.partitioned =>
              Results.BadRequest(Json.obj("error" -> "consumer_not_allowed", "error_description" -> "this budget does not count its consumers apart")).vfuture
            case Some(budget) if consumerOf.isDefined => budget.resetPartition(consumerOf.get).map(_ => ok(Json.obj("done" -> true)))
            case Some(budget) if call.flag("all") => budget.resetAll().map(_ => ok(Json.obj("done" -> true)))
            case Some(budget) => budget.resetCurrentCycle().map(_ => ok(Json.obj("done" -> true)))
          }
        }
      }
    },
    // takes one of the extensions a budget allows, for a consumer when it counts its consumers apart: AI Studio
    // Enterprise and the console relay here the one a person takes for themselves, the consumer forced on them
    route("POST", "/workspaces/:id/budgets/:bid/consumption/_extend") {
      withWorkspace { ws =>
        workspaceBudget(ws, call.param("bid")).flatMap { b =>
          if (!Budgets.canWrite(b)) throw forbidden("you cannot extend this budget")
          ext.datastores.budgetsDataStore.findById(Budgets.idOf(b)).flatMap {
            case None => Results.NotFound(Json.obj("error" -> "not_found", "error_description" -> "budget not found")).vfuture
            case Some(budget) => budget.extend(consumerOf).map {
              case Left((status, error)) => studioError(status, error)
              case Right(consumption) =>
                AiBudget.auditExtension("AiBudgetExtended", budget, consumption.partition, Some(consumption), extensionActor)
                ok(consumption.jsonWithRemaining(budget))
            }
          }
        }
      }
    },
    route("DELETE", "/workspaces/:id/budgets/:bid/consumption/_extend") {
      withWorkspace { ws =>
        workspaceBudget(ws, call.param("bid")).flatMap { b =>
          if (!Budgets.canWrite(b)) throw forbidden("you cannot change the extensions of this budget")
          ext.datastores.budgetsDataStore.findById(Budgets.idOf(b)).flatMap {
            case None => Results.NotFound(Json.obj("error" -> "not_found", "error_description" -> "budget not found")).vfuture
            case Some(budget) if budget.partitioned && consumerOf.isEmpty =>
              Results.BadRequest(Json.obj("error" -> "consumer_required", "error_description" -> "this budget counts its consumers apart: name one with the 'consumer' query param")).vfuture
            case Some(budget) if !budget.partitioned && consumerOf.isDefined =>
              Results.BadRequest(Json.obj("error" -> "consumer_not_allowed", "error_description" -> "this budget does not count its consumers apart")).vfuture
            case Some(budget) => budget.cancelExtensions(consumerOf).flatMap(_ => budget.getConsumptions(consumerOf)).map { consumption =>
              AiBudget.auditExtension("AiBudgetExtensionCancelled", budget, consumerOf, Some(consumption), extensionActor)
              ok(Json.obj("done" -> true))
            }
          }
        }
      }
    },

    // guardrails and model access

    route("GET", "/workspaces/:id/guardrails") {
      withWorkspace(ws => Providers.list(ws.id).map(p => ok(guardrailsJson(p))))
    },
    route("PUT", "/workspaces/:id/guardrails", wantsBody = true) {
      withWorkspace(ws => saveGuardrails(ws, call.form).map(ok))
    },
    route("GET", "/workspaces/:id/model-access") {
      withWorkspace(ws => allModelEntities(ws.id).map(e => ok(modelAccessJson(e))))
    },
    route("PUT", "/workspaces/:id/model-access", wantsBody = true) {
      withWorkspace(ws => saveModelAccess(ws, call.form).map(ok))
    },

    // routing

    route("GET", "/workspaces/:id/routing") {
      withWorkspace(ws => Providers.list(ws.id).map(p => ok(routingJson(ws, p))))
    },
    route("PUT", "/workspaces/:id/routing", wantsBody = true) {
      withWorkspace(ws => saveRouting(ws, call.form).map(ok))
    },
    route("GET", "/workspaces/:id/load-balancers") {
      withWorkspace(ws => Providers.list(ws.id).map(p => ok(JsArray(p.filter(_.select("provider").asOptString.contains("loadbalancer")).map(balancerJson)))))
    },
    route("POST", "/workspaces/:id/load-balancers", wantsBody = true) {
      withWorkspace(ws => saveBalancer(ws, call.form, None).map(b => Results.Created(b)))
    },
    route("GET", "/workspaces/:id/load-balancers/:lid") {
      withWorkspace(ws => virtualProvider(ws, call.param("lid"), "loadbalancer").map(b => ok(balancerJson(b))))
    },
    route("PUT", "/workspaces/:id/load-balancers/:lid", wantsBody = true) {
      withWorkspace(ws => virtualProvider(ws, call.param("lid"), "loadbalancer").flatMap(b => saveBalancer(ws, call.form, Some(b))).map(ok))
    },
    route("DELETE", "/workspaces/:id/load-balancers/:lid") {
      withWorkspace(ws => deleteVirtual(ws, call.param("lid"), "loadbalancer").map(_ => Results.NoContent))
    },
    route("GET", "/workspaces/:id/routers") {
      withWorkspace(ws => Providers.list(ws.id).map(p => ok(JsArray(p.filter(_.select("provider").asOptString.contains("otoroshi")).map(routerJson)))))
    },
    route("POST", "/workspaces/:id/routers", wantsBody = true) {
      withWorkspace(ws => saveRouter(ws, call.form, None).map(r => Results.Created(r)))
    },
    route("GET", "/workspaces/:id/routers/:rid") {
      withWorkspace(ws => virtualProvider(ws, call.param("rid"), "otoroshi").map(r => ok(routerJson(r))))
    },
    route("PUT", "/workspaces/:id/routers/:rid", wantsBody = true) {
      withWorkspace(ws => virtualProvider(ws, call.param("rid"), "otoroshi").flatMap(r => saveRouter(ws, call.form, Some(r))).map(ok))
    },
    route("DELETE", "/workspaces/:id/routers/:rid") {
      withWorkspace(ws => deleteVirtual(ws, call.param("rid"), "otoroshi").map(_ => Results.NoContent))
    },

    // presets

    route("GET", "/workspaces/:id/presets") {
      withWorkspace { ws =>
        for {
          presets <- Contexts.list(ws.id)
          providers <- Providers.list(ws.id)
        } yield ok(JsArray(presets.sortBy(_.select("name").asOptString.getOrElse("")).map(p => presetJson(p, providers))))
      }
    },
    route("POST", "/workspaces/:id/presets", wantsBody = true) {
      withWorkspace(ws => savePreset(ws, call.form, None).map(p => Results.Created(p)))
    },
    route("GET", "/workspaces/:id/presets/:pid") {
      withWorkspace { ws =>
        for {
          preset <- workspacePreset(ws, call.param("pid"))
          providers <- Providers.list(ws.id)
        } yield ok(presetJson(preset, providers))
      }
    },
    route("PUT", "/workspaces/:id/presets/:pid", wantsBody = true) {
      withWorkspace(ws => workspacePreset(ws, call.param("pid")).flatMap(p => savePreset(ws, call.form, Some(p))).map(ok))
    },
    route("DELETE", "/workspaces/:id/presets/:pid") {
      withWorkspace(ws => deletePreset(ws, call.param("pid")).map(_ => Results.NoContent))
    },

    // tools

    // every tool of the workspace, whatever its kind
    route("GET", "/workspaces/:id/tools") {
      withWorkspace { ws =>
        for {
          tools <- Future.sequence(toolKinds.map(k => k.entities.list(ws.id).map(_.map(t => (k, t))))).map(_.flatten)
          providers <- Providers.list(ws.id)
        } yield ok(JsArray(tools.sortBy(_._2.select("name").asOptString.getOrElse("").toLowerCase).map { case (k, t) => toolFormOf(k, t, providers) ++ Json.obj("kind" -> k.id) }))
      }
    },
    route("GET", "/workspaces/:id/tools/:kind") {
      withWorkspace { ws =>
        val kind = toolKind(call.param("kind"))
        for {
          tools <- kind.entities.list(ws.id)
          providers <- Providers.list(ws.id)
        } yield ok(JsArray(tools.sortBy(_.select("name").asOptString.getOrElse("")).map(t => toolFormOf(kind, t, providers))))
      }
    },
    route("POST", "/workspaces/:id/tools/:kind", wantsBody = true) {
      withWorkspace(ws => saveTool(ws, toolKind(call.param("kind")), call.form, None).map(t => Results.Created(t)))
    },
    route("GET", "/workspaces/:id/tools/:kind/:tid") {
      withWorkspace { ws =>
        val kind = toolKind(call.param("kind"))
        for {
          tool <- workspaceTool(ws, kind, call.param("tid"))
          providers <- Providers.list(ws.id)
        } yield ok(toolFormOf(kind, tool, providers))
      }
    },
    route("PUT", "/workspaces/:id/tools/:kind/:tid", wantsBody = true) {
      withWorkspace { ws =>
        val kind = toolKind(call.param("kind"))
        workspaceTool(ws, kind, call.param("tid")).flatMap(t => saveTool(ws, kind, call.form, Some(t))).map(ok)
      }
    },
    route("DELETE", "/workspaces/:id/tools/:kind/:tid") {
      withWorkspace(ws => deleteTool(ws, toolKind(call.param("kind")), call.param("tid")).map(_ => Results.NoContent))
    },

    // mcp server

    route("GET", "/workspaces/:id/mcp-server") {
      withWorkspace(ws => mcpServer(ws).map(server => ok(mcpServerJson(ws, server))))
    },
    route("PUT", "/workspaces/:id/mcp-server", wantsBody = true) {
      withWorkspace(ws => saveMcpServer(ws, call.form).map(ok))
    },
    route("DELETE", "/workspaces/:id/mcp-server") {
      withWorkspace(ws => deleteMcpServer(ws).map(_ => Results.NoContent))
    },

    // analytics

    route("POST", "/workspaces/:id/analytics/_query", wantsBody = true) {
      withWorkspace(ws => runAnalyticsQuery(ws, call.form))
    },

    // chat on behalf of a user

    proxyRoute("GET"),
    proxyRoute("POST"),
  )
}
