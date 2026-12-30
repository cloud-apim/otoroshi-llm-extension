package com.cloud.apim.otoroshi.extensions.aigateway.studio

import com.cloud.apim.otoroshi.extensions.aigateway.entities.{ApikeyOwner, McpConnector, McpConnectorTransport, McpConnectorTransportKind, McpSupport}
import otoroshi.models.{ApiKey, PrivateAppsUser}
import otoroshi.next.extensions.*
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import com.cloud.apim.otoroshi.extensions.aigateway.mcp.McpProtocol
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{McpOAuthFilterUtils, McpProxyEndpointBackend, McpProxyEndpointConfig, McpProxyLogic, McpStaticPrompt, McpStaticResource}
import play.api.libs.json.*
import play.api.mvc.{Result, Results}

import java.time.{Instant, LocalDate, ZoneOffset}
import scala.concurrent.Future
import scala.util.Try

/**
 * The servers of an MCP Studio workspace, their sources (the MCP servers they proxy), the api keys that call them,
 * and what the studio shows of them (what a client sees, the playground).
 *
 * A server is an `McpVirtualServer` and a route of its own, built here only:
 *  - on `<slug>.<domain>` (or `<domain>/<slug>`), the MCP endpoint on `/mcp`, nothing else answering but a 404
 *  - with api keys: the keys of the workspace (tagged `mcp_studio_ws_<id>`) authorized on the route
 *  - with OAuth2: the token checked by the virtual server against the auth module of its identity provider, and the
 *    protected resource metadata (RFC 9728) served on the well-known paths
 * Neither carries a security plugin of the WAF extension: the Threat Studio claims the routes through its own table.
 */
trait McpStudioServers extends McpStudioApiCore {

  import AiStudioApiError.*
  import StudioForm.*

  protected val McpEndpointPlugin = "cp:otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.McpRespEndpoint"
  protected val McpPrmPlugin = "cp:otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.McpProtectedResourceMetadata"
  protected val StaticResponsePlugin = "cp:otoroshi.next.plugins.StaticResponse"
  protected val ConsumerPresetPlugin = "cp:otoroshi.next.plugins.MandatoryConsumerPreset"
  protected val IpAllowPlugin = "cp:otoroshi.next.plugins.IpAddressAllowedList"
  protected val IpBlockPlugin = "cp:otoroshi.next.plugins.IpAddressBlockList"
  // the quotas of a server (all its callers together), the ones of each caller, and https only
  protected val ServiceQuotasPlugin = "cp:otoroshi.next.plugins.NgServiceQuotas"
  protected val CallerQuotasPlugin = "cp:otoroshi.next.plugins.NgCustomQuotas"
  protected val CallerThrottlingPlugin = "cp:otoroshi.next.plugins.NgCustomThrottling"
  protected val ForceHttpsPlugin = "cp:otoroshi.next.plugins.ForceHttpsTraffic"
  private val protectionPlugins = Seq(ForceHttpsPlugin, ServiceQuotasPlugin, CallerThrottlingPlugin, CallerQuotasPlugin)
  // the plugins the studio puts on a route: anything else on it was added from the console and is kept (a second
  // instance of a protection plugin too: the studio manages the first one)
  private val studioPlugins = Set(McpEndpointPlugin, McpPrmPlugin, StaticResponsePlugin, ConsumerPresetPlugin, IpAllowPlugin, IpBlockPlugin) ++ protectionPlugins

  protected val MetaSlug = "mcp_studio_slug"
  protected val MetaRoute = "mcp_studio_route"
  protected val MetaSourceKind = "mcp_studio_source_kind"
  // how a server is called when it does not need OAuth2: `apikey` (a key of the workspace) or `public` (no auth)
  protected val MetaAuth = "mcp_studio_auth"
  // the token the OpenAI dashboard asks the host of a server to serve, to prove it is the publisher's
  protected val MetaOpenAiChallenge = "mcp_studio_openai_challenge"
  protected val OpenAiChallengePath = "/.well-known/openai-apps-challenge"
  private val ChallengeToken = "^[A-Za-z0-9._~+/=:-]{8,512}$".r
  // the tag of the workspace on the routes of its servers, that the Threat Studio rules can target
  protected val RouteTag = "mcp-studio"

  private val ServerIdPrefix = "mcp-virtual-server_mcps_"

  protected def consumerTagOf(wsId: String): String = s"mcp_studio_ws_$wsId"
  protected def routeIdOfServer(serverId: String): String = s"route_mcp_studio_${serverId.stripPrefix(ServerIdPrefix)}"

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // exposure
  /////////////////////////////////////////////////////////////////////////////////////////////////

  // where a server answers: `host` and the path its route starts with ("" on a subdomain of its own)
  protected final case class Exposure(host: String, base: String) {
    def domainEntry: String = s"$host$base"
    def mcpPath: String = s"$base/mcp"
    def prmPaths: Seq[String] = Seq(s"$base/.well-known/oauth-protected-resource", s"$base/.well-known/oauth-protected-resource/mcp")
    // the OpenAI challenge is read at the root of the host: only a server on a host of its own can serve it
    def ownHost: Boolean = base.isEmpty
  }

  protected def exposureOf(slug: String, config: McpStudioConfig): Exposure =
    if (config.exposure == "path") Exposure(config.domain(environment), s"/$slug") else Exposure(s"$slug.${config.domain(environment)}", "")

  protected def publicBaseOf(e: Exposure, config: McpStudioConfig): String =
    s"${config.publicScheme(environment)}://${e.host}${config.publicPort(environment)}${e.base}"

  protected def serverUrlOf(slug: String, config: McpStudioConfig): String = s"${publicBaseOf(exposureOf(slug, config), config)}/mcp"
  protected def prmUrlOf(slug: String, config: McpStudioConfig): String = s"${publicBaseOf(exposureOf(slug, config), config)}/.well-known/oauth-protected-resource"

  private def domainsOf(route: JsObject): Seq[String] = route.select("frontend").select("domains").asOpt[Seq[String]].getOrElse(Seq.empty)

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // servers
  /////////////////////////////////////////////////////////////////////////////////////////////////

  protected def isServer(entity: JsValue): Boolean = metaOf(entity, MetaKind).contains("server")

  protected def workspaceServer(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    McpVirtualServers.get(sid).map {
      case Some(s) if metaOf(s, MetaWorkspace).contains(ws.id) && isServer(s) => s
      case _ => throw notFound("server not found")
    }

  protected def routeOf(server: JsObject)(using call: AiStudioApiRequest): Future[Option[JsObject]] =
    Routes.get(metaOf(server, MetaRoute).getOrElse(routeIdOfServer(McpVirtualServers.idOf(server))))

  private def configOf(server: JsObject): JsObject = objOf(server.select("config"))

  private def ipAddressesOf(route: Option[JsObject], plugin: String): Seq[String] =
    route.flatMap(r => findPlugin(r, plugin)).map(p => stringsOf(p.select("config").select("addresses"))).getOrElse(Seq.empty)

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // quotas: the core plugins on the route of a server, read back from it (a plugin added from the console shows)
  /////////////////////////////////////////////////////////////////////////////////////////////////

  // what the studio writes for no limit, and the default of the core plugins (no limit either)
  private val Unlimited = Long.MaxValue / 2
  private val CoreUnlimited = 10000000L
  private val CallerIp = "${req.ip}"

  private def firstPlugin(route: Option[JsObject], plugin: String): Option[JsObject] =
    route.flatMap(r => pluginsOf(r).find(_.select("plugin").asOptString.contains(plugin)))

  private def limitOf(config: JsValue, key: String): JsValue =
    config.select(key).asOpt[Long].filter(v => v > 0 && v < Unlimited && v != CoreUnlimited).map(JsNumber(_)).getOrElse(JsNull)

  // the core plugins count their throttling over the throttling window of the gateway (10 seconds by default): the
  // studio speaks in calls per second
  private def window: Long = math.max(1, environment.throttlingWindow).toLong
  private def perSecondOf(config: JsValue, key: String): JsValue = limitOf(config, key) match {
    case JsNumber(n) => JsNumber(math.max(1L, math.ceil(n.toDouble / window).toLong))
    case other => other
  }

  /** the quotas of a server as its route has them */
  protected def protectionOf(route: Option[JsObject]): JsObject = {
    val service = firstPlugin(route, ServiceQuotasPlugin)
    val callerQuotas = firstPlugin(route, CallerQuotasPlugin)
    val callerThrottling = firstPlugin(route, CallerThrottlingPlugin)
    val serviceConfig = service.map(p => objOf(p.select("config"))).getOrElse(Json.obj())
    val quotasConfig = callerQuotas.map(p => objOf(p.select("config"))).getOrElse(Json.obj())
    val throttlingConfig = callerThrottling.map(p => objOf(p.select("config"))).getOrElse(Json.obj())
    val expression = quotasConfig.select("expression").asOptString.orElse(throttlingConfig.select("expression").asOptString).getOrElse(CallerIp)
    def on(p: Option[JsObject]) = p.exists(_.select("enabled").asOptBoolean.getOrElse(true))
    Json.obj(
      "quotas" -> Json.obj(
        "enabled" -> on(service),
        "throttling_quota" -> perSecondOf(serviceConfig, "throttling_quota"),
        "daily_quota" -> limitOf(serviceConfig, "daily_quota"),
        "monthly_quota" -> limitOf(serviceConfig, "monthly_quota"),
      ),
      "caller_quotas" -> Json.obj(
        "enabled" -> (on(callerQuotas) || on(callerThrottling)),
        "by" -> (if (expression == CallerIp) "ip" else "expression"),
        "expression" -> expression,
        "throttling_quota" -> (if (on(callerThrottling)) perSecondOf(throttlingConfig, "throttling_quota") else JsNull).as[JsValue],
        "daily_quota" -> limitOf(quotasConfig, "daily_quota"),
        "monthly_quota" -> limitOf(quotasConfig, "monthly_quota"),
      ),
      "force_https" -> on(firstPlugin(route, ForceHttpsPlugin)),
    )
  }

  private def limitFrom(o: JsObject, key: String): Option[Long] = o.value.get(key) match {
    case Some(JsNumber(n)) if n > 0 => Some(n.toLong)
    case Some(JsString(v)) => v.trim.toLongOption.filter(_ > 0)
    case _ => None
  }

  /**
   * The protection plugins of the route: a part the form leaves out keeps the plugin as it is; a plugin is only put
   * on a route that had it or turns it on (a route without quotas keeps the plugins it had).
   */
  private def protectionHead(form: Option[JsObject], existing: Option[JsObject]): Seq[JsObject] = {
    val current = protectionOf(existing)
    val f = form.getOrElse(Json.obj())
    def section(key: String): JsObject = if (has(f, key)) obj(f, key).getOrElse(throw badRequest(s"'protection.$key' must be an object")) else objOf(current.select(key))
    val quotas = section("quotas")
    val caller = section("caller_quotas")
    val by = string(caller, "by").getOrElse("ip")
    if (by != "ip" && by != "expression") throw badRequest("'protection.caller_quotas.by' must be 'ip' or 'expression'")
    val expression = if (by == "ip") CallerIp else string(caller, "expression").map(_.trim).filter(_.nonEmpty).getOrElse(throw badRequest("'protection.caller_quotas.expression' is required to count by an expression"))
    val forceHttps = if (has(f, "force_https")) boolean(f, "force_https").getOrElse(false) else current.select("force_https").asOptBoolean.getOrElse(false)
    // a plugin as the route had it, its other settings kept, or a new one
    def instance(plugin: String, enabled: Boolean, config: JsObject): Option[JsObject] =
      firstPlugin(existing, plugin) match {
        case Some(p) => Some(p ++ Json.obj("enabled" -> enabled, "config" -> (objOf(p.select("config")) ++ config)))
        case None if enabled => Some(pluginInstance(plugin, config))
        case None => None
      }
    def limit(o: JsObject, key: String): Long = limitFrom(o, key).getOrElse(Unlimited)
    def perWindow(o: JsObject, key: String): Long = limitFrom(o, key).map(_ * window).getOrElse(Unlimited)
    val quotasOn = boolean(quotas, "enabled").getOrElse(false)
    val callerOn = boolean(caller, "enabled").getOrElse(false)
    val callerThrottling = limitFrom(caller, "throttling_quota")
    Seq(
      instance(ForceHttpsPlugin, forceHttps, Json.obj()),
      instance(ServiceQuotasPlugin, quotasOn, Json.obj(
        "throttling_quota" -> perWindow(quotas, "throttling_quota"),
        "daily_quota" -> limit(quotas, "daily_quota"),
        "monthly_quota" -> limit(quotas, "monthly_quota"),
      )),
      instance(CallerThrottlingPlugin, callerOn && callerThrottling.isDefined, Json.obj(
        "throttling_quota" -> callerThrottling.map(_ * window).getOrElse(Unlimited),
        "per_route" -> true,
        "global" -> false,
        "expression" -> expression,
      )),
      instance(CallerQuotasPlugin, callerOn && (limitFrom(caller, "daily_quota").isDefined || limitFrom(caller, "monthly_quota").isDefined), Json.obj(
        "daily_quota" -> limit(caller, "daily_quota"),
        "monthly_quota" -> limit(caller, "monthly_quota"),
        "per_route" -> true,
        "global" -> false,
        "expression" -> expression,
      )),
    ).flatten
  }

  // how a server is called: OAuth2, a key of the workspace, or nothing
  protected def authModeOf(server: JsObject): String =
    if (configOf(server).select("enforce_oauth").asOptBoolean.contains(true)) "oauth"
    else if (metaOf(server, MetaAuth).contains("public")) "public"
    else "apikey"

  protected def serverJson(server: JsObject, route: Option[JsObject]): JsObject = {
    val config = McpStudioConfig.current(environment)
    val c = configOf(server)
    val id = McpVirtualServers.idOf(server)
    val slug = metaOf(server, MetaSlug).getOrElse("")
    val options = objOf(c.select("connector_options"))
    Json.obj(
      "id" -> id,
      "name" -> server.select("name").asOptString.getOrElse(id),
      "description" -> server.select("description").asOptString.getOrElse(""),
      "enabled" -> server.select("enabled").asOptBoolean.getOrElse(true),
      "slug" -> slug,
      "url" -> serverUrlOf(slug, config),
      "route_id" -> metaOf(server, MetaRoute).getOrElse(routeIdOfServer(id)),
      "route_enabled" -> route.flatMap(_.select("enabled").asOptBoolean).getOrElse(false),
      "auth" -> Json.obj(
        "mode" -> authModeOf(server),
        "public_tools" -> stringsOf(c.select("public_tools")),
        "identity_provider" -> c.select("auth_module_ref").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
        "validate_audience" -> c.select("validate_audience").asOptBoolean.getOrElse(false),
        "opaque_token" -> c.select("opaque_token").asOptBoolean.getOrElse(false),
        "use_introspection" -> c.select("use_introspection").asOptBoolean.getOrElse(false),
        "prm_url" -> prmUrlOf(slug, config),
      ),
      "protocol_version" -> c.select("protocol_version").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "instructions" -> c.select("instructions").asOptString.getOrElse(""),
      "sources" -> JsArray(stringsOf(c.select("mcp_refs")).map { ref =>
        val o = objOf(options.select(ref))
        Json.obj(
          "id" -> ref,
          "prefix" -> o.select("prefix").asOptString.getOrElse(""),
          "rename" -> objOf(o.select("rename")),
          "tools" -> o.select("tools").asOpt[JsArray].getOrElse(JsNull).as[JsValue],
        )
      }),
      "functions" -> stringsOf(c.select("refs")),
      "expose_as_meta" -> c.select("expose_as_meta").asOptBoolean.getOrElse(false),
      "meta_semantic_search" -> c.select("meta_semantic_search").asOptBoolean.getOrElse(false),
      "structured_results" -> c.select("structured_results").asOptBoolean.getOrElse(false),
      "resources_passthrough" -> c.select("resources_passthrough").asOptBoolean.getOrElse(false),
      "tool_scopes" -> objOf(c.select("tool_scopes")),
      "tool_rate_limits" -> objOf(c.select("tool_rate_limits")),
      "tool_cache_ttls" -> objOf(c.select("tool_cache_ttls")),
      "zero_trust" -> objOf(c.select("zero_trust")),
      "resources" -> c.select("resources").asOpt[JsArray].getOrElse(Json.arr()),
      "resource_fetch_allowed_hosts" -> stringsOf(c.select("resource_fetch_allowed_hosts")),
      "prompts" -> c.select("prompts").asOpt[JsArray].getOrElse(Json.arr()),
      "overlays" -> objOf(c.select("overlays")),
      "emit_audit_events" -> c.select("emit_audit_events").asOptBoolean.getOrElse(false),
      "capture_payloads" -> c.select("capture_payloads").asOptBoolean.getOrElse(false),
      "audit_http_request" -> c.select("audit_http_request").asOptBoolean.getOrElse(false),
      "app_bindings" -> c.select("app_bindings").asOpt[JsArray].getOrElse(Json.arr()),
      // the other addresses of the server, and every url it answers on, its main one first
      "domains" -> otherHostsOf(route, exposureOf(slug, config)),
      "urls" -> (serverUrlOf(slug, config) +: otherHostsOf(route, exposureOf(slug, config)).map(h => urlOnHost(h, exposureOf(slug, config), config))),
      "chatgpt_compat" -> c.select("chatgpt_compat").asOptBoolean.getOrElse(false),
      "openai_challenge" -> metaOf(server, MetaOpenAiChallenge).map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "openai_challenge_url" -> (if (exposureOf(slug, config).ownHost) JsString(s"${publicBaseOf(exposureOf(slug, config), config)}$OpenAiChallengePath") else JsNull).as[JsValue],
      "allowed_ip_addresses" -> ipAddressesOf(route, IpAllowPlugin),
      "blocked_ip_addresses" -> ipAddressesOf(route, IpBlockPlugin),
      "protection" -> protectionOf(route),
    )
  }

  protected def listServers(ws: Workspace)(using call: AiStudioApiRequest): Future[Seq[JsObject]] =
    for {
      servers <- serversOf(ws.id)
      routes  <- Routes.list(ws.id)
    } yield servers.map { s =>
      val routeId = metaOf(s, MetaRoute).getOrElse(routeIdOfServer(McpVirtualServers.idOf(s)))
      serverJson(s, routes.find(r => Routes.idOf(r) == routeId))
    }.sortBy(_.select("name").asString.toLowerCase)

  protected def getServer(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      server <- workspaceServer(ws, sid)
      route  <- routeOf(server)
    } yield serverJson(server, route)

  // a slug no other route answers on: every route of the gateway is looked at, whoever can see it
  private def checkSlugFree(slug: String, ownRoute: Option[String])(using call: AiStudioApiRequest): Future[Unit] = {
    val config = McpStudioConfig.current(environment)
    val exposure = exposureOf(slug, config)
    Routes.everything().map { routes =>
      val taken = routes.filterNot(r => ownRoute.contains(Routes.idOf(r))).exists { r =>
        domainsOf(r).exists { d =>
          val (host, path) = d.indexOf('/') match {
            case -1 => (d, "")
            case i  => (d.substring(0, i), d.substring(i))
          }
          if (exposure.base.isEmpty) host == exposure.host
          else host == exposure.host && (path == exposure.base || path.startsWith(s"${exposure.base}/"))
        }
      }
      if (taken) throw conflict(s"another route already answers on ${exposure.domainEntry}")
    }
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // the other addresses of a server: hosts of your own (mcp.example.com) its route answers on too, with the same
  // paths as its main address. Added on the server at any time, and the way to move an address from a server to
  // another one.
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private val HostName = "^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$".r

  // a host as people paste it: https://MCP.example.com:443/mcp -> mcp.example.com
  protected def hostOf(raw: String): String = {
    val noScheme = raw.trim.toLowerCase.replaceFirst("^[a-z]+://", "")
    noScheme.takeWhile(c => c != '/' && c != '?' && c != '#').takeWhile(_ != ':')
  }

  // the other addresses of a server, read on its route (the domains that are not its main address)
  protected def otherHostsOf(route: Option[JsObject], exposure: Exposure): Seq[String] =
    route.toSeq.flatMap(domainsOf).filterNot(_ == exposure.domainEntry).map(d => d.stripSuffix(exposure.base)).filter(_.nonEmpty).distinct

  // hosts no other route answers on (with the paths of the server)
  // the service group of the workspace, created the first time a server needs it
  protected def ensureGroup(ws: Workspace)(using call: AiStudioApiRequest): Future[Unit] =
    ServiceGroups.get(groupIdOf(ws.id)).flatMap {
      case Some(_) => ().vfuture
      case None =>
        ServiceGroups.create(ServiceGroups.template() ++ Json.obj(
          "_loc" -> ws.location,
          "id" -> groupIdOf(ws.id),
          "name" -> s"MCP Studio - ${ws.name}",
          "description" -> "The routes of the servers of an MCP Studio workspace",
          "metadata" -> workspaceMetadata(ws.id, "group"),
        )).map(_ => ())
    }.recover { case e: Throwable => logger.warn(s"the service group of the workspace ${ws.id} could not be written: ${e.getMessage}") }

  private def checkHostsFree(hosts: Seq[String], base: String, ownRoute: Option[String]): Future[Unit] =
    if (hosts.isEmpty) ().vfuture
    else Routes.everything().map { routes =>
      val others = routes.filterNot(r => ownRoute.contains(Routes.idOf(r))).flatMap(domainsOf)
      hosts.find { h =>
        others.exists { d =>
          val (host, path) = d.indexOf('/') match {
            case -1 => (d, "")
            case i  => (d.substring(0, i), d.substring(i))
          }
          host == h && (base.isEmpty || path.isEmpty || path == base || path.startsWith(s"$base/"))
        }
      }.foreach(h => throw conflict(s"another route already answers on $h"))
    }

  // the url of a server on one of its other addresses
  protected def urlOnHost(host: String, exposure: Exposure, config: McpStudioConfig): String = s"${publicBaseOf(Exposure(host, exposure.base), config)}/mcp"

  // the plugins added to the route of a server from the console, the ones the studio does not manage
  protected def addedPluginsOf(route: JsObject): Seq[JsObject] = {
    val all = pluginsOf(route)
    // the first instance of a protection plugin is the studio's, the others were added from the console
    all.zipWithIndex.filterNot { case (p, i) =>
      val id = p.select("plugin").asOptString.getOrElse("")
      studioPlugins.contains(id) && (!protectionPlugins.contains(id) || all.indexWhere(_.select("plugin").asOptString.contains(id)) == i)
    }.map(_._1)
  }

  // the plugins of the route of a server, the ones added from the console kept between the studio ones
  private def routePlugins(ws: Workspace, serverId: String, slug: String, mode: String, challenge: Option[String], existing: Option[JsObject], allowed: Seq[String], blocked: Seq[String], otherHosts: Seq[String], protection: Option[JsObject]): JsArray = {
    val config = McpStudioConfig.current(environment)
    val exposure = exposureOf(slug, config)
    val oauth = mode == "oauth"
    val challengePaths = if (challenge.isDefined && exposure.ownHost) Seq(OpenAiChallengePath) else Seq.empty
    val foreign = existing.map(addedPluginsOf).getOrElse(Seq.empty)
    def only(paths: Seq[String])(p: JsObject): JsObject = p ++ Json.obj("include" -> paths)
    val head = Seq(
      pluginInstance(IpAllowPlugin, Json.obj("addresses" -> allowed), Json.obj("validate_access" -> 0), enabled = allowed.nonEmpty),
      pluginInstance(IpBlockPlugin, Json.obj("addresses" -> blocked), Json.obj("validate_access" -> 1), enabled = blocked.nonEmpty),
    ) ++ protectionHead(protection, existing) ++ (if (mode != "apikey") Seq.empty else Seq(
      // the whole route needs a key of the workspace (a preset applies to every path of its route), but the proof of
      // the publisher OpenAI reads
      pluginInstance(ConsumerPresetPlugin, Json.obj("ref" -> JsNull, "tags" -> Json.arr(consumerTagOf(ws.id)))) ++
        (if (challengePaths.isEmpty) Json.obj() else Json.obj("exclude" -> challengePaths))
    ))
    val tail = Seq(
      only(Seq(exposure.mcpPath))(pluginInstance(McpEndpointPlugin, Json.obj("server_ref" -> serverId))),
    ) ++ (if (oauth) Seq(only(exposure.prmPaths)(pluginInstance(McpPrmPlugin, Json.obj(
      "server_ref" -> serverId,
      // on several addresses, each one is its own protected resource (the tokens of a client are for the address it uses)
      "resource" -> (if (otherHosts.isEmpty) serverUrlOf(slug, config) else s"{scheme}://{host}${exposure.base}/mcp"),
    )))) else Seq.empty) ++ challenge.filter(_ => exposure.ownHost).map { token =>
      // the domain verification of the OpenAI dashboard: the token, as plain text
      only(challengePaths)(pluginInstance(StaticResponsePlugin, Json.obj("status" -> 200, "headers" -> Json.obj("Content-Type" -> "text/plain; charset=utf-8"), "body" -> token)))
    }.toSeq ++ Seq(
      // nothing else on the route answers, and nothing goes to its backend
      pluginInstance(StaticResponsePlugin, Json.obj(
        "status" -> 404,
        "headers" -> Json.obj("Content-Type" -> "application/json"),
        "body" -> Json.obj("error" -> "not_found", "error_description" -> s"the MCP endpoint of this server is ${exposure.mcpPath}").stringify,
      )) ++ Json.obj("exclude" -> (Seq(exposure.mcpPath) ++ (if (oauth) exposure.prmPaths else Seq.empty) ++ challengePaths)),
    )
    JsArray(head ++ foreign ++ tail)
  }

  // `like`: the route a new one starts from (its plugins, groups, tags, metadata, client), else the template of the gateway
  private def serverRoute(ws: Workspace, serverId: String, slug: String, name: String, description: String, enabled: Boolean, mode: String, challenge: Option[String], existing: Option[JsObject], allowed: Seq[String], blocked: Seq[String], otherHosts: Seq[String], protection: Option[JsObject], like: Option[JsObject]): JsObject = {
    val config = McpStudioConfig.current(environment)
    val exposure = exposureOf(slug, config)
    val template = existing.orElse(like).getOrElse(Routes.template())
    val frontend = objOf(template.select("frontend"))
    val backend = objOf(template.select("backend"))
    template ++ Json.obj(
      "_loc" -> existing.flatMap(_.select("_loc").asOpt[JsObject]).getOrElse(ws.location).as[JsObject],
      "id" -> routeIdOfServer(serverId),
      "name" -> s"MCP Studio - ${ws.name} - $name",
      "description" -> description,
      "tags" -> (stringsOf(template.select("tags")) :+ RouteTag).distinct,
      "metadata" -> (objOf(template.select("metadata")) ++ workspaceMetadata(ws.id, "route", MetaServer -> serverId, MetaSlug -> slug)),
      "enabled" -> enabled,
      // its group and the one of the workspace, which the gateway dashboards count all the servers by
      "groups" -> JsArray((Some(stringsOf(template.select("groups")).filter(_.nonEmpty)).filter(_.nonEmpty).getOrElse(Seq("default")) :+ groupIdOf(ws.id)).distinct.map(JsString.apply)),
      "frontend" -> (frontend ++ Json.obj("domains" -> JsArray((exposure.domainEntry +: otherHosts.map(h => s"$h${exposure.base}")).map(JsString.apply)), "strip_path" -> false, "exact" -> false)),
      "backend" -> (if (existing.isDefined) backend else backend ++ Json.obj(
        // never called: the MCP endpoint and the 404 answer every request
        "targets" -> Json.arr(Json.obj(
          "id" -> "target_1", "hostname" -> "request.otoroshi.io", "port" -> 443, "tls" -> true, "weight" -> 1, "backup" -> false,
          "predicate" -> Json.obj("type" -> "AlwaysMatch"), "protocol" -> "HTTP/1.1", "ip_address" -> JsNull,
          "tls_config" -> Json.obj("certs" -> Json.arr(), "trusted_certs" -> Json.arr(), "enabled" -> false, "loose" -> false, "trust_all" -> false),
        )),
        "root" -> "/",
        "rewrite" -> false,
        "load_balancing" -> Json.obj("type" -> "RoundRobin"),
      )),
      "plugins" -> routePlugins(ws, serverId, slug, mode, challenge, existing.orElse(like), allowed, blocked, otherHosts, protection),
    )
  }

  // `sources`: [{ id, prefix, rename, tools }], each an mcp source of the workspace
  private def sourcesFrom(form: JsObject, workspaceSources: Seq[String], current: JsObject): (Seq[String], Map[String, JsObject]) = {
    form.value.get("sources") match {
      case None =>
        (stringsOf(current.select("mcp_refs")), objOf(current.select("connector_options")).value.toMap.collect { case (k, v: JsObject) => k -> v })
      case Some(JsArray(items)) =>
        val parsed = items.toSeq.map {
          case o: JsObject =>
            val id = string(o, "id").getOrElse(throw badRequest("every source needs an 'id'"))
            if (!workspaceSources.contains(id)) throw badRequest(s"the source '$id' does not belong to this workspace")
            val prefix = string(o, "prefix").map(_.trim).filter(_.nonEmpty)
            val rename = obj(o, "rename").map(_.value.toMap.collect { case (k, JsString(v)) if v.trim.nonEmpty => k -> JsString(v.trim) }).getOrElse(Map.empty)
            val tools = o.value.get("tools") match {
              case Some(JsArray(t)) => Some(JsArray(t.collect { case s: JsString => s }))
              case _                => None
            }
            val exposure = JsObject(Seq(prefix.map(p => "prefix" -> JsString(p)), Option.when(rename.nonEmpty)("rename" -> JsObject(rename)), tools.map("tools" -> _)).flatten)
            (id, exposure)
          case _ => throw badRequest("'sources' must be an array of objects")
        }
        (parsed.map(_._1).distinct, parsed.collect { case (id, e) if e.value.nonEmpty => id -> e }.toMap)
      case Some(JsNull) => (Seq.empty, Map.empty)
      case Some(_) => throw badRequest("'sources' must be an array")
    }
  }

  private def mapOfSeqs(o: JsObject, key: String, current: JsObject): JsObject = obj(o, key) match {
    case Some(m) => JsObject(m.value.toSeq.collect {
      case (k, JsArray(v)) => k -> JsArray(v.collect { case s: JsString if s.value.trim.nonEmpty => s })
      case (k, JsString(v)) => k -> JsArray(v.split("[,\\s]+").map(_.trim).filter(_.nonEmpty).map(JsString.apply).toSeq)
    })
    case None if has(o, key) => Json.obj()
    case None => objOf(current.select(key))
  }

  private def mapOfNumbers(o: JsObject, key: String, current: JsObject): JsObject = obj(o, key) match {
    case Some(m) => JsObject(m.value.toSeq.collect { case (k, JsNumber(n)) if n > 0 => k -> JsNumber(n) })
    case None if has(o, key) => Json.obj()
    case None => objOf(current.select(key))
  }

  /**
   * Creates or updates a server: what the form gives replaces what the server had, what it leaves out is kept, as
   * is anything set on the virtual server or its route from the Otoroshi console. `sharedHosts` are hosts it may
   * take while another server still answers on them: a switch of versions moves addresses without a gap. `like` is the
   * server a new one starts from: what was set from the console on it and on its route is on the new one too.
   */
  protected def saveServer(ws: Workspace, form: JsObject, existing: Option[JsObject], sharedHosts: Seq[String] = Seq.empty, like: Option[JsObject] = None)(using call: AiStudioApiRequest): Future[JsObject] = {
    writable(ws)
    val config = McpStudioConfig.current(environment)
    val prev = existing.getOrElse(Json.obj())
    val current = configOf(prev)
    val name = string(form, "name").orElse(prev.select("name").asOptString).map(_.trim).getOrElse("")
    if (name.isEmpty) throw badRequest("'name' is required")
    val serverId = existing.map(McpVirtualServers.idOf).getOrElse(s"$ServerIdPrefix${randomId(16)}")
    val slug = Some(slugify(string(form, "slug").map(_.toLowerCase).filter(_.nonEmpty).orElse(metaOf(prev, MetaSlug)).getOrElse(name))).filter(_.nonEmpty)
      .getOrElse(throw badRequest("'slug' must have letters or digits"))
    val description = if (has(form, "description")) string(form, "description").getOrElse("") else prev.select("description").asOptString.getOrElse("")
    val enabled = boolean(form, "enabled").getOrElse(prev.select("enabled").asOptBoolean.getOrElse(true))
    val auth = obj(form, "auth").getOrElse(Json.obj())
    val mode = string(auth, "mode").getOrElse(authModeOf(prev))
    if (mode != "apikey" && mode != "oauth" && mode != "public") throw badRequest("'auth.mode' must be 'apikey', 'oauth' or 'public'")
    val oauth = mode == "oauth"
    val challenge = (if (has(form, "openai_challenge")) string(form, "openai_challenge") else metaOf(prev, MetaOpenAiChallenge)).map(_.trim).filter(_.nonEmpty)
    if (challenge.exists(t => !ChallengeToken.matches(t))) throw badRequest("'openai_challenge' must be the token of the OpenAI dashboard, as it gives it")
    val identityProvider = (if (has(auth, "identity_provider")) string(auth, "identity_provider") else current.select("auth_module_ref").asOptString).filter(_.nonEmpty)
    if (oauth && identityProvider.isEmpty) throw badRequest("a server protected by OAuth2 needs an identity provider ('auth.identity_provider')")
    val protocolVersion = (if (has(form, "protocol_version")) string(form, "protocol_version") else current.select("protocol_version").asOptString).filter(_.nonEmpty)
    if (protocolVersion.exists(v => !McpProtocol.ExposableVersions.contains(v))) throw badRequest(s"'protocol_version' must be one of ${McpProtocol.ExposableVersions.mkString(", ")}")
    for {
      sources   <- McpConnectors.list(ws.id)
      functions <- Functions.list(ws.id)
      apps      <- McpApps.list(ws.id)
      prompts   <- Prompts.list(ws.id)
      templates <- PromptTemplates.list(ws.id)
      servedPrompts = promptsFrom(form, current, prompts.map(Prompts.idOf).toSet, templates.map(PromptTemplates.idOf).toSet)
      servedResources = resourcesFrom(form, current, apps.flatMap(_.select("uri").asOptString).toSet)
      functionRefs0 = strings(form, "functions").getOrElse(stringsOf(current.select("refs")))
      appBindings = withFunctionApps(appBindingsFrom(form, current, apps.map(McpApps.idOf)), functions.filter(f => functionRefs0.contains(Functions.idOf(f))), apps.map(McpApps.idOf))
      _ <- checkSlugFree(slug, existing.map(_ => routeIdOfServer(serverId)))
      _ <- identityProvider.filter(_ => oauth) match {
        case None => ().vfuture
        case Some(ref) => checkIdentityProvider(ws, ref)
      }
      (mcpRefs, connectorOptions) = sourcesFrom(form, sources.map(McpConnectors.idOf), current)
      functionRefs = strings(form, "functions").getOrElse(stringsOf(current.select("refs")))
      _ = functionRefs.filterNot(functions.map(Functions.idOf).contains).headOption.foreach(f => throw badRequest(s"the function '$f' does not belong to this workspace"))
      route <- existing.map(_ => routeOf(prev)).getOrElse(Future.successful(None))
      likeRoute <- like.map(routeOf).getOrElse(Future.successful(None))
      exposure = exposureOf(slug, config)
      // the other addresses: the ones given, else the ones the route had (read with the paths it had)
      otherHosts = (if (has(form, "domains")) strings(form, "domains").getOrElse(Seq.empty) else otherHostsOf(route, exposureOf(metaOf(prev, MetaSlug).getOrElse(slug), config)))
        .map(hostOf).filter(_.nonEmpty).distinct
      _ = otherHosts.find(h => !HostName.matches(h)).foreach(h => throw badRequest(s"'$h' is not a host name (mcp.example.com)"))
      _ = if (otherHosts.contains(exposure.host)) throw badRequest(s"${exposure.host} is already the main address of the server")
      _ <- checkHostsFree(otherHosts.filterNot(sharedHosts.contains), exposure.base, existing.map(_ => routeIdOfServer(serverId)))
      allowed = strings(form, "allowed_ip_addresses").getOrElse(ipAddressesOf(route, IpAllowPlugin)).map(_.trim).filter(_.nonEmpty)
      blocked = strings(form, "blocked_ip_addresses").getOrElse(ipAddressesOf(route, IpBlockPlugin)).map(_.trim).filter(_.nonEmpty)
      base = existing.getOrElse(McpVirtualServers.template() ++ like.map(s => Json.obj("config" -> configOf(s))).getOrElse(Json.obj()))
      opaqueToken = boolean(auth, "opaque_token").getOrElse(current.select("opaque_token").asOptBoolean.getOrElse(false))
      useIntrospection = boolean(auth, "use_introspection").getOrElse(current.select("use_introspection").asOptBoolean.getOrElse(false))
      // checked by default, when something tells the audience of the tokens
      validateAudience = boolean(auth, "validate_audience").getOrElse(current.select("validate_audience").asOptBoolean.getOrElse(oauth && (!opaqueToken || useIntrospection)))
      _ = if (oauth && opaqueToken && !useIntrospection && validateAudience) throw badRequest("the audience of opaque tokens can only be checked with the token introspection: turn the introspection on, or the check of the audience off")
      newConfig = (objOf(base.select("config")) - "connector_options" - "instructions" - "protocol_version" - "app_bindings" - "chatgpt_compat" - "public_tools" - "audit_http_request") ++ Json.obj(
        "name" -> slug,
        "version" -> current.select("version").asOptString.getOrElse("1.0.0").json,
        "refs" -> functionRefs,
        "mcp_refs" -> mcpRefs,
        "expose_as_meta" -> boolean(form, "expose_as_meta").getOrElse(current.select("expose_as_meta").asOptBoolean.getOrElse(false)),
        "meta_semantic_search" -> boolean(form, "meta_semantic_search").getOrElse(current.select("meta_semantic_search").asOptBoolean.getOrElse(false)),
        // a server of the studio answers structured results and relays the resources of its sources as they are
        "structured_results" -> boolean(form, "structured_results").getOrElse(current.select("structured_results").asOptBoolean.getOrElse(true)),
        "resources_passthrough" -> boolean(form, "resources_passthrough").getOrElse(current.select("resources_passthrough").asOptBoolean.getOrElse(true)),
        // what the activity, the audit trail and the dashboards of the studio read
        "emit_audit_events" -> true,
        "capture_payloads" -> boolean(form, "capture_payloads").getOrElse(current.select("capture_payloads").asOptBoolean.getOrElse(false)),
        "enforce_oauth" -> oauth,
        "auth_module_ref" -> identityProvider.map(JsString.apply).getOrElse(JsNull).as[JsValue],
        "auth_prm_url" -> (if (oauth && otherHosts.nonEmpty) JsString(s"{scheme}://{host}${exposure.base}/.well-known/oauth-protected-resource") else if (oauth) JsString(prmUrlOf(slug, config)) else current.select("auth_prm_url").asOpt[JsValue].getOrElse(JsNull)),
        "validate_audience" -> validateAudience,
        "opaque_token" -> opaqueToken,
        "use_introspection" -> useIntrospection,
        "tool_scopes" -> mapOfSeqs(form, "tool_scopes", current),
        "tool_rate_limits" -> mapOfNumbers(form, "tool_rate_limits", current),
        "tool_cache_ttls" -> mapOfNumbers(form, "tool_cache_ttls", current),
        "zero_trust" -> obj(form, "zero_trust").getOrElse(objOf(current.select("zero_trust"))),
        "resources" -> servedResources,
        "resource_fetch_allowed_hosts" -> strings(form, "resource_fetch_allowed_hosts").getOrElse(stringsOf(current.select("resource_fetch_allowed_hosts"))).map(_.trim).filter(_.nonEmpty).distinct,
        "prompts" -> servedPrompts,
        "overlays" -> obj(form, "overlays").getOrElse(objOf(current.select("overlays"))),
      ) ++ JsObject(Seq(
        Option.when(boolean(form, "chatgpt_compat").getOrElse(current.select("chatgpt_compat").asOptBoolean.getOrElse(false)))("chatgpt_compat" -> JsBoolean(true)),
        // the http request of each call in the audit trail: on for the new servers of the studio, as it was for the others
        Option.when(boolean(form, "audit_http_request").getOrElse(current.select("audit_http_request").asOptBoolean.getOrElse(existing.isEmpty)))("audit_http_request" -> JsBoolean(true)),
        // hybrid: on a server protected by OAuth2, the tools anyone can call without signing in
        Some(strings(auth, "public_tools").orElse(strings(form, "public_tools")).getOrElse(stringsOf(current.select("public_tools"))).map(_.trim).filter(_.nonEmpty).distinct)
          .filter(t => oauth && t.nonEmpty).map(t => "public_tools" -> JsArray(t.map(JsString.apply))),
        Option.when(connectorOptions.nonEmpty)("connector_options" -> JsObject(connectorOptions)),
        (if (has(form, "instructions")) string(form, "instructions") else current.select("instructions").asOptString).map(_.trim).filter(_.nonEmpty).map(i => "instructions" -> JsString(i)),
        protocolVersion.map(v => "protocol_version" -> JsString(v)),
        Option.when(appBindings.nonEmpty)("app_bindings" -> JsArray(appBindings)),
      ).flatten)
      entity = base ++ Json.obj(
        "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
        "id" -> serverId,
        "name" -> name,
        "description" -> description,
        "enabled" -> enabled,
        "tags" -> prev.select("tags").asOpt[JsArray].getOrElse(Json.arr()).as[JsValue],
        "metadata" -> ((objOf(prev.select("metadata")) - MetaOpenAiChallenge) ++ workspaceMetadata(ws.id, "server", MetaSlug -> slug, MetaRoute -> routeIdOfServer(serverId), MetaAuth -> mode) ++
          challenge.map(t => Json.obj(MetaOpenAiChallenge -> t)).getOrElse(Json.obj())),
        "config" -> newConfig,
      )
      saved <- if (existing.isDefined) McpVirtualServers.update(entity) else McpVirtualServers.create(entity)
      _ <- ensureGroup(ws)
      routeEntity = serverRoute(ws, serverId, slug, name, description, enabled, mode, challenge, route, allowed, blocked, otherHosts, obj(form, "protection"), likeRoute)
      savedRoute <- (if (route.isDefined) Routes.update(routeEntity) else Routes.create(routeEntity)).recoverWith { case e: Throwable =>
        // a server never stays without its route
        (if (existing.isEmpty) McpVirtualServers.delete(serverId).recover { case _ => () } else ().vfuture).flatMap(_ => Future.failed(e))
      }
      // the keys given every server reach a server protected by api keys as soon as it is
      _ <- if (mode == "apikey") authorizeAllServersKeys(ws, Routes.idOf(savedRoute)) else ().vfuture
      _ <- afterServersChanged(ws)
    } yield serverJson(saved, Some(savedRoute))
  }

  /** what a part does once the servers of a workspace changed (the alerts follow its routes) */
  protected def afterServersChanged(ws: Workspace)(using call: AiStudioApiRequest): Future[Unit] = ().vfuture

  // the functions a server serves show their result in their app (see McpStudioFunctions.syncFunctionApp)
  protected def withFunctionApps(bindings: Seq[JsObject], functions: Seq[JsObject], appIds: Seq[String]): Seq[JsObject] =
    functions.flatMap(f => metaOf(f, "mcp_studio_app").filter(appIds.contains).map(a => (f.select("name").asOptString.getOrElse(""), a))).foldLeft(bindings) { case (acc, (name, aid)) =>
      val cleared = acc.map(b => b ++ Json.obj("tools" -> stringsOf(b.select("tools")).filterNot(_ == name)))
      if (cleared.exists(_.select("app_ref").asOptString.contains(aid)))
        cleared.map(b => if (b.select("app_ref").asOptString.contains(aid)) b ++ Json.obj("tools" -> (stringsOf(b.select("tools")) :+ name).distinct) else b)
      else cleared :+ Json.obj("app_ref" -> aid, "tools" -> Json.arr(name))
    }

  /**
   * The apps a server serves and the tools shown in each (`[{app_ref, tools}]`): apps of the workspace only, a tool
   * in one app at most. Not in the form: the ones it had, of the apps that still exist.
   */
  protected def appBindingsFrom(form: JsObject, current: JsObject, appIds: Seq[String]): Seq[JsObject] = {
    val bindings: Seq[JsObject] =
      if (has(form, "app_bindings")) form.select("app_bindings").asOpt[Seq[JsValue]].getOrElse(Seq.empty).map {
        case o: JsObject =>
          val ref = o.select("app_ref").asOptString.filter(_.nonEmpty).getOrElse(throw badRequest("each app binding needs an 'app_ref'"))
          if (!appIds.contains(ref)) throw badRequest(s"the app '$ref' does not belong to this workspace")
          Json.obj("app_ref" -> ref, "tools" -> stringsOf(o.select("tools")).map(_.trim).filter(_.nonEmpty).distinct)
        case _ => throw badRequest("'app_bindings' must be a list of {app_ref, tools}")
      }
      else current.select("app_bindings").asOpt[Seq[JsObject]].getOrElse(Seq.empty).filter(b => b.select("app_ref").asOptString.exists(appIds.contains))
    bindings.groupBy(_.select("app_ref").asString).collect { case (ref, all) if all.size > 1 => ref }.headOption
      .foreach(ref => throw badRequest(s"the app '$ref' is bound twice"))
    bindings.flatMap(b => stringsOf(b.select("tools"))).groupBy(identity).collect { case (t, all) if all.size > 1 => t }.headOption
      .foreach(t => throw badRequest(s"the tool '$t' is shown in two apps"))
    bindings
  }

  // prompt and argument names are what clients ask for, like tool names
  private val PromptName = "^[A-Za-z0-9_.-]{1,128}$".r

  /**
   * The prompts a server serves: each one a prompt or a prompt template of the workspace (`prompt_ref` /
   * `template_ref`) under a name of its own, with the arguments it takes, or written in the server itself (its
   * `messages`). Not in the form: the ones it had.
   */
  protected def promptsFrom(form: JsObject, current: JsObject, promptIds: Set[String], templateIds: Set[String]): JsArray =
    if (!has(form, "prompts")) current.select("prompts").asOpt[JsArray].getOrElse(Json.arr())
    else {
      val parsed = form.select("prompts").asOpt[Seq[JsValue]].getOrElse(throw badRequest("'prompts' must be a list")).map {
        case o: JsObject =>
          McpStaticPrompt.format.reads(o) match {
            case JsError(_) => throw badRequest("each prompt needs a 'name'")
            case JsSuccess(p, _) =>
              if (!PromptName.matches(p.name)) throw badRequest(s"the name of the prompt '${p.name}' must be 1 to 128 letters, digits, '_', '-' or '.'")
              if (p.promptRef.isDefined && p.templateRef.isDefined) throw badRequest(s"the prompt '${p.name}' serves a prompt or a template, not both")
              p.promptRef.filterNot(promptIds.contains).foreach(r => throw badRequest(s"the prompt '$r' does not belong to this workspace"))
              p.templateRef.filterNot(templateIds.contains).foreach(r => throw badRequest(s"the prompt template '$r' does not belong to this workspace"))
              if (p.promptRef.isEmpty && p.templateRef.isEmpty && p.messages.isEmpty) throw badRequest(s"the prompt '${p.name}' has nothing to say: a 'prompt_ref', a 'template_ref' or 'messages'")
              p.role.filterNot(r => r == "user" || r == "assistant").foreach(_ => throw badRequest(s"the role of the prompt '${p.name}' must be 'user' or 'assistant'"))
              p.arguments.find(a => !PromptName.matches(a.name)).foreach(a => throw badRequest(s"'${a.name}' is not an argument name (letters, digits, '_', '-' or '.')"))
              p.arguments.groupBy(_.name).collect { case (n, all) if all.size > 1 => n }.headOption
                .foreach(n => throw badRequest(s"the prompt '${p.name}' takes the argument '$n' twice"))
              p
          }
        case _ => throw badRequest("'prompts' must be a list of objects")
      }
      parsed.groupBy(_.name).collect { case (n, all) if all.size > 1 => n }.headOption.foreach(n => throw badRequest(s"two prompts are named '$n'"))
      JsArray(parsed.map(_.json))
    }

  // the content a resource holds in the server itself, at most (base64 grows it by a third)
  private val MaxResourceBytes = 1024 * 1024
  private val ResourceUri = "^[A-Za-z][A-Za-z0-9+.-]*:[^\\s]+$".r

  /**
   * The resources a server serves itself, apart from its apps: a text, a file (base64), or an url read when a client
   * reads it. An uri is one resource's, and never the one of an app. Not in the form: the ones it had.
   */
  protected def resourcesFrom(form: JsObject, current: JsObject, appUris: Set[String]): JsArray =
    if (!has(form, "resources")) current.select("resources").asOpt[JsArray].getOrElse(Json.arr())
    else {
      val parsed = form.select("resources").asOpt[Seq[JsValue]].getOrElse(throw badRequest("'resources' must be a list")).map {
        case o: JsObject =>
          McpStaticResource.format.reads(o) match {
            case JsError(_) => throw badRequest("each resource needs an 'uri'")
            case JsSuccess(r, _) =>
              val uri = r.uri.trim
              if (!ResourceUri.matches(uri)) throw badRequest(s"'$uri' is not an uri (docs://guide.md, https://example.com/terms)")
              if (appUris.contains(uri)) throw badRequest(s"'$uri' is the uri of an app")
              r.url.foreach { u =>
                if (!u.startsWith("http://") && !u.startsWith("https://") && !u.startsWith("${")) throw badRequest(s"the url of the resource '$uri' must be an http(s) url")
              }
              if (r.urlAs != "text" && r.urlAs != "blob") throw badRequest(s"'url_as' of the resource '$uri' must be 'text' or 'blob'")
              r.blob.foreach { b =>
                val bytes = Try(java.util.Base64.getDecoder.decode(b.trim)).getOrElse(throw badRequest(s"the file of the resource '$uri' is not base64"))
                if (bytes.length > MaxResourceBytes) throw badRequest(s"the file of the resource '$uri' is over 1 MB: serve it from an url")
              }
              r.text.foreach(t => if (t.getBytes("UTF-8").length > MaxResourceBytes) throw badRequest(s"the text of the resource '$uri' is over 1 MB: serve it from an url"))
              if (r.url.isEmpty && r.blob.isEmpty && r.text.isEmpty) throw badRequest(s"the resource '$uri' has no content: a 'text', a file ('blob') or an 'url'")
              if (r.timeout.toMillis < 100 || r.timeout.toMillis > 120000) throw badRequest(s"the timeout of the resource '$uri' must be between 100 and 120000 ms")
              r.copy(uri = uri)
          }
        case _ => throw badRequest("'resources' must be a list of objects")
      }
      parsed.groupBy(_.uri).collect { case (u, all) if all.size > 1 => u }.headOption.foreach(u => throw badRequest(s"two resources have the uri '$u'"))
      JsArray(parsed.map(_.json))
    }

  /** a part (identity) checks that an identity provider can protect a server of the workspace */
  protected def checkIdentityProvider(ws: Workspace, ref: String)(using call: AiStudioApiRequest): Future[Unit] = ().vfuture

  protected def deleteServer(ws: Workspace, sid: String)(using call: AiStudioApiRequest): Future[Unit] =
    for {
      _ <- Future.successful(writable(ws))
      server <- workspaceServer(ws, sid)
      routeId = metaOf(server, MetaRoute).getOrElse(routeIdOfServer(sid))
      // the route first, so nothing is served while the rest goes
      _ <- Routes.delete(routeId).recover { case _ => () }
      _ <- McpVirtualServers.delete(sid)
      keys <- Apikeys.list(ws.id)
      _ <- afterServersChanged(ws)
      _ <- sequentially(keys.filter(k => authorizedRoutesOf(k).contains(routeId))) { k =>
        // otoroshi reads the union of the three: the others are emptied so the route really goes
        Apikeys.update(k ++ Json.obj(
          "authorizations" -> JsArray(authorizationsOf(k).filterNot(a => a.select("id").asOptString.contains(routeId))),
          "authorizedEntities" -> Json.arr(),
          "authorizedGroup" -> JsNull,
        ))
      }
    } yield ()

  override protected def beforeWorkspaceDeletion(ws: Workspace)(using call: AiStudioApiRequest): Future[Unit] =
    for {
      _ <- super.beforeWorkspaceDeletion(ws)
      routes <- Routes.list(ws.id)
      _ <- sequentially(routes)(r => Routes.delete(Routes.idOf(r)))
    } yield ()

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // what a client sees, and the playground
  /////////////////////////////////////////////////////////////////////////////////////////////////

  // the studio user, as the request user the plugins see (audit events, rate limits per user)
  protected def studioCaller(using call: AiStudioApiRequest): PrivateAppsUser = {
    val (email, name) = call.backOfficeUser match {
      case Right(Some(u)) => (u.email, u.name)
      case _ => (s"${call.apikey.clientId}@mcp-studio", call.apikey.clientName)
    }
    PrivateAppsUser(
      randomId = s"mcp-studio-${email.sha256.take(16)}",
      name = name,
      email = email,
      profile = Json.obj("email" -> email, "name" -> name),
      realm = "mcp-studio",
      authConfigId = "mcp-studio",
      otoroshiData = None,
      tags = Seq("mcp-studio"),
      metadata = Map("mcp_studio_user" -> "true"),
      location = otoroshi.models.EntityLocation.default,
    )
  }

  // The attributes of a call of the studio on a server: the studio user, the api key it tests with (its rules, scopes
  // and rate limits apply), else every scope of the server (the studio sees everything the server has)
  protected def testAttrs(server: JsObject, as: JsObject)(using call: AiStudioApiRequest): Future[TypedMap] = {
    val ws = metaOf(server, MetaWorkspace).getOrElse("")
    val routeId = metaOf(server, MetaRoute).getOrElse(routeIdOfServer(McpVirtualServers.idOf(server)))
    val snowflake = environment.snowflakeGenerator.nextIdStr()
    val attrs = TypedMap.empty.put(
      otoroshi.plugins.Keys.SnowFlakeKey -> snowflake,
      otoroshi.plugins.Keys.RequestTimestampKey -> org.joda.time.DateTime.now(),
      otoroshi.plugins.Keys.RequestStartKey -> System.currentTimeMillis(),
      otoroshi.plugins.Keys.ElCtxKey -> Map("requestId" -> snowflake, "requestSnowflake" -> snowflake),
      otoroshi.plugins.Keys.UserKey -> studioCaller,
      McpStudioClient.ClientKey -> McpStudioClient.name(as),
    )
    environment.proxyState.route(routeId).foreach(r => attrs.put(otoroshi.next.plugins.Keys.RouteKey -> r))
    string(as, "apikey").filter(_.nonEmpty) match {
      case Some(clientId) =>
        Apikeys.get(clientId).map {
          case Some(k) if metaOf(k, MetaWorkspace).contains(ws) =>
            ApiKey.fromJsonSafe(k).asOpt.foreach(key => attrs.put(otoroshi.plugins.Keys.ApiKeyKey -> key))
            strings(as, "scopes").foreach(s => attrs.put(McpOAuthFilterUtils.McpGrantedScopesKey -> s.toSet))
            attrs
          case _ => throw badRequest(s"the api key '$clientId' does not belong to this workspace")
        }
      case None =>
        val all = objOf(configOf(server).select("tool_scopes")).values.flatMap(_.asOpt[Seq[String]].getOrElse(Seq.empty)).toSet
        attrs.put(McpOAuthFilterUtils.McpGrantedScopesKey -> strings(as, "scopes").map(_.toSet).getOrElse(all))
        attrs.vfuture
    }
  }

  // The servers read their functions, connectors and virtual servers in the state of the extension, refreshed every
  // few seconds: what the studio just wrote is put there before it calls a server, the way `syncStates` does it
  protected def refreshStates(): Future[Unit] = {
    val ds = extension.datastores
    for {
      functions  <- ds.toolFunctionDataStore.findAllAndFillSecrets()
      connectors <- ds.mcpConnectorsDatastore.findAllAndFillSecrets()
      servers    <- ds.mcpVirtualServersDataStore.findAllAndFillSecrets()
      apps       <- ds.mcpAppsDataStore.findAll()
    } yield {
      extension.states.updateMcpApps(apps)
      extension.states.updateToolFunctions(functions)
      extension.states.updateMcpConnectors(connectors)
      extension.states.updateMcpVirtualServers(servers)
      McpSupport.restartConnectorsIfNeeded()
      McpSupport.stopConnectorsIfNeeded()
    }
  }

  protected def resolvedConfig(server: JsObject): McpProxyEndpointConfig =
    McpProxyEndpointConfig.format.reads(configOf(server)).getOrElse(McpProxyEndpointConfig.default)

  // what a client of the server sees: its tools, resources, prompts, and the tool names served twice (the first one
  // answers, the second is never called)
  protected def previewServer(server: JsObject, as: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    val config = resolvedConfig(server)
    def safely(f: => Future[Seq[JsValue]]): Future[Either[String, Seq[JsValue]]] = f.map(Right(_)).recover { case e: Throwable => Left(e.getMessage) }
    for {
      _         <- refreshStates()
      attrs     <- testAttrs(server, as)
      tools     <- safely(McpProxyLogic.toolsList(config, attrs))
      resources <- safely(McpProxyLogic.resourcesList(config, attrs))
      templates <- safely(McpProxyLogic.templatesList(config, attrs))
      prompts   <- safely(McpProxyLogic.promptsList(config, attrs))
    } yield {
      val names = tools.toOption.getOrElse(Seq.empty).flatMap(_.select("name").asOptString)
      Json.obj(
        "tools" -> JsArray(tools.toOption.getOrElse(Seq.empty)),
        "resources" -> JsArray(resources.toOption.getOrElse(Seq.empty)),
        "resource_templates" -> JsArray(templates.toOption.getOrElse(Seq.empty)),
        "prompts" -> JsArray(prompts.toOption.getOrElse(Seq.empty)),
        "collisions" -> names.groupBy(identity).collect { case (n, all) if all.size > 1 => n }.toSeq.sorted,
        "errors" -> JsObject(Seq("tools" -> tools, "resources" -> resources, "resource_templates" -> templates, "prompts" -> prompts).collect {
          case (k, Left(err)) => k -> JsString(err)
        }),
      )
    }
  }

  /**
   * A JSON-RPC call of the playground on a server, served in process by the virtual server the way its endpoint
   * serves it (the auth of the route is replaced by the identity the call names), audited like any call.
   */
  protected def callServer(server: JsObject, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    val method = string(form, "method").map(_.trim).filter(_.nonEmpty).getOrElse(throw badRequest("'method' is required"))
    val params = obj(form, "params").getOrElse(Json.obj())
    val id = form.value.getOrElse("id", JsNumber(1))
    val config = resolvedConfig(server)
    val backend = McpProxyEndpointBackend(config)
    val start = System.currentTimeMillis()
    refreshStates().flatMap(_ => testAttrs(server, obj(form, "as").getOrElse(Json.obj()))).flatMap { attrs =>
      val result: Future[Either[McpProtocolError, JsObject]] = method match {
        case "initialize" =>
          backend.capabilities(attrs).map { capabilities =>
            Right(Json.obj(
              "protocolVersion" -> McpProtocol.negotiateLegacy(params.select("protocolVersion").asOpt[String]),
              "capabilities" -> capabilities,
              "serverInfo" -> backend.serverInfo,
            ) ++ backend.instructions.map(i => Json.obj("instructions" -> i)).getOrElse(Json.obj()))
          }
        case "ping" => Future.successful(Right(Json.obj()))
        case _ => backend.operation(method, params, modern = false, attrs) match {
          case None => Future.successful(Left(McpProtocolError(-32601, s"Method not found: $method", None)))
          case Some(op) => op.map {
            case Left(err) => Left(McpProtocolError(err.code, err.message, err.data))
            case Right(r)  => Right(r)
          }
        }
      }
      result.recover { case e: Throwable => Left(McpProtocolError(-32603, e.getMessage, None)) }.map { outcome =>
        val duration = System.currentTimeMillis() - start
        val envelope = outcome match {
          case Right(r)  => Json.obj("jsonrpc" -> "2.0", "id" -> id, "result" -> r)
          case Left(err) => Json.obj("jsonrpc" -> "2.0", "id" -> id, "error" -> (Json.obj("code" -> err.code, "message" -> err.message) ++ err.data.map(d => Json.obj("data" -> d)).getOrElse(Json.obj())))
        }
        backend.completed(method, id, Json.obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method, "params" -> params), duration, McpProtocol.negotiateLegacy(None), outcome.left.toOption.map(_.message), envelope, attrs)
        // the request id of the gateway: what the audit trail of the call is found by
        envelope ++ Json.obj("duration_ms" -> duration, "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).as[JsValue])
      }
    }
  }

  protected final case class McpProtocolError(code: Int, message: String, data: Option[JsValue])

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // sources
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private val SourceTransports = Seq("http_2026_07_28", "http", "sse", "ws")

  protected def isSource(entity: JsValue): Boolean = metaOf(entity, MetaKind).contains("source")

  protected def workspaceSource(ws: Workspace, rid: String)(using call: AiStudioApiRequest): Future[JsObject] =
    McpConnectors.get(rid).map {
      case Some(s) if metaOf(s, MetaWorkspace).contains(ws.id) => s
      case _ => throw notFound("source not found")
    }

  protected def sourceJson(source: JsObject, servers: Seq[JsObject]): JsObject = {
    val id = McpConnectors.idOf(source)
    val transport = objOf(source.select("transport"))
    val kind = transport.select("kind").asOptString.getOrElse("http_2026_07_28")
    val options = objOf(transport.select("options"))
    Json.obj(
      "id" -> id,
      "name" -> source.select("name").asOptString.getOrElse(id),
      "description" -> source.select("description").asOptString.getOrElse(""),
      "enabled" -> source.select("enabled").asOptBoolean.getOrElse(true),
      "kind" -> (if (kind == "openapi") "openapi" else "mcp"),
      "transport" -> kind,
      "url" -> options.select("url").asOptString.orElse(options.select("spec_url").asOptString).getOrElse(""),
      "headers" -> objOf(options.select("headers")),
      "timeout" -> options.select("timeout").asOpt[Long].getOrElse(30000L),
      "forward_auth" -> source.select("forward_auth").asOptBoolean.getOrElse(false),
      "forward_client_hints" -> source.select("forward_client_hints").asOptBoolean.getOrElse(false),
      "openapi" -> (if (kind == "openapi") options - "headers" - "timeout" else Json.obj()),
      "used_by" -> servers.filter(s => stringsOf(s.select("config").select("mcp_refs")).contains(id)).map(McpVirtualServers.idOf),
      "version" -> copyVersionOf(source),
    )
  }

  // the version of a publication an entity was copied for (`v2`), shown next to its name: the copies keep the names
  protected def copyVersionOf(entity: JsValue): JsValue =
    metaOf(entity, "mcp_studio_copy_for").flatMap(_.split(":v").lastOption).filter(_.nonEmpty).map(v => JsString(s"v$v")).getOrElse(JsNull)

  // the transport of a source from a form: an MCP server by url, or an OpenAPI spec (see the functions part)
  protected def sourceTransportFrom(form: JsObject, current: JsObject): JsObject = {
    val currentTransport = objOf(current.select("transport"))
    val currentOptions = objOf(currentTransport.select("options"))
    val kind = string(form, "kind").getOrElse(if (currentTransport.select("kind").asOptString.contains("openapi")) "openapi" else "mcp")
    if (kind == "openapi") {
      val openapi = obj(form, "openapi").getOrElse(Json.obj())
      val specUrl = string(form, "url").orElse(string(openapi, "spec_url")).orElse(currentOptions.select("spec_url").asOptString).map(_.trim).filter(_.nonEmpty)
      val spec = openapi.value.get("spec").orElse(currentOptions.value.get("spec"))
      if (specUrl.isEmpty && spec.isEmpty) throw badRequest("an OpenAPI source needs the url of its spec ('url') or the spec itself ('openapi.spec')")
      Json.obj("kind" -> "openapi", "options" -> (currentOptions ++ (openapi - "spec_url") ++ Json.obj(
        "headers" -> obj(form, "headers").getOrElse(objOf(currentOptions.select("headers"))),
        "timeout" -> number(form, "timeout").map(_.toLong).getOrElse(currentOptions.select("timeout").asOpt[Long].getOrElse(30000L)),
      ) ++ specUrl.map(u => Json.obj("spec_url" -> u)).getOrElse(Json.obj())))
    } else {
      val transport = string(form, "transport").getOrElse(currentTransport.select("kind").asOptString.filter(SourceTransports.contains).getOrElse("http_2026_07_28"))
      if (!SourceTransports.contains(transport)) throw badRequest(s"'transport' must be one of ${SourceTransports.mkString(", ")}")
      val url = string(form, "url").orElse(currentOptions.select("url").asOptString).map(_.trim).filter(_.nonEmpty).getOrElse(throw badRequest("'url' is required"))
      if (!url.startsWith("http://") && !url.startsWith("https://")) throw badRequest("'url' must be an http(s) url")
      Json.obj("kind" -> transport, "options" -> (currentOptions ++ Json.obj(
        "url" -> url,
        "headers" -> obj(form, "headers").getOrElse(objOf(currentOptions.select("headers"))),
        "timeout" -> number(form, "timeout").map(_.toLong).getOrElse(currentOptions.select("timeout").asOpt[Long].getOrElse(30000L)),
      )))
    }
  }

  protected def saveSource(ws: Workspace, form: JsObject, existing: Option[JsObject])(using call: AiStudioApiRequest): Future[JsObject] = {
    writable(ws)
    val prev = existing.getOrElse(Json.obj())
    val name = string(form, "name").orElse(prev.select("name").asOptString).map(_.trim).getOrElse("")
    if (name.isEmpty) throw badRequest("'name' is required")
    val transport = sourceTransportFrom(form, prev)
    val base = existing.getOrElse(McpConnectors.template())
    val entity = base ++ Json.obj(
      "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
      "id" -> existing.map(McpConnectors.idOf).getOrElse(entityIdOf("mcp-connector")),
      "name" -> name,
      "description" -> (if (has(form, "description")) string(form, "description").getOrElse("") else prev.select("description").asOptString.getOrElse("")),
      "enabled" -> boolean(form, "enabled").getOrElse(prev.select("enabled").asOptBoolean.getOrElse(true)),
      "tags" -> prev.select("tags").asOpt[JsArray].getOrElse(Json.arr()).as[JsValue],
      "metadata" -> (objOf(prev.select("metadata")) ++ workspaceMetadata(ws.id, "source", MetaSourceKind -> (if (transport.select("kind").asOptString.contains("openapi")) "openapi" else "mcp"))),
      "transport" -> transport,
      "forward_auth" -> boolean(form, "forward_auth").getOrElse(prev.select("forward_auth").asOptBoolean.getOrElse(false)),
      // what the upstream activity of the studio reads
      "audit_events" -> true,
      // the server behind sees who the client says the call is for (ChatGPT: its end user, its conversation) and the
      // request id, as if the client called it: on for a studio source unless turned off
      "forward_client_hints" -> boolean(form, "forward_client_hints").getOrElse(prev.select("forward_client_hints").asOptBoolean.getOrElse(existing.isEmpty)),
    )
    for {
      saved <- if (existing.isDefined) McpConnectors.update(entity) else McpConnectors.create(entity)
      servers <- serversOf(ws.id)
    } yield sourceJson(saved, servers)
  }

  protected def deleteSource(ws: Workspace, rid: String)(using call: AiStudioApiRequest): Future[Unit] =
    for {
      _ <- Future.successful(writable(ws))
      _ <- workspaceSource(ws, rid)
      servers <- serversOf(ws.id)
      // the servers using it stop using it
      _ <- sequentially(servers.filter(s => stringsOf(s.select("config").select("mcp_refs")).contains(rid))) { s =>
        val c = configOf(s)
        McpVirtualServers.update(s ++ Json.obj("config" -> (c ++ Json.obj(
          "mcp_refs" -> stringsOf(c.select("mcp_refs")).filterNot(_ == rid),
          "connector_options" -> (objOf(c.select("connector_options")) - rid),
        ))))
      }
      _ <- McpConnectors.delete(rid)
    } yield ()

  // what the upstream of a source answers, before it is saved: the server it is and its tools
  protected def probeSource(ws: Workspace, form: JsObject)(using call: AiStudioApiRequest): Future[JsObject] = {
    writable(ws)
    val transport = McpConnectorTransport.format.reads(sourceTransportFrom(form, Json.obj())).get
    val connector = McpConnector(
      id = s"probe-${randomId(12)}",
      enabled = true,
      name = "mcp-studio-probe",
      transport = transport,
    )
    val attrs = TypedMap.empty
    // an answer without a `tools` list is no MCP server (a 404, a web page…)
    val toolsF: Future[Seq[JsValue]] =
      if (connector.isRawHttpTransport) connector.rawHttpRpc("tools/list", Json.obj(), attrs).map { result =>
        (result \ "tools").asOpt[Seq[JsValue]].getOrElse(throw new RuntimeException("this url does not answer like an MCP server (no tools list)"))
      }
      else connector.listTools(attrs).map(_.map(McpSupport.toolSpecToJson))
    toolsF.map { tools =>
      Json.obj("ok" -> true, "tools" -> JsArray(tools.map(t => Json.obj(
        "name" -> t.select("name").asOptString.getOrElse("").json,
        "title" -> t.select("title").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
        "description" -> t.select("description").asOptString.getOrElse("").json,
        "has_app" -> (t.select("_meta").select("ui").select("resourceUri").asOptString.isDefined || t.select("_meta").select("openai/outputTemplate").asOptString.isDefined),
      ))))
    }.recover { case e: Throwable =>
      Json.obj("ok" -> false, "error" -> Option(e.getMessage).getOrElse(e.getClass.getSimpleName).json)
    }
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // api keys
  /////////////////////////////////////////////////////////////////////////////////////////////////

  protected def authorizationsOf(apikey: JsValue): Seq[JsObject] = apikey.select("authorizations").asOpt[Seq[JsObject]].getOrElse(Seq.empty)

  protected def authorizedRoutesOf(apikey: JsValue): Seq[String] =
    authorizationsOf(apikey).filter(_.select("kind").asOptString.contains("route")).flatMap(_.select("id").asOptString)

  private def validUntilOf(apikey: JsValue): Option[Long] = apikey.select("validUntil").asOpt[Long]

  private def validUntilFrom(form: JsObject): Option[Long] = form.value.get("valid_until") match {
    case None | Some(JsNull) => None
    case Some(JsNumber(n)) => Some(n.toLong)
    case Some(JsString(s)) if s.trim.isEmpty => None
    case Some(JsString(s)) =>
      Some(Try(Instant.parse(s.trim).toEpochMilli)
        .orElse(Try(LocalDate.parse(s.trim).plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant.toEpochMilli - 1))
        .getOrElse(throw badRequest("'valid_until' must be an ISO-8601 date, like 2027-01-31 or 2027-01-31T18:00:00Z")))
    case Some(_) => throw badRequest("'valid_until' must be an ISO-8601 date or null")
  }

  // a key given every server of its workspace, the ones made after it too
  protected val MetaAllServers = "mcp_studio_all_servers"
  // the usage of a key counts for its owner, the way AI Studio says it (the audit reads it as `apikey_owner`)
  private val MetaOwner = ApikeyOwner.MetadataKey
  private val OwnerPattern = "^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+$".r

  private def defaultQuotas(config: McpStudioConfig): (Long, Long, Long) =
    (config.quota("default_throttling_quota"), config.quota("default_daily_quota"), config.quota("default_monthly_quota"))

  private def usesWorkspaceQuotas(apikey: JsValue, config: McpStudioConfig): Boolean = {
    val (t, d, m) = defaultQuotas(config)
    apikey.select("throttlingQuota").asOpt[Long].forall(_ == t) && apikey.select("dailyQuota").asOpt[Long].forall(_ == d) &&
      apikey.select("monthlyQuota").asOpt[Long].forall(_ == m)
  }

  protected def apikeyJson(apikey: JsObject, servers: Seq[JsObject]): JsObject = {
    val clientId = apikey.select("clientId").asString
    val routes = authorizedRoutesOf(apikey)
    Json.obj(
      "client_id" -> clientId,
      "client_secret" -> apikey.select("clientSecret").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "bearer" -> apikey.select("bearer").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      "name" -> apikey.select("clientName").asOptString.getOrElse(clientId),
      "description" -> apikey.select("description").asOptString.getOrElse(""),
      "enabled" -> apikey.select("enabled").asOptBoolean.getOrElse(true),
      "valid_until" -> validUntilOf(apikey).map(v => JsString(Instant.ofEpochMilli(v).toString)).getOrElse(JsNull).as[JsValue],
      "expired" -> validUntilOf(apikey).exists(_ <= System.currentTimeMillis()),
      "owner" -> metaOf(apikey, MetaOwner).map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "all_servers" -> metaOf(apikey, MetaAllServers).contains("true"),
      "servers" -> servers.filter(s => routes.contains(metaOf(s, MetaRoute).getOrElse(routeIdOfServer(McpVirtualServers.idOf(s))))).map(McpVirtualServers.idOf),
      "scopes" -> metaOf(apikey, "mcp_scopes").toSeq.flatMap(_.split("[,\\s]+")).map(_.trim).filter(_.nonEmpty),
      "uses_workspace_quotas" -> usesWorkspaceQuotas(apikey, McpStudioConfig.current(environment)),
      "quotas" -> Json.obj(
        "throttling_quota" -> apikey.select("throttlingQuota").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
        "daily_quota" -> apikey.select("dailyQuota").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
        "monthly_quota" -> apikey.select("monthlyQuota").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
      ),
    )
  }

  protected def workspaceApikey(ws: Workspace, clientId: String)(using call: AiStudioApiRequest): Future[JsObject] =
    Apikeys.get(clientId).map {
      case Some(k) if metaOf(k, MetaWorkspace).contains(ws.id) => k
      case _ => throw notFound("api key not found")
    }

  protected def saveApikey(ws: Workspace, form: JsObject, existing: Option[JsObject])(using call: AiStudioApiRequest): Future[JsObject] = {
    writable(ws)
    val config = McpStudioConfig.current(environment)
    val prev = existing.getOrElse(Json.obj())
    val name = string(form, "name").orElse(prev.select("clientName").asOptString).map(_.trim).getOrElse("")
    if (name.isEmpty) throw badRequest("'name' is required")
    val validUntil = if (has(form, "valid_until")) validUntilFrom(form) else validUntilOf(prev)
    val expired = validUntilOf(prev).exists(_ <= System.currentTimeMillis())
    // an expired key reads as disabled: a new date enables it again, unless `enabled` says otherwise
    val revived = existing.isDefined && expired && has(form, "valid_until") && !validUntil.exists(_ <= System.currentTimeMillis())
    val enabled = boolean(form, "enabled").getOrElse(revived || prev.select("enabled").asOptBoolean.getOrElse(true))
    // `quotas`: an object overrides the defaults of the studio, null goes back to them, absent keeps the current ones
    val defaults = defaultQuotas(config)
    val current = (prev.select("throttlingQuota").asOpt[Long].getOrElse(defaults._1), prev.select("dailyQuota").asOpt[Long].getOrElse(defaults._2),
      prev.select("monthlyQuota").asOpt[Long].getOrElse(defaults._3))
    val quotas = form.value.get("quotas") match {
      case None => current
      case Some(JsNull) => defaults
      case Some(q: JsObject) =>
        (number(q, "throttling_quota").map(_.toLong).getOrElse(current._1), number(q, "daily_quota").map(_.toLong).getOrElse(current._2),
          number(q, "monthly_quota").map(_.toLong).getOrElse(current._3))
      case Some(_) => throw badRequest("'quotas' must be an object or null")
    }
    if (Seq(quotas._1, quotas._2, quotas._3).exists(_ < 0)) throw badRequest("a quota can not be negative")
    // `owner`: the email the usage of the key counts for, null makes it a workspace key, absent keeps the current one
    val owner = if (has(form, "owner")) string(form, "owner").map(_.trim).filter(_.nonEmpty) else metaOf(prev, MetaOwner)
    if (owner.exists(o => !OwnerPattern.matches(o))) throw badRequest("'owner' must be an email")
    // `all_servers`: every server protected by api keys, the ones made later too
    val allServers = boolean(form, "all_servers").getOrElse(metaOf(prev, MetaAllServers).contains("true"))
    for {
      servers <- serversOf(ws.id)
      keyed = servers.filter(s => metaOf(s, MetaAuth).forall(_ == "apikey"))
      selected = if (allServers) keyed.map(McpVirtualServers.idOf) else strings(form, "servers").getOrElse {
        val routes = authorizedRoutesOf(prev)
        servers.filter(s => routes.contains(metaOf(s, MetaRoute).getOrElse(""))).map(McpVirtualServers.idOf)
      }
      _ = selected.filterNot(servers.map(McpVirtualServers.idOf).contains).headOption.foreach(s => throw badRequest(s"the server '$s' does not belong to this workspace"))
      scopes = strings(form, "scopes").map(_.map(_.trim).filter(_.nonEmpty)).getOrElse(metaOf(prev, "mcp_scopes").toSeq.flatMap(_.split("[,\\s]+")).filter(_.nonEmpty))
      base = existing.getOrElse(Apikeys.template())
      apikey = (base ++ Json.obj(
        "_loc" -> prev.select("_loc").asOpt[JsObject].getOrElse(ws.location).as[JsObject],
        "clientName" -> name,
        "description" -> (if (has(form, "description")) string(form, "description").getOrElse("") else prev.select("description").asOptString.getOrElse("")),
        "enabled" -> enabled,
        "validUntil" -> validUntil.map(v => JsNumber(v)).getOrElse(JsNull).as[JsValue],
        // only the routes of the servers it is given, never the defaults of the template
        "authorizations" -> JsArray(selected.flatMap(s => servers.find(x => McpVirtualServers.idOf(x) == s)).map(s => Json.obj("kind" -> "route", "id" -> metaOf(s, MetaRoute).getOrElse(routeIdOfServer(s.select("id").asString))))),
        "authorizedEntities" -> Json.arr(),
        "authorizedGroup" -> JsNull,
        "tags" -> (stringsOf(prev.select("tags")) :+ consumerTagOf(ws.id)).distinct,
        "metadata" -> ((objOf(prev.select("metadata")) - "mcp_scopes" - MetaOwner - MetaAllServers) ++ workspaceMetadata(ws.id, "apikey") ++
          (if (scopes.nonEmpty) Json.obj("mcp_scopes" -> scopes.mkString(",")) else Json.obj()) ++
          owner.map(o => Json.obj(MetaOwner -> o)).getOrElse(Json.obj()) ++
          (if (allServers) Json.obj(MetaAllServers -> "true") else Json.obj())),
        "throttlingQuota" -> quotas._1,
        "dailyQuota" -> quotas._2,
        "monthlyQuota" -> quotas._3,
        "readOnly" -> false,
        "allowClientIdOnly" -> false,
      )) - "bearer"
      saved <- if (existing.isDefined) Apikeys.update(apikey) else Apikeys.create(apikey)
    } yield apikeyJson(saved, servers)
  }

  // the keys given every server reach a server protected by api keys as soon as it exists
  protected def authorizeAllServersKeys(ws: Workspace, routeId: String)(using call: AiStudioApiRequest): Future[Unit] =
    Apikeys.list(ws.id).flatMap { keys =>
      sequentially(keys.filter(k => metaOf(k, MetaAllServers).contains("true") && !authorizedRoutesOf(k).contains(routeId))) { k =>
        Apikeys.update(k ++ Json.obj("authorizations" -> JsArray(authorizationsOf(k) :+ Json.obj("kind" -> "route", "id" -> routeId))))
      }
    }

  protected def resetApikeySecret(ws: Workspace, clientId: String)(using call: AiStudioApiRequest): Future[JsObject] =
    for {
      _ <- Future.successful(writable(ws))
      existing <- workspaceApikey(ws, clientId)
      fresh = Apikeys.template().select("clientSecret").asOptString.getOrElse(randomId(64))
      saved <- Apikeys.update(existing ++ Json.obj("clientSecret" -> fresh, "rotation" -> (objOf(existing.select("rotation")) - "nextSecret")))
      servers <- serversOf(ws.id)
    } yield apikeyJson(saved, servers)

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // routes
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private def withServer(f: (Workspace, JsObject) => Future[Result])(using r: AiStudioApiRequest): Future[Result] =
    withWorkspace(ws => workspaceServer(ws, r.param("sid")).flatMap(s => f(ws, s)))

  protected def serverRoutes: Seq[AdminExtensionAdminApiRoute] = Seq(
    // servers
    route("GET", "/workspaces/:id/servers") {
      withWorkspace(ws => listServers(ws).map(list => ok(JsArray(list))))
    },
    route("POST", "/workspaces/:id/servers", wantsBody = true) {
      withWorkspace(ws => saveServer(ws, call.form, None).map(s => Results.Created(s)))
    },
    route("GET", "/workspaces/:id/servers/:sid") {
      withWorkspace(ws => getServer(ws, call.param("sid")).map(ok))
    },
    route("PUT", "/workspaces/:id/servers/:sid", wantsBody = true) {
      withServer((ws, s) => saveServer(ws, call.form, Some(s)).map(ok))
    },
    route("DELETE", "/workspaces/:id/servers/:sid") {
      withWorkspace(ws => deleteServer(ws, call.param("sid")).map(_ => Results.NoContent))
    },
    route("POST", "/workspaces/:id/servers/:sid/_preview", wantsBody = true) {
      withServer((_, s) => previewServer(s, obj(call.form, "as").getOrElse(Json.obj())).map(ok))
    },
    route("POST", "/workspaces/:id/servers/:sid/_rpc", wantsBody = true) {
      // the playground calls the tools for real, as the studio: who cannot write the workspace cannot
      withServer((ws, s) => { writable(ws); callServer(s, call.form).map(ok) })
    },
    // sources
    route("GET", "/workspaces/:id/sources") {
      withWorkspace(ws => for {
        sources <- McpConnectors.list(ws.id)
        servers <- serversOf(ws.id)
      } yield ok(JsArray(sources.filter(isSource).map(s => sourceJson(s, servers)).sortBy(_.select("name").asString.toLowerCase))))
    },
    route("POST", "/workspaces/:id/sources", wantsBody = true) {
      withWorkspace(ws => saveSource(ws, call.form, None).map(s => Results.Created(s)))
    },
    route("POST", "/workspaces/:id/sources/_probe", wantsBody = true) {
      withWorkspace(ws => probeSource(ws, call.form).map(ok))
    },
    route("GET", "/workspaces/:id/sources/:rid") {
      withWorkspace(ws => for {
        source  <- workspaceSource(ws, call.param("rid"))
        servers <- serversOf(ws.id)
      } yield ok(sourceJson(source, servers)))
    },
    route("PUT", "/workspaces/:id/sources/:rid", wantsBody = true) {
      withWorkspace(ws => workspaceSource(ws, call.param("rid")).flatMap(s => saveSource(ws, call.form, Some(s))).map(ok))
    },
    route("DELETE", "/workspaces/:id/sources/:rid") {
      withWorkspace(ws => deleteSource(ws, call.param("rid")).map(_ => Results.NoContent))
    },
    // api keys
    route("GET", "/workspaces/:id/apikeys") {
      withWorkspace(ws => for {
        keys    <- Apikeys.list(ws.id)
        servers <- serversOf(ws.id)
      } yield ok(JsArray(keys.map(k => apikeyJson(k, servers)).sortBy(_.select("name").asString.toLowerCase))))
    },
    route("POST", "/workspaces/:id/apikeys", wantsBody = true) {
      withWorkspace(ws => saveApikey(ws, call.form, None).map(k => Results.Created(k)))
    },
    route("GET", "/workspaces/:id/apikeys/:kid") {
      withWorkspace(ws => for {
        key     <- workspaceApikey(ws, call.param("kid"))
        servers <- serversOf(ws.id)
      } yield ok(apikeyJson(key, servers)))
    },
    route("PUT", "/workspaces/:id/apikeys/:kid", wantsBody = true) {
      withWorkspace(ws => workspaceApikey(ws, call.param("kid")).flatMap(k => saveApikey(ws, call.form, Some(k))).map(ok))
    },
    route("POST", "/workspaces/:id/apikeys/:kid/_reset-secret") {
      withWorkspace(ws => resetApikeySecret(ws, call.param("kid")).map(ok))
    },
    route("DELETE", "/workspaces/:id/apikeys/:kid") {
      withWorkspace(ws => for {
        _ <- Future.successful(writable(ws))
        _ <- workspaceApikey(ws, call.param("kid"))
        _ <- Apikeys.delete(call.param("kid"))
      } yield Results.NoContent)
    },
  )
}

/** how the studio names itself to a server it calls (in the attributes of the call, read by the audit) */
object McpStudioClient {
  // the name the audit events of its calls carry as `client_name`
  val ClientKey: play.api.libs.typedmap.TypedKey[String] = otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.McpAuditHelper.ClientNameKey
  def name(as: JsObject): String = as.select("client").asOptString.filter(_.nonEmpty).getOrElse("mcp-studio-playground")
}
