package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins

import org.apache.pekko.stream.Materializer
import com.cloud.apim.otoroshi.extensions.aigateway.plugins.AiPluginRefsConfig
import otoroshi.env.Env
import otoroshi.next.plugins.api.*
import otoroshi.next.proxy.NgProxyEngineError
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import play.api.mvc.Results

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

case class OpenAiCompatApiConfig(
  languageModelRefs: Seq[String],
  audioModelRefs: Seq[String],
  imageModelRefs: Seq[String],
  ocrModelRefs: Seq[String],
  embeddingModelRefs: Seq[String],
  moderationModelRefs: Seq[String],
  contextRefs: Seq[String],
  maxSizeUpload: Long,
  decodeImages: Boolean,
  useOpenResponseForResponses: Boolean,
  responseHeaders: Boolean,
  responseHeadersIncludeCosts: Boolean,
  // the MCP virtual server served on `/mcp`, if any. No ref, no MCP endpoint (404).
  mcpServerRef: Option[String] = None,
  // the decision models served on `/systemone` and `/decisions`
  decisionModelRefs: Seq[String] = Seq.empty,
  // how `/messages/count_tokens` is answered for a provider that cannot count the tokens itself (`CountTokensFallback`)
  countTokensFallback: String = "none",
) extends NgPluginConfig {
  def json: JsValue = OpenAiCompatApiConfig.format.writes(this)
}

object OpenAiCompatApiConfig {

  val configFlow: Seq[String] = Seq("language_model_refs", "audio_model_refs", "image_model_refs", "ocr_model_refs", "embedding_model_refs", "moderation_model_refs", "decision_model_refs", "context_refs", "mcp_server_ref", "max_size_upload", "decode_images", "use_open_response_for_responses", "response_headers", "response_headers_include_costs", "count_tokens_fallback")

  def configSchema: Option[JsObject] = Some(Json.obj(
    "count_tokens_fallback" -> CountTokensFallback.configSchema,
    "language_model_refs" -> Json.obj(
      "type" -> "select",
      "array" -> true,
      "label" -> "LLM providers",
      "props" -> Json.obj(
        "optionsFrom" -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/providers",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      ),
    ),
    "audio_model_refs" -> Json.obj(
      "type" -> "select",
      "array" -> true,
      "label" -> "Audio models",
      "props" -> Json.obj(
        "optionsFrom" -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/audio-models",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      ),
    ),
    "image_model_refs" -> Json.obj(
      "type" -> "select",
      "array" -> true,
      "label" -> "Image models",
      "props" -> Json.obj(
        "optionsFrom" -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/image-models",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      ),
    ),
    "ocr_model_refs" -> Json.obj(
      "type" -> "select",
      "array" -> true,
      "label" -> "OCR models",
      "props" -> Json.obj(
        "optionsFrom" -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/ocr-models",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      ),
    ),
    "embedding_model_refs" -> Json.obj(
      "type" -> "select",
      "array" -> true,
      "label" -> "Embedding models",
      "props" -> Json.obj(
        "optionsFrom" -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/embedding-models",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      ),
    ),
    "moderation_model_refs" -> Json.obj(
      "type" -> "select",
      "array" -> true,
      "label" -> "Moderation models",
      "props" -> Json.obj(
        "optionsFrom" -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/moderation-models",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      ),
    ),
    "decision_model_refs" -> Json.obj(
      "type" -> "select",
      "array" -> true,
      "label" -> "Decision models",
      "props" -> Json.obj(
        "optionsFrom" -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/decision-models",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      ),
    ),
    "context_refs" -> Json.obj(
      "type" -> "select",
      "array" -> true,
      "label" -> "Prompt contexts",
      "props" -> Json.obj(
        "optionsFrom" -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/prompt-contexts",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      ),
    ),
    "mcp_server_ref" -> Json.obj(
      "type" -> "select",
      "label" -> "MCP virtual server",
      "help" -> "Serve this MCP virtual server on the /mcp endpoint of this route. Without it, /mcp returns 404",
      "props" -> Json.obj(
        "help" -> "Serve this MCP virtual server on the /mcp endpoint of this route. Without it, /mcp returns 404",
        "optionsFrom" -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/mcp-virtual-servers",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      ),
    ),
    "max_size_upload" -> Json.obj(
      "type" -> "number",
      "label" -> "Max file upload size (bytes)"
    ),
    "decode_images" -> Json.obj(
      "type" -> "bool",
      "label" -> "Decode base64 images",
      "help" -> "Only work for single image results base64 encoded",
      "props" -> Json.obj(
        "help" -> "Only work for single image results base64 encoded",
      )
    ),
    "use_open_response_for_responses" -> Json.obj(
      "type" -> "bool",
      "label" -> "Use OpenResponse proxy for /responses",
      "help" -> "Use the OpenResponse proxy instead of the default OpenAI Responses proxy for the /responses endpoint",
    ),
    "response_headers" -> Json.obj(
      "type" -> "bool",
      "label" -> "Expose x-otoroshi-llm-* response headers",
      "help" -> "Add model, provider, token usage, latency and cost as x-otoroshi-llm-* response headers (non-streaming responses only)",
    ),
    "response_headers_include_costs" -> Json.obj(
      "type" -> "bool",
      "label" -> "Include cost headers",
      "help" -> "Include the x-otoroshi-llm-*cost headers (only used when 'Expose x-otoroshi-llm-* response headers' is on)",
    ),
  ))

  val default = OpenAiCompatApiConfig(
    languageModelRefs = Seq.empty,
    audioModelRefs = Seq.empty,
    imageModelRefs = Seq.empty,
    ocrModelRefs = Seq.empty,
    embeddingModelRefs = Seq.empty,
    moderationModelRefs = Seq.empty,
    contextRefs = Seq.empty,
    maxSizeUpload = 100 * 1024 * 1024,
    decodeImages = false,
    useOpenResponseForResponses = false,
    responseHeaders = false,
    responseHeadersIncludeCosts = true
  )

  val format = new Format[OpenAiCompatApiConfig] {
    override def writes(o: OpenAiCompatApiConfig): JsValue = Json.obj(
      "language_model_refs" -> o.languageModelRefs,
      "audio_model_refs" -> o.audioModelRefs,
      "image_model_refs" -> o.imageModelRefs,
      "ocr_model_refs" -> o.ocrModelRefs,
      "embedding_model_refs" -> o.embeddingModelRefs,
      "moderation_model_refs" -> o.moderationModelRefs,
      "decision_model_refs" -> o.decisionModelRefs,
      "context_refs" -> o.contextRefs,
      "max_size_upload" -> o.maxSizeUpload,
      "decode_images" -> o.decodeImages,
      "use_open_response_for_responses" -> o.useOpenResponseForResponses,
      "response_headers" -> o.responseHeaders,
      "response_headers_include_costs" -> o.responseHeadersIncludeCosts,
      "mcp_server_ref" -> o.mcpServerRef.map(_.json).getOrElse(JsNull).asValue,
      "count_tokens_fallback" -> o.countTokensFallback,
    )
    override def reads(json: JsValue): JsResult[OpenAiCompatApiConfig] = Try {
      OpenAiCompatApiConfig(
        languageModelRefs = json.select("language_model_refs").asOpt[Seq[String]].getOrElse(Seq.empty),
        audioModelRefs = json.select("audio_model_refs").asOpt[Seq[String]].getOrElse(Seq.empty),
        imageModelRefs = json.select("image_model_refs").asOpt[Seq[String]].getOrElse(Seq.empty),
        ocrModelRefs = json.select("ocr_model_refs").asOpt[Seq[String]].getOrElse(Seq.empty),
        embeddingModelRefs = json.select("embedding_model_refs").asOpt[Seq[String]].getOrElse(Seq.empty),
        moderationModelRefs = json.select("moderation_model_refs").asOpt[Seq[String]].getOrElse(Seq.empty),
        contextRefs = json.select("context_refs").asOpt[Seq[String]].getOrElse(Seq.empty),
        maxSizeUpload = json.select("max_size_upload").asOpt[Long].getOrElse(default.maxSizeUpload),
        decodeImages = json.select("decode_images").asOpt[Boolean].getOrElse(false),
        useOpenResponseForResponses = json.select("use_open_response_for_responses").asOpt[Boolean].getOrElse(false),
        responseHeaders = json.select("response_headers").asOpt[Boolean].getOrElse(false),
        responseHeadersIncludeCosts = json.select("response_headers_include_costs").asOpt[Boolean].getOrElse(true),
        mcpServerRef = json.select("mcp_server_ref").asOpt[String].map(_.trim).filter(_.nonEmpty),
        decisionModelRefs = json.select("decision_model_refs").asOpt[Seq[String]].getOrElse(Seq.empty),
        countTokensFallback = CountTokensFallback.of(json.select("count_tokens_fallback").asOpt[String]),
      )
    } match {
      case Failure(exception) => JsError(exception.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

class OpenAiCompatApi extends NgBackendCall {

  override def name: String = "Cloud APIM - LLM OpenAI Compatible API (unified)"
  override def description: Option[String] = "Unified OpenAI compatible API backend that routes to the appropriate handler based on the request path".some
  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))
  override def steps: Seq[NgStep] = Seq(NgStep.CallBackend)
  override def useDelegates: Boolean = false
  override def defaultConfigObject: Option[NgPluginConfig] = Some(OpenAiCompatApiConfig.default)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = OpenAiCompatApiConfig.configFlow
  override def configSchema: Option[JsObject] = OpenAiCompatApiConfig.configSchema

  override def start(env: Env): Future[Unit] = {
    env.adminExtensions.extension[AiExtension].foreach { ext =>
      ext.logger.info("the 'LLM OpenAI Compatible API' plugin is available !")
    }
    ().vfuture
  }

  /**
   * The MCP virtual server this route exposes, if any. A missing or disabled server is no server: `/mcp`
   * answers 404 rather than serving an empty tool list.
   */
  private def mcpServerConfig(config: OpenAiCompatApiConfig)(using env: Env): Option[McpProxyEndpointConfig] = {
    for {
      ref    <- config.mcpServerRef
      ext    <- env.adminExtensions.extension[AiExtension]
      server <- ext.states.mcpVirtualServer(ref) if server.enabled
    } yield server.config.copy(resolvedFrom = server.id.some)
  }

  override def callBackend(ctx: NgbBackendCallContext, delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val config = ctx.cachedConfig(internalName)(OpenAiCompatApiConfig.format).getOrElse(OpenAiCompatApiConfig.default)
    val path = ctx.request.path
    val method = ctx.request.method.toUpperCase()
    val result: Future[Either[NgProxyEngineError, BackendCallResponse]] = if (path.endsWith("/mcp")) {
      // Served by the same Streamable HTTP server as the dedicated MCP endpoint plugin, so the route exposes
      // its tools to MCP clients with the keys that already call its models. Every method goes through it:
      // it answers 405 with `Allow: POST` itself, which is what a client probing for a GET stream expects.
      mcpServerConfig(config) match {
        // the server asks for its own sign in here too, on top of what the route asks for
        case Some(mcpConfig) => McpOAuthFilterUtils.access(ctx, mcpConfig).flatMap {
          case NgAccess.NgDenied(result) => NgProxyEngineError.NgResultProxyEngineError(result).leftf
          case NgAccess.NgAllowed        => McpStreamableHttpServer.handle(
            ctx.copy(user = ctx.attrs.get(otoroshi.plugins.Keys.UserKey).orElse(ctx.user)),
            McpProxyEndpointBackend(mcpConfig.copy(protocolVersion = mcpConfig.protocolVersion.orElse("2026-07-28".some)))
          )
        }
        case None            => Left(NgProxyEngineError.NgResultProxyEngineError(Results.NotFound(Json.obj(
          "error" -> "not_found",
          "error_details" -> "no MCP virtual server is exposed on this route"
        )))).vfuture
      }

    } else if (method == "GET" && path.endsWith("/contexts")) {
      val contexts = env.adminExtensions.extension[AiExtension].map(_.states.allContexts()).getOrElse(Seq.empty)
        .filter(c => config.contextRefs.contains(c.id))
        .map(c => Json.obj("id" -> c.id, "name" -> c.name))
      Right(BackendCallResponse(NgPluginHttpResponse.fromResult(Results.Ok(JsArray(contexts))), None)).vfuture

    } else if (method == "GET" && path.endsWith("/models")) {
      // every model the route serves: its text providers, and the entities of the other model types
      val providerConfig = AiPluginRefsConfig(config.languageModelRefs)
      OpenAiCompatProvidersWithModels.handleRequest(providerConfig, ctx, config.some)

    } else if (method == "GET" && path.endsWith("/providers")) {
      // Catalog of every provider type Otoroshi LLM supports, with its capabilities (text, audio,
      // image, ocr, embedding, moderation, video, decision). Filter with one or more `capabilities` query
      // params (repeatable and/or comma-separated); a provider must expose ALL of them to match.
      LlmProvidersCatalog.handleRequest(ctx)

    } else if (method == "GET" && path.endsWith("/model-capabilities")) {
      // List of model types (modalities) Otoroshi LLM supports, each with the providers exposing it.
      LlmModelCapabilities.handleRequest(ctx)

    } else if (method == "POST" && path.endsWith("/audio/speech")) {
      val audioConfig = OpenAICompatTextToSpeechConfig(config.audioModelRefs)
      OpenAICompatTextToSpeech.handleRequest(audioConfig, ctx)

    } else if (method == "POST" && path.endsWith("/audio/transcriptions")) {
      val audioConfig = OpenAICompatSpeechToTextConfig(config.audioModelRefs, config.maxSizeUpload)
      OpenAICompatSpeechToText.handleRequest(audioConfig, ctx)

    } else if (method == "POST" && path.endsWith("/audio/translations")) {
      val audioConfig = OpenAICompatSpeechToTextConfig(config.audioModelRefs, config.maxSizeUpload)
      OpenAICompatTranslation.handleRequest(audioConfig, ctx)

    } else if (method == "POST" && path.endsWith("/images/generations")) {
      val imageConfig = OpenAiCompatImagesGenConfig(config.imageModelRefs, config.decodeImages)
      OpenAICompatImagesGen.handleRequest(imageConfig, ctx)

    } else if (method == "POST" && path.endsWith("/images/edits")) {
      val imageConfig = OpenAICompatImagesEditConfig(config.imageModelRefs, config.maxSizeUpload)
      OpenAICompatImagesEdit.handleRequest(imageConfig, ctx)

    } else if (method == "POST" && path.endsWith("/embeddings")) {
      val embeddingConfig = OpenAICompatEmbeddingConfig(config.embeddingModelRefs)
      OpenAICompatEmbedding.handleRequest(embeddingConfig, ctx)

    } else if (method == "POST" && path.endsWith("/moderations")) {
      val moderationConfig = OpenAICompatModerationConfig(config.moderationModelRefs)
      OpenAICompatModeration.handleRequest(moderationConfig, ctx)

    } else if (method == "POST" && path.endsWith("/systemone")) {
      // decision models speak the System One api of TypeSafe, whose sdks call `<base url>/v1/systemone`
      val decisionConfig = DecisionModelsConfig(config.decisionModelRefs)
      DecisionModels.handleRequest(decisionConfig, ctx)

    } else if (method == "POST" && path.endsWith("/decisions")) {
      // the same decision models, with the decisions api of OpenAI
      val decisionConfig = DecisionModelsConfig(config.decisionModelRefs)
      OpenAICompatDecisions.handleRequest(decisionConfig, ctx)

    } else if (method == "POST" && path.endsWith("/ocr")) {
      val ocrConfig = OpenAICompatOcrConfig(config.ocrModelRefs, config.maxSizeUpload)
      OpenAICompatOcr.handleRequest(ocrConfig, ctx)

    } else if (method == "POST" && path.endsWith("/responses")) {
      val providerConfig = AiPluginRefsConfig(config.languageModelRefs)
      if (config.useOpenResponseForResponses) {
        OpenResponseCompatProxy.handleRequest(providerConfig, ctx)
      } else {
        OpenAiResponsesProxy.handleRequest(providerConfig, ctx)
      }

    } else if (method == "POST" && path.endsWith("/open-responses")) {
      val providerConfig = AiPluginRefsConfig(config.languageModelRefs)
      OpenResponseCompatProxy.handleRequest(providerConfig, ctx)

    } else if (method == "POST" && path.endsWith("/oai-responses")) {
      val providerConfig = AiPluginRefsConfig(config.languageModelRefs)
      OpenAiResponsesProxy.handleRequest(providerConfig, ctx)

    } else if (method == "POST" && path.endsWith("/chat/completions")) {
      val providerConfig = AiPluginRefsConfig(config.languageModelRefs)
      OpenAiCompatProxy.handleRequest(providerConfig, ctx)

    } else if (method == "POST" && path.endsWith("/messages/count_tokens")) {
      val providerConfig = AiPluginRefsConfig(config.languageModelRefs)
      AnthropicTokenCounter.handleRequest(providerConfig, config.countTokensFallback, ctx)

    } else if (method == "POST" && path.endsWith("/messages")) {
      val providerConfig = AiPluginRefsConfig(config.languageModelRefs)
      AnthropicCompatProxy.handleRequest(providerConfig, ctx)

    } else {
      Left(NgProxyEngineError.NgResultProxyEngineError(Results.NotFound(Json.obj("error" -> "not_found", "error_details" -> s"no handler found for ${method} ${path}")))).vfuture
    }
    // integrate the AiLlmResponseHeaders feature: enrich successful responses with x-otoroshi-llm-*
    // headers (model, provider, tokens, latency, cost). No-op when there is no LLM data for the call.
    if (config.responseHeaders) {
      result.map {
        case Right(bcr) =>
          val extra = AiLlmResponseHeaders.computeHeaders(ctx.attrs, "x-otoroshi-llm-", config.responseHeadersIncludeCosts)
          if (extra.isEmpty) Right(bcr)
          else Right(bcr.copy(response = bcr.response.copy(headers = bcr.response.headers ++ extra)))
        case left => left
      }
    } else {
      result
    }
  }
}
