package com.cloud.apim.otoroshi.extensions.aigateway.agents

import java.io.File
import java.nio.file.{Files, StandardOpenOption}
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import com.cloud.apim.otoroshi.extensions.aigateway.{DocumentConverter, KreuzbergHelper}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.{LettuceRedisClientManager, PgPoolManager}
import otoroshi.env.Env
import otoroshi.next.workflow.WorkflowRun
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import scala.jdk.CollectionConverters.*
import scala.collection.concurrent.TrieMap
import scala.concurrent.{ExecutionContext, Future, Promise, blocking}
import scala.util.Try
import play.api.libs.ws.WSBodyWritables.given

object BuiltInToolsFactory {

  private val verifiedPgKvTables = new TrieMap[String, Boolean]()

  private def toScalaFuture[T](stage: java.util.concurrent.CompletionStage[T]): Future[T] = {
    val promise = Promise[T]()
    stage.whenComplete(new java.util.function.BiConsumer[T, Throwable] {
      override def accept(result: T, error: Throwable): Unit = {
        if (error != null) promise.failure(error)
        else promise.success(result)
      }
    })
    promise.future
  }

  private def ensurePgKvTable(pool: io.vertx.sqlclient.Pool)(using ec: ExecutionContext): Future[Unit] = {
    val key = pool.toString
    if (verifiedPgKvTables.contains(key)) {
      Future.successful(())
    } else {
      PgPoolManager.exec(pool,
        """CREATE TABLE IF NOT EXISTS otoroshi_agent_kv (
          namespace TEXT NOT NULL,
          key TEXT NOT NULL,
          value TEXT NOT NULL,
          PRIMARY KEY (namespace, key)
        )"""
      ).map { _ =>
        verifiedPgKvTables.put(key, true)
        ()
      }.recover { case _ =>
        verifiedPgKvTables.put(key, true)
        ()
      }
    }
  }

  private def truncate(s: String, maxLen: Int): String = {
    s //if (s.length <= maxLen) s else s.take(maxLen) + s"\n... (truncated, ${s.length - maxLen} chars omitted)"
  }

  private def resolveSafePath(allowedPaths: Seq[String], requestedPath: String): Either[String, File] = {
    val file = new File(requestedPath)
    val resolved = if (file.isAbsolute) {
      file.getCanonicalFile
    } else {
      new File(allowedPaths.head, requestedPath).getCanonicalFile
    }
    if (isAllowed(allowedPaths, resolved)) {
      Right(resolved)
    } else {
      Left(s"Access denied: path '${requestedPath}' is outside allowed directories")
    }
  }

  // whether a file is one of the allowed paths or is held by one of them, once its links are followed
  private def isAllowed(allowedPaths: Seq[String], file: File): Boolean = {
    val path = file.getCanonicalFile.toPath
    allowedPaths.exists(root => path.startsWith(new File(root).getCanonicalFile.toPath))
  }

  // the environment variables every command gets, with the ones of `command_env`
  private val commandEnvironment = Seq("PATH", "HOME")

  // Runs a command with `sh`. After `timeoutMs` it is stopped, with what it started. What it left running in the
  // background keeps its output open: it is waited for until `timeoutMs` as well, then the answer is what was written
  private def runCommand(command: String, workDir: File, timeoutMs: Long, envNames: Seq[String]): JsObject = {
    val pb = new ProcessBuilder("/bin/sh", "-c", command)
    pb.directory(workDir)
    pb.redirectErrorStream(true)
    pb.environment().clear()
    (commandEnvironment ++ envNames).foreach(name => Option(System.getenv(name)).foreach(value => pb.environment().put(name, value)))
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    val process = pb.start()
    val output = new java.io.ByteArrayOutputStream()
    val answered = new AtomicBoolean(false)
    val reader = new Thread(() => {
      Try {
        val buffer = new Array[Byte](8192)
        Iterator.continually(process.getInputStream.read(buffer)).takeWhile(_ >= 0).foreach { read =>
          if (!answered.get()) output.write(buffer, 0, read)
        }
      }
      ()
    }, "agent-command-output")
    reader.setDaemon(true)
    reader.start()
    val completed = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
    if (!completed) {
      val started = process.descendants().iterator().asScala.toList
      process.destroyForcibly()
      started.foreach(_.destroyForcibly())
    }
    reader.join(if (completed) Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())) else 1000L)
    answered.set(true)
    val out = truncate(output.toString("UTF-8"), 40000)
    if (completed) {
      val exitCode = process.exitValue()
      Json.obj("ok" -> (exitCode == 0), "exitCode" -> exitCode, "command" -> command, "output" -> out)
    } else {
      Json.obj("ok" -> false, "error" -> "Command timed out", "command" -> command, "output" -> out)
    }
  }

  // one more agent in the run of the one that starts it: what the tool that starts it answers
  private def startAgent(startedAgents: AtomicInteger, rcfg: AgentRunConfig)(run: => Future[Either[JsValue, AgentOutput]])(answer: AgentOutput => JsObject)(using ec: ExecutionContext): Future[String] = {
    StartedAgents.refusal(startedAgents, rcfg) match {
      case Some(err) => Future.successful(Json.obj("ok" -> false, "error" -> err).stringify)
      case None => run.map {
        case Left(err) => Json.obj("ok" -> false, "error" -> err).stringify
        case Right(output) => answer(output).stringify
      }
    }
  }

  def createBuiltInTools(
    config: AgentBuiltInTools,
    scratchpadRef: AtomicReference[AgentScratchpad],
    agent: AgentConfig,
    rcfg: AgentRunConfig,
    env: Env,
    wfr: Option[WorkflowRun],
    attrs: TypedMap = TypedMap.empty,
    startedAgents: AtomicInteger = new AtomicInteger(0),
    documents: Env => Option[DocumentConverter] = KreuzbergHelper.converter(using _)
  ): Seq[InlineFunction] = {
    val tools = Seq.newBuilder[InlineFunction]
    val allowedPaths = config.allowedPaths

    // ======== Workspace tools ========

    if (config.isEnabled("list_files") && allowedPaths.nonEmpty) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "list_files",
          description = "List files and directories at a given path",
          strict = false,
          parameters = Json.obj(
            "path" -> Json.obj("type" -> "string", "description" -> "Path to list (absolute or relative to workspace)"),
            "recursive" -> Json.obj("type" -> "boolean", "description" -> "List recursively (default: false)"),
            "maxEntries" -> Json.obj("type" -> "integer", "description" -> "Max entries to return (default: 300)")
          )
        ),
        call = (args, _, _, _) => {
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val path = json.select("path").asOptString.getOrElse(".")
          val recursive = json.select("recursive").asOpt[Boolean].getOrElse(false)
          val maxEntries = json.select("maxEntries").asOpt[Int].getOrElse(300)
          resolveSafePath(allowedPaths, path) match {
            case Left(err) => Future.successful(Json.obj("error" -> err).stringify)
            case Right(dir) =>
              try {
                val entries = if (recursive) {
                  Files.walk(dir.toPath).iterator().asScala
                    .take(maxEntries + 1)
                    .filter(_ != dir.toPath)
                    .take(maxEntries)
                    .map { p =>
                      val f = p.toFile
                      Json.obj(
                        "path" -> p.toString,
                        "type" -> (if (f.isDirectory) "dir" else "file"),
                        "size" -> (if (f.isFile) f.length() else 0L)
                      )
                    }.toSeq
                } else {
                  Option(dir.listFiles()).map(_.toSeq).getOrElse(Seq.empty)
                    .take(maxEntries)
                    .map { f =>
                      Json.obj(
                        "path" -> f.getCanonicalPath,
                        "type" -> (if (f.isDirectory) "dir" else "file"),
                        "size" -> (if (f.isFile) f.length() else 0L)
                      )
                    }
                }
                Future.successful(Json.obj("root" -> dir.getCanonicalPath, "entries" -> entries).stringify)
              } catch {
                case e: Exception => Future.successful(Json.obj("error" -> e.getMessage).stringify)
              }
          }
        }
      )
    }

    if (config.isEnabled("read_file") && allowedPaths.nonEmpty) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "read_file",
          description = "Read a text file content",
          strict = false,
          parameters = Json.obj(
            "path" -> Json.obj("type" -> "string", "description" -> "Path to the file"),
            "maxChars" -> Json.obj("type" -> "integer", "description" -> "Max characters to read (default: 30000)")
          ),
          required = Seq("path")
        ),
        call = (args, _, _, _) => {
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val path = json.select("path").asOptString.getOrElse("")
          val maxChars = json.select("maxChars").asOpt[Int].getOrElse(30000)
          resolveSafePath(allowedPaths, path) match {
            case Left(err) => Future.successful(Json.obj("error" -> err).stringify)
            case Right(file) =>
              try {
                val content = new String(Files.readAllBytes(file.toPath), "UTF-8")
                Future.successful(Json.obj("path" -> file.getCanonicalPath, "content" -> truncate(content, maxChars)).stringify)
              } catch {
                case e: Exception => Future.successful(Json.obj("error" -> e.getMessage).stringify)
              }
          }
        }
      )
    }

    if (config.isEnabled("write_file") && allowedPaths.nonEmpty) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "write_file",
          description = "Write content to a text file (creates parent directories if needed)",
          strict = false,
          parameters = Json.obj(
            "path" -> Json.obj("type" -> "string", "description" -> "Path to the file"),
            "content" -> Json.obj("type" -> "string", "description" -> "Content to write")
          ),
          required = Seq("path", "content")
        ),
        call = (args, _, _, _) => {
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val path = json.select("path").asOptString.getOrElse("")
          val content = json.select("content").asOptString.getOrElse("")
          resolveSafePath(allowedPaths, path) match {
            case Left(err) => Future.successful(Json.obj("error" -> err).stringify)
            case Right(file) =>
              try {
                file.getParentFile.mkdirs()
                Files.write(file.toPath, content.getBytes("UTF-8"))
                Future.successful(Json.obj("ok" -> true, "path" -> file.getCanonicalPath).stringify)
              } catch {
                case e: Exception => Future.successful(Json.obj("error" -> e.getMessage).stringify)
              }
          }
        }
      )
    }

    if (config.isEnabled("append_file") && allowedPaths.nonEmpty) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "append_file",
          description = "Append content to a file",
          strict = false,
          parameters = Json.obj(
            "path" -> Json.obj("type" -> "string", "description" -> "Path to the file"),
            "content" -> Json.obj("type" -> "string", "description" -> "Content to append")
          ),
          required = Seq("path", "content")
        ),
        call = (args, _, _, _) => {
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val path = json.select("path").asOptString.getOrElse("")
          val content = json.select("content").asOptString.getOrElse("")
          resolveSafePath(allowedPaths, path) match {
            case Left(err) => Future.successful(Json.obj("error" -> err).stringify)
            case Right(file) =>
              try {
                file.getParentFile.mkdirs()
                Files.write(file.toPath, content.getBytes("UTF-8"), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
                Future.successful(Json.obj("ok" -> true, "path" -> file.getCanonicalPath).stringify)
              } catch {
                case e: Exception => Future.successful(Json.obj("error" -> e.getMessage).stringify)
              }
          }
        }
      )
    }

    if (config.isEnabled("search_in_files") && allowedPaths.nonEmpty) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "search_in_files",
          description = "Search for a text pattern across files in the workspace",
          strict = false,
          parameters = Json.obj(
            "query" -> Json.obj("type" -> "string", "description" -> "Text pattern to search for"),
            "path" -> Json.obj("type" -> "string", "description" -> "Directory to search in (default: workspace root)"),
            "maxResults" -> Json.obj("type" -> "integer", "description" -> "Max results to return (default: 100)")
          ),
          required = Seq("query")
        ),
        call = (args, _, _, _) => {
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val query = json.select("query").asOptString.getOrElse("")
          val path = json.select("path").asOptString.getOrElse(".")
          val maxResults = json.select("maxResults").asOpt[Int].getOrElse(100)
          resolveSafePath(allowedPaths, path) match {
            case Left(err) => Future.successful(Json.obj("error" -> err).stringify)
            case Right(dir) =>
              try {
                val results = Seq.newBuilder[JsObject]
                var count = 0
                Files.walk(dir.toPath).iterator().asScala
                  .filter(p => count < maxResults && p.toFile.isFile && isAllowed(allowedPaths, p.toFile))
                  .foreach { p =>
                    try {
                      val lines = new String(Files.readAllBytes(p), "UTF-8").split("\n")
                      lines.zipWithIndex.foreach { case (line, idx) =>
                        if (line.contains(query) && count < maxResults) {
                          results += Json.obj(
                            "path" -> p.toString,
                            "line" -> (idx + 1),
                            "snippet" -> truncate(line.trim, 500)
                          )
                          count += 1
                        }
                      }
                    } catch {
                      case _: Exception => // skip binary/unreadable files
                    }
                  }
                Future.successful(Json.obj("query" -> query, "results" -> results.result()).stringify)
              } catch {
                case e: Exception => Future.successful(Json.obj("error" -> e.getMessage).stringify)
              }
          }
        }
      )
    }

    // ======== Shell tool ========

    if (config.isEnabled("run_command") && allowedPaths.nonEmpty) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "run_command",
          description = "Run a shell command in the workspace directory",
          strict = false,
          parameters = Json.obj(
            "command" -> Json.obj("type" -> "string", "description" -> "The shell command to execute"),
            "cwd" -> Json.obj("type" -> "string", "description" -> "Working directory (default: first allowed path)"),
            "timeoutMs" -> Json.obj("type" -> "integer", "description" -> s"Timeout in ms (default and maximum: ${config.commandTimeout})")
          ),
          required = Seq("command")
        ),
        call = (args, _, _, innerEc) => {
          given ec: ExecutionContext = innerEc
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val command = json.select("command").asOptString.getOrElse("")
          val cwd = json.select("cwd").asOptString.getOrElse(allowedPaths.head)
          val timeoutMs = json.select("timeoutMs").asOpt[Int].filter(_ > 0).map(Math.min(_, config.commandTimeout)).getOrElse(config.commandTimeout)
          resolveSafePath(allowedPaths, cwd) match {
            case Left(err) => Future.successful(Json.obj("error" -> err).stringify)
            case Right(workDir) =>
              Future(blocking(runCommand(command, workDir, timeoutMs.toLong, config.commandEnv).stringify)).recover {
                case e: Exception => Json.obj("error" -> e.getMessage).stringify
              }
          }
        }
      )
    }

    // ======== Task tools ========

    if (config.isEnabled("task_create")) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "task_create",
          description = "Create a new task to track work progress",
          strict = false,
          parameters = Json.obj(
            "title" -> Json.obj("type" -> "string"),
            "description" -> Json.obj("type" -> "string"),
            "status" -> Json.obj("type" -> "string", "enum" -> Json.arr("todo", "in_progress", "done", "blocked"))
          ),
          required = Seq("title")
        ),
        call = (args, _, _, _) => {
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val id = s"task_${java.util.UUID.randomUUID().toString.take(8)}"
          val task = ScratchpadTask(
            id = id,
            title = json.select("title").asOptString.getOrElse("Untitled"),
            description = json.select("description").asOptString.getOrElse(""),
            status = json.select("status").asOptString.getOrElse("todo")
          )
          scratchpadRef.updateAndGet(s => s.copy(tasks = s.tasks :+ task))
          Future.successful(Json.obj("ok" -> true, "task_id" -> id).stringify)
        }
      )
    }

    if (config.isEnabled("task_update")) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "task_update",
          description = "Update a task's status or fields",
          strict = false,
          parameters = Json.obj(
            "id" -> Json.obj("type" -> "string"),
            "status" -> Json.obj("type" -> "string", "enum" -> Json.arr("todo", "in_progress", "done", "blocked")),
            "title" -> Json.obj("type" -> "string"),
            "description" -> Json.obj("type" -> "string")
          ),
          required = Seq("id")
        ),
        call = (args, _, _, _) => {
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val id = json.select("id").asOptString.getOrElse("")
          val updated = scratchpadRef.updateAndGet { s =>
            s.copy(tasks = s.tasks.map { t =>
              if (t.id == id) {
                t.copy(
                  status = json.select("status").asOptString.getOrElse(t.status),
                  title = json.select("title").asOptString.getOrElse(t.title),
                  description = json.select("description").asOptString.getOrElse(t.description)
                )
              } else t
            })
          }
          val found = updated.tasks.exists(_.id == id)
          Future.successful(Json.obj("ok" -> found, "task_id" -> id).stringify)
        }
      )
    }

    if (config.isEnabled("task_get")) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "task_get",
          description = "Get a task by id",
          strict = false,
          parameters = Json.obj(
            "id" -> Json.obj("type" -> "string")
          ),
          required = Seq("id")
        ),
        call = (args, _, _, _) => {
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val id = json.select("id").asOptString.getOrElse("")
          val task = scratchpadRef.get().tasks.find(_.id == id)
          task match {
            case None => Future.successful(Json.obj("error" -> s"Task $id not found").stringify)
            case Some(t) => Future.successful(Json.obj("id" -> t.id, "title" -> t.title, "description" -> t.description, "status" -> t.status).stringify)
          }
        }
      )
    }

    if (config.isEnabled("task_list")) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "task_list",
          description = "List all tasks",
          strict = false,
          parameters = Json.obj()
        ),
        call = (_, _, _, _) => {
          val tasks = scratchpadRef.get().tasks.map(t => Json.obj("id" -> t.id, "title" -> t.title, "description" -> t.description, "status" -> t.status))
          Future.successful(Json.obj("tasks" -> tasks).stringify)
        }
      )
    }

    // ======== Plan tools ========

    if (config.isEnabled("plan_set")) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "plan_set",
          description = "Set or replace the current working plan",
          strict = false,
          parameters = Json.obj(
            "goal" -> Json.obj("type" -> "string"),
            "steps" -> Json.obj("type" -> "array", "items" -> Json.obj(
              "type" -> "object",
              "properties" -> Json.obj(
                "id" -> Json.obj("type" -> "string"),
                "title" -> Json.obj("type" -> "string"),
                "status" -> Json.obj("type" -> "string")
              ),
              "required" -> Json.arr("title")
            ))
          ),
          required = Seq("goal", "steps")
        ),
        call = (args, _, _, _) => {
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val plan = ScratchpadPlan(
            goal = json.select("goal").asOptString.getOrElse(""),
            steps = json.select("steps").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map { s =>
              ScratchpadPlanStep(
                id = s.select("id").asOptString.getOrElse(java.util.UUID.randomUUID().toString.take(8)),
                title = s.select("title").asOptString.getOrElse(""),
                status = s.select("status").asOptString.getOrElse("todo")
              )
            }
          )
          scratchpadRef.updateAndGet(s => s.copy(plan = Some(plan)))
          Future.successful(Json.obj("ok" -> true).stringify)
        }
      )
    }

    if (config.isEnabled("plan_get")) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "plan_get",
          description = "Get the current working plan",
          strict = false,
          parameters = Json.obj()
        ),
        call = (_, _, _, _) => {
          val plan = scratchpadRef.get().plan
          plan match {
            case None => Future.successful(Json.obj("plan" -> JsNull).stringify)
            case Some(p) => Future.successful(Json.obj(
              "goal" -> p.goal,
              "steps" -> p.steps.map(s => Json.obj("id" -> s.id, "title" -> s.title, "status" -> s.status))
            ).stringify)
          }
        }
      )
    }

    // ======== Memory tools ========

    if (config.isEnabled("memory_set")) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "memory_set",
          description = "Store a key-value pair in the agent's working memory",
          strict = false,
          parameters = Json.obj(
            "key" -> Json.obj("type" -> "string"),
            "value" -> Json.obj("description" -> "Any JSON value")
          ),
          required = Seq("key", "value")
        ),
        call = (args, _, _, _) => {
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val key = json.select("key").asOptString.getOrElse("_")
          val value = json.select("value").asOpt[JsValue].getOrElse(JsNull)
          scratchpadRef.updateAndGet(s => s.copy(notes = s.notes + (key -> value)))
          Future.successful(Json.obj("ok" -> true, "key" -> key).stringify)
        }
      )
    }

    if (config.isEnabled("memory_get")) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "memory_get",
          description = "Read a value from the agent's working memory",
          strict = false,
          parameters = Json.obj(
            "key" -> Json.obj("type" -> "string")
          ),
          required = Seq("key")
        ),
        call = (args, _, _, _) => {
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val key = json.select("key").asOptString.getOrElse("_")
          val value = scratchpadRef.get().notes.get(key)
          value match {
            case None => Future.successful(Json.obj("key" -> key, "found" -> false).stringify)
            case Some(v) => Future.successful(Json.obj("key" -> key, "found" -> true, "value" -> v).stringify)
          }
        }
      )
    }

    if (config.isEnabled("memory_list")) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "memory_list",
          description = "List all working memory entries",
          strict = false,
          parameters = Json.obj()
        ),
        call = (_, _, _, _) => {
          val notes = scratchpadRef.get().notes
          Future.successful(Json.obj("entries" -> JsObject(notes.toSeq)).stringify)
        }
      )
    }

    // ======== Agent delegation tool ========

    if (config.isEnabled("delegate") && agent.handoffs.nonEmpty) {
      val availableAgents = agent.handoffs.filter(_.enabled)
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "delegate",
          description = "Delegate a scoped subtask to a sub-agent. Available agents: " +
            availableAgents.map(h => s"'${h.agent.name}': ${h.agent.description}").mkString(", "),
          strict = false,
          parameters = Json.obj(
            "objective" -> Json.obj("type" -> "string", "description" -> "Clear description of what the sub-agent should accomplish"),
            "agent_name" -> Json.obj("type" -> "string", "description" -> "Name of the agent to delegate to")
          ),
          required = Seq("objective")
        ),
        call = (args, _, innerEnv, innerEc) => {
          given implEc: ExecutionContext = innerEc
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val objective = json.select("objective").asOptString.getOrElse("")
          val agentName = json.select("agent_name").asOptString
          val targetHandoff = agentName match {
            case Some(name) => availableAgents.find(_.agent.name.toLowerCase == name.toLowerCase)
            case None => availableAgents.headOption
          }
          targetHandoff match {
            case None => Future.successful(Json.obj("error" -> "No matching agent found").stringify)
            case Some(handoff) =>
              val subRcfg = rcfg.copy(
                provider = agent.provider.orElse(rcfg.provider),
                model = agent.model.orElse(rcfg.model),
                modelOptions = agent.modelOptions.orElse(rcfg.modelOptions),
              )
              startAgent(startedAgents, subRcfg) {
                handoff.on_handoff.foreach(_.apply(AgentInput.from(objective)))
                new AgentRunner(innerEnv).runStarted(handoff.agent, AgentInput.from(objective), subRcfg, attrs, wfr, startedAgents)
              } { output => Json.obj("ok" -> true, "result" -> output.wholeTextContent) }
          }
        }
      )
    }

    // ======== HTTP call tool ========

    if (config.isEnabled("http_call")) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "http_call",
          description = "Make an HTTP request to a URL and return the response",
          strict = false,
          parameters = Json.obj(
            "url" -> Json.obj("type" -> "string", "description" -> "The URL to call"),
            "method" -> Json.obj("type" -> "string", "description" -> "HTTP method (default: GET)", "enum" -> Json.arr("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")),
            "headers" -> Json.obj("type" -> "object", "description" -> "Request headers as key-value pairs"),
            "body" -> Json.obj("description" -> "Request body (string or JSON object)"),
            "timeout" -> Json.obj("type" -> "integer", "description" -> "Timeout in ms (default: 30000)"),
            "convert_to_markdown" -> Json.obj("type" -> "boolean", "description" -> "If true, convert the response body to markdown using Kreuzberg (default: false)")
          ),
          required = Seq("url")
        ),
        call = (args, _, innerEnv, innerEc) => {
          given implEc: ExecutionContext = innerEc
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val url = json.select("url").asOptString.getOrElse("")
          val method = json.select("method").asOptString.getOrElse("GET").toUpperCase
          val headers = json.select("headers").asOpt[JsObject].getOrElse(Json.obj())
          val bodyOpt = json.select("body").asOpt[JsValue]
          val timeout = json.select("timeout").asOpt[Int].getOrElse(30000)
          val convertToMarkdown = json.select("convert_to_markdown").asOpt[Boolean].getOrElse(false)

          try {
            val headerSeq = headers.fields.toSeq.map { case (k, v) => (k, v.asOpt[String].getOrElse(v.toString())) }
            var req = innerEnv.Ws
              .url(url)
              .withRequestTimeout(scala.concurrent.duration.Duration(timeout.toLong, "millis"))
              .withHttpHeaders(headerSeq*)
              .withFollowRedirects(true)
            req = bodyOpt match {
              case Some(JsString(s)) => req.withBody(s)
              case Some(obj: JsObject) => req.addHttpHeaders("Content-Type" -> "application/json").withBody(obj)
              case Some(arr: JsArray) => req.addHttpHeaders("Content-Type" -> "application/json").withBody(arr)
              case _ => req
            }
            req.execute(method).flatMap { resp =>
              val respHeaders = resp.headers.map { case (k, v) => k -> JsString(v.mkString(", ")) }
              if (convertToMarkdown) {
                val contentType = resp.header("Content-Type").getOrElse("application/octet-stream").split(";").head.trim
                KreuzbergHelper.extractFromBytes(resp.bodyAsBytes.toArray, contentType)(using env, implEc).map { markdown =>
                  Json.obj(
                    "status" -> resp.status,
                    "headers" -> JsObject(respHeaders.toSeq),
                    "body" -> truncate(markdown, 40000),
                    "converted_to_markdown" -> true
                  ).stringify
                }.recover {
                  case e: Exception =>
                    Json.obj(
                      "status" -> resp.status,
                      "headers" -> JsObject(respHeaders.toSeq),
                      "body" -> truncate(resp.body, 40000),
                      "convert_to_markdown_error" -> e.getMessage
                    ).stringify
                }
              } else {
                Future.successful(Json.obj(
                  "status" -> resp.status,
                  "headers" -> JsObject(respHeaders.toSeq),
                  "body" -> truncate(resp.body, 40000)
                ).stringify)
              }
            }.recover {
              case e: Exception => Json.obj("error" -> e.getMessage).stringify
            }
          } catch {
            case e: Exception => Future.successful(Json.obj("error" -> e.getMessage).stringify)
          }
        }
      )
    }

    // ======== Content to Markdown tool ========

    if (config.isEnabled("content_to_markdown")) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "content_to_markdown",
          description = "Convert a document (PDF, DOCX, HTML, etc.) from a URL or raw bytes to markdown text",
          strict = false,
          parameters = Json.obj(
            "url" -> Json.obj("type" -> "string", "description" -> "URL of the document to convert"),
            "content" -> Json.obj("type" -> "string", "description" -> "Base64-encoded document bytes (alternative to url)"),
            "content_type" -> Json.obj("type" -> "string", "description" -> "MIME type of the content (required when using content)")
          )
        ),
        call = (args, _, innerEnv, innerEc) => {
          given implEc: ExecutionContext = innerEc
          given implEnv: Env = innerEnv
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val urlOpt = json.select("url").asOptString
          val contentOpt = json.select("content").asOptString
          val contentTypeOpt = json.select("content_type").asOptString

          val result: Future[String] = (documents(innerEnv), urlOpt, contentOpt, contentTypeOpt) match {
            case (None, _, _, _) =>
              Future.successful(Json.obj("error" -> KreuzbergHelper.errorMsg).stringify)
            case (Some(converter), Some(url), _, _) =>
              converter.fromPublicUrl(url, allowedHosts = config.contentToMarkdownAllowedHosts).map { case (md, srcType) =>
                Json.obj("content" -> truncate(md, 40000), "source_type" -> srcType).stringify
              }
            case (Some(converter), _, Some(b64), Some(ct)) =>
              val bytes = java.util.Base64.getDecoder.decode(b64)
              converter.fromBytes(bytes, ct).map { md =>
                Json.obj("content" -> truncate(md, 40000), "source_type" -> ct).stringify
              }
            case _ =>
              Future.successful(Json.obj("error" -> "provide 'url' or 'content' + 'content_type'").stringify)
          }
          result.recover {
            case e: Exception => Json.obj("error" -> e.getMessage).stringify
          }
        }
      )
    }

    // ======== Spawn agent tool ========

    if (config.isEnabled("spawn_agent")) {
      val profiles = config.subAgents
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "spawn_agent",
          description = "Spawn a sub-agent to handle a scoped subtask autonomously. " +
            "You provide the instructions (system prompt) and objective. " +
            (if (profiles.nonEmpty) "Available agent profiles: " + profiles.map(p => s"'${p.name}': ${p.description}").mkString(", ")
             else "No profiles configured — provide instructions directly."),
          strict = false,
          parameters = Json.obj(
            "objective" -> Json.obj("type" -> "string", "description" -> "The task the sub-agent should accomplish"),
            "instructions" -> Json.obj("type" -> "string", "description" -> "System prompt / instructions for the sub-agent"),
            "agent_profile" -> Json.obj("type" -> "string", "description" -> "Name of a pre-configured agent profile (optional, provides tools/model config)")
          ),
          required = Seq("objective", "instructions")
        ),
        call = (args, _, innerEnv, innerEc) => {
          given implEc: ExecutionContext = innerEc
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val objective = json.select("objective").asOptString.getOrElse("")
          val instructions = json.select("instructions").asOptString.getOrElse("")
          val profileName = json.select("agent_profile").asOptString
          val profile = profileName.flatMap(name => profiles.find(_.name.toLowerCase == name.toLowerCase))

          // Build sub-agent config from profile (if any) + LLM-provided instructions
          val subAgentBuiltInTools = profile.flatMap(_.builtInTools).getOrElse(config).withoutSubAgents
          val subAgent = AgentConfig(
            name = profile.map(_.name).getOrElse("sub_agent"),
            description = profile.map(_.description).getOrElse(""),
            instructions = Seq(instructions),
            provider = profile.flatMap(_.provider).orElse(agent.provider),
            model = profile.flatMap(_.model).orElse(agent.model),
            modelOptions = profile.flatMap(_.modelOptions).orElse(agent.modelOptions),
            tools = Seq.empty,
            mcpConnectors = Seq.empty,
            builtInTools = subAgentBuiltInTools,
          )
          val subRcfg = rcfg.copy(
            provider = subAgent.provider.orElse(rcfg.provider),
            model = subAgent.model.orElse(rcfg.model),
            modelOptions = subAgent.modelOptions.orElse(rcfg.modelOptions),
          )
          startAgent(startedAgents, subRcfg) {
            new AgentRunner(innerEnv).runStarted(subAgent, AgentInput.from(objective), subRcfg, attrs, wfr, startedAgents)
          } { output => Json.obj("ok" -> true, "agent" -> subAgent.name, "result" -> output.wholeTextContent) }
        }
      )
    }

    // ======== Persistent KV tools ========

    if (config.isEnabled("persistent_kv_set") && config.persistentKvUri.isDefined) {
      val kvUri = config.persistentKvUri.get
      val rawNamespace = config.persistentKvNamespace.getOrElse(s"agent-kv:${agent.name}:default")
      val namespace = if (rawNamespace.contains("${")) rawNamespace.evaluateEl(attrs)(using env) else rawNamespace
      val isRedis = kvUri.startsWith("redis://") || kvUri.startsWith("rediss://")

      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "persistent_kv_set",
          description = "Store a key-value pair in the agent's persistent memory (survives across sessions)",
          strict = false,
          parameters = Json.obj(
            "key" -> Json.obj("type" -> "string", "description" -> "The key to store"),
            "value" -> Json.obj("type" -> "string", "description" -> "The value to store (as string)")
          ),
          required = Seq("key", "value")
        ),
        call = (args, _, _, innerEc) => {
          given ec: ExecutionContext = innerEc
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val key = json.select("key").asOptString.getOrElse("_")
          val value = json.select("value").asOpt[JsValue].map(Json.stringify).getOrElse(json.select("value").asOptString.getOrElse(""))
          if (isRedis) {
            val conn = LettuceRedisClientManager.getConnection(kvUri)
            toScalaFuture(conn.async().hset(namespace, key, value))
              .map(_ => Json.obj("ok" -> true, "key" -> key).stringify)
              .recover { case e: Throwable => Json.obj("error" -> e.getMessage).stringify }
          } else {
            val pool = PgPoolManager.getPool(kvUri)
            ensurePgKvTable(pool).flatMap { _ =>
              PgPoolManager.exec(pool,
                "INSERT INTO otoroshi_agent_kv (namespace, key, value) VALUES ($1, $2, $3) ON CONFLICT (namespace, key) DO UPDATE SET value = EXCLUDED.value",
                Seq(namespace, key, value)
              ).map(_ => Json.obj("ok" -> true, "key" -> key).stringify)
            }.recover { case e: Throwable => Json.obj("error" -> e.getMessage).stringify }
          }
        }
      )

      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "persistent_kv_get",
          description = "Read a value from the agent's persistent memory by key",
          strict = false,
          parameters = Json.obj(
            "key" -> Json.obj("type" -> "string", "description" -> "The key to read")
          ),
          required = Seq("key")
        ),
        call = (args, _, _, innerEc) => {
          given ec: ExecutionContext = innerEc
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val key = json.select("key").asOptString.getOrElse("_")
          if (isRedis) {
            val conn = LettuceRedisClientManager.getConnection(kvUri)
            toScalaFuture(conn.async().hget(namespace, key))
              .map {
                case null => Json.obj("key" -> key, "found" -> false).stringify
                case v    => Json.obj("key" -> key, "found" -> true, "value" -> v).stringify
              }
              .recover { case e: Throwable => Json.obj("error" -> e.getMessage).stringify }
          } else {
            val pool = PgPoolManager.getPool(kvUri)
            PgPoolManager.query(pool,
              "SELECT value FROM otoroshi_agent_kv WHERE namespace = $1 AND key = $2",
              Seq(namespace, key)
            ).map { rows =>
              rows.headOption match {
                case Some(row) => Json.obj("key" -> key, "found" -> true, "value" -> row.getString("value")).stringify
                case None      => Json.obj("key" -> key, "found" -> false).stringify
              }
            }.recover { case e: Throwable => Json.obj("error" -> e.getMessage).stringify }
          }
        }
      )

      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "persistent_kv_delete",
          description = "Delete a key from the agent's persistent memory",
          strict = false,
          parameters = Json.obj(
            "key" -> Json.obj("type" -> "string", "description" -> "The key to delete")
          ),
          required = Seq("key")
        ),
        call = (args, _, _, innerEc) => {
          given ec: ExecutionContext = innerEc
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val key = json.select("key").asOptString.getOrElse("_")
          if (isRedis) {
            val conn = LettuceRedisClientManager.getConnection(kvUri)
            toScalaFuture(conn.async().hdel(namespace, key))
              .map(_ => Json.obj("ok" -> true, "key" -> key).stringify)
              .recover { case e: Throwable => Json.obj("error" -> e.getMessage).stringify }
          } else {
            val pool = PgPoolManager.getPool(kvUri)
            PgPoolManager.exec(pool,
              "DELETE FROM otoroshi_agent_kv WHERE namespace = $1 AND key = $2",
              Seq(namespace, key)
            ).map(_ => Json.obj("ok" -> true, "key" -> key).stringify)
              .recover { case e: Throwable => Json.obj("error" -> e.getMessage).stringify }
          }
        }
      )

      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "persistent_kv_list",
          description = "List all entries in the agent's persistent memory",
          strict = false,
          parameters = Json.obj()
        ),
        call = (_, _, _, innerEc) => {
          given ec: ExecutionContext = innerEc
          if (isRedis) {
            val conn = LettuceRedisClientManager.getConnection(kvUri)
            toScalaFuture(conn.async().hgetall(namespace))
              .map { map =>
                val entries = map.asScala.map { case (k, v) => Json.obj("key" -> k, "value" -> v) }.toSeq
                Json.obj("entries" -> entries).stringify
              }
              .recover { case e: Throwable => Json.obj("error" -> e.getMessage).stringify }
          } else {
            val pool = PgPoolManager.getPool(kvUri)
            PgPoolManager.query(pool,
              "SELECT key, value FROM otoroshi_agent_kv WHERE namespace = $1",
              Seq(namespace)
            ).map { rows =>
              val entries = rows.map(row => Json.obj("key" -> row.getString("key"), "value" -> row.getString("value")))
              Json.obj("entries" -> entries).stringify
            }.recover { case e: Throwable => Json.obj("error" -> e.getMessage).stringify }
          }
        }
      )
    }

    // ======== Final answer tool ========

    if (config.isEnabled("final_answer")) {
      tools += InlineFunction(
        InlineFunctionDeclaration(
          name = "final_answer",
          description = "Call this when the objective is fully completed. Pass your final response.",
          strict = false,
          parameters = Json.obj(
            "answer" -> Json.obj("type" -> "string", "description" -> "The final answer/result")
          ),
          required = Seq("answer")
        ),
        call = (args, _, _, _) => {
          val json = Try(Json.parse(args)).getOrElse(Json.obj())
          val answer = json.select("answer").asOptString.getOrElse(args)
          Future.successful(Json.obj("final_answer" -> answer).stringify)
        }
      )
    }

    tools.result()
  }
}
