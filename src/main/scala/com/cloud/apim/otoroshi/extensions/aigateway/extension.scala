package otoroshi_plugins.com.cloud.apim.extensions.aigateway

import org.apache.pekko.stream.scaladsl.{Source, StreamConverters}
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.assistant.OtoroshiAssistant
import com.cloud.apim.otoroshi.extensions.aigateway.catalog.{ModelsCatalog, ModelsMetadata}
import com.cloud.apim.otoroshi.extensions.aigateway.studio.{AiStudio, AiStudioApi, McpStudio, McpStudioApi, McpStudioBackofficeJs}
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{CostsTracking, CostsTrackingSettings, LLMImpacts, LLMImpactsSettings}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.*
import com.cloud.apim.otoroshi.extensions.aigateway.guardrails.LLMGuardrailsHardcodedItems
import com.cloud.apim.otoroshi.extensions.aigateway.providers.*
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatMessage, ChatPrompt, InputChatMessage, KreuzbergHelper, WorkflowFunctionsInitializer}
import com.github.blemale.scaffeine.Scaffeine
import com.typesafe.config.ConfigMemorySize
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.extensions.*
import otoroshi.utils.TypedMap
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{AiLlmProxy, ProofOfWorkPlugin}
import play.api.libs.json.*
import play.api.mvc.{RequestHeader, Result, Results}
import play.api.{Configuration, Logger}

import scala.concurrent.Future
import scala.concurrent.duration.{DurationInt, DurationLong, FiniteDuration}
import scala.concurrent.ExecutionContext
import org.apache.pekko.stream.Materializer

class AiGatewayExtensionDatastores(env: Env, extensionId: AdminExtensionId) {
  val providersDatastore: AiProviderDataStore = new KvAiProviderDataStore(extensionId, env.datastores.redis, env)
  val promptTemplatesDatastore: PromptTemplateDataStore = new KvPromptTemplateDataStore(extensionId, env.datastores.redis, env)
  val promptContextDataStore: PromptContextDataStore = new KvPromptContextDataStore(extensionId, env.datastores.redis, env)
  val promptsDataStore: PromptDataStore = new KvPromptDataStore(extensionId, env.datastores.redis, env)
  val toolFunctionDataStore: LlmToolFunctionDataStore = new KvLlmToolFunctionDataStore(extensionId, env.datastores.redis, env)
  val embeddingModelsDataStore: EmbeddingModelsDataStore = new KvEmbeddingModelsDataStore(extensionId, env.datastores.redis, env)
  val embeddingStoresDataStore: EmbeddingStoresDataStore = new KvEmbeddingStoresDataStore(extensionId, env.datastores.redis, env)
  val mcpConnectorsDatastore: McpConnectorsDataStore = new KvMcpConnectorsDataStore(extensionId, env.datastores.redis, env)
  val mcpVirtualServersDataStore: McpVirtualServersDataStore = new KvMcpVirtualServersDataStore(extensionId, env.datastores.redis, env)
  val mcpStudioWorkspacesDataStore: McpStudioWorkspacesDataStore = new KvMcpStudioWorkspacesDataStore(extensionId, env.datastores.redis, env)
  val mcpAppsDataStore: McpAppsDataStore = new KvMcpAppsDataStore(extensionId, env.datastores.redis, env)
  val mcpPublicationsDataStore: McpPublicationsDataStore = new KvMcpPublicationsDataStore(extensionId, env.datastores.redis, env)
  val moderationModelsDataStore: ModerationModelsDataStore = new KvModerationModelsDataStore(extensionId, env.datastores.redis, env)
  val decisionModelsDataStore: DecisionModelsDataStore = new KvDecisionModelsDataStore(extensionId, env.datastores.redis, env)
  val AudioModelsDataStore: AudioModelsDataStore = new KvAudioModelsDataStore(extensionId, env.datastores.redis, env)
  val ocrModelsDataStore: OcrModelsDataStore = new KvOcrModelsDataStore(extensionId, env.datastores.redis, env)
  val searchEnginesDataStore: SearchEnginesDataStore = new KvSearchEnginesDataStore(extensionId, env.datastores.redis, env)
  val imageModelsDataStore: ImageModelsDataStore = new KvImageModelsDataStore(extensionId, env.datastores.redis, env)
  val videoModelsDataStore: VideoModelsDataStore = new KvVideoModelsDataStore(extensionId, env.datastores.redis, env)
  val persistentMemoriesDataStore: PersistentMemoryDataStore = new KvPersistentMemoryDataStore(extensionId, env.datastores.redis, env)
  val budgetsDataStore: AiBudgetsDataStore = new KvAiBudgetsDataStore(extensionId, env.datastores.redis, env)
  val a2aServersDatastore: A2AServersDataStore = new KvA2AServersDataStore(extensionId, env.datastores.redis, env)
  val a2aConnectorsDatastore: A2AConnectorsDataStore = new KvA2AConnectorsDataStore(extensionId, env.datastores.redis, env)
}

class AiGatewayExtensionState(env: Env) {

  private val _providers = new UnboundedTrieMap[String, AiProvider]()

  def provider(id: String): Option[AiProvider] = _providers.get(id)

  def allProviders(): Seq[AiProvider] = _providers.values.toSeq

  def updateProviders(values: Seq[AiProvider]): Unit = {
    _providers.addAll(values.map(v => (v.id, v))).remAll(_providers.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _templates = new UnboundedTrieMap[String, PromptTemplate]()

  def template(id: String): Option[PromptTemplate] = _templates.get(id)

  def allTemplates(): Seq[PromptTemplate] = _templates.values.toSeq

  def updateTemplates(values: Seq[PromptTemplate]): Unit = {
    _templates.addAll(values.map(v => (v.id, v))).remAll(_templates.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _contexts = new UnboundedTrieMap[String, PromptContext]()

  def context(id: String): Option[PromptContext] = _contexts.get(id)

  def allContexts(): Seq[PromptContext] = _contexts.values.toSeq

  def updateContexts(values: Seq[PromptContext]): Unit = {
    _contexts.addAll(values.map(v => (v.id, v))).remAll(_contexts.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _prompts = new UnboundedTrieMap[String, Prompt]()

  def prompt(id: String): Option[Prompt] = _prompts.get(id)

  def allPrompts(): Seq[Prompt] = _prompts.values.toSeq

  def updatePrompts(values: Seq[Prompt]): Unit = {
    _prompts.addAll(values.map(v => (v.id, v))).remAll(_prompts.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _toolFunctions = new UnboundedTrieMap[String, LlmToolFunction]()

  def toolFunction(id: String): Option[LlmToolFunction] = _toolFunctions.get(id)

  def allToolFunctions(): Seq[LlmToolFunction] = _toolFunctions.values.toSeq

  def updateToolFunctions(values: Seq[LlmToolFunction]): Unit = {
    _toolFunctions.addAll(values.map(v => (v.id, v))).remAll(_toolFunctions.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _embeddingModels = new UnboundedTrieMap[String, EmbeddingModel]()

  def embeddingModel(id: String): Option[EmbeddingModel] = _embeddingModels.get(id)

  def allEmbeddingModels(): Seq[EmbeddingModel] = _embeddingModels.values.toSeq

  def updateEmbeddingModels(values: Seq[EmbeddingModel]): Unit = {
    _embeddingModels.addAll(values.map(v => (v.id, v))).remAll(_embeddingModels.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _embeddingStores = new UnboundedTrieMap[String, EmbeddingStore]()

  def embeddingStore(id: String): Option[EmbeddingStore] = _embeddingStores.get(id)

  def allEmbeddingStores(): Seq[EmbeddingStore] = _embeddingStores.values.toSeq

  def updateEmbeddingStores(values: Seq[EmbeddingStore]): Unit = {
    _embeddingStores.addAll(values.map(v => (v.id, v))).remAll(_embeddingStores.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _mcpConnectors = new UnboundedTrieMap[String, McpConnector]()

  def mcpConnector(id: String): Option[McpConnector] = _mcpConnectors.get(id)

  def allMcpConnectors(): Seq[McpConnector] = _mcpConnectors.values.toSeq

  def updateMcpConnectors(values: Seq[McpConnector]): Unit = {
    _mcpConnectors.addAll(values.map(v => (v.id, v))).remAll(_mcpConnectors.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _a2aServers = new UnboundedTrieMap[String, A2AServer]()

  def a2aServer(id: String): Option[A2AServer] = _a2aServers.get(id)

  def allA2AServers(): Seq[A2AServer] = _a2aServers.values.toSeq

  def updateA2AServers(values: Seq[A2AServer]): Unit = {
    _a2aServers.addAll(values.map(v => (v.id, v))).remAll(_a2aServers.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _a2aConnectors = new UnboundedTrieMap[String, A2AConnector]()

  def a2aConnector(id: String): Option[A2AConnector] = _a2aConnectors.get(id)

  def allA2AConnectors(): Seq[A2AConnector] = _a2aConnectors.values.toSeq

  def updateA2AConnectors(values: Seq[A2AConnector]): Unit = {
    _a2aConnectors.addAll(values.map(v => (v.id, v))).remAll(_a2aConnectors.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _mcpVirtualServers = new UnboundedTrieMap[String, McpVirtualServer]()

  def mcpVirtualServer(id: String): Option[McpVirtualServer] = _mcpVirtualServers.get(id)

  def allMcpVirtualServers(): Seq[McpVirtualServer] = _mcpVirtualServers.values.toSeq

  def updateMcpVirtualServers(values: Seq[McpVirtualServer]): Unit = {
    _mcpVirtualServers.addAll(values.map(v => (v.id, v))).remAll(_mcpVirtualServers.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _mcpStudioWorkspaces = new UnboundedTrieMap[String, McpStudioWorkspace]()

  def mcpStudioWorkspace(id: String): Option[McpStudioWorkspace] = _mcpStudioWorkspaces.get(id)

  def allMcpStudioWorkspaces(): Seq[McpStudioWorkspace] = _mcpStudioWorkspaces.values.toSeq

  def updateMcpStudioWorkspaces(values: Seq[McpStudioWorkspace]): Unit = {
    _mcpStudioWorkspaces.addAll(values.map(v => (v.id, v))).remAll(_mcpStudioWorkspaces.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _mcpApps = new UnboundedTrieMap[String, McpApp]()

  def mcpApp(id: String): Option[McpApp] = _mcpApps.get(id)

  def allMcpApps(): Seq[McpApp] = _mcpApps.values.toSeq

  def updateMcpApps(values: Seq[McpApp]): Unit = {
    _mcpApps.addAll(values.map(v => (v.id, v))).remAll(_mcpApps.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _mcpPublications = new UnboundedTrieMap[String, McpPublication]()

  def mcpPublication(id: String): Option[McpPublication] = _mcpPublications.get(id)

  def allMcpPublications(): Seq[McpPublication] = _mcpPublications.values.toSeq

  def updateMcpPublications(values: Seq[McpPublication]): Unit = {
    _mcpPublications.addAll(values.map(v => (v.id, v))).remAll(_mcpPublications.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _moderationModels = new UnboundedTrieMap[String, ModerationModel]()
  def moderationModel(id: String): Option[ModerationModel] = _moderationModels.get(id)
  def allModerationModels(): Seq[ModerationModel]          = _moderationModels.values.toSeq
  def updateModerationModels(values: Seq[ModerationModel]): Unit = {
    _moderationModels.addAll(values.map(v => (v.id, v))).remAll(_moderationModels.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _decisionModels = new UnboundedTrieMap[String, DecisionModel]()
  def decisionModel(id: String): Option[DecisionModel] = _decisionModels.get(id)
  def allDecisionModels(): Seq[DecisionModel]          = _decisionModels.values.toSeq
  def updateDecisionModels(values: Seq[DecisionModel]): Unit = {
    _decisionModels.addAll(values.map(v => (v.id, v))).remAll(_decisionModels.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _audioModels = new UnboundedTrieMap[String, AudioModel]()
  def audioModel(id: String): Option[AudioModel] = _audioModels.get(id)
  def allAudioModel(): Seq[AudioModel] = _audioModels.values.toSeq
  def updateAudioModel(values: Seq[AudioModel]): Unit = {
    _audioModels.addAll(values.map(v => (v.id, v))).remAll(_audioModels.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _ocrModels = new UnboundedTrieMap[String, OcrModel]()
  def ocrModel(id: String): Option[OcrModel] = _ocrModels.get(id)
  def allOcrModels(): Seq[OcrModel] = _ocrModels.values.toSeq
  def updateOcrModels(values: Seq[OcrModel]): Unit = {
    _ocrModels.addAll(values.map(v => (v.id, v))).remAll(_ocrModels.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _searchEngines = new UnboundedTrieMap[String, SearchEngine]()
  def searchEngine(id: String): Option[SearchEngine] = _searchEngines.get(id)
  def allSearchEngines(): Seq[SearchEngine] = _searchEngines.values.toSeq
  def updateSearchEngines(values: Seq[SearchEngine]): Unit = {
    _searchEngines.addAll(values.map(v => (v.id, v))).remAll(_searchEngines.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _imageModels = new UnboundedTrieMap[String, ImageModel]()
  def imageModel(id: String): Option[ImageModel] = _imageModels.get(id)
  def allImageModels(): Seq[ImageModel]          = _imageModels.values.toSeq
  def updateImageModels(values: Seq[ImageModel]): Unit = {
    _imageModels.addAll(values.map(v => (v.id, v))).remAll(_imageModels.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _videoModels = new UnboundedTrieMap[String, VideoModel]()
  def videoModel(id: String): Option[VideoModel] = _videoModels.get(id)
  def allVideoModels(): Seq[VideoModel]          = _videoModels.values.toSeq
  def updateVideoModels(values: Seq[VideoModel]): Unit = {
    _videoModels.addAll(values.map(v => (v.id, v))).remAll(_videoModels.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _persistentMemories = new UnboundedTrieMap[String, PersistentMemory]()
  def persistentMemory(id: String): Option[PersistentMemory] = _persistentMemories.get(id)
  def allPersistentMemories(): Seq[PersistentMemory]          = _persistentMemories.values.toSeq
  def updatePersistentMemories(values: Seq[PersistentMemory]): Unit = {
    _persistentMemories.addAll(values.map(v => (v.id, v))).remAll(_persistentMemories.keySet.toSeq.diff(values.map(_.id)))
  }

  private val _budgets = new UnboundedTrieMap[String, AiBudget]()
  def hasBudgets: Boolean = _budgets.values.nonEmpty
  def budget(id: String): Option[AiBudget] = _budgets.get(id)
  def allBudgets(): Seq[AiBudget]          = _budgets.values.toSeq
  def updateBudgets(values: Seq[AiBudget]): Unit = {
    _budgets.addAll(values.map(v => (v.id, v))).remAll(_budgets.keySet.toSeq.diff(values.map(_.id)))
  }
}

object AiExtension {
  val logger = Logger("cloud-apim-llm-extension")
  val id = AdminExtensionId("cloud-apim.extensions.LlmExtension")
}

class AiExtension(val env: Env) extends AdminExtension {

  val datastores = new AiGatewayExtensionDatastores(env, id)

  val states = new AiGatewayExtensionState(env)

  val llmImpactsSettings = LLMImpactsSettings(configuration.getOptional[Configuration]("impacts").getOrElse(Configuration.empty))
  val llmImpacts = new LLMImpacts(llmImpactsSettings, env)

  val costsTrackingSettings = CostsTrackingSettings(configuration.getOptional[Configuration]("costs-tracking").getOrElse(Configuration.empty))
  val modelsCatalog = new ModelsCatalog(env)
  val costsTracking = new CostsTracking(costsTrackingSettings, env, modelsCatalog)

  val logger = AiExtension.logger

  val modelsCache = Scaffeine()
    .maximumSize(100)
    .expireAfterWrite(1.hour)
    .build[String, Seq[String]]()

  lazy val assistant = new OtoroshiAssistant(env, this)
  lazy val studio = new AiStudio(env, this)
  lazy val studioApi = new AiStudioApi(env, this)
  lazy val mcpStudio = new McpStudio(env, this)
  lazy val mcpStudioApi = new McpStudioApi(env, this)
  // one alert when a provider endpoint starts refusing calls on quota grounds, one when it serves again
  lazy val quotaAlertsEnabled = configuration.getOptional[Boolean]("quota-alerts.enabled").getOrElse(true)
  lazy val budgetsEnabled = configuration.getOptional[Boolean]("budgets.enabled").getOrElse(true)
  lazy val embedBudgetsInResponses = budgetsEnabled && configuration.getOptional[Boolean]("budgets.embed-budgets-in-responses").getOrElse(true)
  // max size of the error body read from a streamed provider response, the rest is dropped (see ProviderHelpers.readErrorBody)
  lazy val maxErrorBodySize: Int = configuration.getOptional[ConfigMemorySize]("providers.max-error-body-size")
    .map(_.toBytes.max(0L).min(Int.MaxValue.toLong).toInt)
    .getOrElse(ProviderHelpers.defaultMaxErrorBodySize)

  // how often the table of the states pushed by the monitoring tools is refreshed (datastore on leaders, a leader on workers)
  lazy val providerStatesRefreshEvery: FiniteDuration = configuration.getOptional[Long]("provider-states.refresh-every")
    .map(_.max(500L).millis).getOrElse(2000.millis)
  lazy val providerStatesApi = new ProviderStatesApi(env, this)

  override def id: AdminExtensionId = AiExtension.id

  override def name: String = "LLM Extension"

  override def description: Option[String] = "This extensions provides several plugins and connector to enhance your experience using LLM apis through Otoroshi".some

  override def enabled: Boolean = env.isDev || configuration.getOptional[Boolean]("enabled").getOrElse(false)

  override def start(): Unit = {
    logger.info("the 'AI - LLM Extension' is enabled !")
    JlamaChatClient.computeCanExecuteJlama(logger.some)
    KreuzbergHelper.computeCanExecuteKreuzberg(logger.some)
    given ev: Env = env
    given ec: ExecutionContext = env.otoroshiExecutionContext
    WorkflowFunctionsInitializer.initDefaults()
    AiBudgetClusterAgent.start(env, this)
    AiBudgetCountersCleaner.start(env, this)
    costsTracking.startOpenRouterCatalogSync()
    costsTracking.startModelsCatalog()
    ProviderHealthchecks.start(env, this)
    ProviderStatesAgent.start(env, this)
    com.cloud.apim.otoroshi.extensions.aigateway.studio.McpStudioProbes.start(env, this)
    env.datastores.wasmPluginsDataStore.findById(LlmToolFunction.wasmPluginId).flatMap {
      case Some(_) => ().vfuture
      case None => {
        env.datastores.wasmPluginsDataStore.set(WasmPlugin(
          id = LlmToolFunction.wasmPluginId,
          name = "Otoroshi LLM Extension - tool call runtime",
          description = "This plugin provides the runtime for the wasm/http/whatever backed LLM tool calls",
          config = LlmToolFunction.wasmConfig
        )).map(_ => ())
      }
    }
  }

  override def stop(): Unit = {
    ProviderHealthchecks.stop()
    ProviderStatesAgent.stop()
    com.cloud.apim.otoroshi.extensions.aigateway.studio.McpStudioProbes.stop()
    costsTracking.stopOpenRouterCatalogSync()
    AiBudgetClusterAgent.stop()
    AiBudgetCountersCleaner.stop()
    LettuceRedisClientManager.shutdownAll()
  }

  // a field of the AI Studio form of the danger zone, on its own: a literal of the page below cannot grow past 64 kB
  private val freeOffersDangerZone =
    s"[`extensions.${AiExtension.id.value.replace(".", "_")}.aistudio.free_offers`]: " + Json.obj(
      "type" -> "bool",
      "props" -> Json.obj(
        "label" -> "Free offers",
        "help" -> "Let the users of the studio try the free models of the providers, after accepting their conditions. On by default",
      ),
    ).stringify + ","

  override def frontendExtensions(): Seq[AdminExtensionFrontendExtension] = Seq(
    AdminExtensionFrontendExtension(
      path = "/extensions/assets/cloud-apim/extensions/ai-extension/extension.js"
    )
  )

  def getResourceCode(path: String): String = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given mat: Materializer = env.otoroshiMaterializer
    env.environment.resourceAsStream(path)
      .map(stream => StreamConverters.fromInputStream(() => stream).runFold(ByteString.empty)(_ ++ _).awaitf(10.seconds).utf8String)
      .getOrElse(s"'resource ${path} not found !'")
  }

  lazy val promptPageCode = getResourceCode("cloudapim/extensions/ai/PromptPage.js")
  // shared by every entity page, so it has to be loaded before them
  lazy val aiStudioMarkerCode = getResourceCode("cloudapim/extensions/ai/AiStudioMarker.js")
  lazy val mcpConnectorsPageCode = getResourceCode("cloudapim/extensions/ai/McpConnectorsPage.js")
  lazy val a2aServersPageCode = getResourceCode("cloudapim/extensions/ai/A2AServersPage.js")
  lazy val a2aConnectorsPageCode = getResourceCode("cloudapim/extensions/ai/A2AConnectorsPage.js")
  lazy val mcpVirtualServersPageCode = getResourceCode("cloudapim/extensions/ai/McpVirtualServersPage.js")
  lazy val embeddingModelsPageCode = getResourceCode("cloudapim/extensions/ai/EmbeddingModelsPage.js")
  lazy val embeddingStoresPageCode = getResourceCode("cloudapim/extensions/ai/EmbeddingStoresPage.js")
  lazy val toolFunctionPageCode = getResourceCode("cloudapim/extensions/ai/ToolFunctionsPage.js")
  lazy val promptTemplatesPageCode = getResourceCode("cloudapim/extensions/ai/PromptTemplatesPage.js")
  lazy val promptContextsPageCode = getResourceCode("cloudapim/extensions/ai/PromptContextsPage.js")
  lazy val aiProvidersPageCode = getResourceCode("cloudapim/extensions/ai/AiProvidersPage.js")
  lazy val modelTargetsCode = getResourceCode("cloudapim/extensions/ai/ModelTargets.js")
  lazy val moderationModelsPage = getResourceCode("cloudapim/extensions/ai/ModerationModelsPage.js")
  lazy val decisionModelsPage = getResourceCode("cloudapim/extensions/ai/DecisionModelsPage.js")
  lazy val audioModelsPage = getResourceCode("cloudapim/extensions/ai/AudioModelsPage.js")
  lazy val ocrModelsPage = getResourceCode("cloudapim/extensions/ai/OcrModelsPage.js")
  lazy val searchEnginesPage = getResourceCode("cloudapim/extensions/ai/SearchEnginesPage.js")
  lazy val imagesModelsPage = getResourceCode("cloudapim/extensions/ai/ImageModelsPage.js")
  lazy val videoModelsPage = getResourceCode("cloudapim/extensions/ai/VideoModelsPage.js")
  lazy val memoriesPage = getResourceCode("cloudapim/extensions/ai/MemoriesPage.js")
  lazy val budgetsPage = getResourceCode("cloudapim/extensions/ai/BudgetsPage.js")
  lazy val assistantPage = getResourceCode("cloudapim/extensions/ai/AssistantPage.js")
  lazy val workflowNodeSwitchFile = getResourceCode("cloudapim/extensions/ai/WorkflowNodes.js")
  lazy val imgCode = getResourceCode("cloudapim/extensions/ai/undraw_visionary_technology_re_jfp7.svg")

  def handleProviderTest(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given mat: Materializer = env.otoroshiMaterializer
    given ev: Env = env
    (body match {
      case None => Results.Ok(Json.obj("done" -> false, "error" -> "no body")).vfuture
      case Some(bodySource) => bodySource.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
        val bodyJson = bodyRaw.utf8String.parseJson
        // bodyJson.select("provider").asOpt[String] match {
        //   case None => Results.Ok(Json.obj("done" -> false, "error" -> "no provider in body")).vfuture
        //   case Some(providerId) => env.adminExtensions.extension[AiExtension].flatMap(_.states.provider(providerId)) match {
        //     case None => Results.Ok(Json.obj("done" -> false, "error" -> "no provider")).vfuture
        //     case Some(old_provider) => {
        val _edited = bodyJson.select("edited").asOpt[JsObject].getOrElse(Json.obj())
        val providerId = _edited.select("id").asOpt[String].orElse(bodyJson.select("provider").asOpt[String]).getOrElse("new_llm_provider")
        env.vaults.fillSecretsAsync(providerId, _edited.stringify).flatMap { editedRaw =>
          val edited = editedRaw.parseJson
          AiProvider.format.reads(edited) match {
            case JsError(errors) => Results.Ok(Json.obj("done" -> false, "error" -> "bad provider shape")).vfuture
            case JsSuccess(provider, _) => {
              provider.getChatClient() match {
                case None => Results.Ok(Json.obj("done" -> false, "error" -> "no client")).vfuture
                case Some(client) => {
                  //val role = bodyJson.select("role").asOpt[String].getOrElse("user")
                  //val content = bodyJson.select("content").asOpt[String].getOrElse("no input")
                  //val lastMessage = ChatMessage(role, content)
                  val historyMessages: Seq[InputChatMessage] = bodyJson.select("history").asOpt[Seq[JsObject]].map(_.flatMap(o => InputChatMessage.fromJsonSafe(o))).getOrElse(Seq.empty)
                  val messages: Seq[InputChatMessage] = historyMessages // ++ Seq(lastMessage)
                  client.call(ChatPrompt(messages), TypedMap.empty, Json.obj()).map {
                    case Left(err) => Results.Ok(Json.obj("done" -> false, "error" -> err))
                    case Right(response) => {
                      Results.Ok(Json.obj("done" -> true, "response" -> response.generations.map(_.json)))
                    }
                  }
                }
              }
            }
          }
        }
        //    }
        //  }
        //}
        //}
      }
    }).recover {
      case e: Throwable => {
        e.printStackTrace()
        Results.Ok(Json.obj("done" -> false, "error" -> e.getMessage))
      }
    }
  }

  def handleContextTest(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given mat: Materializer = env.otoroshiMaterializer
    given ev: Env = env
    (body match {
      case None => Results.Ok(Json.obj("done" -> false, "error" -> "no body")).vfuture
      case Some(bodySource) => bodySource.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
        val bodyJson = bodyRaw.utf8String.parseJson
        bodyJson.select("context").asOpt[Seq[JsObject]] match {
          case None => Results.Ok(Json.obj("done" -> false, "error" -> "no context")).vfuture
          case Some(messages) => {
            bodyJson.select("provider").asOpt[String] match {
              case None => Results.Ok(Json.obj("done" -> false, "error" -> "no provider")).vfuture
              case Some(providerId) => env.adminExtensions.extension[AiExtension].flatMap(_.states.provider(providerId)) match {
                case None => Results.Ok(Json.obj("done" -> false, "error" -> "no provider found")).vfuture
                case Some(provider) => provider.getChatClient() match {
                  case None => Results.Ok(Json.obj("done" -> false, "error" -> "no client")).vfuture
                  case Some(client) => {
                    // val role = bodyJson.select("role").asOpt[String].getOrElse("user")
                    // val content = bodyJson.select("content").asOpt[String].getOrElse("no input")
                    // val prefix = bodyJson.select("prefix").asOptBoolean
                    client.call(ChatPrompt(messages.map(m => /*ChatMessage.input(
                      m.select("role").asOpt[String].getOrElse("system"),
                      m.select("content").asOpt[String].getOrElse(""),
                      m.select("prefix").asOptBoolean)*/
                      InputChatMessage.fromJson(m)
                    ) ++ Seq(InputChatMessage.fromJson(bodyJson) /*ChatMessage(role, content, prefix)*/)), TypedMap.empty, Json.obj()).map {
                      case Left(err) => Results.Ok(Json.obj("done" -> false, "error" -> err))
                      case Right(response) => {
                        Results.Ok(Json.obj("done" -> true, "response" -> response.generations.map(_.json)))
                      }
                    }
                  }
                }
              }
            }
          }
        }
      }
    }).recover {
      case e: Throwable => {
        Results.Ok(Json.obj("done" -> false, "error" -> e.getMessage))
      }
    }
  }

  def handleTemplateTest(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given mat: Materializer = env.otoroshiMaterializer
    given ev: Env = env
    (body match {
      case None => Results.Ok(Json.obj("done" -> false, "error" -> "no body")).vfuture
      case Some(bodySource) => bodySource.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
        val bodyJson = bodyRaw.utf8String.parseJson
        bodyJson.select("template").asOpt[String] match {
          case None => Results.Ok(Json.obj("done" -> false, "error" -> "no context")).vfuture
          case Some(template) => {
            bodyJson.select("provider").asOpt[String] match {
              case None => Results.Ok(Json.obj("done" -> false, "error" -> "no provider")).vfuture
              case Some(providerId) => env.adminExtensions.extension[AiExtension].flatMap(_.states.provider(providerId)) match {
                case None => Results.Ok(Json.obj("done" -> false, "error" -> "no provider found")).vfuture
                case Some(provider) => provider.getChatClient() match {
                  case None => Results.Ok(Json.obj("done" -> false, "error" -> "no client")).vfuture
                  case Some(client) => {
                    val context = bodyJson.select("ctx").asOpt[JsObject].getOrElse(Json.obj())
                    val messagesRaw = AiLlmProxy.applyTemplate(template, context)
                    val messages = messagesRaw.map(m => ChatMessage.input(m.select("role").asOpt[String].getOrElse("system"), m.select("content").asOpt[String].getOrElse(""), m.select("prefix").asOptBoolean, m.asObject))
                    client.call(ChatPrompt(messages), TypedMap.empty, Json.obj()).map {
                      case Left(err) => Results.Ok(Json.obj("done" -> false, "error" -> err))
                      case Right(response) => {
                        Results.Ok(Json.obj("done" -> true, "response" -> response.generations.map(_.json)))
                      }
                    }
                  }
                }
              }
            }
          }
        }
      }
    }).recover {
      case e: Throwable => {
        Results.Ok(Json.obj("done" -> false, "error" -> e.getMessage))
      }
    }
  }

  def handlePromptTest(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given mat: Materializer = env.otoroshiMaterializer
    given ev: Env = env
    (body match {
      case None => Results.Ok(Json.obj("done" -> false, "error" -> "no body")).vfuture
      case Some(bodySource) => bodySource.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
        val bodyJson = bodyRaw.utf8String.parseJson
        bodyJson.select("provider").asOpt[String] match {
          case None => Results.Ok(Json.obj("done" -> false, "error" -> "no provider")).vfuture
          case Some(providerId) => env.adminExtensions.extension[AiExtension].flatMap(_.states.provider(providerId)) match {
            case None => Results.Ok(Json.obj("done" -> false, "error" -> "no provider found")).vfuture
            case Some(provider) => provider.getChatClient() match {
              case None => Results.Ok(Json.obj("done" -> false, "error" -> "no client")).vfuture
              case Some(client) => {
                val prompt = bodyJson.select("prompt").asOpt[String].getOrElse("")
                val messages = Seq(ChatMessage.input("user", prompt, None, Json.obj()))
                client.call(ChatPrompt(messages), TypedMap.empty, Json.obj()).map {
                  case Left(err) => Results.Ok(Json.obj("done" -> false, "error" -> err))
                  case Right(response) => {
                    Results.Ok(Json.obj("done" -> true, "response" -> response.generations.map(_.json)))
                  }
                }
              }
            }
          }
        }
      }
    }).recover {
      case e: Throwable => {
        Results.Ok(Json.obj("done" -> false, "error" -> e.getMessage))
      }
    }
  }

  def handleFunctionTest(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given mat: Materializer = env.otoroshiMaterializer
    given ev: Env = env
    (body match {
      case None => Results.Ok(Json.obj("done" -> false, "error" -> "no body")).vfuture
      case Some(bodySource) => bodySource.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
        val bodyJson = bodyRaw.utf8String.parseJson
        bodyJson.select("function").asOpt[JsObject] match {
          case None => Results.Ok(Json.obj("done" -> false, "error" -> "no provider")).vfuture
          case Some(function) => LlmToolFunction.format.reads(function) match {
            case JsError(_) => Results.Ok(Json.obj("done" -> false, "error" -> "bad function format")).vfuture
            case JsSuccess(function, _) => {
              val params = bodyJson.select("parameters").asOptString.getOrElse("")
              function.call(params, TypedMap.empty).map { res =>
                Results.Ok(Json.obj("done" -> true, "result" -> res))
              }.recover {
                case t: Throwable => Results.Ok(Json.obj("done" -> false, "error" -> t.getMessage))
              }
            }
          }
        }
      }
    }).recover {
      case e: Throwable => {
        Results.Ok(Json.obj("done" -> false, "error" -> e.getMessage))
      }
    }
  }

  def handleGenAudioVoicesFetch(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given mat: Materializer = env.otoroshiMaterializer
    given ev: Env = env
    (body match {
      case None => Results.Ok(Json.obj("done" -> false, "error" -> "no body")).vfuture
      case Some(bodySource) => bodySource.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
        val bodyStr = bodyRaw.utf8String
        val bodyJson = bodyStr.parseJson
        bodyJson.at("provider").asOptString match {
          case None => Results.Ok(Json.obj("done" -> false, "error" -> "no id")).vfuture
          case Some(audioModelId) => {
            env.vaults.fillSecretsAsync(audioModelId, bodyStr).flatMap { editedRaw =>
              val edited = editedRaw.parseJson
              AudioModel.format.reads(edited) match {
                case JsError(errors) => Results.Ok(Json.obj("done" -> false, "error" -> "bad provider format")).vfuture
                case JsSuccess(audioModel, _) => {
                  val forceUpdate: Boolean = req.getQueryString("force").contains("true")
                  if (forceUpdate) {
                    logger.info(s"forcing models reload for ${audioModel.name} / ${audioModel.id}")
                  }
                  audioModel.getAudioModelClient() match {
                    case None => Results.Ok(Json.obj("done" -> false, "error" -> "no client")).vfuture
                    case Some(client) => {
                      client.listVoices(req.getQueryString("raw").contains("true")) map {
                        case Left(err) => Results.Ok(Json.obj("done" -> false, "error" -> "error fetching models", "error_details" -> err))
                        case Right(voices) => {
                          Results.Ok(Json.obj("done" -> true, "voices" -> voices.map(_.toJson)))
                        }
                      }
                    }
                  }
                }
              }
            }
          }
        }
      }
    }).recover {
      case e: Throwable => {
        e.printStackTrace()
        Results.Ok(Json.obj("done" -> false, "error" -> e.getMessage))
      }
    }
  }

  def handleProviderModelsFetch(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given mat: Materializer = env.otoroshiMaterializer
    given ev: Env = env
    (body match {
      case None => Results.Ok(Json.obj("done" -> false, "error" -> "no body")).vfuture
      case Some(bodySource) => bodySource.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
        val bodyStr = bodyRaw.utf8String
        val bodyJson = bodyStr.parseJson
        bodyJson.select("id").asOptString match {
          case None => Results.Ok(Json.obj("done" -> false, "error" -> "no id")).vfuture
          case Some(providerId) => {
            env.vaults.fillSecretsAsync(providerId, bodyStr).flatMap { editedRaw =>
              val edited = editedRaw.parseJson
              AiProvider.format.reads(edited) match {
                case JsError(errors) => Results.Ok(Json.obj("done" -> false, "error" -> "bad provider format")).vfuture
                case JsSuccess(provider, _) => {
                  val token = provider.connection.select("token").asOptString.getOrElse("--")
                  // the listing is filtered by the model settings of the provider (access, known costs)
                  val key = s"${provider.id}-${token}-${provider.models.json.stringify}".sha256
                  val forceUpdate: Boolean = req.getQueryString("force").contains("true")
                  if (forceUpdate) {
                    logger.info(s"forcing models reload for ${provider.name} / ${provider.id}")
                  }
                  // `?enriched=true` adds what the gateway knows of each model (types, cost, api, capabilities)
                  val enriched = req.getQueryString("enriched").contains("true")
                  def details(models: Seq[String]): JsObject = {
                    if (!enriched) Json.obj()
                    else Json.obj("details" -> JsObject(models.map(m => m -> ModelsMetadata.describe(provider, m).metadata)))
                  }
                  (if (enriched) modelsCatalog.load() else None.vfuture).flatMap(_ => modelsCache.getIfPresent(key).filterNot(_ => forceUpdate) match {
                    case Some(models) => Results.Ok(Json.obj("done" -> true, "from_cache" -> true, "models" -> JsArray(models.map(_.json))) ++ details(models)).vfuture
                    case None => {
                      provider.getChatClient() match {
                        case None => Results.Ok(Json.obj("done" -> false, "error" -> "no client")).vfuture
                        case Some(client) => {
                          client.listModels(req.getQueryString("raw").contains("true"), TypedMap.empty) map {
                            case Left(err) => Results.Ok(Json.obj("done" -> false, "error" -> "error fetching models", "error_details" -> err))
                            case Right(models) => {
                              modelsCache.put(key, models)
                              Results.Ok(Json.obj("done" -> true, "from_cache" -> false, "models" -> JsArray(models.map(_.json))) ++ details(models))
                            }
                          }
                        }
                      }
                    }
                  })
                }
              }
            }
          }
        }
      }
    }).recover {
      case e: Throwable => {
        e.printStackTrace()
        Results.Ok(Json.obj("done" -> false, "error" -> e.getMessage))
      }
    }
  }

  def handleJlamaStatus(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    Results.Ok(Json.obj("can_execute" -> JlamaChatClient.canExecuteJlama, "msg" -> JlamaChatClient.errorMsg)).vfuture
  }

  // Registry UI assistant: lists the routes that expose a given MCP virtual server, with a derived public URL
  // and detected auth, so the admin can fill `registry.url` (and validate OAuth/apikey/mTLS).
  def handleMcpExpositionRoutesScan(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ev: Env = env
    req.getQueryString("server") match {
      case None => Results.BadRequest(Json.obj("error" -> "missing 'server' query param")).vfuture
      case Some(vsId) =>
        val candidates = otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.McpExpositionScanner.scan(vsId)
        Results.Ok(Json.obj("candidates" -> JsArray(candidates.map(_.json)))).vfuture
    }
  }

  def handleRemainingBudget(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    req.getQueryString("budget") match {
      case None => Results.NotFound(Json.obj("error" -> "no budget found")).vfuture
      case Some(budgetId) => {
        states.budget(budgetId) match {
          case None => Results.NotFound(Json.obj("error" -> "no budget found")).vfuture
          case Some(budget) => budgetConsumption(budget, req)
        }
      }
    }
  }

  def handleRemainingBudgetReset(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    val all = req.getQueryString("all").contains("true")
    req.getQueryString("budget") match {
      case None => Results.NotFound(Json.obj("error" -> "no budget found")).vfuture
      case Some(budgetId) => {
        states.budget(budgetId) match {
          case None => Results.NotFound(Json.obj("error" -> "no budget found")).vfuture
          case Some(budget) => budgetReset(budget, req, all)
        }
      }
    }
  }

  def handleBudgetPartitionsBackoffice(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    req.getQueryString("budget").flatMap(states.budget) match {
      case None => Results.NotFound(Json.obj("error" -> "no budget found")).vfuture
      case Some(budget) => budgetPartitions(budget, req)
    }
  }

  // The partition a call names (`?partition=`): a budget counting its consumers apart has no consumption of its own, so
  // reading it needs a partition, and a budget that does not has no partition
  private def partitionOf(budget: AiBudget, req: RequestHeader, required: Boolean): Either[Result, Option[String]] = {
    val partition = req.getQueryString("partition").map(BudgetPartition.normalize).filter(_.nonEmpty)
    (budget.partitioned, partition) match {
      case (true, None) if required => Left(Results.BadRequest(Json.obj("error" -> "partition_required", "error_description" -> "this budget counts its consumers apart: name one with the 'partition' query param")))
      case (false, Some(_)) => Left(Results.BadRequest(Json.obj("error" -> "partition_not_allowed", "error_description" -> "this budget does not count its consumers apart")))
      case (_, p) => Right(p)
    }
  }

  private def budgetConsumption(budget: AiBudget, req: RequestHeader): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    partitionOf(budget, req, required = true) match {
      case Left(error) => error.vfuture
      case Right(partition) => budget.getConsumptions(partition).map(consumptions => Results.Ok(consumptions.jsonWithRemaining(budget)))
    }
  }

  private def budgetReset(budget: AiBudget, req: RequestHeader, all: Boolean): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    partitionOf(budget, req, required = false) match {
      case Left(error) => error.vfuture
      case Right(Some(partition)) => budget.resetPartition(partition).map(_ => Results.Ok(Json.obj("done" -> true)))
      case Right(None) if all => budget.resetAll().map(_ => Results.Ok(Json.obj("done" -> true)))
      case Right(None) => budget.resetCurrentCycle().map(_ => Results.Ok(Json.obj("done" -> true)))
    }
  }

  // takes one extension of a budget (`?partition=` for a budget counting its consumers apart)
  def budgetExtend(budget: AiBudget, req: RequestHeader, by: JsObject): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    budget.extend(req.getQueryString("partition").map(BudgetPartition.normalize).filter(_.nonEmpty)).map {
      case Left((status, error)) => Results.Status(status)(error)
      case Right(consumption) =>
        AiBudget.auditExtension("AiBudgetExtended", budget, consumption.partition, Some(consumption), by)
        Results.Ok(Json.obj("consumption" -> consumption.jsonWithRemaining(budget)))
    }
  }

  // cancels the extensions of the current cycle, for a partition when the budget counts its consumers apart
  def budgetCancelExtensions(budget: AiBudget, req: RequestHeader, by: JsObject): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    partitionOf(budget, req, required = true) match {
      case Left(error) => error.vfuture
      case Right(partition) =>
        budget.cancelExtensions(partition).flatMap(_ => budget.getConsumptions(partition)).map { consumption =>
          AiBudget.auditExtension("AiBudgetExtensionCancelled", budget, partition, Some(consumption), by)
          Results.Ok(Json.obj("done" -> true))
        }
    }
  }

  private def adminApikeyActor(apikey: ApiKey): JsObject = Json.obj("kind" -> "apikey", "client_id" -> apikey.clientId, "name" -> apikey.clientName)

  private def backofficeActor(user: Option[BackOfficeUser]): JsObject =
    user.map(u => Json.obj("kind" -> "backoffice", "email" -> u.email, "name" -> u.name)).getOrElse(Json.obj("kind" -> "backoffice"))

  def handleBudgetExtend(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]]): Future[Result] =
    withAdminBudget(ctx)(budget => budgetExtend(budget, req, adminApikeyActor(apikey)))

  def handleBudgetExtensionsCancel(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]]): Future[Result] =
    withAdminBudget(ctx)(budget => budgetCancelExtensions(budget, req, adminApikeyActor(apikey)))

  def handleBudgetExtendBackoffice(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] =
    req.getQueryString("budget").flatMap(states.budget) match {
      case None => Results.NotFound(Json.obj("error" -> "no budget found")).vfuture
      case Some(budget) if req.method == "DELETE" => budgetCancelExtensions(budget, req, backofficeActor(user))
      case Some(budget) => budgetExtend(budget, req, backofficeActor(user))
    }

  private def withAdminBudget(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute])(f: AiBudget => Future[Result]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    ctx.named("id") match {
      case None => Results.BadRequest(Json.obj("error" -> "no budget id found")).vfuture
      case Some(budgetId) => datastores.budgetsDataStore.findById(budgetId).flatMap {
        case None => Results.NotFound(Json.obj("error" -> "budget not found")).vfuture
        case Some(budget) => f(budget)
      }
    }
  }

  // the partitions of a budget counting its consumers apart, in the current cycle, the ones that consumed most first
  private def budgetPartitions(budget: AiBudget, req: RequestHeader): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    if (!budget.partitioned) {
      Results.BadRequest(Json.obj("error" -> "not_partitioned", "error_description" -> "this budget does not count its consumers apart")).vfuture
    } else {
      val limit = req.getQueryString("limit").flatMap(_.toIntOption).getOrElse(50).max(1).min(1000)
      val offset = req.getQueryString("offset").flatMap(_.toIntOption).getOrElse(0).max(0)
      val q = req.getQueryString("q").map(_.trim.toLowerCase).filter(_.nonEmpty)
      budget.partitionConsumptions().map { all =>
        val matching = all.filter(c => q.forall(f => c.partition.exists(_.contains(f))))
        Results.Ok(Json.obj(
          "total" -> matching.size,
          "items" -> JsArray(matching.slice(offset, offset + limit).map(c => Json.obj(
            "partition" -> c.partition,
            "consumption" -> c.jsonWithRemaining(budget),
          ))),
        ))
      }
    }
  }

  def handleBudgetClusterDeltaReceive(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given mat: Materializer = env.otoroshiMaterializer
    given ev: Env = env
    (body match {
      case None => Results.Ok(Json.obj("done" -> false, "error" -> "no body")).vfuture
      case Some(bodySource) => bodySource.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
        val bodyJson = bodyRaw.utf8String.parseJson
        // One object by counter, of what was consumed by budget and cycle (`<budget>:<cycle>`). The counters grew over
        // time, and a worker of a previous version does not send the ones it does not know: a missing one is an
        // empty one, or every delta of that worker would be rejected until it is upgraded
        AiBudgetClusterAgent.counters.foreach { counter =>
          bodyJson.select(counter).asOpt[JsObject].map(_.value).getOrElse(Map.empty[String, JsValue]).foreach { case (key, value) =>
            val cycleAt = key.lastIndexOf(":")
            states.budget(if (cycleAt < 0) key else key.take(cycleAt)).foreach { budget =>
              budget.countFromWorker(counter, if (cycleAt < 0) budget.cycleId else key.drop(cycleAt + 1), value.as[BigDecimal])
            }
          }
        }
        // What the budgets counting their consumers apart consumed, by budget, cycle and partition. A leader that reads
        // it says so: the worker keeps it until one does
        val partitioned = bodyJson.select("partitioned").asOpt[Seq[JsObject]]
        partitioned.getOrElse(Seq.empty).foreach { entry =>
          val partition = entry.select("partition").asOpt[String].map(BudgetPartition.normalize).filter(_.nonEmpty)
          val cycle = entry.select("cycle").asOpt[String].filter(_.nonEmpty)
          entry.select("budget").asOpt[String].flatMap(states.budget).foreach { budget =>
            entry.select("counters").asOpt[JsObject].map(_.value).getOrElse(Map.empty[String, JsValue]).foreach { case (counter, value) =>
              if (partition.isDefined && AiBudgetClusterAgent.counters.contains(counter)) {
                value.asOpt[BigDecimal].foreach(v => budget.countFromWorker(counter, cycle.getOrElse(budget.cycleId), v, partition))
              }
            }
          }
        }
        Results.Ok(Json.obj("done" -> true) ++ (if (partitioned.isDefined) Json.obj("partitioned" -> true) else Json.obj())).vfuture
      }
    }).recover {
      case e: Throwable => {
        Results.InternalServerError(Json.obj("done" -> false, "error" -> e.getMessage))
      }
    }
  }

  def handleBugdetReset(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    val all = req.getQueryString("all").contains("true")
    ctx.named("id") match {
      case None => Results.BadRequest(Json.obj("error" -> "no budget id found")).vfuture
      case Some(budgetId) => {
        datastores.budgetsDataStore.findById(budgetId).flatMap {
          case None => Results.NotFound(Json.obj("error" -> "budget not found")).vfuture
          case Some(budget) => budgetReset(budget, req, all)
        }
      }
    }
  }

  def handleCurrentBudgetConsumption(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    ctx.named("id") match {
      case None => Results.BadRequest(Json.obj("error" -> "no budget id found")).vfuture
      case Some(budgetId) => {
        datastores.budgetsDataStore.findById(budgetId).flatMap {
          case None => Results.NotFound(Json.obj("error" -> "budget not found")).vfuture
          case Some(budget) => budgetConsumption(budget, req)
        }
      }
    }
  }

  def handleBudgetPartitions(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    ctx.named("id") match {
      case None => Results.BadRequest(Json.obj("error" -> "no budget id found")).vfuture
      case Some(budgetId) => datastores.budgetsDataStore.findById(budgetId).flatMap {
        case None => Results.NotFound(Json.obj("error" -> "budget not found")).vfuture
        case Some(budget) => budgetPartitions(budget, req)
      }
    }
  }

  def handlePowChallengeCreate(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]]): Future[Result] = {
    ProofOfWorkPlugin.handlePowChallengeCreate(ctx, req, apikey, body)(using env)
  }

  def handlePowChallengeRead(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]]): Future[Result] = {
    ProofOfWorkPlugin.handlePowChallengeRead(ctx, req, apikey, body)(using env)
  }

  def handlePowChallengeDelete(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]]): Future[Result] = {
    ProofOfWorkPlugin.handlePowChallengeDelete(ctx, req, apikey, body)(using env)
  }

  // Catalog of every provider type the gateway supports, with their capabilities. Filter with one or
  // more `capabilities` query params (repeatable and/or comma-separated); a provider must expose ALL.
  def handleProvidersCatalog(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]]): Future[Result] = {
    val requested = (req.queryString.getOrElse("capabilities", Seq.empty) ++ req.queryString.getOrElse("capability", Seq.empty))
      .flatMap(_.split(",")).map(_.trim).filter(_.nonEmpty)
    Results.Ok(Json.obj(
      "object" -> "list",
      "data" -> AiProvidersCatalog.json(requested)
    )).vfuture
  }

  // List of model types (modalities) the gateway supports, each with the providers exposing it.
  def handleModelCapabilities(ctx: AdminExtensionRouterContext[AdminExtensionAdminApiRoute], req: RequestHeader, apikey: ApiKey, body: Option[Source[ByteString, ?]]): Future[Result] = {
    Results.Ok(Json.obj(
      "object" -> "list",
      "data" -> AiProvidersCatalog.capabilitiesJson
    )).vfuture
  }

  override def adminApiRoutes(): Seq[AdminExtensionAdminApiRoute] = Seq(
    AdminExtensionAdminApiRoute(
      method = "PUT",
      path = "/api/extensions/cloud-apim/extensions/ai-extension/cluster/budgets/deltas",
      wantsBody = true,
      handle = handleBudgetClusterDeltaReceive,
    ),
    AdminExtensionAdminApiRoute(
      method = "GET",
      path = "/api/extensions/cloud-apim/extensions/ai-extension/budgets/:id/consumption",
      wantsBody = false,
      handle = handleCurrentBudgetConsumption,
    ),
    AdminExtensionAdminApiRoute(
      method = "POST",
      path = "/api/extensions/cloud-apim/extensions/ai-extension/budgets/:id/consumption/_reset",
      wantsBody = false,
      handle = handleBugdetReset,
    ),
    AdminExtensionAdminApiRoute(
      method = "GET",
      path = "/api/extensions/cloud-apim/extensions/ai-extension/budgets/:id/partitions",
      wantsBody = false,
      handle = handleBudgetPartitions,
    ),
    AdminExtensionAdminApiRoute(
      method = "POST",
      path = "/api/extensions/cloud-apim/extensions/ai-extension/budgets/:id/consumption/_extend",
      wantsBody = false,
      handle = handleBudgetExtend,
    ),
    AdminExtensionAdminApiRoute(
      method = "DELETE",
      path = "/api/extensions/cloud-apim/extensions/ai-extension/budgets/:id/consumption/_extend",
      wantsBody = false,
      handle = handleBudgetExtensionsCancel,
    ),
    AdminExtensionAdminApiRoute(
      method = "POST",
      path = "/api/extensions/cloud-apim/extensions/ai-extension/pow-challenges/:key",
      wantsBody = true,
      handle = handlePowChallengeCreate,
    ),
    AdminExtensionAdminApiRoute(
      method = "GET",
      path = "/api/extensions/cloud-apim/extensions/ai-extension/pow-challenges/:key",
      wantsBody = false,
      handle = handlePowChallengeRead,
    ),
    AdminExtensionAdminApiRoute(
      method = "DELETE",
      path = "/api/extensions/cloud-apim/extensions/ai-extension/pow-challenges/:key",
      wantsBody = false,
      handle = handlePowChallengeDelete,
    ),
    AdminExtensionAdminApiRoute(
      method = "GET",
      path = "/api/extensions/cloud-apim/extensions/ai-extension/providers",
      wantsBody = false,
      handle = handleProvidersCatalog,
    ),
    AdminExtensionAdminApiRoute(
      method = "GET",
      path = "/api/extensions/cloud-apim/extensions/ai-extension/model-capabilities",
      wantsBody = false,
      handle = handleModelCapabilities,
    )
  ) ++ providerStatesApi.routes ++ studioApi.routes ++ mcpStudioApi.routes

  override def backofficeAuthRoutes(): Seq[AdminExtensionBackofficeAuthRoute] = Seq(
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/cloud-apim/extensions/ai-extension/assistant/chat/completions",
      wantsBody = true,
      handle = assistant.handleAssistantCompletion
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/cloud-apim/extensions/ai-extension/providers/_test",
      wantsBody = true,
      handle = handleProviderTest
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/cloud-apim/extensions/ai-extension/contexts/_test",
      wantsBody = true,
      handle = handleContextTest
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/cloud-apim/extensions/ai-extension/templates/_test",
      wantsBody = true,
      handle = handleTemplateTest
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/cloud-apim/extensions/ai-extension/prompts/_test",
      wantsBody = true,
      handle = handlePromptTest
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/cloud-apim/extensions/ai-extension/providers/_models",
      wantsBody = true,
      handle = handleProviderModelsFetch
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/cloud-apim/extensions/ai-extension/functions/_test",
      wantsBody = true,
      handle = handleFunctionTest
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/cloud-apim/extensions/ai-extension/audio-models/_voices",
      wantsBody = true,
      handle = handleGenAudioVoicesFetch
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = "/extensions/cloud-apim/extensions/ai-extension/jlama/status",
      wantsBody = false,
      handle = handleJlamaStatus
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = "/extensions/cloud-apim/extensions/ai-extension/mcp-virtual-servers/_exposition-routes",
      wantsBody = false,
      handle = handleMcpExpositionRoutesScan
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = "/extensions/cloud-apim/extensions/ai-extension/ai-budgets/_remaining",
      wantsBody = false,
      handle = handleRemainingBudget
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/cloud-apim/extensions/ai-extension/ai-budgets/_reset",
      wantsBody = false,
      handle = handleRemainingBudgetReset
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = "/extensions/cloud-apim/extensions/ai-extension/ai-budgets/_partitions",
      wantsBody = false,
      handle = handleBudgetPartitionsBackoffice
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/cloud-apim/extensions/ai-extension/ai-budgets/_extend",
      wantsBody = false,
      handle = handleBudgetExtendBackoffice
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "DELETE",
      path = "/extensions/cloud-apim/extensions/ai-extension/ai-budgets/_extend",
      wantsBody = false,
      handle = handleBudgetExtendBackoffice
    )
  ) ++ studio.backofficeRoutes ++ mcpStudio.backofficeRoutes

  override def assets(): Seq[AdminExtensionAssetRoute] = studio.assetRoutes ++ Seq(
    AdminExtensionAssetRoute(
      path = "/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg",
      handle = (_: AdminExtensionRouterContext[AdminExtensionAssetRoute], _: RequestHeader) => {
        Results.Ok(imgCode).as("image/svg+xml").vfuture
      }
    ),
    AdminExtensionAssetRoute(
      path = "/extensions/assets/cloud-apim/extensions/ai-extension/extension.js",
      handle = (_: AdminExtensionRouterContext[AdminExtensionAssetRoute], _: RequestHeader) => {
        Results.Ok(
          s"""(function() {
            |  const extensionId = "${id.value}";
            |  Otoroshi.registerExtension(extensionId, false, (ctx) => {
            |
            |    const dependencies = ctx.dependencies;
            |
            |    const React     = dependencies.react;
            |    const _         = dependencies.lodash;
            |    const Component = React.Component;
            |    const showdown  = dependencies.showdown;
            |    const moment  = dependencies.moment;
            |    const uuid      = dependencies.uuid;
            |    const Table     = dependencies.Components.Inputs.Table;
            |    const Form      = dependencies.Components.Inputs.Form;
            |    const SelectInput = dependencies.Components.Inputs.SelectInput;
            |    const LazyCodeInput = dependencies.Components.Inputs.LazyCodeInput;
            |    const NgAnyRenderer = dependencies.Components.NgInputs.NgAnyRenderer;
            |    const NgRawMonacoEditor = dependencies.Components.NgInputs.RawMonacoEditor;
            |    const BackOfficeServices = dependencies.BackOfficeServices;
            |    const BaseUrls = {
            |      openai: '${OpenAiApi.baseUrl}',
            |      azureAiFoundry: '${AzureAiFoundry.baseUrl}',
            |      scaleway: '${ScalewayApi.baseUrl}',
            |      deepseek: '${DeepSeekApi.baseUrl}',
            |      xai: '${XAiApi.baseUrl}',
            |      mistral: '${MistralAiApi.baseUrl}',
            |      ollama: '${OllamaAiApi.baseUrl}',
            |      groq: '${GroqApi.baseUrl}',
            |      anthropic: '${AnthropicApi.baseUrl}',
            |      cohere: '${CohereAiApi.baseUrl}',
            |      ovh: '${OVHAiEndpointsApi.baseDomain}',
            |      ovhUnified: '${OVHAiEndpointsApi.unifiedUrl}',
            |      cloudTemple: '${CloudTemple.baseUrl}',
            |      gemini: '${GeminiApi.baseUrl}',
            |      hugging: ''
            |    };
            |    const OpenAiLikeProviders = ${OpenAiLikeProviders.json.stringify};
            |    const DecisionModelProviders = ${JsArray(DecisionModel.supportedProviders.toSeq.sorted.map(id => Json.obj("id" -> id, "label" -> AiProvidersCatalog.labelFor(id), "config" -> DecisionModel.defaultConfig(id)))).stringify};
            |    const ClientOptions = {
            |      anthropic: ${AnthropicChatClientOptions().json.stringify},
            |      openai: ${OpenAiChatClientOptions().json.stringify},
            |      scaleway: ${OpenAiChatClientOptions().copy(model = "llama-3.1-8b-instruct").json.stringify},
            |      cloudTemple: ${OpenAiChatClientOptions().copy(model = "gpt-oss:120b").json.stringify},
            |      deepseek: ${OpenAiChatClientOptions().copy(model = "deepseek-chat").json.stringify},
            |      xai: ${XAiChatClientOptions().json.stringify},
            |      mistral: ${MistralAiChatClientOptions().json.stringify},
            |      ollama: ${OllamaAiChatClientOptions().json.stringify},
            |      groq: ${GroqChatClientOptions().json.stringify},
            |      gemini: ${OpenAiChatClientOptions().copy(model = "gemini-1.5-flash").json.stringify},
            |      'azure-openai': ${AzureOpenAiChatClientOptions().json.stringify},
            |      'azureAiFoundry': ${OpenAiChatClientOptions().copy(model = "mistral-large-2407").json.stringify},
            |      'cohere': ${CohereAiChatClientOptions().json.stringify},
            |      ovh: ${OVHAiEndpointsChatClientOptions().json.stringify},
            |      ovhUnified: ${OpenAiChatClientOptions().copy(model = "Meta-Llama-3_1-70B-Instruct").json.stringify},
            |      huggingface: ${OpenAiChatClientOptions().copy(model = "google/gemma-2-2b-it").json.stringify},
            |    };
            |    const GuardrailsOptions = {
            |      possibleModerationCategories: ${JsArray(LLMGuardrailsHardcodedItems.possibleModerationCategories.map(_.json)).stringify},
            |      possiblePersonalInformations: ${JsArray(LLMGuardrailsHardcodedItems.possiblePersonalInformations.map(_.json)).stringify},
            |      possibleSecretLeakage: ${JsArray(LLMGuardrailsHardcodedItems.possibleSecretLeakage.map(_.json)).stringify},
            |    };
            |    const canExecuteJlama = ${JlamaChatClient.canExecuteJlama.toString};
            |    const canExecuteJlamaMsg = "${JlamaChatClient.errorMsg}";
            |    // by type of model (the segment of its states routes), the kinds that take no targets
            |    const ModelKindsWithoutTargets = ${com.cloud.apim.otoroshi.extensions.aigateway.providers.ModelEntityTypes.kindsWithoutTargetsJson.stringify};
            |
            |    ${aiStudioMarkerCode}
            |    ${modelTargetsCode}
            |    ${mcpConnectorsPageCode}
            |    ${a2aServersPageCode}
            |    ${a2aConnectorsPageCode}
            |    ${mcpVirtualServersPageCode}
            |    ${embeddingModelsPageCode}
            |    ${embeddingStoresPageCode}
            |    ${toolFunctionPageCode}
            |    ${promptPageCode}
            |    ${promptTemplatesPageCode}
            |    ${promptContextsPageCode}
            |    ${aiProvidersPageCode}
            |    ${moderationModelsPage}
            |    ${decisionModelsPage}
            |    ${imagesModelsPage}
            |    ${videoModelsPage}
            |    ${audioModelsPage}
            |    ${ocrModelsPage}
            |    ${searchEnginesPage}
            |    ${memoriesPage}
            |    ${budgetsPage}
            |    ${workflowNodeSwitchFile}
            |    ${assistantPage}
            |
            |    ${if (assistant.isEnabled) {
                  s"""const container = document.createElement("div");
                     |container.id = "otoroshi-assistant-root";
                     |document.body.appendChild(container);
                     |dependencies['react-dom'].render(React.createElement(OtoroshiAssistant, {}), container);
                     |""".stripMargin
                } else ""}
            |
            |    return {
            |      id: extensionId,
            |      workflowNodes: workflowNodes,
            |      dangerZoneParts: [
            |        {
            |          title: 'AI Studio',
            |          flow: [
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.enabled`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.domain`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.exposure`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.route_path`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.public_scheme`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.public_port`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.default_throttling_quota`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.default_daily_quota`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.default_monthly_quota`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.conversations_store`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.conversations_postgresql_uri`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.conversations_postgresql_schema`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.conversations_postgresql_pool_size`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.free_offers`,
            |          ],
            |          schema: {
            |            ${freeOffersDangerZone}
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.enabled`]: {
            |              type: 'bool',
            |              props: { label: 'AI Studio enabled', help: 'Expose the AI Studio console at /extensions/cloud-apim/ai-studio' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.domain`]: {
            |              type: 'string',
            |              props: { label: 'Workspaces domain', placeholder: '${env.domain}', help: 'Domain used to expose the OpenAI compatible endpoint of each workspace' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.exposure`]: {
            |              type: 'select',
            |              props: {
            |                label: 'Workspaces exposure',
            |                possibleValues: [
            |                  { label: 'Subdomain (<workspace>.<domain>)', value: 'subdomain' },
            |                  { label: 'Path (<domain>/<workspace>)', value: 'path' },
            |                ],
            |              },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.route_path`]: {
            |              type: 'string',
            |              props: { label: 'API path', placeholder: '/v1' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.public_scheme`]: {
            |              type: 'select',
            |              props: { label: 'Public scheme', possibleValues: [{ label: 'https', value: 'https' }, { label: 'http', value: 'http' }] },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.public_port`]: {
            |              type: 'number',
            |              props: { label: 'Public port', help: 'Port displayed in the workspaces base url. Leave empty to use the otoroshi exposed port' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.default_throttling_quota`]: {
            |              type: 'number',
            |              props: { label: 'Default api key throttling quota', placeholder: '10000000' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.default_daily_quota`]: {
            |              type: 'number',
            |              props: { label: 'Default api key daily quota', placeholder: '10000000' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.default_monthly_quota`]: {
            |              type: 'number',
            |              props: { label: 'Default api key monthly quota', placeholder: '10000000' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.conversations_store`]: {
            |              type: 'select',
            |              props: { label: 'Chat conversations storage', possibleValues: [{ label: 'Otoroshi datastore', value: 'redis' }, { label: 'PostgreSQL', value: 'postgresql' }] },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.conversations_postgresql_uri`]: {
            |              type: 'string',
            |              props: { label: 'Conversations PostgreSQL uri', placeholder: 'postgresql://user:password@host:5432/database', help: 'Used when the storage is PostgreSQL. Vault references are supported' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.conversations_postgresql_schema`]: {
            |              type: 'string',
            |              props: { label: 'Conversations PostgreSQL schema', placeholder: 'public' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.aistudio.conversations_postgresql_pool_size`]: {
            |              type: 'number',
            |              props: { label: 'Conversations PostgreSQL pool size', placeholder: '5' },
            |            },
            |          }
            |        },
            |${McpStudioBackofficeJs.dangerZonePart(env.domain)}
            |        {
            |          title: 'Otoroshi Assistant (LLM)',
            |          flow: [
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.enabled`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.provider`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.model`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.apikey`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.max_tool_calls`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.allow_api_usage`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.allow_api_write`,
            |            `extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.allow_api_delete`,
            |          ],
            |          schema: {
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.enabled`]: {
            |              type: 'bool',
            |              props: { label: 'Assistant enabled' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.provider`]: {
            |              type: 'select',
            |              props: {
            |                label: 'Assistant llm provider',
            |                valuesFrom: "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/providers",
            |                transformer: (item) => ({ label: item.name, value: item.id }),
            |              },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.model`]: {
            |              type: 'string',
            |              props: { label: 'Assistant model', placeholder: 'Default model of the provider' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.apikey`]: {
            |              type: 'select',
            |              props: {
            |                label: 'Assistant apikey',
            |                valuesFrom: "/bo/api/proxy/apis/apim.otoroshi.io/v1/apikeys",
            |                transformer: (item) => ({ label: item.clientName, value: item.clientId }),
            |              },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.max_tool_calls`]: {
            |              type: 'number',
            |              props: { label: 'Max. tool calls' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.allow_api_usage`]: {
            |              type: 'bool',
            |              props: { label: 'Allow admin. api usage' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.allow_api_write`]: {
            |              type: 'bool',
            |              props: { label: 'Allow admin. api write' },
            |            },
            |            [`extensions.$${extensionId.replace(/\\./g, '_')}.otoroshiassistant.allow_api_delete`]: {
            |              type: 'bool',
            |              props: { label: 'Allow admin. api write' },
            |            },
            |          }
            |        }
            |      ],
            |      categories:[{
            |        title: 'AI - LLM',
            |        description: 'All the features provided the Cloud APIM AI - LLM extension',
            |        features: [
            |          {
            |            title: 'AI Studio',
            |            description: 'A simplified console to manage AI workspaces, keys, providers and usage',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-studio',
            |            display: () => true,
            |            icon: () => 'fa-wand-magic-sparkles',
            |          },
            |          ${McpStudioBackofficeJs.featureTile},
            |          {
            |            title: 'LLM Providers',
            |            description: 'All your LLM Providers',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/providers',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'LLM Prompt Templates',
            |            description: 'All your LLM Prompt Templates',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/templates',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'LLM Prompt Contexts',
            |            description: 'All your LLM Prompt Contexts',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/contexts',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'LLM Prompts',
            |            description: 'All your LLM Prompts',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/prompts',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'LLM Tool Function',
            |            description: 'All your LLM Tool functions',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/tool-functions',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'Embedding models',
            |            description: 'All your embedding models',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/embedding-models',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'Embedding stores',
            |            description: 'All your embedding stores',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/embedding-stores',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'MCP Connectors',
            |            description: 'All your MCP Connectors',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/mcp-connectors',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'A2A Servers',
            |            description: 'All your A2A Servers',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/a2a-servers',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'A2A Connectors',
            |            description: 'All your A2A Connectors',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/a2a-connectors',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'MCP Virtual Servers',
            |            description: 'All your MCP Virtual Servers',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/mcp-virtual-servers',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'Moderation Models',
            |            description: 'All your Moderation Models',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/moderation-models',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'Decision Models',
            |            description: 'All your Decision Models',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/decision-models',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'Image models',
            |            description: 'All your Image models',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/image-models',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |           {
            |            title: 'Video models',
            |            description: 'All your Video models',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/video-models',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'Audio models',
            |            description: 'All your Audio models',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/audio-models',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'OCR models',
            |            description: 'All your OCR models',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/ocr-models',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'Search engines',
            |            description: 'All your Search engines',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/search-engines',
            |            display: () => true,
            |            icon: () => 'fa-magnifying-glass',
            |          },
            |          {
            |            title: 'Persistent memories',
            |            description: 'All your Persistent memories',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/persistent-memories',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          },
            |          {
            |            title: 'AI Budgets',
            |            description: 'All your AI Budgets',
            |            absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |            link: '/extensions/cloud-apim/ai-gateway/ai-budgets',
            |            display: () => true,
            |            icon: () => 'fa-brain',
            |          }
            |        ]
            |      }],
            |      features: [
            |        {
            |          title: 'AI Studio',
            |          description: 'A simplified console to manage AI workspaces, keys, providers and usage',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-studio',
            |          display: () => true,
            |          icon: () => 'fa-wand-magic-sparkles',
            |        },
            |        ${McpStudioBackofficeJs.featureTile},
            |        {
            |          title: 'LLM Providers',
            |          description: 'All your LLM Providers',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/providers',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'LLM Prompt Templates',
            |          description: 'All your LLM Prompt Templates',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/templates',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'LLM Prompt Contexts',
            |          description: 'All your LLM Prompt Contexts',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/contexts',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'LLM Prompts',
            |          description: 'All your LLM Prompts',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/prompts',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'LLM Tool Functions',
            |          description: 'All your LLM Tool Functions',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/tool-functions',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'Embedding models',
            |          description: 'All your embedding models',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/embedding-models',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'Embedding stores',
            |          description: 'All your embedding stores',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/embedding-stores',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'MCP Connectors',
            |          description: 'All your MCP Connexctors',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/mcp-connectors',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'A2A Servers',
            |          description: 'All your A2A Servers',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/a2a-servers',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'A2A Connectors',
            |          description: 'All your A2A Connectors',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/a2a-connectors',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'MCP Virtual Servers',
            |          description: 'All your MCP Virtual Servers',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/mcp-virtual-servers',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'Moderation Models',
            |          description: 'All your Moderation models',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/moderation-models',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'Decision Models',
            |          description: 'All your Decision models',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/decision-models',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'Image models',
            |          description: 'All your Image models',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/image-models',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'Video models',
            |          description: 'All your Video models',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/video-models',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'Audio models',
            |          description: 'All your Audio models',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/audio-models',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'OCR models',
            |          description: 'All your OCR models',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/ocr-models',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'Search engines',
            |          description: 'All your Search engines',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/search-engines',
            |          display: () => true,
            |          icon: () => 'fa-magnifying-glass',
            |        },
            |        {
            |          title: 'Persistent memories',
            |          description: 'All your Persistent memories',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/persistent-memories',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        },
            |        {
            |          title: 'AI Budgets',
            |          description: 'All your AI Budgets',
            |          absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
            |          link: '/extensions/cloud-apim/ai-gateway/ai-budgets',
            |          display: () => true,
            |          icon: () => 'fa-brain',
            |        }
            |      ],
            |      sidebarItems: [
            |        {
            |          title: 'LLM Providers',
            |          text: 'All your LLM LLM Providers',
            |          path: 'extensions/cloud-apim/ai-gateway/providers',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'LLM Prompt Templates',
            |          text: 'All your LLM Prompt Templates',
            |          path: 'extensions/cloud-apim/ai-gateway/templates',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'LLM Prompt Contexts',
            |          text: 'All your LLM Prompt Contexts',
            |          path: 'extensions/cloud-apim/ai-gateway/contexts',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'LLM Prompts',
            |          text: 'All your LLM Prompts',
            |          path: 'extensions/cloud-apim/ai-gateway/prompts',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'LLM Tool Function',
            |          text: 'All your LLM Tool Functions',
            |          path: 'extensions/cloud-apim/ai-gateway/tool-functions',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'Embedding models',
            |          text: 'All your embedding models',
            |          path: 'extensions/cloud-apim/ai-gateway/embedding-models',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'Embedding stores',
            |          text: 'All your embedding stores',
            |          path: 'extensions/cloud-apim/ai-gateway/embedding-stores',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'MCP Connectors',
            |          text: 'All your MCP Connectors',
            |          path: 'extensions/cloud-apim/ai-gateway/mcp-connectors',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'A2A Servers',
            |          text: 'All your A2A Servers',
            |          path: 'extensions/cloud-apim/ai-gateway/a2a-servers',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'A2A Connectors',
            |          text: 'All your A2A Connectors',
            |          path: 'extensions/cloud-apim/ai-gateway/a2a-connectors',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'MCP Virtual Servers',
            |          text: 'All your MCP Virtual Servers',
            |          path: 'extensions/cloud-apim/ai-gateway/mcp-virtual-servers',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'Moderation Models',
            |          text: 'All your Moderation models',
            |          path: 'extensions/cloud-apim/ai-gateway/moderation-models',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'Decision Models',
            |          text: 'All your Decision models',
            |          path: 'extensions/cloud-apim/ai-gateway/decision-models',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'Image Models',
            |          text: 'All your image models',
            |          path: 'extensions/cloud-apim/ai-gateway/image-models',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'Video Models',
            |          text: 'All your video models',
            |          path: 'extensions/cloud-apim/ai-gateway/video-models',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'Audio models',
            |          text: 'All your Audio models',
            |          path: 'extensions/cloud-apim/ai-gateway/audio-models',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'OCR models',
            |          text: 'All your OCR models',
            |          path: 'extensions/cloud-apim/ai-gateway/ocr-models',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'Search engines',
            |          text: 'All your Search engines',
            |          path: 'extensions/cloud-apim/ai-gateway/search-engines',
            |          icon: 'magnifying-glass'
            |        },
            |        {
            |          title: 'Persistent memories',
            |          text: 'All your Persistent memories',
            |          path: 'extensions/cloud-apim/ai-gateway/persistent-memories',
            |          icon: 'brain'
            |        },
            |        {
            |          title: 'AI Budgets',
            |          text: 'All your AI Budgets',
            |          path: 'extensions/cloud-apim/ai-gateway/ai-budgets',
            |          icon: 'brain'
            |        }
            |      ],
            |      searchItems: [
            |        {
            |          action: () => {
            |            window.location.href = `/extensions/cloud-apim/ai-studio`
            |          },
            |          env: React.createElement('span', { className: "fas fa-wand-magic-sparkles" }, null),
            |          label: 'AI Studio',
            |          value: 'aistudio',
            |        },
            |        ${McpStudioBackofficeJs.searchItem},
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/providers`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'LLM providers',
            |          value: 'aillmproviders',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/templates`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'LLM Prompt Templates',
            |          value: 'prompttemplates',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/contexts`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'LLM Prompt Contexts',
            |          value: 'promptcontexts',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/prompts`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'LLM Prompts',
            |          value: 'prompts',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/tool-functions`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'LLM Tool Functions',
            |          value: 'tool-functions',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/embedding-models`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'Embedding models',
            |          value: 'embedding-models',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/embedding-stores`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'Embedding stores',
            |          value: 'embedding-stores',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/mcp-connectors`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'MCP Connectors',
            |          value: 'mcp-connectors',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/a2a-servers`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'A2A Servers',
            |          value: 'a2a-servers',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/a2a-connectors`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'A2A Connectors',
            |          value: 'a2a-connectors',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/mcp-virtual-servers`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'MCP Virtual Servers',
            |          value: 'mcp-virtual-servers',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/moderation-models`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'Moderation Models',
            |          value: 'moderation-models',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/decision-models`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'Decision Models',
            |          value: 'decision-models',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/image-models`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'Image Models',
            |          value: 'image-models',
            |        },
            |         {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/video-models`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'Video Models',
            |          value: 'video-models',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/audio-models`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'Audio models',
            |          value: 'audio-models',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/ocr-models`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'OCR models',
            |          value: 'ocr-models',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/search-engines`
            |          },
            |          env: React.createElement('span', { className: "fas fa-magnifying-glass" }, null),
            |          label: 'Search engines',
            |          value: 'search-engines',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/persistent-memories`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'Persistent memories',
            |          value: 'persistent-memories',
            |        },
            |        {
            |          action: () => {
            |            window.location.href = `/bo/dashboard/extensions/cloud-apim/ai-gateway/ai-budgets`
            |          },
            |          env: React.createElement('span', { className: "fas fa-brain" }, null),
            |          label: 'AI Budgets',
            |          value: 'ai-budgets',
            |        }
            |      ],
            |      routes: [
            |        {
            |          path: '/extensions/cloud-apim/ai-studio',
            |          component: (props) => {
            |            window.location.href = '/extensions/cloud-apim/ai-studio';
            |            return null;
            |          },
            |        },
            |        ${McpStudioBackofficeJs.route},
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/providers/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(AiProvidersPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/providers/:taction',
            |          component: (props) => {
            |            return React.createElement(AiProvidersPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/providers',
            |          component: (props) => {
            |            return React.createElement(AiProvidersPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/templates/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(PromptTemplatesPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/templates/:taction',
            |          component: (props) => {
            |            return React.createElement(PromptTemplatesPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/templates',
            |          component: (props) => {
            |            return React.createElement(PromptTemplatesPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/contexts/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(PromptContextsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/contexts/:taction',
            |          component: (props) => {
            |            return React.createElement(PromptContextsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/contexts',
            |          component: (props) => {
            |            return React.createElement(PromptContextsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/prompts/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(PromptsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/prompts/:taction',
            |          component: (props) => {
            |            return React.createElement(PromptsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/prompts',
            |          component: (props) => {
            |            return React.createElement(PromptsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/tool-functions/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(ToolFunctionsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/tool-functions/:taction',
            |          component: (props) => {
            |            return React.createElement(ToolFunctionsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/tool-functions',
            |          component: (props) => {
            |            return React.createElement(ToolFunctionsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/embedding-models/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(EmbeddingModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/embedding-models/:taction',
            |          component: (props) => {
            |            return React.createElement(EmbeddingModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/embedding-models',
            |          component: (props) => {
            |            return React.createElement(EmbeddingModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/embedding-stores/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(EmbeddingStoresPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/embedding-stores/:taction',
            |          component: (props) => {
            |            return React.createElement(EmbeddingStoresPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/embedding-stores',
            |          component: (props) => {
            |            return React.createElement(EmbeddingStoresPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/a2a-servers/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(A2AServersPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/a2a-servers/:taction',
            |          component: (props) => {
            |            return React.createElement(A2AServersPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/a2a-servers',
            |          component: (props) => {
            |            return React.createElement(A2AServersPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/a2a-connectors/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(A2AConnectorsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/a2a-connectors/:taction',
            |          component: (props) => {
            |            return React.createElement(A2AConnectorsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/a2a-connectors',
            |          component: (props) => {
            |            return React.createElement(A2AConnectorsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/mcp-connectors/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(McpConnectorsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/mcp-connectors/:taction',
            |          component: (props) => {
            |            return React.createElement(McpConnectorsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/mcp-connectors',
            |          component: (props) => {
            |            return React.createElement(McpConnectorsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/mcp-virtual-servers/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(McpVirtualServersPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/mcp-virtual-servers/:taction',
            |          component: (props) => {
            |            return React.createElement(McpVirtualServersPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/mcp-virtual-servers',
            |          component: (props) => {
            |            return React.createElement(McpVirtualServersPage, props, null)
            |          }
            |        },
            |          {
            |          path: '/extensions/cloud-apim/ai-gateway/moderation-models/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(ModerationModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/moderation-models/:taction',
            |          component: (props) => {
            |            return React.createElement(ModerationModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/moderation-models',
            |          component: (props) => {
            |            return React.createElement(ModerationModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/decision-models/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(DecisionModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/decision-models/:taction',
            |          component: (props) => {
            |            return React.createElement(DecisionModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/decision-models',
            |          component: (props) => {
            |            return React.createElement(DecisionModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/image-models/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(ImageModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/image-models/:taction',
            |          component: (props) => {
            |            return React.createElement(ImageModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/image-models',
            |          component: (props) => {
            |            return React.createElement(ImageModelsPage, props, null)
            |          }
            |        },
            |         {
            |          path: '/extensions/cloud-apim/ai-gateway/video-models/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(VideoModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/video-models/:taction',
            |          component: (props) => {
            |            return React.createElement(VideoModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/video-models',
            |          component: (props) => {
            |            return React.createElement(VideoModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/audio-models/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(AudioModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/audio-models/:taction',
            |          component: (props) => {
            |            return React.createElement(AudioModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/audio-models',
            |          component: (props) => {
            |            return React.createElement(AudioModelsPage, props, null)
            |          },
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/ocr-models/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(OcrModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/ocr-models/:taction',
            |          component: (props) => {
            |            return React.createElement(OcrModelsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/ocr-models',
            |          component: (props) => {
            |            return React.createElement(OcrModelsPage, props, null)
            |          },
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/search-engines/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(SearchEnginesPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/search-engines/:taction',
            |          component: (props) => {
            |            return React.createElement(SearchEnginesPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/search-engines',
            |          component: (props) => {
            |            return React.createElement(SearchEnginesPage, props, null)
            |          },
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/persistent-memories/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(MemoriesPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/persistent-memories/:taction',
            |          component: (props) => {
            |            return React.createElement(MemoriesPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/persistent-memories',
            |          component: (props) => {
            |            return React.createElement(MemoriesPage, props, null)
            |          },
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/ai-budgets/:taction/:titem',
            |          component: (props) => {
            |            return React.createElement(BudgetsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/ai-budgets/:taction',
            |          component: (props) => {
            |            return React.createElement(BudgetsPage, props, null)
            |          }
            |        },
            |        {
            |          path: '/extensions/cloud-apim/ai-gateway/ai-budgets',
            |          component: (props) => {
            |            return React.createElement(BudgetsPage, props, null)
            |          },
            |        }
            |      ]
            |    }
            |  });
            |})();
            |""".stripMargin).as("application/javascript").vfuture
      }
    )
  )

  override def syncStates(): Future[Unit] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    for {
      providers <- datastores.providersDatastore.findAllAndFillSecrets()
      templates <- datastores.promptTemplatesDatastore.findAllAndFillSecrets()
      contexts <- datastores.promptContextDataStore.findAllAndFillSecrets()
      prompts <- datastores.promptsDataStore.findAllAndFillSecrets()
      toolFunctions <- datastores.toolFunctionDataStore.findAllAndFillSecrets()
      embeddingModels <- datastores.embeddingModelsDataStore.findAllAndFillSecrets()
      embeddingStores <- datastores.embeddingStoresDataStore.findAllAndFillSecrets()
      mcpConnectors <- datastores.mcpConnectorsDatastore.findAllAndFillSecrets()
      mcpVirtualServers <- datastores.mcpVirtualServersDataStore.findAllAndFillSecrets()
      mcpStudioWorkspaces <- datastores.mcpStudioWorkspacesDataStore.findAll()
      mcpApps <- datastores.mcpAppsDataStore.findAll()
      mcpPublications <- datastores.mcpPublicationsDataStore.findAll()
      moderationModels <- datastores.moderationModelsDataStore.findAllAndFillSecrets()
      decisionModels <- datastores.decisionModelsDataStore.findAllAndFillSecrets()
      audioModels <- datastores.AudioModelsDataStore.findAllAndFillSecrets()
      ocrModels <- datastores.ocrModelsDataStore.findAllAndFillSecrets()
      searchEngines <- datastores.searchEnginesDataStore.findAllAndFillSecrets()
      imageModels <- datastores.imageModelsDataStore.findAllAndFillSecrets()
      videosModels <- datastores.videoModelsDataStore.findAllAndFillSecrets()
      persistentMemories <- datastores.persistentMemoriesDataStore.findAllAndFillSecrets()
      budgets <- datastores.budgetsDataStore.findAllAndFillSecrets()
      a2aServers <- datastores.a2aServersDatastore.findAllAndFillSecrets()
      a2aConnectors <- datastores.a2aConnectorsDatastore.findAllAndFillSecrets()
    } yield {
      states.updateProviders(providers)
      states.updateTemplates(templates)
      states.updateContexts(contexts)
      states.updatePrompts(prompts)
      states.updateToolFunctions(toolFunctions)
      states.updateEmbeddingModels(embeddingModels)
      states.updateEmbeddingStores(embeddingStores)
      states.updateMcpConnectors(mcpConnectors)
      states.updateMcpVirtualServers(mcpVirtualServers)
      states.updateMcpStudioWorkspaces(mcpStudioWorkspaces)
      states.updateMcpApps(mcpApps)
      states.updateMcpPublications(mcpPublications)
      states.updateModerationModels(moderationModels)
      states.updateDecisionModels(decisionModels)
      states.updateAudioModel(audioModels)
      states.updateOcrModels(ocrModels)
      states.updateSearchEngines(searchEngines)
      states.updateImageModels(imageModels)
      states.updateVideoModels(videosModels)
      states.updatePersistentMemories(persistentMemories)
      states.updateBudgets(budgets)
      states.updateA2AServers(a2aServers)
      states.updateA2AConnectors(a2aConnectors)
      Future {
        McpSupport.restartConnectorsIfNeeded()
        McpSupport.stopConnectorsIfNeeded()
      }
      com.cloud.apim.otoroshi.extensions.aigateway.analytics.DashboardSeeding.seedIfMissing(
        com.cloud.apim.otoroshi.extensions.aigateway.analytics.AiGatewayDashboards.all
      )
      ()
    }
  }

  override def analyticsQueries(): Seq[otoroshi.next.analytics.queries.AnalyticsQuery] =
    com.cloud.apim.otoroshi.extensions.aigateway.analytics.AiGatewayQueries.all

  // without these, the usage, mcp and alert events reach whatever exporters the operator wired, but
  // never a table the queries above can read
  override def analyticsProjections(): Seq[otoroshi.next.analytics.exporter.AnalyticsProjection] = Seq(
    com.cloud.apim.otoroshi.extensions.aigateway.analytics.LlmUsageProjection,
    com.cloud.apim.otoroshi.extensions.aigateway.analytics.McpCallsProjection,
    com.cloud.apim.otoroshi.extensions.aigateway.analytics.McpPayloadsProjection,
    com.cloud.apim.otoroshi.extensions.aigateway.analytics.McpProbesProjection,
    com.cloud.apim.otoroshi.extensions.aigateway.analytics.AiAlertsProjection
  )

  override def entities(): Seq[AdminExtensionEntity[EntityLocationSupport]] = {
    Seq(
      AdminExtensionEntity(AiProvider.resource(env, datastores, states)),
      AdminExtensionEntity(PromptContext.resource(env, datastores, states)),
      AdminExtensionEntity(Prompt.resource(env, datastores, states)),
      AdminExtensionEntity(PromptTemplate.resource(env, datastores, states)),
      AdminExtensionEntity(LlmToolFunction.resource(env, datastores, states)),
      AdminExtensionEntity(EmbeddingModel.resource(env, datastores, states)),
      AdminExtensionEntity(EmbeddingStore.resource(env, datastores, states)),
      AdminExtensionEntity(McpConnector.resource(env, datastores, states)),
      AdminExtensionEntity(McpVirtualServer.resource(env, datastores, states)),
      AdminExtensionEntity(McpStudioWorkspace.resource(env, datastores, states)),
      AdminExtensionEntity(McpApp.resource(env, datastores, states)),
      AdminExtensionEntity(McpPublication.resource(env, datastores, states)),
      AdminExtensionEntity(ModerationModel.resource(env, datastores, states)),
      AdminExtensionEntity(DecisionModel.resource(env, datastores, states)),
      AdminExtensionEntity(AudioModel.resource(env, datastores, states)),
      AdminExtensionEntity(OcrModel.resource(env, datastores, states)),
      AdminExtensionEntity(SearchEngine.resource(env, datastores, states)),
      AdminExtensionEntity(ImageModel.resource(env, datastores, states)),
      AdminExtensionEntity(VideoModel.resource(env, datastores, states)),
      AdminExtensionEntity(PersistentMemory.resource(env, datastores, states)),
      AdminExtensionEntity(AiBudget.resource(env, datastores, states)),
      AdminExtensionEntity(A2AServer.resource(env, datastores, states)),
      AdminExtensionEntity(A2AConnector.resource(env, datastores, states)),
    )
  }
}
