package com.cloud.apim.otoroshi.extensions.aigateway.entities

import otoroshi.api.{GenericResourceAccessApiWithState, Resource, ResourceVersion}
import otoroshi.env.Env
import otoroshi.models.{EntityLocation, EntityLocationSupport}
import otoroshi.next.extensions.AdminExtensionId
import otoroshi.storage.{BasicStore, RedisLike, RedisLikeStore}
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.{AiGatewayExtensionDatastores, AiGatewayExtensionState}
import play.api.libs.json.*

import scala.util.{Failure, Success, Try}

/**
 * A workspace of MCP Studio: what its servers, sources, functions, apps, keys and identity providers belong to
 * (they carry `metadata.mcp_studio_workspace = <id>`). It holds no configuration of a server: its location is the
 * one the entities of the workspace get, and the rights checked on it are the rights on the workspace.
 */
case class McpStudioWorkspace(
  location: EntityLocation = EntityLocation.default,
  id: String,
  name: String,
  description: String = "",
  tags: Seq[String] = Seq.empty,
  metadata: Map[String, String] = Map.empty,
  // what the studio lets the workspace choose (the model of the test chat, the audit capture of new servers…)
  settings: JsObject = Json.obj(),
) extends EntityLocationSupport {
  override def internalId: String = id
  override def theName: String = name
  override def theDescription: String = description
  override def theTags: Seq[String] = tags
  override def theMetadata: Map[String, String] = metadata
  override def json: JsValue = McpStudioWorkspace.format.writes(this)
}

object McpStudioWorkspace {
  val format = new Format[McpStudioWorkspace] {
    override def writes(o: McpStudioWorkspace): JsValue = o.location.jsonWithKey ++ Json.obj(
      "id" -> o.id,
      "name" -> o.name,
      "description" -> o.description,
      "metadata" -> o.metadata,
      "tags" -> JsArray(o.tags.map(JsString.apply)),
      "settings" -> o.settings,
    )

    override def reads(json: JsValue): JsResult[McpStudioWorkspace] = Try {
      McpStudioWorkspace(
        location = EntityLocation.readFromKey(json),
        id = (json \ "id").as[String],
        name = (json \ "name").as[String],
        description = (json \ "description").asOpt[String].getOrElse(""),
        metadata = (json \ "metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
        tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty[String]),
        settings = (json \ "settings").asOpt[JsObject].getOrElse(Json.obj()),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }

  def resource(env: Env, datastores: AiGatewayExtensionDatastores, states: AiGatewayExtensionState): Resource = {
    Resource(
      "McpStudioWorkspace",
      "mcp-studio-workspaces",
      "mcp-studio-workspace",
      "ai-gateway.extensions.cloud-apim.com",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[McpStudioWorkspace](
        format = McpStudioWorkspace.format,
        clazz = classOf[McpStudioWorkspace],
        keyf = id => datastores.mcpStudioWorkspacesDataStore.key(id),
        extractIdf = c => datastores.mcpStudioWorkspacesDataStore.extractId(c),
        extractIdJsonf = json => json.select("id").asString,
        idFieldNamef = () => "id",
        tmpl = (_, _, _) => McpStudioWorkspace(id = otoroshi.security.IdGenerator.token(12).toLowerCase, name = "MCP Studio workspace").json,
        canRead = true,
        canCreate = true,
        canUpdate = true,
        canDelete = true,
        canBulk = true,
        stateAll = () => states.allMcpStudioWorkspaces(),
        stateOne = id => states.mcpStudioWorkspace(id),
        stateUpdate = values => states.updateMcpStudioWorkspaces(values)
      )
    )
  }
}

trait McpStudioWorkspacesDataStore extends BasicStore[McpStudioWorkspace]

class KvMcpStudioWorkspacesDataStore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env)
  extends McpStudioWorkspacesDataStore
    with RedisLikeStore[McpStudioWorkspace] {
  override def fmt: Format[McpStudioWorkspace] = McpStudioWorkspace.format

  override def redisLike(using env: Env): RedisLike = redisCli

  override def key(id: String): String = s"${_env.storageRoot}:extensions:${extensionId.cleanup}:mcpstudiows:$id"

  override def extractId(value: McpStudioWorkspace): String = value.id
}
