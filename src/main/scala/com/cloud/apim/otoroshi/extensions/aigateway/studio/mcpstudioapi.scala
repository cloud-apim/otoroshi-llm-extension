package com.cloud.apim.otoroshi.extensions.aigateway.studio

import otoroshi.env.Env
import otoroshi.models.TenantId
import otoroshi.next.extensions.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.Logger
import play.api.libs.json.*

import scala.concurrent.Future

/**
 * The core of the admin api of MCP Studio, served under `/api/extensions/cloud-apim/extensions/ai-extension/mcp-studio`:
 * its workspaces, and what every part of the api shares (the metadata of the entities of a workspace, the rights
 * of the caller on it). The parts (servers, sources, functions, apps, keys, identity, observability, chat) are the
 * traits mixed in `McpStudioApi`, each with its routes.
 *
 * A workspace is an `mcp-studio-workspaces` entity and an Otoroshi team. Every entity it creates carries
 * `metadata.mcp_studio_workspace = <id>` and the location of the workspace: the rights of a caller on them are the
 * rights the generic admin api gives, checked by the entities access of StudioApiBase.
 */
abstract class McpStudioApiCore(env: Env, ext: AiExtension) extends StudioApiBase(env, ext) {

  import AiStudioApiError.*
  import StudioForm.*

  override protected val logger: Logger = Logger("otoroshi-extension-mcp-studio-api")

  val apiPath = "/api/extensions/cloud-apim/extensions/ai-extension/mcp-studio"

  override protected def auditLabel: String = "MCP Studio api"
  override protected def metaWorkspaceKey: String = MetaWorkspace

  protected val MetaFlag = "mcp_studio"
  protected val MetaWorkspace = "mcp_studio_workspace"
  protected val MetaKind = "mcp_studio_kind"
  protected val MetaServer = "mcp_studio_server"

  protected val Workspaces = new Entities(AiGroup, "mcp-studio-workspaces")
  protected val McpApps = new Entities(AiGroup, "mcp-apps")
  // the prompts of a workspace: a text (a prompt) or messages (a prompt template), served by its servers
  protected val Prompts = new Entities(AiGroup, "prompts")
  protected val PromptTemplates = new Entities(AiGroup, "prompt-templates")
  // the service group of the routes of a workspace: what the gateway dashboards count the servers together by
  protected val ServiceGroups = new Entities("organize.otoroshi.io", "service-groups")
  protected def groupIdOf(wsId: String): String = s"group_mcp_studio_$wsId"

  protected def teamIdOf(wsId: String): String = s"team_mcp_studio_$wsId"

  protected def workspaceMetadata(wsId: String, kind: String, extra: (String, String)*): JsObject =
    Json.obj(MetaFlag -> "true", MetaWorkspace -> wsId, MetaKind -> kind) ++ JsObject(extra.map { case (k, v) => k -> JsString(v) })

  // the id of a new entity of a workspace: `<kind>_mcps_<random>`
  protected def entityIdOf(kind: String): String = s"${kind}_mcps_${randomId(20)}"

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // workspaces
  /////////////////////////////////////////////////////////////////////////////////////////////////

  protected final case class Workspace(id: String, entity: JsObject) {
    // entities of the workspace get its location (its team and the teams of its creator)
    def location: JsObject = entity.select("_loc").asOpt[JsObject].getOrElse(Json.obj("tenant" -> "default", "teams" -> Json.arr(teamIdOf(id))))
    def tenant: String = location.select("tenant").asOptString.getOrElse("default")
    def name: String = entity.select("name").asOptString.getOrElse(id)
    def settings: JsObject = objOf(entity.select("settings"))
  }

  protected def workspace(wsId: String)(using call: AiStudioApiRequest): Future[Workspace] = Workspaces.get(wsId).flatMap {
    case Some(entity) => Workspace(wsId, entity).vfuture
    case None         => Future.failed(notFound("workspace not found"))
  }

  protected def withWorkspace(f: Workspace => Future[play.api.mvc.Result])(using r: AiStudioApiRequest): Future[play.api.mvc.Result] =
    workspace(r.param("id")).flatMap(f)

  // the workspace, if the caller can write it: the writes of a part check it first, the entities access then checks
  // each entity
  protected def writable(ws: Workspace)(using call: AiStudioApiRequest): Workspace =
    if (Workspaces.canWrite(ws.entity)) ws else throw forbidden("you cannot change this workspace")

  // The location of the entities of a new workspace: its team, and for a caller who is not an admin of the tenant,
  // the teams it can write in that tenant, so it still sees what it creates (the way AI Studio places them)
  protected def locationOf(wsId: String, tenant: String)(using call: AiStudioApiRequest): JsObject = {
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

  // whether the caller can create a workspace in a tenant: write there its entity and its team
  protected def canCreateWorkspaceIn(tenant: String)(using call: AiStudioApiRequest): Boolean = {
    val there = call.inTenant(tenant)
    val probe = "probe"
    val location = locationOf(probe, tenant)(using there)
    Workspaces.canWrite(Json.obj("id" -> probe, "_loc" -> location))(using there) &&
      Teams.canWrite(Json.obj("id" -> teamIdOf(probe), "tenant" -> tenant, "_loc" -> location))(using there)
  }

  protected def organizations()(using call: AiStudioApiRequest): Future[Seq[JsObject]] =
    env.datastores.tenantDataStore.findAll().map { tenants =>
      tenants.filter(t => canCreateWorkspaceIn(t.id.value)).sortBy(_.name.toLowerCase).map(t => Json.obj("id" -> t.id.value, "name" -> t.name))
    }

  // What the caller can do on a workspace: who reads it reads everything in it, who writes it does everything else
  // testing a server (the playground, the chat) calls its tools for real, as the studio: only who writes the workspace
  protected val readPermissions: Seq[String] = Seq("workspace:read", "config:read", "activity:read", "audit:read")
  protected val writePermissions: Seq[String] = readPermissions ++ Seq("config:write", "keys:manage", "chat:use", "workspace:delete")

  // the calls sealed in the audit trail are the ones of the whole organization, not only of the workspace
  protected val organizationPermissions: Seq[String] = Seq("audit:rows")

  protected def permissionsOn(entity: JsObject)(using call: AiStudioApiRequest): Seq[String] = {
    val own = if (Workspaces.canWrite(entity)) writePermissions else if (Workspaces.canRead(entity)) readPermissions else Seq.empty
    if (own.nonEmpty && readsAllOf(entity.select("_loc").select("tenant").asOptString.getOrElse("default"))) own ++ organizationPermissions else own
  }

  // whether the caller reads everything of an organization, whatever the team
  protected def readsAllOf(tenant: String)(using call: AiStudioApiRequest): Boolean = call.backOfficeUser match {
    case Left(_)           => false
    case Right(None)       => true
    case Right(Some(user)) =>
      user.rights.superAdmin || user.rights.rights.exists(r =>
        r.tenant.matches(TenantId(tenant)) && r.tenant.canRead && r.teams.exists(t => t.wildcard && t.canRead) && r.entities.unrestricted
      )
  }

  protected def workspaceJson(entity: JsObject, servers: Seq[JsObject])(using call: AiStudioApiRequest): JsObject = {
    val wsId = entity.select("id").asString
    Json.obj(
      "id" -> wsId,
      "name" -> entity.select("name").asOptString.getOrElse(wsId),
      "description" -> entity.select("description").asOptString.getOrElse(""),
      "tenant" -> entity.select("_loc").select("tenant").asOptString.getOrElse("default"),
      "team_id" -> teamIdOf(wsId),
      "created_at" -> optString(metaOf(entity, "created_at")),
      "servers" -> servers.size,
      "server_names" -> servers.flatMap(_.select("name").asOptString).sorted,
      // the channels of the alerts carry credentials: they are only read and written through their own routes
      // the channels and the test profiles have routes of their own
      "settings" -> (objOf(entity.select("settings")) - "alert_channels" - "chat_profiles" - "default_chat_profile"),
      "permissions" -> permissionsOn(entity),
    )
  }

  protected def serversOf(wsId: String)(using call: AiStudioApiRequest): Future[Seq[JsObject]] =
    McpVirtualServers.list(wsId).map(_.filter(s => metaOf(s, MetaKind).contains("server")))

  protected def listWorkspaces()(using call: AiStudioApiRequest): Future[Seq[JsObject]] =
    for {
      workspaces <- Workspaces.all()
      servers    <- McpVirtualServers.all()
    } yield workspaces
      .map(w => workspaceJson(w, servers.filter(s => metaOf(s, MetaWorkspace).contains(w.select("id").asString) && metaOf(s, MetaKind).contains("server"))))
      .sortBy(_.select("name").asString.toLowerCase)

  protected def getWorkspace(wsId: String)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      ws      <- workspace(wsId)
      servers <- serversOf(wsId)
    } yield workspaceJson(ws.entity, servers)

  // A new workspace goes in the organization (tenant) named by `organization`, the caller being able to write
  // there, else in the tenant it works in (`Otoroshi-Tenant`)
  protected def createWorkspace(form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] =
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
    val name = string(form, "name").map(_.trim).filter(_.nonEmpty).getOrElse(throw badRequest("'name' is required"))
    val description = string(form, "description").getOrElse("")
    val wsId = randomId(12)
    val tenant = call.currentTenant.value
    val location = locationOf(wsId, tenant)
    for {
      _ <- Teams.create(Json.obj(
        "_loc" -> location,
        "id" -> teamIdOf(wsId),
        "tenant" -> tenant,
        "name" -> s"MCP Studio - $name",
        "description" -> description,
        "tags" -> Json.arr(),
        "metadata" -> workspaceMetadata(wsId, "team"),
      ))
      created <- Workspaces.create(Json.obj(
        "_loc" -> location,
        "id" -> wsId,
        "name" -> name,
        "description" -> description,
        "tags" -> Json.arr(),
        "metadata" -> (workspaceMetadata(wsId, "workspace") ++ Json.obj("created_at" -> nowIso())),
        "settings" -> Json.obj(),
      )).recoverWith { case e: Throwable =>
        Teams.delete(teamIdOf(wsId)).recover { case _ => () }.flatMap(_ => Future.failed(e))
      }
    } yield workspaceJson(created, Seq.empty)
  }

  protected def updateWorkspace(wsId: String, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      ws <- workspace(wsId)
      name = string(form, "name").getOrElse(ws.name).trim
      _ = if (name.isEmpty) throw badRequest("'name' cannot be empty")
      description = if (has(form, "description")) string(form, "description").getOrElse("") else ws.entity.select("description").asOptString.getOrElse("")
      settings = obj(form, "settings").map(s => ws.settings ++ (s - "alert_channels" - "chat_profiles" - "default_chat_profile")).getOrElse(ws.settings)
      saved <- Workspaces.update(ws.entity ++ Json.obj("name" -> name, "description" -> description, "settings" -> settings))
      team <- Teams.get(teamIdOf(wsId)).recover { case _ => None }
      _ <- team match {
        case None => ().vfuture
        case Some(t) => Teams.update(t ++ Json.obj("name" -> s"MCP Studio - $name", "description" -> description)).map(_ => ()).recover { case _ => () }
      }
      servers <- serversOf(wsId)
    } yield workspaceJson(saved, servers)

  /**
   * What deleting a workspace removes, in this order, once the routes of its servers are gone: the parts add the
   * kinds of entities they create.
   */
  protected def workspaceKinds: Seq[Entities] = Seq(McpVirtualServers, McpConnectors, Functions, Prompts, PromptTemplates, Apikeys, ServiceGroups)

  /** what a part removes before the entities of the workspace (the routes of the servers, so nothing is served) */
  protected def beforeWorkspaceDeletion(ws: Workspace)(using call: AiStudioApiRequest): Future[Unit] = ().vfuture

  protected def deleteWorkspace(wsId: String)(using call: AiStudioApiRequest): Future[Unit] =
    for {
      ws <- workspace(wsId)
      _ = if (!Workspaces.canWrite(ws.entity)) throw forbidden("you cannot delete this workspace")
      _ <- beforeWorkspaceDeletion(ws)
      _ <- sequentially(workspaceKinds) { kind =>
        kind.list(wsId).flatMap(items => Future.sequence(items.map(item => kind.delete(kind.idOf(item)))))
      }
      _ <- Teams.delete(teamIdOf(wsId)).recover { case _ => () }
      _ <- Workspaces.delete(wsId)
    } yield ()

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // information
  /////////////////////////////////////////////////////////////////////////////////////////////////

  // the Threat Studio of the WAF extension, when it is installed and enabled
  protected def threatStudioAvailable: Boolean =
    env.adminExtensions.enabledExtensions().select("cloud-apim.extensions.Waf").asOpt[Boolean].contains(true)

  protected val features: Seq[String] = Seq("workspaces", "servers", "sources", "apikeys", "playground", "functions", "identity-providers", "analytics", "alerts", "probes", "publications")

  protected def infoJson: JsObject = Json.obj(
    "version" -> version,
    "features" -> features,
    "config" -> McpStudioConfig.current(env).frontendJson(env),
    "integrations" -> Json.obj(
      "threat_studio" -> threatStudioAvailable,
      "ai_studio" -> AiStudioConfig.current(env).enabled,
    ),
  )

  protected def coreRoutes: Seq[AdminExtensionAdminApiRoute] = Seq(
    route("GET", "/_info") {
      ok(infoJson).vfuture
    },
    route("GET", "/organizations") {
      organizations().map(list => ok(JsArray(list)))
    },
    route("GET", "/workspaces") {
      listWorkspaces().map(list => ok(JsArray(list)))
    },
    route("POST", "/workspaces", wantsBody = true) {
      createWorkspace(call.form).map(ws => play.api.mvc.Results.Created(ws))
    },
    route("GET", "/workspaces/:id") {
      getWorkspace(call.param("id")).map(ok)
    },
    route("PATCH", "/workspaces/:id", wantsBody = true) {
      updateWorkspace(call.param("id"), call.form).map(ok)
    },
    route("DELETE", "/workspaces/:id") {
      deleteWorkspace(call.param("id")).map(_ => play.api.mvc.Results.NoContent)
    },
  )
}

/**
 * The admin api of MCP Studio: its core and its parts.
 */
class McpStudioApi(env: Env, ext: AiExtension) extends McpStudioApiCore(env, ext) with McpStudioReleases {
  lazy val routes: Seq[AdminExtensionAdminApiRoute] = coreRoutes ++ serverRoutes ++ functionRoutes ++ promptRoutes ++ identityRoutes ++ observeRoutes ++ opsRoutes ++ appRoutes ++ chatRoutes ++ publishRoutes ++ releaseRoutes
}
