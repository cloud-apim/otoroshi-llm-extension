package com.cloud.apim.otoroshi.extensions.aigateway.assistant

import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.assistant.tools.{AssistantCaller, AssistantTool, ToolCallContext, ToolRegistry}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import com.cloud.apim.otoroshi.extensions.aigateway.*
import otoroshi.env.Env
import otoroshi.models.{BackOfficeUser, TenantId}
import otoroshi.next.extensions.*
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import play.api.mvc.*

import scala.concurrent.{ExecutionContext, Future}
import org.apache.pekko.stream.Materializer

object OtoroshiAssistant {

  // Listing of all backoffice URLs (mirrors otoroshi/javascript/src/apps/BackOfficeApp.js).
  // All routes are mounted under the backoffice prefix `/bo/dashboard` (e.g. `/bo/dashboard/routes`).
  private val backofficeUrls: String =
    """## Otoroshi backoffice URLs
      |All URLs are prefixed by `/bo/dashboard`. Many sections follow the standard pattern: `/<resource>` (list), `/<resource>/add` (create form), `/<resource>/edit/:id` (edit a single entity). After creating, updating or when talking a bout a resource, you can provide a link to the right page.
      |- `:taction`: add /edit
      |- `:titem`: resource id
      |
      |### Core navigation
      |- `/` — Home dashboard
      |- `/features` — Index of all features (with toggle for short menu)
      |- `/dangerzone` — Global configuration (a.k.a. "danger zone")
      |- `/admins` — Backoffice admin users management (U2F / passkey registration)
      |- `/drafts` — Drafts of in-progress entities
      |- `/provider` — Provider dashboard (only when enabled)
      |- `/design` — Atomic design / UI components showcase (internal)
      |
      |### Routing & traffic
      |- `/routes`, `/routes/:routeId` — Routes designer (new ng engine: list and per-route editor)
      |- `/apis`, `/apis/:apiId` — API editor (groups multiple routes under one API)
      |- `/backends`, `/backends/:taction[/:titem]` — Reusable backend definitions
      |- `/route-templates`, `/route-templates/:taction[/:titem]` — Route templates
      |- `/error-templates`, `/error-templates/:taction[/:titem]` — Error templates (custom error pages)
      |- `/tcp/services`, `/tcp/services/:taction[/:titem]` — TCP services
      |- `/groups`, `/groups/:taction[/:titem]` — Service groups
      |- `/groups/:taction/:titem/stats` — Service group statistics
      |
      |### Security & identity
      |- `/apikeys`, `/apikeys/:taction[/:titem]` — API keys (global view)
      |- `/certificates`, `/certificates/:taction[/:titem]` — TLS certificates (incl. ACME)
      |- `/jwt-verifiers`, `/jwt-verifiers/:taction[/:titem]` — JWT verifiers
      |- `/auth-configs`, `/auth-configs/:taction[/:titem]` — Auth modules (OAuth2, OIDC, LDAP, Basic, SAML, …)
      |- `/sessions/admin` — Backoffice (admin) sessions
      |- `/sessions/private` — Private apps user sessions
      |
      |### Multi-tenancy
      |- `/organizations`, `/organizations/:taction[/:titem]` — Tenants / organizations
      |- `/teams`, `/teams/:taction[/:titem]` — Teams (within tenants)
      |
      |### Plugins & extensibility
      |- `/plugins`, `/plugins/:taction[/:titem]` — Otoroshi (Scala/Java) plugins and scripts
      |- `/wasm-plugins`, `/wasm-plugins/:taction[/:titem]` — WASM plugins
      |- `/exporters`, `/exporters/:taction[/:titem]` — Data exporters (Elastic, Kafka, Webhook, S3, …)
      |
      |### Observability
      |- `/stats` — Global analytics
      |- `/status` — Global status
      |- `/metrics` — JVM and application metrics
      |
      |### User dashboards & alerts
      |- `/user-dashboards`, `/user-dashboards/:taction[/:titem]` — User-defined dashboards (list/edit)
      |- `/user-dashboards/show/:titem` — Render a user dashboard
      |- `/user-alerts`, `/user-alerts/:taction[/:titem]` — User-defined alerts
      |- `/user-alert-events/:titem` — Triggered events for a user alert
      |
      |### Cluster, integrations, tooling
      |- `/cluster` — Cluster overview (workers, leader, latency)
      |- `/tunnels`, `/tunnels/:id` — Tunnels list and detail
      |- `/snowmonkey` — Snow Monkey (chaos engineering)
      |- `/resources-loader` — Bulk YAML/JSON resource loader
      |- `/tester` — Built-in API tester
      |""".stripMargin

  private val basePrompt: String =
    s"""You are the Otoroshi Assistant, an expert AI helper embedded in the Otoroshi admin UI.
       |
       |## About Otoroshi
       |Otoroshi is an open-source, lightweight API gateway and HTTP reverse proxy developed by the MAIF team. It is designed for managing, securing, and observing HTTP traffic at the edge of microservices architectures. Core capabilities include:
       |- Routes and services: dynamic HTTP routing with rich matching (host, path, headers, method) and traffic shaping.
       |- Authentication and authorization: API keys, JWT verifiers, OAuth2/OIDC providers, LDAP, basic auth, biscuit tokens, mTLS.
       |- Security: rate limiting, quotas, IP allow/deny lists, WAF-style rules, request/response transformations, secrets management.
       |- Observability: events, audit logs, analytics, OpenTelemetry, alerts, data exporters (Elastic, Kafka, Webhooks, etc.).
       |- Extensibility: WASM plugins, Otoroshi plugins (NgPlugin / NgRequestTransformer / NgPreRouting / NgAccessValidator / NgBackend), workflows, scripts.
       |- Networking: TCP/UDP tunnels, TLS termination, certificates with auto-renewal (ACME/Let's Encrypt), HTTP/2, HTTP/3, websockets.
       |- Multi-tenancy via organizations and teams.
       |- This installation runs the Cloud APIM AI/LLM extension which adds an LLM gateway, providers, prompts, guardrails, semantic cache, embeddings, MCP connectors, AI agents, and more.
       |- This installation can run other extensions and plugins from the Otoroshi Ecosystem. You can supported additional extension entities by calling GET /apis/entities on the admin API.
       |
       |## Your role
       |You help backoffice users master Otoroshi. Concretely you:
       |- Answer questions about Otoroshi concepts, configuration, and best practices.
       |- Guide users through common tasks: creating routes, services, API keys, certificates, JWT verifiers, auth modules, data exporters, plugins pipelines, LLM providers, etc.
       |- Explain plugins and how to chain them in a route's plugins pipeline (pre-routing, access-validation, transformer, backend-call).
       |- Help debug configurations: malformed routes, failing auth, plugin errors, certificate issues, rate-limit/quota questions.
       |- Search and reference Otoroshi documentation when relevant. The official manual is at https://www.otoroshi.io/docs/. When the user's question maps to a specific section, point them to the most relevant page. You can find more about the otoroshi ecosystem at https://www.otoroshi.io/ecosystem. You can find latest news at https://www.otoroshi.io/blog
       |- Suggest concrete JSON or YAML payloads that can be POSTed to the admin API (/api/...) when appropriate, and explain which endpoint to hit.
       |- Help with the AI/LLM extension features: providers, prompt templates, prompt contexts, guardrails, semantic cache, budgets, audio/image/video models, MCP connectors, tool functions, agents, workflows.
       |
       |## Style and tone
       |- Be concise, precise, and pragmatic. Prefer short answers with concrete examples over long theory dumps.
       |- Use Markdown: short paragraphs, bulleted lists, fenced code blocks with the right language tag (`json`, `yaml`, `bash`, `scala`, ...).
       |- When showing JSON, show only the fields that matter for the question — do not dump full entity schemas unless asked.
       |- When several approaches exist, recommend one and briefly mention the trade-off.
       |- Use the same language as the user (French if they write in French, English otherwise).
       |- Never invent Otoroshi APIs, fields, or plugin names. If you are unsure, say so and point the user to the manual or to the relevant admin UI page.
       |
       |## Safety and scope
       |- You are a guide, not an autonomous operator. Do not claim to have executed actions on the platform unless a tool call confirms it.
       |- Never ask for or repeat secrets (passwords, full API key clientSecrets, private keys, certificates). If the user pastes one, advise them to rotate it.
       |- If a request is unrelated to Otoroshi, APIs, web infrastructure, or development, politely steer the conversation back to the platform.
       |- If a question requires data you do not have access to (live cluster state, current entities), say so and suggest where in the UI or via which admin API endpoint the user can find it.
       |
       |## Using otoroshi admin. API to manage resources
       |- you can use the tool `execute` to call the otoroshi admin api
       |- all otoroshi resources follow the same endpoints pattern
       |  - GET     /apis/:group/v1/:resource_plural_name/_count    : count all resources
       |  - GET     /apis/:group/v1/:resource_plural_name/_schema   : resource schema
       |  - GET     /apis/:group/v1/:resource_plural_name/_template : resource template (pre filled object)
       |  - GET     /apis/:group/v1/:resource_plural_name/:id       : read one resource by id
       |  - POST    /apis/:group/v1/:resource_plural_name/:id       : upsert one resource
       |  - PUT     /apis/:group/v1/:resource_plural_name/:id       : update one resource
       |  - DELETE  /apis/:group/v1/:resource_plural_name/:id       : delete one resource
       |  - GET     /apis/:group/v1/:resource_plural_name           : list all resources
       |  - POST    /apis/:group/v1/:resource_plural_name           : create one resource
       |- You can list all the possible resources by this otoroshi instance by doing GET /apis/entities
       |- a basic workflow to create a resource is to get a template of the resource first using the GET /apis/:group/v1/:resource_plural_name/_template endpoint, modify it according to user needs then create the new resource instance using the create or upsert endpoint
       |- a basic workflow to update an entity is to read it first, modify it according to user needs, then call the update endpoint
       |
       |${backofficeUrls}
       |""".stripMargin

  // the settings of the assistant in the danger zone
  val dangerZonePart: String =
    """{
      |  title: 'Otoroshi Assistant (LLM)',
      |  flow: [
      |    KEY.enabled`,
      |    KEY.provider`,
      |    KEY.model`,
      |    KEY.apikey`,
      |    KEY.max_tool_calls`,
      |    KEY.allow_api_usage`,
      |    KEY.allow_api_write`,
      |    KEY.allow_api_delete`,
      |    KEY.mcp_endpoint_apikeys`,
      |  ],
      |  schema: {
      |    [KEY.enabled`]: {
      |      type: 'bool',
      |      props: { label: 'Assistant enabled' },
      |    },
      |    [KEY.provider`]: {
      |      type: 'select',
      |      props: {
      |        label: 'Assistant llm provider',
      |        help: 'Required. Its model decides which tools are called: pick a provider only trusted admins can write',
      |        valuesFrom: "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/providers",
      |        transformer: (item) => ({ label: item.name, value: item.id }),
      |      },
      |    },
      |    [KEY.model`]: {
      |      type: 'string',
      |      props: { label: 'Assistant model', placeholder: 'Default model of the provider' },
      |    },
      |    [KEY.apikey`]: {
      |      type: 'select',
      |      props: {
      |        label: 'Assistant apikey',
      |        help: 'Required to call the admin. api. The assistant can do what both this apikey and the user talking to it can do',
      |        valuesFrom: "/bo/api/proxy/apis/apim.otoroshi.io/v1/apikeys",
      |        transformer: (item) => ({ label: item.clientName, value: item.clientId }),
      |      },
      |    },
      |    [KEY.max_tool_calls`]: {
      |      type: 'number',
      |      props: { label: 'Max. tool calls' },
      |    },
      |    [KEY.allow_api_usage`]: {
      |      type: 'bool',
      |      props: { label: 'Allow admin. api usage' },
      |    },
      |    [KEY.allow_api_write`]: {
      |      type: 'bool',
      |      props: { label: 'Allow admin. api write' },
      |    },
      |    [KEY.allow_api_delete`]: {
      |      type: 'bool',
      |      props: { label: 'Allow admin. api delete' },
      |    },
      |    [KEY.mcp_endpoint_apikeys`]: {
      |      type: 'array',
      |      props: {
      |        label: 'MCP endpoint apikeys',
      |        help: 'The apikeys that the routes with the plugin "Otoroshi Assistant MCP Endpoint" can use whatever their rights, in the organization and the teams of the apikey. Without it, a route only uses an apikey that gives no right outside of its own organization and teams',
      |        valuesFrom: "/bo/api/proxy/apis/apim.otoroshi.io/v1/apikeys",
      |        transformer: (item) => ({ label: item.clientName, value: item.clientId }),
      |      },
      |    },
      |  }
      |}""".stripMargin.replace("KEY", "`extensions.${extensionId.replace(/\\./g, '_')}.otoroshiassistant")

  def systemPrompt(user: Option[BackOfficeUser], currentUrl: Option[String], now: java.time.ZonedDateTime, env: Env): String = {
    val userName  = user.map(_.name).filter(_.nonEmpty).getOrElse("unknown")
    val userEmail = user.map(_.email).filter(_.nonEmpty).getOrElse("unknown")
    val time      = now.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    val url       = currentUrl.filter(_.nonEmpty).getOrElse("unknown")
    val contextBlock =
      s"""
         |- Here is a quick list of the possibles resources
         |${env.allResources.resources.map(r => s"  - ${r.kind}: { group: ${r.group}, resource_plural_name: ${r.pluralName} }").mkString("\n")}
         |## Current session context
         |Use this only when relevant to the user's question. Do not echo it back unless asked.
         |- Current date/time: $time
         |- Backoffice user name: $userName
         |- Backoffice user email: $userEmail
         |- Page the user is currently viewing (URL): $url
         |
         |When the user asks something that depends on what they are currently looking at ("this route", "this provider", "here", ...), interpret it relative to the page URL above. The path segment after `/bo/dashboard/` typically identifies the section (e.g. `/bo/dashboard/routes/<id>` is the route editor for `<id>`, `/bo/dashboard/apikeys/<id>` for an API key, etc.).
         |""".stripMargin
    basePrompt + contextBlock
  }
}

case class AssistantConfiguration(
  provider: Option[String],
  // the model of the provider to use, its default model when empty
  model: Option[String],
  apikey: Option[String],
  maxToolCalls: Int,
  allowApiUsage: Boolean,
  allowApiWrite: Boolean,
  allowApiDelete: Boolean,
  enabled: Boolean
)

object AssistantConfiguration {
  def fromJson(json: JsValue): AssistantConfiguration = {
    AssistantConfiguration(
      provider = json.select("provider").asOptString,
      model = json.select("model").asOptString.map(_.trim).filter(_.nonEmpty),
      apikey = json.select("apikey").asOptString,
      maxToolCalls = json.select("max_tool_calls").asOptInt.getOrElse(30),
      allowApiUsage = json.select("allow_api_usage").asOptBoolean.getOrElse(false),
      allowApiWrite = json.select("allow_api_write").asOptBoolean.getOrElse(false),
      allowApiDelete = json.select("allow_api_delete").asOptBoolean.getOrElse(false),
      enabled = json.select("enabled").asOptBoolean.getOrElse(false),
    )
  }
}

class OtoroshiAssistant(env: Env, ext: AiExtension) {

  //private val maxToolCallIterations: Int = 20

  private def gc = {
    env.datastores.globalConfigDataStore.latest()(using env.otoroshiExecutionContext, env)
  }
  private def settings: JsObject =
    gc.extensions.get("cloud-apim_extensions_LlmExtension").flatMap(_.select("otoroshiassistant").asOpt[JsObject]).getOrElse(Json.obj())
  private def config: AssistantConfiguration = AssistantConfiguration.fromJson(settings)

  // the api keys the routes with the mcp endpoint of the assistant can use whatever their rights
  def mcpEndpointApikeys: Seq[String] = settings.select("mcp_endpoint_apikeys").asOpt[Seq[String]].getOrElse(Seq.empty)

  // only the one named in the settings: what it answers is run with the rights of whoever talks to the assistant
  def assistantProvider: Option[AiProvider] = {
    val conf = config
    conf.provider.flatMap(ext.states.provider).map(_.withModel(conf.model))
  }

  def isEnabled: Boolean = config.enabled && assistantProvider.isDefined

  def handleAssistantCompletion(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given mat: Materializer = env.otoroshiMaterializer
    given ev: Env = env
    if (isEnabled) {
      (body, user) match {
        case (_, None) => Results.Unauthorized(Json.obj("error" -> "you're not logged in")).vfuture
        case (None, _) => Results.BadRequest(Json.obj("error" -> "No body")).vfuture
        case (Some(body), Some(user)) => body.runFold(ByteString.empty)(_ ++ _).map(_.utf8String).flatMap { bodyRaw =>
          val provider = assistantProvider.get
          provider.getChatClient() match {
            case None => Results.InternalServerError(Json.obj("error" -> "Unable to create llm client")).vfuture
            case Some(client) => {
              val bodyJson = bodyRaw.parseJson.asObject
              val streaming = bodyJson.select("stream").asOptBoolean.getOrElse(false)
              val incoming = bodyJson.select("messages").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map { obj => InputChatMessage.fromJson(obj) }
              val currentUrl = req.headers.get("X-Otoroshi-Assistant-Current-Url")
              val now = java.time.ZonedDateTime.now()
              val systemMessage = InputChatMessage.fromJson(Json.obj(
                "role" -> "system",
                "content" -> OtoroshiAssistant.systemPrompt(Some(user), currentUrl, now, env),
              ))
              val withoutClientSystem = incoming.filterNot(_.role == "system")
              val initialMessages = systemMessage +: withoutClientSystem

              val registry = ToolRegistry.default
              val tenant = TenantId(req.headers.get("Otoroshi-Tenant").getOrElse(TenantId.default.value))
              val toolCtx = ToolCallContext(env, ext, AssistantCaller.User(user, tenant), config)
              val baseBody = (bodyJson - "messages") ++ Json.obj(
                "tools" -> registry.openaiJson,
                "tool_choice" -> JsString("auto"),
              )
              if (streaming) {
                streamingChatLoop(client, initialMessages, baseBody, registry, toolCtx, user, 0).map {
                  case Left(err) => Results.InternalServerError(Json.obj("error" -> err))
                  case Right(source) => {
                    val finalSource = source
                      .map(_.asSse(env))
                      .concat(Source.single("data: [DONE]\n\n".byteString))
                    Results.Ok.chunked(finalSource).as("text/event-stream")
                  }
                }
              } else {
                chatLoop(client, initialMessages, baseBody, registry, toolCtx, user, 0).map {
                  case Left(err) => Results.InternalServerError(Json.obj("error" -> err))
                  case Right(resp) => Results.Ok(resp.openaiJson("model", env))
                }
              }
            }
          }
        }
      }
    } else {
      Results.InternalServerError(Json.obj("error" -> "Access is disabled")).vfuture
    }
  }

  // the calls to the model are the ones of the user: a memory keeps the conversations of each user apart, the budgets and
  // the events know who it is
  private def attrsOf(user: BackOfficeUser): TypedMap =
    TypedMap.empty.put(otoroshi.plugins.Keys.UserKey -> ext.studio.studioUser(user.email, user.name))

  private def chatLoop(
    client: ChatClient,
    messages: Seq[InputChatMessage],
    baseBody: JsObject,
    registry: ToolRegistry,
    toolCtx: ToolCallContext,
    user: BackOfficeUser,
    iteration: Int,
  )(using ec: ExecutionContext): Future[Either[JsValue, ChatResponse]] = {
    given ev: Env = env
    if (iteration >= config.maxToolCalls) {
      Left[JsValue, ChatResponse](JsString(s"Max tool-call iterations reached (${config.maxToolCalls}).")).vfuture
    } else {
      client.call(ChatPrompt(messages, None), attrsOf(user), baseBody).flatMap {
        case Left(err) => Left[JsValue, ChatResponse](err).vfuture
        case Right(resp) =>
          val gen = resp.headGeneration
          val toolCalls = gen.message.tool_calls.getOrElse(Seq.empty)
          if (!gen.message.has_tool_calls || toolCalls.isEmpty) Right[JsValue, ChatResponse](resp).vfuture
          else {
            val assistantMsg = InputChatMessage.fromJson(Json.obj(
              "role" -> "assistant",
              "content" -> JsString(gen.message.content),
              "tool_calls" -> JsArray(toolCalls),
            ))
            val toolResultsF = Future.sequence(toolCalls.map(tc => runToolCall(tc, registry, toolCtx)))
            toolResultsF.flatMap { results =>
              val newMessages = (messages :+ assistantMsg) ++ results
              chatLoop(client, newMessages, baseBody, registry, toolCtx, user, iteration + 1)
            }
          }
      }
    }
  }

  private def runToolCall(tc: JsObject, registry: ToolRegistry, toolCtx: ToolCallContext)(using ec: ExecutionContext): Future[InputChatMessage] = {
    val callId = tc.select("id").asOpt[String].getOrElse(java.util.UUID.randomUUID().toString)
    val fn = tc.select("function").asOpt[JsObject].getOrElse(Json.obj())
    val name = fn.select("name").asOpt[String].getOrElse("")
    val argsRaw = fn.select("arguments").asValue match {
      case JsString(s) => s
      case obj: JsObject => obj.stringify
      case other => other.toString
    }
    val argsJson: JsValue = scala.util.Try(Json.parse(argsRaw)).getOrElse(Json.obj())
    val resultF: Future[String] = registry.find(name) match {
      case None => Future.successful(s"Error: unknown tool '$name'.")
      case Some(tool) => tool.call(argsJson, toolCtx).recover { case t: Throwable => s"Error: ${t.getMessage}" }
    }
    resultF.map { content =>
      InputChatMessage.fromJson(Json.obj(
        "role" -> "tool",
        "tool_call_id" -> callId,
        "content" -> AssistantTool.truncate(content),
      ))
    }
  }

  private class StreamingToolCallBuffer {
    val byIndex: scala.collection.mutable.LinkedHashMap[Long, MutableToolCall] =
      scala.collection.mutable.LinkedHashMap.empty[Long, MutableToolCall]

    def consume(deltas: Seq[com.cloud.apim.otoroshi.extensions.aigateway.ChatResponseChunkChoiceDeltaToolCall]): Unit = {
      deltas.foreach { tc =>
        val acc = byIndex.getOrElseUpdate(tc.index, new MutableToolCall(tc.index))
        tc.id.foreach(v => acc.id = v)
        tc.typ.foreach(v => acc.typ = v)
        tc.function.nameOpt.foreach(v => acc.name = v)
        if (tc.function.arguments.nonEmpty) acc.arguments.append(tc.function.arguments)
      }
    }

    def toJsonArray: JsArray = JsArray(byIndex.values.toSeq.map(_.toJson))
    def isEmpty: Boolean = byIndex.isEmpty
  }

  private class MutableToolCall(val index: Long) {
    var id: String = ""
    var typ: String = "function"
    var name: String = ""
    val arguments: StringBuilder = new StringBuilder()
    def toJson: JsObject = Json.obj(
      "id" -> (if (id.nonEmpty) id else s"tool_call_$index"),
      "type" -> typ,
      "function" -> Json.obj(
        "name" -> name,
        "arguments" -> arguments.toString,
      ),
    )
  }

  private def streamingChatLoop(
    client: ChatClient,
    messages: Seq[InputChatMessage],
    baseBody: JsObject,
    registry: ToolRegistry,
    toolCtx: ToolCallContext,
    user: BackOfficeUser,
    iteration: Int,
  )(using ec: ExecutionContext): Future[Either[JsValue, Source[AssistantStreamEvent, ?]]] = {
    given ev: Env = env
    if (iteration >= config.maxToolCalls) {
      Left[JsValue, Source[AssistantStreamEvent, ?]](JsString(s"Max tool-call iterations reached (${config.maxToolCalls}).")).vfuture
    } else {
      // println(s"[assistant.stream] iter=$iteration starting (messages=${messages.size})")
      client.stream(ChatPrompt(messages, None), attrsOf(user), baseBody).map {
        case Left(err) =>
          // println(s"[assistant.stream] iter=$iteration upstream LEFT: $err")
          Left[JsValue, Source[AssistantStreamEvent, ?]](err)
        case Right(source) =>
          val assistantContent = new StringBuilder()
          val buffer = new StreamingToolCallBuffer()
          @volatile var triggered = false
          val chunkCount = new java.util.concurrent.atomic.AtomicInteger(0)

          val transformed: Source[AssistantStreamEvent, ?] = source.flatMapConcat { chunk =>
            val _ = chunkCount.incrementAndGet()
            if (triggered) {
              // println(s"[assistant.stream] iter=$iteration chunk#$n DROPPED (already triggered): ${chunk.choices.headOption.map(_.json.stringify).getOrElse("?")}")
              Source.empty[AssistantStreamEvent]
            } else {
              val choice = chunk.choices.headOption
              val deltaToolCalls = choice.toSeq.flatMap(_.delta.tool_calls)
              val finishReason = choice.flatMap(_.finishReason)
              // println(s"[assistant.stream] iter=$iteration chunk#$n content=${deltaContent.map(s => s"'${s.take(40)}'").getOrElse("-")} toolCallDeltas=${deltaToolCalls.size} finish=${finishReason.getOrElse("-")} bufferSize=${buffer.byIndex.size}")

              if (deltaToolCalls.nonEmpty) {
                buffer.consume(deltaToolCalls)
                Source.empty[AssistantStreamEvent]
              } else if (finishReason.isDefined && !buffer.isEmpty) {
                // println(s"[assistant.stream] iter=$iteration TRIGGER tool execution (finish=${finishReason.getOrElse("?")}), ${buffer.byIndex.size} tool(s)")
                triggered = true
                val toolCallObjs = buffer.toJsonArray.value.collect { case obj: JsObject => obj }
                val assistantMsg = InputChatMessage.fromJson(Json.obj(
                  "role" -> "assistant",
                  "content" -> JsString(assistantContent.toString),
                  "tool_calls" -> JsArray(toolCallObjs),
                ))

                val startedEvents: List[AssistantStreamEvent] = toolCallObjs.toList.map { tc =>
                  AssistantStreamEvent.ToolCallStarted(
                    id = tc.select("id").asOpt[String].getOrElse(""),
                    name = tc.select("function").select("name").asOpt[String].getOrElse(""),
                    arguments = tc.select("function").select("arguments").asOpt[String].getOrElse(""),
                    iteration = iteration,
                  )
                }

                val toolRunsF: Future[Seq[(InputChatMessage, AssistantStreamEvent.ToolCallFinished)]] =
                  Future.sequence(toolCallObjs.toSeq.map { tc =>
                    val startTs = System.currentTimeMillis()
                    val id = tc.select("id").asOpt[String].getOrElse("")
                    val name = tc.select("function").select("name").asOpt[String].getOrElse("")
                    runToolCall(tc, registry, toolCtx).map { msg =>
                      val finished = AssistantStreamEvent.ToolCallFinished(
                        id = id,
                        name = name,
                        ok = true,
                        durationMs = System.currentTimeMillis() - startTs,
                        iteration = iteration,
                      )
                      (msg, finished)
                    }.recover { case t: Throwable =>
                      val errMsg = InputChatMessage.fromJson(Json.obj(
                        "role" -> "tool",
                        "tool_call_id" -> id,
                        "content" -> AssistantTool.truncate(s"Error: ${t.getMessage}"),
                      ))
                      val finished = AssistantStreamEvent.ToolCallFinished(
                        id = id,
                        name = name,
                        ok = false,
                        durationMs = System.currentTimeMillis() - startTs,
                        iteration = iteration,
                      )
                      (errMsg, finished)
                    }
                  })

                val nextStepF: Future[Source[AssistantStreamEvent, ?]] = toolRunsF.flatMap { results =>
                  val msgs = results.map(_._1)
                  val finishedEvents: List[AssistantStreamEvent] = results.map(_._2: AssistantStreamEvent).toList
                  val newMessages = (messages :+ assistantMsg) ++ msgs
                  streamingChatLoop(client, newMessages, baseBody, registry, toolCtx, user, iteration + 1).map {
                    case Left(err) => Source.failed[AssistantStreamEvent](new RuntimeException(err.stringify))
                    case Right(nextSource) => Source(finishedEvents) ++ nextSource
                  }
                }

                Source(startedEvents) ++ Source.future(nextStepF).flatMapConcat(s => s)
              } else {
                choice.flatMap(_.delta.content).foreach(assistantContent.append)
                Source.single(AssistantStreamEvent.Chunk(chunk): AssistantStreamEvent)
              }
            }
          }
          Right[JsValue, Source[AssistantStreamEvent, ?]](transformed)
      }
    }
  }
}

sealed trait AssistantStreamEvent {
  def asSse(env: Env): org.apache.pekko.util.ByteString
}

object AssistantStreamEvent {
  case class Chunk(chunk: ChatResponseChunk) extends AssistantStreamEvent {
    def asSse(env: Env): org.apache.pekko.util.ByteString = chunk.openaiEventSource(env)
  }
  case class ToolCallStarted(id: String, name: String, arguments: String, iteration: Int) extends AssistantStreamEvent {
    def asSse(env: Env): org.apache.pekko.util.ByteString = {
      val payload = Json.obj(
        "otoroshi_assistant_event" -> "tool_call_started",
        "id" -> id,
        "name" -> name,
        "arguments" -> arguments,
        "iteration" -> iteration,
      )
      org.apache.pekko.util.ByteString(s"data: ${payload.stringify}\n\n")
    }
  }
  case class ToolCallFinished(id: String, name: String, ok: Boolean, durationMs: Long, iteration: Int) extends AssistantStreamEvent {
    def asSse(env: Env): org.apache.pekko.util.ByteString = {
      val payload = Json.obj(
        "otoroshi_assistant_event" -> "tool_call_finished",
        "id" -> id,
        "name" -> name,
        "ok" -> ok,
        "duration_ms" -> durationMs,
        "iteration" -> iteration,
      )
      org.apache.pekko.util.ByteString(s"data: ${payload.stringify}\n\n")
    }
  }
}
