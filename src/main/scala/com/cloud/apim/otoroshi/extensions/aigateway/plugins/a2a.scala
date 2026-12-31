package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.a2a.*
import com.cloud.apim.otoroshi.extensions.aigateway.agents.{AgentConfig, AgentInput, AgentRunConfig}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.A2AServer
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatMessageContent, ChatResponseChunk, InputChatMessage}
import otoroshi.env.Env
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig}
import otoroshi.next.plugins.api.*
import otoroshi.next.proxy.NgProxyEngineError
import otoroshi.next.workflow.{Node, WorkflowAdminExtension}
import otoroshi.utils.TypedMap
import otoroshi.utils.http.RequestImplicits.EnhancedRequestHeader
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import play.api.mvc.Results

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

// =====================================================================================================================
// A2A Server plugins (decision Q1=B, user note: separate Agent Card plugin + combine via NgPresetPlugin)
//  - A2AServerPlugin     : JSON-RPC binding dispatch (SendMessage sync in phase 1) on the route root
//  - A2AAgentCardPlugin  : serves the Agent Card on /.well-known/agent-card.json
//  - A2AServerPreset     : bundles the two from a single A2AServer reference
// =====================================================================================================================

case class A2AServerPluginConfig(ref: String) extends NgPluginConfig {
  def json: JsValue = A2AServerPluginConfig.format.writes(this)
}
object A2AServerPluginConfig {
  val default = A2AServerPluginConfig("")
  val configFlow: Seq[String] = Seq("ref")
  val configSchema: Option[JsObject] = Some(Json.obj(
    "ref" -> Json.obj(
      "type" -> "select",
      "label" -> "A2A Server",
      "props" -> Json.obj(
        "optionsFrom" -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/a2a-servers",
        "optionsTransformer" -> Json.obj("label" -> "name", "value" -> "id"),
      ),
    )
  ))
  val format = new Format[A2AServerPluginConfig] {
    override def writes(o: A2AServerPluginConfig): JsValue = Json.obj("ref" -> o.ref)
    override def reads(json: JsValue): JsResult[A2AServerPluginConfig] = Try {
      A2AServerPluginConfig(ref = json.select("ref").asOpt[String].getOrElse(""))
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
  }
}

object A2ASupportServer {

  // base url of the JSON-RPC endpoint (route root), derived from the incoming request
  def interfaceUrl(ctx: NgbBackendCallContext)(using env: Env): String = {
    val proto = ctx.rawRequest.theProtocol
    val host = ctx.rawRequest.theHost
    val basePath = ctx.request.path
      .replace(A2A.wellKnownPath, "")
      .replace(A2A.legacyWellKnownPath, "")
    s"$proto://$host$basePath"
  }

  def server(ref: String)(using env: Env): Option[A2AServer] =
    env.adminExtensions.extension[AiExtension].flatMap(_.states.a2aServer(ref))

  // what otoroshi calls a user whose token gives no email
  private val noEmail = Set("--", "No email")

  // who calls, by everything the plugins of the route tell of it: an api key can be the one of an application, used by
  // several users
  def callerOf(attrs: TypedMap): Option[JsObject] = {
    val token = attrs.get(otoroshi.plugins.Keys.MatchedInputTokenKey)
    def claim(name: String): Option[String] = token.flatMap(_.select(name).asOpt[String]).filter(_.nonEmpty)
    val known = Seq(
      attrs.get(otoroshi.plugins.Keys.ApiKeyKey).map(key => "apikey" -> JsString(key.clientId)),
      attrs.get(otoroshi.plugins.Keys.UserKey).filterNot(user => user.userId.isEmpty && noEmail.contains(user.email)).map(user => "user" -> Json.arr(user.authConfigId, user.email, user.userId)),
      claim("sub").orElse(claim("client_id")).orElse(claim("azp")).map(subject => "token" -> Json.arr(claim("iss"), subject)),
    ).flatten
    if (known.isEmpty) None else JsObject(known).some
  }

  def tasksOf(srv: A2AServer, attrs: TypedMap): A2ATaskOwner = A2ATaskOwner(srv.id, callerOf(attrs), srv.sharedTasks)

  // map A2A message parts (v1.0 unified part: text|url|raw|data + mediaType) to the extension's chat content parts
  def partsToContent(parts: Seq[A2APart]): Seq[ChatMessageContent] = parts.flatMap { p =>
    if (p.text.isDefined) Some(ChatMessageContent.TextContent(p.text.get))
    else if (p.data.isDefined) Some(ChatMessageContent.TextContent(Json.stringify(p.data.get)))
    else if (p.url.isDefined || p.raw.isDefined) {
      val mt = p.mediaType.getOrElse("application/octet-stream")
      val url = p.url
      val data = p.raw.map(_.byteString.decodeBase64)
      val content: ChatMessageContent =
        if (mt.startsWith("image/")) ChatMessageContent.ImageContent(mt, url, data)
        else if (mt.startsWith("audio/")) ChatMessageContent.AudioContent(mt, url, data)
        else if (mt.startsWith("video/")) ChatMessageContent.VideoContent(mt, url, data)
        else if (mt == "application/pdf") ChatMessageContent.PdfFileContent(url, data, None, None, None)
        else ChatMessageContent.TextFileContent(url, data, None, None, None)
      Some(content)
    } else None
  }

  def buildAgentInput(message: A2AMessage): AgentInput = {
    val parts = partsToContent(message.parts)
    val finalParts = if (parts.isEmpty) Seq(ChatMessageContent.TextContent(message.textContent)) else parts
    AgentInput(Seq(InputChatMessage("user", finalParts, None, None, Json.obj())))
  }

  // execute the configured backend (inline agent or workflow ref) for an A2A message, return the textual result
  def executeBackend(srv: A2AServer, message: A2AMessage, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[JsValue, String]] = {
    val text = message.textContent
    srv.backend.kind.toLowerCase match {
      case "agent" =>
        srv.backend.agent match {
          case None => Json.obj("error" -> "no inline agent configured").leftf
          case Some(agentJson) =>
            Try(AgentConfig.from(agentJson)) match {
              case Failure(e) => Json.obj("error" -> s"invalid agent config: ${e.getMessage}").leftf
              case Success(agent) => agent.run(buildAgentInput(message), AgentRunConfig(), attrs, None)(using env).map(_.map(_.wholeTextContent))
            }
        }
      case "workflow" =>
        srv.backend.workflowRef match {
          case None => Json.obj("error" -> "no workflow_ref configured").leftf
          case Some(ref) =>
            env.adminExtensions.extension[WorkflowAdminExtension] match {
              case None => Json.obj("error" -> "workflow extension not found").leftf
              case Some(extension) =>
                extension.workflow(ref) match {
                  case None => Json.obj("error" -> "workflow not found").leftf
                  case Some(workflow) =>
                    val input = Json.obj("input" -> text, "message" -> text)
                    extension.engine.run(ref, Node.from(workflow.config), input, attrs, workflow.functions).map { res =>
                      res.error match {
                        case Some(err) => Left(err.json)
                        case None =>
                          val returned = res.returned.getOrElse(JsString(""))
                          val str = returned match {
                            case JsString(s) => s
                            case other => Json.stringify(other)
                          }
                          Right(str)
                      }
                    }
                }
            }
        }
      case other => Json.obj("error" -> s"unknown backend kind: $other").leftf
    }
  }

  // streaming variant for the inline-agent backend; returns Left for backends/agents that can't stream token-by-token
  // (workflow, handoffs, built-in tools) so the caller falls back to a blocking single-artifact emission.
  def streamBackend(srv: A2AServer, message: A2AMessage, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    srv.backend.kind.toLowerCase match {
      case "agent" =>
        srv.backend.agent match {
          case None => Json.obj("error" -> "no inline agent configured").leftf
          case Some(agentJson) =>
            Try(AgentConfig.from(agentJson)) match {
              case Failure(e) => Json.obj("error" -> s"invalid agent config: ${e.getMessage}").leftf
              case Success(agent) => agent.stream(buildAgentInput(message), AgentRunConfig(), attrs, None)(using env)
            }
        }
      case _ => Json.obj("error" -> "backend not streamable").leftf
    }
  }
}

class A2AAgentCardPlugin extends NgBackendCall {

  override def name: String = "Cloud APIM - A2A Agent Card"
  override def description: Option[String] = "Serves the A2A Agent Card (v1.0) at /.well-known/agent-card.json for an A2A Server.".some
  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))
  override def steps: Seq[NgStep] = Seq(NgStep.CallBackend)
  override def useDelegates: Boolean = false
  override def defaultConfigObject: Option[NgPluginConfig] = Some(A2AServerPluginConfig.default)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = A2AServerPluginConfig.configFlow
  override def configSchema: Option[JsObject] = A2AServerPluginConfig.configSchema

  override def callBackend(ctx: NgbBackendCallContext, delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val config = ctx.cachedConfig(internalName)(A2AServerPluginConfig.format).getOrElse(A2AServerPluginConfig.default)
    A2ASupportServer.server(config.ref) match {
      case None => NgProxyEngineError.NgResultProxyEngineError(Results.NotFound(Json.obj("error" -> "a2a server not found"))).leftf
      case Some(srv) if !srv.enabled => NgProxyEngineError.NgResultProxyEngineError(Results.NotFound(Json.obj("error" -> "a2a server disabled"))).leftf
      case Some(srv) =>
        val card = srv.toAgentCard(A2ASupportServer.interfaceUrl(ctx))
        BackendCallResponse(NgPluginHttpResponse.fromResult(Results.Ok(card.json).withHeaders("Cache-Control" -> "max-age=300")), None).rightf
    }
  }
}

class A2AServerPlugin extends NgBackendCall {

  override def name: String = "Cloud APIM - A2A Server"
  override def description: Option[String] = "Exposes a local agent (or workflow) as an A2A v1.0 server over the JSON-RPC binding (SendMessage).".some
  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))
  override def steps: Seq[NgStep] = Seq(NgStep.CallBackend)
  override def useDelegates: Boolean = false
  override def defaultConfigObject: Option[NgPluginConfig] = Some(A2AServerPluginConfig.default)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = A2AServerPluginConfig.configFlow
  override def configSchema: Option[JsObject] = A2AServerPluginConfig.configSchema

  private def rpcOk(id: JsValue, result: JsValue): Future[Either[NgProxyEngineError, BackendCallResponse]] =
    BackendCallResponse(NgPluginHttpResponse.fromResult(Results.Ok(A2AJsonRpc.ok(id, result))), None).rightf

  private def rpcErr(id: JsValue, code: Int, message: String, data: Option[JsValue] = None): Future[Either[NgProxyEngineError, BackendCallResponse]] =
    BackendCallResponse(NgPluginHttpResponse.fromResult(Results.Ok(A2AJsonRpc.err(id, code, message, data))), None).rightf

  override def callBackend(ctx: NgbBackendCallContext, delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val config = ctx.cachedConfig(internalName)(A2AServerPluginConfig.format).getOrElse(A2AServerPluginConfig.default)
    val method = ctx.request.method.toUpperCase()
    val path = ctx.request.path
    A2ASupportServer.server(config.ref) match {
      case None => NgProxyEngineError.NgResultProxyEngineError(Results.NotFound(Json.obj("error" -> "a2a server not found"))).leftf
      case Some(srv) if !srv.enabled => NgProxyEngineError.NgResultProxyEngineError(Results.NotFound(Json.obj("error" -> "a2a server disabled"))).leftf
      case Some(srv) =>
        if (method == "GET" && (path.endsWith("agent-card.json") || path.endsWith("agent.json"))) {
          val card = srv.toAgentCard(A2ASupportServer.interfaceUrl(ctx))
          BackendCallResponse(NgPluginHttpResponse.fromResult(Results.Ok(card.json).withHeaders("Cache-Control" -> "max-age=300")), None).rightf
        } else if (method != "POST") {
          NgProxyEngineError.NgResultProxyEngineError(Results.MethodNotAllowed(Json.obj("error" -> s"method not allowed: $method"))).leftf
        } else if (!ctx.request.hasBody) {
          NgProxyEngineError.NgResultProxyEngineError(Results.BadRequest(Json.obj("error" -> "empty body"))).leftf
        } else {
          ctx.request.body.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
            Try(bodyRaw.utf8String.parseJson) match {
              case Failure(_) => rpcErr(JsNull, A2AErrors.ParseError, "invalid json payload")
              case Success(json) =>
                val rpcMethod = json.select("method").asOpt[String].getOrElse("--")
                val id: JsValue = (json \ "id").toOption.getOrElse(JsNull)
                val store = new A2ATaskStore(env, A2ASupportServer.tasksOf(srv, ctx.attrs))
                rpcMethod match {
                  case "SendMessage" | "SendStreamingMessage" if pushRefusal(srv, json).isDefined => rpcErr(id, A2AErrors.InvalidParams, pushRefusal(srv, json).get)
                  case "SendMessage"                        => handleSendMessage(id, json, srv, store, ctx)
                  case "SendStreamingMessage"               => handleSendStreamingMessage(id, json, srv, store, ctx)
                  case "GetTask"                            => handleGetTask(id, json, store)
                  case "CancelTask"                         => handleCancelTask(id, json, store)
                  case "ListTasks"                          => handleListTasks(id, json, store)
                  case "SubscribeToTask"                    => handleSubscribeToTask(id, json, store)
                  case "CreateTaskPushNotificationConfig"   => handleCreatePushConfig(id, json, srv, store)
                  case "GetTaskPushNotificationConfig"      => handleGetPushConfig(id, json, srv, store)
                  case "ListTaskPushNotificationConfigs"    => handleListPushConfigs(id, json, srv, store)
                  case "DeleteTaskPushNotificationConfig"   => handleDeletePushConfig(id, json, srv, store)
                  case other                                => rpcErr(id, A2AErrors.MethodNotFound, s"method not found: $other")
                }
            }
          }
        }
    }
  }

  private def handleSendMessage(id: JsValue, json: JsValue, srv: A2AServer, store: A2ATaskStore, ctx: NgbBackendCallContext)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val params = json.select("params").asOpt[JsObject].getOrElse(Json.obj())
    val msgJson = params.select("message").asOpt[JsValue].getOrElse(Json.obj())
    A2AMessage.format.reads(msgJson).asOpt match {
      case None => rpcErr(id, A2AErrors.InvalidParams, "missing or invalid 'message' param")
      case Some(message) =>
        val text = message.textContent
        if (text.trim.isEmpty) {
          rpcErr(id, A2AErrors.InvalidParams, "empty message content")
        } else {
          val contextId = message.contextId.getOrElse(A2A.newId("ctx"))
          val taskId = A2A.newId("task")
          val tenant = params.select("tenant").asOpt[String]
          val taskMeta = tenant.map(t => Json.obj("tenant" -> t))
          A2ASupportServer.executeBackend(srv, message, ctx.attrs).flatMap {
            case Right(responseText) =>
              val agentMsg = A2AMessage.agentText(responseText, Some(contextId), Some(taskId))
              val task = A2ATask(
                id = taskId,
                contextId = contextId,
                status = TaskStatus(TaskState.Completed, Some(agentMsg), Some(A2A.nowTimestamp())),
                history = Seq(message, agentMsg),
                metadata = taskMeta,
              )
              store.put(task).flatMap { _ =>
                maybeFirePush(srv, store, task, params)
                rpcOk(id, Json.obj("task" -> task.json))
              }
            case Left(err) =>
              val failMsg = A2AMessage.agentText(Json.stringify(err), Some(contextId), Some(taskId))
              val task = A2ATask(
                id = taskId,
                contextId = contextId,
                status = TaskStatus(TaskState.Failed, Some(failMsg), Some(A2A.nowTimestamp())),
                history = Seq(message),
              )
              store.put(task).flatMap(_ => rpcOk(id, Json.obj("task" -> task.json)))
          }.recoverWith { case t: Throwable =>
            rpcErr(id, A2AErrors.InternalError, s"internal error: ${t.getMessage}", Some(A2AErrors.errorInfo("INTERNAL_ERROR")))
          }
        }
    }
  }

  // the same for a task that belongs to somebody else and for one that never was
  private def taskNotFound(id: JsValue, taskId: String): Future[Either[NgProxyEngineError, BackendCallResponse]] =
    rpcErr(id, A2AErrors.TaskNotFound, "task not found", Some(A2AErrors.errorInfo("TASK_NOT_FOUND", Json.obj("taskId" -> taskId))))

  private def handleGetTask(id: JsValue, json: JsValue, store: A2ATaskStore)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val taskId = json.at("params.id").asOpt[String].getOrElse("")
    if (taskId.isEmpty) {
      rpcErr(id, A2AErrors.InvalidParams, "missing 'id' param")
    } else {
      store.get(taskId).flatMap {
        case None => taskNotFound(id, taskId)
        case Some(task) => rpcOk(id, Json.obj("task" -> task.json))
      }
    }
  }

  private def handleCancelTask(id: JsValue, json: JsValue, store: A2ATaskStore)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val taskId = json.at("params.id").asOpt[String].getOrElse("")
    if (taskId.isEmpty) {
      rpcErr(id, A2AErrors.InvalidParams, "missing 'id' param")
    } else {
      store.get(taskId).flatMap {
        case None => taskNotFound(id, taskId)
        case Some(task) if task.status.state.isTerminal =>
          rpcErr(id, A2AErrors.TaskNotCancelable, "task is in a terminal state", Some(A2AErrors.errorInfo("TASK_NOT_CANCELABLE", Json.obj("taskId" -> taskId, "state" -> task.status.state.wire))))
        case Some(task) =>
          val canceled = task.copy(status = TaskStatus(TaskState.Canceled, task.status.message, Some(A2A.nowTimestamp())))
          store.put(canceled).flatMap(_ => rpcOk(id, Json.obj("task" -> canceled.json)))
      }
    }
  }

  // one SSE `data:` line wrapping a JSON-RPC response whose result is a StreamResponse (encapsulated by member)
  private def sse(id: JsValue, sr: StreamResponse): ByteString = s"data: ${A2AJsonRpc.ok(id, sr.resultJson).stringify}\n\n".byteString

  private def handleSendStreamingMessage(id: JsValue, json: JsValue, srv: A2AServer, store: A2ATaskStore, ctx: NgbBackendCallContext)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val params = json.select("params").asOpt[JsObject].getOrElse(Json.obj())
    val msgJson = params.select("message").asOpt[JsValue].getOrElse(Json.obj())
    A2AMessage.format.reads(msgJson).asOpt match {
      case None => rpcErr(id, A2AErrors.InvalidParams, "missing or invalid 'message' param")
      case Some(message) if message.textContent.trim.isEmpty && message.parts.isEmpty =>
        rpcErr(id, A2AErrors.InvalidParams, "empty message content")
      case Some(message) =>
        val contextId = message.contextId.getOrElse(A2A.newId("ctx"))
        val taskId = A2A.newId("task")
        val artifactId = A2A.newId("art")
        def chunked(source: Source[ByteString, ?]): BackendCallResponse =
          BackendCallResponse(NgPluginHttpResponse.fromResult(Results.Ok.chunked(source).as("text/event-stream")), None)
        val workingEvt = sse(id, StreamResponse.OfStatusUpdate(TaskStatusUpdateEvent(taskId, contextId, TaskStatus(TaskState.Working))))
        val completedEvt = sse(id, StreamResponse.OfStatusUpdate(TaskStatusUpdateEvent(taskId, contextId, TaskStatus(TaskState.Completed))))
        A2ASupportServer.streamBackend(srv, message, ctx.attrs).flatMap {
          case Right(chunkSource) =>
            // mark the task working, then stream deltas; persist the completed task when the stream finishes
            store.put(A2ATask(taskId, contextId, TaskStatus(TaskState.Working, None, Some(A2A.nowTimestamp())), history = Seq(message))).map { _ =>
              val acc = new StringBuilder()
              val deltas: Source[ByteString, ?] = chunkSource
                .map(chunk => chunk.choices.headOption.flatMap(_.delta.content).getOrElse(""))
                .filter(_.nonEmpty)
                .map { txt =>
                  acc.append(txt)
                  sse(id, StreamResponse.OfArtifactUpdate(TaskArtifactUpdateEvent(taskId, contextId, Artifact(artifactId, Seq(A2APart.ofText(txt))), append = true, lastChunk = false)))
                }
              val full = (Source.single(workingEvt) ++ deltas ++ Source.single(completedEvt)).watchTermination() { (m, done) =>
                done.onComplete { _ =>
                  val agentMsg = A2AMessage.agentText(acc.toString, Some(contextId), Some(taskId))
                  val ctask = A2ATask(taskId, contextId, TaskStatus(TaskState.Completed, Some(agentMsg), Some(A2A.nowTimestamp())), history = Seq(message, agentMsg))
                  store.put(ctask)
                  maybeFirePush(srv, store, ctask, json.select("params").asOpt[JsValue].getOrElse(Json.obj()))
                }
                m
              }
              Right(chunked(full))
            }
          case Left(_) =>
            // fallback: run the backend in blocking mode and emit a single artifact + completed status
            A2ASupportServer.executeBackend(srv, message, ctx.attrs).flatMap {
              case Right(responseText) =>
                val agentMsg = A2AMessage.agentText(responseText, Some(contextId), Some(taskId))
                val task = A2ATask(taskId, contextId, TaskStatus(TaskState.Completed, Some(agentMsg), Some(A2A.nowTimestamp())), history = Seq(message, agentMsg))
                store.put(task).map { _ =>
                  val src = Source(List(
                    workingEvt,
                    sse(id, StreamResponse.OfArtifactUpdate(TaskArtifactUpdateEvent(taskId, contextId, Artifact(artifactId, Seq(A2APart.ofText(responseText))), append = false, lastChunk = true))),
                    completedEvt,
                  ))
                  Right(chunked(src))
                }
              case Left(err) =>
                val failMsg = A2AMessage.agentText(Json.stringify(err), Some(contextId), Some(taskId))
                val task = A2ATask(taskId, contextId, TaskStatus(TaskState.Failed, Some(failMsg), Some(A2A.nowTimestamp())), history = Seq(message))
                store.put(task).map { _ =>
                  val src = Source.single(sse(id, StreamResponse.OfStatusUpdate(TaskStatusUpdateEvent(taskId, contextId, TaskStatus(TaskState.Failed, Some(failMsg))))))
                  Right(chunked(src))
                }
            }
        }
    }
  }

  // why the result of a message can not be sent where its client asks for it, told before the agent runs
  private def pushRefusal(srv: A2AServer, json: JsValue): Option[String] =
    if (pushDisabled(srv)) None
    else json.at("params.configuration.taskPushNotificationConfig").asOpt[JsValue].filter(_ != JsNull)
      .flatMap(cfg => A2APush.refusalOf(A2APushConfig.from(cfg).url, srv.pushAllowedHosts))

  // fire push notifications for a terminal task: stores the inline config (if any) and POSTs the StreamResponse({task})
  private def maybeFirePush(srv: A2AServer, store: A2ATaskStore, task: A2ATask, params: JsValue)(using env: Env, ec: ExecutionContext): Unit = {
    if (srv.agentCard.capabilities.pushNotifications) {
      params.at("configuration.taskPushNotificationConfig").asOpt[JsValue].foreach { cfgJson =>
        val cfg = A2APushConfig.from(cfgJson).copy(taskId = task.id)
        store.putPushConfig(cfg)
        A2APush.push(cfg, StreamResponse.OfTask(task).resultJson, srv.pushAllowedHosts)
      }
    }
  }

  private def handleListTasks(id: JsValue, json: JsValue, store: A2ATaskStore)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val params = json.select("params").asOpt[JsObject].getOrElse(Json.obj())
    val contextId = params.select("contextId").asOpt[String]
    val status = params.select("status").asOpt[String].map(TaskState.apply).filter(_ != TaskState.Unspecified)
    val after = params.select("statusTimestampAfter").asOpt[String]
    val pageSize = params.select("pageSize").asOpt[Int].getOrElse(50)
    val pageToken = params.select("pageToken").asOpt[String].filter(_.nonEmpty)
    val includeArtifacts = params.select("includeArtifacts").asOpt[Boolean].getOrElse(false)
    if (!store.owner.canList) rpcErr(id, A2AErrors.UnsupportedOperation, "tasks are only listed for authenticated callers", Some(A2AErrors.errorInfo("UNSUPPORTED_OPERATION")))
    else store.listTasks(contextId, status, after, pageSize, pageToken, includeArtifacts).flatMap { page =>
      rpcOk(id, Json.obj(
        "tasks" -> JsArray(page.tasks.map(_.json)),
        "nextPageToken" -> page.nextPageToken,
        "pageSize" -> page.pageSize,
        "totalSize" -> page.totalSize,
      ))
    }
  }

  // replay the stored state of a task as SSE events (sync model: no live stream to resume)
  private def handleSubscribeToTask(id: JsValue, json: JsValue, store: A2ATaskStore)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val taskId = json.at("params.id").asOpt[String].getOrElse("")
    if (taskId.isEmpty) {
      rpcErr(id, A2AErrors.InvalidParams, "missing 'id' param")
    } else {
      store.get(taskId).flatMap {
        case None => taskNotFound(id, taskId)
        case Some(task) =>
          val artifactEvents = task.artifacts.map(a => sse(id, StreamResponse.OfArtifactUpdate(TaskArtifactUpdateEvent(task.id, task.contextId, a, append = false, lastChunk = true))))
          val statusEvent = sse(id, StreamResponse.OfStatusUpdate(TaskStatusUpdateEvent(task.id, task.contextId, task.status)))
          val src = Source(statusEvent +: artifactEvents.toList)
          BackendCallResponse(NgPluginHttpResponse.fromResult(Results.Ok.chunked(src).as("text/event-stream")), None).rightf
      }
    }
  }

  private def pushDisabled(srv: A2AServer): Boolean = !srv.agentCard.capabilities.pushNotifications

  private def handleCreatePushConfig(id: JsValue, json: JsValue, srv: A2AServer, store: A2ATaskStore)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    if (pushDisabled(srv)) rpcErr(id, A2AErrors.PushNotificationNotSupported, "push notifications not supported", Some(A2AErrors.errorInfo("PUSH_NOTIFICATION_NOT_SUPPORTED")))
    else {
      val params = json.select("params").asOpt[JsValue].getOrElse(Json.obj())
      val cfg = A2APushConfig.from(params)
      val refusal = A2APush.refusalOf(cfg.url, srv.pushAllowedHosts)
      if (cfg.taskId.isEmpty || cfg.url.isEmpty) rpcErr(id, A2AErrors.InvalidParams, "missing 'taskId' or 'url'")
      else if (refusal.isDefined) rpcErr(id, A2AErrors.InvalidParams, refusal.get)
      else store.get(cfg.taskId).flatMap {
        case None => taskNotFound(id, cfg.taskId)
        case Some(_) => store.putPushConfig(cfg).flatMap(saved => rpcOk(id, saved.publicJson))
      }
    }
  }

  private def handleGetPushConfig(id: JsValue, json: JsValue, srv: A2AServer, store: A2ATaskStore)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    if (pushDisabled(srv)) rpcErr(id, A2AErrors.PushNotificationNotSupported, "push notifications not supported", Some(A2AErrors.errorInfo("PUSH_NOTIFICATION_NOT_SUPPORTED")))
    else {
      val taskId = json.at("params.taskId").asOpt[String].orElse(json.at("params.task_id").asOpt[String]).getOrElse("")
      val cfgId = json.at("params.id").asOpt[String].getOrElse("")
      store.getPushConfig(taskId, cfgId).flatMap {
        case None      => rpcErr(id, A2AErrors.TaskNotFound, "push config not found", Some(A2AErrors.errorInfo("TASK_NOT_FOUND", Json.obj("taskId" -> taskId, "configId" -> cfgId))))
        case Some(cfg) => rpcOk(id, cfg.publicJson)
      }
    }
  }

  private def handleListPushConfigs(id: JsValue, json: JsValue, srv: A2AServer, store: A2ATaskStore)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    if (pushDisabled(srv)) rpcErr(id, A2AErrors.PushNotificationNotSupported, "push notifications not supported", Some(A2AErrors.errorInfo("PUSH_NOTIFICATION_NOT_SUPPORTED")))
    else {
      val taskId = json.at("params.taskId").asOpt[String].orElse(json.at("params.task_id").asOpt[String]).getOrElse("")
      store.listPushConfigs(taskId).flatMap(cfgs => rpcOk(id, Json.obj("configs" -> JsArray(cfgs.map(_.publicJson)))))
    }
  }

  private def handleDeletePushConfig(id: JsValue, json: JsValue, srv: A2AServer, store: A2ATaskStore)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    if (pushDisabled(srv)) rpcErr(id, A2AErrors.PushNotificationNotSupported, "push notifications not supported", Some(A2AErrors.errorInfo("PUSH_NOTIFICATION_NOT_SUPPORTED")))
    else {
      val taskId = json.at("params.taskId").asOpt[String].orElse(json.at("params.task_id").asOpt[String]).getOrElse("")
      val cfgId = json.at("params.id").asOpt[String].getOrElse("")
      store.deletePushConfig(taskId, cfgId).flatMap(_ => rpcOk(id, Json.obj()))
    }
  }
}

case class A2AServerPresetConfig(serverRef: Option[String] = None, jsonRpcPath: String = "/") extends NgPluginConfig {
  def json: JsValue = A2AServerPresetConfig.format.writes(this)
}
object A2AServerPresetConfig {
  val default = A2AServerPresetConfig()
  val configFlow: Seq[String] = Seq("server_ref", "json_rpc_path")
  val configSchema: Option[JsObject] = Some(Json.obj(
    "server_ref" -> Json.obj(
      "type" -> "select",
      "label" -> "A2A Server",
      "props" -> Json.obj(
        "optionsFrom" -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/a2a-servers",
        "optionsTransformer" -> Json.obj("label" -> "name", "value" -> "id"),
      ),
    ),
    "json_rpc_path" -> Json.obj("type" -> "string", "label" -> "JSON-RPC endpoint path"),
  ))
  val format = new Format[A2AServerPresetConfig] {
    override def writes(o: A2AServerPresetConfig): JsValue = Json.obj(
      "server_ref" -> o.serverRef.map(JsString.apply).getOrElse(JsNull).asInstanceOf[JsValue],
      "json_rpc_path" -> o.jsonRpcPath,
    )
    override def reads(json: JsValue): JsResult[A2AServerPresetConfig] = Try {
      A2AServerPresetConfig(
        serverRef = json.select("server_ref").asOpt[String].filter(_.trim.nonEmpty),
        jsonRpcPath = json.select("json_rpc_path").asOpt[String].filter(_.trim.nonEmpty).getOrElse("/"),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
  }
}

class A2AServerPreset extends NgPresetPlugin {

  override def name: String = "Cloud APIM - A2A Server (preset)"
  override def description: Option[String] = "Preset: exposes an A2A Server over JSON-RPC and serves its Agent Card on /.well-known/agent-card.json - from a single A2A Server reference.".some
  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"), NgPluginCategory.Custom("Presets"))
  override def steps: Seq[NgStep] = Seq(NgStep.CallBackend)
  override def defaultConfigObject: Option[NgPluginConfig] = Some(A2AServerPresetConfig.default)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = A2AServerPresetConfig.configFlow
  override def configSchema: Option[JsObject] = A2AServerPresetConfig.configSchema

  override def expand(ctx: NgPresetPluginContext): Seq[NgPluginInstance] = {
    val config = A2AServerPresetConfig.format.reads(ctx.config).getOrElse(A2AServerPresetConfig.default)
    val refConfig = A2AServerPluginConfig(config.serverRef.getOrElse("")).json.asObject
    Seq(
      // Agent Card on the well-known path
      NgPluginInstance(
        plugin = NgPluginHelper.pluginId[A2AAgentCardPlugin],
        include = Seq(A2A.wellKnownPath),
        config = NgPluginInstanceConfig(refConfig)
      ),
      // JSON-RPC binding on the configured path
      NgPluginInstance(
        plugin = NgPluginHelper.pluginId[A2AServerPlugin],
        include = Seq(config.jsonRpcPath),
        config = NgPluginInstanceConfig(refConfig)
      ),
    )
  }
}
