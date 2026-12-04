package com.cloud.apim.otoroshi.extensions.aigateway.studio

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.models.BackOfficeUser
import otoroshi.next.extensions.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import play.api.mvc.{RequestHeader, Result, Results}

import scala.concurrent.{ExecutionContext, Future}

/**
 * Global configuration of MCP Studio, edited from the Otoroshi danger zone and stored in
 * `globalConfig.extensions.cloud-apim_extensions_LlmExtension.mcpstudio`.
 */
case class McpStudioConfig(raw: JsObject) {
  def enabled: Boolean = raw.select("enabled").asOptBoolean.getOrElse(true)
  def domain(env: Env): String = raw.select("domain").asOptString.map(_.trim).filter(_.nonEmpty).getOrElse(env.domain)
  def exposure: String = raw.select("exposure").asOptString.filter(v => v == "subdomain" || v == "path").getOrElse("subdomain")
  def publicScheme(env: Env): String = raw.select("public_scheme").asOptString.filter(_.nonEmpty).getOrElse(env.exposedRootScheme)
  def publicPort(env: Env): String = raw.select("public_port").asOpt[JsValue] match {
    case Some(JsNumber(v)) if v.toInt == 80 || v.toInt == 443 => ""
    case Some(JsNumber(v))                                    => s":${v.toInt}"
    case Some(JsString(v)) if v.trim.nonEmpty                 => if (v.trim.startsWith(":")) v.trim else s":${v.trim}"
    case _                                                    => env.bestExposedPort
  }
  def quota(name: String): Long = raw.select(name).asOpt[Long].getOrElse(10000000L)
  // the environment this Otoroshi is (production, staging…): shown in the studio and before the alerts it posts
  def environment: Option[String] = raw.select("environment").asOptString.map(_.trim).filter(_.nonEmpty).map(_.take(32))
  def labelOf(workspace: String): String = environment.map(e => s"$e · $workspace").getOrElse(workspace)
  // the seals of the audit trail (see McpAuditSeals), off by default
  private def seals: JsObject = raw.select("audit_seals").asOpt[JsObject].getOrElse(Json.obj())
  def sealsEnabled: Boolean = seals.select("enabled").asOptBoolean.getOrElse(false)
  def sealsInterval: Long = seals.select("interval_seconds").asOpt[Long].filter(_ >= 10).getOrElse(60L)
  def sealsLag: Long = seals.select("lag_seconds").asOpt[Long].filter(_ >= 0).getOrElse(120L)
  def sealsKeypair: Option[String] = seals.select("keypair_ref").asOptString.map(_.trim).filter(_.nonEmpty)
  // the arguments and results captured for the calls, sealed in a chain of their own, off by default
  def sealsPayloads: Boolean = seals.select("payloads").asOptBoolean.getOrElse(false)
  def sealedTrails: Seq[McpAuditSeals.Trail] = if (sealsPayloads) McpAuditSeals.Trails else Seq(McpAuditSeals.Calls)
  // the seals and the anchors signed with ML-DSA-87 and SLH-DSA-SHA2-256s together rather than with the key pair
  def sealsPostQuantum: Boolean = seals.select("post_quantum").asOptBoolean.getOrElse(false)
  // the head of a chain is signed at most this often: at each run in the classic mode, every 15 minutes in the
  // post-quantum one (a SLH-DSA signature weighs 30 KB)
  def sealsSignEvery: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.FiniteDuration(seals.select("sign_every_minutes").asOpt[Long].filter(_ >= 0).getOrElse(if (sealsPostQuantum) 15L else 0L), java.util.concurrent.TimeUnit.MINUTES)
  // the anchors of the seals (see McpAuditAnchors): stamped by a timestamp authority, copied to a bucket, off by default
  private def anchoring: JsObject = seals.select("anchoring").asOpt[JsObject].getOrElse(Json.obj())
  def anchoringEnabled: Boolean = anchoring.select("enabled").asOptBoolean.getOrElse(false)
  def anchorEvery: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.FiniteDuration(anchoring.select("interval_minutes").asOpt[Long].filter(_ >= 1).getOrElse(60L), java.util.concurrent.TimeUnit.MINUTES)
  def timestamps: Option[McpAuditTsaConfig] = if (anchoringEnabled) anchoring.select("tsa").asOpt[JsObject].flatMap(McpAuditTsaConfig.from) else None
  def copies: Option[McpAuditCopiesConfig] = if (anchoringEnabled) anchoring.select("s3").asOpt[JsObject].flatMap(McpAuditCopiesConfig.from) else None

  def frontendJson(env: Env): JsObject = Json.obj(
    "enabled" -> enabled,
    "domain" -> domain(env),
    "exposure" -> exposure,
    "public_scheme" -> publicScheme(env),
    "public_port" -> publicPort(env),
    "default_throttling_quota" -> quota("default_throttling_quota"),
    "default_daily_quota" -> quota("default_daily_quota"),
    "default_monthly_quota" -> quota("default_monthly_quota"),
    "environment" -> environment.map(JsString.apply).getOrElse(JsNull).as[JsValue],
    "audit_seals" -> sealsEnabled,
  )
}

object McpStudioConfig {
  def current(env: Env): McpStudioConfig = {
    val gc = env.datastores.globalConfigDataStore.latest()(using env.otoroshiExecutionContext, env)
    McpStudioConfig(gc.extensions.get(AiStudioConfig.configKey).flatMap(_.select("mcpstudio").asOpt[JsObject]).getOrElse(Json.obj()))
  }
}

/**
 * What MCP Studio adds to the javascript of the extension in the backoffice (extension.js, see AiExtension.assets):
 * its part of the danger zone, its tiles, its search item and the route that opens it. Kept apart so the string of
 * extension.js has no literal over the 64k constant limit of the jvm.
 */
object McpStudioBackofficeJs {

  private val key = "`extensions.${extensionId.replace(/\\./g, '_')}.mcpstudio"

  def dangerZonePart(domain: String): String =
    """{
      |  title: 'MCP Studio',
      |  flow: [
      |    KEY.enabled`,
      |    KEY.environment`,
      |    KEY.domain`,
      |    KEY.exposure`,
      |    KEY.public_scheme`,
      |    KEY.public_port`,
      |    KEY.default_throttling_quota`,
      |    KEY.default_daily_quota`,
      |    KEY.default_monthly_quota`,
      |    KEY.audit_seals.enabled`,
      |    KEY.audit_seals.keypair_ref`,
      |    KEY.audit_seals.interval_seconds`,
      |    KEY.audit_seals.payloads`,
      |    KEY.audit_seals.post_quantum`,
      |    KEY.audit_seals.sign_every_minutes`,
      |    KEY.audit_seals.anchoring.enabled`,
      |    KEY.audit_seals.anchoring.interval_minutes`,
      |    KEY.audit_seals.anchoring.tsa.urls`,
      |    KEY.audit_seals.anchoring.tsa.internal`,
      |    KEY.audit_seals.anchoring.tsa.trusted_cert_refs`,
      |    KEY.audit_seals.anchoring.tsa.trusted_certs`,
      |    KEY.audit_seals.anchoring.tsa.headers`,
      |    KEY.audit_seals.anchoring.s3.bucket`,
      |    KEY.audit_seals.anchoring.s3.endpoint`,
      |    KEY.audit_seals.anchoring.s3.region`,
      |    KEY.audit_seals.anchoring.s3.access`,
      |    KEY.audit_seals.anchoring.s3.secret`,
      |    KEY.audit_seals.anchoring.s3.prefix`,
      |    KEY.audit_seals.anchoring.s3.path_style`,
      |    KEY.audit_seals.anchoring.s3.object_lock_mode`,
      |    KEY.audit_seals.anchoring.s3.retention_days`,
      |  ],
      |  schema: {
      |    [KEY.enabled`]: {
      |      type: 'bool',
      |      props: { label: 'MCP Studio enabled', help: 'Expose the MCP Studio console at /extensions/cloud-apim/mcp-studio' },
      |    },
      |    [KEY.environment`]: {
      |      type: 'string',
      |      props: { label: 'Environment', placeholder: 'production', help: 'Shown in MCP Studio and before the alerts it posts, to tell this Otoroshi from the others' },
      |    },
      |    [KEY.domain`]: {
      |      type: 'string',
      |      props: { label: 'Servers domain', placeholder: 'DOMAIN', help: 'Domain the MCP servers of the workspaces are exposed on' },
      |    },
      |    [KEY.exposure`]: {
      |      type: 'select',
      |      props: {
      |        label: 'Servers exposure',
      |        possibleValues: [
      |          { label: 'Subdomain (<server>.<domain>/mcp)', value: 'subdomain' },
      |          { label: 'Path (<domain>/<server>/mcp)', value: 'path' },
      |        ],
      |      },
      |    },
      |    [KEY.public_scheme`]: {
      |      type: 'select',
      |      props: { label: 'Public scheme', possibleValues: [{ label: 'https', value: 'https' }, { label: 'http', value: 'http' }] },
      |    },
      |    [KEY.public_port`]: {
      |      type: 'number',
      |      props: { label: 'Public port', help: 'Port displayed in the servers url. Leave empty to use the otoroshi exposed port' },
      |    },
      |    [KEY.default_throttling_quota`]: {
      |      type: 'number',
      |      props: { label: 'Default api key throttling quota', placeholder: '10000000' },
      |    },
      |    [KEY.default_daily_quota`]: {
      |      type: 'number',
      |      props: { label: 'Default api key daily quota', placeholder: '10000000' },
      |    },
      |    [KEY.default_monthly_quota`]: {
      |      type: 'number',
      |      props: { label: 'Default api key monthly quota', placeholder: '10000000' },
      |    },
      |    [KEY.audit_seals.enabled`]: {
      |      type: 'bool',
      |      props: { label: 'Seal the audit trail', help: 'The leader seals the MCP calls of the user analytics: SHA-512 hash chain, Merkle roots, signed heads. Needs a user analytics exporter' },
      |    },
      |    [KEY.audit_seals.keypair_ref`]: {
      |      type: 'string',
      |      props: { label: 'Key pair of the seals', placeholder: 'mcp-studio-audit-seals', help: 'The id of an RSA or EC key pair certificate, the key of the classic mode. Empty: one is created for the seals' },
      |    },
      |    [KEY.audit_seals.interval_seconds`]: {
      |      type: 'number',
      |      props: { label: 'Seal every (seconds)', placeholder: '60' },
      |    },
      |    [KEY.audit_seals.payloads`]: {
      |      type: 'bool',
      |      props: { label: 'Seal the payloads too', help: 'The arguments and results captured for the calls, sealed in a chain of their own' },
      |    },
      |    [KEY.audit_seals.post_quantum`]: {
      |      type: 'bool',
      |      props: { label: 'Post-quantum signatures', help: 'The seals and the anchors are signed with ML-DSA-87 and SLH-DSA-SHA2-256s together, keys the extension makes and keeps, instead of the key pair. Turned on later, the next signature holds all the seals before it' },
      |    },
      |    [KEY.audit_seals.sign_every_minutes`]: {
      |      type: 'number',
      |      props: { label: 'Sign every (minutes)', placeholder: '0 classic, 15 post-quantum', help: 'The head of a chain is signed when it moved and the last signature is that old: a signature holds every seal before it. 0: at each run' },
      |    },
      |    [KEY.audit_seals.anchoring.enabled`]: {
      |      type: 'bool',
      |      props: { label: 'Anchor the seals', help: 'Every so often, the last seals of each organization go in a signed anchor, stamped by a timestamp authority and copied to a bucket, out of reach of the gateway' },
      |    },
      |    [KEY.audit_seals.anchoring.interval_minutes`]: {
      |      type: 'number',
      |      props: { label: 'Anchor every (minutes)', placeholder: '60' },
      |    },
      |    [KEY.audit_seals.anchoring.tsa.urls`]: {
      |      type: 'array',
      |      props: { label: 'Timestamp authorities', placeholder: 'https://freetsa.org/tsr', help: 'The urls of RFC 3161 timestamp authorities, each one stamps every anchor (the timestamp authority plugin of another Otoroshi is one). Empty: the anchors are not stamped by a third party' },
      |    },
      |    [KEY.audit_seals.anchoring.tsa.internal`]: {
      |      type: 'bool',
      |      props: { label: 'Timestamp in process (post-quantum)', help: 'The gateway stamps the anchors itself, with ML-DSA-87 and SLH-DSA-SHA2-256s. Warning: it is not a third party, whoever holds the gateway holds it too. Only the bucket copies stay out of reach' },
      |    },
      |    [KEY.audit_seals.anchoring.tsa.trusted_cert_refs`]: {
      |      type: 'array',
      |      props: { label: 'Trusted authority certificates', placeholder: 'certificate id', help: 'Ids of the certificates of Otoroshi the timestamps must chain to (the root of the authority)' },
      |    },
      |    [KEY.audit_seals.anchoring.tsa.trusted_certs`]: {
      |      type: 'text',
      |      props: { label: 'Trusted authority certificates (PEM)', placeholder: '-----BEGIN CERTIFICATE-----' },
      |    },
      |    [KEY.audit_seals.anchoring.tsa.headers`]: {
      |      type: 'object',
      |      props: { label: 'Timestamp authority headers', help: 'Sent with each request, an api key for instance. Vault references work' },
      |    },
      |    [KEY.audit_seals.anchoring.s3.bucket`]: {
      |      type: 'string',
      |      props: { label: 'Copies bucket', help: 'An S3 bucket the anchors are copied to, with object lock on to keep them out of reach. Empty: no copies' },
      |    },
      |    [KEY.audit_seals.anchoring.s3.endpoint`]: {
      |      type: 'string',
      |      props: { label: 'Copies endpoint', placeholder: 'https://s3.eu-west-3.amazonaws.com', help: 'Empty for AWS' },
      |    },
      |    [KEY.audit_seals.anchoring.s3.region`]: {
      |      type: 'string',
      |      props: { label: 'Copies region', placeholder: 'us-east-1' },
      |    },
      |    [KEY.audit_seals.anchoring.s3.access`]: {
      |      type: 'string',
      |      props: { label: 'Copies access key', help: 'Vault references work' },
      |    },
      |    [KEY.audit_seals.anchoring.s3.secret`]: {
      |      type: 'password',
      |      props: { label: 'Copies secret key', help: 'Vault references work' },
      |    },
      |    [KEY.audit_seals.anchoring.s3.prefix`]: {
      |      type: 'string',
      |      props: { label: 'Copies prefix', placeholder: 'mcp-audit' },
      |    },
      |    [KEY.audit_seals.anchoring.s3.path_style`]: {
      |      type: 'bool',
      |      props: { label: 'Copies path style access', help: 'Mostly on for the servers other than AWS' },
      |    },
      |    [KEY.audit_seals.anchoring.s3.object_lock_mode`]: {
      |      type: 'select',
      |      props: {
      |        label: 'Copies object lock',
      |        possibleValues: [
      |          { label: 'The default retention of the bucket', value: '' },
      |          { label: 'Compliance (no one can remove them)', value: 'COMPLIANCE' },
      |          { label: 'Governance (special rights can)', value: 'GOVERNANCE' },
      |        ],
      |      },
      |    },
      |    [KEY.audit_seals.anchoring.s3.retention_days`]: {
      |      type: 'number',
      |      props: { label: 'Copies retention (days)', placeholder: '365' },
      |    },
      |  }
      |},""".stripMargin.replace("KEY", key).replace("DOMAIN", domain.replace("'", ""))

  val featureTile: String =
    """{
      |  title: 'MCP Studio',
      |  description: 'Proxy, assemble or build MCP servers, give them apps, publish them securely and follow their usage',
      |  absoluteImg: '/extensions/assets/cloud-apim/extensions/ai-extension/undraw_visionary_technology_re_jfp7.svg',
      |  link: '/extensions/cloud-apim/mcp-studio',
      |  display: () => true,
      |  icon: () => 'fa-plug',
      |}""".stripMargin

  val searchItem: String =
    """{
      |  action: () => {
      |    window.location.href = `/extensions/cloud-apim/mcp-studio`
      |  },
      |  env: React.createElement('span', { className: "fas fa-plug" }, null),
      |  label: 'MCP Studio',
      |  value: 'mcpstudio',
      |}""".stripMargin

  val route: String =
    """{
      |  path: '/extensions/cloud-apim/mcp-studio',
      |  component: (props) => {
      |    window.location.href = '/extensions/cloud-apim/mcp-studio';
      |    return null;
      |  },
      |}""".stripMargin
}

/**
 * The page of MCP Studio and its backoffice routes. The front is the second entry of the AI Studio build
 * (`src/mcp/main.jsx`), served from the same assets (see AiStudio.assetRoutes).
 */
class McpStudio(env: Env, ext: AiExtension) {

  private given ec: ExecutionContext = env.otoroshiExecutionContext
  private given mat: Materializer = env.otoroshiMaterializer
  private given ev: Env = env

  val basePath = "/extensions/cloud-apim/mcp-studio"
  val apiPath = "/extensions/cloud-apim/extensions/ai-extension/mcp-studio"
  private val entry = "src/mcp/main.jsx"

  private def unauthorized: Future[Result] = Results.Unauthorized(Json.obj("error" -> "unauthorized", "error_description" -> "you're not logged in")).vfuture

  private def bootstrapJson(u: BackOfficeUser, config: McpStudioConfig, theme: String): JsObject = Json.obj(
    "app" -> "mcp",
    "theme" -> theme,
    "basePath" -> basePath,
    "adminUrl" -> "/bo/dashboard",
    "apiPath" -> apiPath,
    "extensionId" -> AiExtension.id.value,
    "user" -> Json.obj(
      "email" -> u.email,
      "name" -> u.name,
      "superAdmin" -> u.rights.superAdmin,
      "rights" -> u.rights.json,
    ),
    "config" -> config.frontendJson(env),
    "otoroshi" -> Json.obj("version" -> env.otoroshiVersion, "domain" -> env.domain),
  )

  // used by the vite dev server (see ui/ai-studio/README.md) that cannot get the values injected in the page
  def handleBootstrap(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    user match {
      case None => unauthorized
      case Some(u) => ext.studio.themeOf(u).map(theme => Results.Ok(bootstrapJson(u, McpStudioConfig.current(env), theme)))
    }
  }

  def handlePage(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    user match {
      case None =>
        Results.Redirect("/bo/dashboard")
          .addingToSession("bo-redirect-after-login" -> s"${env.rootScheme}${req.host}${req.uri}")(using req)
          .vfuture
      case Some(u) =>
        val config = McpStudioConfig.current(env)
        if (!config.enabled) {
          Results.NotFound(Json.obj("error" -> "not_found", "error_description" -> "MCP Studio is disabled")).vfuture
        } else ext.studio.themeOf(u).map { theme =>
          val bootstrap = bootstrapJson(u, config, theme).stringify.replace("<", "\\u003c")
          val (scripts, styles) = ext.studio.entryAssets(entry)
          val html =
            s"""<!doctype html>
               |<html lang="en">
               |<head>
               |  <meta charset="utf-8" />
               |  <meta name="viewport" content="width=device-width, initial-scale=1" />
               |  <title>MCP Studio - Otoroshi</title>
               |  <link rel="icon" type="image/png" href="/__otoroshi_assets/images/otoroshi-logo-color.png" />
               |  <script>window.__MCP_STUDIO__ = $bootstrap;(function(){try{var t=window.__MCP_STUDIO__.theme;if(t!=='dark'&&t!=='light'){t=window.matchMedia&&window.matchMedia('(prefers-color-scheme: dark)').matches?'dark':'light'}document.documentElement.setAttribute('data-theme',t)}catch(e){}})();</script>
               |  ${styles.map(s => s"""<link rel="stylesheet" href="$s" />""").mkString("\n  ")}
               |  ${scripts.map(s => s"""<script type="module" src="$s"></script>""").mkString("\n  ")}
               |</head>
               |<body>
               |  <div id="root"></div>
               |</body>
               |</html>""".stripMargin
          Results.Ok(html).as("text/html; charset=utf-8").withHeaders("Cache-Control" -> "no-cache, no-store")
        }
    }
  }

  lazy val chat = new McpStudioChat(env, ext, apiPath)

  def backofficeRoutes: Seq[AdminExtensionBackofficeAuthRoute] = Seq(
    AdminExtensionBackofficeAuthRoute("GET", basePath, wantsBody = false, handle = handlePage),
    AdminExtensionBackofficeAuthRoute("GET", s"$basePath/*", wantsBody = false, handle = handlePage),
    AdminExtensionBackofficeAuthRoute("GET", s"$apiPath/bootstrap", wantsBody = false, handle = handleBootstrap),
  ) ++ chat.routes
}
