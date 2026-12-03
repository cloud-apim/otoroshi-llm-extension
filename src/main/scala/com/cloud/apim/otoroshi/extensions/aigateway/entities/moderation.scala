package com.cloud.apim.otoroshi.extensions.aigateway.entities

import com.cloud.apim.otoroshi.extensions.aigateway.ModerationModelClient
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{CircuitBreakerSettings, ModerationModelClientDecorators}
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

case class ModerationModel(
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
                            // a probe on a slow schedule, to find out an account has no credit left before the users do
                            healthcheck: Option[ProviderHealthcheck] = None,
                          ) extends EntityLocationSupport with ModelEntity {
  override def internalId: String = id

  override def json: JsValue = ModerationModel.format.writes(this)
  lazy val connection: JsObject = config.select("connection").asOpt[JsObject].getOrElse(Json.obj())
  override def modelEntityType: ModelEntityType = ModelEntityTypes.Moderation
  override def targetsCircuitBreaker: CircuitBreakerSettings = CircuitBreakerSettings.fromTargetsOptions(connection)
  def healthcheckSettings: ProviderHealthcheck = healthcheck.getOrElse(ProviderHealthcheck.disabled)

  override def theName: String = name

  override def theDescription: String = description

  override def theTags: Seq[String] = tags

  override def theMetadata: Map[String, String] = metadata

  def slugName: String = metadata.get("endpoint_name").orElse(metadata.get("provider_name")).getOrElse(name).slugifyWithSlash.replaceAll("-+", "_")

  /** The same moderation model using `model` instead of its default model, when a model is given (set in its options). */
  def withModel(model: Option[String]): ModerationModel = model.map(_.trim).filter(_.nonEmpty) match {
    case None    => this
    case Some(m) => copy(config = config ++ Json.obj("options" -> (config.select("options").asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj("model" -> m))))
  }

  def getModerationModelClient()(using env: Env): Option[ModerationModelClient] = {
    getRawModerationModelClient().map(c => ModerationModelClientDecorators(this, c, env))
  }

  /** the client of the model without any decorator: what the health check probes, outside budgets, audit and caches */
  def getRawModerationModelClient()(using env: Env): Option[ModerationModelClient] = {
    val options = config.select("options").asOpt[JsObject].getOrElse(Json.obj())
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
    val builder = ModerationModel.clientBuilders.get(provider.toLowerCase())
    // with targets, the raw client picks one of them for each call: the client of a target is the one of the model,
    // built on the url of the target
    val rawClient = ProviderTargets.of(this) match {
      case targets if targets.isEmpty => builder.flatMap(_.apply(ModerationModel.ClientContext(connection, baseUrl, token, timeout, options, id, env)))
      case targets => builder.map { build =>
        new TargetsModerationModelClient(new TargetsPool[ModerationModelClient](this, targets, ProviderTargetsOptions.from(connection), TargetFailures.anyError, { target =>
          build(ModerationModel.ClientContext(ProviderTargets.connectionOf(connection, target), target.baseUrl.some, token, timeout, options, id, env))
        }))
      }
    }
    rawClient
  }
}

object ModerationModel {

  final case class ClientContext(connection: JsObject, baseUrl: Option[String], token: String, timeout: Option[FiniteDuration], options: JsObject, id: String, env: Env)

  // Single source of truth for the moderation modality: provider id -> client builder.
  // `supportedProviders` (and the providers catalog) is derived from these keys, so adding a
  // provider here is the only change required.
  private val explicitBuilders: Map[String, ModerationModel.ClientContext => Option[ModerationModelClient]] = Map(
    "openai" -> { (c: ClientContext) =>
      import c.*
      val api = new OpenAiApi(baseUrl.getOrElse(OpenAiApi.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "OpenAI", env = env, providerId = id.some)
      val opts = OpenAiModerationModelClientOptions.fromJson(options)
      new OpenAiModerationModelClient(api, opts, id).some
    },
    "mistral" -> { (c: ClientContext) =>
      import c.*
      val api = new MistralAiApi(baseUrl.getOrElse(MistralAiApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      val opts = MistralAiModerationModelClientOptions.fromJson(options)
      new MistralAiModerationModelClient(api, opts, id).some
    },
    "openai-compatible" -> { (c: ClientContext) =>
      import c.*
      // generic OpenAI-compatible moderation endpoint: base url, display name, headers and param
      // mappings are all driven by the connection config (dynamic name).
      val providerName = connection.select("provider_name").asOpt[String]
        .orElse(connection.select("name").asOpt[String])
        .getOrElse("OpenAI Compatible")
      val paramMappings = connection.select("param_mappings").asOpt[Map[String, String]].getOrElse(Map.empty)
      val customHeaders = connection.select("headers").asOpt[Map[String, String]].getOrElse(Map("Authorization" -> "Bearer {api_key}"))
      val additionalBodyParams = connection.select("additional_body_params").asOpt[JsObject].getOrElse(Json.obj())
      val api = new OpenAiApi(
        _baseUrl = baseUrl.getOrElse(OpenAiApi.baseUrl),
        token = token,
        timeout = timeout.getOrElse(3.minutes),
        providerName = providerName,
        env = env,
        providerId = id.some,
        param_mappings = paramMappings,
        headers = customHeaders,
        additional_body_params = additionalBodyParams,
      )
      val opts = OpenAiModerationModelClientOptions.fromJson(options)
      new OpenAiModerationModelClient(api, opts, id).some
    },
  )

  // OpenAI-like providers documenting an OpenAI-shaped `/moderations` endpoint
  private val likeBuilders: Map[String, ModerationModel.ClientContext => Option[ModerationModelClient]] =
    OpenAiLikeProviders.all.filter(_.supportsModeration).map { provDef =>
      provDef.id -> { (c: ClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(provDef.baseUrl), token, timeout.getOrElse(3.minutes), providerName = provDef.name, env = env, providerId = id.some, headers = provDef.headers)
        val opts = OpenAiModerationModelClientOptions.fromJson(options)
        new OpenAiModerationModelClient(api, opts, id).some
      }
    }.toMap

  val clientBuilders: Map[String, ModerationModel.ClientContext => Option[ModerationModelClient]] = likeBuilders ++ explicitBuilders

  val supportedProviders: Set[String] = clientBuilders.keySet

  val format = new Format[ModerationModel] {
    override def writes(o: ModerationModel): JsValue = o.location.jsonWithKey ++ Json.obj(
      "id" -> o.id,
      "name" -> o.name,
      "description" -> o.description,
      "metadata" -> o.metadata,
      "tags" -> JsArray(o.tags.map(JsString.apply)),
      "provider" -> o.provider,
      "config" -> o.config,
      "models" -> o.models.json
    ) ++ o.pushedState.map(p => Json.obj("pushed_state" -> p.json)).getOrElse(Json.obj()) ++
      o.healthcheck.map(h => Json.obj("healthcheck" -> h.json)).getOrElse(Json.obj())

    override def reads(json: JsValue): JsResult[ModerationModel] = Try {
      ModerationModel(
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
        healthcheck = json.select("healthcheck").asOpt[JsObject].flatMap(o => ProviderHealthcheck.format.reads(o).asOpt),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }

  def resource(env: Env, datastores: AiGatewayExtensionDatastores, states: AiGatewayExtensionState): Resource = {
    Resource(
      "ModerationModel",
      "moderation-models",
      "moderation-model",
      "ai-gateway.extensions.cloud-apim.com",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithStateAndWriteValidation[ModerationModel](
        format = ModerationModel.format,
        clazz = classOf[ModerationModel],
        keyf = id => datastores.moderationModelsDataStore.key(id),
        extractIdf = c => datastores.moderationModelsDataStore.extractId(c),
        extractIdJsonf = json => json.select("id").asString,
        idFieldNamef = () => "id",
        tmpl = (_, p, _) => {
          p.get("kind").map(_.toLowerCase()) match {
            case Some("openai") => ModerationModel(
              id = IdGenerator.namedId("provider", env),
              name = "OpenAI text-embedding-3-small",
              description = "An OpenAI embedding model",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "openai",
              config = Json.obj(
                "connection" -> Json.obj(
                  "base_url" -> OpenAiApi.baseUrl,
                  "token" -> "xxxxx",
                  "timeout" -> 3.minutes.toMillis,
                ),
                "options" -> Json.obj(
                  "model" -> "text-embedding-3-small"
                )
              ),
            ).json
            case Some("ollama") => ModerationModel(
              id = IdGenerator.namedId("provider", env),
              name = "Ollama embedding model",
              description = "An Ollama embedding model",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "ollama",
              config = Json.obj(
                "connection" -> Json.obj(
                  "base_url" -> OllamaAiApi.baseUrl,
                  "token" -> "xxxxx",
                  "timeout" -> 3.minutes.toMillis,
                ),
                "options" -> Json.obj(
                  "model" -> "snowflake-arctic-embed:22m"
                )
              ),
            ).json
            case _ => ModerationModel(
              id = IdGenerator.namedId("provider", env),
              name = "Local embedding model",
              description = "A Local embedding model",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "all-minilm-l6-v2",
              config = Json.obj(),
            ).json
          }

        },
        canRead = true,
        canCreate = true,
        canUpdate = true,
        canDelete = true,
        canBulk = true,
        stateAll = () => states.allModerationModels(),
        stateOne = id => states.moderationModel(id),
        stateUpdate = values => states.updateModerationModels(values),
        // what the call path reads leniently is refused here: a target without url, a kind that has no base url...
        writeValidator = (entity, body, _, _, _, _, _) => ProviderTargets.validateWrite(entity, body) match {
          case Left(error) => Json.obj("error" -> error, "http_status_code" -> 400).leftf
          case Right(_) => entity.rightf
        },
      )
    )
  }
}

trait ModerationModelsDataStore extends BasicStore[ModerationModel]

class KvModerationModelsDataStore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env)
  extends ModerationModelsDataStore
    with RedisLikeStore[ModerationModel] {
  override def fmt: Format[ModerationModel] = ModerationModel.format

  override def redisLike(using env: Env): RedisLike = redisCli

  override def key(id: String): String = s"${_env.storageRoot}:extensions:${extensionId.cleanup}:moderationmodels:$id"

  override def extractId(value: ModerationModel): String = value.id
}
