package com.cloud.apim.otoroshi.extensions.aigateway.studio

import com.cloud.apim.otoroshi.extensions.aigateway.entities.{McpApp, McpAppCsp}
import otoroshi.next.extensions.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.mvc.Results

import java.nio.charset.StandardCharsets
import scala.concurrent.Future

/**
 * The MCP Apps of an MCP Studio workspace: the interfaces its tools show their results in, in the conversation of the
 * hosts that support MCP Apps. An app is a few files (an html entry, its scripts and styles) served inlined as one
 * `ui://` resource by the servers that bind it to some of their tools. Which tools show in which app is part of the
 * config of each server (`app_bindings`): the app view reads it from there, and writes it there.
 */
trait McpStudioApps extends McpStudioOps {

  import AiStudioApiError.*
  import StudioForm.*

  // relative paths of letters, digits, `_`, `-`, `.` and `/`, never `..`
  private val FileName = "^[A-Za-z0-9_-][A-Za-z0-9_./-]{0,127}$".r
  private val MaxAppBytes = 2 * 1024 * 1024
  // an origin, possibly with a wildcard subdomain: what a csp source of the app can be
  private val CspSource = "^(https?|wss?)://(\\*\\.)?[A-Za-z0-9.-]+(:[0-9]{1,5})?$".r

  protected def workspaceApp(ws: Workspace, aid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    McpApps.get(aid).map {
      case Some(a) if metaOf(a, MetaWorkspace).contains(ws.id) => a
      case _ => throw notFound("app not found")
    }

  private def bindingsOf(server: JsObject): Seq[JsObject] = server.select("config").select("app_bindings").asOpt[Seq[JsObject]].getOrElse(Seq.empty)

  // the servers showing the app, and the tools they show in it
  protected def appBindingsOf(appId: String, servers: Seq[JsObject]): Seq[JsObject] = servers.flatMap { s =>
    bindingsOf(s).find(_.select("app_ref").asOptString.contains(appId)).map { b =>
      Json.obj(
        "server" -> McpVirtualServers.idOf(s),
        "server_name" -> s.select("name").asOptString.getOrElse(McpVirtualServers.idOf(s)),
        "tools" -> stringsOf(b.select("tools")),
      )
    }
  }

  private def sizeOf(files: JsObject): Int = files.values.map(_.asOptString.map(_.getBytes(StandardCharsets.UTF_8).length).getOrElse(0)).sum

  protected def appJson(app: JsObject, servers: Seq[JsObject], withFiles: Boolean): JsObject = {
    val id = McpApps.idOf(app)
    val files = objOf(app.select("files"))
    Json.obj(
      "id" -> id,
      "name" -> app.select("name").asOptString.getOrElse(id),
      "description" -> app.select("description").asOptString.getOrElse(""),
      "uri" -> app.select("uri").asOptString.getOrElse(""),
      "entry" -> app.select("entry").asOptString.getOrElse("index.html"),
      "file_names" -> files.keys.toSeq.sorted,
      "size" -> sizeOf(files),
      "csp" -> app.select("csp").asOpt[JsObject].getOrElse(McpAppCsp().json).as[JsValue],
      "prefers_border" -> app.select("prefers_border").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "domain" -> app.select("domain").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "sample" -> objOf(app.select("sample")),
      "openai_compat" -> app.select("openai_compat").asOptBoolean.getOrElse(false),
      "invoking" -> app.select("invoking").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "invoked" -> app.select("invoked").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "bindings" -> appBindingsOf(id, servers),
      "version" -> copyVersionOf(app),
    ) ++ (if (withFiles) Json.obj("files" -> files) else Json.obj())
  }

  private def filesFrom(form: JsObject, prev: JsObject): JsObject = {
    val files = if (has(form, "files")) obj(form, "files").getOrElse(throw badRequest("'files' must be an object of file names and contents")) else objOf(prev.select("files"))
    files.fields.foreach { case (name, content) =>
      if (!FileName.matches(name) || name.contains("..")) throw badRequest(s"'$name' is not a valid file name (letters, digits, '_', '-', '.' and '/')")
      if (content.asOpt[String].isEmpty) throw badRequest(s"the content of '$name' must be a string")
    }
    if (sizeOf(files) > MaxAppBytes) throw badRequest(s"an app is ${MaxAppBytes / 1024 / 1024} MB at most")
    files
  }

  private def cspFrom(form: JsObject, prev: JsObject): JsValue = {
    val raw = if (has(form, "csp")) obj(form, "csp").getOrElse(Json.obj()) else objOf(prev.select("csp"))
    val csp = McpAppCsp.format.reads(raw).getOrElse(McpAppCsp())
    (csp.connectDomains ++ csp.resourceDomains ++ csp.frameDomains ++ csp.baseUriDomains ++ csp.redirectDomains).find(d => !CspSource.matches(d))
      .foreach(d => throw badRequest(s"'$d' is not an origin (https://api.example.com, https://*.example.com)"))
    csp.json
  }

  private def statusText(form: JsObject, prev: JsObject, key: String): JsValue = {
    val value = if (has(form, key)) string(form, key) else prev.select(key).asOptString
    value.map(_.trim).filter(_.nonEmpty) match {
      case Some(v) if v.length > 64 => throw badRequest(s"'$key' is 64 characters at most")
      case Some(v)                  => JsString(v)
      case None                     => JsNull
    }
  }

  protected def saveApp(ws: Workspace, form: JsObject, existing: Option[JsObject])(using call: AiStudioApiRequest): Future[JsObject] = {
    writable(ws)
    val prev = existing.getOrElse(Json.obj())
    val name = string(form, "name").orElse(prev.select("name").asOptString).map(_.trim).getOrElse("")
    if (name.isEmpty) throw badRequest("'name' is required")
    val appId = existing.map(McpApps.idOf).getOrElse(entityIdOf("mcp-app"))
    val uri = string(form, "uri").map(_.trim).filter(_.nonEmpty).orElse(prev.select("uri").asOptString)
      .getOrElse(s"ui://${Option(slugify(ws.name)).filter(_.nonEmpty).getOrElse("studio")}/${Option(slugify(name)).filter(_.nonEmpty).getOrElse("app")}")
    if (!McpApp.validUri(uri)) throw badRequest("'uri' must be a ui:// uri without spaces (ui://weather/forecast)")
    val defaultFiles = Json.obj("index.html" -> s"<!doctype html>\n<html>\n  <head>\n    <meta charset=\"utf-8\" />\n    <title>$name</title>\n    <script src=\"${McpApp.BridgeFile}\"></script>\n  </head>\n  <body></body>\n</html>\n")
    val files = Some(filesFrom(form, prev)).filter(f => f.keys.nonEmpty || existing.isDefined).getOrElse(defaultFiles)
    val entry = string(form, "entry").map(_.trim).filter(_.nonEmpty).orElse(prev.select("entry").asOptString).getOrElse("index.html")
    if (!files.keys.contains(entry)) throw badRequest(s"the entry '$entry' is not one of the files of the app")
    val base = existing.getOrElse(McpApps.template())
    val entity = base ++ Json.obj(
      "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
      "id" -> appId,
      "name" -> name,
      "description" -> (if (has(form, "description")) string(form, "description").getOrElse("") else prev.select("description").asOptString.getOrElse("")),
      "tags" -> prev.select("tags").asOpt[JsArray].getOrElse(Json.arr()).as[JsValue],
      "metadata" -> (objOf(prev.select("metadata")) ++ workspaceMetadata(ws.id, "app")),
      "uri" -> uri,
      "files" -> files,
      "entry" -> entry,
      "csp" -> cspFrom(form, prev),
      "prefers_border" -> (if (has(form, "prefers_border")) boolean(form, "prefers_border").map(JsBoolean.apply).getOrElse(JsNull) else prev.select("prefers_border").asOpt[JsValue].getOrElse(JsNull)).as[JsValue],
      "domain" -> (if (has(form, "domain")) string(form, "domain").map(_.trim).filter(_.nonEmpty).map(JsString.apply).getOrElse(JsNull) else prev.select("domain").asOpt[JsValue].getOrElse(JsNull)).as[JsValue],
      "sample" -> (if (has(form, "sample")) obj(form, "sample").getOrElse(Json.obj()) else objOf(prev.select("sample"))),
      "openai_compat" -> boolean(form, "openai_compat").getOrElse(prev.select("openai_compat").asOptBoolean.getOrElse(false)),
      // what ChatGPT shows while a tool of the app runs, and once it ran
      "invoking" -> statusText(form, prev, "invoking"),
      "invoked" -> statusText(form, prev, "invoked"),
    )
    for {
      others <- McpApps.list(ws.id)
      _ = others.find(o => McpApps.idOf(o) != appId && o.select("uri").asOptString.contains(uri))
        .foreach(o => throw AiStudioApiError(409, "conflict", s"the app '${o.select("name").asOptString.getOrElse("")}' already has the uri $uri"))
      saved <- if (existing.isDefined) McpApps.update(entity) else McpApps.create(entity)
      _ <- if (has(form, "bindings")) setBindings(ws, appId, form.select("bindings").asOpt[Seq[JsValue]].getOrElse(Seq.empty)) else ().vfuture
      servers <- serversOf(ws.id)
    } yield appJson(saved, servers, withFiles = true)
  }

  /**
   * Which servers show the app, and the tools they show in it (`[{server, tools}]`): written in the config of each
   * server of the workspace. A tool listed here leaves the app it was shown in before, on that server.
   */
  protected def setBindings(ws: Workspace, appId: String, raw: Seq[JsValue])(using call: AiStudioApiRequest): Future[Unit] =
    serversOf(ws.id).flatMap { servers =>
      val ids = servers.map(McpVirtualServers.idOf)
      val wanted: Map[String, Seq[String]] = raw.map {
        case o: JsObject =>
          val sid = o.select("server").asOptString.filter(_.nonEmpty).getOrElse(throw badRequest("each binding needs a 'server'"))
          if (!ids.contains(sid)) throw badRequest(s"the server '$sid' does not belong to this workspace")
          sid -> stringsOf(o.select("tools")).map(_.trim).filter(_.nonEmpty).distinct
        case _ => throw badRequest("'bindings' must be a list of {server, tools}")
      }.toMap
      sequentially(servers) { s =>
        val current = bindingsOf(s)
        val others = current.filterNot(_.select("app_ref").asOptString.contains(appId))
        val next = wanted.get(McpVirtualServers.idOf(s)) match {
          case None => others
          case Some(tools) =>
            others.map(b => b ++ Json.obj("tools" -> stringsOf(b.select("tools")).filterNot(tools.contains))) :+ Json.obj("app_ref" -> appId, "tools" -> tools)
        }
        if (next == current) ().vfuture
        else {
          val config = objOf(s.select("config")) - "app_bindings"
          McpVirtualServers.update(s ++ Json.obj("config" -> (if (next.isEmpty) config else config ++ Json.obj("app_bindings" -> JsArray(next)))))
        }
      }
    }

  protected def deleteApp(ws: Workspace, aid: String)(using call: AiStudioApiRequest): Future[Unit] =
    for {
      _ <- Future.successful(writable(ws))
      _ <- workspaceApp(ws, aid)
      _ <- setBindings(ws, aid, Seq.empty)
      // the functions showing their result in it show it as text again
      fns <- Functions.list(ws.id)
      _ <- sequentially(fns.filter(f => metaOf(f, MetaFunctionApp).contains(aid)))(f => Functions.update(f ++ Json.obj("metadata" -> (objOf(f.select("metadata")) - MetaFunctionApp))))
      _ <- McpApps.delete(aid)
    } yield ()

  // the app as the hosts get it: one html document, its mime type and its `_meta`. Saved, or a draft of the editor.
  protected def renderApp(ws: Workspace, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    val source: Future[JsObject] = string(form, "id").filter(_.nonEmpty) match {
      case Some(aid) if !has(form, "app") => workspaceApp(ws, aid)
      case _ =>
        val draft = obj(form, "app").getOrElse(throw badRequest("'app' or 'id' is required"))
        Future.successful(Json.obj("id" -> "draft", "name" -> "draft", "uri" -> "ui://studio/draft") ++ draft)
    }
    source.map { json =>
      McpApp.format.reads(json) match {
        case JsError(errors) => throw badRequest(s"invalid app: ${errors.map(_._1).mkString(", ")}")
        case JsSuccess(app, _) =>
          Json.obj(
            "uri" -> app.uri,
            "mime_type" -> app.mimeType,
            "html" -> McpApp.render(app),
            "meta" -> app.resourceMeta,
            "tool_meta" -> app.toolMeta,
          )
      }
    }
  }

  override protected def workspaceKinds: Seq[Entities] = super.workspaceKinds :+ McpApps

  protected def appRoutes: Seq[AdminExtensionAdminApiRoute] = Seq(
    route("GET", "/workspaces/:id/apps") {
      withWorkspace(ws => for {
        apps    <- McpApps.list(ws.id)
        servers <- serversOf(ws.id)
      } yield ok(JsArray(apps.map(a => appJson(a, servers, withFiles = false)).sortBy(_.select("name").asString.toLowerCase))))
    },
    route("POST", "/workspaces/:id/apps", wantsBody = true) {
      withWorkspace(ws => saveApp(ws, call.form, None).map(a => Results.Created(a)))
    },
    route("POST", "/workspaces/:id/apps/_render", wantsBody = true) {
      withWorkspace(ws => renderApp(ws, call.form).map(ok))
    },
    route("GET", "/workspaces/:id/apps/:aid") {
      withWorkspace(ws => for {
        app     <- workspaceApp(ws, call.param("aid"))
        servers <- serversOf(ws.id)
      } yield ok(appJson(app, servers, withFiles = true)))
    },
    route("PUT", "/workspaces/:id/apps/:aid", wantsBody = true) {
      withWorkspace(ws => workspaceApp(ws, call.param("aid")).flatMap(a => saveApp(ws, call.form, Some(a))).map(ok))
    },
    route("DELETE", "/workspaces/:id/apps/:aid") {
      withWorkspace(ws => deleteApp(ws, call.param("aid")).map(_ => Results.NoContent))
    },
  )
}
