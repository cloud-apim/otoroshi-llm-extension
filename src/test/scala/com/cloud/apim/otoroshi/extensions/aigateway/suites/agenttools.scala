package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.agents.*
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{ChatClientWithAuding, GuardrailItem, Guardrails, ModelCall}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import otoroshi.env.Env
import otoroshi.models.ApiKey
import otoroshi.plugins.Keys
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{LlmTokensRateLimitingValidatorConfig, LlmTokensRateLimits}
import play.api.libs.json.*
import reactor.core.publisher.Mono

import java.nio.file.{Files, Path}
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration.DurationInt

/** What the built-in tools of an agent do. No gateway needed: they are called the way the model calls them. */
class AgentBuiltInToolsSuite extends munit.FunSuite {

  private given ec: ExecutionContext = ExecutionContext.global

  private val agent = AgentConfig(name = "agent", instructions = Seq.empty, mcpConnectors = Seq.empty)

  private def call(config: AgentBuiltInTools, tool: String, args: JsObject): JsValue = {
    val tools = BuiltInToolsFactory.createBuiltInTools(config, new AtomicReference(AgentScratchpad()), agent, AgentRunConfig(), null, None)
    val function = tools.find(_.declaration.name == tool).getOrElse(fail(s"no tool $tool"))
    Json.parse(Await.result(function.call(args.stringify, TypedMap.empty, null, ec), 30.seconds))
  }

  // a directory shared with an agent, and what is around it
  private val root: Path = Files.createTempDirectory("agent-tools").toRealPath()
  private val work = Files.createDirectory(root.resolve("work"))
  private val sibling = Files.createDirectory(root.resolve("work-of-others"))
  Files.writeString(work.resolve("notes.txt"), "a needle here")
  Files.writeString(sibling.resolve("notes.txt"), "a needle there")
  Files.createSymbolicLink(work.resolve("inside.txt"), work.resolve("notes.txt"))
  Files.createSymbolicLink(work.resolve("outside.txt"), sibling.resolve("notes.txt"))

  private val workspace = AgentBuiltInTools(workspace = true, allowedPaths = Seq(work.toString))
  private val shell = AgentBuiltInTools(shell = true, allowedPaths = Seq(work.toString))

  override def afterAll(): Unit = {
    val paths = Files.walk(root).toArray.map(_.asInstanceOf[Path]).reverse
    paths.foreach(p => Files.deleteIfExists(p))
  }

  test("the file tools work on what the allowed paths hold") {
    assertEquals((call(workspace, "read_file", Json.obj("path" -> "notes.txt")) \ "content").as[String], "a needle here")
    assertEquals((call(workspace, "read_file", Json.obj("path" -> work.resolve("notes.txt").toString)) \ "content").as[String], "a needle here")
    assertEquals((call(workspace, "write_file", Json.obj("path" -> "new/file.txt", "content" -> "x")) \ "ok").as[Boolean], true)
    assert((call(workspace, "list_files", Json.obj()) \ "entries").as[Seq[JsObject]].nonEmpty)
    // the paths can be written with a separator at the end
    val slash = workspace.copy(allowedPaths = Seq(s"${work}/"))
    assertEquals((call(slash, "read_file", Json.obj("path" -> "notes.txt")) \ "content").as[String], "a needle here")
  }

  test("the directories next to an allowed path are not a part of it, whatever their names") {
    val file = sibling.resolve("notes.txt").toString
    Seq(
      "read_file" -> Json.obj("path" -> file),
      "read_file" -> Json.obj("path" -> "../work-of-others/notes.txt"),
      "read_file" -> Json.obj("path" -> "outside.txt"),
      "write_file" -> Json.obj("path" -> file, "content" -> "x"),
      "append_file" -> Json.obj("path" -> file, "content" -> "x"),
      "list_files" -> Json.obj("path" -> sibling.toString),
      "search_in_files" -> Json.obj("path" -> sibling.toString, "query" -> "needle"),
    ).foreach { case (tool, args) =>
      val result = call(workspace, tool, args)
      assert((result \ "error").asOpt[String].exists(_.contains("outside allowed directories")), s"$tool $args: $result")
    }
    assertEquals(Files.readString(sibling.resolve("notes.txt")), "a needle there")
    val run = call(shell, "run_command", Json.obj("command" -> "pwd", "cwd" -> sibling.toString))
    assert((run \ "error").asOpt[String].exists(_.contains("outside allowed directories")), s"$run")
  }

  test("a search follows the links that stay in the allowed paths") {
    def found(config: AgentBuiltInTools) = (call(config, "search_in_files", Json.obj("query" -> "needle")) \ "results").as[Seq[JsObject]]
      .map(r => Path.of((r \ "path").as[String]).getFileName.toString).toSet
    assertEquals(found(workspace), Set("notes.txt", "inside.txt"))
    assertEquals(found(workspace.copy(allowedPaths = Seq(work.toString, sibling.toString))), Set("notes.txt", "inside.txt", "outside.txt"))
  }

  test("the shell has to be asked for by its name") {
    val all = AgentBuiltInTools.from(Json.obj("all" -> true, "allowed_paths" -> Json.arr(work.toString)))
    assert(!all.isEnabled("run_command"))
    assert(Seq("read_file", "http_call", "task_create", "spawn_agent", "final_answer").forall(all.isEnabled))
    assert(all.copy(shell = true).isEnabled("run_command"))
    assert(all.copy(include = Seq("run_command")).isEnabled("run_command"))
    assert(!all.copy(shell = true, exclude = Seq("run_command")).isEnabled("run_command"))
    // without a store, the tools that need one are left out
    val names = BuiltInToolsFactory.createBuiltInTools(all, new AtomicReference(AgentScratchpad()), agent, AgentRunConfig(), null, None).map(_.declaration.name)
    assert(names.contains("read_file") && !names.exists(n => n == "run_command" || n.startsWith("persistent_kv")), s"$names")
  }

  test("a command gets the environment variables it is given") {
    def env(config: AgentBuiltInTools): Set[String] = {
      val result = call(config, "run_command", Json.obj("command" -> "env"))
      assertEquals((result \ "ok").as[Boolean], true, s"$result")
      (result \ "output").as[String].linesIterator.map(_.takeWhile(_ != '=')).toSet -- Set("PWD", "OLDPWD", "SHLVL", "_") // the ones of sh
    }
    val base = Set("PATH", "HOME").filter(sys.env.contains)
    assertEquals(env(shell), base)
    val other = sys.env.collectFirst { case (name, value) if name.matches("[A-Z_]+") && !value.contains("\n") && !Set("PATH", "HOME", "PWD", "OLDPWD", "SHLVL", "_", "IFS").contains(name) => name }
      .getOrElse(fail("no other variable"))
    assertEquals(env(shell.copy(commandEnv = Seq(other, "NOT_DEFINED_ANYWHERE"))), base + other)
    assertEquals(AgentBuiltInTools.from(Json.obj("command_env" -> Json.arr("LANG"))).commandEnv, Seq("LANG"))
  }

  test("a command ends within the timeout of the agent, with what it started") {
    val quick = shell.copy(commandTimeout = 700)
    val marker = work.resolve("marker")
    val started = System.currentTimeMillis()
    val result = call(quick, "run_command", Json.obj("command" -> s"echo begin; (sleep 2; touch ${marker}) & sleep 20", "timeoutMs" -> 60000))
    val took = System.currentTimeMillis() - started
    assertEquals((result \ "error").asOpt[String], Some("Command timed out"), s"$result")
    assertEquals((result \ "output").as[String].trim, "begin")
    assert(took < 5000, s"took $took ms")
    Thread.sleep(2500)
    assert(!Files.exists(marker), "what the command started goes on")
  }

  test("the answer of a command does not wait for what it leaves in the background after its timeout") {
    val started = System.currentTimeMillis()
    val result = call(shell.copy(commandTimeout = 700), "run_command", Json.obj("command" -> "echo begin; sleep 6 &"))
    val took = System.currentTimeMillis() - started
    assertEquals(result, Json.obj("ok" -> true, "exitCode" -> 0, "command" -> "echo begin; sleep 6 &", "output" -> "begin\n"))
    assert(took < 4000, s"took $took ms")
    val failed = call(shell, "run_command", Json.obj("command" -> "echo oops >&2; exit 3"))
    assertEquals(((failed \ "ok").as[Boolean], (failed \ "exitCode").as[Int], (failed \ "output").as[String]), (false, 3, "oops\n"))
  }

  test("a started agent can not start others, whatever enables its tools") {
    Seq(
      AgentBuiltInTools(all = true),
      AgentBuiltInTools(include = Seq("spawn_agent")),
      AgentBuiltInTools(subAgents = Seq(SubAgentProfile("p"))),
    ).foreach { tools =>
      assert(tools.isEnabled("spawn_agent"))
      assert(!tools.withoutSubAgents.isEnabled("spawn_agent"), s"$tools")
    }
  }

  test("a started agent works for the caller of the one that starts it") {
    val apikey = ApiKey(clientId = "key", clientSecret = "secret", clientName = "key", authorizedEntities = Seq.empty)
    val provider = AiProvider(id = "p", name = "p", provider = "openai", connection = Json.obj(), options = Json.obj())
    val textCall = ModelCall(provider, "a-model")
    val outer = TypedMap(
      Keys.ApiKeyKey -> apikey,
      Keys.ElCtxKey -> Map("team" -> "a-team"),
      ChatClientWithAuding.ProviderKey -> provider,
      InlineFunctions.InlineFunctionsKey -> Map.empty[String, InlineFunction],
    )
    LlmTokensRateLimits.add(outer, LlmTokensRateLimitingValidatorConfig.default)
    val child = StartedAgents.attrs(outer)
    assertEquals(child.get(Keys.ApiKeyKey), Some(apikey))
    assertEquals(child.get(Keys.ElCtxKey), Some(Map("team" -> "a-team")))
    assert(LlmTokensRateLimits.concern(child, textCall), "the limits of the route are gone")
    assertEquals(child.get(ChatClientWithAuding.ProviderKey), None)
    assertEquals(child.get(InlineFunctions.InlineFunctionsKey), None)
    // what the started agent writes is its own
    child.put(ChatClientWithAuding.ModelKey -> "a-model")
    assertEquals(outer.get(ChatClientWithAuding.ModelKey), None)
  }

  test("a guardrail of an agent is on unless it says otherwise") {
    def enabled(guardrail: JsObject): Seq[Boolean] =
      AgentConfig.from(Json.obj("name" -> "agent", "guardrails" -> Json.arr(guardrail))).guardrails.items.map(_.enabled)
    val regex = Json.obj("id" -> "regex", "before" -> true, "config" -> Json.obj("deny" -> Json.arr(".*secret.*")))
    assertEquals(enabled(regex), Seq(true))
    assertEquals(enabled(regex ++ Json.obj("enabled" -> true)), Seq(true))
    assertEquals(enabled(regex ++ Json.obj("enabled" -> false)), Seq(false))
    // the ones of a provider say it
    assertEquals(Guardrails.readItems(Json.arr(regex)).map(_.enabled), Seq(false))
  }
}

/** The agents a run starts, and the guardrails of its calls, with a model that calls the tools it is told to call. */
class AgentRunsSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  // "start <n>": calls spawn_agent n times, a tool result: gives it back, anything else: "hello"
  val received = new java.util.concurrent.ConcurrentLinkedQueue[JsValue]()
  val (modelPort, _) = createTestServerWithRoutes("agent-runs", routes => routes
    .post("/v1/chat/completions", (req, response) => req.receive().aggregate().asString().flatMap { raw =>
      val body = Json.parse(raw)
      received.add(body)
      val messages = body.select("messages").as[Seq[JsObject]]
      val results = messages.filter(_.select("role").asOptString.contains("tool")).flatMap(_.select("content").asOptString)
      val asked = messages.filter(_.select("role").asOptString.contains("user")).flatMap(_.select("content").asOptString).lastOption.getOrElse("")
      val calls: Seq[(String, JsObject)] =
        if (results.nonEmpty) Seq.empty
        else if (asked.startsWith("start ")) (1 to asked.stripPrefix("start ").toInt).map(_ => "spawn_agent" -> Json.obj("objective" -> "work", "instructions" -> "You work", "agent_profile" -> "worker"))
        else Seq.empty
      val message = if (calls.isEmpty) Json.obj("role" -> "assistant", "content" -> (if (results.isEmpty) "hello" else results.mkString("|")))
        else Json.obj("role" -> "assistant", "content" -> JsNull, "tool_calls" -> JsArray(calls.zipWithIndex.map { case ((name, args), idx) =>
          Json.obj("id" -> s"call_$idx", "type" -> "function", "function" -> Json.obj("name" -> s"wasm_____inline_$name", "arguments" -> args.stringify))
        }))
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
        "id" -> "chatcmpl-1", "object" -> "chat.completion", "created" -> 1700000000, "model" -> body.select("model").asString,
        "choices" -> Json.arr(Json.obj("index" -> 0, "finish_reason" -> (if (calls.isEmpty) "stop" else "tool_calls"), "message" -> message)),
        "usage" -> Json.obj("prompt_tokens" -> 10, "completion_tokens" -> 5, "total_tokens" -> 15),
      ).stringify)).`then`()
    })
  )

  def provider(name: String, guardrails: Guardrails = Guardrails.empty): AiProvider = AiProvider(
    id = s"provider_${UUID.randomUUID()}", name = name, provider = "openai",
    connection = Json.obj("base_url" -> s"http://localhost:${modelPort}/v1", "token" -> "sk-test", "timeout" -> 10000),
    options = Json.obj("model" -> "a-model"), guardrails = guardrails,
  )

  lazy val open = provider("agents model")
  lazy val guarded = provider("guarded agents model", Guardrails(Seq(
    GuardrailItem(enabled = true, before = true, after = false, guardrailId = "regex", config = Json.obj("deny" -> Json.arr(".*forbidden.*"))),
  )))

  lazy val setup: Unit = {
    Seq(open, guarded).foreach(p => assert(client.forLlmEntity("providers").upsertEntity(p).awaitf(10.seconds).createdOrUpdated, s"${p.name} should be saved"))
    await(5.seconds)
  }

  def agent(provider: AiProvider, more: JsObject = Json.obj()): AgentConfig =
    AgentConfig.from(Json.obj("name" -> "agent", "provider" -> provider.id, "instructions" -> "You are an agent") ++ more)

  def run(agent: AgentConfig, input: String, rcfg: AgentRunConfig = AgentRunConfig(), attrs: TypedMap = TypedMap.empty): Either[JsValue, String] = {
    setup
    received.clear()
    given env: Env = otoroshi.env
    agent.runStr(input, rcfg, attrs, None).awaitf(30.seconds)
  }

  def calls: Seq[JsValue] = received.toArray(Array.empty[JsValue]).toSeq
  // the calls of the agents started with the objective "work"
  def started: Seq[JsValue] = calls.filter(_.select("messages").as[Seq[JsObject]].exists(_.select("content").asOptString.contains("work")))
  def tools(call: JsValue): Seq[String] = call.select("tools").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map(_.select("function").select("name").asString.stripPrefix("wasm_____inline_"))

  // an agent with every tool, whose profile has every tool too
  lazy val starter = agent(open, Json.obj("built_in_tools" -> Json.obj("all" -> true, "sub_agents" -> Json.arr(
    Json.obj("name" -> "worker", "model" -> "a-worker-model", "built_in_tools" -> Json.obj("all" -> true)),
  ))))

  test("an agent starts others, that have its tools but the one to start agents") {
    val result = run(starter, "start 1")
    assert(result.exists(_.contains("\"ok\":true")), s"got $result")
    assertEquals(started.size, 1)
    assert(tools(calls.head).contains("spawn_agent"), "the first agent starts agents")
    assert(tools(started.head).contains("task_create"), s"${tools(started.head)}")
    assert(!tools(started.head).contains("spawn_agent"), s"${tools(started.head)}")
  }

  test("a run starts a limited number of agents") {
    assertEquals(AgentRunConfig.from(Json.obj()).maxStartedAgents, 20)
    val rcfg = AgentRunConfig.from(Json.obj("max_started_agents" -> 2))
    // two runs with the same attributes: each one has its own count
    val attrs = TypedMap.empty
    (1 to 2).foreach { _ =>
      val result = run(starter, "start 4", rcfg, attrs)
      assertEquals(started.size, 2)
      assertEquals(result.toOption.map(_.split("maximum number of agents").length - 1), Some(2), s"got $result")
    }
  }

  test("the calls of the started agents are the ones of the caller") {
    def attrs(metadata: (String, String)*) = TypedMap(Keys.ApiKeyKey -> ApiKey(clientId = "key", clientSecret = "secret", clientName = "key", authorizedEntities = Seq.empty, metadata = metadata.toMap))
    assert(run(starter, "start 1", attrs = attrs()).exists(_.contains("\"ok\":true")))
    assertEquals(started.map(_.select("model").asString), Seq("a-worker-model"))
    val limited = run(starter, "start 1", attrs = attrs("ai_models_include" -> "a-model"))
    assert(limited.exists(r => r.contains("\"ok\":false") && r.contains("you can't use this model")), s"got $limited")
    assertEquals(started, Seq.empty)
  }

  test("the calls of an agent a task is delegated to are the ones of the caller") {
    setup
    given env: Env = otoroshi.env
    val config = agent(open, Json.obj(
      "built_in_tools" -> Json.obj("agent" -> true),
      "handoffs" -> Json.arr(Json.obj("agent" -> Json.obj("name" -> "worker", "provider" -> open.id, "model" -> "a-worker-model", "instructions" -> "You work"))),
    ))
    def delegate(rcfg: AgentRunConfig, metadata: (String, String)*): String = {
      received.clear()
      val attrs = TypedMap(Keys.ApiKeyKey -> ApiKey(clientId = "key", clientSecret = "secret", clientName = "key", authorizedEntities = Seq.empty, metadata = metadata.toMap))
      val tool = BuiltInToolsFactory.createBuiltInTools(config.builtInTools, new AtomicReference(AgentScratchpad()), config, rcfg, env, None, attrs).find(_.declaration.name == "delegate").get
      tool.call(Json.obj("objective" -> "work").stringify, attrs, env, ec).awaitf(30.seconds)
    }
    assertEquals(delegate(AgentRunConfig()), Json.obj("ok" -> true, "result" -> "hello").stringify)
    assertEquals(started.map(_.select("model").asString), Seq("a-worker-model"))
    val limited = delegate(AgentRunConfig(), "ai_models_include" -> "a-model")
    assert(limited.contains("\"ok\":false") && limited.contains("you can't use this model"), s"got $limited")
    assert(delegate(AgentRunConfig(maxStartedAgents = 0)).contains("maximum number of agents"))
    assertEquals(started, Seq.empty)
  }

  test("the guardrails of the provider apply to the calls of an agent, with the ones of the agent") {
    given env: Env = otoroshi.env
    assertEquals(run(agent(guarded), "something fine"), Right("hello"))
    val own = agent(guarded, Json.obj("guardrails" -> Json.arr(
      Json.obj("id" -> "regex", "before" -> true, "after" -> false, "config" -> Json.obj("deny" -> Json.arr(".*unwanted.*"))),
    )))
    Seq(agent(guarded) -> "something forbidden", own -> "something forbidden", own -> "something unwanted").foreach { case (config, input) =>
      val result = run(config, input)
      assertEquals(result.left.toOption.flatMap(_.select("error").asOptString), Some("guardrail_denied"), s"$input: got $result")
      assertEquals(calls, Seq.empty, input)
    }
    assertEquals(run(agent(guarded), "something unwanted"), Right("hello"))
    received.clear()
    val streamed = agent(guarded).stream(AgentInput.from("something forbidden"), wfr = None).awaitf(30.seconds)
    assert(streamed.isRight, s"got $streamed")
    assertEquals(calls, Seq.empty)
  }
}
