package com.cloud.apim.otoroshi.extensions.aigateway.entities

import com.cloud.apim.otoroshi.extensions.aigateway.EmbeddingModelClient
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{CircuitBreakerSettings, EmbeddingModelClientDecorators}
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

case class EmbeddingModel(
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
  override def internalId: String               = id
  override def json: JsValue                    = EmbeddingModel.format.writes(this)
  lazy val connection: JsObject                 = config.select("connection").asOpt[JsObject].getOrElse(Json.obj())
  override def modelEntityType: ModelEntityType = ModelEntityTypes.Embedding
  override def targetsCircuitBreaker: CircuitBreakerSettings = CircuitBreakerSettings.fromTargetsOptions(connection)
  def healthcheckSettings: ProviderHealthcheck = healthcheck.getOrElse(ProviderHealthcheck.disabled)
  override def theName: String                  = name
  override def theDescription: String           = description
  override def theTags: Seq[String]             = tags
  override def theMetadata: Map[String, String] = metadata
  def slugName: String = metadata.get("endpoint_name").orElse(metadata.get("provider_name")).getOrElse(name).slugifyWithSlash.replaceAll("-+", "_")
  /** The same embedding model using `model` instead of its default model, when a model is given (set in its options). */
  def withModel(model: Option[String]): EmbeddingModel = model.map(_.trim).filter(_.nonEmpty) match {
    case None    => this
    case Some(m) => copy(config = config ++ Json.obj("options" -> (config.select("options").asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj("model" -> m))))
  }

  def getEmbeddingModelClient()(using env: Env): Option[EmbeddingModelClient] = {
    getRawEmbeddingModelClient().map(c => EmbeddingModelClientDecorators(this, c, env))
  }

  /** the client of the model without any decorator: what the health check probes, outside budgets, audit and caches */
  def getRawEmbeddingModelClient()(using env: Env): Option[EmbeddingModelClient] = {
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
    val builder = EmbeddingModel.clientBuilders.get(provider.toLowerCase())
    // with targets, the raw client picks one of them for each call: the client of a target is the one of the model,
    // built on the url of the target
    val rawClient = ProviderTargets.of(this) match {
      case targets if targets.isEmpty => builder.flatMap(_.apply(EmbeddingModel.ClientContext(connection, baseUrl, token, timeout, options, id, env)))
      case targets => builder.map { build =>
        new TargetsEmbeddingModelClient(new TargetsPool[EmbeddingModelClient](this, targets, ProviderTargetsOptions.from(connection), TargetFailures.anyError, { target =>
          build(EmbeddingModel.ClientContext(ProviderTargets.connectionOf(connection, target), target.baseUrl.some, token, timeout, options, id, env))
        }))
      }
    }
    rawClient
  }
}

object EmbeddingModel {

  final case class ClientContext(connection: JsObject, baseUrl: Option[String], token: String, timeout: Option[FiniteDuration], options: JsObject, id: String, env: Env)

  // Single source of truth for the embedding modality: provider id -> client builder.
  // `supportedProviders` (and the providers catalog) is derived from these keys. The OpenAI-like
  // providers that advertise `supportsEmbeddings` are added automatically, so adding such a
  // provider in OpenAiLikeProviders is enough.
  val clientBuilders: Map[String, EmbeddingModel.ClientContext => Option[EmbeddingModelClient]] = {
    val explicit: Map[String, EmbeddingModel.ClientContext => Option[EmbeddingModelClient]] = Map(
      "openai" -> { (c: ClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(OpenAiApi.baseUrl), token, timeout.getOrElse(30.seconds), providerName = "OpenAI", env = env, providerId = id.some)
        val opts = OpenAiEmbeddingModelClientOptions.fromJson(options)
        new OpenAiEmbeddingModelClient(api, opts, id).some
      },
      "azure-openai" -> { (c: ClientContext) =>
        import c.*
        val resourceName = connection.select("resource_name").as[String]
        val deploymentId = connection.select("deployment_id").as[String]
        val version = connection.select("api_version").asOpt[String].getOrElse("v1")
        val apikey = connection.select("api_key").asOpt[String]
        val bearer = Some(token).filterNot(_ == "xxx")
        if (version == "v1") {
          val api = new OpenAiApi(baseUrl.getOrElse("https://<aoairesource>.openai.azure.com/openai/v1"), token, timeout.getOrElse(30.seconds), providerName = "Azure-OpenAI", env = env, providerId = id.some)
          val opts = OpenAiEmbeddingModelClientOptions.fromJson(options)
          new OpenAiEmbeddingModelClient(api, opts, id).some
        } else {
          val api = new AzureOpenAiApi(resourceName, deploymentId, version, apikey, bearer, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
          new AzureOpenAiEmbeddingModelClient(api, options, id).some
        }
      },
      "azure-ai-foundry" -> { (c: ClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(AzureAiFoundry.baseUrl), token, timeout.getOrElse(30.seconds), providerName = "Azure AI Foundry", env = env, providerId = id.some)
        val opts = OpenAiEmbeddingModelClientOptions.fromJson(options)
        new OpenAiEmbeddingModelClient(api, opts, id).some
      },
      "scaleway" -> { (c: ClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(ScalewayApi.baseUrl), token, timeout.getOrElse(10.seconds), providerName = "Scaleway", env = env, providerId = id.some)
        val opts = OpenAiEmbeddingModelClientOptions.fromJson(options)
        new OpenAiEmbeddingModelClient(api, opts, id).some
      },
      "cloud-temple" -> { (c: ClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(CloudTemple.baseUrl), token, timeout.getOrElse(10.seconds), providerName = "Cloud Temple", env = env, providerId = id.some)
        val opts = OpenAiEmbeddingModelClientOptions.fromJson(options)
        new OpenAiEmbeddingModelClient(api, opts, id).some
      },
      "gemini" -> { (c: ClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(GeminiApi.baseUrl), token, timeout.getOrElse(10.seconds), providerName = "gemini", env = env, providerId = id.some)
        val opts = OpenAiEmbeddingModelClientOptions.fromJson(options)
        new OpenAiEmbeddingModelClient(api, opts, id).some
      },
      "huggingface" -> { (c: ClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(HuggingfaceApi.baseUrl), token, timeout.getOrElse(10.seconds), providerName = "huggingface", env = env, providerId = id.some)
        val opts = OpenAiEmbeddingModelClientOptions.fromJson(options)
        new OpenAiEmbeddingModelClient(api, opts, id).some
      },
      "mistral" -> { (c: ClientContext) =>
        import c.*
        val api = new MistralAiApi(baseUrl.getOrElse(OpenAiApi.baseUrl), token, timeout.getOrElse(30.seconds), env = env, providerId = id.some)
        val opts = MistralAiEmbeddingModelClientOptions.fromJson(options)
        new MistralAiEmbeddingModelClient(api, opts, id).some
      },
      "ollama" -> { (c: ClientContext) =>
        import c.*
        val api = new OllamaAiApi(baseUrl.getOrElse(OllamaAiApi.baseUrl), token.some.filterNot(_ == "xxx"), timeout.getOrElse(10.seconds), env = env, providerId = id.some)
        val opts = OllamaEmbeddingModelClientOptions.fromJson(options)
        new OllamaEmbeddingModelClient(api, opts, id).some
      },
      "ollama-openai" -> { (c: ClientContext) =>
        import c.*
        // the OpenAI compatibility layer of Ollama serves `/v1/embeddings` for any pulled embedding model
        val api = new OpenAiApi(baseUrl.getOrElse(OllamaAiApi.baseUrlOAI), token, timeout.getOrElse(30.seconds), providerName = "Ollama", env = env, providerId = id.some)
        val opts = OpenAiEmbeddingModelClientOptions.fromJson(options)
        new OpenAiEmbeddingModelClient(api, opts, id).some
      },
      "x-ai" -> { (c: ClientContext) =>
        import c.*
        val api = new XAiApi(baseUrl.getOrElse(XAiApi.baseUrl), token, timeout.getOrElse(10.seconds), env = env, providerId = id.some)
        val opts = XAiEmbeddingModelClientOptions.fromJson(options)
        new XAiEmbeddingModelClient(api, opts, id).some
      },
      "cohere" -> { (c: ClientContext) =>
        import c.*
        val api = new CohereAiApi(baseUrl.getOrElse(CohereAiApi.baseUrl), token, timeout.getOrElse(10.seconds), env = env, providerId = id.some)
        val opts = CohereAiEmbeddingModelClientOptions.fromJson(options)
        new CohereAiEmbeddingModelClient(api, opts, id).some
      },
      "openai-compatible" -> { (c: ClientContext) =>
        import c.*
        // generic OpenAI-compatible embedding endpoint: base url, display name, headers and param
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
          timeout = timeout.getOrElse(30.seconds),
          providerName = providerName,
          env = env,
          providerId = id.some,
          param_mappings = paramMappings,
          headers = customHeaders,
          additional_body_params = additionalBodyParams,
        )
        val opts = OpenAiEmbeddingModelClientOptions.fromJson(options)
        new OpenAiEmbeddingModelClient(api, opts, id).some
      },
      "ovh-ai-endpoints" -> { (c: ClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(OVHAiEndpointsApi.unifiedUrl), token, timeout.getOrElse(10.seconds), providerName = "OVH", env = env, providerId = id.some)
        val opts = OpenAiEmbeddingModelClientOptions.fromJson(options)
        new OpenAiEmbeddingModelClient(api, opts, id).some
      },
      "all-minilm-l6-v2" -> { (c: ClientContext) =>
        import c.*
        new AllMiniLmL6V2EmbeddingModelClient(options, id).some
      },
    )
    val likes: Map[String, EmbeddingModel.ClientContext => Option[EmbeddingModelClient]] =
      OpenAiLikeProviders.all.filter(_.supportsEmbeddings).map { provDef =>
        provDef.id -> { (c: ClientContext) =>
          import c.*
          val api = new OpenAiApi(
            _baseUrl = baseUrl.getOrElse(provDef.baseUrl),
            token = token,
            timeout = timeout.getOrElse(3.minutes),
            providerName = provDef.name,
            env = env,
            providerId = id.some,
            headers = provDef.headers,
          )
          val opts = OpenAiEmbeddingModelClientOptions.fromJson(options)
          new OpenAiEmbeddingModelClient(api, opts, id).some
        }
      }.toMap
    likes ++ explicit
  }

  val supportedProviders: Set[String] = clientBuilders.keySet

  val format = new Format[EmbeddingModel] {
    override def writes(o: EmbeddingModel): JsValue             = o.location.jsonWithKey ++ Json.obj(
      "id"               -> o.id,
      "name"             -> o.name,
      "description"      -> o.description,
      "metadata"         -> o.metadata,
      "tags"             -> JsArray(o.tags.map(JsString.apply)),
      "provider"         -> o.provider,
      "config"           -> o.config,
      "models"           -> o.models.json
    ) ++ o.pushedState.map(p => Json.obj("pushed_state" -> p.json)).getOrElse(Json.obj()) ++
      o.healthcheck.map(h => Json.obj("healthcheck" -> h.json)).getOrElse(Json.obj())
    override def reads(json: JsValue): JsResult[EmbeddingModel] = Try {
      EmbeddingModel(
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
      case Failure(ex)    => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
  def resource(env: Env, datastores: AiGatewayExtensionDatastores, states: AiGatewayExtensionState): Resource = {
    Resource(
      "EmbeddingModel",
      "embedding-models",
      "embedding-model",
      "ai-gateway.extensions.cloud-apim.com",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithStateAndWriteValidation[EmbeddingModel](
        format = EmbeddingModel.format ,
        clazz = classOf[EmbeddingModel],
        keyf = id => datastores.embeddingModelsDataStore.key(id),
        extractIdf = c => datastores.embeddingModelsDataStore.extractId(c),
        extractIdJsonf = json => json.select("id").asString,
        idFieldNamef = () => "id",
        tmpl = (_, p, _) => {
          p.get("kind").map(_.toLowerCase()) match {
            case Some("openai") => EmbeddingModel(
              id = IdGenerator.namedId("embedding-model", env),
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
            case Some("ollama") => EmbeddingModel(
              id = IdGenerator.namedId("embedding-model", env),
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
            case _ => EmbeddingModel(
              id = IdGenerator.namedId("embedding-model", env),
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
        stateAll = () => states.allEmbeddingModels(),
        stateOne = id => states.embeddingModel(id),
        stateUpdate = values => states.updateEmbeddingModels(values),
        // what the call path reads leniently is refused here: a target without url, a kind that has no base url...
        writeValidator = (entity, body, _, _, _, _, _) => ProviderTargets.validateWrite(entity, body) match {
          case Left(error) => Json.obj("error" -> error, "http_status_code" -> 400).leftf
          case Right(_) => entity.rightf
        },
      )
    )
  }
}

trait EmbeddingModelsDataStore extends BasicStore[EmbeddingModel]

class KvEmbeddingModelsDataStore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env)
  extends EmbeddingModelsDataStore
    with RedisLikeStore[EmbeddingModel] {
  override def fmt: Format[EmbeddingModel]                  = EmbeddingModel.format
  override def redisLike(using env: Env): RedisLike = redisCli
  override def key(id: String): String                 = s"${_env.storageRoot}:extensions:${extensionId.cleanup}:embmods:$id"
  override def extractId(value: EmbeddingModel): String    = value.id
}
