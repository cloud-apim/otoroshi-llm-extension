package com.cloud.apim.otoroshi.extensions.aigateway.studio

import com.cloud.apim.otoroshi.extensions.aigateway.entities.LlmToolFunction
import otoroshi.next.extensions.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.mvc.{Result, Results}

import scala.concurrent.Future
import scala.concurrent.duration.DurationInt
import scala.util.Try

/**
 * The functions of an MCP Studio workspace: tools it defines itself, served by its servers. An http call described as
 * a form, a JavaScript function, an Otoroshi workflow, or a route of the gateway (called through the gateway).
 */
trait McpStudioFunctions extends McpStudioServers {

  import AiStudioApiError.*
  import StudioForm.*

  private val Kinds = Map("http" -> "Http", "js" -> "QuickJs", "workflow" -> "Workflow", "route" -> "Route")
  // the app a function shows its result in, on every server serving it
  protected val MetaFunctionApp = "mcp_studio_app"
  private val InlineModule = "'inline module';"

  protected def workspaceFunction(ws: Workspace, fid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    Functions.get(fid).map {
      case Some(f) if metaOf(f, MetaWorkspace).contains(ws.id) => f
      case _ => throw notFound("function not found")
    }

  protected def functionJson(fn: JsObject, servers: Seq[JsObject]): JsObject = {
    val id = Functions.idOf(fn)
    val backend = objOf(fn.select("backend"))
    val options = objOf(backend.select("options"))
    val kind = Kinds.find(_._2 == backend.select("kind").asOptString.getOrElse("Http")).map(_._1).getOrElse("http")
    val parameters = objOf(fn.select("parameters"))
    Json.obj(
      "id" -> id,
      "name" -> fn.select("name").asOptString.getOrElse(id),
      "description" -> fn.select("description").asOptString.getOrElse(""),
      "kind" -> kind,
      "parameters" -> parameters,
      "required" -> fn.select("required").asOpt[JsArray].getOrElse(JsArray(parameters.keys.toSeq.map(JsString.apply))),
      "output_schema" -> fn.select("outputSchema").asOpt[JsObject].getOrElse(JsNull).as[JsValue],
      "annotations" -> fn.select("annotations").asOpt[JsObject].getOrElse(JsNull).as[JsValue],
      "http" -> (if (kind == "http") httpViewOf(options) else Json.obj()),
      "route" -> (if (kind == "route") httpViewOf(options) ++ Json.obj("route_id" -> options.select("route_id").asOpt[JsValue].getOrElse(JsNull).as[JsValue], "path" -> options.select("path").asOptString.getOrElse("")) else Json.obj()),
      "js" -> (if (kind == "js") Json.obj("code" -> options.select("jsPath").asOptString.getOrElse("").stripPrefix(InlineModule).stripPrefix("\n")) else Json.obj()),
      "workflow" -> (if (kind == "workflow") Json.obj("workflow_id" -> options.select("workflow_id").asOpt[JsValue].getOrElse(JsNull).as[JsValue]) else Json.obj()),
      "used_by" -> servers.filter(s => stringsOf(s.select("config").select("refs")).contains(id)).map(McpVirtualServers.idOf),
      "app" -> metaOf(fn, MetaFunctionApp).map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "version" -> copyVersionOf(fn),
    )
  }

  /**
   * The app of a function on the servers serving it: its tool is bound to that app only (and to none once it has no
   * app any more), under its new name when it was renamed. The other bindings of the servers stay as they are.
   */
  protected def syncFunctionApp(ws: Workspace, fid: String, names: Seq[String], name: String, app: Option[String])(using call: AiStudioApiRequest): Future[Unit] =
    serversOf(ws.id).flatMap { servers =>
      sequentially(servers.filter(s => stringsOf(s.select("config").select("refs")).contains(fid))) { s =>
        val config = objOf(s.select("config"))
        val current = config.select("app_bindings").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
        val gone = (names :+ name).distinct
        val cleared = current.map(b => b ++ Json.obj("tools" -> stringsOf(b.select("tools")).filterNot(gone.contains)))
        val next = app match {
          case None => cleared
          case Some(aid) if cleared.exists(_.select("app_ref").asOptString.contains(aid)) =>
            cleared.map(b => if (b.select("app_ref").asOptString.contains(aid)) b ++ Json.obj("tools" -> (stringsOf(b.select("tools")) :+ name).distinct) else b)
          case Some(aid) => cleared :+ Json.obj("app_ref" -> aid, "tools" -> Json.arr(name))
        }
        if (next == current) ().vfuture
        else McpVirtualServers.update(s ++ Json.obj("config" -> ((config - "app_bindings") ++ (if (next.isEmpty) Json.obj() else Json.obj("app_bindings" -> JsArray(next))))))
      }
    }

  private def httpViewOf(options: JsObject): JsObject = Json.obj(
    "method" -> options.select("method").asOptString.getOrElse("GET"),
    "url" -> options.select("url").asOptString.getOrElse(""),
    "headers" -> objOf(options.select("headers")),
    "body" -> options.select("body").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
    "response_path" -> options.select("response_path").asOptString.getOrElse(""),
    "timeout" -> options.select("timeout").asOpt[Long].getOrElse(10000L),
  )

  // the options of an http call (or of a route call) from its form, `${arg}` placeholders kept as they are
  private def httpOptionsFrom(o: JsObject, current: JsObject): JsObject = {
    val body = o.value.get("body") match {
      case Some(JsString(b)) if b.trim.isEmpty => None
      case Some(JsNull) => None
      case Some(b) => Some(b)
      case None => current.value.get("body")
    }
    Json.obj(
      "method" -> string(o, "method").map(_.toUpperCase).orElse(current.select("method").asOptString).getOrElse("GET"),
      "headers" -> obj(o, "headers").getOrElse(objOf(current.select("headers"))),
      "timeout" -> number(o, "timeout").map(_.toLong).orElse(current.select("timeout").asOpt[Long]).getOrElse(10000L),
    ) ++ body.map(b => Json.obj("body" -> (b match {
      case s: JsString => s
      case other       => JsString(other.stringify)
    }))).getOrElse(Json.obj()) ++
      (string(o, "response_path").orElse(current.select("response_path").asOptString).map(_.trim).filter(_.nonEmpty) match {
        case Some(path) => Json.obj("response_path" -> path)
        case None       => Json.obj()
      })
  }

  private def backendFrom(form: JsObject, current: JsObject)(using call: AiStudioApiRequest): JsObject = {
    val currentBackend = objOf(current.select("backend"))
    val currentOptions = objOf(currentBackend.select("options"))
    val currentKind = Kinds.find(_._2 == currentBackend.select("kind").asOptString.getOrElse("")).map(_._1)
    val kind = string(form, "kind").orElse(currentKind).getOrElse("http")
    val keep = if (currentKind.contains(kind)) currentOptions else Json.obj()
    kind match {
      case "http" =>
        val o = obj(form, "http").getOrElse(Json.obj())
        val url = string(o, "url").orElse(keep.select("url").asOptString).map(_.trim).filter(_.nonEmpty).getOrElse(throw badRequest("an http function needs a url ('http.url')"))
        if (!url.startsWith("http://") && !url.startsWith("https://") && !url.startsWith("${")) throw badRequest("'http.url' must be an http(s) url")
        Json.obj("kind" -> "Http", "options" -> (httpOptionsFrom(o, keep) ++ Json.obj("url" -> url)))
      case "route" =>
        val o = obj(form, "route").getOrElse(Json.obj())
        val routeId = string(o, "route_id").orElse(keep.select("route_id").asOptString).filter(_.nonEmpty).getOrElse(throw badRequest("a route function needs a route ('route.route_id')"))
        Json.obj("kind" -> "Route", "options" -> (httpOptionsFrom(o, keep) ++ Json.obj(
          "route_id" -> routeId,
          "path" -> string(o, "path").orElse(keep.select("path").asOptString).getOrElse(""),
        )))
      case "js" =>
        val o = obj(form, "js").getOrElse(Json.obj())
        val code = string(o, "code").orElse(keep.select("jsPath").asOptString.map(_.stripPrefix(InlineModule).stripPrefix("\n"))).filter(_.trim.nonEmpty)
          .getOrElse(throw badRequest("a JavaScript function needs its code ('js.code')"))
        Json.obj("kind" -> "QuickJs", "options" -> Json.obj("jsPath" -> s"$InlineModule\n$code"))
      case "workflow" =>
        val o = obj(form, "workflow").getOrElse(Json.obj())
        val workflowId = string(o, "workflow_id").orElse(keep.select("workflow_id").asOptString).filter(_.nonEmpty).getOrElse(throw badRequest("a workflow function needs a workflow ('workflow.workflow_id')"))
        Json.obj("kind" -> "Workflow", "options" -> Json.obj("workflow_id" -> workflowId))
      case other => throw badRequest(s"unknown kind of function '$other', expected ${Kinds.keys.mkString(", ")}")
    }
  }

  // tool names are what clients call: letters, digits, `_`, `-` and `.`
  private val ToolName = "^[A-Za-z0-9_.-]{1,128}$".r

  protected def saveFunction(ws: Workspace, form: JsObject, existing: Option[JsObject])(using call: AiStudioApiRequest): Future[JsObject] = {
    writable(ws)
    val prev = existing.getOrElse(Json.obj())
    val name = string(form, "name").orElse(prev.select("name").asOptString).map(_.trim).getOrElse("")
    if (!ToolName.matches(name)) throw badRequest("'name' must be 1 to 128 letters, digits, '_', '-' or '.'")
    val parameters = obj(form, "parameters").getOrElse(objOf(prev.select("parameters")))
    val required = strings(form, "required").orElse(prev.select("required").asOpt[Seq[String]]).getOrElse(parameters.keys.toSeq)
    required.filterNot(parameters.keys.toSeq.contains).headOption.foreach(r => throw badRequest(s"'$r' is required but is not a parameter"))
    val app = (if (has(form, "app")) string(form, "app") else metaOf(prev, MetaFunctionApp)).map(_.trim).filter(_.nonEmpty)
    val base = existing.getOrElse(Functions.template())
    val entity = base ++ Json.obj(
      "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
      "id" -> existing.map(Functions.idOf).getOrElse(entityIdOf("tool-function")),
      "name" -> name,
      "description" -> (if (has(form, "description")) string(form, "description").getOrElse("") else prev.select("description").asOptString.getOrElse("")),
      "tags" -> prev.select("tags").asOpt[JsArray].getOrElse(Json.arr()).as[JsValue],
      "metadata" -> ((objOf(prev.select("metadata")) - MetaFunctionApp) ++ workspaceMetadata(ws.id, "function") ++ app.map(a => Json.obj(MetaFunctionApp -> a)).getOrElse(Json.obj())),
      "strict" -> prev.select("strict").asOptBoolean.getOrElse(false),
      "parameters" -> parameters,
      "required" -> required,
      "outputSchema" -> (if (has(form, "output_schema")) obj(form, "output_schema").getOrElse(JsNull) else prev.select("outputSchema").asOpt[JsValue].getOrElse(JsNull)).as[JsValue],
      "annotations" -> (if (has(form, "annotations")) obj(form, "annotations").getOrElse(JsNull) else prev.select("annotations").asOpt[JsValue].getOrElse(JsNull)).as[JsValue],
      "meta" -> prev.select("meta").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "backend" -> backendFrom(form, prev),
    )
    for {
      apps <- McpApps.list(ws.id)
      _ = app.filterNot(a => apps.exists(x => McpApps.idOf(x) == a)).foreach(a => throw badRequest(s"the app '$a' does not belong to this workspace"))
      saved <- if (existing.isDefined) Functions.update(entity) else Functions.create(entity)
      fid = Functions.idOf(saved)
      // the servers serving it show its result in its app, under its name
      _ <- if (existing.isEmpty && app.isEmpty) ().vfuture else syncFunctionApp(ws, fid, prev.select("name").asOptString.toSeq, name, app)
      servers <- serversOf(ws.id)
    } yield functionJson(saved, servers)
  }

  protected def deleteFunction(ws: Workspace, fid: String)(using call: AiStudioApiRequest): Future[Unit] =
    for {
      _ <- Future.successful(writable(ws))
      _ <- workspaceFunction(ws, fid)
      servers <- serversOf(ws.id)
      _ <- sequentially(servers.filter(s => stringsOf(s.select("config").select("refs")).contains(fid))) { s =>
        val c = objOf(s.select("config"))
        McpVirtualServers.update(s ++ Json.obj("config" -> (c ++ Json.obj("refs" -> stringsOf(c.select("refs")).filterNot(_ == fid)))))
      }
      _ <- Functions.delete(fid)
    } yield ()

  // A call of a function with some arguments, as a server would make it: saved or still a draft (the form)
  protected def testFunction(ws: Workspace, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    writable(ws)
    val arguments = obj(form, "arguments").getOrElse(Json.obj())
    val draft: Future[JsObject] = string(form, "id").filter(_.nonEmpty) match {
      case Some(fid) if !has(form, "function") => workspaceFunction(ws, fid)
      case maybeId =>
        val f = obj(form, "function").getOrElse(throw badRequest("'function' or 'id' is required"))
        val prev = maybeId.map(id => workspaceFunction(ws, id).map(Some(_))).getOrElse(Future.successful(None))
        prev.map { p =>
          Json.obj(
            "id" -> "draft",
            "name" -> string(f, "name").filter(_.nonEmpty).getOrElse("draft"),
            "parameters" -> obj(f, "parameters").getOrElse(Json.obj()),
            "backend" -> backendFrom(f, p.getOrElse(Json.obj())),
          )
        }
    }
    val start = System.currentTimeMillis()
    draft.flatMap { json =>
      LlmToolFunction.format.reads(json) match {
        case JsError(errors) => Future.failed(badRequest(s"invalid function: ${errors.map(_._1).mkString(", ")}"))
        case JsSuccess(fn, _) =>
          val attrs = otoroshi.utils.TypedMap.empty.put(otoroshi.plugins.Keys.UserKey -> studioCaller)
          fn.callDetailed(arguments.stringify, attrs).map { res =>
            Json.obj(
              "text" -> res.text,
              "status" -> res.status.map(JsNumber(_)).getOrElse(JsNull).as[JsValue],
              "is_error" -> res.isError,
              "structured" -> Try(Json.parse(res.text)).toOption.collect { case o: JsObject => o }.getOrElse(JsNull).as[JsValue],
              "duration_ms" -> (System.currentTimeMillis() - start),
            )
          }
      }
    }
  }

  protected val Workflows = new Entities("plugins.otoroshi.io", "workflows")

  // the workflows of the gateway a function can run: the ones the caller can read
  protected def callableWorkflows()(using call: AiStudioApiRequest): Future[Seq[JsObject]] =
    Workflows.all().map(_.map { w =>
      Json.obj(
        "id" -> Workflows.idOf(w),
        "name" -> w.select("name").asOptString.getOrElse(Workflows.idOf(w)),
        "description" -> w.select("description").asOptString.getOrElse(""),
      )
    }.sortBy(_.select("name").asString.toLowerCase))

  // the routes of the gateway a function can call: the ones the caller can read, none of the studio servers
  protected def callableRoutes()(using call: AiStudioApiRequest): Future[Seq[JsObject]] =
    Routes.all().map(_.filterNot(r => metaOf(r, MetaFlag).contains("true")).map { r =>
      Json.obj(
        "id" -> Routes.idOf(r),
        "name" -> r.select("name").asOptString.getOrElse(Routes.idOf(r)),
        "domains" -> r.select("frontend").select("domains").asOpt[JsArray].getOrElse(Json.arr()),
        "enabled" -> r.select("enabled").asOptBoolean.getOrElse(true),
      )
    }.sortBy(_.select("name").asString.toLowerCase))

  protected def functionRoutes: Seq[AdminExtensionAdminApiRoute] = Seq(
    route("GET", "/workspaces/:id/functions") {
      withWorkspace(ws => for {
        fns     <- Functions.list(ws.id)
        servers <- serversOf(ws.id)
      } yield ok(JsArray(fns.map(f => functionJson(f, servers)).sortBy(_.select("name").asString.toLowerCase))))
    },
    route("POST", "/workspaces/:id/functions", wantsBody = true) {
      withWorkspace(ws => saveFunction(ws, call.form, None).map(f => Results.Created(f)))
    },
    route("POST", "/workspaces/:id/functions/_test", wantsBody = true) {
      withWorkspace(ws => testFunction(ws, call.form).map(ok))
    },
    route("GET", "/workspaces/:id/functions/_routes") {
      withWorkspace(_ => callableRoutes().map(list => ok(JsArray(list))))
    },
    route("GET", "/workspaces/:id/functions/_workflows") {
      withWorkspace(_ => callableWorkflows().map(list => ok(JsArray(list))))
    },
    route("GET", "/workspaces/:id/functions/:fid") {
      withWorkspace(ws => for {
        fn      <- workspaceFunction(ws, call.param("fid"))
        servers <- serversOf(ws.id)
      } yield ok(functionJson(fn, servers)))
    },
    route("PUT", "/workspaces/:id/functions/:fid", wantsBody = true) {
      withWorkspace(ws => workspaceFunction(ws, call.param("fid")).flatMap(f => saveFunction(ws, call.form, Some(f))).map(ok))
    },
    route("DELETE", "/workspaces/:id/functions/:fid") {
      withWorkspace(ws => deleteFunction(ws, call.param("fid")).map(_ => Results.NoContent))
    },
  )
}

/**
 * The identity providers of an MCP Studio workspace: the OAuth2 / OIDC servers (Keycloak, Auth0, Entra ID…) its
 * servers protected by OAuth2 trust, each an OAuth2 auth module of Otoroshi that carries how to reach it. The studio
 * reads the discovery document of the issuer to fill it, and never runs the authorization server itself.
 */
trait McpStudioIdentity extends McpStudioFunctions {

  import AiStudioApiError.*
  import StudioForm.*

  protected val AuthModules = new Entities("security.otoroshi.io", "auth-modules")

  private val WellKnown = "/.well-known/openid-configuration"

  private def isOAuth2(module: JsValue): Boolean = module.select("type").asOptString.contains("oauth2")

  // the issuer of a module, or the url of its configuration when it is not at the usual place of the issuer
  protected def issuerOf(module: JsValue): String =
    module.select("oidConfig").asOptString.map(u => if (u.endsWith(WellKnown)) u.stripSuffix(WellKnown) else u).getOrElse(module.select("authorizeUrl").asOptString.getOrElse(""))

  protected def identityJson(module: JsObject, wsId: String, servers: Seq[JsObject]): JsObject = {
    val id = AuthModules.idOf(module)
    Json.obj(
      "id" -> id,
      "name" -> module.select("name").asOptString.getOrElse(id),
      "description" -> module.select("desc").asOptString.getOrElse(""),
      "issuer" -> issuerOf(module),
      "client_id" -> module.select("clientId").asOptString.getOrElse(""),
      "client_secret" -> module.select("clientSecret").asOptString.getOrElse(""),
      "scopes" -> module.select("scope").asOptString.toSeq.flatMap(_.split("\\s+")).filter(_.nonEmpty),
      "jwks_uri" -> module.select("jwtVerifier").select("url").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "introspection_url" -> module.select("introspectionUrl").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "owned" -> metaOf(module, MetaWorkspace).contains(wsId),
      "used_by" -> servers.filter(s => s.select("config").select("auth_module_ref").asOptString.contains(id)).map(McpVirtualServers.idOf),
    )
  }

  // the OAuth2 modules a workspace can use: its own, and the ones the caller can read
  protected def identityProviders(ws: Workspace)(using call: AiStudioApiRequest): Future[Seq[JsObject]] =
    AuthModules.all().map(_.filter(isOAuth2).filter(m => metaOf(m, MetaWorkspace).forall(_ == ws.id)))

  /**
   * The urls the configuration of an identity provider is read from: the url given when it is one (an OpenID
   * configuration or the metadata of an OAuth2 authorization server, RFC 8414, wherever they are), else the ones of
   * its issuer, OpenID first.
   */
  private def configurationUrls(input: String): Seq[String] = {
    val raw = input.trim.stripSuffix("/")
    if (raw.contains("/.well-known/")) Seq(raw)
    else {
      val uri = Try(new java.net.URI(raw)).toOption
      val origin = uri.map(u => s"${u.getScheme}://${u.getRawAuthority}").getOrElse(raw)
      val path = uri.flatMap(u => Option(u.getRawPath)).getOrElse("")
      Seq(s"$raw$WellKnown", s"$origin/.well-known/oauth-authorization-server$path").distinct
    }
  }

  private def fetchConfiguration(urls: Seq[String]): Future[(String, JsObject)] = urls match {
    case Nil => Future.failed(badRequest("no configuration found"))
    case url +: rest =>
      environment.Ws.url(url).withRequestTimeout(10.seconds).get().flatMap { resp =>
        Try(resp.json.as[JsObject]).toOption.filter(d => resp.status == 200 && d.select("issuer").isDefined) match {
          case Some(doc)               => Future.successful((url, doc))
          case None if rest.nonEmpty   => fetchConfiguration(rest)
          case None                    => noConfiguration(url, s"answered ${resp.status}")
        }
      }.recoverWith {
        case e: AiStudioApiError => Future.failed(e)
        case e: Throwable if rest.nonEmpty => fetchConfiguration(rest)
        case e: Throwable => noConfiguration(url, e.getMessage)
      }
  }

  // what went wrong is for the logs
  private def noConfiguration(url: String, cause: String): Future[(String, JsObject)] = {
    extension.logger.warn(s"no configuration of an identity provider on $url: $cause")
    Future.failed(badRequest(s"no configuration of an identity provider can be read on $url"))
  }

  /** what the configuration of an identity provider says (from its issuer or the url of its configuration), and what an MCP client needs of it */
  protected def discoverIssuer(issuer: String): Future[JsObject] = {
    val input = issuer.trim
    if (!input.startsWith("http://") && !input.startsWith("https://")) Future.failed(badRequest("the issuer, or the url of its configuration, must be an http(s) url"))
    else fetchConfiguration(configurationUrls(input)).map { case (configurationUrl, doc) =>
      val base = doc.select("issuer").asOptString.getOrElse(input).stripSuffix("/")
      def field(k: String): JsValue = doc.select(k).asOpt[JsValue].getOrElse(JsNull)
      Json.obj(
        "issuer" -> doc.select("issuer").asOptString.getOrElse(base),
        "discovery_url" -> configurationUrl,
        "authorization_endpoint" -> field("authorization_endpoint"),
        "token_endpoint" -> field("token_endpoint"),
        "userinfo_endpoint" -> field("userinfo_endpoint"),
        "introspection_endpoint" -> field("introspection_endpoint"),
        "end_session_endpoint" -> field("end_session_endpoint"),
        "jwks_uri" -> field("jwks_uri"),
        "registration_endpoint" -> field("registration_endpoint"),
        "scopes_supported" -> doc.select("scopes_supported").asOpt[JsArray].getOrElse(Json.arr()),
        // what MCP clients (Claude, ChatGPT…) need to sign in without a client registered for them
        "dynamic_registration" -> doc.select("registration_endpoint").asOptString.isDefined,
        "client_id_metadata_documents" -> doc.select("client_id_metadata_document_supported").asOptBoolean.getOrElse(false),
        "pkce" -> doc.select("code_challenge_methods_supported").asOpt[Seq[String]].exists(_.contains("S256")),
        // RFC 9207: ChatGPT then uses its stable redirect uri
        "iss_parameter" -> doc.select("authorization_response_iss_parameter_supported").asOptBoolean.getOrElse(false),
      )
    }
  }

  protected def workspaceIdentity(ws: Workspace, pid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    AuthModules.get(pid).map {
      case Some(m) if isOAuth2(m) && metaOf(m, MetaWorkspace).contains(ws.id) => m
      case Some(m) if isOAuth2(m) => throw forbidden("this identity provider does not belong to this workspace: change it from the Otoroshi console")
      case _ => throw notFound("identity provider not found")
    }

  protected def saveIdentity(ws: Workspace, form: JsObject, existing: Option[JsObject])(using call: AiStudioApiRequest): Future[JsObject] = {
    writable(ws)
    val prev = existing.getOrElse(Json.obj())
    val name = string(form, "name").orElse(prev.select("name").asOptString).map(_.trim).getOrElse("")
    if (name.isEmpty) throw badRequest("'name' is required")
    val issuer = string(form, "issuer").map(_.trim).filter(_.nonEmpty).orElse(Option(issuerOf(prev)).filter(_.nonEmpty)).getOrElse(throw badRequest("'issuer' is required"))
    for {
      doc <- discoverIssuer(issuer)
      base = existing.getOrElse(AuthModules.template(Map("type" -> "oauth2")))
      scopes = strings(form, "scopes").map(_.mkString(" ")).orElse(prev.select("scope").asOptString).getOrElse("openid profile email")
      jwks = doc.select("jwks_uri").asOptString
      module = base ++ Json.obj(
        "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
        "type" -> "oauth2",
        "id" -> existing.map(AuthModules.idOf).getOrElse(entityIdOf("auth-module")),
        "name" -> name,
        "desc" -> (if (has(form, "description")) string(form, "description").getOrElse("") else prev.select("desc").asOptString.getOrElse(s"Identity provider of the MCP Studio workspace ${ws.name}")),
        "clientId" -> string(form, "client_id").orElse(prev.select("clientId").asOptString).getOrElse(""),
        "clientSecret" -> string(form, "client_secret").orElse(prev.select("clientSecret").asOptString).getOrElse(""),
        "oidConfig" -> doc.select("discovery_url").as[JsValue],
        "authorizeUrl" -> doc.select("authorization_endpoint").asOpt[String].getOrElse(""),
        "tokenUrl" -> doc.select("token_endpoint").asOpt[String].getOrElse(""),
        "userInfoUrl" -> doc.select("userinfo_endpoint").asOpt[String].getOrElse(""),
        "introspectionUrl" -> doc.select("introspection_endpoint").asOpt[String].getOrElse(""),
        "loginUrl" -> doc.select("authorization_endpoint").asOpt[String].getOrElse(""),
        "logoutUrl" -> doc.select("end_session_endpoint").asOpt[String].getOrElse(""),
        "scope" -> scopes,
        "readProfileFromToken" -> true,
        "jwtVerifier" -> jwks.map(url => Json.obj(
          "type" -> "JWKSAlgoSettings", "url" -> url, "timeout" -> 2000, "headers" -> Json.obj(), "ttl" -> 3600000, "kty" -> "RSA",
          "proxy" -> JsNull,
          "tls_config" -> Json.obj("certs" -> Json.arr(), "trusted_certs" -> Json.arr(), "enabled" -> false, "loose" -> false, "trust_all" -> false),
        )).getOrElse(JsNull).as[JsValue],
        "tags" -> prev.select("tags").asOpt[JsArray].getOrElse(Json.arr()).as[JsValue],
        "metadata" -> (objOf(prev.select("metadata")) ++ workspaceMetadata(ws.id, "auth-module")),
      )
      saved <- if (existing.isDefined) AuthModules.update(module) else AuthModules.create(module)
      servers <- serversOf(ws.id)
    } yield identityJson(saved, ws.id, servers) ++ Json.obj("discovery" -> doc)
  }

  override protected def checkIdentityProvider(ws: Workspace, ref: String)(using call: AiStudioApiRequest): Future[Unit] =
    AuthModules.get(ref).map {
      case Some(m) if isOAuth2(m) && metaOf(m, MetaWorkspace).forall(_ == ws.id) => ()
      case Some(_) => throw badRequest(s"the identity provider '$ref' is not an OAuth2 / OIDC module this workspace can use")
      case None => throw badRequest(s"the identity provider '$ref' does not exist")
    }

  protected def deleteIdentity(ws: Workspace, pid: String)(using call: AiStudioApiRequest): Future[Unit] =
    for {
      _ <- Future.successful(writable(ws))
      _ <- workspaceIdentity(ws, pid)
      servers <- serversOf(ws.id)
      protectedServers = servers.filter(s => s.select("config").select("auth_module_ref").asOptString.contains(pid))
      _ = if (protectedServers.nonEmpty) throw conflict(s"the servers ${protectedServers.flatMap(_.select("name").asOptString).mkString(", ")} are protected by it: protect them otherwise first")
      _ <- AuthModules.delete(pid)
    } yield ()

  override protected def workspaceKinds: Seq[Entities] = super.workspaceKinds :+ AuthModules

  protected def identityRoutes: Seq[AdminExtensionAdminApiRoute] = Seq(
    route("GET", "/workspaces/:id/identity-providers") {
      withWorkspace(ws => for {
        modules <- identityProviders(ws)
        servers <- serversOf(ws.id)
      } yield ok(JsArray(modules.map(m => identityJson(m, ws.id, servers)).sortBy(j => (!j.select("owned").as[Boolean], j.select("name").asString.toLowerCase)))))
    },
    route("POST", "/workspaces/:id/identity-providers", wantsBody = true) {
      withWorkspace(ws => saveIdentity(ws, call.form, None).map(p => Results.Created(p)))
    },
    route("POST", "/workspaces/:id/identity-providers/_discover", wantsBody = true) {
      withWorkspace { ws =>
        writable(ws)
        discoverIssuer(string(call.form, "issuer").getOrElse(throw badRequest("'issuer' is required"))).map(ok)
      }
    },
    route("GET", "/workspaces/:id/identity-providers/:pid") {
      withWorkspace(ws => for {
        module  <- AuthModules.get(call.param("pid")).map(_.filter(isOAuth2).getOrElse(throw notFound("identity provider not found")))
        servers <- serversOf(ws.id)
      } yield ok(identityJson(module, ws.id, servers)))
    },
    route("PUT", "/workspaces/:id/identity-providers/:pid", wantsBody = true) {
      withWorkspace(ws => workspaceIdentity(ws, call.param("pid")).flatMap(m => saveIdentity(ws, call.form, Some(m))).map(ok))
    },
    route("DELETE", "/workspaces/:id/identity-providers/:pid") {
      withWorkspace(ws => deleteIdentity(ws, call.param("pid")).map(_ => Results.NoContent))
    },
  )
}
