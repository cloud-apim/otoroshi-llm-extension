package com.cloud.apim.otoroshi.extensions.aigateway.studio

import otoroshi.next.extensions.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.mvc.{Headers, RequestHeader, Result, Results}
import play.api.mvc.request.{RemoteConnection, RequestTarget}

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.Future
import scala.util.Try

/**
 * A server published in the app directory of ChatGPT, and its versions.
 *
 * The submission sheet: what the submission form of the OpenAI dashboard asks (the listing, the links, the review,
 * the justification of the effects of each tool, 5 prompts that should use the app and 3 that should not), checked
 * against the limits OpenAI sets, and exported in the import format of the dashboard
 * (`chatgpt-app-submission.v1.json`).
 *
 * The versions: OpenAI never changes the url of a published app, and keeps the published version in the store while
 * it reviews the next one. The next version is a candidate, a copy of the live server (its functions and apps copied,
 * its sources shared or copied) on an address of its own (`<slug>-review`), which the reviewers test while the live
 * one serves the store. The switch moves the addresses of the live server to the candidate without a gap (both
 * answer for a moment, never neither), keeps the old version on a versioned address (`<slug>-v<n>`) for a grace
 * period, then retires it. The keys of the live server reach the candidate, its alerts follow the addresses. A roll
 * back moves the addresses back while the old version exists. A switch can be planned: the leader runs it at its
 * date, as it retires the old versions once their grace period is over.
 */
trait McpStudioReleases extends McpStudioPublish {

  import AiStudioApiError.*
  import StudioForm.*

  protected val Publications = new Entities(AiGroup, "mcp-publications")
  protected val MetaVersion = "mcp_studio_version"
  // the copies made for a version of a publication (`<publication id>:v<n>`), and what they are a copy of
  protected val MetaCopyFor = "mcp_studio_copy_for"
  protected val MetaCopyOf = "mcp_studio_copy_of"

  override protected def workspaceKinds: Seq[Entities] = super.workspaceKinds :+ Publications

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // the submission sheet
  /////////////////////////////////////////////////////////////////////////////////////////////////

  // the categories of the app directory, as the import format names them
  protected val Categories: Seq[String] = Seq("BUSINESS", "COLLABORATION", "DESIGN", "DEVELOPER_TOOLS", "EDUCATION", "ENTERTAINMENT", "FINANCE", "FOOD", "LIFESTYLE", "NEWS", "PRODUCTIVITY", "SHOPPING", "TRAVEL")
  protected val SubmissionSchema = "https://developers.openai.com/plugins/schemas/chatgpt-app-submission.v1.json"

  // the limits of the submission form (the import schema of OpenAI, and its submission guide)
  private object Limits {
    val DisplayName = 30
    val Subtitle = 30
    val Description = 4000
    val Developer = 80
    val Url = 1024
    val CaseDescription = 4000
    val Positive = 5
    val Negative = 3
  }
  // what is kept of a text, whatever its limit (the form tells when it is too long), and of a list of cases
  private val MaxText = 8000
  private val MaxCases = 20

  private def text(o: JsObject, key: String): JsValue =
    string(o, key).map(_.trim).filter(_.nonEmpty).map(v => JsString(v.take(MaxText))).getOrElse(JsNull)

  private def texts(o: JsObject, keys: String*): JsObject = JsObject(keys.map(k => k -> text(o, k)))

  // a list of names, from an array or a text with commas
  private def names(value: Option[JsValue]): Seq[String] = value match {
    case Some(JsArray(items)) => items.toSeq.collect { case JsString(s) => s }.flatMap(_.split(",")).map(_.trim).filter(_.nonEmpty).distinct
    case Some(JsString(s))    => s.split(",").map(_.trim).filter(_.nonEmpty).distinct.toSeq
    case _                    => Seq.empty
  }

  private def testCaseFrom(value: JsValue): JsObject = value match {
    case o: JsObject =>
      texts(o, "description", "user_prompt", "expected_output", "expected_output_url") ++ Json.obj(
        "tools_triggered" -> names(o.value.get("tools_triggered")),
        "file_attachment_urls" -> names(o.value.get("file_attachment_urls")),
      )
    case _ => throw badRequest("a test case is an object")
  }

  private def casesFrom(form: JsObject, key: String, current: JsObject): JsArray =
    if (!has(form, key)) current.select(key).asOpt[JsArray].getOrElse(Json.arr())
    else form.select(key).asOpt[Seq[JsValue]] match {
      case Some(items) => JsArray(items.take(MaxCases).map(testCaseFrom))
      case None        => throw badRequest(s"'$key' must be an array")
    }

  /** the sheet as the form gives it: a section given replaces the one stored, the others stay */
  protected def sheetFrom(form: JsObject, current: JsObject): JsObject = {
    def section(key: String)(f: JsObject => JsObject): JsObject =
      if (has(form, key)) f(obj(form, key).getOrElse(throw badRequest(s"'$key' must be an object"))) else objOf(current.select(key))
    Json.obj(
      "app" -> section("app") { o =>
        val category = string(o, "category").map(_.trim.toUpperCase).filter(_.nonEmpty)
        category.filterNot(Categories.contains).foreach(c => throw badRequest(s"'$c' is not a category of the app directory (${Categories.mkString(", ")})"))
        texts(o, "display_name", "subtitle", "description", "developer_name") ++ Json.obj("category" -> category.map(JsString.apply).getOrElse(JsNull).as[JsValue])
      },
      "links" -> section("links")(o => texts(o, "website_url", "support_url", "privacy_policy_url", "terms_of_service_url")),
      // never a password: OpenAI takes the credentials of the demo account in its dashboard only
      "review" -> section("review")(o => texts(o, "demo_recording_url", "release_notes", "reviewer_account", "reviewer_instructions", "iframes")),
      "justifications" -> section("justifications") { o =>
        JsObject(o.fields.collect { case (tool, j: JsObject) => tool -> texts(j, "read_only", "open_world", "destructive") }.filter(_._2.fields.exists(_._2 != JsNull)))
      },
      "test_cases" -> casesFrom(form, "test_cases", current),
      "negative_test_cases" -> casesFrom(form, "negative_test_cases", current),
    )
  }

  private def str(o: JsValue, path: String*): Option[String] =
    path.foldLeft(o)((acc, k) => (acc \ k).asOpt[JsValue].getOrElse(JsNull)).asOpt[String].filter(_.trim.nonEmpty)

  private val Annotations = Seq("readOnlyHint" -> "read_only", "openWorldHint" -> "open_world", "destructiveHint" -> "destructive")

  // what the effects of a tool say, as a start for its justifications (the ones a hint alone can not explain are left out)
  private def suggestionsOf(tool: JsObject): JsObject = {
    val a = objOf(tool.select("annotations"))
    JsObject(Seq(
      a.select("readOnlyHint").asOpt[Boolean].filter(identity).map(_ => "read_only" -> JsString("It only reads data: it creates, changes or deletes nothing.")),
      a.select("destructiveHint").asOpt[Boolean].filterNot(identity).map(_ => "destructive" -> JsString("It never deletes or overwrites data of the user.")),
      a.select("openWorldHint").asOpt[Boolean].filterNot(identity).map(_ => "open_world" -> JsString("It only reaches the systems of the publisher, never the open internet or third parties.")),
    ).flatten)
  }

  private def issue(field: String, message: String, severity: String = "error"): JsObject = Json.obj("field" -> field, "severity" -> severity, "message" -> message)

  private def httpsIssue(field: String, value: Option[String], required: Boolean): Option[JsObject] = value match {
    case None if required => Some(issue(field, "Required by OpenAI."))
    case None => None
    case Some(u) if u.length > Limits.Url => Some(issue(field, s"${Limits.Url} characters at most."))
    case Some(u) if !u.startsWith("https://") => Some(issue(field, "An https url."))
    case Some(u) if Try(new java.net.URI(u)).toOption.exists(x => Option(x.getUserInfo).nonEmpty) => Some(issue(field, "No credentials in the url."))
    case Some(u) if Try(new java.net.URI(u).getHost).toOption.flatMap(Option(_)).isEmpty => Some(issue(field, "Not a url."))
    case _ => None
  }

  private def lengthIssue(field: String, value: Option[String], max: Int, required: Boolean = true): Option[JsObject] = value match {
    case None if required => Some(issue(field, "Required."))
    case Some(v) if v.length > max => Some(issue(field, s"$max characters at most (${v.length} now)."))
    case _ => None
  }

  /** what the sheet lacks for the submission, against the tools the server serves now */
  protected def issuesOf(sheet: JsObject, tools: Seq[JsObject], framesOtherSites: Boolean): Seq[JsObject] = {
    val toolNames = tools.flatMap(_.select("name").asOptString)
    val out = Seq.newBuilder[JsObject]
    out ++= lengthIssue("app.display_name", str(sheet, "app", "display_name"), Limits.DisplayName)
    out ++= lengthIssue("app.subtitle", str(sheet, "app", "subtitle"), Limits.Subtitle)
    out ++= lengthIssue("app.description", str(sheet, "app", "description"), Limits.Description)
    out ++= lengthIssue("app.developer_name", str(sheet, "app", "developer_name"), Limits.Developer, required = false)
    if (str(sheet, "app", "category").isEmpty) out += issue("app.category", "Required.")
    Seq("website_url", "support_url", "privacy_policy_url", "terms_of_service_url").foreach(k => out ++= httpsIssue(s"links.$k", str(sheet, "links", k), required = true))
    out ++= httpsIssue("review.demo_recording_url", str(sheet, "review", "demo_recording_url"), required = true)
    if (framesOtherSites && str(sheet, "review", "iframes").isEmpty)
      out += issue("review.iframes", "An app of the server frames other sites: say what each page does, why, and who controls its domain.")
    // the effects of each tool, and why
    tools.foreach { t =>
      val name = t.select("name").asOptString.getOrElse("")
      val a = objOf(t.select("annotations"))
      Annotations.foreach { case (hint, key) =>
        if (a.select(hint).asOpt[Boolean].isEmpty) out += issue(s"tools.$name.$hint", s"$name does not say its $hint: set the effects of the tool on the server.")
        if (str(sheet, "justifications", name, key).isEmpty) out += issue(s"justifications.$name.$key", s"Why $name is${if (a.select(hint).asOpt[Boolean].contains(false)) " not" else ""} ${key.replace('_', ' ')}.")
      }
    }
    // the prompts the reviewers run
    def cases(key: String, min: Int, positive: Boolean): Unit = {
      val items = sheet.select(key).asOpt[Seq[JsObject]].getOrElse(Seq.empty)
      if (items.size < min) out += issue(key, s"$min ${if (positive) "prompts that should use the app" else "prompts that should not"} at least (${items.size} now).")
      items.zipWithIndex.foreach { case (c, i) =>
        val at = s"$key[$i]"
        out ++= lengthIssue(s"$at.description", str(c, "description"), Limits.CaseDescription)
        if (str(c, "user_prompt").isEmpty) out += issue(s"$at.user_prompt", "Required.")
        val triggered = stringsOf(c.select("tools_triggered"))
        if (positive && triggered.isEmpty) out += issue(s"$at.tools_triggered", "The tools the prompt should call.")
        triggered.filterNot(toolNames.contains).foreach(t => out += issue(s"$at.tools_triggered", s"The server serves no tool $t."))
        if (str(c, "expected_output").isEmpty) out += issue(s"$at.expected_output", if (positive) "What the reviewers should get." else "The refusal, the question or the safe answer expected.", "warn")
        out ++= httpsIssue(s"$at.expected_output_url", str(c, "expected_output_url"), required = false)
      }
    }
    cases("test_cases", Limits.Positive, positive = true)
    cases("negative_test_cases", Limits.Negative, positive = false)
    out.result()
  }

  /**
   * The sheet in the import format of the OpenAI dashboard: only what the format accepts (a part that would make the
   * file invalid is left out, the issues say why).
   */
  protected def exportOf(sheet: JsObject, tools: Seq[JsObject]): JsObject = {
    def within(v: Option[String], max: Int) = v.filter(_.length <= max)
    val app = JsObject(Seq(
      within(str(sheet, "app", "display_name"), Limits.DisplayName).map(v => "display_name" -> JsString(v)),
      within(str(sheet, "app", "subtitle"), Limits.Subtitle).map(v => "subtitle" -> JsString(v)),
      within(str(sheet, "app", "description"), Limits.Description).map(v => "description" -> JsString(v)),
      str(sheet, "app", "category").filter(Categories.contains).map(v => "category" -> JsString(v)),
    ).flatten)
    val toolsJson = JsObject(tools.flatMap { t =>
      val name = t.select("name").asOptString.getOrElse("")
      val a = objOf(t.select("annotations"))
      val hints = Annotations.flatMap { case (h, _) => a.select(h).asOpt[Boolean].map(h -> JsBoolean(_)) }
      val justifications = Annotations.flatMap { case (_, k) => str(sheet, "justifications", name, k).map(v => s"${k}_justification" -> JsString(v)) }
      Option.when(hints.size == 3 && justifications.size == 3)(name -> Json.obj("annotations" -> JsObject(hints), "justifications" -> JsObject(justifications)))
    })
    def caseJson(c: JsObject, positive: Boolean): Option[JsObject] = {
      val triggered = stringsOf(c.select("tools_triggered"))
      val description = within(str(c, "description"), if (positive) Limits.CaseDescription else MaxText)
      val prompt = str(c, "user_prompt")
      Option.when(description.isDefined && prompt.isDefined && (!positive || triggered.nonEmpty)) {
        Json.obj(
          "description" -> description.get,
          "user_prompt" -> prompt.get,
          "tools_triggered" -> (if (triggered.isEmpty) JsNull else JsString(triggered.mkString(", "))).as[JsValue],
          "expected_output" -> str(c, "expected_output").map(JsString.apply).getOrElse(JsNull).as[JsValue],
          "expected_output_url" -> str(c, "expected_output_url").map(JsString.apply).getOrElse(JsNull).as[JsValue],
          "file_attachment_urls" -> (if (stringsOf(c.select("file_attachment_urls")).isEmpty) JsNull else JsArray(stringsOf(c.select("file_attachment_urls")).map(JsString.apply))).as[JsValue],
        )
      }
    }
    val positive = sheet.select("test_cases").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap(caseJson(_, positive = true))
    val negative = sheet.select("negative_test_cases").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap(caseJson(_, positive = false))
    Json.obj("$schema" -> SubmissionSchema, "schema_version" -> 1) ++
      (if (app.fields.isEmpty) Json.obj() else Json.obj("app_info" -> app)) ++
      Json.obj("tools" -> toolsJson) ++
      (if (positive.size >= Limits.Positive) Json.obj("test_cases" -> positive) else Json.obj()) ++
      (if (negative.size >= Limits.Negative) Json.obj("negative_test_cases" -> negative) else Json.obj())
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // publications
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private def roleOf(p: JsObject, sid: String): Option[String] =
    if (p.select("live").asOptString.contains(sid)) Some("live")
    else if (p.select("candidate").asOptString.contains(sid)) Some("candidate")
    else if (p.select("previous").asOptString.contains(sid)) Some("previous")
    else None

  protected def publicationOf(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[Option[JsObject]] =
    Publications.list(ws.id).map(_.find(p => roleOf(p, sid).isDefined))

  private def versionOf(server: JsObject): Option[Int] = metaOf(server, MetaVersion).flatMap(_.toIntOption)

  private def withVersion(server: JsObject, version: Int)(using call: AiStudioApiRequest): Future[JsObject] =
    if (versionOf(server).contains(version)) server.vfuture
    else McpVirtualServers.update(server ++ Json.obj("metadata" -> (objOf(server.select("metadata")) ++ Json.obj(MetaVersion -> version.toString))))

  // who did it: the user of the backoffice, else the api key
  private def actor(using call: AiStudioApiRequest): String = call.backOfficeUser(using environment) match {
    case Right(Some(u)) => u.email
    case _              => call.apikey.clientName
  }

  private def entry(kind: String, extra: (String, JsValue)*)(using call: AiStudioApiRequest): JsObject =
    Json.obj("at" -> System.currentTimeMillis(), "kind" -> kind, "by" -> actor) ++ JsObject(extra)

  private def withHistory(p: JsObject, e: JsObject): JsObject =
    p ++ Json.obj("history" -> JsArray((p.select("history").asOpt[Seq[JsObject]].getOrElse(Seq.empty) :+ e).takeRight(50)))

  // the publication of a server, created with it as the live version the first time it is needed
  protected def ensurePublication(ws: Workspace, server: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    val sid = McpVirtualServers.idOf(server)
    publicationOf(ws, sid).flatMap {
      case Some(p) => p.vfuture
      case None =>
        val version = versionOf(server).getOrElse(1)
        for {
          _ <- withVersion(server, version)
          p <- Publications.create(Publications.template() ++ Json.obj(
            "_loc" -> server.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
            "id" -> entityIdOf("mcp-publication"),
            "name" -> server.select("name").asOptString.getOrElse(sid),
            "description" -> "",
            "metadata" -> workspaceMetadata(ws.id, "publication"),
            "live" -> sid,
            "version" -> version,
            "candidate" -> JsNull,
            "previous" -> JsNull,
            "previous_until" -> JsNull,
            "sheet" -> Json.obj(),
            "schedule" -> JsNull,
            "history" -> Json.arr(),
          ))
        } yield p
    }
  }

  private def brief(servers: Seq[JsObject], id: Option[String], entities: Seq[JsObject]): JsValue = id.flatMap(i => servers.find(_.select("id").asOptString.contains(i))) match {
    case None => JsNull
    case Some(s) =>
      val version = entities.find(e => McpVirtualServers.idOf(e) == s.select("id").asString).flatMap(versionOf)
      Json.obj(
        "id" -> s.select("id").asString,
        "name" -> s.select("name").asOptString.getOrElse(""),
        "slug" -> s.select("slug").asOptString.getOrElse(""),
        "url" -> s.select("url").asOptString.getOrElse(""),
        "urls" -> s.select("urls").asOpt[JsArray].getOrElse(Json.arr()).as[JsValue],
        "enabled" -> s.select("enabled").asOptBoolean.getOrElse(true),
        "version" -> version.map(JsNumber(_)).getOrElse(JsNull).as[JsValue],
      )
  }

  // a summary of the publications of a workspace: the servers lists show their part
  protected def publicationSummary(p: JsObject, servers: Seq[JsObject], entities: Seq[JsObject]): JsObject = Json.obj(
    "id" -> Publications.idOf(p),
    "name" -> p.select("name").asOptString.getOrElse(""),
    "version" -> p.select("version").asOpt[Int].getOrElse(1),
    "live" -> brief(servers, p.select("live").asOptString, entities),
    "candidate" -> brief(servers, p.select("candidate").asOptString, entities),
    "previous" -> (brief(servers, p.select("previous").asOptString, entities) match {
      case o: JsObject => o ++ Json.obj("until" -> p.select("previous_until").asOpt[JsValue].getOrElse(JsNull).as[JsValue])
      case other => other
    }),
    "schedule" -> p.select("schedule").asOpt[JsObject].getOrElse(JsNull).as[JsValue],
  )

  private def appsFrameOtherSites(server: JsObject, apps: Seq[JsObject]): Boolean = {
    val bound = objOf(server.select("config")).select("app_bindings").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap(_.select("app_ref").asOptString)
    apps.filter(a => bound.contains(McpApps.idOf(a))).exists(a => a.select("csp").select("frame_domains").asOpt[Seq[String]].exists(_.nonEmpty))
  }

  // the sheet of a server never published yet: what the server already says
  private def defaultSheet(view: JsObject): JsObject = Json.obj(
    "app" -> Json.obj(
      "display_name" -> view.select("name").asOptString.map(_.take(Limits.DisplayName)).map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "description" -> view.select("description").asOptString.filter(_.trim.nonEmpty).map(JsString.apply).getOrElse(JsNull).as[JsValue],
    ),
    "links" -> Json.obj(), "review" -> Json.obj(), "justifications" -> Json.obj(), "test_cases" -> Json.arr(), "negative_test_cases" -> Json.arr(),
  )

  /** the publication of a server as the studio shows it: its versions, its sheet and what the sheet lacks */
  protected def publicationView(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      server   <- workspaceServer(ws, sid)
      pub      <- publicationOf(ws, sid)
      view     <- getServer(ws, sid)
      servers  <- listServers(ws)
      entities <- serversOf(ws.id)
      preview  <- previewServer(server, Json.obj())
      apps     <- McpApps.list(ws.id)
    } yield {
      val tools = preview.select("tools").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
      val stored = pub.map(p => objOf(p.select("sheet"))).filter(_.fields.nonEmpty)
      val sheet = stored.getOrElse(defaultSheet(view))
      val issues = issuesOf(sheet, tools, appsFrameOtherSites(server, apps))
      Json.obj(
        "id" -> pub.map(p => JsString(Publications.idOf(p))).getOrElse(JsNull).as[JsValue],
        "role" -> pub.flatMap(roleOf(_, sid)).map(JsString.apply).getOrElse(JsNull).as[JsValue],
        "server" -> sid,
        "saved" -> stored.isDefined,
        "sheet" -> sheet,
        "issues" -> issues,
        "valid" -> issues.forall(_.select("severity").asString != "error"),
        "tools" -> tools.map(t => Json.obj(
          "name" -> t.select("name").asOptString.getOrElse(""),
          "title" -> t.select("title").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
          "annotations" -> objOf(t.select("annotations")),
          "suggestions" -> suggestionsOf(t),
        )),
        "categories" -> Categories,
        "limits" -> Json.obj("display_name" -> Limits.DisplayName, "subtitle" -> Limits.Subtitle, "description" -> Limits.Description, "developer_name" -> Limits.Developer, "url" -> Limits.Url, "case_description" -> Limits.CaseDescription, "test_cases" -> Limits.Positive, "negative_test_cases" -> Limits.Negative),
        "history" -> JsArray(pub.map(_.select("history").asOpt[Seq[JsObject]].getOrElse(Seq.empty).reverse).getOrElse(Seq.empty)),
      ) ++ pub.map(p => publicationSummary(p, servers, entities) - "id").getOrElse(Json.obj(
        "version" -> versionOf(server).getOrElse(1),
        "live" -> brief(servers, Some(sid), entities),
        "candidate" -> JsNull,
        "previous" -> JsNull,
        "schedule" -> JsNull,
      ))
    }

  // the publication seen from the server the caller looks at, or from its live version once that server left it
  private def viewFrom(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    publicationOf(ws, sid).flatMap {
      case Some(_) => publicationView(ws, sid)
      case None => Publications.list(ws.id).flatMap { pubs =>
        pubs.find(p => p.select("history").asOpt[Seq[JsObject]].getOrElse(Seq.empty).exists(h => Seq("server", "from", "to").exists(k => h.select(k).asOptString.contains(sid)))) match {
          case Some(p) => publicationView(ws, p.select("live").asString)
          case None    => publicationView(ws, sid)
        }
      }
    }

  protected def saveSheet(ws: Workspace, sid: String, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      _      <- writable(ws).vfuture
      server <- workspaceServer(ws, sid)
      pub    <- ensurePublication(ws, server)
      sheet   = sheetFrom(obj(form, "sheet").getOrElse(form), objOf(pub.select("sheet")))
      _      <- Publications.update(pub ++ Json.obj("sheet" -> sheet) ++ string(form, "name").map(_.trim).filter(_.nonEmpty).map(n => Json.obj("name" -> n)).getOrElse(Json.obj()))
      view   <- publicationView(ws, sid)
    } yield view

  protected def exportSheet(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      server  <- workspaceServer(ws, sid)
      pub     <- publicationOf(ws, sid)
      view    <- getServer(ws, sid)
      preview <- previewServer(server, Json.obj())
    } yield exportOf(pub.map(p => objOf(p.select("sheet"))).filter(_.fields.nonEmpty).getOrElse(defaultSheet(view)), preview.select("tools").asOpt[Seq[JsObject]].getOrElse(Seq.empty))

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // the candidate: the next version, a copy of the live one
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private val VersionSuffix = "\\s*·\\s*v\\d+$".r
  private def versionedName(name: String, version: Int): String = s"${VersionSuffix.replaceFirstIn(name, "")} · v$version"

  // ui://widget/board.html -> ui://widget/board-v2.html: hosts cache the template of an app by its uri
  protected def versionedUri(uri: String, version: Int): String = {
    val UriParts = "^(.*?)(-v\\d+)?(\\.[A-Za-z0-9]+)?$".r
    uri match {
      case UriParts(base, _, ext) => s"$base-v$version${Option(ext).getOrElse("")}"
      case _                      => s"$uri-v$version"
    }
  }

  private def reviewSlugOf(slug: String): String = slugify(s"${slug.replaceAll("-v\\d+$", "")}-review")

  private def copyEntity(kind: Entities, entity: JsObject, idKind: String, marker: String, patch: JsObject)(using call: AiStudioApiRequest): Future[JsObject] =
    kind.create(entity ++ Json.obj(
      "id" -> entityIdOf(idKind),
      "metadata" -> (objOf(entity.select("metadata")) ++ Json.obj(MetaCopyFor -> marker, MetaCopyOf -> kind.idOf(entity))),
    ) ++ patch)

  protected def createCandidate(ws: Workspace, sid: String, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    writable(ws)
    val copySources = boolean(form, "copy_sources").getOrElse(false)
    for {
      server   <- workspaceServer(ws, sid)
      pub      <- ensurePublication(ws, server)
      _         = if (pub.select("candidate").asOptString.isDefined) throw conflict("this publication already has a candidate: switch to it or discard it first")
      // a candidate is always a copy of the live version, whichever version it is asked from
      liveView <- getServer(ws, pub.select("live").asString)
      version   = pub.select("version").asOpt[Int].getOrElse(1) + 1
      marker    = s"${Publications.idOf(pub)}:v$version"
      functions <- Functions.list(ws.id)
      apps     <- McpApps.list(ws.id)
      sources  <- McpConnectors.list(ws.id)
      usedFunctions = functions.filter(f => stringsOf(liveView.select("functions")).contains(Functions.idOf(f)))
      boundApps = liveView.select("app_bindings").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap(_.select("app_ref").asOptString)
      usedApps  = apps.filter(a => boundApps.contains(McpApps.idOf(a)) || usedFunctions.exists(f => metaOf(f, MetaFunctionApp).contains(McpApps.idOf(a))))
      sourceIds = liveView.select("sources").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap(_.select("id").asOptString)
      // the code of the server is copied: changing it for the next version never changes the live one
      appCopies <- usedApps.foldLeft(Future.successful(Map.empty[String, String])) { (acc, a) =>
        acc.flatMap(m => copyEntity(McpApps, a, "mcp-app", marker, Json.obj(
          "name" -> versionedName(a.select("name").asOptString.getOrElse(""), version),
          "uri" -> versionedUri(a.select("uri").asOptString.getOrElse(""), version),
        )).map(c => m + (McpApps.idOf(a) -> McpApps.idOf(c))))
      }
      fnCopies <- usedFunctions.foldLeft(Future.successful(Map.empty[String, String])) { (acc, f) =>
        val app = metaOf(f, MetaFunctionApp).flatMap(appCopies.get)
        acc.flatMap(m => copyEntity(Functions, f, "tool-function", marker, app.map(a => Json.obj("metadata" -> (objOf(f.select("metadata")) ++ Json.obj(MetaCopyFor -> marker, MetaCopyOf -> Functions.idOf(f), MetaFunctionApp -> a)))).getOrElse(Json.obj()))
          .map(c => m + (Functions.idOf(f) -> Functions.idOf(c))))
      }
      // the prompts it serves too: a prompt changed for the next version never changes the live one
      prompts   <- Prompts.list(ws.id)
      templates <- PromptTemplates.list(ws.id)
      served     = liveView.select("prompts").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
      promptCopies <- prompts.filter(p => served.exists(_.select("prompt_ref").asOptString.contains(Prompts.idOf(p)))).foldLeft(Future.successful(Map.empty[String, String])) { (acc, p) =>
        acc.flatMap(m => copyEntity(Prompts, p, "prompt", marker, Json.obj()).map(c => m + (Prompts.idOf(p) -> Prompts.idOf(c))))
      }
      templateCopies <- templates.filter(t => served.exists(_.select("template_ref").asOptString.contains(PromptTemplates.idOf(t)))).foldLeft(Future.successful(Map.empty[String, String])) { (acc, t) =>
        acc.flatMap(m => copyEntity(PromptTemplates, t, "prompt-template", marker, Json.obj()).map(c => m + (PromptTemplates.idOf(t) -> PromptTemplates.idOf(c))))
      }
      srcCopies <- if (!copySources) Future.successful(Map.empty[String, String]) else sources.filter(s => sourceIds.contains(McpConnectors.idOf(s))).foldLeft(Future.successful(Map.empty[String, String])) { (acc, s) =>
        acc.flatMap(m => copyEntity(McpConnectors, s, "mcp-connector", marker, Json.obj("name" -> versionedName(s.select("name").asOptString.getOrElse(""), version))).map(c => m + (McpConnectors.idOf(s) -> McpConnectors.idOf(c))))
      }
      auth      = objOf(liveView.select("auth"))
      candidateForm = Json.obj(
        "name" -> versionedName(liveView.select("name").asOptString.getOrElse(""), version),
        "description" -> liveView.select("description").asOptString.getOrElse(""),
        "enabled" -> true,
        "slug" -> reviewSlugOf(liveView.select("slug").asString),
        "auth" -> Json.obj(
          "mode" -> auth.select("mode").asOptString.getOrElse("apikey"),
          "identity_provider" -> auth.select("identity_provider").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
          "validate_audience" -> auth.select("validate_audience").asOptBoolean.getOrElse(false),
          "opaque_token" -> auth.select("opaque_token").asOptBoolean.getOrElse(false),
          "use_introspection" -> auth.select("use_introspection").asOptBoolean.getOrElse(false),
          "public_tools" -> auth.select("public_tools").asOpt[JsArray].getOrElse(Json.arr()).as[JsValue],
        ),
        "protocol_version" -> liveView.select("protocol_version").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
        "instructions" -> liveView.select("instructions").asOptString.getOrElse(""),
        "sources" -> JsArray(liveView.select("sources").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map(s => s ++ Json.obj("id" -> srcCopies.getOrElse(s.select("id").asString, s.select("id").asString)))),
        "functions" -> stringsOf(liveView.select("functions")).map(f => fnCopies.getOrElse(f, f)),
        "app_bindings" -> JsArray(liveView.select("app_bindings").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map(b => b ++ Json.obj("app_ref" -> appCopies.getOrElse(b.select("app_ref").asString, b.select("app_ref").asString)))),
        "domains" -> Json.arr(),
        "openai_challenge" -> liveView.select("openai_challenge").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
        "prompts" -> JsArray(served.map { p =>
          p ++ JsObject(Seq(
            p.select("prompt_ref").asOptString.flatMap(promptCopies.get).map(r => "prompt_ref" -> JsString(r)),
            p.select("template_ref").asOptString.flatMap(templateCopies.get).map(r => "template_ref" -> JsString(r)),
          ).flatten)
        }),
      ) ++ JsObject(Seq("expose_as_meta", "meta_semantic_search", "structured_results", "resources_passthrough", "tool_scopes", "tool_rate_limits", "tool_cache_ttls", "zero_trust", "resources", "resource_fetch_allowed_hosts", "overlays", "capture_payloads", "audit_http_request", "chatgpt_compat", "allowed_ip_addresses", "blocked_ip_addresses", "protection")
        .flatMap(k => liveView.select(k).asOpt[JsValue].map(k -> _)))
      // what was set from the console comes with it: the settings of the server, the plugins of its route
      liveServer <- workspaceServer(ws, liveView.select("id").asString)
      created  <- saveServer(ws, candidateForm, None, like = Some(liveServer))
      cid       = created.select("id").asString
      _        <- workspaceServer(ws, cid).flatMap(withVersion(_, version))
      _        <- authorizeLikeLive(ws, liveView.select("route_id").asString, created.select("route_id").asString)
      fresh    <- Publications.get(Publications.idOf(pub)).map(_.getOrElse(pub))
      _        <- Publications.update(withHistory(fresh ++ Json.obj("candidate" -> cid), entry("candidate", "server" -> JsString(cid), "version" -> JsNumber(version),
        "copies" -> Json.obj("functions" -> fnCopies.size, "apps" -> appCopies.size, "sources" -> srcCopies.size, "prompts" -> (promptCopies.size + templateCopies.size)))))
      view     <- viewFrom(ws, sid)
    } yield view
  }

  // the keys that reach a route reach another one too
  private def authorizeLikeLive(ws: Workspace, fromRoute: String, toRoute: String)(using call: AiStudioApiRequest): Future[Unit] =
    Apikeys.list(ws.id).flatMap { keys =>
      sequentially(keys.filter(k => authorizedRoutesOf(k).contains(fromRoute) && !authorizedRoutesOf(k).contains(toRoute))) { k =>
        Apikeys.update(k ++ Json.obj("authorizations" -> JsArray(authorizationsOf(k) :+ Json.obj("kind" -> "route", "id" -> toRoute))))
      }
    }

  // the copies made for a version, once no server uses them any more
  private def deleteUnusedCopies(ws: Workspace, marker: String)(using call: AiStudioApiRequest): Future[Int] =
    for {
      servers   <- serversOf(ws.id)
      functions <- Functions.list(ws.id)
      apps      <- McpApps.list(ws.id)
      sources   <- McpConnectors.list(ws.id)
      configs    = servers.map(s => objOf(s.select("config")))
      usedFns    = configs.flatMap(c => stringsOf(c.select("refs"))).toSet
      usedSrcs   = configs.flatMap(c => stringsOf(c.select("mcp_refs"))).toSet
      usedApps   = configs.flatMap(c => c.select("app_bindings").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap(_.select("app_ref").asOptString)).toSet
      fns        = functions.filter(f => metaOf(f, MetaCopyFor).contains(marker) && !usedFns.contains(Functions.idOf(f)))
      appsGone   = apps.filter(a => metaOf(a, MetaCopyFor).contains(marker) && !usedApps.contains(McpApps.idOf(a)) && !functions.filterNot(fns.contains).exists(f => metaOf(f, MetaFunctionApp).contains(McpApps.idOf(a))))
      srcs       = sources.filter(s => metaOf(s, MetaCopyFor).contains(marker) && !usedSrcs.contains(McpConnectors.idOf(s)))
      prompts   <- Prompts.list(ws.id)
      templates <- PromptTemplates.list(ws.id)
      served     = configs.flatMap(c => c.select("prompts").asOpt[Seq[JsObject]].getOrElse(Seq.empty))
      promptsGone = prompts.filter(p => metaOf(p, MetaCopyFor).contains(marker) && !served.exists(_.select("prompt_ref").asOptString.contains(Prompts.idOf(p))))
      templatesGone = templates.filter(t => metaOf(t, MetaCopyFor).contains(marker) && !served.exists(_.select("template_ref").asOptString.contains(PromptTemplates.idOf(t))))
      _         <- sequentially(fns)(f => Functions.delete(Functions.idOf(f)))
      _         <- sequentially(appsGone)(a => McpApps.delete(McpApps.idOf(a)))
      _         <- sequentially(srcs)(s => McpConnectors.delete(McpConnectors.idOf(s)))
      _         <- sequentially(promptsGone)(p => Prompts.delete(Prompts.idOf(p)))
      _         <- sequentially(templatesGone)(t => PromptTemplates.delete(PromptTemplates.idOf(t)))
    } yield fns.size + appsGone.size + srcs.size + promptsGone.size + templatesGone.size

  protected def discardCandidate(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      _   <- writable(ws).vfuture
      pub <- publicationOf(ws, sid).map(_.getOrElse(throw notFound("this server is not published")))
      cid  = pub.select("candidate").asOptString.getOrElse(throw notFound("this publication has no candidate"))
      candidate <- workspaceServer(ws, cid)
      marker = s"${Publications.idOf(pub)}:v${versionOf(candidate).getOrElse(pub.select("version").asOpt[Int].getOrElse(1) + 1)}"
      _   <- Publications.update(withHistory(pub ++ Json.obj("candidate" -> JsNull), entry("discard", "server" -> JsString(cid), "name" -> JsString(candidate.select("name").asOptString.getOrElse(cid)))))
      _   <- super.deleteServer(ws, cid)
      _   <- deleteUnusedCopies(ws, marker)
      view <- viewFrom(ws, sid)
    } yield view

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // what changes between two versions
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private def toolsOf(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[Seq[JsObject]] =
    workspaceServer(ws, sid).flatMap(s => previewServer(s, Json.obj())).map(_.select("tools").asOpt[Seq[JsObject]].getOrElse(Seq.empty))

  protected def diffOfTools(before: Seq[JsObject], after: Seq[JsObject]): JsObject = {
    def byName(ts: Seq[JsObject]) = ts.map(t => t.select("name").asOptString.getOrElse("") -> t).toMap
    val (b, a) = (byName(before), byName(after))
    val fields = Seq("title", "description", "inputSchema", "outputSchema", "annotations", "_meta")
    val changed = a.keys.toSeq.filter(b.contains).sorted.flatMap { name =>
      val diff = fields.filter(f => a(name).select(f).asOpt[JsValue] != b(name).select(f).asOpt[JsValue])
      Option.when(diff.nonEmpty)(Json.obj("name" -> name, "fields" -> diff))
    }
    Json.obj(
      // OpenAI holds the new tools of a published app until it approves them
      "added" -> a.keys.toSeq.filterNot(b.contains).sorted,
      "removed" -> b.keys.toSeq.filterNot(a.contains).sorted,
      "changed" -> changed,
    )
  }

  // the plugins added from the console: the ones of a route another one does not have (`missing`), or has with other
  // settings (`changed`), and the ones only the other one has (`added`). A plugin turned off counts as not there
  private def diffOfPlugins(before: Option[JsObject], after: Option[JsObject]): JsObject = {
    def on(route: Option[JsObject]): Seq[JsObject] = route.toSeq.flatMap(addedPluginsOf).filter(_.select("enabled").asOptBoolean.getOrElse(true)).map(_ - "plugin_index" - "debug")
    def names(plugins: Seq[JsObject]): Seq[String] = plugins.flatMap(_.select("plugin").asOptString).distinct
    val (b, a) = (on(before), on(after))
    val (lost, extra) = (b.diff(a), a.diff(b))
    val (changed, missing) = names(lost).partition(names(extra).contains)
    Json.obj("missing" -> missing, "changed" -> changed, "added" -> names(extra).filterNot(changed.contains))
  }

  private def pluginsBetween(ws: Workspace, fromId: String, toId: String)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      from <- workspaceServer(ws, fromId).flatMap(routeOf)
      to   <- workspaceServer(ws, toId).flatMap(routeOf)
    } yield diffOfPlugins(from, to)

  // the plugins of the live route have to be on the one that takes its place
  private def pluginsCheck(diff: JsObject): Option[JsObject] = {
    val names = (stringsOf(diff.select("missing")) ++ stringsOf(diff.select("changed"))).map(_.split('.').last)
    Option.when(names.nonEmpty)(check("route_plugins", "Plugins of the route", "fail",
      s"The route of the live version has plugins the next one does not have, or not with the same settings: ${names.mkString(", ")}.",
      Some("Add them to the route of the next version, or prepare it again."), names))
  }

  protected def diffView(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      pub    <- publicationOf(ws, sid).map(_.getOrElse(throw notFound("this server is not published")))
      cid     = pub.select("candidate").asOptString.getOrElse(throw notFound("this publication has no candidate"))
      before <- toolsOf(ws, pub.select("live").asString)
      after  <- toolsOf(ws, cid)
      plugins <- pluginsBetween(ws, pub.select("live").asString, cid)
    } yield diffOfTools(before, after) ++ Json.obj("plugins" -> plugins, "live" -> pub.select("live").asString, "candidate" -> cid)

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // the switch
  /////////////////////////////////////////////////////////////////////////////////////////////////

  /**
   * The addresses of `fromId` move to `toId`: the main one (its slug) and its other hosts. `toId` answers on them
   * first (both servers do for a moment), then `fromId` leaves them for `fromSlug`, then `toId` takes the slug and
   * drops its own address. A step that fails puts the earlier ones back.
   */
  private def moveAddresses(ws: Workspace, fromId: String, toId: String, fromSlug: String)(using call: AiStudioApiRequest): Future[Unit] = {
    val config = McpStudioConfig.current(environment)
    for {
      fromView <- getServer(ws, fromId)
      toView   <- getServer(ws, toId)
      storeSlug = fromView.select("slug").asString
      storeExtra = stringsOf(fromView.select("domains"))
      toExtra   = stringsOf(toView.select("domains"))
      exposure  = exposureOf(storeSlug, config)
      shared    = if (exposure.ownHost) (exposure.host +: storeExtra).distinct else Seq.empty
      _ <- if (shared.isEmpty) ().vfuture else workspaceServer(ws, toId).flatMap(e => saveServer(ws, Json.obj("domains" -> (toExtra ++ shared).distinct), Some(e), sharedHosts = shared)).map(_ => ())
      undoShared = () => if (shared.isEmpty) ().vfuture else workspaceServer(ws, toId).flatMap(e => saveServer(ws, Json.obj("domains" -> toExtra), Some(e))).map(_ => ()).recover { case _ => () }
      _ <- workspaceServer(ws, fromId).flatMap(e => saveServer(ws, Json.obj("slug" -> fromSlug, "domains" -> Json.arr()), Some(e))).map(_ => ())
        .recoverWith { case e: Throwable => undoShared().flatMap(_ => Future.failed(e)) }
      _ <- workspaceServer(ws, toId).flatMap(e => saveServer(ws, Json.obj("slug" -> storeSlug, "domains" -> storeExtra), Some(e))).map(_ => ())
        .recoverWith { case e: Throwable =>
          undoShared()
            .flatMap(_ => workspaceServer(ws, fromId).flatMap(f => saveServer(ws, Json.obj("slug" -> storeSlug, "domains" -> storeExtra), Some(f))).map(_ => ()).recover { case _ => () })
            .flatMap(_ => Future.failed(e))
        }
    } yield ()
  }

  // the alerts watching a server watch another one
  private def moveAlerts(ws: Workspace, fromId: String, toId: String)(using call: AiStudioApiRequest): Future[Unit] =
    for {
      alerts <- UserAlerts.list(ws.id)
      moved   = alerts.filter(a => metaOf(a, MetaServer).contains(fromId))
      _      <- sequentially(moved)(a => UserAlerts.update(a ++ Json.obj("metadata" -> (objOf(a.select("metadata")) ++ Json.obj(MetaServer -> toId)))))
      _      <- if (moved.isEmpty) ().vfuture else afterServersChanged(ws)
    } yield ()

  private def freeSlug(wanted: String, servers: Seq[JsObject], except: String): String =
    if (!servers.exists(s => metaOf(s, MetaSlug).contains(wanted) && McpVirtualServers.idOf(s) != except)) wanted
    else slugify(s"$wanted-${randomId(4).toLowerCase}")

  private val DefaultGraceHours = 72

  /**
   * The candidate takes the place of the live version: run now, or planned (`at`, in the future). Refused while the
   * candidate has a blocking check of the app directory, or lacks a plugin of the live route, unless `force`.
   */
  protected def switchVersions(ws: Workspace, sid: String, form: JsObject)(using call: AiStudioApiRequest): Future[Either[JsObject, JsObject]] = {
    writable(ws)
    val graceHours = number(form, "grace_hours").map(_.toInt).filter(h => h >= 0 && h <= 24 * 90).getOrElse(DefaultGraceHours)
    val force = boolean(form, "force").getOrElse(false)
    val at = form.select("at").asOpt[Long].filter(_ > System.currentTimeMillis() + 30000L)
    for {
      pub <- publicationOf(ws, sid).map(_.getOrElse(throw notFound("this server is not published")))
      cid  = pub.select("candidate").asOptString.getOrElse(throw notFound("this publication has no candidate to switch to"))
      result <- at match {
        case Some(when) =>
          Publications.update(withHistory(pub ++ Json.obj("schedule" -> Json.obj("at" -> when, "grace_hours" -> graceHours, "force" -> force, "by" -> actor, "scheduled_at" -> System.currentTimeMillis())),
            entry("schedule", "planned_for" -> JsNumber(when), "server" -> JsString(cid)))).flatMap(_ => publicationView(ws, sid)).map(Right(_))
        case None => runSwitch(ws, pub, graceHours, force).flatMap {
          case Right(_) => viewFrom(ws, sid).map(Right(_))
          case left => left.vfuture
        }
      }
    } yield result
  }

  private def runSwitch(ws: Workspace, pub0: JsObject, graceHours: Int, force: Boolean)(using call: AiStudioApiRequest): Future[Either[JsObject, JsObject]] = {
    val liveId = pub0.select("live").asString
    val cid = pub0.select("candidate").asString
    readiness(ws, cid).flatMap(checks => pluginsBetween(ws, liveId, cid).map((checks, _))).flatMap { case (checks, plugins) =>
      val blocking = checks.select("checks").asOpt[Seq[JsObject]].getOrElse(Seq.empty).filter(_.select("status").asOptString.contains("fail")) ++ pluginsCheck(plugins)
      if (blocking.nonEmpty && !force) Future.successful(Left(Json.obj(
        "error" -> "not_ready",
        "error_description" -> s"the candidate has ${blocking.size} blocking check(s): fix them, or switch anyway",
        "checks" -> blocking,
      )))
      else for {
        // the version the last switch replaced goes first: there is one previous version at most
        pub     <- pub0.select("previous").asOptString match {
          case Some(_) => retirePrevious(ws, pub0, "replaced by a newer switch").map(_.getOrElse(pub0))
          case None    => pub0.vfuture
        }
        live    <- workspaceServer(ws, liveId)
        cand    <- workspaceServer(ws, cid)
        servers <- serversOf(ws.id)
        diff    <- for { b <- toolsOf(ws, liveId); a <- toolsOf(ws, cid) } yield diffOfTools(b, a)
        liveVersion = versionOf(live).getOrElse(pub.select("version").asOpt[Int].getOrElse(1))
        storeSlug = metaOf(live, MetaSlug).getOrElse("")
        _       <- moveAddresses(ws, liveId, cid, freeSlug(slugify(s"$storeSlug-v$liveVersion"), servers, liveId))
        _       <- moveAlerts(ws, liveId, cid)
        _       <- authorizeLikeLive(ws, metaOf(live, MetaRoute).getOrElse(routeIdOfServer(liveId)), metaOf(cand, MetaRoute).getOrElse(routeIdOfServer(cid)))
        fresh   <- Publications.get(Publications.idOf(pub)).map(_.getOrElse(pub))
        version  = versionOf(cand).getOrElse(liveVersion + 1)
        _       <- Publications.update(withHistory(fresh ++ Json.obj(
          "live" -> cid,
          "version" -> version,
          "candidate" -> JsNull,
          "previous" -> liveId,
          "previous_until" -> (System.currentTimeMillis() + graceHours * 3600000L),
          "schedule" -> JsNull,
        ), entry("switch", "from" -> JsString(liveId), "to" -> JsString(cid), "version" -> JsNumber(version), "forced" -> JsBoolean(blocking.nonEmpty), "tools" -> diff, "plugins" -> plugins)))
        view    <- publicationView(ws, cid)
      } yield Right(view)
    }
  }

  /** the previous version takes its addresses back; the version it replaced becomes the candidate again */
  protected def rollback(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[JsObject] = {
    writable(ws)
    for {
      pub     <- publicationOf(ws, sid).map(_.getOrElse(throw notFound("this server is not published")))
      prevId   = pub.select("previous").asOptString.getOrElse(throw conflict("there is no previous version to roll back to: it was retired"))
      _        = if (pub.select("candidate").asOptString.isDefined) throw conflict("discard the candidate first: the version rolled back becomes the candidate")
      liveId   = pub.select("live").asString
      live    <- workspaceServer(ws, liveId)
      prev    <- workspaceServer(ws, prevId)
      servers <- serversOf(ws.id)
      plugins <- pluginsBetween(ws, liveId, prevId)
      _       <- if (prev.select("enabled").asOptBoolean.contains(false)) saveServer(ws, Json.obj("enabled" -> true), Some(prev)).map(_ => ()) else ().vfuture
      _       <- moveAddresses(ws, liveId, prevId, freeSlug(reviewSlugOf(metaOf(live, MetaSlug).getOrElse("")), servers, liveId))
      _       <- moveAlerts(ws, liveId, prevId)
      version  = versionOf(prev).getOrElse(math.max(1, pub.select("version").asOpt[Int].getOrElse(2) - 1))
      fresh   <- Publications.get(Publications.idOf(pub)).map(_.getOrElse(pub))
      _       <- Publications.update(withHistory(fresh ++ Json.obj(
        "live" -> prevId,
        "version" -> version,
        "candidate" -> liveId,
        "previous" -> JsNull,
        "previous_until" -> JsNull,
        "schedule" -> JsNull,
      ), entry("rollback", "from" -> JsString(liveId), "to" -> JsString(prevId), "version" -> JsNumber(version), "plugins" -> plugins)))
      view    <- viewFrom(ws, sid)
    } yield view
  }

  /** the previous version goes: its server, its route, and the copies made for it that nothing uses any more */
  protected def retirePrevious(ws: Workspace, pub: JsObject, reason: String)(using call: AiStudioApiRequest): Future[Option[JsObject]] =
    pub.select("previous").asOptString match {
      case None => Future.successful(None)
      case Some(prevId) =>
        for {
          prev    <- workspaceServer(ws, prevId).map(Option(_)).recover { case _ => None }
          marker   = s"${Publications.idOf(pub)}:v${prev.flatMap(versionOf).getOrElse(0)}"
          updated  = withHistory(pub ++ Json.obj("previous" -> JsNull, "previous_until" -> JsNull),
            entry("retire", "server" -> JsString(prevId), "name" -> JsString(prev.flatMap(_.select("name").asOptString).getOrElse(prevId)), "reason" -> JsString(reason)))
          saved   <- Publications.update(updated)
          _       <- if (prev.isDefined) super.deleteServer(ws, prevId) else ().vfuture
          _       <- deleteUnusedCopies(ws, marker)
        } yield Some(saved)
    }

  protected def unschedule(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      _   <- writable(ws).vfuture
      pub <- publicationOf(ws, sid).map(_.getOrElse(throw notFound("this server is not published")))
      _   <- if (pub.select("schedule").asOpt[JsObject].isEmpty) ().vfuture else Publications.update(withHistory(pub ++ Json.obj("schedule" -> JsNull), entry("unschedule")))
      view <- publicationView(ws, sid)
    } yield view

  // a server of a publication goes: a candidate or a previous version leaves it, the live one only when alone
  override protected def deleteServer(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[Unit] =
    publicationOf(ws, sid).flatMap {
      case None => super.deleteServer(ws, sid)
      case Some(p) => roleOf(p, sid) match {
        case Some("live") if p.select("candidate").asOptString.isDefined || p.select("previous").asOptString.isDefined =>
          Future.failed(conflict("this server is the live version of a publication with other versions: discard or retire them first"))
        case Some("live") => super.deleteServer(ws, sid).flatMap(_ => Publications.delete(Publications.idOf(p)))
        case Some(role) => super.deleteServer(ws, sid).flatMap(_ => Publications.update(withHistory(p ++ Json.obj(role -> JsNull) ++ (if (role == "previous") Json.obj("previous_until" -> JsNull) else Json.obj()), entry("removed", "server" -> JsString(sid), "role" -> JsString(role)))).map(_ => ()))
        case None => super.deleteServer(ws, sid)
      }
    }

  protected def listPublications(ws: Workspace)(using call: AiStudioApiRequest): Future[Seq[JsObject]] =
    for {
      pubs     <- Publications.list(ws.id)
      servers  <- listServers(ws)
      entities <- serversOf(ws.id)
    } yield pubs.map(p => publicationSummary(p, servers, entities))

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // what the leader runs: the planned switches, the retirements
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private val running = new AtomicBoolean(false)

  // a call of the gateway itself, with the rights of its backoffice key: what a planned operation runs as
  private final class SystemRequest(tenant: String) extends RequestHeader {
    override def connection: RemoteConnection = RemoteConnection("127.0.0.1", secure = false, clientCertificateChain = None)
    override def method: String = "POST"
    override def target: RequestTarget = RequestTarget(s"$apiPath/_releases", s"$apiPath/_releases", Map.empty)
    override def version: String = "HTTP/1.1"
    override def headers: Headers = Headers("Otoroshi-Tenant" -> tenant)
    override def attrs: play.api.libs.typedmap.TypedMap = play.api.libs.typedmap.TypedMap.empty
  }

  private def systemCall(tenant: String): AiStudioApiRequest = {
    val route = AdminExtensionAdminApiRoute("POST", s"$apiPath/_releases", wantsBody = false, handle = (_, _, _, _) => Future.successful(Results.NoContent))
    val ctx = new AdminExtensionRouterContext[AdminExtensionAdminApiRoute](new org.bigtesting.routd.Route(s"POST$apiPath/_releases"), route, "POST", s"$apiPath/_releases", s"POST$apiPath/_releases")
    AiStudioApiRequest(ctx, new SystemRequest(tenant), environment.backOfficeApiKey, JsNull)
  }

  /** the switches whose date has come, and the previous versions whose grace period is over */
  def runDue(): Future[Unit] =
    if (!running.compareAndSet(false, true)) ().vfuture
    else {
      val now = System.currentTimeMillis()
      Publications.everything().flatMap { pubs =>
        sequentially(pubs) { p =>
          val wsId = metaOf(p, MetaWorkspace).getOrElse("")
          val tenant = p.select("_loc").select("tenant").asOptString.getOrElse("default")
          given AiStudioApiRequest = systemCall(tenant)
          val due = p.select("schedule").select("at").asOpt[Long].exists(_ <= now) && p.select("candidate").asOptString.isDefined
          val over = p.select("previous_until").asOpt[Long].exists(_ <= now)
          if (!due && !over) ().vfuture
          else workspace(wsId).flatMap { ws =>
            val retired = if (over && !due) retirePrevious(ws, p, "the grace period is over").map(_ => ()) else ().vfuture
            retired.flatMap { _ =>
              if (!due) ().vfuture
              else {
                val s = objOf(p.select("schedule"))
                runSwitch(ws, p, s.select("grace_hours").asOpt[Int].getOrElse(DefaultGraceHours), s.select("force").asOptBoolean.getOrElse(false)).flatMap {
                  case Right(_) => ().vfuture
                  case Left(err) =>
                    // a planned switch the candidate is not ready for waits for someone
                    Publications.get(Publications.idOf(p)).flatMap {
                      case Some(fresh) => Publications.update(withHistory(fresh ++ Json.obj("schedule" -> JsNull), Json.obj("at" -> System.currentTimeMillis(), "kind" -> "switch_failed", "by" -> s.select("by").asOptString.getOrElse("planned"), "reason" -> err.select("error_description").asOptString.getOrElse("not ready"))))
                      case None => ().vfuture
                    }.map(_ => ())
                }
              }
            }
          }.recover { case e: Throwable => logger.warn(s"the planned operations of the publication ${Publications.idOf(p)} failed: ${e.getMessage}") }
        }
      }.andThen { case _ => running.set(false) }
    }

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // routes
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private def result(e: Either[JsObject, JsObject]): Result = e match {
    case Right(v) => ok(v)
    case Left(err) => Results.Conflict(err)
  }

  protected def releaseRoutes: Seq[AdminExtensionAdminApiRoute] = Seq(
    route("GET", "/workspaces/:id/publications") {
      withWorkspace(ws => listPublications(ws).map(l => ok(JsArray(l))))
    },
    route("GET", "/workspaces/:id/servers/:sid/publication") {
      withWorkspace(ws => publicationView(ws, call.param("sid")).map(ok))
    },
    route("PUT", "/workspaces/:id/servers/:sid/publication", wantsBody = true) {
      withWorkspace(ws => saveSheet(ws, call.param("sid"), call.form).map(ok))
    },
    route("GET", "/workspaces/:id/servers/:sid/publication/_export") {
      withWorkspace(ws => exportSheet(ws, call.param("sid")).map(ok))
    },
    route("POST", "/workspaces/:id/servers/:sid/publication/_candidate", wantsBody = true) {
      withWorkspace(ws => createCandidate(ws, call.param("sid"), call.form).map(v => Results.Created(v)))
    },
    route("DELETE", "/workspaces/:id/servers/:sid/publication/_candidate") {
      withWorkspace(ws => discardCandidate(ws, call.param("sid")).map(ok))
    },
    route("GET", "/workspaces/:id/servers/:sid/publication/_diff") {
      withWorkspace(ws => diffView(ws, call.param("sid")).map(ok))
    },
    route("POST", "/workspaces/:id/servers/:sid/publication/_switch", wantsBody = true) {
      withWorkspace(ws => switchVersions(ws, call.param("sid"), call.form).map(result))
    },
    route("DELETE", "/workspaces/:id/servers/:sid/publication/_schedule") {
      withWorkspace(ws => unschedule(ws, call.param("sid")).map(ok))
    },
    route("POST", "/workspaces/:id/servers/:sid/publication/_rollback", wantsBody = true) {
      withWorkspace(ws => rollback(ws, call.param("sid")).map(ok))
    },
    route("POST", "/workspaces/:id/servers/:sid/publication/_retire", wantsBody = true) {
      withWorkspace { ws =>
        writable(ws)
        publicationOf(ws, call.param("sid")).flatMap {
          case None => Future.failed(notFound("this server is not published"))
          case Some(p) if p.select("previous").asOptString.isEmpty => Future.failed(notFound("there is no previous version to retire"))
          case Some(p) => retirePrevious(ws, p, "retired by hand").flatMap(_ => viewFrom(ws, call.param("sid"))).map(ok)
        }
      }
    },
  )
}
