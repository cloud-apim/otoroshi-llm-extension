package com.cloud.apim.otoroshi.extensions.aigateway.entities

import com.cloud.apim.otoroshi.extensions.aigateway.ImageModelClient
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{CircuitBreakerSettings, ImageModelClientDecorators}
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

case class ImageModel(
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
  override def internalId: String               = id
  override def json: JsValue                    = ImageModel.format.writes(this)
  lazy val connection: JsObject = config.select("connection").asOpt[JsObject].getOrElse(Json.obj())
  override def modelEntityType: ModelEntityType = ModelEntityTypes.Image
  override def targetsCircuitBreaker: CircuitBreakerSettings = CircuitBreakerSettings.fromTargetsOptions(connection)
  override def theName: String                  = name
  override def theDescription: String           = description
  override def theTags: Seq[String]             = tags
  override def theMetadata: Map[String, String] = metadata
  def slugName: String = metadata.get("endpoint_name").orElse(metadata.get("provider_name")).getOrElse(name).slugifyWithSlash.replaceAll("-+", "_")
  def getImageModelClient()(using env: Env): Option[ImageModelClient] = {
    val genOptions = config.select("options").select("generation").asOpt[JsObject].getOrElse(Json.obj())
    val editOptions = config.select("options").select("edition").asOpt[JsObject].getOrElse(Json.obj())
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
    val builder = ImageModel.clientBuilders.get(provider.toLowerCase())
    // with targets, the raw client picks one of them for each call: the client of a target is the one of the model,
    // built on the url of the target
    val rawClient = ProviderTargets.of(this) match {
      case targets if targets.isEmpty => builder.flatMap(_.apply(ImageModel.ClientContext(connection, baseUrl, token, timeout, genOptions, editOptions, id, env)))
      case targets => builder.map { build =>
        new TargetsImageModelClient(new TargetsPool[ImageModelClient](this, targets, ProviderTargetsOptions.from(connection), TargetFailures.anyError, { target =>
          build(ImageModel.ClientContext(ProviderTargets.connectionOf(connection, target), target.baseUrl.some, token, timeout, genOptions, editOptions, id, env))
        }))
      }
    }
    rawClient.map(c => ImageModelClientDecorators(this, c, env))
  }
}

object ImageModel {

  final case class ClientContext(connection: JsObject, baseUrl: Option[String], token: String, timeout: Option[FiniteDuration], genOptions: JsObject, editOptions: JsObject, id: String, env: Env)

  // Single source of truth for the image modality: provider id -> client builder.
  // `supportedProviders` (and the providers catalog) is derived from these keys.
  private val explicitBuilders: Map[String, ImageModel.ClientContext => Option[ImageModelClient]] = Map(
    "openai" -> { (c: ClientContext) =>
      import c.*
      val api = new OpenAiApi(baseUrl.getOrElse(OpenAiApi.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "OpenAI", env = env, providerId = id.some)
      val opts = OpenAiImageModelClientOptions.fromJson(genOptions)
      val editOpts = OpenAiImageEditionModelClientOptions.fromJson(editOptions)
      new OpenAiImageModelClient(api, opts, editOpts, id).some
    },
    "gemini" -> { (c: ClientContext) =>
      import c.*
      val api = new OpenAiApi(baseUrl.getOrElse(GeminiApi.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "Gemini", env = env, providerId = id.some)
      val opts = OpenAiImageModelClientOptions.fromJson(genOptions)
      val editOpts = OpenAiImageEditionModelClientOptions.fromJson(editOptions)
      new OpenAiImageModelClient(api, opts, editOpts, id).some
    },
    "cloud-temple" -> { (c: ClientContext) =>
      import c.*
      val api = new OpenAiApi(baseUrl.getOrElse(CloudTemple.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "Cloud Temple", env = env, providerId = id.some)
      val opts = OpenAiImageModelClientOptions.fromJson(genOptions)
      val editOpts = OpenAiImageEditionModelClientOptions.fromJson(editOptions)
      new OpenAiImageModelClient(api, opts, editOpts, id).some
    },
    "x-ai" -> { (c: ClientContext) =>
      import c.*
      val api = new XAiApi(baseUrl.getOrElse(XAiApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      val opts = XAiImageModelClientOptions.fromJson(genOptions)
      new XAiImageModelClient(api, opts, id).some
    },
    "azure-openai" -> { (c: ClientContext) =>
      import c.*
      val resourceName = connection.select("resource_name").as[String]
      val deploymentId = connection.select("deployment_id").as[String]
      val version = connection.select("api_version").asOpt[String].getOrElse("2024-02-01")
      val apikey = connection.select("api_key").asOpt[String]
      val bearer = Some(token).filterNot(_ == "xxx")
      val api = new AzureOpenAiApi(resourceName, deploymentId, version, apikey, bearer, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      val opts = AzureOpenAiImageModelClientOptions.fromJson(genOptions)
      new AzureOpenAiImageModelClient(api, opts, id).some
    },
    "luma" -> { (c: ClientContext) =>
      import c.*
      val api = new LumaApi(baseUrl.getOrElse(LumaApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      val opts = LumaImageModelClientOptions.fromJson(genOptions)
      new LumaImageModelClient(api, opts, id).some
    },
    "leonardo-ai" -> { (c: ClientContext) =>
      import c.*
      val api = new LeonardoAIApi(baseUrl.getOrElse(LeonardoAIApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      val opts = LeonardoAIImagesGenModelClientOptions.fromJson(genOptions)
      new LeonardoAIImageModelClient(api, opts, id).some
    },
    "hive" -> { (c: ClientContext) =>
      import c.*
      val api = new HiveApi(baseUrl.getOrElse(HiveApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      val opts = HiveImageModelClientOptions.fromJson(genOptions)
      new HiveImageModelClient(api, opts, id).some
    },
    "arkane-cloud" -> { (c: ClientContext) =>
      import c.*
      val api = new OpenAiApi(baseUrl.getOrElse(ArkaneCloudApi.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "Arkane Cloud", env = env, providerId = id.some)
      val opts = ArkaneCloudImageModelClientOptions.fromJson(genOptions)
      new ArkaneCloudImageModelClient(api, opts, id).some
    },
    "openrouter" -> { (c: ClientContext) =>
      import c.*
      val api = new OpenRouterApi(baseUrl.getOrElse(OpenRouterApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      val opts = OpenRouterImageModelClientOptions.fromJson(genOptions)
      val editOpts = OpenRouterImageModelClientOptions.fromJson(editOptions)
      new OpenRouterImageModelClient(api, opts, editOpts, id).some
    },
    "openai-compatible" -> { (c: ClientContext) =>
      import c.*
      // generic OpenAI-compatible image endpoint: base url, display name, headers and param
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
      val opts = OpenAiImageModelClientOptions.fromJson(genOptions)
      val editOpts = OpenAiImageEditionModelClientOptions.fromJson(editOptions)
      new OpenAiImageModelClient(api, opts, editOpts, id).some
    },
    "ovh-ai-endpoints" -> { (c: ClientContext) =>
      import c.*
      // OVH AI Endpoints images go through their unified OpenAI-compatible API
      val api = new OpenAiApi(baseUrl.getOrElse(OVHAiEndpointsApi.unifiedUrl), token, timeout.getOrElse(3.minutes), providerName = "OVH", env = env, providerId = id.some)
      val opts = OpenAiImageModelClientOptions.fromJson(genOptions)
      val editOpts = OpenAiImageEditionModelClientOptions.fromJson(editOptions)
      new OpenAiImageModelClient(api, opts, editOpts, id).some
    },
  )

  // OpenAI-like providers documenting an OpenAI-shaped `/images/generations` endpoint
  private val likeBuilders: Map[String, ImageModel.ClientContext => Option[ImageModelClient]] =
    OpenAiLikeProviders.all.filter(_.supportsImages).map { provDef =>
      provDef.id -> { (c: ClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(provDef.baseUrl), token, timeout.getOrElse(3.minutes), providerName = provDef.name, env = env, providerId = id.some, headers = provDef.headers)
        val opts = OpenAiImageModelClientOptions.fromJson(genOptions)
        val editOpts = OpenAiImageEditionModelClientOptions.fromJson(editOptions)
        new OpenAiImageModelClient(api, opts, editOpts, id).some
      }
    }.toMap

  val clientBuilders: Map[String, ImageModel.ClientContext => Option[ImageModelClient]] = likeBuilders ++ explicitBuilders

  val supportedProviders: Set[String] = clientBuilders.keySet

  val format = new Format[ImageModel] {
    override def writes(o: ImageModel): JsValue             = o.location.jsonWithKey ++ Json.obj(
      "id"               -> o.id,
      "name"             -> o.name,
      "description"      -> o.description,
      "metadata"         -> o.metadata,
      "tags"             -> JsArray(o.tags.map(JsString.apply)),
      "provider"         -> o.provider,
      "config"           -> o.config,
      "models"           -> o.models.json
    ) ++ o.pushedState.map(p => Json.obj("pushed_state" -> p.json)).getOrElse(Json.obj())
    override def reads(json: JsValue): JsResult[ImageModel] = Try {
      ImageModel(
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
      case Failure(ex)    => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
  def resource(env: Env, datastores: AiGatewayExtensionDatastores, states: AiGatewayExtensionState): Resource = {
    Resource(
      "ImageModel",
      "image-models",
      "image-model",
      "ai-gateway.extensions.cloud-apim.com",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithStateAndWriteValidation[ImageModel](
        format = ImageModel.format,
        clazz = classOf[ImageModel],
        keyf = id => datastores.imageModelsDataStore.key(id),
        extractIdf = c => datastores.imageModelsDataStore.extractId(c),
        extractIdJsonf = json => json.select("id").asString,
        idFieldNamef = () => "id",
        tmpl = (_, p, _) => {
          p.get("kind").map(_.toLowerCase()) match {
            case Some("openai") => ImageModel(
              id = IdGenerator.namedId("image-model", env),
              name = "OpenAI gpt-image-1",
              description = "An OpenAI images generation model",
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
                  "generation" -> (
                    "model" -> "gpt-image-1"
                  ),
                  "edition" -> (
                    "model" -> "gpt-image-1"
                    )
                )
              ),
            ).json
            case Some("x-ai") => ImageModel(
              id = IdGenerator.namedId("image-model", env),
              name = "X-AI",
              description = "X-AI Images generation model",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "x-ai",
              config = Json.obj(
                "connection" -> Json.obj(
                  "base_url" -> XAiApi.baseUrl,
                  "token" -> "xxxxx",
                  "timeout" -> 3.minutes.toMillis,
                ),
                "options" -> Json.obj(
                  "model" -> "grok-2-image"
                )
              ),
            ).json
            case _ => ImageModel(
              id = IdGenerator.namedId("image-model", env),
              name = "Local images generation model",
              description = "A Local images generation model",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "local-images-gen-model",
              config = Json.obj(),
            ).json
          }
        },
        canRead = true,
        canCreate = true,
        canUpdate = true,
        canDelete = true,
        canBulk = true,
        stateAll = () => states.allImageModels(),
        stateOne = id => states.imageModel(id),
        stateUpdate = values => states.updateImageModels(values),
        // what the call path reads leniently is refused here: a target without url, a kind that has no base url...
        writeValidator = (entity, body, _, _, _, _, _) => ProviderTargets.validateWrite(entity, body) match {
          case Left(error) => Json.obj("error" -> error, "http_status_code" -> 400).leftf
          case Right(_) => entity.rightf
        },
      )
    )
  }
}

trait ImageModelsDataStore extends BasicStore[ImageModel]

class KvImageModelsDataStore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env)
  extends ImageModelsDataStore
    with RedisLikeStore[ImageModel] {
  override def fmt: Format[ImageModel]                  = ImageModel.format
  override def redisLike(using env: Env): RedisLike = redisCli
  override def key(id: String): String                 = s"${_env.storageRoot}:extensions:${extensionId.cleanup}:imagemodels:$id"
  override def extractId(value: ImageModel): String    = value.id
}
