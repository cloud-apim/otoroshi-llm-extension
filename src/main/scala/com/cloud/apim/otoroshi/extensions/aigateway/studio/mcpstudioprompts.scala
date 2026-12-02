package com.cloud.apim.otoroshi.extensions.aigateway.studio

import otoroshi.next.extensions.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{McpStaticPrompt, McpStaticPromptArgument}
import play.api.libs.json.*
import play.api.mvc.Results

import scala.concurrent.Future
import scala.util.Try

/**
 * The prompts of an MCP Studio workspace, the entities of the extension: a text (a `Prompt`) or messages (a
 * `PromptTemplate`). A server serves the ones it picks under a name of its own (`prompts` of its virtual server, each
 * one with a `prompt_ref` or a `template_ref`), read at each `prompts/get`: a prompt changed here is changed on every
 * server serving it.
 *
 * Their placeholders are their arguments: `{{name}}`, `@{name}` or `@{arguments.name}`.
 */
trait McpStudioPrompts extends McpStudioApps {

  import AiStudioApiError.*
  import StudioForm.*

  private val Roles = Seq("system", "user", "assistant")
  private val ArgumentOf = "\\{\\{\\s*([A-Za-z0-9_.-]+)\\s*\\}\\}".r

  /** the names its placeholders give, in the order they come */
  protected def placeholdersOf(texts: Seq[String]): Seq[String] =
    texts.flatMap(t => ArgumentOf.findAllMatchIn(t).map(_.group(1)) ++ McpStaticPrompt.Placeholder.findAllMatchIn(t).map(_.group(1))).distinct

  private def messagesOf(template: JsObject): Seq[JsObject] =
    Try(Json.parse(template.select("template").asOptString.getOrElse("[]"))).toOption.flatMap(_.asOpt[Seq[JsObject]]).getOrElse(Seq.empty).map { m =>
      Json.obj(
        "role" -> m.select("role").asOptString.getOrElse("user"),
        "content" -> (m.select("content").asOpt[JsValue] match {
          case Some(JsString(c))    => c
          case Some(JsArray(parts)) => parts.flatMap(_.select("text").asOptString).mkString("\n")
          case _                    => ""
        }),
      )
    }

  private def textsOf(kind: String, entity: JsObject): Seq[String] =
    if (kind == "prompt") entity.select("prompt").asOptString.toSeq
    else messagesOf(entity).flatMap(_.select("content").asOptString)

  protected def promptJson(kind: String, entity: JsObject, servers: Seq[JsObject]): JsObject = {
    val id = entity.select("id").asOptString.getOrElse("")
    val refKey = if (kind == "prompt") "prompt_ref" else "template_ref"
    Json.obj(
      "id" -> id,
      "kind" -> kind,
      "name" -> entity.select("name").asOptString.getOrElse(id),
      "description" -> entity.select("description").asOptString.getOrElse(""),
      "text" -> (if (kind == "prompt") entity.select("prompt").asOptString.getOrElse("") else ""),
      "messages" -> (if (kind == "template") JsArray(messagesOf(entity)) else Json.arr()),
      "arguments" -> placeholdersOf(textsOf(kind, entity)),
      // the servers serving it, under which names
      "used_by" -> JsArray(servers.flatMap { s =>
        s.select("config").select("prompts").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
          .filter(_.select(refKey).asOptString.contains(id))
          .map(p => Json.obj("server" -> McpVirtualServers.idOf(s), "name" -> p.select("name").asOptString.getOrElse("")))
      }),
      "version" -> copyVersionOf(entity),
    )
  }

  /** a prompt of the workspace, whatever its kind */
  protected def workspacePrompt(ws: Workspace, pid: String)(using call: AiStudioApiRequest): Future[(String, JsObject)] =
    for {
      prompt   <- Prompts.get(pid)
      template <- if (prompt.isDefined) Future.successful(None) else PromptTemplates.get(pid)
    } yield (prompt.map("prompt" -> _).orElse(template.map("template" -> _))) match {
      case Some((kind, e)) if metaOf(e, MetaWorkspace).contains(ws.id) => (kind, e)
      case _ => throw notFound("prompt not found")
    }

  private def messagesFrom(form: JsObject): Seq[JsObject] =
    form.select("messages").asOpt[Seq[JsValue]].getOrElse(throw badRequest("a template needs its 'messages'")).map {
      case m: JsObject =>
        val role = m.select("role").asOptString.map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("user")
        if (!Roles.contains(role)) throw badRequest(s"'$role' is not a role: ${Roles.mkString(", ")}")
        Json.obj("role" -> role, "content" -> m.select("content").asOptString.getOrElse(""))
      case _ => throw badRequest("'messages' must be a list of {role, content}")
    }

  protected def savePrompt(ws: Workspace, form: JsObject, existing: Option[(String, JsObject)])(using call: AiStudioApiRequest): Future[JsObject] = {
    writable(ws)
    val prev = existing.map(_._2).getOrElse(Json.obj())
    val kind = existing.map(_._1).orElse(string(form, "kind")).getOrElse("prompt")
    if (kind != "prompt" && kind != "template") throw badRequest("'kind' must be 'prompt' (a text) or 'template' (messages)")
    if (existing.exists(_._1 != kind) || string(form, "kind").exists(_ != kind)) throw badRequest("the kind of a prompt does not change")
    val name = string(form, "name").orElse(prev.select("name").asOptString).map(_.trim).filter(_.nonEmpty).getOrElse(throw badRequest("'name' is required"))
    val description = if (has(form, "description")) string(form, "description").getOrElse("") else prev.select("description").asOptString.getOrElse("")
    val entities = if (kind == "prompt") Prompts else PromptTemplates
    val content: JsObject =
      if (kind == "prompt") {
        val text = string(form, "text").orElse(prev.select("prompt").asOptString).getOrElse("")
        if (text.trim.isEmpty) throw badRequest("a prompt needs its 'text'")
        Json.obj("prompt" -> text)
      } else {
        val messages = if (has(form, "messages")) messagesFrom(form) else messagesOf(prev)
        if (messages.isEmpty || messages.forall(_.select("content").asOptString.forall(_.trim.isEmpty))) throw badRequest("a template needs at least one message")
        Json.obj("template" -> Json.stringify(JsArray(messages)))
      }
    val entity = existing.map(_._2).getOrElse(entities.template()) ++ Json.obj(
      "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
      "id" -> existing.map(e => entities.idOf(e._2)).getOrElse(entityIdOf(if (kind == "prompt") "prompt" else "prompt-template")),
      "name" -> name,
      "description" -> description,
      "tags" -> prev.select("tags").asOpt[JsArray].getOrElse(Json.arr()).as[JsValue],
      "metadata" -> (objOf(prev.select("metadata")) ++ workspaceMetadata(ws.id, kind)),
    ) ++ content
    for {
      saved   <- if (existing.isDefined) entities.update(entity) else entities.create(entity)
      servers <- serversOf(ws.id)
    } yield promptJson(kind, saved, servers)
  }

  // a prompt deleted is not served any more: the servers serving it lose it
  protected def deletePrompt(ws: Workspace, pid: String)(using call: AiStudioApiRequest): Future[Unit] =
    for {
      _          <- Future.successful(writable(ws))
      (kind, _)  <- workspacePrompt(ws, pid)
      refKey      = if (kind == "prompt") "prompt_ref" else "template_ref"
      servers    <- serversOf(ws.id)
      _          <- sequentially(servers.filter(s => s.select("config").select("prompts").asOpt[Seq[JsObject]].getOrElse(Seq.empty).exists(_.select(refKey).asOptString.contains(pid)))) { s =>
        val c = objOf(s.select("config"))
        val kept = c.select("prompts").asOpt[Seq[JsObject]].getOrElse(Seq.empty).filterNot(_.select(refKey).asOptString.contains(pid))
        McpVirtualServers.update(s ++ Json.obj("config" -> (c ++ Json.obj("prompts" -> JsArray(kept)))))
      }
      _          <- (if (kind == "prompt") Prompts else PromptTemplates).delete(pid)
    } yield ()

  /**
   * A prompt as a client gets it with some arguments: saved (`id`) or still a draft (`prompt`, its form), served the
   * way a server serves it.
   */
  protected def renderPrompt(ws: Workspace, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    val arguments = obj(form, "arguments").getOrElse(Json.obj()).value.view.mapValues {
      case JsString(s) => s
      case other       => other.stringify
    }.toMap
    val drafted: Future[(String, JsObject)] = obj(form, "prompt") match {
      case Some(draft) =>
        val kind = string(draft, "kind").getOrElse("prompt")
        Future.successful(kind -> (if (kind == "template") Json.obj("template" -> Json.stringify(JsArray(messagesFrom(draft))))
          else Json.obj("prompt" -> string(draft, "text").getOrElse(""))))
      case None => workspacePrompt(ws, string(form, "id").getOrElse(throw badRequest("'id' or 'prompt' is required")))
    }
    drafted.map { case (kind, entity) =>
      val names = placeholdersOf(textsOf(kind, entity))
      val prompt = McpStaticPrompt(name = "preview", arguments = names.map(n => McpStaticPromptArgument(n)))
      val messages: Seq[(String, String)] =
        if (kind == "prompt") Seq(string(form, "role").filter(_ == "assistant").getOrElse("user") -> entity.select("prompt").asOptString.getOrElse(""))
        else messagesOf(entity).map(m => (if (m.select("role").asOptString.contains("assistant")) "assistant" else "user") -> m.select("content").asOptString.getOrElse(""))
      Json.obj(
        "arguments" -> names,
        "messages" -> JsArray(messages.map { case (role, text) => Json.obj("role" -> role, "content" -> Json.obj("type" -> "text", "text" -> prompt.fillArguments(text, arguments))) }),
      )
    }
  }

  protected def promptRoutes: Seq[AdminExtensionAdminApiRoute] = Seq(
    route("GET", "/workspaces/:id/prompts") {
      withWorkspace(ws => for {
        prompts   <- Prompts.list(ws.id)
        templates <- PromptTemplates.list(ws.id)
        servers   <- serversOf(ws.id)
      } yield ok(JsArray((prompts.map(p => promptJson("prompt", p, servers)) ++ templates.map(t => promptJson("template", t, servers)))
        .sortBy(_.select("name").asString.toLowerCase))))
    },
    route("POST", "/workspaces/:id/prompts", wantsBody = true) {
      withWorkspace(ws => savePrompt(ws, call.form, None).map(p => Results.Created(p)))
    },
    route("POST", "/workspaces/:id/prompts/_render", wantsBody = true) {
      withWorkspace(ws => renderPrompt(ws, call.form).map(ok))
    },
    route("GET", "/workspaces/:id/prompts/:pid") {
      withWorkspace(ws => for {
        (kind, p) <- workspacePrompt(ws, call.param("pid"))
        servers   <- serversOf(ws.id)
      } yield ok(promptJson(kind, p, servers)))
    },
    route("PUT", "/workspaces/:id/prompts/:pid", wantsBody = true) {
      withWorkspace(ws => workspacePrompt(ws, call.param("pid")).flatMap(p => savePrompt(ws, call.form, Some(p))).map(ok))
    },
    route("DELETE", "/workspaces/:id/prompts/:pid") {
      withWorkspace(ws => deletePrompt(ws, call.param("pid")).map(_ => Results.NoContent))
    },
  )
}
