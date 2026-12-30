package com.cloud.apim.otoroshi.extensions.aigateway.entities

import com.cloud.apim.otoroshi.extensions.aigateway.ChatClient
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{ChatClientDecorators, CircuitBreakerSettings, Guardrails, GuardrailsStream, LoadBalancerChatClient, OtoroshiRouterChatClient}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.*
import otoroshi.api.{GenericResourceAccessApiWithStateAndWriteValidation, Resource, ResourceVersion}
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.extensions.AdminExtensionId
import otoroshi.security.IdGenerator
import otoroshi.storage.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.{AiExtension, AiGatewayExtensionDatastores, AiGatewayExtensionState}
import play.api.libs.json.*

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

case class RegexValidationSettings(
  allow: Seq[String] = Seq.empty,
  deny: Seq[String] = Seq.empty,
)

case class LlmValidationSettings(
  provider: Option[String] = None,
  prompt: Option[String] = None,
  // the model of the validation provider to use, its default model when empty
  model: Option[String] = None,
) {
  def json: JsValue = LlmValidationSettings.format.writes(this)
}

object LlmValidationSettings {

  /**
   * The chat client of a llm validation (guardrails). The guarded provider can judge its own messages with another
   * of its models: it is then used without its guardrails, so the validation call does not run them again.
   */
  def client(ref: String, settings: LlmValidationSettings, guarded: Option[AiProvider])(using env: Env): Option[ChatClient] = {
    env.adminExtensions.extension[AiExtension]
      .flatMap(_.states.provider(ref))
      .map(p => if (guarded.exists(_.id == p.id)) p.copy(guardrails = Guardrails.empty) else p)
      .flatMap(_.withModel(settings.model).getChatClient())
  }

  val format = new Format[LlmValidationSettings] {
    override def reads(json: JsValue): JsResult[LlmValidationSettings] = Try {
      LlmValidationSettings(
        provider = (json \ "provider").asOpt[String],
        prompt = (json \ "prompt").asOpt[String],
        model = (json \ "model").asOpt[String].map(_.trim).filter(_.nonEmpty),
      )
    } match {
      case Failure(ex)    => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
    override def writes(o: LlmValidationSettings): JsValue = Json.obj(
      "provider" -> o.provider,
      "prompt" -> o.prompt,
      "model" -> o.model,
    )
  }
}

case class HttpValidationSettings(
  url: Option[String] = None,
  headers: Map[String, String] = Map.empty,
  ttl: FiniteDuration = 5.minutes,
) {
  def json: JsValue = HttpValidationSettings.format.writes(this)
}

object HttpValidationSettings {
  val format = new Format[HttpValidationSettings] {

    override def reads(json: JsValue): JsResult[HttpValidationSettings] = Try {
       HttpValidationSettings(
        url = (json \ "url").asOpt[String],
        headers = (json \ "headers").asOpt[Map[String, String]].getOrElse(Map.empty),
        ttl = (json \ "ttl").asOpt[Long].map(v => FiniteDuration(v, TimeUnit.MILLISECONDS)).getOrElse(5.minutes),
      )
    } match {
      case Failure(ex)    => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }

    override def writes(o: HttpValidationSettings): JsValue = Json.obj(
      "url" -> o.url,
      "headers" -> o.headers,
      "ttl" -> o.ttl.toMillis,
    )
  }
}


case class CacheSettings(
  strategy: String = "none",
  ttl: FiniteDuration = 24.hours,
  score: Double = 0.8,
  redisUrl: Option[String] = None,
  embeddingRef: Option[String] = None,
  // the model of the embedding model entity to use, its default model when empty
  embeddingModel: Option[String] = None,
  // who shares the answers: the callers this expression has the same value for. When empty, all of them, unless the
  // answers depend on who asks (see `CacheScope`)
  caller: Option[String] = None,
)

case class ContextSettings(default: Option[String] = None, contexts: Seq[String] = Seq.empty) {
  def json: JsValue = ContextSettings.format.writes(this)
  def isDefined: Boolean = contexts.nonEmpty || default.nonEmpty
}

object ContextSettings {
  val empty = ContextSettings()
  val format = new Format[ContextSettings] {
    override def reads(json: JsValue): JsResult[ContextSettings] = Try {
      ContextSettings(
        default = json.select("default").asOpt[String].filterNot(_.isBlank),
        contexts = json.select("contexts").asOpt[Seq[String]].getOrElse(Seq.empty),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: ContextSettings): JsValue = Json.obj(
      "default" -> o.default.map(_.json).getOrElse(JsNull).asValue,
      "contexts" -> o.contexts,
    )
  }
}

/**
 * An active probe against the provider, meant to answer one question: does this account still have credit?
 * `/models` cannot answer it - it succeeds on an account at zero - so the probe has to be a real inference
 * call, kept to a single token. It is opt-in per provider because it costs (a fraction of a cent) and makes
 * no sense on a local provider that bills nothing.
 */
case class ProviderHealthcheck(
  enabled: Boolean = false,
  everyMs: Long = 300000L,
  maxTokens: Int = 1,
  prompt: String = "ping",
  // the model the probe calls, the default model of the provider when empty
  model: Option[String] = None,
) {
  def json: JsValue = ProviderHealthcheck.format.writes(this)
}

object ProviderHealthcheck {
  val disabled: ProviderHealthcheck = ProviderHealthcheck()
  val format = new Format[ProviderHealthcheck] {
    override def writes(o: ProviderHealthcheck): JsValue = Json.obj(
      "enabled" -> o.enabled,
      "every" -> o.everyMs,
      "max_tokens" -> o.maxTokens,
      "prompt" -> o.prompt,
      "model" -> o.model.map(JsString.apply).getOrElse(JsNull).asValue,
    )
    override def reads(json: JsValue): JsResult[ProviderHealthcheck] = Try {
      ProviderHealthcheck(
        enabled = json.select("enabled").asOpt[Boolean].getOrElse(false),
        // never let a misconfiguration hammer a provider: one probe per minute at most
        everyMs = json.select("every").asOpt[Long].getOrElse(300000L).max(60000L),
        maxTokens = json.select("max_tokens").asOpt[Int].getOrElse(1).max(1),
        prompt = json.select("prompt").asOptString.getOrElse("ping"),
        model = json.select("model").asOptString.map(_.trim).filter(_.nonEmpty),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
  }
}

case class ModelSettings(
  include: Seq[String] = Seq.empty,
  exclude: Seq[String] = Seq.empty,
  // when true, a model the price grid does not know is neither listed nor callable: the request is
  // refused before it ever reaches the provider, since it could not be billed nor charged to a budget.
  // Kept out of isDefined/isEmpty on purpose: those describe the include/exclude name matching only.
  requireKnownCosts: Boolean = false,
) {
  def json: JsValue = ModelSettings.format.writes(this)
  def isDefined: Boolean = include.nonEmpty || exclude.nonEmpty
  def isEmpty: Boolean = !isDefined
  def matches(model: String): Boolean = matchesAny(Seq(model))
  // `names`: every name the same model can be called with (`model`, `provider/model`, `provider###model`...).
  // A pattern allows the model when it matches one of them, and excludes it the same way
  def matchesAny(names: Seq[String]): Boolean = {
    if (!(include.isEmpty && exclude.isEmpty)) {
      def hit(patterns: Seq[String]): Boolean = names.exists(name => patterns.exists(p => otoroshi.utils.RegexPool.regex(p).matches(name)))
      val canpass    = include.isEmpty || hit(include)
      val cannotpass = exclude.nonEmpty && hit(exclude)
      canpass && !cannotpass
    } else {
      true
    }
  }
}

object ModelSettings {
  val empty = ModelSettings()
  val format = new Format[ModelSettings] {
    override def reads(json: JsValue): JsResult[ModelSettings] = Try {
      ModelSettings(
        exclude = json.select("exclude").asOpt[Seq[String]].getOrElse(Seq.empty),
        include = json.select("include").asOpt[Seq[String]].getOrElse(Seq.empty),
        requireKnownCosts = json.select("require_known_costs").asOpt[Boolean].getOrElse(false),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: ModelSettings): JsValue = Json.obj(
      "include" -> o.include,
      "exclude" -> o.exclude,
      "require_known_costs" -> o.requireKnownCosts,
    )
  }
  def fromEntity(ent: Option[Entity]): Option[ModelSettings] = {
    ent.map { entity =>
      // a blank value restricts nothing, it does not allow only the empty model name
      def patterns(key: String): Seq[String] = entity.theMetadata.get(key).toSeq.flatMap(_.split(",")).map(_.trim).filter(_.nonEmpty)
      val include = patterns("ai_models_include")
      val exclude = patterns("ai_models_exclude")
      ModelSettings(include, exclude)
    }
  }
}

case class AiProvider(
                       location: EntityLocation = EntityLocation.default,
                       id: String,
                       name: String,
                       description: String = "",
                       tags: Seq[String] = Seq.empty,
                       metadata: Map[String, String] = Map.empty,
                       provider: String,
                       connection: JsObject,
                       options: JsObject,
                       providerFallback: Option[String] = None,
                       // the model of the fallback provider to use, its default model when empty
                       providerFallbackModel: Option[String] = None,
                       cache: CacheSettings = CacheSettings(),
                       guardrails: Guardrails = Guardrails.empty,
                       guardrailsFailOnDeny: Boolean = false,
                       // what is done of the streamed answers the guardrails have to judge, see `GuardrailsStream`
                       guardrailsStream: String = GuardrailsStream.Buffer,
                       context: ContextSettings = ContextSettings.empty,
                       models: ModelSettings = ModelSettings.empty,
                       memory: Option[String] = None,
                       healthcheck: ProviderHealthcheck = ProviderHealthcheck.disabled,
                       // whether a monitoring tool may push the state of the provider and of its targets
                       pushedState: Option[PushedStateSettings] = None,
                       // whether a quota used up is remembered until it starts again
                       quotaMemory: Option[QuotaMemorySettings] = None,
                     ) extends EntityLocationSupport with ModelEntity {
  override def quotaExhausted(model: Option[String], now: Long): Boolean = QuotaMemory.exhausted(this, model, now).isDefined
  override def internalId: String               = id
  override def json: JsValue                    = AiProvider.format.writes(this)
  override def modelEntityType: ModelEntityType = ModelEntityTypes.Text
  override def targetsCircuitBreaker: CircuitBreakerSettings = CircuitBreakerSettings.fromProvider(this)
  override def theName: String                  = name
  override def theDescription: String           = description
  override def theTags: Seq[String]             = tags
  override def theMetadata: Map[String, String] = metadata
  lazy val isOtoroshiAssistant: Boolean = metadata.get("otoroshi_assistant").contains("true")
  def computedName: String = metadata.get("endpoint_name").orElse(metadata.get("provider_name")).getOrElse(name)
  def slugName: String = metadata.get("endpoint_name").orElse(metadata.get("provider_name")).getOrElse(name).slugifyWithSlash.replaceAll("-+", "_")
  /**
   * The same provider serving `model` instead of its default one, when a model is given. Everything that
   * references a provider to call it for its own needs (guardrails, fallbacks, routers, plugins...) can also
   * name the model to use, and goes through here. The model is set in the options, so it applies even when
   * the provider does not allow the call body to override its config.
   */
  def withModel(model: Option[String]): AiProvider = model.map(_.trim).filter(_.nonEmpty) match {
    case None    => this
    case Some(m) => copy(options = options ++ Json.obj("model" -> m))
  }

  def getChatClient()(using env: Env): Option[ChatClient] = {
    val _token = connection.select("token").asOpt[String].getOrElse("xxx")
    val token = if (_token.contains(",")) {
      val parts = _token.split(",").map(_.trim)
      val index = AiProvider.tokenCounter.incrementAndGet() % (if (parts.nonEmpty) parts.length else 1)
      parts(index)
    } else {
      _token
    }
    buildRawChatClient(token).map(c => ChatClientDecorators(this, c, env))
  }

  /**
   * The provider client without any decorator. Used by the healthcheck probe, which must not go through
   * guardrails, budgets or auditing - and above all not through the caches, since a cached answer would
   * report a healthy provider while the account is empty.
   */
  def getRawChatClient()(using env: Env): Option[ChatClient] = {
    val _token = connection.select("token").asOpt[String].getOrElse("xxx")
    val token = if (_token.contains(",")) _token.split(",").map(_.trim).head else _token
    buildRawChatClient(token)
  }

  // With targets (`connection.targets`, or a `base_url` holding several urls), the raw client picks one of them for
  // each call: the client of a target is the one of the provider, built on the url of the target
  private def buildRawChatClient(token: String)(using env: Env): Option[ChatClient] = {
    val timeout = connection.select("timeout").asOpt[Long].map(FiniteDuration(_, TimeUnit.MILLISECONDS))
    val builder = AiProvider.chatClientBuilders.get(provider.toLowerCase())
    ProviderTargets.of(this) match {
      case targets if targets.isEmpty =>
        val baseUrl = connection.select("base_url").orElse(connection.select("base_domain")).asOpt[String]
        builder.flatMap(_.apply(AiProvider.ChatClientContext(this, baseUrl, token, timeout, options, connection, id, env)))
      case targets => builder.map { build =>
        new TargetsChatClient(this, targets, ProviderTargetsOptions.from(connection), { target =>
          val targetConnection = ProviderTargets.connectionOf(connection, target)
          build(AiProvider.ChatClientContext(copy(connection = targetConnection), target.baseUrl.some, token, timeout, options, targetConnection, id, env))
        })
      }
    }
  }
}

object AiProvider {
  val tokenCounter = new AtomicInteger(0)

  final case class ChatClientContext(self: AiProvider, baseUrl: Option[String], token: String, timeout: Option[FiniteDuration], options: JsObject, connection: JsObject, id: String, env: Env)

  // Single source of truth for the chat/text modality: provider id -> client builder.
  // `supportedProviders` (and the providers catalog) is derived from these keys. All OpenAI-like
  // providers are added automatically, so registering one in OpenAiLikeProviders is enough.
  val chatClientBuilders: Map[String, AiProvider.ChatClientContext => Option[ChatClient]] = {
    val explicit: Map[String, AiProvider.ChatClientContext => Option[ChatClient]] = Map(
      "openai" -> { (c: ChatClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(OpenAiApi.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "OpenAI", env = env, providerId = id.some)
        val opts = OpenAiChatClientOptions.fromJson(options)
        new OpenAiChatClient(api, opts, id, "openai").some
      },
      "openai-compatible" -> { (c: ChatClientContext) =>
        import c.*
        val supportsCompletion = connection.select("supports_completion").asOptBoolean.getOrElse(true)
        val paramMappings = connection.select("param_mappings").asOpt[Map[String, String]].getOrElse(Map.empty)
        val customHeaders = connection.select("headers").asOpt[Map[String, String]].getOrElse(Map("Authorization" -> "Bearer {api_key}"))
        val additionalBodyParams = connection.select("additional_body_params").asOpt[JsObject].getOrElse(Json.obj())
        val api = new OpenAiApi(
          _baseUrl = baseUrl.getOrElse(OpenAiApi.baseUrl),
          token = token,
          timeout = timeout.getOrElse(3.minutes),
          providerName = "OpenAI Compatible",
          env = env,
          providerId = id.some,
          supportsTools = connection.select("supports_tools").asOptBoolean.getOrElse(true),
          supportsStreaming = connection.select("supports_streaming").asOptBoolean.getOrElse(true),
          supportsCompletion = supportsCompletion,
          param_mappings = paramMappings,
          headers = customHeaders,
          additional_body_params = additionalBodyParams,
        )
        val opts = OpenAiChatClientOptions.fromJson(options)
        new OpenAiChatClient(
          api = api,
          options = opts,
          id = id,
          providerName = "openai-compatible",
          modelsPath = connection.select("models_path").asOptString.getOrElse("/models"),
          completion = supportsCompletion,
          accumulateStreamConsumptions = connection.select("acc_stream_consumptions").asOptBoolean.getOrElse(false),
          tokenizePath = connection.select("tokenize_path").asOptString.map(_.trim).filter(_.nonEmpty),
        ).some
      },
      "cloud-temple" -> { (c: ChatClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(CloudTemple.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "Cloud Temple", env = env, providerId = id.some)
        val opts = OpenAiChatClientOptions.fromJson(options)
        new OpenAiChatClient(api, opts, id, "cloud-temple", accumulateStreamConsumptions = false).some
      },
      "scaleway" -> { (c: ChatClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(ScalewayApi.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "Scaleway", env = env, providerId = id.some)
        val opts = OpenAiChatClientOptions.fromJson(options)
        new OpenAiChatClient(api, opts, id, "scaleway", accumulateStreamConsumptions = false).some
      },
      "deepseek" -> { (c: ChatClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(DeepSeekApi.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "Deepseek", env = env, providerId = id.some)
        val opts = OpenAiChatClientOptions.fromJson(options)
        new OpenAiChatClient(api, opts, id, "deepseek", "/models").some
      },
      "x-ai" -> { (c: ChatClientContext) =>
        import c.*
        val api = new XAiApi(baseUrl.getOrElse(XAiApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
        val opts = XAiChatClientOptions.fromJson(options)
        new XAiChatClient(api, opts, id).some
      },
      "ovh-ai-endpoints" -> { (c: ChatClientContext) =>
        import c.*
        val unified = connection.select("unified").asOpt[Boolean].getOrElse(true)
        if (unified) {
          val api = new OpenAiApi(OVHAiEndpointsApi.unifiedUrl, token, timeout.getOrElse(3.minutes), providerName = "OVH", env = env, providerId = id.some)
          val opts = OpenAiChatClientOptions.fromJson(options)
          new OpenAiChatClient(api, opts, id, "OVH", "/models").some
        } else {
          val api = new OVHAiEndpointsApi(baseUrl.getOrElse(OVHAiEndpointsApi.baseDomain), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
          val opts = OVHAiEndpointsChatClientOptions.fromJson(options)
          new OVHAiEndpointsChatClient(api, opts, id).some
        }
      },
      "ovh-ai-endpoints-unified" -> { (c: ChatClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(OVHAiEndpointsApi.unifiedUrl), token, timeout.getOrElse(3.minutes), providerName = "OVH", env = env, providerId = id.some)
        val opts = OpenAiChatClientOptions.fromJson(options)
        new OpenAiChatClient(api, opts, id, "OVH", "/models").some
      },
      "azure-openai" -> { (c: ChatClientContext) =>
        import c.*
        val resourceName = connection.select("resource_name").as[String]
        val deploymentId = connection.select("deployment_id").as[String]
        val version = AzureOpenAiApi.versionOf(connection)
        val apikey = connection.select("api_key").asOpt[String]
        val bearer = Some(token).filterNot(_ == "xxx")
        val api = new AzureOpenAiApi(resourceName, deploymentId, version, apikey, bearer, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
        val opts = AzureOpenAiChatClientOptions.fromJson(options)
        new AzureOpenAiChatClient(api, opts, id).some
      },
      "azure-ai-foundry" -> { (c: ChatClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(AzureAiFoundry.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "Azure AI Foundry", env = env, providerId = id.some)
        val opts = OpenAiChatClientOptions.fromJson(options)
        new OpenAiChatClient(api, opts, id, "azure-ai-foundry", "/models").some
      },
      "cloudflare" -> { (c: ChatClientContext) =>
        import c.*
        val accountId = connection.select("account_id").as[String]
        val modelName = connection.select("model_name").as[String]
        val api = new CloudflareApi(accountId, modelName, token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
        val opts = CloudflareChatClientOptions.fromJson(options)
        new CloudflareChatClient(api, opts, id).some
      },
      "gemini" -> { (c: ChatClientContext) =>
        import c.*
        //-------
        //val model = connection.select("model").asOpt[String].getOrElse("gemini-1.5-flash")
        //val api = new GeminiApi(model, token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
        //val opts = GeminiChatClientOptions.fromJson(options)
        //new GeminiChatClient(api, opts, id).some
        //-------
        val api = new GeminiOpenAiApi(baseUrl.getOrElse(GeminiApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
        val opts = OpenAiChatClientOptions.fromJson(options)
        new OpenAiChatClient(api, opts, id, "gemini", "/models", completion = false, accumulateStreamConsumptions = false).some
      },
      "huggingface" -> { (c: ChatClientContext) =>
        import c.*
        // val modelName = connection.select("model_name").as[String]
        // val api = new HuggingfaceApi(modelName, token, timeout.getOrElse(3.minutes), env)
        // val opts = HuggingfaceChatClientOptions.fromJson(options)
        // new HuggingfaceChatClient(api, opts, id).some
        val api = new OpenAiApi(baseUrl.getOrElse(HuggingfaceApi.baseUrl), token, timeout.getOrElse(3.minutes), providerName = "huggingface", env = env, providerId = id.some)
        val opts = OpenAiChatClientOptions.fromJson(options)
        new OpenAiChatClient(api, opts, id, "huggingface", "/models", completion = false).some
      },
      "mistral" -> { (c: ChatClientContext) =>
        import c.*
        val api = new MistralAiApi(baseUrl.getOrElse(MistralAiApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
        val opts = MistralAiChatClientOptions.fromJson(options)
        new MistralAiChatClient(api, opts, id).some
      },
      "alphaedge" -> { (c: ChatClientContext) =>
        import c.*
        // OCR-only provider: the chat call requires a file (image/pdf) content part and returns the extracted text
        val api = new AlphaEdgeApi(baseUrl.getOrElse(AlphaEdgeApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
        val opts = AlphaEdgeChatClientOptions.fromJson(options)
        new AlphaEdgeChatClient(api, opts, id).some
      },
      "ollama" -> { (c: ChatClientContext) =>
        import c.*
        val api = new OllamaAiApi(baseUrl.getOrElse(OllamaAiApi.baseUrl), token.some.filterNot(_ == "xxx"), timeout.getOrElse(3.minutes), env = env, providerId = id.some)
        val opts = OllamaAiChatClientOptions.fromJson(options)
        new OllamaAiChatClient(api, opts, id).some
      },
      "ollama-openai" -> { (c: ChatClientContext) =>
        import c.*
        val api = new OpenAiApi(baseUrl.getOrElse(OllamaAiApi.baseUrlOAI), token, timeout.getOrElse(3.minutes), providerName = "Ollama (OAI compat)", env = env, providerId = id.some)
        val opts = OpenAiChatClientOptions.fromJson(options)
        new OpenAiChatClient(api, opts, id, "ollama").some
      },
      "cohere" -> { (c: ChatClientContext) =>
        import c.*
        val api = new CohereAiApi(baseUrl.getOrElse(CohereAiApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
        val opts = CohereAiChatClientOptions.fromJson(options)
        new CohereAiChatClient(api, opts, id).some
      },
      "anthropic" -> { (c: ChatClientContext) =>
        import c.*
        val version = connection.select("version").asOpt[String].getOrElse("2023-06-01")
        val beta = connection.select("beta").asOpt[String]
        val api = new AnthropicApi(baseUrl.getOrElse(AnthropicApi.baseUrl), token, version, beta, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
        val opts = AnthropicChatClientOptions.fromJson(options)
        new AnthropicChatClient(api, opts, id).some
      },
      "groq" -> { (c: ChatClientContext) =>
        import c.*
        val api = new GroqApi(baseUrl.getOrElse(GroqApi.baseUrl), token, timeout.getOrElse(3.minutes), env = env, providerId = id.some)
        val opts = GroqChatClientOptions.fromJson(options)
        new GroqChatClient(api, opts, id).some
      },
      "jlama" -> { (c: ChatClientContext) =>
        import c.*
        val opts = JlamaChatClientOptions.fromJson(options)
        new JlamaChatClient(opts, id).some
      },
      "loadbalancer" -> { (c: ChatClientContext) => new LoadBalancerChatClient(c.self, c.env).some },
      "otoroshi" -> { (c: ChatClientContext) => new OtoroshiRouterChatClient(c.self).some },
    )
    val likes: Map[String, AiProvider.ChatClientContext => Option[ChatClient]] =
      OpenAiLikeProviders.all.map { provDef =>
        provDef.id -> { (c: ChatClientContext) =>
          import c.*
          val api = new OpenAiApi(
            _baseUrl = baseUrl.getOrElse(provDef.baseUrl),
            token = token,
            timeout = timeout.getOrElse(3.minutes),
            providerName = provDef.name,
            env = env,
            providerId = id.some,
            param_mappings = provDef.paramMappings,
            headers = provDef.headers,
            additional_body_params = provDef.additionalBodyParams,
            anonymous = provDef.keyOptional && connection.select("token").asOptString.forall(_.trim.isEmpty),
          )
          val opts = OpenAiChatClientOptions.fromJson(options)
          new OpenAiChatClient(api, opts, id, provDef.id, accumulateStreamConsumptions = true).some
        }
      }.toMap
    likes ++ explicit
  }

  val supportedProviders: Set[String] = chatClientBuilders.keySet

  // the provider kinds the gateway talks to in the OpenAI format (OpenAiChatClient, or a client of an OpenAI shaped
  // api): the models they serve are called on the OpenAI endpoints. Keep it in sync with `chatClientBuilders`.
  val openAiCompatibleProviders: Set[String] = OpenAiLikeProviders.all.map(_.id).toSet ++ Set(
    "openai", "openai-compatible", "azure-openai", "azure-ai-foundry", "cloud-temple", "scaleway", "deepseek", "x-ai",
    "groq", "ovh-ai-endpoints", "ovh-ai-endpoints-unified", "gemini", "huggingface", "ollama-openai",
  )

  // the provider kinds whose models are served by other providers
  val routingProviders: Set[String] = Set("loadbalancer", "otoroshi")

  val format = new Format[AiProvider] {
    override def writes(o: AiProvider): JsValue = o.location.jsonWithKey ++ Json.obj(
      "id"                -> o.id,
      "name"              -> o.name,
      "description"       -> o.description,
      "metadata"          -> o.metadata,
      "tags"              -> JsArray(o.tags.map(JsString.apply)),
      "provider"          -> o.provider,
      "connection"        -> o.connection,
      "options"           -> o.options,
      "provider_fallback" -> o.providerFallback.map(_.json).getOrElse(JsNull).asValue,
      "provider_fallback_model" -> o.providerFallbackModel.map(_.json).getOrElse(JsNull).asValue,
      "memory"            -> o.memory.map(_.json).getOrElse(JsNull).asValue,
      "context"           -> o.context.json,
      "models"            -> o.models.json,
      "guardrails"        -> o.guardrails.json,
      "guardrails_fail_on_deny" -> o.guardrailsFailOnDeny,
      "guardrails_stream" -> o.guardrailsStream,
      "healthcheck" -> o.healthcheck.json,
    ) ++ o.pushedState.map(p => Json.obj("pushed_state" -> p.json)).getOrElse(Json.obj()) ++
      o.quotaMemory.map(q => Json.obj("quota_memory" -> q.json)).getOrElse(Json.obj()) ++ Json.obj(
      "cache" -> Json.obj(
        "strategy"      -> o.cache.strategy,
        "ttl"           -> o.cache.ttl.toMillis,
        "score"         -> o.cache.score,
        "redis_url"     -> o.cache.redisUrl.map(JsString.apply).getOrElse(JsNull).asValue,
        "embedding_ref" -> o.cache.embeddingRef.map(JsString.apply).getOrElse(JsNull).asValue,
        "embedding_model" -> o.cache.embeddingModel.map(JsString.apply).getOrElse(JsNull).asValue,
        "caller"        -> o.cache.caller.map(JsString.apply).getOrElse(JsNull).asValue,
      )
    )
    override def reads(json: JsValue): JsResult[AiProvider] = Try {
      AiProvider(
        location = otoroshi.models.EntityLocation.readFromKey(json),
        id = (json \ "id").as[String],
        name = (json \ "name").as[String],
        description = (json \ "description").asOpt[String].getOrElse(""),
        metadata = (json \ "metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
        tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty[String]),
        provider = (json \ "provider").as[String],
        connection = (json \ "connection").asOpt[JsObject].getOrElse(Json.obj()),
        options = (json \ "options").asOpt[JsObject].getOrElse(Json.obj()),
        providerFallback = (json \ "provider_fallback").asOpt[String],
        providerFallbackModel = (json \ "provider_fallback_model").asOpt[String].map(_.trim).filter(_.nonEmpty),
        memory = (json \ "memory").asOpt[String],
        guardrails = json.select("guardrails").asOpt[JsArray].orElse(json.select("fences").asOpt[JsArray]).flatMap(seq => Guardrails.format.reads(seq).asOpt).getOrElse(Guardrails.empty),
        guardrailsFailOnDeny = json.select("guardrails_fail_on_deny").asOpt[Boolean].getOrElse(false),
        guardrailsStream = json.select("guardrails_stream").asOpt[String].getOrElse(GuardrailsStream.Buffer),
        healthcheck = json.select("healthcheck").asOpt(using ProviderHealthcheck.format).getOrElse(ProviderHealthcheck.disabled),
        pushedState = json.select("pushed_state").asOpt[JsObject].flatMap(o => PushedStateSettings.format.reads(o).asOpt),
        quotaMemory = json.select("quota_memory").asOpt[JsObject].map(QuotaMemorySettings.read),
        context = json.select("context").asOpt[JsObject].flatMap(o => ContextSettings.format.reads(o).asOpt).getOrElse(ContextSettings.empty),
        models = json.select("models").asOpt[JsObject].flatMap(o => ModelSettings.format.reads(o).asOpt).getOrElse(ModelSettings.empty),
        cache = CacheSettings(
          strategy = (json \ "cache" \ "strategy").asOpt[String].getOrElse("none"),
          ttl = (json \ "cache" \ "ttl").asOpt[Long].map(v => FiniteDuration(v, TimeUnit.MILLISECONDS)).getOrElse(24.hours),
          score = (json \ "cache" \ "score").asOpt[Double].getOrElse(0.8),
          redisUrl = (json \ "cache" \ "redis_url").asOpt[String].filter(_.nonEmpty),
          embeddingRef = (json \ "cache" \ "embedding_ref").asOpt[String].filter(_.nonEmpty),
          embeddingModel = (json \ "cache" \ "embedding_model").asOpt[String].map(_.trim).filter(_.nonEmpty),
          caller = (json \ "cache" \ "caller").asOpt[String].map(_.trim).filter(_.nonEmpty),
        )
      )
    } match {
      case Failure(ex)    => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
  def resource(env: Env, datastores: AiGatewayExtensionDatastores, states: AiGatewayExtensionState): Resource = {
    Resource(
      "AiProvider",
      "providers",
      "provider",
      "ai-gateway.extensions.cloud-apim.com",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithStateAndWriteValidation[AiProvider](
        format = AiProvider.format ,
        clazz = classOf[AiProvider],
        keyf = id => datastores.providersDatastore.key(id),
        extractIdf = c => datastores.providersDatastore.extractId(c),
        extractIdJsonf = json => json.select("id").asString,
        idFieldNamef = () => "id",
        tmpl = (_, p, _) => {
          p.get("provider").map(_.toLowerCase()) match {
            case Some("openai") => AiProvider(
              id = IdGenerator.namedId("provider", env),
              name = "OpenAI provider",
              description = "An OpenAI LLM api provider",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "openai",
              connection = Json.obj(
                "base_url" -> OpenAiApi.baseUrl,
                "token" -> "xxxxx",
                "timeout" -> 3.minutes.toMillis,
              ),
              options = OpenAiChatClientOptions().json
            ).json
            case Some("scaleway") => AiProvider(
              id = IdGenerator.namedId("provider", env),
              name = "Scaleway provider",
              description = "An Scaleway LLM api provider",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "scaleway",
              connection = Json.obj(
                "base_url" -> ScalewayApi.baseUrl,
                "token" -> "xxxxx",
                "timeout" -> 3.minutes.toMillis,
              ),
              options = OpenAiChatClientOptions().copy(model = "llama-3.1-8b-instruct").json
            ).json
            case Some("x-ai") => AiProvider(
              id = IdGenerator.namedId("provider", env),
              name = "X.AI provider",
              description = "An X.AI LLM api provider",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "x-ai",
              connection = Json.obj(
                "base_url" -> XAiApi.baseUrl,
                "token" -> "xxxxx",
                "timeout" -> 3.minutes.toMillis,
              ),
              options = XAiChatClientOptions().json
            ).json
            case Some("mistral") => AiProvider(
              id = IdGenerator.namedId("provider", env),
              name = "Mistral provider",
              description = "A Mistral LLM api provider",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "mistral",
              connection = Json.obj(
                "base_url" -> MistralAiApi.baseUrl,
                "token" -> "xxxxx",
                "timeout" -> 3.minutes.toMillis,
              ),
              options = MistralAiChatClientOptions().json
            ).json
            case Some("ovh-ai-endpoints") => AiProvider(
              id = IdGenerator.namedId("provider", env),
              name = "OVH AI Endpoints provider",
              description = "An OVH AI Endpoints LLM api provider",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "ovh-ai-endpoints",
              connection = Json.obj(
                "base_domain" -> OVHAiEndpointsApi.baseDomain,
                "token" -> "xxxxx",
                "timeout" -> 3.minutes.toMillis,
              ),
              options = OVHAiEndpointsChatClientOptions().json
            ).json
            case Some("gemini") => AiProvider(
              id = IdGenerator.namedId("provider", env),
              name = "Gemini provider",
              description = "A Gemini LLM api provider",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "gemini",
              connection = Json.obj(
                "model" -> GeminiModels.GEMINI_1_5_FLASH,
                "token" -> "xxxxx",
                "timeout" -> 3.minutes.toMillis,
              ),
              options = MistralAiChatClientOptions().json
            ).json
            case Some("huggingface") => AiProvider(
              id = IdGenerator.namedId("provider", env),
              name = "Huggingface inference Endpoints provider",
              description = "An huggingface Endpoints LLM api provider",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "huggingface",
              connection = Json.obj(
                "model" -> HuggingfaceModels.GOOGLE_GEMMA_2_2B,
                "token" -> "xxxxx",
                "timeout" -> 3.minutes.toMillis,
              ),
              options = OVHAiEndpointsChatClientOptions().json
            ).json
            case Some("jlama") => AiProvider(
              id = IdGenerator.namedId("provider", env),
              name = "Jlama provider",
              description = "An Jlama provider",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "jlama",
              connection = Json.obj(),
              options = Json.obj(
                "model" -> "tjake/Llama-3.2-1B-Instruct-JQ4",
                "temperature" -> 0.5,
                "max_completion_tokens" -> 256,
                "kind" -> "hf",
                "file_path" -> "./jlama-models"
              )
            ).json
            case _ => AiProvider(
              id = IdGenerator.namedId("provider", env),
              name = "OpenAI provider",
              description = "An OpenAI LLM api provider",
              metadata = Map.empty,
              tags = Seq.empty,
              location = EntityLocation.default,
              provider = "openai",
              connection = Json.obj(
                "base_url" -> OpenAiApi.baseUrl,
                "token" -> "xxxxx",
                "timeout" -> 3.minutes.toMillis,
              ),
              options = OpenAiChatClientOptions().json
            ).json
          }

        },
        canRead = true,
        canCreate = true,
        canUpdate = true,
        canDelete = true,
        canBulk = true,
        stateAll = () => states.allProviders(),
        stateOne = id => states.provider(id),
        stateUpdate = values => states.updateProviders(values),
        // what the call path reads leniently is refused here: a target without url, a kind that has no base url...
        writeValidator = (entity, body, _, _, _, _, _) => {
          (for {
            _ <- ProviderTargets.validate(entity)
            _ <- PushedStateSettings.validateJson(body)
            _ <- QuotaMemorySettings.validateJson(entity, body)
            _ <- Guardrails.validateJson("guardrails", body.select("guardrails").asOpt[JsValue].orElse(body.select("fences").asOpt[JsValue]))
            _ <- GuardrailsStream.validateJson(body.select("guardrails_stream").asOpt[JsValue])
          } yield entity) match {
            // the admin api answers with this status instead of a 500
            case Left(error) => Json.obj("error" -> error, "http_status_code" -> 400).leftf
            case Right(e) => e.rightf
          }
        },
      )
    )
  }
}

trait AiProviderDataStore extends BasicStore[AiProvider]

class KvAiProviderDataStore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env)
  extends AiProviderDataStore
    with RedisLikeStore[AiProvider] {
  override def fmt: Format[AiProvider]                  = AiProvider.format
  override def redisLike(using env: Env): RedisLike = redisCli
  override def key(id: String): String                 = s"${_env.storageRoot}:extensions:${extensionId.cleanup}:providers:$id"
  override def extractId(value: AiProvider): String    = value.id
}
