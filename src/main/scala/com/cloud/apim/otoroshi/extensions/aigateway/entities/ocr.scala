package com.cloud.apim.otoroshi.extensions.aigateway.entities

import com.cloud.apim.otoroshi.extensions.aigateway.OcrModelClient
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{CircuitBreakerSettings, OcrModelClientDecorators}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.*
import otoroshi.api.*
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.extensions.AdminExtensionId
import otoroshi.security.IdGenerator
import otoroshi.storage.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.*
import play.api.libs.json.*

import java.util.concurrent.TimeUnit
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.util.{Failure, Success, Try}

case class OcrModel(
                     location: EntityLocation,
                     id: String,
                     name: String,
                     description: String,
                     tags: Seq[String],
                     metadata: Map[String, String],
                     provider: String,
                     config: JsObject,
                     models: ModelSettings = ModelSettings.empty,
                     // whether a monitoring tool may push the state of the model and of its targets
                     pushedState: Option[PushedStateSettings] = None,
                   ) extends EntityLocationSupport with ModelEntity {
  override def internalId: String = id

  override def json: JsValue = OcrModel.format.writes(this)
  lazy val connection: JsObject = config.select("connection").asOpt[JsObject].getOrElse(Json.obj())
  override def modelEntityType: ModelEntityType = ModelEntityTypes.Ocr
  override def targetsCircuitBreaker: CircuitBreakerSettings = CircuitBreakerSettings.fromTargetsOptions(connection)

  override def theName: String = name

  override def theDescription: String = description

  override def theTags: Seq[String] = tags

  override def theMetadata: Map[String, String] = metadata

  def slugName: String = metadata.get("endpoint_name").orElse(metadata.get("provider_name")).getOrElse(name).slugifyWithSlash.replaceAll("-+", "_")

  def getOcrModelClient()(using env: Env): Option[OcrModelClient] = {
    val baseUrl = connection.select("base_url").orElse(connection.select("base_domain")).asOpt[String]
    val _token = connection.select("token").asOpt[String].getOrElse("xxx")
    val token = if (_token.contains(",")) {
      val parts = _token.split(",").map(_.trim)
      val index = AiProvider.tokenCounter.incrementAndGet() % (if (parts.nonEmpty) parts.length else 1)
      parts(index)
    } else {
      _token
    }
    val timeout = connection.select("timeout").asOpt[Long].map(FiniteDuration(_, TimeUnit.MILLISECONDS))
    val options = config.select("options").asOpt[JsObject].getOrElse(Json.obj())
    val builder = OcrModel.clientBuilders.get(provider.toLowerCase())
    // with targets, the raw client picks one of them for each call: the client of a target is the one of the model,
    // built on the url of the target
    val rawClient = ProviderTargets.of(this) match {
      case targets if targets.isEmpty => builder.flatMap(_.apply(OcrModel.ClientContext(baseUrl, token, timeout, options, id, env)))
      case targets => builder.map { build =>
        new TargetsOcrModelClient(new TargetsPool[OcrModelClient](this, targets, ProviderTargetsOptions.from(connection), TargetFailures.anyError, { target =>
          build(OcrModel.ClientContext(target.baseUrl.some, token, timeout, options, id, env))
        }))
      }
    }
    rawClient.map(c => OcrModelClientDecorators(this, c, env))
  }
}

object OcrModel {

  final case class ClientContext(baseUrl: Option[String], token: String, timeout: Option[FiniteDuration], options: JsObject, id: String, env: Env)

  // Single source of truth for the OCR modality: provider id -> client builder.
  // `supportedProviders` (and the providers catalog) is derived from these keys.
  val clientBuilders: Map[String, OcrModel.ClientContext => Option[OcrModelClient]] = Map(
    "alphaedge" -> { (c: ClientContext) =>
      import c.*
      val api = new AlphaEdgeApi(baseUrl.getOrElse(AlphaEdgeApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      new AlphaEdgeOcrModelClient(api, AlphaEdgeOcrModelClientOptions.fromJson(options), id).some
    },
    "mistral" -> { (c: ClientContext) =>
      import c.*
      val api = new MistralAiApi(baseUrl.getOrElse(MistralAiApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      new MistralOcrModelClient(api, MistralOcrModelClientOptions.fromJson(options), id).some
    },
  )

  val supportedProviders: Set[String] = clientBuilders.keySet

  val format = new Format[OcrModel] {
    override def writes(o: OcrModel): JsValue = o.location.jsonWithKey ++ Json.obj(
      "id" -> o.id,
      "name" -> o.name,
      "description" -> o.description,
      "metadata" -> o.metadata,
      "tags" -> JsArray(o.tags.map(JsString.apply)),
      "provider" -> o.provider,
      "config" -> o.config,
      "models" -> o.models.json
    ) ++ o.pushedState.map(p => Json.obj("pushed_state" -> p.json)).getOrElse(Json.obj())

    override def reads(json: JsValue): JsResult[OcrModel] = Try {
      OcrModel(
        location = otoroshi.models.EntityLocation.readFromKey(json),
        id = (json \ "id").as[String],
        name = (json \ "name").as[String],
        description = (json \ "description").asOpt[String].getOrElse(""),
        metadata = (json \ "metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
        tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty[String]),
        provider = (json \ "provider").as[String],
        config = (json \ "config").asOpt[JsObject].getOrElse(Json.obj()),
        models = ModelSettings.format.reads((json \ "models").asOpt[JsObject].getOrElse(Json.obj())).getOrElse(ModelSettings.empty),
        pushedState = json.select("pushed_state").asOpt[JsObject].flatMap(o => PushedStateSettings.format.reads(o).asOpt),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }

  def resource(env: Env, datastores: AiGatewayExtensionDatastores, states: AiGatewayExtensionState): Resource = {
    Resource(
      "OcrModel",
      "ocr-models",
      "ocr-model",
      "ai-gateway.extensions.cloud-apim.com",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithStateAndWriteValidation[OcrModel](
        format = OcrModel.format,
        clazz = classOf[OcrModel],
        keyf = id => datastores.ocrModelsDataStore.key(id),
        extractIdf = c => datastores.ocrModelsDataStore.extractId(c),
        extractIdJsonf = json => json.select("id").asString,
        idFieldNamef = () => "id",
        tmpl = (_, p, _) => {
          p.get("kind").map(_.toLowerCase()) match {
            case Some("mistral") => OcrModel(
              id = IdGenerator.namedId("ocr-model", env),
              name = "Mistral OCR",
              description = "A Mistral OCR model",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "mistral",
              config = Json.obj(
                "connection" -> Json.obj(
                  "base_url" -> MistralAiApi.baseUrl,
                  "token" -> "xxxxx",
                  "timeout" -> 3.minutes.toMillis,
                ),
                "options" -> Json.obj(
                  "model" -> "mistral-ocr-latest"
                )
              ),
            ).json
            case _ => OcrModel(
              id = IdGenerator.namedId("ocr-model", env),
              name = "AlphaEdge OCR",
              description = "An AlphaEdge OCR model",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "alphaedge",
              config = Json.obj(
                "connection" -> Json.obj(
                  "base_url" -> AlphaEdgeApi.baseUrl,
                  "token" -> "xxxxx",
                  "timeout" -> 3.minutes.toMillis,
                ),
                "options" -> Json.obj(
                  "model" -> AlphaEdgeApi.defaultOcrModel
                )
              ),
            ).json
          }
        },
        canRead = true,
        canCreate = true,
        canUpdate = true,
        canDelete = true,
        canBulk = true,
        stateAll = () => states.allOcrModels(),
        stateOne = id => states.ocrModel(id),
        stateUpdate = values => states.updateOcrModels(values),
        // what the call path reads leniently is refused here: a target without url, a kind that has no base url...
        writeValidator = (entity, body, _, _, _, _, _) => ProviderTargets.validateWrite(entity, body) match {
          case Left(error) => Json.obj("error" -> error, "http_status_code" -> 400).leftf
          case Right(_) => entity.rightf
        },
      )
    )
  }
}

trait OcrModelsDataStore extends BasicStore[OcrModel]

class KvOcrModelsDataStore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env)
  extends OcrModelsDataStore
    with RedisLikeStore[OcrModel] {
  override def fmt: Format[OcrModel] = OcrModel.format

  override def redisLike(using env: Env): RedisLike = redisCli

  override def key(id: String): String = s"${_env.storageRoot}:extensions:${extensionId.cleanup}:ocrmodels:$id"

  override def extractId(value: OcrModel): String = value.id
}
