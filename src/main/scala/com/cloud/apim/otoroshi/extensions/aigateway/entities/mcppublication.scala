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
 * A server published as an app of an assistant store (the app directory of ChatGPT): what is submitted for it (its
 * sheet), and the versions behind its addresses.
 *
 *  - `live`: the MCP virtual server the store reaches, on the addresses of the publication
 *  - `candidate`: the next version, a copy of the live one on an address of its own, reviewed while the live one
 *    keeps serving
 *  - `previous`: the version the last switch replaced, kept on a versioned address until `previous_until`, the time
 *    to roll back
 *  - `schedule`: a switch planned at a date
 *  - `history`: the switches, roll backs and retirements, latest last
 *
 * Nothing in the gateway reads it to serve a call: the servers and their routes do. MCP Studio writes it.
 */
case class McpPublication(
  location: EntityLocation = EntityLocation.default,
  id: String,
  name: String,
  description: String = "",
  tags: Seq[String] = Seq.empty,
  metadata: Map[String, String] = Map.empty,
  live: String,
  version: Int = 1,
  candidate: Option[String] = None,
  previous: Option[String] = None,
  previousUntil: Option[Long] = None,
  sheet: JsObject = Json.obj(),
  schedule: Option[JsObject] = None,
  history: Seq[JsObject] = Seq.empty,
) extends EntityLocationSupport {
  override def internalId: String = id
  override def theName: String = name
  override def theDescription: String = description
  override def theTags: Seq[String] = tags
  override def theMetadata: Map[String, String] = metadata
  override def json: JsValue = McpPublication.format.writes(this)
  // the servers of the publication, whatever their part
  def servers: Seq[String] = (Seq(live) ++ candidate.toSeq ++ previous.toSeq).distinct
}

object McpPublication {

  // a history kept short: the switches of a long lived app are many
  val MaxHistory = 50

  val format = new Format[McpPublication] {
    override def writes(o: McpPublication): JsValue = o.location.jsonWithKey ++ Json.obj(
      "id" -> o.id,
      "name" -> o.name,
      "description" -> o.description,
      "metadata" -> o.metadata,
      "tags" -> JsArray(o.tags.map(JsString.apply)),
      "live" -> o.live,
      "version" -> o.version,
      "candidate" -> o.candidate.map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "previous" -> o.previous.map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "previous_until" -> o.previousUntil.map(JsNumber(_)).getOrElse(JsNull).as[JsValue],
      "sheet" -> o.sheet,
      "schedule" -> o.schedule.getOrElse(JsNull).as[JsValue],
      "history" -> JsArray(o.history),
    )
    override def reads(json: JsValue): JsResult[McpPublication] = Try {
      McpPublication(
        location = EntityLocation.readFromKey(json),
        id = (json \ "id").as[String],
        name = (json \ "name").asOpt[String].getOrElse("Publication"),
        description = (json \ "description").asOpt[String].getOrElse(""),
        metadata = (json \ "metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
        tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty[String]),
        live = (json \ "live").as[String],
        version = (json \ "version").asOpt[Int].filter(_ > 0).getOrElse(1),
        candidate = (json \ "candidate").asOpt[String].filter(_.nonEmpty),
        previous = (json \ "previous").asOpt[String].filter(_.nonEmpty),
        previousUntil = (json \ "previous_until").asOpt[Long],
        sheet = (json \ "sheet").asOpt[JsObject].getOrElse(Json.obj()),
        schedule = (json \ "schedule").asOpt[JsObject],
        history = (json \ "history").asOpt[Seq[JsObject]].getOrElse(Seq.empty).takeRight(MaxHistory),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }

  def resource(env: Env, datastores: AiGatewayExtensionDatastores, states: AiGatewayExtensionState): Resource = {
    Resource(
      "McpPublication",
      "mcp-publications",
      "mcp-publication",
      "ai-gateway.extensions.cloud-apim.com",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[McpPublication](
        format = McpPublication.format,
        clazz = classOf[McpPublication],
        keyf = id => datastores.mcpPublicationsDataStore.key(id),
        extractIdf = c => datastores.mcpPublicationsDataStore.extractId(c),
        extractIdJsonf = json => json.select("id").asString,
        idFieldNamef = () => "id",
        tmpl = (_, _, _) => McpPublication(id = otoroshi.security.IdGenerator.namedId("mcp-publication", env), name = "Publication", live = "").json,
        canRead = true,
        canCreate = true,
        canUpdate = true,
        canDelete = true,
        canBulk = true,
        stateAll = () => states.allMcpPublications(),
        stateOne = id => states.mcpPublication(id),
        stateUpdate = values => states.updateMcpPublications(values)
      )
    )
  }
}

trait McpPublicationsDataStore extends BasicStore[McpPublication]

class KvMcpPublicationsDataStore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env)
  extends McpPublicationsDataStore
    with RedisLikeStore[McpPublication] {
  override def fmt: Format[McpPublication] = McpPublication.format
  override def redisLike(using env: Env): RedisLike = redisCli
  override def key(id: String): String = s"${_env.storageRoot}:extensions:${extensionId.cleanup}:mcppublications:$id"
  override def extractId(value: McpPublication): String = value.id
}
