package com.cloud.apim.otoroshi.extensions.aigateway.entities

import otoroshi.api.{GenericResourceAccessApiWithState, Resource, ResourceVersion}
import otoroshi.env.Env
import otoroshi.models.{EntityLocation, EntityLocationSupport}
import otoroshi.next.extensions.AdminExtensionId
import otoroshi.storage.{BasicStore, RedisLike, RedisLikeStore}
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.{AiGatewayExtensionDatastores, AiGatewayExtensionState}
import play.api.libs.json.*

import scala.util.{Failure, Success, Try}
import scala.util.matching.Regex

/**
 * What an MCP App may load and call, as the MCP Apps extension declares it in `_meta.ui.csp`: the hosts it fetches
 * from, the hosts of its scripts, styles, images and fonts, the hosts it frames.
 */
case class McpAppCsp(
  connectDomains: Seq[String] = Seq.empty,
  resourceDomains: Seq[String] = Seq.empty,
  frameDomains: Seq[String] = Seq.empty,
  baseUriDomains: Seq[String] = Seq.empty,
  // ChatGPT only (`openai/widgetCSP`): where `window.openai.openExternal` may send the user
  redirectDomains: Seq[String] = Seq.empty,
) {
  def json: JsValue = McpAppCsp.format.writes(this)
  def isEmpty: Boolean = connectDomains.isEmpty && resourceDomains.isEmpty && frameDomains.isEmpty && baseUriDomains.isEmpty
  // the csp as the OpenAI Apps SDK reads it (`openai/widgetCSP`, snake case)
  def openaiJson: JsObject = Json.obj("connect_domains" -> connectDomains, "resource_domains" -> resourceDomains) ++ JsObject(Seq(
    Option.when(frameDomains.nonEmpty)("frame_domains" -> JsArray(frameDomains.map(JsString.apply))),
    Option.when(redirectDomains.nonEmpty)("redirect_domains" -> JsArray(redirectDomains.map(JsString.apply))),
  ).flatten)
  // the `_meta.ui.csp` of the resource, only what is set
  def metaJson: JsObject = JsObject(Seq(
    Option.when(connectDomains.nonEmpty)("connectDomains" -> JsArray(connectDomains.map(JsString.apply))),
    Option.when(resourceDomains.nonEmpty)("resourceDomains" -> JsArray(resourceDomains.map(JsString.apply))),
    Option.when(frameDomains.nonEmpty)("frameDomains" -> JsArray(frameDomains.map(JsString.apply))),
    Option.when(baseUriDomains.nonEmpty)("baseUriDomains" -> JsArray(baseUriDomains.map(JsString.apply))),
  ).flatten)
}

object McpAppCsp {
  private def domains(json: JsValue, key: String): Seq[String] = (json \ key).asOpt[Seq[String]].getOrElse(Seq.empty).map(_.trim).filter(_.nonEmpty)
  val format = new Format[McpAppCsp] {
    override def writes(o: McpAppCsp): JsValue = Json.obj(
      "connect_domains" -> o.connectDomains,
      "resource_domains" -> o.resourceDomains,
      "frame_domains" -> o.frameDomains,
      "base_uri_domains" -> o.baseUriDomains,
      "redirect_domains" -> o.redirectDomains,
    )
    override def reads(json: JsValue): JsResult[McpAppCsp] = Try {
      McpAppCsp(
        connectDomains = domains(json, "connect_domains"),
        resourceDomains = domains(json, "resource_domains"),
        frameDomains = domains(json, "frame_domains"),
        baseUriDomains = domains(json, "base_uri_domains"),
        redirectDomains = domains(json, "redirect_domains"),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
  }
}

/**
 * An MCP App: the interface a tool shows its result in, in the conversation of the hosts that support MCP Apps
 * (Claude, ChatGPT, VS Code, Goose…). Its files (an html entry, its scripts and styles) are served inlined as one
 * `text/html;profile=mcp-app` resource, `ui://…`, by the servers that bind it to some of their tools.
 */
case class McpApp(
  location: EntityLocation = EntityLocation.default,
  id: String,
  name: String,
  description: String = "",
  tags: Seq[String] = Seq.empty,
  metadata: Map[String, String] = Map.empty,
  uri: String,
  files: Map[String, String] = Map.empty,
  entry: String = "index.html",
  csp: McpAppCsp = McpAppCsp(),
  prefersBorder: Option[Boolean] = None,
  domain: Option[String] = None,
  // what the studio previews the app with: the arguments of a call and its result
  sample: JsObject = Json.obj(),
  // also announced the way the OpenAI Apps SDK (ChatGPT) reads it: the `openai/*` keys of its tools and its resource
  openaiCompat: Boolean = false,
  // ChatGPT only: what it shows while a tool of the app runs, and once it ran (64 characters at most)
  invoking: Option[String] = None,
  invoked: Option[String] = None,
) extends EntityLocationSupport {
  override def internalId: String = id
  override def theName: String = name
  override def theDescription: String = description
  override def theTags: Seq[String] = tags
  override def theMetadata: Map[String, String] = metadata
  override def json: JsValue = McpApp.format.writes(this)

  def mimeType: String = McpApp.MimeType

  // the `_meta.ui` of the resource
  def uiMeta: JsObject = JsObject(Seq(
    Option.when(!csp.isEmpty)("csp" -> csp.metaJson),
    prefersBorder.map(b => "prefersBorder" -> JsBoolean(b)),
    domain.filter(_.nonEmpty).map(d => "domain" -> JsString(d)),
  ).flatten)

  // the `_meta` of the resource: the MCP Apps one, and the keys of the OpenAI Apps SDK for ChatGPT when asked for
  def resourceMeta: JsObject = Json.obj("ui" -> uiMeta) ++ (if (!openaiCompat) Json.obj() else JsObject(Seq(
    Some("openai/widgetCSP" -> csp.openaiJson),
    Option(description).map(_.trim).filter(_.nonEmpty).map(d => "openai/widgetDescription" -> JsString(d)),
    prefersBorder.map(b => "openai/widgetPrefersBorder" -> JsBoolean(b)),
    domain.filter(_.nonEmpty).map(d => "openai/widgetDomain" -> JsString(d)),
  ).flatten))

  // the app as a resource of a `resources/list`
  def listJson: JsObject = Json.obj("uri" -> uri, "name" -> name, "mimeType" -> mimeType, "_meta" -> resourceMeta) ++
    Option(description).filter(_.nonEmpty).map(d => Json.obj("description" -> d)).getOrElse(Json.obj())

  // the app as the contents of a `resources/read`
  def contentsJson: JsObject = Json.obj("uri" -> uri, "mimeType" -> mimeType, "text" -> McpApp.render(this), "_meta" -> resourceMeta)

  // what a tool bound to the app carries in its `_meta`: `ui.resourceUri`, and `ui/resourceUri` for the hosts that
  // read the first drafts of the extension
  def toolMeta: JsObject = Json.obj("ui" -> Json.obj("resourceUri" -> uri), "ui/resourceUri" -> uri) ++
    (if (!openaiCompat) Json.obj() else JsObject(Seq(
      Some("openai/outputTemplate" -> JsString(uri)),
      // the app calls the tools of its server (mcpApp.callTool, window.openai.callTool)
      Some("openai/widgetAccessible" -> JsBoolean(true)),
      invoking.map(_.trim).filter(_.nonEmpty).map(v => "openai/toolInvocation/invoking" -> JsString(v.take(64))),
      invoked.map(_.trim).filter(_.nonEmpty).map(v => "openai/toolInvocation/invoked" -> JsString(v.take(64))),
    ).flatten))
}

object McpApp {

  val MimeType = "text/html;profile=mcp-app"
  val ExtensionId = "io.modelcontextprotocol/ui"

  def validUri(uri: String): Boolean = uri.startsWith("ui://") && uri.length > 5 && !uri.exists(_.isWhitespace)

  // what an app references to talk to its host (`<script src="mcp-app-bridge.js"></script>`)
  val BridgeFile = "mcp-app-bridge.js"

  lazy val bridge: Option[String] = Try {
    val in = getClass.getClassLoader.getResourceAsStream("cloudapim/extensions/ai/mcp-app-bridge.js")
    try new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8) finally in.close()
  }.toOption

  private val StylesheetLink: Regex = """<link\s+[^>]*?href=["']([^"':]+)["'][^>]*>""".r
  private val ScriptSrc: Regex = """<script\s+([^>]*?)src=["']([^"':]+)["']([^>]*)>\s*</script>""".r

  /**
   * The app as one html document: the stylesheets and the scripts its entry references among its own files are put
   * inline (a host renders the resource as it is, it never fetches the other files). An entry missing from the files
   * renders a page saying so.
   */
  def render(app: McpApp): String = {
    // the bridge of the studio is there for every app, unless it has a file of that name
    val files = if (app.files.contains(BridgeFile)) app.files else app.files ++ bridge.map(BridgeFile -> _)
    files.get(app.entry) match {
      case None => s"<!doctype html><html><body><p>The app ${escape(app.name)} has no ${escape(app.entry)} file.</p></body></html>"
      case Some(html) =>
        val withStyles = StylesheetLink.replaceAllIn(html, m => {
          val tag = m.group(0)
          files.get(m.group(1)).filter(_ => tag.contains("stylesheet")) match {
            case Some(css) => Regex.quoteReplacement(s"<style>\n$css\n</style>")
            case None      => Regex.quoteReplacement(tag)
          }
        })
        ScriptSrc.replaceAllIn(withStyles, m => files.get(m.group(2)) match {
          // a script inlined keeps its other attributes (type="module"…), and cannot close its own tag
          case Some(js) => Regex.quoteReplacement(s"<script ${(m.group(1) + m.group(3)).trim}>\n${js.replace("</script", "<\\/script")}\n</script>".replace("<script >", "<script>"))
          case None     => Regex.quoteReplacement(m.group(0))
        })
    }
  }

  private def escape(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

  val format = new Format[McpApp] {
    override def writes(o: McpApp): JsValue = o.location.jsonWithKey ++ Json.obj(
      "id" -> o.id,
      "name" -> o.name,
      "description" -> o.description,
      "metadata" -> o.metadata,
      "tags" -> JsArray(o.tags.map(JsString.apply)),
      "uri" -> o.uri,
      "files" -> o.files,
      "entry" -> o.entry,
      "csp" -> o.csp.json,
      "prefers_border" -> o.prefersBorder.map(JsBoolean.apply).getOrElse(JsNull).as[JsValue],
      "domain" -> o.domain.map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "sample" -> o.sample,
      "openai_compat" -> o.openaiCompat,
      "invoking" -> o.invoking.map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "invoked" -> o.invoked.map(JsString.apply).getOrElse(JsNull).as[JsValue],
    )
    override def reads(json: JsValue): JsResult[McpApp] = Try {
      McpApp(
        location = EntityLocation.readFromKey(json),
        id = (json \ "id").as[String],
        name = (json \ "name").as[String],
        description = (json \ "description").asOpt[String].getOrElse(""),
        metadata = (json \ "metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
        tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty[String]),
        uri = (json \ "uri").as[String],
        files = (json \ "files").asOpt[Map[String, String]].getOrElse(Map.empty),
        entry = (json \ "entry").asOpt[String].filter(_.nonEmpty).getOrElse("index.html"),
        csp = (json \ "csp").asOpt(using McpAppCsp.format).getOrElse(McpAppCsp()),
        prefersBorder = (json \ "prefers_border").asOpt[Boolean],
        domain = (json \ "domain").asOpt[String].filter(_.trim.nonEmpty),
        sample = (json \ "sample").asOpt[JsObject].getOrElse(Json.obj()),
        openaiCompat = (json \ "openai_compat").asOpt[Boolean].getOrElse(false),
        invoking = (json \ "invoking").asOpt[String].map(_.trim).filter(_.nonEmpty),
        invoked = (json \ "invoked").asOpt[String].map(_.trim).filter(_.nonEmpty),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }

  def resource(env: Env, datastores: AiGatewayExtensionDatastores, states: AiGatewayExtensionState): Resource = {
    Resource(
      "McpApp",
      "mcp-apps",
      "mcp-app",
      "ai-gateway.extensions.cloud-apim.com",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[McpApp](
        format = McpApp.format,
        clazz = classOf[McpApp],
        keyf = id => datastores.mcpAppsDataStore.key(id),
        extractIdf = c => datastores.mcpAppsDataStore.extractId(c),
        extractIdJsonf = json => json.select("id").asString,
        idFieldNamef = () => "id",
        tmpl = (_, _, _) => {
          val id = otoroshi.security.IdGenerator.namedId("mcp-app", env)
          McpApp(id = id, name = "MCP App", uri = s"ui://apps/${id}", files = Map("index.html" -> "<!doctype html><html><body></body></html>")).json
        },
        canRead = true,
        canCreate = true,
        canUpdate = true,
        canDelete = true,
        canBulk = true,
        stateAll = () => states.allMcpApps(),
        stateOne = id => states.mcpApp(id),
        stateUpdate = values => states.updateMcpApps(values)
      )
    )
  }
}

trait McpAppsDataStore extends BasicStore[McpApp]

class KvMcpAppsDataStore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env)
  extends McpAppsDataStore
    with RedisLikeStore[McpApp] {
  override def fmt: Format[McpApp] = McpApp.format
  override def redisLike(using env: Env): RedisLike = redisCli
  override def key(id: String): String = s"${_env.storageRoot}:extensions:${extensionId.cleanup}:mcpapps:$id"
  override def extractId(value: McpApp): String = value.id
}
