package com.cloud.apim.otoroshi.extensions.aigateway.entities

import com.cloud.apim.otoroshi.extensions.aigateway.AudioModelClient
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{CircuitBreakerSettings, AudioModelClientDecorators}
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

case class AudioModel(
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

  override def json: JsValue = AudioModel.format.writes(this)
  lazy val connection: JsObject = config.select("connection").asOpt[JsObject].getOrElse(Json.obj())
  override def modelEntityType: ModelEntityType = ModelEntityTypes.Audio
  override def targetsCircuitBreaker: CircuitBreakerSettings = CircuitBreakerSettings.fromTargetsOptions(connection)

  override def theName: String = name

  override def theDescription: String = description

  override def theTags: Seq[String] = tags

  override def theMetadata: Map[String, String] = metadata

  def slugName: String = metadata.get("endpoint_name").orElse(metadata.get("provider_name")).getOrElse(name).slugifyWithSlash.replaceAll("-+", "_")

  def getAudioModelClient()(using env: Env): Option[AudioModelClient] = {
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
    val ttsOptions = config.select("tts").asOpt[JsObject].getOrElse(Json.obj())
    val sttOptions = config.select("stt").asOpt[JsObject].getOrElse(Json.obj())
    val translateOptions = config.select("translate").asOpt[JsObject].getOrElse(Json.obj())
    val builder = AudioModel.clientBuilders.get(provider.toLowerCase())
    // with targets, the raw client picks one of them for each call: the client of a target is the one of the model,
    // built on the url of the target
    val rawClient = ProviderTargets.of(this) match {
      case targets if targets.isEmpty => builder.flatMap(_.apply(AudioModel.ClientContext(connection, baseUrl, token, timeout, ttsOptions, sttOptions, translateOptions, id, env)))
      case targets => builder.map { build =>
        new TargetsAudioModelClient(new TargetsPool[AudioModelClient](this, targets, ProviderTargetsOptions.from(connection), TargetFailures.anyError, { target =>
          build(AudioModel.ClientContext(ProviderTargets.connectionOf(connection, target), target.baseUrl.some, token, timeout, ttsOptions, sttOptions, translateOptions, id, env))
        }))
      }
    }
    rawClient.map(c => AudioModelClientDecorators(this, c, env))
  }
}

object AudioModel {

  final case class ClientContext(connection: JsObject, baseUrl: Option[String], token: String, timeout: Option[FiniteDuration], ttsOptions: JsObject, sttOptions: JsObject, translateOptions: JsObject, id: String, env: Env)

  // Single source of truth for the audio modality: provider id -> client builder.
  // `supportedProviders` (and the providers catalog) is derived from these keys.
  private val explicitBuilders: Map[String, AudioModel.ClientContext => Option[AudioModelClient]] = Map(
    "openai" -> { (c: ClientContext) =>
      import c.*
      val api = new OpenAiApi(baseUrl.getOrElse(OpenAiApi.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "OpenAI", env = env, providerId = id.some)
      val ttsopts = OpenAIAudioModelClientTtsOptions.fromJson(ttsOptions)
      val sttopts = OpenAIAudioModelClientSttOptions.fromJson(sttOptions)
      val transopts = OpenAIAudioModelClientTranslationOptions.fromJson(translateOptions)
      new OpenAIAudioModelClient(api, ttsopts, sttopts, transopts, id).some
    },
    "azure-openai" -> { (c: ClientContext) =>
      import c.*
      val resourceName = connection.select("resource_name").as[String]
      val deploymentId = connection.select("deployment_id").as[String]
      val version = connection.select("api_version").asOpt[String].getOrElse("v1")
      val apikey = connection.select("api_key").asOpt[String]
      val bearer = Some(token).filterNot(_ == "xxx")
      val ttsopts = OpenAIAudioModelClientTtsOptions.fromJson(ttsOptions)
      val sttopts = OpenAIAudioModelClientSttOptions.fromJson(sttOptions)
      val transopts = OpenAIAudioModelClientTranslationOptions.fromJson(translateOptions)
      if (version == "v1") {
        val api = new OpenAiApi(baseUrl.getOrElse("https://<aoairesource>.openai.azure.com/openai/v1"), token, timeout.getOrElse(30.seconds), providerName = "Azure-OpenAI", env = env, providerId = id.some)
        new OpenAIAudioModelClient(api, ttsopts, sttopts, transopts, id).some
      } else {
        val api = new AzureOpenAiApi(resourceName, deploymentId, version, apikey, bearer, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
        new AzureOpenAIAudioModelClient(api, ttsopts, sttopts, transopts, id).some
      }
    },
    "cloud-temple" -> { (c: ClientContext) =>
      import c.*
      val api = new OpenAiApi(baseUrl.getOrElse(CloudTemple.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "Cloud Temple", env = env, providerId = id.some)
      val ttsopts = OpenAIAudioModelClientTtsOptions.fromJson(ttsOptions)
      val sttopts = OpenAIAudioModelClientSttOptions.fromJson(sttOptions)
      val transopts = OpenAIAudioModelClientTranslationOptions.fromJson(translateOptions)
      new OpenAIAudioModelClient(api, ttsopts, sttopts, transopts, id).some
    },
    "groq" -> { (c: ClientContext) =>
      import c.*
      val api = new GroqApi(baseUrl.getOrElse(GroqApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      val ttsopts = GroqAudioModelClientTtsOptions.fromJson(ttsOptions)
      val sttopts = GroqAudioModelClientSttOptions.fromJson(sttOptions)
      val transopts = GroqAudioModelClientTranslationOptions.fromJson(translateOptions)
      new GroqAudioModelClient(api, ttsopts, sttopts, transopts, id).some
    },
    "elevenlabs" -> { (c: ClientContext) =>
      import c.*
      val api = new ElevenLabsApi(baseUrl.getOrElse(ElevenLabsApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      val ttsopts = ElevenLabsAudioModelClientTtsOptions.fromJson(ttsOptions)
      val sttopts = ElevenLabsAudioModelClientSttOptions.fromJson(sttOptions)
      new ElevenLabsAudioModelClient(api, ttsopts, sttopts, id).some
    },
    "mistral" -> { (c: ClientContext) =>
      import c.*
      val api = new MistralAiApi(baseUrl.getOrElse(MistralAiApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      val sttopts = MistralAiAudioModelClientSttOptions.fromJson(sttOptions)
      new MistralAIAudioModelClient(api, sttopts, id).some
    },
    "alphaedge" -> { (c: ClientContext) =>
      import c.*
      val api = new AlphaEdgeApi(baseUrl.getOrElse(AlphaEdgeApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      val sttopts = AlphaEdgeAudioModelClientSttOptions.fromJson(sttOptions)
      new AlphaEdgeAudioModelClient(api, sttopts, id).some
    },
    "openrouter" -> { (c: ClientContext) =>
      import c.*
      val api = new OpenRouterApi(baseUrl.getOrElse(OpenRouterApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
      val ttsopts = OpenRouterAudioModelClientTtsOptions.fromJson(ttsOptions)
      val sttopts = OpenRouterAudioModelClientSttOptions.fromJson(sttOptions)
      new OpenRouterAudioModelClient(api, ttsopts, sttopts, id).some
    },
    "openai-compatible" -> { (c: ClientContext) =>
      import c.*
      // generic OpenAI-compatible audio endpoint: base url, display name, headers and param
      // mappings are all driven by the connection config (dynamic name). TTS/STT/Translation are
      // enabled according to the configured options.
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
      val ttsopts = OpenAIAudioModelClientTtsOptions.fromJson(ttsOptions)
      val sttopts = OpenAIAudioModelClientSttOptions.fromJson(sttOptions)
      val transopts = OpenAIAudioModelClientTranslationOptions.fromJson(translateOptions)
      new OpenAIAudioModelClient(api, ttsopts, sttopts, transopts, id).some
    },
    "scaleway" -> { (c: ClientContext) =>
      import c.*
      // Scaleway Generative APIs: transcription (speech-to-text) only, OpenAI-shaped
      transcriptionOnly(new OpenAiApi(baseUrl.getOrElse(ScalewayApi.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "Scaleway", env = env, providerId = id.some), c)
    },
    "cohere" -> { (c: ClientContext) =>
      import c.*
      // Cohere compatibility API: transcription (speech-to-text) only, the `language` option is required
      transcriptionOnly(new OpenAiApi(baseUrl.getOrElse("https://api.cohere.ai/compatibility/v1"), token, timeout.getOrElse(3.minutes), providerName = "Cohere", env = env, providerId = id.some), c)
    },
    "ovh-ai-endpoints" -> { (c: ClientContext) =>
      import c.*
      // OVH AI Endpoints audio: transcription (speech-to-text) only, through their unified
      // OpenAI-compatible API. TTS and translation are forced off.
      val api = new OpenAiApi(baseUrl.getOrElse(OVHAiEndpointsApi.unifiedUrl), token, timeout.getOrElse(3.minutes), providerName = "OVH", env = env, providerId = id.some)
      val ttsopts = OpenAIAudioModelClientTtsOptions.fromJson(ttsOptions ++ Json.obj("enabled" -> false))
      val sttopts = OpenAIAudioModelClientSttOptions.fromJson(sttOptions)
      val transopts = OpenAIAudioModelClientTranslationOptions.fromJson(translateOptions ++ Json.obj("enabled" -> false))
      new OpenAIAudioModelClient(api, ttsopts, sttopts, transopts, id).some
    },
  )

  private def withModes(api: OpenAiApi, c: ClientContext, tts: Boolean, stt: Boolean): Option[AudioModelClient] = {
    val ttsopts = OpenAIAudioModelClientTtsOptions.fromJson(if (tts) c.ttsOptions else c.ttsOptions ++ Json.obj("enabled" -> false))
    val sttopts = OpenAIAudioModelClientSttOptions.fromJson(if (stt) c.sttOptions else c.sttOptions ++ Json.obj("enabled" -> false))
    val transopts = OpenAIAudioModelClientTranslationOptions.fromJson(c.translateOptions ++ Json.obj("enabled" -> false))
    new OpenAIAudioModelClient(api, ttsopts, sttopts, transopts, c.id).some
  }

  private def transcriptionOnly(api: OpenAiApi, c: ClientContext): Option[AudioModelClient] = withModes(api, c, tts = false, stt = true)

  // OpenAI-like providers documenting OpenAI-shaped `/audio/transcriptions` and/or `/audio/speech` endpoints
  private val likeBuilders: Map[String, AudioModel.ClientContext => Option[AudioModelClient]] =
    OpenAiLikeProviders.all.filter(d => d.supportsSpeechToText || d.supportsTextToSpeech).map { provDef =>
      provDef.id -> { (c: ClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(provDef.baseUrl), token, timeout.getOrElse(3.minutes), providerName = provDef.name, env = env, providerId = id.some, headers = provDef.headers)
        withModes(api, c, tts = provDef.supportsTextToSpeech, stt = provDef.supportsSpeechToText)
      }
    }.toMap

  val clientBuilders: Map[String, AudioModel.ClientContext => Option[AudioModelClient]] = likeBuilders ++ explicitBuilders

  val supportedProviders: Set[String] = clientBuilders.keySet

  val format = new Format[AudioModel] {
    override def writes(o: AudioModel): JsValue = o.location.jsonWithKey ++ Json.obj(
      "id" -> o.id,
      "name" -> o.name,
      "description" -> o.description,
      "metadata" -> o.metadata,
      "tags" -> JsArray(o.tags.map(JsString.apply)),
      "provider" -> o.provider,
      "config" -> o.config,
      "models" -> o.models.json
    ) ++ o.pushedState.map(p => Json.obj("pushed_state" -> p.json)).getOrElse(Json.obj())

    override def reads(json: JsValue): JsResult[AudioModel] = Try {
      AudioModel(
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
      "AudioModel",
      "audio-models",
      "audio-model",
      "ai-gateway.extensions.cloud-apim.com",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithStateAndWriteValidation[AudioModel](
        format = AudioModel.format,
        clazz = classOf[AudioModel],
        keyf = id => datastores.AudioModelsDataStore.key(id),
        extractIdf = c => datastores.AudioModelsDataStore.extractId(c),
        extractIdJsonf = json => json.select("id").asString,
        idFieldNamef = () => "id",
        tmpl = (_, p, _) => {
          p.get("kind").map(_.toLowerCase()) match {
            case Some("openai") => AudioModel(
              id = IdGenerator.namedId("audio-model", env),
              name = "OpenAI text-AudioGen-3-small",
              description = "An OpenAI AudioGen model",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "openai",
              config = Json.obj(
                "connection" -> Json.obj(
                  "token" -> "xxxxx",
                  "timeout" -> 3.minutes.toMillis,
                ),
                "options" -> Json.obj(
                  "tts" -> Json.obj(
                    "model" -> "gpt-4o-mini-tts",
                    "response_format" -> "mp3",
                    "speed" -> 1
                  ),
                  "stt" -> {
                    "model" -> "gpt-4o-mini-transcribe"
                  }
                )
              ),
            ).json
            case _ => AudioModel(
              id = IdGenerator.namedId("audio-model", env),
              name = "Local audio model",
              description = "A Local audio model",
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
        stateAll = () => states.allAudioModel(),
        stateOne = id => states.audioModel(id),
        stateUpdate = values => states.updateAudioModel(values),
        // what the call path reads leniently is refused here: a target without url, a kind that has no base url...
        writeValidator = (entity, body, _, _, _, _, _) => ProviderTargets.validateWrite(entity, body) match {
          case Left(error) => Json.obj("error" -> error, "http_status_code" -> 400).leftf
          case Right(_) => entity.rightf
        },
      )
    )
  }
}

trait AudioModelsDataStore extends BasicStore[AudioModel]

class KvAudioModelsDataStore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env)
  extends AudioModelsDataStore
    with RedisLikeStore[AudioModel] {
  override def fmt: Format[AudioModel] = AudioModel.format

  override def redisLike(using env: Env): RedisLike = redisCli

  override def key(id: String): String = s"${_env.storageRoot}:extensions:${extensionId.cleanup}:audiomodels:$id"

  override def extractId(value: AudioModel): String = value.id
}
