package com.cloud.apim.otoroshi.extensions.aigateway.agents

import org.apache.pekko.stream.scaladsl.Source
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{GuardrailItem, Guardrails}
import com.cloud.apim.otoroshi.extensions.aigateway.*
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import otoroshi.env.Env
import otoroshi.next.workflow.{Node, NodeLike, NoopNode, WorkflowError, WorkflowOperator, WorkflowRun}
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{LlmTokensRateLimits, McpAuditHelper, McpOAuthFilterUtils}
import play.api.libs.json.*
import play.api.libs.typedmap.{TypedEntry, TypedKey}

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try
import org.apache.pekko.stream.Materializer

object InlineFunctions {
  val InlineFunctionsKey = TypedKey[Map[String, InlineFunction]]("cloud-apim.ai-gateway.InlineFunctions")
  val InlineFunctionWfrKey = TypedKey[Option[WorkflowRun]]("cloud-apim.ai-gateway.InlineFunctionsWorkflowRun")
  val InlineMcpWfrKey = TypedKey[Map[String, JsValue]]("cloud-apim.ai-gateway.InlineMcpWorkflowRun")
}

case class InlineFunctionDeclaration(name: String, description: String = "", strict: Boolean = true, parameters: JsObject, required: Seq[String] = Seq.empty)
case class InlineFunction(declaration: InlineFunctionDeclaration, call: Function4[String, TypedMap, Env, ExecutionContext, Future[String]])

case class ToolRef(kind: String, ref: Option[String], node: Option[JsValue])

// An agent started by a tool of another one (`spawn_agent`, `delegate`) works for the same caller: its calls are
// checked, counted and audited like the ones of the agent that starts it.
object StartedAgents {

  // what tells who is calling, among what the extension keeps on a call
  private val callerKeys: Seq[TypedKey[?]] = Seq(
    McpOAuthFilterUtils.McpUserAuthTokenKey, McpOAuthFilterUtils.McpGrantedScopesKey, McpOAuthFilterUtils.McpTokenSubjectKey, McpAuditHelper.ClientNameKey,
  )

  private def ofExtension(key: TypedKey[?]): Boolean =
    key.displayName.exists(n => n.startsWith("cloud-apim.") || n.startsWith("otoroshi-extensions.cloud-apim."))

  // everything otoroshi knows about the request (api key, user, route, token...) and the limits of its route. What the
  // extension writes for a call in progress (provider, model, usage, inline functions...) belongs to this call
  def attrs(outer: TypedMap): TypedMap = {
    val child = TypedMap.empty
    outer.toMap.foreach { case (key, value) =>
      if (!ofExtension(key) || callerKeys.contains(key)) child.put(TypedEntry(key.asInstanceOf[TypedKey[Any]], value))
    }
    LlmTokensRateLimits.inherit(outer, child)
    child
  }

  // counts one more agent in a run: the reason why it can not start, if there is one
  def refusal(started: AtomicInteger, rcfg: AgentRunConfig): Option[String] =
    if (started.incrementAndGet() > rcfg.maxStartedAgents) Some(s"the maximum number of agents started by a run is reached (${rcfg.maxStartedAgents})") else None
}

// Scratchpad data model for agent working memory
case class ScratchpadTask(id: String, title: String, description: String = "", status: String = "todo")
case class ScratchpadPlanStep(id: String, title: String, status: String = "todo")
case class ScratchpadPlan(goal: String, steps: Seq[ScratchpadPlanStep] = Seq.empty)

case class AgentScratchpad(
  tasks: Seq[ScratchpadTask] = Seq.empty,
  plan: Option[ScratchpadPlan] = None,
  notes: Map[String, JsValue] = Map.empty
) {
  def toPromptSection: String = {
    val sb = new StringBuilder
    sb.append("\n\n## Agent Working State\n\n")
    sb.append("### Current Tasks\n")
    if (tasks.isEmpty) sb.append("No tasks yet.\n")
    else tasks.foreach(t => sb.append(s"- [${t.status}] ${t.id}: ${t.title}\n"))
    sb.append("\n### Current Plan\n")
    plan match {
      case None => sb.append("No plan set.\n")
      case Some(p) =>
        sb.append(s"Goal: ${p.goal}\n")
        p.steps.foreach(s => sb.append(s"  ${s.id}. [${s.status}] ${s.title}\n"))
    }
    sb.append("\n### Notes\n")
    if (notes.isEmpty) sb.append("No notes yet.\n")
    else notes.foreach { case (k, v) => sb.append(s"- $k: ${Json.stringify(v)}\n") }
    sb.toString()
  }
}

// Sub-agent profile for spawn_agent tool
case class SubAgentProfile(
  name: String,
  description: String = "",
  instructions: Seq[String] = Seq.empty,
  provider: Option[String] = None,
  model: Option[String] = None,
  modelOptions: Option[JsObject] = None,
  builtInTools: Option[AgentBuiltInTools] = None,
)

object SubAgentProfile {
  def from(json: JsValue): SubAgentProfile = {
    SubAgentProfile(
      name = json.select("name").asString,
      description = json.select("description").asOptString.getOrElse(""),
      instructions = json.select("instructions").asOpt[Seq[String]].orElse(json.select("instructions").asOptString.map(s => Seq(s))).getOrElse(Seq.empty),
      provider = json.select("provider").asOpt[String],
      model = json.select("model").asOpt[String],
      modelOptions = json.select("model_options").asOpt[JsObject],
      builtInTools = json.select("built_in_tools").asOpt[JsObject].map(AgentBuiltInTools.from),
    )
  }
}

// Built-in tools configuration
case class AgentBuiltInTools(
  all: Boolean = false,
  workspace: Boolean = false,
  shell: Boolean = false,
  tasks: Boolean = false,
  plan: Boolean = false,
  memory: Boolean = false,
  agent: Boolean = false,
  http: Boolean = false,
  contentToMarkdown: Boolean = false,
  control: Boolean = false,
  persistentKv: Boolean = false,
  persistentKvUri: Option[String] = None,
  persistentKvNamespace: Option[String] = None,
  include: Seq[String] = Seq.empty,
  exclude: Seq[String] = Seq.empty,
  allowedPaths: Seq[String] = Seq.empty,
  commandTimeout: Int = 30000,
  commandEnv: Seq[String] = Seq.empty,
  subAgents: Seq[SubAgentProfile] = Seq.empty,
) {
  def isEnabled(tool: String): Boolean = {
    if (exclude.contains(tool)) false
    else if (include.contains(tool)) true
    // the shell is never a part of `all`: it has to be asked for
    else if (all && tool != "run_command") true
    else tool match {
      case "list_files" | "read_file" | "write_file" | "append_file" | "search_in_files" => workspace
      case "run_command" => shell
      case "task_create" | "task_update" | "task_get" | "task_list" => tasks
      case "plan_set" | "plan_get" => plan
      case "memory_set" | "memory_get" | "memory_list" => memory
      case "persistent_kv_set" | "persistent_kv_get" | "persistent_kv_delete" | "persistent_kv_list" => persistentKv && persistentKvUri.isDefined
      case "delegate" => agent
      case "spawn_agent" => subAgents.nonEmpty
      case "http_call" => http
      case "content_to_markdown" => contentToMarkdown
      case "final_answer" => control
      case _ => false
    }
  }
  def hasAnyEnabled: Boolean = all || workspace || shell || tasks || plan || memory || agent || http || contentToMarkdown || control || persistentKv || include.nonEmpty || subAgents.nonEmpty
  def hasScratchpadTools: Boolean = isEnabled("task_create") || isEnabled("plan_set") || isEnabled("memory_set")
  // The tools of a started agent: it can not start others, whatever enables its tools
  def withoutSubAgents: AgentBuiltInTools = copy(subAgents = Seq.empty, exclude = (exclude :+ "spawn_agent").distinct)
}

object AgentBuiltInTools {
  val empty: AgentBuiltInTools = AgentBuiltInTools()
  def from(json: JsValue): AgentBuiltInTools = {
    AgentBuiltInTools(
      all = json.select("all").asOpt[Boolean].getOrElse(false),
      workspace = json.select("workspace").asOpt[Boolean].getOrElse(false),
      shell = json.select("shell").asOpt[Boolean].getOrElse(false),
      tasks = json.select("tasks").asOpt[Boolean].getOrElse(false),
      plan = json.select("plan").asOpt[Boolean].getOrElse(false),
      memory = json.select("memory").asOpt[Boolean].getOrElse(false),
      agent = json.select("agent").asOpt[Boolean].getOrElse(false),
      http = json.select("http").asOpt[Boolean].getOrElse(false),
      contentToMarkdown = json.select("content_to_markdown").asOpt[Boolean].getOrElse(false),
      control = json.select("control").asOpt[Boolean].getOrElse(false),
      persistentKv = json.select("persistent_kv").asOpt[Boolean].getOrElse(false),
      persistentKvUri = json.select("persistent_kv_uri").asOpt[String].filter(_.nonEmpty),
      persistentKvNamespace = json.select("persistent_kv_namespace").asOpt[String].filter(_.nonEmpty),
      include = json.select("include").asOpt[Seq[String]].getOrElse(Seq.empty),
      exclude = json.select("exclude").asOpt[Seq[String]].getOrElse(Seq.empty),
      allowedPaths = json.select("allowed_paths").asOpt[Seq[String]].getOrElse(Seq.empty),
      commandTimeout = json.select("command_timeout").asOpt[Int].getOrElse(30000),
      commandEnv = json.select("command_env").asOpt[Seq[String]].getOrElse(Seq.empty),
      subAgents = json.select("sub_agents").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map(SubAgentProfile.from),
    )
  }
}

case class Handoff(
  agent: AgentConfig,
  enabled: Boolean = true,
  tool_name_override: Option[String] = None,
  tool_description_override: Option[String] = None,
  on_handoff: Option[Function[AgentInput, Unit]] = None,
) {

  def functionName: String = tool_name_override.getOrElse(s"transfer_to_${agent.name.slugifyWithSlash}")
  def functionDescription: String = tool_description_override.getOrElse(s"Handoff to the ${agent.name} agent to handle the request. ${agent.description}")

  // TODO: call formatter for provider
  def toFunction: JsObject = Json.obj(
    "type" -> "function",
    "function" -> Json.obj(
      "name" -> functionName,
      "description" -> functionDescription,
      "parameters" -> Json.obj(
        "additionalProperties" -> false,
        "type" -> "object",
        "properties" -> Json.obj(),
        "required" -> Json.arr()
      )
    )
  )
}

object Handoff {
  def from(json: JsValue): Handoff = {
    Handoff(
      agent = AgentConfig.from(json.select("agent").asObject),
      enabled = json.select("enabled").asOpt[Boolean].getOrElse(true),
      tool_name_override = json.select("tool_name_override").asOpt[String],
      tool_description_override = json.select("tool_description_override").asOpt[String],
      on_handoff = None,
    )
  }
}

case class AgentConfig(
  name: String,
  description: String = "",
  instructions: Seq[String],
  provider: Option[String] = None,
  model: Option[String] = None,
  modelOptions: Option[JsObject] = None,
  tools: Seq[String] = Seq.empty,
  mcpConnectors: Seq[String],
  a2aConnectors: Seq[String] = Seq.empty,
  searchEngines: Seq[String] = Seq.empty,
  inlineTools: Seq[InlineFunction] = Seq.empty,
  handoffs: Seq[Handoff] = Seq.empty,
  memory: Option[String] = None,
  guardrails: Guardrails = Guardrails(Seq.empty),
  builtInTools: AgentBuiltInTools = AgentBuiltInTools.empty,
) {
  def runStr(input: String, rcfg: AgentRunConfig = AgentRunConfig(), attrs: TypedMap = TypedMap.empty, wfr: Option[WorkflowRun])(using env: Env):  Future[Either[JsValue, String]] = {
    run(AgentInput.from(input), rcfg, attrs, wfr).map(_.map(_.wholeTextContent))(using env.otoroshiExecutionContext)
  }
  def run(input: AgentInput, rcfg: AgentRunConfig = AgentRunConfig(), attrs: TypedMap = TypedMap.empty, wfr: Option[WorkflowRun])(using env: Env):  Future[Either[JsValue, AgentOutput]] = {
    new AgentRunner(env).run(this, input, rcfg, attrs, wfr)
  }
  def stream(input: AgentInput, rcfg: AgentRunConfig = AgentRunConfig(), attrs: TypedMap = TypedMap.empty, wfr: Option[WorkflowRun])(using env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    new AgentRunner(env).stream(this, input, rcfg, attrs, wfr)
  }
  def toHandoff(): Handoff = {
    Handoff(
      agent = this,
      enabled = true,
      tool_name_override = None,
      tool_description_override = None,
      on_handoff = None,
    )
  }
}

object AgentConfig {

  // a guardrail of an agent is on unless it says otherwise
  private def guardrailsFrom(json: JsArray): Guardrails = Guardrails(Guardrails.readItems(JsArray(json.value.map {
    case item: JsObject if item.select("enabled").asOpt[Boolean].isEmpty => item ++ Json.obj("enabled" -> true)
    case item => item
  })))

  def node_from(json: JsObject): Node = {
    val kind = json.select("kind").asOpt[String].getOrElse("--").toLowerCase()
    Node.nodes.get(kind) match {
      case None       => NoopNode(json)
      case Some(node) => node(json)
    }
  }

  def from(json: JsValue): AgentConfig = {
    AgentConfig(
      name = json.select("name").asString,
      description = json.select("description").asOptString.getOrElse(""),
      instructions = json.select("instructions").asOpt[Seq[String]].orElse(json.select("instructions").asOptString.map(s => Seq(s))).getOrElse(Seq.empty),
      provider = json.select("provider").asOpt[String],
      model = json.select("model").asOpt[String],
      modelOptions = json.select("model_options").asOpt[JsObject],
      tools = json.select("tools").asOpt[Seq[String]].getOrElse(Seq.empty),
      mcpConnectors = json.select("mcp_connectors").asOpt[Seq[String]].getOrElse(Seq.empty) ++ json.select("inline_tools").asOpt[Seq[JsObject]].map { seq =>
        seq.filter(_.select("mcp_ref").isDefined).map { tool =>
          tool.select("mcp_ref").asString
        }
      }.getOrElse(Seq.empty),
      a2aConnectors = json.select("a2a_connectors").asOpt[Seq[String]].getOrElse(Seq.empty),
      searchEngines = json.select("search_engines").asOpt[Seq[String]].getOrElse(Seq.empty),
      inlineTools = json.select("inline_tools").asOpt[Seq[JsObject]].map { seq =>
        seq.filterNot(_.select("mcp_ref").isDefined).map { tool =>
          val nodeJson = tool.select("node").as[JsObject]
          val node = node_from(nodeJson)
          InlineFunction(
            InlineFunctionDeclaration(
              name = tool.select("name").asString,
              description = tool.select("description").asString,
              strict = tool.select("strict").asOptBoolean.getOrElse(true),
              parameters = tool.select("parameters").asOpt[JsObject].getOrElse(Json.obj()),
              required = tool.select("required").asOpt[Seq[String]].getOrElse(Seq.empty),
            ),
            call = (args, attrs, env, ec) => {
              attrs.get(InlineFunctions.InlineFunctionWfrKey).flatten match {
                case None => "Workflow runner not available".vfuture
                case Some(wfr) => {
                  wfr.attrs.get(otoroshi.next.workflow.WorkflowAdminExtension.liveUpdatesSourceKey).foreach { source =>
                    source.tryEmitNext(Json.obj("kind" -> "progress", "data" -> Json.obj(
                      "timestamp" -> System.currentTimeMillis(),
                      "message"   -> s"starting '${tool.select("id").asOpt[String].orElse(tool.select("name").asOpt[String]).getOrElse("--")}'",
                      "node"      -> tool,
                      "memory"    -> wfr.memory.json,
                      "error"     -> JsNull
                    )))
                  }
                  //println(s"callllllll: ${args}")
                  if (tool.select("response_json_parse").asOptBoolean.orElse(tool.select("input_json_parse").asOptBoolean).getOrElse(false)) {
                    wfr.memory.set("tool_input", Try(args.parseJson).getOrElse(args.json))
                  } else {
                    wfr.memory.set("tool_input", args.json)
                  }
                  node.internalRun(wfr, Seq.empty, Seq.empty)(using env, ec).map {
                    case Left(err) =>
                      wfr.attrs.get(otoroshi.next.workflow.WorkflowAdminExtension.liveUpdatesSourceKey).foreach { source =>
                        source.tryEmitNext(Json.obj("kind" -> "progress", "data" -> Json.obj(
                          "timestamp" -> System.currentTimeMillis(),
                          "message"   -> s"ending with error '${tool.select("id").asOpt[String].orElse(tool.select("name").asOpt[String]).getOrElse("--")}'",
                          "node"      -> tool,
                          "memory"    -> wfr.memory.json,
                          "error"     -> err.json
                        )))
                      }
                      err.json.stringify
                    case Right(v) =>
                      wfr.attrs.get(otoroshi.next.workflow.WorkflowAdminExtension.liveUpdatesSourceKey).foreach { source =>
                        source.tryEmitNext(Json.obj("kind" -> "progress", "data" -> Json.obj(
                          "timestamp" -> System.currentTimeMillis(),
                          "message"   -> s"ending '${tool.select("id").asOpt[String].orElse(tool.select("name").asOpt[String]).getOrElse("--")}'",
                          "node"      -> tool,
                          "memory"    -> wfr.memory.json,
                          "error"     -> JsNull
                        )))
                      }
                      //println(s"responssssss: ${v.stringify}")
                      v.stringify
                  }(using ec)
                }
              }
            },
          )
        }
      }.getOrElse(Seq.empty),
      handoffs = json.select("handoffs").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map(o => Handoff.from(o)),
      memory = json.select("memory").asOptString,
      guardrails = json.select("guardrails").asOpt[JsArray].map(guardrailsFrom).getOrElse(Guardrails.empty),
      builtInTools = json.select("built_in_tools").asOpt[JsObject].map(AgentBuiltInTools.from).getOrElse(AgentBuiltInTools.empty),
    )
  }
}

object AgentRunConfig {
  def from(json: JsValue): AgentRunConfig = {
    AgentRunConfig(
      provider = json.select("provider").asOpt[String],
      model = json.select("model").asOpt[String],
      modelOptions = json.select("model_options").asOpt[JsObject],
      maxTurns = json.select("max_turns").asOpt[Int].getOrElse(10),
      maxStartedAgents = json.select("max_started_agents").asOpt[Int].getOrElse(20),
    )
  }
}

case class AgentRunConfig(provider: Option[String] = None, model: Option[String] = None, modelOptions: Option[JsObject] = None, maxTurns: Int = 10, maxStartedAgents: Int = 20)

// `startedAgents`: how many agents the tools of the run started so far, the ones they started themselves included
case class AgentContext(iteration: Int = 0, startedAgents: AtomicInteger = new AtomicInteger(0))

case class AgentOutput(response: ChatResponse) {
  def wholeTextContent: String = response.generations.headOption.map(_.message.wholeTextContent).getOrElse("")
  def firstTextContent: String = wholeTextContent
  def generation: Option[ChatGeneration] = response.generations.headOption
  def message: Option[OutputChatMessage] = generation.map(_.message)
  def metadata: ChatResponseMetadata = response.metadata
  def usage: ChatResponseMetadataUsage = response.metadata.usage
  def raw: JsValue = response.raw
  override def toString: String = wholeTextContent
}

case class AgentInput(messages: Seq[InputChatMessage])

object AgentInput {
  val empty: AgentInput = AgentInput(Seq.empty)
  def from(str: String): AgentInput = AgentInput(Seq(ChatMessage.userStrInput(str)))
}

class AgentRunner(env: Env) {

  given ev: Env = env
  given ec: ExecutionContext = env.otoroshiExecutionContext
  given mat: Materializer = env.otoroshiMaterializer

  lazy val ext = env.adminExtensions.extension[AiExtension].get

  def run(agent: AgentConfig, input: AgentInput, rcfg: AgentRunConfig = AgentRunConfig(), attrs: TypedMap = TypedMap.empty, wfr: Option[WorkflowRun]): Future[Either[JsValue, AgentOutput]] = {
    internalRun(agent, input, rcfg, AgentContext(1), attrs, wfr)
  }

  // an agent started by a tool of another one, in the run of this one
  def runStarted(agent: AgentConfig, input: AgentInput, rcfg: AgentRunConfig, attrs: TypedMap, wfr: Option[WorkflowRun], startedAgents: AtomicInteger): Future[Either[JsValue, AgentOutput]] = {
    internalRun(agent, input, rcfg, AgentContext(1, startedAgents), StartedAgents.attrs(attrs), wfr)
  }

  // Single-pass streaming entry point. Mirrors internalRun's configured-client construction (provider options + tools
  // + mcp_connectors + search_engines + memory + guardrails) but calls tryStream instead of call. Streaming supports
  // wasm/mcp tools (streamWithToolSupport in providers); handoffs and built-in tools need the multi-turn run loop and
  // are therefore not streamable here (caller should fall back to run()).
  def stream(agent: AgentConfig, input: AgentInput, rcfg: AgentRunConfig = AgentRunConfig(), attrs: TypedMap = TypedMap.empty, wfr: Option[WorkflowRun]): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    if (agent.handoffs.exists(_.enabled) || agent.builtInTools.hasAnyEnabled) {
      Json.obj("error" -> "streaming not supported for agents with handoffs or built-in tools").leftf
    } else {
      agent.provider.orElse(rcfg.provider) match {
        case None => Json.obj("error" -> "no provider ref").leftf
        case Some(pref) => ext.states.provider(pref) match {
          case None => Json.obj("error" -> "no provider").leftf
          case Some(provider) => {
            var additionToolFunctions = Seq.empty[String]
            var inlineFunctions = Map.empty[String, InlineFunction]
            if (agent.inlineTools.nonEmpty) {
              additionToolFunctions = additionToolFunctions ++ agent.inlineTools.map("__inline_" + _.declaration.name)
              inlineFunctions = inlineFunctions ++ agent.inlineTools.map(v => ("__inline_" + v.declaration.name, v)).toMap
            }
            if (agent.tools.nonEmpty) {
              additionToolFunctions = additionToolFunctions ++ agent.tools
            }
            val over = Json.obj()
              .applyOnWithOpt(agent.modelOptions.orElse(rcfg.modelOptions)) { case (obj, options) => obj.deepMerge(options) }
              .applyOnWithOpt(agent.model.orElse(rcfg.model)) { case (obj, model) => obj ++ Json.obj("model" -> model) }
              .applyOnIf(additionToolFunctions.nonEmpty) { obj => obj ++ Json.obj("tool_functions" -> additionToolFunctions) }
              .applyOnIf(agent.mcpConnectors.nonEmpty) { obj => obj ++ Json.obj("mcp_connectors" -> agent.mcpConnectors) }
              .applyOnIf(agent.a2aConnectors.nonEmpty) { obj => obj ++ Json.obj("a2a_connectors" -> agent.a2aConnectors) }
              .applyOnIf(agent.searchEngines.nonEmpty) { obj => obj ++ Json.obj("search_engines" -> agent.searchEngines) }
            val finalInlineFunctions = attrs.get(InlineFunctions.InlineFunctionsKey).getOrElse(Map.empty) ++ inlineFunctions
            attrs.put(
              InlineFunctions.InlineFunctionsKey -> finalInlineFunctions,
              InlineFunctions.InlineFunctionWfrKey -> wfr
            )
            provider.copy(
              options = provider.options.deepMerge(over),
              memory = agent.memory,
              guardrailsFailOnDeny = true,
              guardrails = guardrailsOf(agent, provider, agent.model.orElse(rcfg.model)),
            ).getChatClient() match {
              case None => Json.obj("error" -> "no client").leftf
              case Some(client) =>
                val systemPrompt = agent.instructions.mkString(" ")
                client.tryStream(
                  ChatPrompt(Seq(ChatMessage.input("system", systemPrompt, prefix = None, Json.obj())) ++ input.messages),
                  attrs,
                  Json.obj()
                )
            }
          }
        }
      }
    }
  }

  // the guardrails of the provider, the same as for its other calls, then the ones of the agent
  private def guardrailsOf(agent: AgentConfig, provider: AiProvider, model: Option[String]): Guardrails =
    Guardrails(provider.guardrails.items ++ agent.guardrails.items.map(it => it.copy(config = inheritAgentModel(it, provider.id, model))))

  // a guardrail of the agent that names no provider is judged by the provider of the agent, and by its model
  // when the guardrail asks a chat model and names none
  private def inheritAgentModel(item: GuardrailItem, providerRef: String, model: Option[String]): JsObject = {
    val config = item.config
    def named(key: String) = config.select(key).asOptString.exists(_.trim.nonEmpty)
    if (named("provider") || named("ref")) config
    else {
      val inheritedModel = model.filter(_ => Guardrails.llmJudged.contains(item.guardrailId) && !named("model"))
      config ++ Json.obj("provider" -> providerRef) ++ inheritedModel.map(m => Json.obj("model" -> m)).getOrElse(Json.obj())
    }
  }

  private def internalRun(agent: AgentConfig, input: AgentInput, rcfg: AgentRunConfig, ctx: AgentContext, attrs: TypedMap, wfr: Option[WorkflowRun]): Future[Either[JsValue, AgentOutput]] = {
    if (ctx.iteration > rcfg.maxTurns) {
      Json.obj("error" -> "Max turns reached").leftf
    } else {
      agent.provider.orElse(rcfg.provider) match {
        case None => Json.obj("error" -> "no provider ref").leftf
        case Some(pref) => {
          ext.states.provider(pref) match {
            case None => Json.obj("error" -> "no provider").leftf
            case Some(provider) => {
              var additionToolFunctions = Seq.empty[String]
              var inlineFunctions = Map.empty[String, InlineFunction]
              if (agent.inlineTools.nonEmpty) {
                additionToolFunctions = additionToolFunctions ++ agent.inlineTools.map("__inline_" + _.declaration.name)
                inlineFunctions = inlineFunctions ++ agent.inlineTools.map(v => ("__inline_" + v.declaration.name, v)).toMap
              }
              if (agent.tools.nonEmpty) {
                additionToolFunctions = additionToolFunctions ++ agent.tools
              }
              // Built-in tools: create scratchpad and inject tools
              val scratchpadRef = new AtomicReference[AgentScratchpad](AgentScratchpad())
              if (agent.builtInTools.hasAnyEnabled) {
                val builtIns = BuiltInToolsFactory.createBuiltInTools(agent.builtInTools, scratchpadRef, agent, rcfg, env, wfr, attrs, ctx.startedAgents)
                additionToolFunctions = additionToolFunctions ++ builtIns.map("__inline_" + _.declaration.name)
                inlineFunctions = inlineFunctions ++ builtIns.map(v => ("__inline_" + v.declaration.name, v)).toMap
              }
              val over = Json.obj()
                .applyOnWithOpt(agent.modelOptions.orElse(rcfg.modelOptions)) {
                  case (obj, options) => obj.deepMerge(options)
                }
                .applyOnWithOpt(agent.model.orElse(rcfg.model)) {
                  case (obj, model) => obj ++ Json.obj("model" -> model)
                }
                // .applyOnIf(agent.tools.nonEmpty && agent.handoffs.isEmpty) { obj =>
                //   obj ++ Json.obj("tool_functions" -> agent.tools)
                // }
                .applyOnIf(additionToolFunctions.nonEmpty && agent.handoffs.isEmpty) { obj =>
                  obj ++ Json.obj("tool_functions" -> additionToolFunctions)
                }
                .applyOnIf(agent.mcpConnectors.nonEmpty && agent.handoffs.isEmpty) { obj =>
                  obj ++ Json.obj("mcp_connectors" -> agent.mcpConnectors)
                }
                .applyOnIf(agent.a2aConnectors.nonEmpty && agent.handoffs.isEmpty) { obj =>
                  obj ++ Json.obj("a2a_connectors" -> agent.a2aConnectors)
                }
                .applyOnIf(agent.searchEngines.nonEmpty && agent.handoffs.isEmpty) { obj =>
                  obj ++ Json.obj("search_engines" -> agent.searchEngines)
                }
              val hasHandoff = agent.handoffs.exists(_.enabled) && !agent.builtInTools.hasAnyEnabled
              val body = Json.obj()
                .applyOnIf(hasHandoff) { obj =>
                  val tools = agent.handoffs.filter(_.enabled).map(_.toFunction)
                  obj ++ Json.obj("tools" -> tools)
                }
              val finalInlineFunctions = attrs.get(InlineFunctions.InlineFunctionsKey).getOrElse(Map.empty) ++ inlineFunctions
              attrs.put(
                InlineFunctions.InlineFunctionsKey -> finalInlineFunctions,
                InlineFunctions.InlineFunctionWfrKey -> wfr
              )
              provider.copy(
                options = provider.options.deepMerge(over),
                memory = agent.memory,
                guardrailsFailOnDeny = true,
                guardrails = guardrailsOf(agent, provider, agent.model.orElse(rcfg.model)),
              ).getChatClient() match {
                case None => Json.obj("error" -> "no client").leftf
                case Some(client) => {
                  val systemPrompt = if (agent.builtInTools.hasScratchpadTools) {
                    agent.instructions.mkString(" ") + scratchpadRef.get().toPromptSection +
                    "\n\nUse the available tools to track your progress. When your work is complete, provide your final response."
                  } else {
                    agent.instructions.mkString(" ")
                  }
                  client.call(
                    ChatPrompt(Seq(
                      ChatMessage.input("system", systemPrompt, prefix = None, Json.obj()),
                    ) ++ input.messages),
                    attrs,
                    body
                  ).flatMap {
                    case Left(err) => Left(err).vfuture
                    case Right(resp) => {
                      resp.generations.headOption match {
                        case None => Json.obj("error" -> "no generated message").leftf
                        case Some(gen) => {
                          if (gen.message.has_tool_calls && hasHandoff) {
                            val possibleNames = agent.handoffs.map(_.functionName)
                            val handoff_call = gen.message.tool_calls.get.map { tool_call =>
                              val functionName = tool_call.select("function").select("name").asOpt[String].orElse(
                                tool_call.select("functionName").asOpt[String]
                              ).orElse(
                                tool_call.select("name").asOpt[String]
                              ).getOrElse("--")
                              (functionName, tool_call)
                            }.find(tuple => possibleNames.contains(tuple._1))
                            handoff_call match {
                              case None => Json.obj("error" -> "no handoff found").leftf
                              case Some((name, _)) => {
                                val handoff = agent.handoffs.find(_.functionName == name).get
                                handoff.on_handoff.foreach(_.apply(input))
                                internalRun(handoff.agent, input, rcfg.copy(
                                  provider = agent.provider.orElse(rcfg.provider),
                                  model = agent.model.orElse(rcfg.model),
                                  modelOptions = agent.modelOptions.orElse(rcfg.modelOptions),
                                ), ctx.copy(iteration = ctx.iteration + 1), attrs, wfr)
                              }
                            }
                          } else if (gen.message.has_tool_calls && hasHandoff) {
                            Json.obj("error" -> "pending tool_call").leftf
                          } else {
                            AgentOutput(resp).rightf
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
      }
    }
  }

  def test(): Unit = {

    val math_tutor_agent = AgentConfig(
      name = "Math Tutor",
      description = "Specialist agent for math questions",
      instructions = Seq("You provide help with math problems. Explain your reasoning at each step and include examples"),
      mcpConnectors = Seq.empty,
    )

    val history_tutor_agent = AgentConfig(
      name = "History Tutor",
      description = "Specialist agent for historical questions",
      instructions = Seq("You provide assistance with historical queries. Explain important events and context clearly."),
      mcpConnectors = Seq.empty,
    )

    val triage_agent = AgentConfig(
      name = "Triage Agent",
      instructions = Seq("You determine which agent to use based on the user's homework question"),
      handoffs = Seq(
        math_tutor_agent.toHandoff(),
        history_tutor_agent.toHandoff(),
      ),
      mcpConnectors = Seq.empty,
    )

    run(triage_agent, AgentInput.from("who was the first president of the united states?"), AgentRunConfig(provider = "provider_10bbc76d-7cd8-4cb7-b760-61e749a1b691".some), wfr = None).map {
      case Left(err) => println(s"test error: ${err.prettify}")
      case Right(resp) => println(s"resp: ${resp}")
    }
  }
}

// One of the paths the agent router chooses from, offered to the model as a tool
case class RouterPath(name: String, description: String, node: Node, index: Int)

class RouterNode(val json: JsObject) extends Node {

  def from(json: JsObject): Node = {
    val kind = json.select("kind").asOpt[String].getOrElse("--").toLowerCase()
    Node.nodes.get(kind) match {
      case None       => NoopNode(json)
      case Some(node) => node(json)
    }
  }

  // A path is the node to run, carrying its own id and description, or `{ id, description, node }`, the way the
  // designer writes it. Its id and its description are what the model reads to choose: the ones of the path, the
  // ones of its node otherwise
  private def paths: Seq[RouterPath] = {
    json.select("paths").asOpt[Seq[JsObject]].getOrElse(Seq.empty).zipWithIndex.map { case (path, idx) =>
      val node = from(path.select("node").asOpt[JsObject].getOrElse(path))
      val name = path.select("id").asOptString.map(_.trim).filter(_.nonEmpty).getOrElse(node.id)
      val description = path.select("description").asOptString.map(_.trim).filter(_.nonEmpty).getOrElse(node.description)
      RouterPath(name, description, node, idx)
    }
  }

  override def subNodes: Seq[NodeLike]                    = paths.map(_.node)
  override def documentationName: String                  = "extensions.com.cloud-apim.llm-extension.router"
  override def documentationDisplayName: String           = "AI Agent Router"
  override def documentationIcon: String                  = "fas fa-exchange-alt"
  override def documentationDescription: String           = "This node uses an LLM to choose which path to follow"
  override def documentationInputSchema: Option[JsObject] = None /*Node.baseInputSchema
    .deepMerge(
      Json.obj(
        "properties" -> Json.obj(
          "paths" -> Json.obj(
            "type"        -> "array",
            "description" -> "the nodes to be executed",
            "items"       -> Json.obj(
              "type"       -> "object",
              "required" -> Json.arr("id", "description"),
              "properties" -> Json.obj(
                "id" -> Json.obj("type" -> "string", "description" -> "the id of the node"),
                "description" -> Json.obj("type" -> "string", "description" -> "the description of the node"),
              )
            )
          )
        )
      )
    )
    .some*/
  override def documentationExample: Option[JsObject]     = Some(
    Json.parse(s"""{
                  |  "kind": "extensions.com.cloud-apim.llm-extension.router",
                  |  "result": "call_res",
                  |  "provider": "provider_10bbc76d-7cd8-4cb7-b760-61e749a1b691",
                  |  "input": "$${input.question}",
                  |  "instructions": [
                  |    "You determine which agent to use based on the user's homework question"
                  |  ],
                  |  "paths": [
                  |    {
                  |      "id": "math_tutor",
                  |      "kind": "call",
                  |      "function": "extensions.com.cloud-apim.llm-extension.agent",
                  |      "args": {
                  |        "name": "math_tutor",
                  |        "provider": "provider_10bbc76d-7cd8-4cb7-b760-61e749a1b691",
                  |        "description": "Specialist agent for math questions",
                  |        "instructions": [
                  |          "You provide help with math problems. Explain your reasoning at each step and include examples."
                  |        ],
                  |        "input": "$${input.question}"
                  |      },
                  |      "result": "call_res"
                  |    },
                  |    {
                  |      "id": "history_tutor",
                  |      "kind": "call",
                  |      "function": "extensions.com.cloud-apim.llm-extension.agent",
                  |      "args": {
                  |        "name": "history_tutor",
                  |        "provider": "provider_10bbc76d-7cd8-4cb7-b760-61e749a1b691",
                  |        "description": "Specialist agent for historical questions",
                  |        "instructions": [
                  |          "You provide assistance with historical queries. Explain important events and context clearly."
                  |        ],
                  |        "input": "$${input.question}"
                  |      },
                  |      "result": "call_res"
                  |    }
                  |  ]
                  |}""".stripMargin).asObject
  )
  override def run(
                    wfr: WorkflowRun,
                    prefix: Seq[Int],
                    from: Seq[Int]
                  )(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    if (from.nonEmpty) {
      WorkflowError(
        s"Router Node (${prefix.mkString(".")}) does not support resume: ${from.mkString(".")}",
        None,
        None
      ).leftf
    } else {
      // once: a node without an id is given a new one each time it is read
      val paths: Seq[RouterPath] = this.paths
      val ext = env.adminExtensions.extension[AiExtension].get
      val input = json.select("input")
        .asOpt[JsValue]
        .map(v => WorkflowOperator.processOperators(v, wfr, env))
        .orElse(wfr.memory.get("input"))
        .flatMap(_.asOptString)
        .getOrElse("--")
      val model = json.select("model").asOptString
      val instructions = json.select("instructions").as[Seq[String]]
      val modelOptions = json.select("model_options").asOpt[JsObject]
      json.select("provider").asOptString match {
        case None => WorkflowError("no provider ref").leftf
        case Some(pref) => {
          ext.states.provider(pref) match {
            case None => WorkflowError("no provider").leftf
            case Some(provider) => {
              val over = Json.obj()
                .applyOnWithOpt(modelOptions) {
                  case (obj, options) => obj.deepMerge(options)
                }
                .applyOnWithOpt(model) {
                  case (obj, model) => obj ++ Json.obj("model" -> model)
                }
              val tools = paths.map { path =>
                Json.obj(
                  "type" -> "function",
                  "function" -> Json.obj(
                    "name" -> path.name,
                    "description" -> path.description,
                    "parameters" -> Json.obj(
                      "additionalProperties" -> false,
                      "type" -> "object",
                      "properties" -> Json.obj(),
                      "required" -> Json.arr()
                    )
                  )
                )
              }
              val body = Json.obj("tools" -> tools)
              provider.copy(
                options = provider.options.deepMerge(over)
              ).getChatClient() match {
                case None => WorkflowError("no client").leftf
                case Some(client) => {
                  client.call(
                    ChatPrompt(Seq(
                      ChatMessage.input("system", instructions.mkString(" "), prefix = None, Json.obj()),
                      ChatMessage.input("user", input, prefix = None, Json.obj()),
                    )),
                    wfr.attrs,
                    body
                  ).flatMap {
                    case Left(err) => WorkflowError("LLM Call error", err.asObject.some).leftf
                    case Right(resp) => {
                      resp.generations.headOption match {
                        case None => WorkflowError("no generated message").leftf
                        case Some(gen) => {
                          if (gen.message.has_tool_calls) {
                            val possibleNames = paths.map(_.name)
                            val handoff_call = gen.message.tool_calls.get.zipWithIndex.map {
                              case (tool_call, idx) =>
                                val functionName = tool_call.select("function").select("name").asOpt[String].orElse(
                                  tool_call.select("functionName").asOpt[String]
                                ).orElse(
                                  tool_call.select("name").asOpt[String]
                                ).getOrElse("--")
                                (functionName, tool_call, idx)
                            }.find(tuple => possibleNames.contains(tuple._1))
                            handoff_call match {
                              case None => WorkflowError("no handoff found").leftf
                              case Some((name, _, _)) => {
                                val handoff = paths.find(_.name == name).get
                                handoff.node.internalRun(wfr, prefix :+ handoff.index, from).recover { case t: Throwable =>
                                  WorkflowError(s"caught exception on task '${id}' at path: '${handoff.name}'", None, Some(t)).left
                                }
                              }
                            }
                          } else {
                            WorkflowError("pending tool_call").leftf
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
      }
    }
  }
}

class AiAgentMcpToolsNode(val json: JsObject) extends Node {

  override def documentationName: String                  = "extensions.com.cloud-apim.llm-extension.ai_agent_mcp_tools"
  override def documentationDisplayName: String           = "MCP Tools"
  override def documentationIcon: String                  = "fas fa-wrench"
  override def documentationDescription: String           = "This node let you select an MCP connector for your agent"
  override def documentationInputSchema: Option[JsObject] = Some(Json.obj(
    "type" -> "object",
    "required" -> Json.arr("mcp_ref"),
    "properties" -> Json.obj(
      "mcp_ref" -> Json.obj("type" -> "string", "description" -> "Reference to an MCP connector")
    )
  ))
  override def documentationFormSchema: Option[JsObject] = Some(Json.obj(
    "mcp_ref" -> Json.obj(
      "type"  -> "select",
      "label" -> "MCP Connector",
      "props" -> Json.obj(
        "description" -> "MCP Connector",
        "optionsFrom" -> s"/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/mcp-connectors",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      )
    ),
  ))
  override def documentationExample: Option[JsObject] = Some(Json.obj(
    "kind" -> "extensions.com.cloud-apim.llm-extension.ai_agent_mcp_tools",
    "mcp_ref" -> "xxxxx",
  ))

  override def run(wfr: WorkflowRun, prefix: Seq[Int], from: Seq[Int])(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    JsNull.rightf
  }

  override def subNodes: Seq[NodeLike] = Seq.empty
}

class AiAgentNode(val json: JsObject) extends Node {

  def from(json: JsObject): Node = {
    val kind = json.select("kind").asOpt[String].getOrElse("--").toLowerCase()
    Node.nodes.get(kind) match {
      case None       => NoopNode(json)
      case Some(node) => node(json)
    }
  }

  override def subNodes: Seq[NodeLike]                    =
    json.select("inline_tools").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map(v => from(v.select("node").asObject))

  override def documentationName: String                  = "extensions.com.cloud-apim.llm-extension.ai_agent"
  override def documentationDisplayName: String           = "AI Agent"
  override def documentationIcon: String                  = "fas fa-robot"
  override def documentationDescription: String           = "This node acts like an AI Agent using a LLM provider"
  override def documentationInputSchema: Option[JsObject] = Some(Json.obj(
    "type" -> "object",
    "required" -> Json.arr("name", "provider", "description", "instructions", "input"),
    "properties" -> Json.obj(
      "name" -> Json.obj("type" -> "string", "description" -> "Name of the agent"),
      "provider" -> Json.obj("type" -> "string", "description" -> "Id of the llm provider"),
      "description" -> Json.obj("type" -> "string", "description" -> "Description of the agent (useful for handoff)"),
      "instructions" -> Json.obj("type" -> "array", "description" -> "System instructions for the agent"),
      "input" -> Json.obj("type" -> "string", "description" -> "The agent input"),
      "tools" -> Json.obj("type" -> "array", "description" -> "List of tool function ids"),
      "mcp_connectors" -> Json.obj("type" -> "array", "description" -> "List of mcp connectors ids"),
      "inline_tools" -> Json.obj("type" -> "array", "description" -> "List of inline tool function"),
      "memory" -> Json.obj(),
      "guardrails" -> Json.obj(),
      "handoffs" -> Json.obj("type" -> "array", "description" -> "List of handoff objects", "properties" -> Json.obj(
        "agent" -> Json.obj("type" -> "object", "description" -> "an agent config"),
        "enabled" -> Json.obj("type" -> "boolean", "description" -> "is handoff enabled"),
        "tool_name_override" -> Json.obj("type" -> "string", "description" -> "tool name override"),
        "tool_description_override" -> Json.obj("type" -> "string", "description" -> "tool description"),
      )),
    )
  ))
  override def documentationFormSchema: Option[JsObject] = Some(Json.obj(
    "provider" -> Json.obj(
      "type"  -> "select",
      "label" -> "LLM provider",
      "props" -> Json.obj(
        "description" -> "The LLM provider",
        "optionsFrom" -> s"/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/providers",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      )
    ),
    // "name" -> Json.obj(
    //   "type"  -> "string",
    //   "label" -> "Name",
    //   "props" -> Json.obj(
    //     "description" -> "Name"
    //   )
    // ),
    // "description" -> Json.obj(
    //   "type" -> "any",
    //   "label" -> "Description",
    //   "props" -> Json.obj(
    //     "height" -> "200px"
    //   )
    // ),
    "instructions" -> Json.obj(
      "type" -> "any",
      "label" -> "Instructions",
      "props" -> Json.obj(
        "height" -> "200px",
      )
    ),
    "input" -> Json.obj(
      "type" -> "any",
      "label" -> "Agent input",
      "props" -> Json.obj(
        "height" -> "200px"
      )
    ),
    "tools" -> Json.obj(
      "type"  -> "select",
      "array" -> true,
      "label" -> "Tools",
      "props" -> Json.obj(
        "description" -> "Tools",
        "optionsFrom" -> s"/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/tool-functions",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      )
    ),
    "mcp_connectors" -> Json.obj(
      "type"  -> "select",
      "array" -> true,
      "label" -> "MCP Connectors",
      "props" -> Json.obj(
        "description" -> "MCP Connector",
        "optionsFrom" -> s"/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/mcp-connectors",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      )
    ),
    "search_engines" -> Json.obj(
      "type"  -> "select",
      "array" -> true,
      "label" -> "Search Engines",
      "props" -> Json.obj(
        "description" -> "Search Engine",
        "optionsFrom" -> s"/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/search-engines",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      )
    ),
    "memory" -> Json.obj(
      "type"  -> "select",
      "label" -> "Persistent memory",
      "props" -> Json.obj(
        "description" -> "Persistent memory",
        "optionsFrom" -> s"/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/persistent-memories",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      )
    ),
    "guardrails" -> Json.obj(
      "label" -> "Guardrails",
      "type" -> "array",
      "array" -> true,
      "format" -> "form",
      "schema" -> Json.obj(
        "id" -> Json.obj(
          "label" -> "Guardrail",
          "type" -> "select",
          "props" -> Json.obj(
            "possibleValues" -> Json.arr(
              Json.obj("label" -> "Regex", "value" -> "regex"),
              Json.obj("label" -> "Webhook", "value" -> "webhook"),
              Json.obj("label" -> "LLM", "value" -> "llm"),
              Json.obj("label" -> "Secrets leakage", "value" -> "secrets_leakage"),
              Json.obj("label" -> "Auto Secrets leakage", "value" -> "auto_secrets_leakage"),
              Json.obj("label" -> "No gibberish", "value" -> "gibberish"),
              Json.obj("label" -> "No personal information", "value" -> "pif"),
              Json.obj("label" -> "Language moderation", "value" -> "moderation"),
              Json.obj("label" -> "Moderation model", "value" -> "moderation_model"),
              Json.obj("label" -> "Decision model", "value" -> "decision_model"),
              Json.obj("label" -> "No toxic language", "value" -> "toxic_language"),
              Json.obj("label" -> "No racial bias", "value" -> "racial_bias"),
              Json.obj("label" -> "No gender bias", "value" -> "gender_bias"),
              Json.obj("label" -> "No personal health information", "value" -> "personal_health_information"),
              Json.obj("label" -> "No prompt injection/prompt jailbreak", "value" -> "prompt_injection"),
              Json.obj("label" -> "Faithfulness", "value" -> "faithfulness"),
              Json.obj("label" -> "Sentences count", "value" -> "sentences"),
              Json.obj("label" -> "Words count", "value" -> "words"),
              Json.obj("label" -> "Characters count", "value" -> "characters"),
              Json.obj("label" -> "Text contains", "value" -> "contains"),
              Json.obj("label" -> "Semantic contains", "value" -> "semantic_contains"),
              Json.obj("label" -> "QuickJS", "value" -> "quickjs"),
              Json.obj("label" -> "Wasm", "value" -> "wasm"),
              Json.obj("label" -> "Workflow", "value" -> "workflow"),
            )
          )
        ),
        "enabled" -> Json.obj("type" -> "boolean", "label" -> "Enabled", "props" -> Json.obj("defaultValue" -> true)),
        "before" -> Json.obj("type" -> "boolean", "label" -> "Before", "props" -> Json.obj()),
        "after" ->  Json.obj("type" -> "boolean", "label" -> "After", "props" -> Json.obj()),
        "config" -> Json.obj("type" -> "any", "label" -> "Config", "props" -> Json.obj("height" -> "200px")),
      ),
      "flow" -> Json.arr("enabled", "id", "before", "after", "config"),
      "props" -> Json.obj("template" -> Json.obj("enabled" -> true, "id" -> "", "before" -> true, "after" -> true, "config" -> Json.obj())),
    ),
  ))
  //override def documentationCategory: Option[String] = Some("Cloud APIM - LLM extension")
  override def documentationExample: Option[JsObject] = Some(Json.obj(
    "id" -> "math_tutor",
    "kind" -> "call",
    "function" -> "extensions.com.cloud-apim.llm-extension.agent",
    "args" -> Json.obj(
      "name" -> "math_tutor",
      "provider" -> "provider_10bbc76d-7cd8-4cb7-b760-61e749a1b691",
      "description" -> "Specialist agent for math questions",
      "instructions" -> Json.arr(
        "You provide help with math problems. Explain your reasoning at each step and include examples."
      ),
      "input" -> "${input.question}"
    )
  ))
  override def run(
                    wfr: WorkflowRun,
                    prefix: Seq[Int],
                    from: Seq[Int]
                  )(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    if (from.nonEmpty) {
      WorkflowError(
        s"AI Agent Node (${prefix.mkString(".")}) does not support resume: ${from.mkString(".")}",
        None,
        None
      ).leftf
    } else {
      val agent = AgentConfig.from(json)
      val rcfg = AgentRunConfig.from(json.select("run_config").asOpt[JsObject].getOrElse(Json.obj()))
      val input: AgentInput = json.select("input")
        .asOpt[JsValue]
        .map(v => WorkflowOperator.processOperators(v, wfr, env))
        .map {
          case JsString(str) => AgentInput.from(str)
          case JsArray(seq) => AgentInput(seq.toSeq.map(v => ChatMessage.inputJson(v.asObject)))
          case obj @ JsObject(_) => AgentInput(Seq(ChatMessage.inputJson(obj)))
          case _ => AgentInput.empty
        }
        .getOrElse(AgentInput.empty)
      val mcpNodes: Map[String, JsValue] = json.select("inline_tools").asOpt[Seq[JsObject]].map { seq =>
        seq.filter(_.select("mcp_ref").isDefined).map { tool =>
          (tool.select("mcp_ref").asString, tool)
        }
      }.getOrElse(Seq.empty).toMap
      wfr.attrs.put(InlineFunctions.InlineMcpWfrKey -> mcpNodes)
      agent.run(input, rcfg, wfr.attrs, wfr.some).map {
        case Left(error) => Left(WorkflowError(s"Error executing workflow", error.asObject.some))
        case Right(output) => output.wholeTextContent.json.right
      }
    }
  }
}