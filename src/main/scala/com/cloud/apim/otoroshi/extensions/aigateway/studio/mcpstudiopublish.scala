package com.cloud.apim.otoroshi.extensions.aigateway.studio

import otoroshi.next.extensions.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import scala.concurrent.Future

/**
 * Getting a server published as an app of ChatGPT (its app directory): what OpenAI checks on a submission, checked on
 * the server as it is (its url, its auth and identity provider, the proof of its domain, its tools and its apps), and
 * what the submission form of the OpenAI dashboard asks for, filled from the server.
 */
trait McpStudioPublish extends McpStudioChatApi {

  import AiStudioApiError.*

  protected def check(id: String, label: String, status: String, detail: String, fix: Option[String] = None, items: Seq[String] = Seq.empty): JsObject =
    Json.obj("id" -> id, "label" -> label, "status" -> status, "detail" -> detail) ++
      fix.map(f => Json.obj("fix" -> f)).getOrElse(Json.obj()) ++
      (if (items.isEmpty) Json.obj() else Json.obj("items" -> items))

  private val LocalHost = "^(localhost|127\\.|10\\.|192\\.168\\.|0\\.0\\.0\\.0|.*\\.local$|.*\\.localhost$|.*\\.oto\\.tools$|.*\\.test$)".r
  private val ToolName = "^[A-Za-z0-9_-]{1,64}$".r

  protected def readiness(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      entity <- workspaceServer(ws, sid)
      view   <- getServer(ws, sid)
      preview <- previewServer(entity, Json.obj())
      idp <- view.select("auth").select("identity_provider").asOptString match {
        case Some(ref) if authModeOf(entity) == "oauth" =>
          AuthModules.get(ref).flatMap {
            case Some(module) => discoverIssuer(issuerOf(module)).map(d => Option(d)).recover { case e: Throwable => Option(Json.obj("error" -> e.getMessage)) }
            case None         => Future.successful(Option.empty[JsObject])
          }
        case _ => Future.successful(Option.empty[JsObject])
      }
      apps <- McpApps.list(ws.id)
    } yield {
      val url = view.select("url").asOptString.getOrElse("")
      val host = scala.util.Try(new java.net.URI(url).getHost).toOption.flatMap(Option(_)).getOrElse("")
      val mode = authModeOf(entity)
      val c = objOf(entity.select("config"))
      val tools = preview.select("tools").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
      def name(t: JsObject) = t.select("name").asOptString.getOrElse("")
      val checks = Seq.newBuilder[JsObject]

      // the endpoint
      checks += (
        if (!url.startsWith("https://")) check("https", "Public HTTPS endpoint", "fail", s"The server answers on $url.", Some("Expose the servers of MCP Studio over https (danger zone: public scheme)."))
        else if (LocalHost.findFirstIn(host).isDefined) check("https", "Public HTTPS endpoint", "warn", s"$host does not look reachable from the internet.", Some("ChatGPT calls the server from OpenAI: give MCP Studio a public domain."))
        else check("https", "Public HTTPS endpoint", "ok", url)
      )
      checks += (
        if (view.select("enabled").asOptBoolean.contains(true) && view.select("route_enabled").asOptBoolean.contains(true)) check("enabled", "Enabled", "ok", "The server and its route answer.")
        else check("enabled", "Enabled", "fail", "The server or its route is disabled.", Some("Enable it in its settings."))
      )

      // its auth
      checks += (mode match {
        case "oauth" if stringsOf(c.select("public_tools")).nonEmpty =>
          check("auth", "Authentication", "ok", s"Mixed: ${stringsOf(c.select("public_tools")).size} tools open to everyone, the others after the user links their account (OAuth 2.1).")
        case "oauth"  => check("auth", "Authentication", "ok", "OAuth 2.1, the way ChatGPT links the accounts of its users.")
        case "public" => check("auth", "Authentication", "warn", "Anyone can call it: fine for public data only, never for the data or the actions of a user.", Some("Protect it with an identity provider if it reaches personal data or does anything."))
        case _        => check("auth", "Authentication", "fail", "ChatGPT can not send an API key: a server called with keys can not be published.", Some("Protect it with an identity provider (OAuth2), or make it public."))
      })
      if (mode == "oauth") {
        idp match {
          case None => checks += check("idp", "Identity provider", "fail", "The identity provider of the server can not be read.")
          case Some(doc) if doc.select("error").isDefined => checks += check("idp", "Identity provider", "fail", s"Its discovery document can not be read: ${doc.select("error").asString}")
          case Some(doc) =>
            checks += (if (doc.select("pkce").asOptBoolean.contains(true)) check("pkce", "PKCE (S256)", "ok", "The identity provider supports S256.")
              else check("pkce", "PKCE (S256)", "fail", "The identity provider does not announce S256 in code_challenge_methods_supported.", Some("Turn PKCE S256 on in the identity provider.")))
            val cimd = doc.select("client_id_metadata_documents").asOptBoolean.contains(true)
            val dcr = doc.select("dynamic_registration").asOptBoolean.contains(true)
            checks += (if (cimd) check("registration", "Client registration", "ok", "Client ID metadata documents: ChatGPT signs in as https://chatgpt.com/oauth/client.json.")
              else if (dcr) check("registration", "Client registration", "ok", "Dynamic client registration: ChatGPT registers itself once per connection.")
              else check("registration", "Client registration", "warn", "Neither CIMD nor dynamic registration: ChatGPT has to be registered by hand as a client.", Some("Allow anonymous dynamic client registration, or create a client for ChatGPT and give its id in the OpenAI dashboard.")))
            checks += (if (doc.select("iss_parameter").asOptBoolean.contains(true)) check("iss", "Issuer in the authorization response (RFC 9207)", "ok", "ChatGPT uses its stable redirect uri.")
              else check("iss", "Issuer in the authorization response (RFC 9207)", "warn", "ChatGPT then uses a redirect uri of its own per server, shown in its dashboard.", Some("Allow that redirect uri in the client, or turn RFC 9207 on.")))
        }
        checks += (if (c.select("validate_audience").asOptBoolean.contains(true)) check("audience", "Audience of the tokens", "ok", s"Tokens must be for $url.")
          else check("audience", "Audience of the tokens", "warn", "Tokens for another resource are accepted.", Some("Check the audience in the security tab, and map the resource ChatGPT sends into the aud of the tokens.")))
      }

      // the proof of the domain
      val challenge = view.select("openai_challenge").asOptString
      val challengeUrl = view.select("openai_challenge_url").asOptString
      checks += ((challenge, challengeUrl) match {
        case (_, None) => check("domain", "Domain verification", "fail", "The server shares its host with other servers: the token can not be served at its root.", Some("Expose the servers on subdomains (danger zone: exposure)."))
        case (None, Some(u)) => check("domain", "Domain verification", "warn", s"No token yet: OpenAI reads it at $u.", Some("Paste the token the OpenAI dashboard gives when you connect the server."))
        case (Some(_), Some(u)) => check("domain", "Domain verification", "ok", s"The token is served at $u.")
      })

      // its tools
      checks += (if (c.select("expose_as_meta").asOptBoolean.contains(true)) check("meta", "One tool per operation", "fail", "The tools are behind discovery and execution tools: OpenAI refuses generic executors.", Some("Turn the meta mode off."))
        else check("meta", "One tool per operation", "ok", s"${tools.size} tools, each its own operation."))
      val noHints = tools.filter(t => Seq("readOnlyHint", "destructiveHint", "openWorldHint").exists(h => t.select("annotations").select(h).asOpt[Boolean].isEmpty)).map(name)
      checks += (if (noHints.isEmpty) check("annotations", "Effects of the tools", "ok", "Every tool says whether it reads, destroys, and reaches the open world.")
        else check("annotations", "Effects of the tools", "fail", "readOnlyHint, destructiveHint and openWorldHint must be said on every tool.", Some("Say them in the functions, or in the tools tab for the tools of the sources."), noHints))
      val noDescription = tools.filter(t => t.select("description").asOptString.forall(_.trim.isEmpty)).map(name)
      checks += (if (noDescription.isEmpty) check("descriptions", "Descriptions", "ok", "Every tool has a description.")
        else check("descriptions", "Descriptions", "fail", "A tool needs a description: what it does, when to use it, its limits and its effects.", None, noDescription))
      val badNames = tools.map(name).filterNot(n => ToolName.matches(n))
      val collisions = preview.select("collisions").asOpt[Seq[String]].getOrElse(Seq.empty)
      checks += (if (badNames.isEmpty && collisions.isEmpty) check("names", "Tool names", "ok", "Unique names a model can call.")
        else check("names", "Tool names", if (collisions.nonEmpty) "fail" else "warn", "Names served twice, or with characters models refuse (letters, digits, _ and - only).", Some("Give a prefix to the sources, or rename the tools."), collisions ++ badNames))
      val structuredNoSchema = if (c.select("structured_results").asOptBoolean.contains(true)) tools.filter(t => t.select("outputSchema").isEmpty).map(name) else Seq.empty
      checks += (if (structuredNoSchema.isEmpty) check("output_schema", "Output schemas", "ok", "The structured answers are described.")
        else check("output_schema", "Output schemas", "warn", "A tool answering structured content should declare its outputSchema.", Some("Declare it in the functions."), structuredNoSchema))
      checks += (if (c.select("chatgpt_compat").asOptBoolean.contains(true)) check("security_schemes", "ChatGPT compatibility", "ok", "Each tool says how it is authenticated (securitySchemes), a missing scope asks for it.")
        else check("security_schemes", "ChatGPT compatibility", "fail", "The tools do not say how they are authenticated.", Some("Turn on the ChatGPT compatibility of the server.")))

      // its apps
      val bound = c.select("app_bindings").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap(_.select("app_ref").asOptString)
      val served = apps.filter(a => bound.contains(McpApps.idOf(a)))
      if (served.nonEmpty) {
        val appName = (a: JsObject) => a.select("name").asOptString.getOrElse(McpApps.idOf(a))
        val noDomain = served.filter(a => a.select("domain").asOptString.forall(_.trim.isEmpty)).map(appName)
        // one domain per app of the server: the versions of an app (copied for a new version of the server) share theirs
        val domains = served.flatMap(a => a.select("domain").asOptString.filter(_.trim.nonEmpty))
        val shared = served.filter(a => a.select("domain").asOptString.exists(d => domains.count(_ == d) > 1)).map(appName)
        checks += (if (noDomain.isEmpty && shared.isEmpty) check("apps_domain", "Domain of the apps", "ok", "Every app has a sandbox domain of its own.")
          else check("apps_domain", "Domain of the apps", "fail", "An app needs a sandbox domain (_meta.ui.domain), one per app.", Some("Set it in the settings of the app."), noDomain ++ shared))
        val frames = served.filter(a => a.select("csp").select("frame_domains").asOpt[Seq[String]].exists(_.nonEmpty)).map(appName)
        checks += (if (frames.isEmpty) check("apps_frames", "Frames in the apps", "ok", "No app frames other sites.")
          else check("apps_frames", "Frames in the apps", "warn", "Framing other sites needs a justification at submission.", None, frames))
        val notOpenai = served.filterNot(a => a.select("openai_compat").asOptBoolean.contains(true)).map(appName)
        checks += (if (notOpenai.isEmpty) check("apps_openai", "Apps for ChatGPT", "ok", "The apps also carry the openai/* keys ChatGPT reads.")
          else check("apps_openai", "Apps for ChatGPT", "warn", "These apps only carry the MCP Apps keys: ChatGPT reads them, but not their description, status texts or redirect domains.", Some("Turn ChatGPT on in their settings."), notOpenai))
      }

      val all = checks.result()
      val scopes = objOf(c.select("tool_scopes")).values.flatMap(_.asOpt[Seq[String]].getOrElse(Seq.empty)).toSeq.distinct.sorted
      val registration = idp.map(d => if (d.select("client_id_metadata_documents").asOptBoolean.contains(true)) "cimd" else if (d.select("dynamic_registration").asOptBoolean.contains(true)) "dcr" else "provided")
      Json.obj(
        "target" -> "chatgpt",
        "ready" -> all.forall(_.select("status").asString != "fail"),
        "checks" -> JsArray(all),
        // what the OpenAI dashboard asks for, as the server gives it
        "submission" -> Json.obj(
          "mcp_url" -> url,
          "transport" -> "streamable-http",
          "auth_type" -> (if (mode == "oauth" && stringsOf(c.select("public_tools")).nonEmpty) "mixed" else if (mode == "oauth") "oauth" else "none"),
          "client_mode" -> registration.map(JsString.apply).getOrElse(JsNull).as[JsValue],
          "scopes" -> scopes,
          "issuer" -> idp.flatMap(_.select("issuer").asOptString).map(JsString.apply).getOrElse(JsNull).as[JsValue],
          "redirect_uris" -> (if (mode == "oauth") Json.arr("https://chatgpt.com/connector_platform_oauth_redirect", "https://chatgpt.com/connector/oauth/{callback_id}") else Json.arr()),
          "cimd_client_id" -> (if (registration.contains("cimd")) JsString("https://chatgpt.com/oauth/client.json") else JsNull).as[JsValue],
          "challenge_url" -> challengeUrl.map(JsString.apply).getOrElse(JsNull).as[JsValue],
          "tools" -> tools.size,
        ),
      )
    }

  protected def publishRoutes: Seq[AdminExtensionAdminApiRoute] = Seq(
    route("GET", "/workspaces/:id/servers/:sid/_readiness") {
      withWorkspace(ws => readiness(ws, call.param("sid")).map(ok))
    },
  )
}
