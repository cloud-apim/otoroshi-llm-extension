package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins

import org.apache.pekko.actor.{Actor, ActorRef, PoisonPill, Props}
import org.apache.pekko.http.scaladsl.model.Uri
import org.apache.pekko.stream.scaladsl.{Flow, Sink, Source, SourceQueueWithComplete}
import org.apache.pekko.stream.{Materializer, OverflowStrategy}
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.ChatMessage
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{GuardrailItem, GuardrailResult, Guardrails}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{EventCaller, LlmToolFunction, McpApp, McpConnector, McpConnectorRules, McpSupport, McpVirtualServer}
import com.cloud.apim.otoroshi.extensions.aigateway.mcp.{McpProtocol, MetaMcpClient, MetaMcpTools, MetaServer, MetaTool}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{McpItemFilters, McpRestrictions}
import dev.langchain4j.agent.tool.ToolSpecification
import dev.langchain4j.mcp.client.McpResourceContents
import otoroshi.auth.OAuth2ModuleConfig
import otoroshi.env.Env
import otoroshi.events.AuditEvent
import otoroshi.models.{InHeader, InQueryParam, JWKSAlgoSettings, LocalJwtVerifier}
import otoroshi.next.plugins.{OIDCAuthToken, OIDCAuthTokenConfig}
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.api.*
import otoroshi.next.proxy.{NgExecutionReport, NgProxyEngineError, NgReportPluginSequence}
import otoroshi.security.IdGenerator
import otoroshi.utils.TypedMap
import otoroshi.utils.http.RequestImplicits.EnhancedRequestHeader
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.http.websocket.Message
import play.api.libs.json.*
import play.api.libs.streams.ActorFlow
import play.api.libs.ws.DefaultBodyWritables.writeableOf_urlEncodedSimpleForm
import play.api.libs.ws.WSBodyWritables.given
import play.api.libs.typedmap.TypedKey
import play.api.mvc.{Result, Results}

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success, Try}

object McpOAuthFilterUtils {

  val McpUserAuthTokenKey = TypedKey[String]("cloud-apim.ai-gateway.mcp.McpUserAuthToken")
  val McpGrantedScopesKey = TypedKey[Set[String]]("cloud-apim.ai-gateway.mcp.McpGrantedScopes")
  // who an introspected token was given to: its subject, else its client. No user is made of it
  val McpTokenSubjectKey = TypedKey[String]("cloud-apim.ai-gateway.mcp.McpTokenSubject")
  val sources = Seq(InHeader("Authorization", "Bearer "), InQueryParam("access_token"))

  // Extract granted OAuth scopes from token/introspection claims: `scope` (space-delimited string) and/or
  // `scp` (array). Used for scope→tool authorization (see McpProxyEndpointConfig.toolAllowedForScopes).
  def scopesFromClaims(claims: JsValue): Set[String] = {
    val fromScope = claims.select("scope").asOpt[String].map(_.split("\\s+").toSeq).getOrElse(Seq.empty)
    val fromScp   = claims.select("scp").asOpt[Seq[String]].getOrElse(Seq.empty)
    (fromScope ++ fromScp).map(_.trim).filter(_.nonEmpty).toSet
  }

  def scopesFromJwt(token: String): Set[String] = Try {
    val parts = token.split("\\.")
    if (parts.length < 2) Set.empty[String] else scopesFromClaims(parts(1).decodeBase64.parseJson)
  }.getOrElse(Set.empty)

  def unauthorizedResult(ctx: NgAccessContext, config: McpProxyEndpointConfig, oidcModule: OAuth2ModuleConfig)(using env: Env, ec: ExecutionContext): Result = {
    val realmName = oidcModule.cookieSuffix(ctx.route.legacy)
    val authPrmUrl = config.authPrmUrl.map(McpHostTemplate.resolve(_, ctx.request.theProtocol, ctx.request.theHost))
      .getOrElse(s"${ctx.request.theProtocol}://${ctx.request.theHost}/.well-known/oauth-protected-resource")
    Results.Status(401)(Json.obj("error" -> "unauthorized"))
      .withHeaders("WWW-Authenticate"-> s"""Bearer realm="${realmName}", resource_metadata="${authPrmUrl}"""")
      .as("application/json")
  }

  // RFC 7662 token introspection, implemented locally so it works against the published Otoroshi
  // 17.11.0 (no dependency on the core `introspectTokenSafe`). Mirrors the legacy core introspection.
  // TODO(otoroshi with introspectTokenSafe published): delete this and call oidcModule.introspectTokenSafe.
  def introspectToken(oidcModule: OAuth2ModuleConfig, token: String)(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] = {
    val clientSecret = Option(oidcModule.clientSecret).filterNot(_.trim.isEmpty)
    val builder      = env.MtlsWs.url(oidcModule.introspectionUrl, oidcModule.mtlsConfig)
    val future       = if (oidcModule.useJson) {
      builder.post(
        Json.obj("token" -> token, "client_id" -> oidcModule.clientId) ++
          clientSecret.map(s => Json.obj("client_secret" -> s)).getOrElse(Json.obj())
      )
    } else {
      builder.post(
        Map("token" -> token, "client_id" -> oidcModule.clientId) ++
          clientSecret.toSeq.map(s => ("client_secret" -> s))
      )(using writeableOf_urlEncodedSimpleForm)
    }
    future
      .map(resp => if (resp.status == 200 && (resp.json \ "active").asOpt[Boolean].getOrElse(false)) Some(resp.json) else None)
      .recover { case _ => None }
  }

  // Audience binding (RFC 8707): the token `aud` claim (string OR array) must name this MCP server.
  def audienceMatches(token: String, config: McpProxyEndpointConfig, ctx: NgAccessContext)(using env: Env): Boolean = {
    Try {
      val parts = token.split("\\.")
      if (parts.length < 2) false else audienceOfClaimsMatches(parts(1).decodeBase64.parseJson, config, ctx)
    }.getOrElse(false)
  }

  // the same check on claims already read: the ones of a JWT, or the answer of an introspection (RFC 7662)
  def audienceOfClaimsMatches(claims: JsValue, config: McpProxyEndpointConfig, ctx: NgAccessContext)(using env: Env): Boolean = {
    val audiences: Seq[String] = claims
      .select("aud")
      .asOpt[String]
      .map(a => Seq(a))
      .orElse(claims.select("aud").asOpt[Seq[String]])
      .getOrElse(Seq.empty)
      .map(_.trim)
      .filter(_.nonEmpty)
    val currentUrl             = s"${ctx.request.theProtocol}://${ctx.request.theHost}${ctx.request.thePath}"
    val matches                = audiences.exists(aud => config.allowedAudiences.contains(aud) || audienceNames(aud, currentUrl))
    if (!matches) McpRestrictions.onceAMinute(s"refused-audience:${ctx.route.id}") {
      val received = audiences.take(5).map(_.replaceAll("\\p{Cntrl}", " ").take(200)).mkString("'", "', '", "'")
      AiExtension.logger.warn(s"the MCP server of the route '${ctx.route.name}' (${ctx.route.id}) refuses a token made for $received: it is called on '$currentUrl'")
    }
    matches
  }

  // whether an audience is the url of a request, or the one of a parent path of it: same scheme, host and port
  def audienceNames(audience: String, url: String): Boolean = Try {
    val (aud, current) = (Uri(audience), Uri(url))
    val path = aud.path.toString.stripSuffix("/")
    aud.isAbsolute && !aud.authority.host.isEmpty && aud.authority.userinfo.isEmpty && aud.rawQueryString.isEmpty && aud.fragment.isEmpty &&
      aud.scheme.equalsIgnoreCase(current.scheme) &&
      aud.authority.host.address.equalsIgnoreCase(current.authority.host.address) &&
      aud.effectivePort == current.effectivePort &&
      (current.path.toString.stripSuffix("/") == path || current.path.toString.startsWith(s"$path/"))
  }.getOrElse(false)

  private def unreadableAudience(ctx: NgAccessContext)(using env: Env): NgAccess = {
    McpRestrictions.onceAMinute(s"unreadable-audience:${ctx.route.id}")(AiExtension.logger.error(
      s"the MCP server of the route '${ctx.route.name}' (${ctx.route.id}) refuses its calls: ${McpProxyEndpointConfig.UnreadableAudience}"
    ))
    NgAccess.NgDenied(Results.BadRequest(Json.obj("error" -> "the audience of the tokens can not be checked with the settings of this server")))
  }

  def access(ctx: NgAccessContext, internalName: String)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    ctx.cachedConfig(internalName)(McpProxyEndpointConfig.format).getOrElse(McpProxyEndpointConfig.default).resolve() match {
      case None         => NgAccess.NgDenied(McpProxyEndpointConfig.NotServed).vfuture
      case Some(config) => check(ctx, config)
    }
  }

  // the check of a server served by a plugin without a step of access (the unified api)
  def access(ctx: NgbBackendCallContext, config: McpProxyEndpointConfig)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    if (!config.enforceOAuth) NgAccess.NgAllowed.vfuture
    else check(NgAccessContext(
      snowflake = ctx.snowflake,
      request = ctx.rawRequest,
      route = ctx.route,
      user = ctx.user,
      apikey = ctx.apikey,
      config = ctx.config,
      attrs = ctx.attrs,
      globalConfig = ctx.globalConfig,
      report = NgExecutionReport(ctx.snowflake, reporting = false),
      sequence = NgReportPluginSequence(0, "access", 0L, 0L, 0L, 0L, Seq.empty),
      markPluginItem = (_, _, _, _) => (),
    ), config)
  }

  // `config` is the one of the server, once resolved
  private def check(ctx: NgAccessContext, config: McpProxyEndpointConfig)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    config.authModuleRef match {
      case None if !config.enforceOAuth => NgAccess.NgAllowed.vfuture
      case None                            => NgAccess.NgDenied(Results.BadRequest(Json.obj("error" -> "no auth. module setup"))).vfuture
      case Some(_) if !config.enforceOAuth => NgAccess.NgAllowed.vfuture
      // a hybrid server (some tools open to everyone) lets a call without a token through: it only gets the open
      // tools. A call with a token has it checked as on any OAuth2 server
      case Some(_) if config.hybrid && sources.forall(_.token(ctx.request).isEmpty) => NgAccess.NgAllowed.vfuture
      case Some(authModuleId)              =>
        env.proxyState.authModule(authModuleId) match {
          case None    => NgAccess.NgDenied(Results.BadRequest(Json.obj("error" -> "auth. module not found"))).vfuture
          case Some(m) =>
            m match {
              // the userinfo endpoint does not say who a token was made for
              case _: OAuth2ModuleConfig if config.audienceUnreadable => unreadableAudience(ctx).vfuture
              case oidcModule: OAuth2ModuleConfig if config.opaqueToken => {
                // opaque (non-JWT) access token: validate remotely via the IdP (userinfo endpoint),
                // no local JWT signature verification. The audience is the one of the introspection.
                val customResult = unauthorizedResult(ctx, config, oidcModule)
                sources.iterator.map(s => s.token(ctx.request).map(t => (s, t))).collectFirst { case Some(tuple) =>
                  tuple
                } match {
                  case None             =>
                    NgAccess.NgDenied(customResult).vfuture
                  case Some((_, token)) =>
                    ctx.attrs.put(McpUserAuthTokenKey -> token)
                    if (config.useIntrospection) {
                      // RFC 7662 introspection, self-contained so it runs on stock Otoroshi 17.11.0.
                      // TODO(otoroshi with introspectTokenSafe published): replace this block by delegating
                      //   to core — add `useIntrospection = true` to OIDCAuthTokenConfig in the userinfo
                      //   branch below and reuse it (getSession then routes to introspection).
                      introspectToken(oidcModule, token).map {
                        case Some(resp) if config.validateAudience && !audienceOfClaimsMatches(resp, config, ctx) => NgAccess.NgDenied(customResult)
                        case Some(resp) =>
                          ctx.attrs.put(McpGrantedScopesKey -> scopesFromClaims(resp))
                          resp.select("sub").asOpt[String].map(_.trim).filter(_.nonEmpty).map(s => s"sub:$s")
                            .orElse(resp.select("client_id").asOpt[String].map(_.trim).filter(_.nonEmpty).map(c => s"client:$c"))
                            .foreach(subject => ctx.attrs.put(McpTokenSubjectKey -> subject))
                          NgAccess.NgAllowed
                        case None       => NgAccess.NgDenied(customResult)
                      }
                    } else {
                      // opaque token validated via the IdP userinfo endpoint (works on stock Otoroshi)
                      OIDCAuthToken
                        .getSession(
                          ctx,
                          oidcModule,
                          OIDCAuthTokenConfig(
                            ref = authModuleId,
                            opaque = true,
                            fetchUserProfile = true,
                            validateAudience = false,
                            headerName = "Authorization"
                          ),
                          Some(token)
                        )
                        .map {
                          case Left(_) => NgAccess.NgDenied(customResult)
                          case Right(r)     => r
                        }
                    }
                }
              }
              case oidcModule: OAuth2ModuleConfig if oidcModule.jwtVerifier.isDefined => {
                val customResult = unauthorizedResult(ctx, config, oidcModule)
                val verifier     = LocalJwtVerifier()
                  .copy(
                    enabled = true,
                    algoSettings = oidcModule.jwtVerifier.get
                  )
                sources.iterator.map(s => s.token(ctx.request).map(t => (s, t))).collectFirst { case Some(tuple) =>
                  tuple
                } match {
                  case None                  =>
                    NgAccess
                      .NgDenied(customResult)
                      .vfuture
                  case Some((source, token)) =>
                    verifier
                      .copy(source = source)
                      .verifyGen[NgAccess](
                        ctx.request,
                        ctx.route.legacy,
                        ctx.apikey,
                        ctx.user,
                        ctx.attrs.get(otoroshi.plugins.Keys.ElCtxKey).getOrElse(Map.empty),
                        ctx.attrs
                      ) { _ =>
                        ctx.attrs.put(McpUserAuthTokenKey -> token)
                        ctx.attrs.put(McpGrantedScopesKey -> scopesFromJwt(token))
                        // Audience binding (RFC 8707) done locally so it accepts `aud` as a string OR an
                        // array on stock Otoroshi 17.11.0 (core getSession only checks a single-string aud).
                        // TODO(otoroshi with array-aware getSession published): drop the audienceMatches
                        //   check and pass `validateAudience = config.validateAudience` to getSession below.
                        if (config.validateAudience && !audienceMatches(token, config, ctx)) {
                          Future.successful[Either[Result, NgAccess]](Left(customResult))
                        } else {
                          OIDCAuthToken.getSession(
                            ctx,
                            oidcModule,
                            OIDCAuthTokenConfig(
                              ref = authModuleId,
                              opaque = false,
                              fetchUserProfile = true,
                              validateAudience = false,
                              headerName = "Authorization"
                            ),
                            Some(token)
                          )
                        }
                      }
                      .map {
                        case Left(_) => NgAccess.NgDenied(customResult)
                        case Right(r)     => r
                      }
                }
              }
              case _                                                                  =>
                NgAccess
                  .NgDenied(
                    Results.BadRequest(
                      Json.obj("error" -> "auth. module not an oidc module or does not have jwt verification settings")
                    )
                  )
                  .vfuture
            }
        }
    }
  }
}

// A resource served directly by an MCP virtual server (as opposed to one aggregated from an upstream
// McpConnector). The content is either inline (text or base64 blob) or fetched on the fly from a URL at
// resources/read time. url/headers/text are EL-evaluated per request, and {input_token} can be injected when
// forwardAuth is set (same convention as McpConnector headers).
case class McpStaticResource(
  uri: String,
  name: String,
  title: Option[String] = None,
  description: Option[String] = None,
  mimeType: Option[String] = None,
  annotations: Option[JsObject] = None, // MCP `annotations`
  meta: Option[JsObject] = None,        // MCP `_meta`
  // content source, by priority: url > blob > text
  text: Option[String] = None,          // inline text content
  blob: Option[String] = None,          // inline binary content (base64)
  url: Option[String] = None,           // content fetched on the fly
  urlAs: String = "text",               // "text" | "blob": how to return the fetched bytes
  headers: Map[String, String] = Map.empty,
  forwardAuth: Boolean = false,         // inject {input_token} into url/headers
  timeout: FiniteDuration = 30.seconds,
) {
  def json: JsValue = McpStaticResource.format.writes(this)

  // entry returned by resources/list (optional fields omitted when absent, per MCP spec)
  def listJson: JsObject = Json.obj("uri" -> uri, "name" -> name) ++
    title.map(t => Json.obj("title" -> t)).getOrElse(Json.obj()) ++
    description.map(d => Json.obj("description" -> d)).getOrElse(Json.obj()) ++
    mimeType.map(m => Json.obj("mimeType" -> m)).getOrElse(Json.obj()) ++
    annotations.map(a => Json.obj("annotations" -> a)).getOrElse(Json.obj()) ++
    meta.map(m => Json.obj("_meta" -> m)).getOrElse(Json.obj())

  private def metaJson: JsObject = meta.map(m => Json.obj("_meta" -> m)).getOrElse(Json.obj())
  private def withMime(o: JsObject, contentType: Option[String]): JsObject =
    mimeType.orElse(contentType.filter(_.nonEmpty)).map(m => o ++ Json.obj("mimeType" -> m)).getOrElse(o)

  private def hostAllowed(u: String, allowedHosts: Seq[String]): Boolean = {
    if (allowedHosts.isEmpty) true else {
      val host = Try(Uri(u).authority.host.address()).getOrElse("")
      allowedHosts.exists(p => otoroshi.utils.RegexPool.apply(p).matches(host))
    }
  }

  // contents entry returned by resources/read for this resource (a single content block).
  // emitAudit gates the McpResourceFetchAudit event for the outbound url fetch (metrics are always recorded).
  def read(attrs: TypedMap, allowedHosts: Seq[String], emitAudit: Boolean = false)(using env: Env, ec: ExecutionContext): Future[JsObject] = {
    val base = Json.obj("uri" -> uri)
    url match {
      case Some(rawUrl) =>
        val inputToken: String = if (forwardAuth) {
          attrs.get(McpOAuthFilterUtils.McpUserAuthTokenKey)
            .orElse(attrs.get(otoroshi.plugins.Keys.RequestKey).flatMap(_.headers.get("Authorization")).map(_.replaceFirst("Bearer ", "")))
            .getOrElse("--")
        } else "--"
        def render(s: String): String = {
          val ev = s.evaluateEl(attrs)
          if (forwardAuth) ev.replace("{input_token}", inputToken) else ev
        }
        val finalUrl = render(rawUrl)
        val finalHeaders = headers.view.mapValues(render).toSeq
        if (!hostAllowed(finalUrl, allowedHosts)) {
          McpStaticResource.markFetchMetrics(0L, isError = true)
          if (emitAudit) McpStaticResource.emitFetch(uri, finalUrl, 0L, None, Some("host not allowed"), attrs)
          Future.successful(withMime(base, None) ++ Json.obj("text" -> s"fetching resource is not allowed for this host") ++ metaJson)
        } else {
          val start = System.currentTimeMillis()
          env.Ws.url(finalUrl).withHttpHeaders(finalHeaders*).withRequestTimeout(timeout).get().map { resp =>
            val dur = System.currentTimeMillis() - start
            val isErr = resp.status >= 400
            McpStaticResource.markFetchMetrics(dur, isErr)
            if (emitAudit) McpStaticResource.emitFetch(uri, finalUrl, dur, Some(resp.status), if (isErr) Some(s"status ${resp.status}") else None, attrs)
            val ct = Option(resp.contentType)
            if (urlAs == "blob") withMime(base, ct) ++ Json.obj("blob" -> resp.bodyAsBytes.encodeBase64.utf8String) ++ metaJson
            else withMime(base, ct) ++ Json.obj("text" -> (resp.body: String)) ++ metaJson
          }.recover { case e =>
            val dur = System.currentTimeMillis() - start
            McpStaticResource.markFetchMetrics(dur, isError = true)
            if (emitAudit) McpStaticResource.emitFetch(uri, finalUrl, dur, None, Some(e.getMessage), attrs)
            withMime(base, None) ++ Json.obj("text" -> s"error fetching resource: ${e.getMessage}") ++ metaJson
          }
        }
      case None => blob match {
        case Some(b) => Future.successful(withMime(base, None) ++ Json.obj("blob" -> b) ++ metaJson)
        case None =>
          val rendered: String = text.map(_.evaluateEl(attrs)).getOrElse("")
          Future.successful(withMime(base, None) ++ Json.obj("text" -> rendered) ++ metaJson)
      }
    }
  }
}

object McpStaticResource {

  // Real-time metrics for the outbound fetch of a managed resource served from a `url` (always on when env
  // metrics are enabled, independent of the audit flag). Namespaced apart from mcp.client.* (connectors).
  def markFetchMetrics(durationMs: Long, isError: Boolean)(using env: Env): Unit = {
    if (!env.metricsEnabled) return
    env.metrics.counterInc("mcp.resource.fetch.calls")
    if (isError) env.metrics.counterInc("mcp.resource.fetch.errors")
    env.metrics.timerUpdate("mcp.resource.fetch.duration", durationMs, java.util.concurrent.TimeUnit.MILLISECONDS)
  }

  // Audit event for the outbound fetch of a managed resource (mirrors McpClientAudit but for the env.Ws fetch
  // that does not go through an McpConnector). Gated by the virtual server's emit_audit_events flag.
  def emitFetch(uri: String, url: String, duration: Long, httpStatus: Option[Int], error: Option[String], attrs: TypedMap)(using env: Env): Unit = {
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    val requestId = attrs.get(otoroshi.plugins.Keys.SnowFlakeKey)
    AuditEvent.generic("McpResourceFetchAudit") {
      Json.obj(
        "request_id" -> requestId.map(JsString.apply).getOrElse(JsNull).asValue,
        "resource_uri" -> uri,
        "fetch_url" -> url,
        "http_status" -> httpStatus.map(s => JsNumber(BigDecimal(s))).getOrElse(JsNull).asValue,
        "duration" -> duration,
        "status" -> (if (error.isEmpty) "success" else "error"),
        "error" -> error.map(_.json).getOrElse(JsNull).asValue,
        "user" -> EventCaller.user(user),
        "apikey" -> EventCaller.apikey(apikey),
        "route" -> EventCaller.route(route),
      )
    }.toAnalytics()
  }

  val format = new Format[McpStaticResource] {
    override def writes(o: McpStaticResource): JsValue = Json.obj(
      "uri" -> o.uri,
      "name" -> o.name,
      "title" -> o.title.map(_.json).getOrElse(JsNull).asValue,
      "description" -> o.description.map(_.json).getOrElse(JsNull).asValue,
      "mime_type" -> o.mimeType.map(_.json).getOrElse(JsNull).asValue,
      "annotations" -> o.annotations.getOrElse[JsValue](JsNull),
      "meta" -> o.meta.getOrElse[JsValue](JsNull),
      "text" -> o.text.map(_.json).getOrElse(JsNull).asValue,
      "blob" -> o.blob.map(_.json).getOrElse(JsNull).asValue,
      "url" -> o.url.map(_.json).getOrElse(JsNull).asValue,
      "url_as" -> o.urlAs,
      "headers" -> o.headers,
      "forward_auth" -> o.forwardAuth,
      "timeout" -> o.timeout.toMillis,
    )
    override def reads(json: JsValue): JsResult[McpStaticResource] = Try {
      McpStaticResource(
        uri = (json \ "uri").as[String],
        name = (json \ "name").asOpt[String].filter(_.trim.nonEmpty).getOrElse((json \ "uri").as[String]),
        title = (json \ "title").asOpt[String].filter(_.trim.nonEmpty),
        description = (json \ "description").asOpt[String].filter(_.trim.nonEmpty),
        mimeType = (json \ "mime_type").asOpt[String].filter(_.trim.nonEmpty),
        annotations = (json \ "annotations").asOpt[JsObject],
        meta = (json \ "meta").asOpt[JsObject].orElse((json \ "_meta").asOpt[JsObject]),
        text = (json \ "text").asOpt[String],
        blob = (json \ "blob").asOpt[String].filter(_.trim.nonEmpty),
        url = (json \ "url").asOpt[String].filter(_.trim.nonEmpty),
        urlAs = (json \ "url_as").asOpt[String].filter(_.trim.nonEmpty).getOrElse("text"),
        headers = (json \ "headers").asOpt[Map[String, String]].getOrElse(Map.empty),
        forwardAuth = (json \ "forward_auth").asOpt[Boolean].getOrElse(false),
        timeout = (json \ "timeout").asOpt[Long].map(_.millis).getOrElse(30.seconds),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

case class McpStaticPromptArgument(name: String, description: Option[String] = None, required: Boolean = false) {
  def json: JsObject = Json.obj("name" -> name, "required" -> required) ++
    description.map(d => Json.obj("description" -> d)).getOrElse(Json.obj())
}

object McpStaticPromptArgument {
  val format = new Format[McpStaticPromptArgument] {
    override def writes(o: McpStaticPromptArgument): JsValue = o.json
    override def reads(json: JsValue): JsResult[McpStaticPromptArgument] = Try {
      McpStaticPromptArgument(
        name = (json \ "name").as[String],
        description = (json \ "description").asOpt[String].filter(_.trim.nonEmpty),
        required = (json \ "required").asOpt[Boolean].getOrElse(false),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

case class McpStaticPromptMessage(role: String = "user", text: String) {
  def json: JsObject = Json.obj("role" -> role, "text" -> text)
}

object McpStaticPromptMessage {
  val format = new Format[McpStaticPromptMessage] {
    override def writes(o: McpStaticPromptMessage): JsValue = o.json
    override def reads(json: JsValue): JsResult[McpStaticPromptMessage] = Try {
      McpStaticPromptMessage(
        role = (json \ "role").asOpt[String].filter(_.trim.nonEmpty).getOrElse("user"),
        text = (json \ "text").asOpt[String].orElse((json \ "content" \ "text").asOpt[String]).getOrElse(""),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

// A prompt served directly by an MCP virtual server (as opposed to one aggregated from an upstream
// McpConnector). The message templates are EL-evaluated against the request attrs, then their {{argName}}
// placeholders are substituted with the values provided in the prompts/get call (the values are never evaluated).
//
// Its messages can instead be the ones of an entity of the extension, read at each prompts/get so a change of the
// entity reaches every server serving it: a prompt (`prompt_ref`, its text as one message of `role`, `user` by
// default) or a prompt template (`template_ref`, its messages). Their text is EL-evaluated first, then the arguments
// fill their `{{argName}}`, `@{argName}` and `@{arguments.argName}` placeholders (an argument is never evaluated).
// MCP has no system role: what is not `assistant` is a `user` message. A prompt whose entity is gone is not served.
case class McpStaticPrompt(
  name: String,
  title: Option[String] = None,
  description: Option[String] = None,
  arguments: Seq[McpStaticPromptArgument] = Seq.empty,
  messages: Seq[McpStaticPromptMessage] = Seq.empty,
  meta: Option[JsObject] = None, // MCP `_meta`
  promptRef: Option[String] = None,
  templateRef: Option[String] = None,
  role: Option[String] = None,
) {
  def json: JsValue = McpStaticPrompt.format.writes(this)

  private def states(using env: Env) = env.adminExtensions.extension[AiExtension].map(_.states)

  // a prompt of an entity is served while its entity exists
  def available(using env: Env): Boolean =
    promptRef.forall(id => states.flatMap(_.prompt(id)).isDefined) && templateRef.forall(id => states.flatMap(_.template(id)).isDefined)

  // entry returned by prompts/list
  def listJson: JsObject = Json.obj("name" -> name) ++
    title.map(t => Json.obj("title" -> t)).getOrElse(Json.obj()) ++
    description.map(d => Json.obj("description" -> d)).getOrElse(Json.obj()) ++
    Json.obj("arguments" -> JsArray(arguments.map(_.json))) ++
    meta.map(m => Json.obj("_meta" -> m)).getOrElse(Json.obj())

  // the messages of the entity it serves, as (role, text), not rendered yet
  private def entityMessages(using env: Env): Option[Seq[(String, String)]] = {
    def roleOf(r: String): String = if (r == "assistant") "assistant" else "user"
    promptRef.map { id =>
      states.flatMap(_.prompt(id)).map(p => Seq(roleOf(role.getOrElse("user")) -> p.prompt)).getOrElse(Seq.empty)
    }.orElse(templateRef.map { id =>
      states.flatMap(_.template(id)).map { t =>
        Try(Json.parse(t.template)).toOption.flatMap(_.asOpt[Seq[JsObject]]).getOrElse(Seq.empty).map { m =>
          val text = m.select("content").asOpt[JsValue] match {
            case Some(JsString(c)) => c
            case Some(JsArray(parts)) => parts.flatMap(_.select("text").asOpt[String]).mkString("\n")
            case _ => ""
          }
          roleOf(m.select("role").asOpt[String].getOrElse("user")) -> text
        }
      }.getOrElse(Seq.empty)
    })
  }

  // the placeholders of a text of an entity, filled with the arguments once the text was evaluated
  def fillArguments(text: String, args: Map[String, String]): String = {
    val known = arguments.map(_.name).toSet ++ args.keySet
    val braces = args.foldLeft(text) { case (acc, (k, v)) => acc.replace("{{" + k + "}}", v) }
    McpStaticPrompt.Placeholder.replaceAllIn(braces, m => {
      val key = m.group(1)
      if (known.contains(key)) java.util.regex.Matcher.quoteReplacement(args.getOrElse(key, "")) else java.util.regex.Matcher.quoteReplacement(m.matched)
    })
  }

  // prompts/get response payload (description + rendered messages)
  def getJson(args: Map[String, String], attrs: TypedMap)(using env: Env): JsObject = {
    // the text is evaluated first, then the arguments fill it: what a client sends is never evaluated
    def render(t: String): String = args.foldLeft(t.evaluateEl(attrs)) { case (acc, (k, v)) => acc.replace("{{" + k + "}}", v) }
    val rendered: Seq[(String, String)] = entityMessages match {
      case Some(fromEntity) => fromEntity.map { case (r, text) => r -> fillArguments(text.evaluateEl(attrs), args) }
      case None             => messages.map(m => m.role -> render(m.text))
    }
    Json.obj(
      "description" -> description.getOrElse("").json,
      "messages" -> JsArray(rendered.map { case (r, text) => Json.obj(
        "role" -> r,
        "content" -> Json.obj("type" -> "text", "text" -> text),
      ) }),
    ) ++ meta.map(m => Json.obj("_meta" -> m)).getOrElse(Json.obj())
  }
}

object McpStaticPrompt {
  // `@{name}` or `@{arguments.name}`
  val Placeholder = "@\\{\\s*(?:arguments\\.)?([A-Za-z0-9_.-]+)\\s*\\}".r

  val format = new Format[McpStaticPrompt] {
    override def writes(o: McpStaticPrompt): JsValue = Json.obj(
      "name" -> o.name,
      "title" -> o.title.map(_.json).getOrElse(JsNull).asValue,
      "description" -> o.description.map(_.json).getOrElse(JsNull).asValue,
      "arguments" -> JsArray(o.arguments.map(_.json)),
      "messages" -> JsArray(o.messages.map(_.json)),
      "meta" -> o.meta.getOrElse[JsValue](JsNull),
    ) ++ JsObject(Seq(
      // written only when set: the json of the prompts written in a server stays as it was
      o.promptRef.map(r => "prompt_ref" -> JsString(r)),
      o.templateRef.map(r => "template_ref" -> JsString(r)),
      o.role.map(r => "role" -> JsString(r)),
    ).flatten)
    override def reads(json: JsValue): JsResult[McpStaticPrompt] = Try {
      McpStaticPrompt(
        name = (json \ "name").as[String],
        title = (json \ "title").asOpt[String].filter(_.trim.nonEmpty),
        description = (json \ "description").asOpt[String].filter(_.trim.nonEmpty),
        arguments = (json \ "arguments").asOpt[Seq[JsValue]].getOrElse(Seq.empty).flatMap(v => McpStaticPromptArgument.format.reads(v).asOpt),
        messages = (json \ "messages").asOpt[Seq[JsValue]].getOrElse(Seq.empty).flatMap(v => McpStaticPromptMessage.format.reads(v).asOpt),
        meta = (json \ "meta").asOpt[JsObject].orElse((json \ "_meta").asOpt[JsObject]),
        promptRef = (json \ "prompt_ref").asOpt[String].map(_.trim).filter(_.nonEmpty),
        templateRef = (json \ "template_ref").asOpt[String].map(_.trim).filter(_.nonEmpty),
        role = (json \ "role").asOpt[String].map(_.trim).filter(_.nonEmpty),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

// Per-item overlays deep-merged onto the JSON of tools/prompts/resources/resource-templates at list time,
// whether the item comes from a connector or is managed. Keys are the item identity (tool/prompt/resource
// name, resource-template uriTemplate; resources also match by uri). The special key "*" applies to every item
// in the category (merged first, then the specific key on top). Lets you inject _meta/annotations (e.g. an
// mcp-app resource on a tool), tweak CSP, etc. without touching the upstream server. deepMerge semantics:
// nested objects are merged recursively, scalars and arrays are replaced.
case class McpItemOverlays(
  tools: Map[String, JsObject] = Map.empty,
  prompts: Map[String, JsObject] = Map.empty,
  resources: Map[String, JsObject] = Map.empty,
  resourceTemplates: Map[String, JsObject] = Map.empty,
) {
  def isEmpty: Boolean = tools.isEmpty && prompts.isEmpty && resources.isEmpty && resourceTemplates.isEmpty
  def json: JsValue = McpItemOverlays.format.writes(this)

  private def applyOverlay(m: Map[String, JsObject], keys: Seq[String], js: JsObject): JsObject = {
    if (m.isEmpty) js else {
      val patches = m.get("*").toSeq ++ keys.distinct.flatMap(k => m.get(k))
      patches.foldLeft(js)((acc, patch) => acc.deepMerge(patch))
    }
  }
  def applyTool(js: JsObject): JsObject = applyOverlay(tools, (js \ "name").asOpt[String].toSeq, js)
  def applyPrompt(js: JsObject): JsObject = applyOverlay(prompts, (js \ "name").asOpt[String].toSeq, js)
  def applyResource(js: JsObject): JsObject = applyOverlay(resources, Seq((js \ "name").asOpt[String], (js \ "uri").asOpt[String]).flatten, js)
  def applyResourceTemplate(js: JsObject): JsObject = applyOverlay(resourceTemplates, Seq((js \ "name").asOpt[String], (js \ "uriTemplate").asOpt[String]).flatten, js)

  // merge another set of overlays on top of this one (other wins, deep-merged on shared keys)
  def merge(other: McpItemOverlays): McpItemOverlays = {
    def mergeMaps(a: Map[String, JsObject], b: Map[String, JsObject]): Map[String, JsObject] = {
      (a.keySet ++ b.keySet).toSeq.map { k =>
        val merged = (a.get(k), b.get(k)) match {
          case (Some(x), Some(y)) => x.deepMerge(y)
          case (Some(x), None) => x
          case (None, Some(y)) => y
          case (None, None) => Json.obj()
        }
        k -> merged
      }.toMap
    }
    McpItemOverlays(
      tools = mergeMaps(tools, other.tools),
      prompts = mergeMaps(prompts, other.prompts),
      resources = mergeMaps(resources, other.resources),
      resourceTemplates = mergeMaps(resourceTemplates, other.resourceTemplates),
    )
  }
}

object McpItemOverlays {
  val empty = McpItemOverlays()
  private def readMap(json: JsValue, key: String): Map[String, JsObject] =
    (json \ key).asOpt[JsObject].map(_.value.flatMap { case (k, v) => v.asOpt[JsObject].map(o => (k, o)) }.toMap).getOrElse(Map.empty)
  val format = new Format[McpItemOverlays] {
    override def writes(o: McpItemOverlays): JsValue = Json.obj(
      "tools" -> JsObject(o.tools.toSeq),
      "prompts" -> JsObject(o.prompts.toSeq),
      "resources" -> JsObject(o.resources.toSeq),
      "resource_templates" -> JsObject(o.resourceTemplates.toSeq),
    )
    override def reads(json: JsValue): JsResult[McpItemOverlays] = Try {
      McpItemOverlays(
        tools = readMap(json, "tools"),
        prompts = readMap(json, "prompts"),
        resources = readMap(json, "resources"),
        resourceTemplates = readMap(json, "resource_templates"),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

// A single user-defined redaction rule: every match of `regex` in the targeted text is replaced by
// `replacement`. `name` is only used for documentation/UI. Applied deterministically (no LLM), so it can
// run on every tool argument and result without latency/cost.
case class McpRedactionRule(name: String, regex: String, replacement: String) {
  def json: JsValue = Json.obj("name" -> name, "regex" -> regex, "replacement" -> replacement)
}
object McpRedactionRule {
  val format = new Format[McpRedactionRule] {
    override def writes(o: McpRedactionRule): JsValue = o.json
    override def reads(json: JsValue): JsResult[McpRedactionRule] = Try {
      McpRedactionRule(
        name = json.select("name").asOpt[String].getOrElse(""),
        regex = json.select("regex").asString,
        replacement = json.select("replacement").asOpt[String].getOrElse("«redacted»"),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

// Zero-Trust MCP gateway controls, all opt-in. Three independent sub-features:
//   A. anti-rug-pull: fingerprint (hash) each tool's description/inputSchema and pin it (Trust-On-First-Use).
//      A later mutation of an already-pinned tool is flagged. `pinningEnforce` switches alert -> block.
//   B. guardrail scanning: run the existing guardrails engine against tool descriptions (at tools/list) and
//      tool results (at tools/call) to catch tool-poisoning / prompt-injection. `guardrailsEnforce` blocks.
//   C. redaction: deterministically mask PII/secrets in tool arguments (inbound) and results (outbound),
//      via built-in patterns and/or user rules.
// Each sub-feature defaults to OFF; blocking is always opt-in (default = monitor: alert + audit, non-breaking).
case class McpZeroTrustConfig(
  // A. anti-rug-pull
  pinningEnabled: Boolean = false,
  pinningEnforce: Boolean = false,
  pinnedHashes: Map[String, String] = Map.empty,
  pinningEpoch: Long = 0L,
  // B. guardrail scanning (reuses decorators.GuardrailItem: {id, config})
  descriptionGuardrails: Seq[GuardrailItem] = Seq.empty,
  resultGuardrails: Seq[GuardrailItem] = Seq.empty,
  guardrailsEnforce: Boolean = false,
  // C. redaction
  redactArguments: Boolean = false,
  redactResults: Boolean = false,
  redactionBuiltins: Seq[String] = Seq.empty,
  redactionRules: Seq[McpRedactionRule] = Seq.empty,
) {
  def isEmpty: Boolean = !pinningEnabled && descriptionGuardrails.isEmpty && resultGuardrails.isEmpty &&
    !redactArguments && !redactResults
  def json: JsValue = McpZeroTrustConfig.format.writes(this)
  def scanDescriptions: Boolean = descriptionGuardrails.nonEmpty
  def scanResults: Boolean = resultGuardrails.nonEmpty
  def redactionActive: Boolean = redactionBuiltins.nonEmpty || redactionRules.nonEmpty

  // merge another config on top of this one (override side wins): bools are OR'd, maps/seqs concatenated,
  // epoch takes the max. Mirrors the additive merge of the surrounding McpProxyEndpointConfig.
  def merge(o: McpZeroTrustConfig): McpZeroTrustConfig = McpZeroTrustConfig(
    pinningEnabled = pinningEnabled || o.pinningEnabled,
    pinningEnforce = pinningEnforce || o.pinningEnforce,
    pinnedHashes = pinnedHashes ++ o.pinnedHashes,
    pinningEpoch = math.max(pinningEpoch, o.pinningEpoch),
    descriptionGuardrails = if (o.descriptionGuardrails.nonEmpty) o.descriptionGuardrails else descriptionGuardrails,
    resultGuardrails = if (o.resultGuardrails.nonEmpty) o.resultGuardrails else resultGuardrails,
    guardrailsEnforce = guardrailsEnforce || o.guardrailsEnforce,
    redactArguments = redactArguments || o.redactArguments,
    redactResults = redactResults || o.redactResults,
    redactionBuiltins = (redactionBuiltins ++ o.redactionBuiltins).distinct,
    redactionRules = if (o.redactionRules.nonEmpty) o.redactionRules else redactionRules,
  )
}

object McpZeroTrustConfig {
  val empty = McpZeroTrustConfig()
  private def readGuardrails(json: JsValue, key: String): Seq[GuardrailItem] =
    json.select(key).asOpt[JsValue].map(Guardrails.readItems).getOrElse(Seq.empty)
  // what a virtual server is not saved with, in its `zero_trust` options
  def validateJson(json: JsValue): Either[String, Unit] =
    Seq("description_guardrails", "result_guardrails").map(key => Guardrails.validateJson(s"zero_trust.$key", json.select(key).asOpt[JsValue]))
      .find(_.isLeft).getOrElse(Right(()))
  val format = new Format[McpZeroTrustConfig] {
    override def writes(o: McpZeroTrustConfig): JsValue = Json.obj(
      "pinning_enabled" -> o.pinningEnabled,
      "pinning_enforce" -> o.pinningEnforce,
      "pinned_hashes" -> JsObject(o.pinnedHashes.toSeq.map { case (k, v) => (k, JsString(v)) }),
      "pinning_epoch" -> o.pinningEpoch,
      "description_guardrails" -> JsArray(o.descriptionGuardrails.map(_.json)),
      "result_guardrails" -> JsArray(o.resultGuardrails.map(_.json)),
      "guardrails_enforce" -> o.guardrailsEnforce,
      "redact_arguments" -> o.redactArguments,
      "redact_results" -> o.redactResults,
      "redaction_builtins" -> o.redactionBuiltins,
      "redaction_rules" -> JsArray(o.redactionRules.map(_.json)),
    )
    override def reads(json: JsValue): JsResult[McpZeroTrustConfig] = Try {
      McpZeroTrustConfig(
        pinningEnabled = json.select("pinning_enabled").asOptBoolean.getOrElse(false),
        pinningEnforce = json.select("pinning_enforce").asOptBoolean.getOrElse(false),
        pinnedHashes = json.select("pinned_hashes").asOpt[Map[String, String]].getOrElse(Map.empty),
        pinningEpoch = json.select("pinning_epoch").asOpt[Long].getOrElse(0L),
        descriptionGuardrails = readGuardrails(json, "description_guardrails"),
        resultGuardrails = readGuardrails(json, "result_guardrails"),
        guardrailsEnforce = json.select("guardrails_enforce").asOptBoolean.getOrElse(false),
        redactArguments = json.select("redact_arguments").asOptBoolean.getOrElse(false),
        redactResults = json.select("redact_results").asOptBoolean.getOrElse(false),
        redactionBuiltins = json.select("redaction_builtins").asOpt[Seq[String]].getOrElse(Seq.empty),
        redactionRules = json.select("redaction_rules").asOpt[Seq[JsValue]].getOrElse(Seq.empty).flatMap(v => McpRedactionRule.format.reads(v).asOpt),
      )
    } match {
      case Failure(ex) => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

/**
 * How a virtual server exposes the tools of one of its connectors: a prefix on their names (`github__`), names of
 * their own, and the tools it keeps. Without one, the tools of a connector are exposed as the connector lists them.
 */
case class McpConnectorExposure(
  prefix: Option[String] = None,
  // upstream name -> exposed name (wins over the prefix)
  rename: Map[String, String] = Map.empty,
  // the upstream names exposed, all of them when None
  tools: Option[Seq[String]] = None,
) {
  def json: JsValue = McpConnectorExposure.format.writes(this)
  def kept(upstream: String): Boolean = tools.forall(_.contains(upstream))
  def exposedName(upstream: String): String = rename.getOrElse(upstream, prefix.getOrElse("") + upstream)
  // the tools of the connector as the server exposes them
  def expose(tools: Seq[JsValue]): Seq[JsValue] = tools.flatMap {
    case o: JsObject =>
      val upstream = (o \ "name").asOpt[String].getOrElse("")
      if (kept(upstream)) Some(o ++ Json.obj("name" -> exposedName(upstream))) else None
    case other => Some(other)
  }
  // the upstream name of an exposed one, among the upstream names of the connector
  def upstreamOf(exposed: String, upstreams: Seq[String]): Option[String] = upstreams.find(u => kept(u) && exposedName(u) == exposed)
}

object McpConnectorExposure {
  val format = new Format[McpConnectorExposure] {
    override def writes(o: McpConnectorExposure): JsValue = Json.obj(
      "prefix" -> o.prefix.map(_.json).getOrElse(JsNull).asValue,
      "rename" -> o.rename,
      "tools" -> o.tools.map(t => JsArray(t.map(JsString.apply))).getOrElse(JsNull).asValue,
    )
    override def reads(json: JsValue): JsResult[McpConnectorExposure] = Try {
      McpConnectorExposure(
        prefix = json.select("prefix").asOptString.filter(_.nonEmpty),
        rename = json.select("rename").asOpt[Map[String, String]].getOrElse(Map.empty).filter { case (k, v) => k.nonEmpty && v.trim.nonEmpty },
        tools = json.select("tools").asOpt[Seq[String]],
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
  }
}

/**
 * An MCP App a virtual server serves, and the tools that show their result in it: those carry the `ui://` uri of the
 * app in their `_meta`, and the app is one of the resources of the server.
 */
case class McpAppBinding(appRef: String, tools: Seq[String] = Seq.empty) {
  def json: JsValue = Json.obj("app_ref" -> appRef, "tools" -> tools)
}

object McpAppBinding {
  val format = new Format[McpAppBinding] {
    override def writes(o: McpAppBinding): JsValue = o.json
    override def reads(json: JsValue): JsResult[McpAppBinding] = Try {
      McpAppBinding(
        appRef = json.select("app_ref").asString,
        tools = json.select("tools").asOpt[Seq[String]].getOrElse(Seq.empty).map(_.trim).filter(_.nonEmpty).distinct,
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
  }
}

// The tools an api key may use, whatever the server it calls: its `mcp_tools_include` and `mcp_tools_exclude` metadata,
// regular expressions on the name of the tool, comma separated. A blank or absent value restricts nothing; a tool has to
// match one of the included expressions (when there are some) and none of the excluded ones. It adds to the scopes and to
// the filters of the server: every one of them must allow the tool. An expression that does not compile matches nothing.
object McpKeyTools {
  val IncludeKey = "mcp_tools_include"
  val ExcludeKey = "mcp_tools_exclude"

  def patterns(metadata: Map[String, String], key: String): Seq[String] =
    metadata.get(key).toSeq.flatMap(_.split(",")).map(_.trim).filter(_.nonEmpty)

  def allows(metadata: Map[String, String], name: String): Boolean = {
    def matches(pattern: String): Boolean = Try(otoroshi.utils.RegexPool.regex(pattern).matches(name)).getOrElse(false)
    val include = patterns(metadata, IncludeKey)
    (include.isEmpty || include.exists(matches)) && !patterns(metadata, ExcludeKey).exists(matches)
  }
}

case class McpProxyEndpointConfig(
  serverRef: Option[String] = None,
  name: Option[String],
  version: Option[String],
  enforceOAuth: Boolean = false,
  // RFC 8707 audience binding: when true, the token `aud` claim must be the URL of this MCP server, or the one of a
  // parent path (see McpOAuthFilterUtils.audienceNames). Prevents token-passthrough / confused-deputy.
  // Defaults to false for backward compatibility; enable it for MCP-spec-compliant OAuth.
  validateAudience: Boolean = false,
  // the other audiences taken as the one of this server, for the identity providers that give a name instead of a url
  allowedAudiences: Seq[String] = Seq.empty,
  // Accept opaque (non-JWT) access tokens: validate them remotely (userinfo endpoint by default, or
  // RFC 7662 introspection when `useIntrospection` is set) instead of local JWT signature verification.
  // The audience is then the `aud` of the introspection; userinfo has none, so `validateAudience` needs
  // `useIntrospection` (see `audienceUnreadable`).
  opaqueToken: Boolean = false,
  // for opaque tokens, validate via the RFC 7662 introspection endpoint instead of userinfo.
  useIntrospection: Boolean = false,
  // scope→tool authorization (RBAC): tool name (or "*" as default) → required OAuth scopes; the caller
  // is allowed iff it was granted ALL of them. Tools with no entry are open. Empty map = no scope checks.
  toolScopes: Map[String, Seq[String]] = Map.empty,
  // per-tool result cache: tool name (or "*") → TTL in seconds. Only cacheable/idempotent tools should be
  // listed (opt-in). 0/absent = no caching. Only successful results are cached.
  toolCacheTtls: Map[String, Long] = Map.empty,
  // per-tool rate limit: tool name (or "*") → max calls per minute per consumer. 0/absent = no limit.
  toolRateLimits: Map[String, Long] = Map.empty,
  authModuleRef: Option[String] = None,
  authPrmUrl: Option[String] = None,
  functionRefs: Seq[String],
  mcpRefs: Seq[String],
  // meta mode: expose the referenced connectors through 5 virtualization tools instead of the full tool
  // list (list_servers / list_tools / get_tool_schema / search_tools / execute) - like the meta connector.
  exposeAsMeta: Boolean = false,
  // when meta mode is on, also enable embedding-based semantic search in `search_tools`
  metaSemanticSearch: Boolean = false,
  emitAuditEvents: Boolean = false,
  includeFunctions: Seq[String] = Seq.empty,
  excludeFunctions: Seq[String] = Seq.empty,
  includeResources: Seq[String] = Seq.empty,
  excludeResources: Seq[String] = Seq.empty,
  includeResourceTemplates: Seq[String] = Seq.empty,
  excludeResourceTemplates: Seq[String] = Seq.empty,
  includeResourceTemplateUris: Seq[String] = Seq.empty,
  excludeResourceTemplateUris: Seq[String] = Seq.empty,
  includePrompts: Seq[String] = Seq.empty,
  excludePrompts: Seq[String] = Seq.empty,
  allowRules: McpConnectorRules = McpConnectorRules.empty,
  disallowRules: McpConnectorRules = McpConnectorRules.empty,
  resources: Seq[McpStaticResource] = Seq.empty,
  resourceFetchAllowedHosts: Seq[String] = Seq.empty,
  prompts: Seq[McpStaticPrompt] = Seq.empty,
  overlays: McpItemOverlays = McpItemOverlays.empty,
  zeroTrust: McpZeroTrustConfig = McpZeroTrustConfig.empty,
  // MCP protocol revision exposed by the Streamable HTTP endpoint: "2025-11-25" (initialize handshake, default)
  // or "2026-07-28" (stateless, per-request metadata - legacy clients are still served on the same endpoint).
  protocolVersion: Option[String] = None,
  // 2026-07-28 only: `ttlMs` caching hint returned on cacheable results (discover, lists, resources/read).
  cacheTtlMs: Option[Long] = None,
  // what `initialize` (and `server/discover`) tells a client about using this server (the MCP `instructions` a
  // host gives its model). None: no instructions, as before.
  instructions: Option[String] = None,
  // connector id -> how its tools are exposed (prefix, names, selection). Empty: tools are exposed as listed.
  connectorOptions: Map[String, McpConnectorExposure] = Map.empty,
  // local functions answer a json object as `structuredContent` too, and a failure as `isError`. Off: text only.
  structuredResults: Boolean = false,
  // the resources of the http connectors are relayed as their server answers them (`_meta`, annotations, title…),
  // as their tools already are. Off: through the langchain4j client, as before.
  resourcesPassthrough: Boolean = false,
  // the arguments and the result of each call are kept for the audit trail (an `McpPayloadAudit` event, redacted
  // like the call when the zero-trust redaction is on). Off: only what the call was, as before.
  capturePayloads: Boolean = false,
  // the http request of each call is kept in its `McpAudit` event (`http`: method, host, path, query, headers, the
  // values holding a credential masked), so the audit trail shows what reached the gateway. Off: as before.
  auditHttpRequest: Boolean = false,
  // the MCP Apps the server serves, and the tools bound to them. Empty: no app, as before.
  appBindings: Seq[McpAppBinding] = Seq.empty,
  // what ChatGPT reads to publish the server in its app directory: each tool says how it is authenticated
  // (`securitySchemes`, and its `_meta` mirror), the tools needing scopes are listed to every caller, and a call
  // without them answers the OAuth challenge that makes ChatGPT ask the user to link their account
  // (`_meta["mcp/www_authenticate"]`). Off: tools are listed and refused by scopes as before.
  chatgptCompat: Boolean = false,
  // on a server enforcing OAuth2, the tools (names or patterns) anyone can call without signing in: a call without a
  // token is let through and only gets these (ChatGPT: a "mixed" app). Empty: every call needs a token, as before.
  publicTools: Seq[String] = Seq.empty,
  // the same for the resources and the templates (by name or by uri) and for the prompts: a caller that did not sign in
  // gets no other one, except the ones of the apps of the server bound to an open tool.
  publicResources: Seq[String] = Seq.empty,
  publicPrompts: Seq[String] = Seq.empty,
  // the virtual server this config was read from, set by `resolve` and never written: what is counted per server is
  // counted under it
  resolvedFrom: Option[String] = None,
  // the rules (allow, disallow) of the virtual server and the ones of the plugin, kept apart by `overriddenBy` as an item
  // has to pass both, and never written. Empty: the rules are `allowRules` and `disallowRules`
  ruleSets: Seq[(McpConnectorRules, McpConnectorRules)] = Seq.empty,
  // the filters to use in place of the ones above, never written: for the tools behind a connector of kind `meta`, that
  // also have to pass the ones of this connector
  itemFilters: Option[Seq[McpItemFilters]] = None,
) extends NgPluginConfig {
  def json: JsValue = McpProxyEndpointConfig.format.writes(this)
  def exposedProtocolVersion: String = protocolVersion.filter(McpProtocol.ExposableVersions.contains).getOrElse(McpProtocol.DefaultExposedVersion)
  def exposesModernProtocol: Boolean = McpProtocol.isModern(exposedProtocolVersion)

  // Merge this config (treated as the override/plugin side) on top of `base` (the McpVirtualServer entity).
  // Hybrid rule: a field overrides the base only when it carries a meaningful value — Option => Some wins,
  // Seq => non-empty wins, the two enable-flags are OR'd, and allow/disallow rules are added: an item has to pass the
  // ones of both sides.
  def overriddenBy(o: McpProxyEndpointConfig): McpProxyEndpointConfig = copy(
    serverRef = None,
    name = o.name.orElse(name),
    version = o.version.orElse(version),
    enforceOAuth = enforceOAuth || o.enforceOAuth,
    validateAudience = validateAudience || o.validateAudience,
    allowedAudiences = if (o.allowedAudiences.nonEmpty) o.allowedAudiences else allowedAudiences,
    opaqueToken = opaqueToken || o.opaqueToken,
    useIntrospection = useIntrospection || o.useIntrospection,
    toolScopes = toolScopes ++ o.toolScopes,
    toolCacheTtls = toolCacheTtls ++ o.toolCacheTtls,
    toolRateLimits = toolRateLimits ++ o.toolRateLimits,
    authModuleRef = o.authModuleRef.orElse(authModuleRef),
    authPrmUrl = o.authPrmUrl.orElse(authPrmUrl),
    functionRefs = if (o.functionRefs.nonEmpty) o.functionRefs else functionRefs,
    mcpRefs = if (o.mcpRefs.nonEmpty) o.mcpRefs else mcpRefs,
    exposeAsMeta = exposeAsMeta || o.exposeAsMeta,
    metaSemanticSearch = metaSemanticSearch || o.metaSemanticSearch,
    emitAuditEvents = emitAuditEvents || o.emitAuditEvents,
    includeFunctions = if (o.includeFunctions.nonEmpty) o.includeFunctions else includeFunctions,
    excludeFunctions = if (o.excludeFunctions.nonEmpty) o.excludeFunctions else excludeFunctions,
    includeResources = if (o.includeResources.nonEmpty) o.includeResources else includeResources,
    excludeResources = if (o.excludeResources.nonEmpty) o.excludeResources else excludeResources,
    includeResourceTemplates = if (o.includeResourceTemplates.nonEmpty) o.includeResourceTemplates else includeResourceTemplates,
    excludeResourceTemplates = if (o.excludeResourceTemplates.nonEmpty) o.excludeResourceTemplates else excludeResourceTemplates,
    includeResourceTemplateUris = if (o.includeResourceTemplateUris.nonEmpty) o.includeResourceTemplateUris else includeResourceTemplateUris,
    excludeResourceTemplateUris = if (o.excludeResourceTemplateUris.nonEmpty) o.excludeResourceTemplateUris else excludeResourceTemplateUris,
    includePrompts = if (o.includePrompts.nonEmpty) o.includePrompts else includePrompts,
    excludePrompts = if (o.excludePrompts.nonEmpty) o.excludePrompts else excludePrompts,
    allowRules = allowRules.merge(o.allowRules),
    disallowRules = disallowRules.merge(o.disallowRules),
    ruleSets = rulesApart ++ o.rulesApart,
    // resources are additive: override entries win, then base entries whose uri isn't overridden
    resources = o.resources ++ resources.filterNot(r => o.resources.exists(_.uri == r.uri)),
    resourceFetchAllowedHosts = if (o.resourceFetchAllowedHosts.nonEmpty) o.resourceFetchAllowedHosts else resourceFetchAllowedHosts,
    // prompts are additive: override entries win, then base entries whose name isn't overridden
    prompts = o.prompts ++ prompts.filterNot(p => o.prompts.exists(_.name == p.name)),
    // overlays are deep-merged (override wins on shared keys)
    overlays = overlays.merge(o.overlays),
    // zero-trust controls are merged additively (bools OR'd, maps/seqs concatenated, epoch maxed)
    zeroTrust = zeroTrust.merge(o.zeroTrust),
    protocolVersion = o.protocolVersion.orElse(protocolVersion),
    cacheTtlMs = o.cacheTtlMs.orElse(cacheTtlMs),
    instructions = o.instructions.orElse(instructions),
    connectorOptions = connectorOptions ++ o.connectorOptions,
    structuredResults = structuredResults || o.structuredResults,
    resourcesPassthrough = resourcesPassthrough || o.resourcesPassthrough,
    capturePayloads = capturePayloads || o.capturePayloads,
    auditHttpRequest = auditHttpRequest || o.auditHttpRequest,
    appBindings = if (o.appBindings.nonEmpty) o.appBindings else appBindings,
    chatgptCompat = chatgptCompat || o.chatgptCompat,
    publicTools = if (o.publicTools.nonEmpty) o.publicTools else publicTools,
    publicResources = if (o.publicResources.nonEmpty) o.publicResources else publicResources,
    publicPrompts = if (o.publicPrompts.nonEmpty) o.publicPrompts else publicPrompts,
  )

  def hybrid: Boolean = enforceOAuth && (publicTools.nonEmpty || publicResources.nonEmpty || publicPrompts.nonEmpty)

  // the audience of the tokens is asked for, and nothing says it: opaque tokens checked with the userinfo endpoint
  def audienceUnreadable: Boolean = enforceOAuth && validateAudience && opaqueToken && !useIntrospection
  private def isOpen(patterns: Seq[String], name: String): Boolean = patterns.exists(p => p == name || Try(otoroshi.utils.RegexPool.regex(p).matches(name)).getOrElse(false))
  def isPublicTool(name: String): Boolean = isOpen(publicTools, name)
  // a caller of a hybrid server that did not sign in
  def anonymous(attrs: TypedMap): Boolean = hybrid && attrs.get(McpOAuthFilterUtils.McpUserAuthTokenKey).isEmpty
  // whether a caller can call a tool: its scopes, or, signed out of a hybrid server, the tool being open
  def toolAllowedFor(name: String, attrs: TypedMap): Boolean =
    if (anonymous(attrs)) isPublicTool(name) else toolAllowedForScopes(name, grantedScopes(attrs))

  // whether a caller can reach a resource or a template (its uri template being its uri), and a prompt: all of them,
  // or, signed out of a hybrid server, the open ones
  def resourceAllowedFor(name: String, uri: String, attrs: TypedMap)(using env: Env): Boolean =
    !anonymous(attrs) || isOpen(publicResources, name) || isOpen(publicResources, uri) || openAppUris.contains(uri)
  def promptAllowedFor(name: String, attrs: TypedMap): Boolean = !anonymous(attrs) || isOpen(publicPrompts, name)

  // a client needs the app a tool is bound to, to show what this tool answers
  private def openAppUris(using env: Env): Seq[String] = {
    val open = appBindings.filter(_.tools.exists(isPublicTool)).map(_.appRef)
    if (open.isEmpty) Seq.empty else apps.filter(a => open.contains(a.id)).map(_.uri)
  }

  // whether the api key of the caller may use a tool (see McpKeyTools): a caller without one is not restricted
  def keyAllowsTool(name: String, attrs: TypedMap): Boolean =
    attrs.get(otoroshi.plugins.Keys.ApiKeyKey).forall(key => McpKeyTools.allows(key.metadata, name))

  // the scopes a tool needs: its own entry, or the "*" default
  def requiredScopes(toolName: String): Seq[String] =
    toolScopes.getOrElse(toolName, toolScopes.getOrElse("*", Seq.empty)).filterNot(_ == McpRestrictions.UnreadableScope)

  // how a tool is authenticated, the way ChatGPT reads it
  def withSecuritySchemes(tool: JsObject): JsObject = {
    if (!chatgptCompat) tool
    else {
      val name = (tool \ "name").asOpt[String].getOrElse("")
      val oauth = Json.obj("type" -> "oauth2", "scopes" -> requiredScopes(name))
      val schemes =
        if (!enforceOAuth) Json.arr(Json.obj("type" -> "noauth"))
        else if (hybrid && isPublicTool(name)) Json.arr(Json.obj("type" -> "noauth"), oauth)
        else Json.arr(oauth)
      tool ++ Json.obj("securitySchemes" -> schemes, "_meta" -> ((tool \ "_meta").asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj("securitySchemes" -> schemes)))
    }
  }

  // the answer to a call missing scopes, for ChatGPT: a tool error carrying the OAuth challenge of the server
  def insufficientScope(toolName: String, signedIn: Boolean = true): JsObject = {
    val scopes = requiredScopes(toolName)
    val challenge = Seq(
      authPrmUrl.filter(_.nonEmpty).map(u => s"resource_metadata=\"$u\""),
      Option.when(signedIn)("error=\"insufficient_scope\""),
      Option.when(scopes.nonEmpty)(s"scope=\"${scopes.mkString(" ")}\""),
      Some(if (signedIn) s"error_description=\"the tool '$toolName' needs the scopes ${scopes.mkString(", ")}\"" else s"error_description=\"the tool '$toolName' needs a signed in user\""),
    ).flatten.mkString("Bearer ", ", ", "")
    Json.obj(
      "isError" -> true,
      "content" -> Json.arr(Json.obj("type" -> "text", "text" -> (if (signedIn) s"The tool '$toolName' needs more access: link your account again to grant ${scopes.mkString(", ")}." else s"The tool '$toolName' needs you to sign in: link your account."))),
      "_meta" -> Json.obj("mcp/www_authenticate" -> Json.arr(challenge)),
    )
  }

  // the apps the server serves, the ones that still exist
  def apps(using env: Env): Seq[McpApp] = {
    if (appBindings.isEmpty) Seq.empty
    else {
      val states = env.adminExtensions.extension[AiExtension].get.states
      appBindings.flatMap(b => states.mcpApp(b.appRef)).distinctBy(_.id)
    }
  }

  // a tool (as exposed) bound to an app carries its `ui://` uri in its `_meta`
  def withAppMeta(tool: JsObject)(using env: Env): JsObject = {
    if (appBindings.isEmpty) tool
    else {
      val name = (tool \ "name").asOpt[String].getOrElse("")
      appBindings.find(_.tools.contains(name)).flatMap(b => env.adminExtensions.extension[AiExtension].get.states.mcpApp(b.appRef)) match {
        case None => tool
        case Some(app) => tool ++ Json.obj("_meta" -> (tool \ "_meta").asOpt[JsObject].getOrElse(Json.obj()).deepMerge(app.toolMeta))
      }
    }
  }

  // When `serverRef` points to a McpVirtualServer, start from its config and overlay these inline overrides. None when
  // this server does not exist or is disabled: nothing is served then. Without a ref, this config is the one served.
  def resolve()(using env: Env): Option[McpProxyEndpointConfig] = serverRef match {
    case None      => Some(this)
    case Some(ref) => McpProxyEndpointConfig.enabledServer(ref).map(server => server.config.overriddenBy(this).copy(resolvedFrom = server.id.some))
  }
  // whether the server a config was resolved from can still be served, for the connections that stay open
  def stillServed(using env: Env): Boolean = resolvedFrom.forall(id => McpProxyEndpointConfig.enabledServer(id).isDefined)

  private def rulesApart: Seq[(McpConnectorRules, McpConnectorRules)] =
    if (ruleSets.nonEmpty) ruleSets else Seq((allowRules, disallowRules)).filterNot(_ == (McpConnectorRules.empty, McpConnectorRules.empty))

  // what this server lets through: its lists of names, and each of its sets of rules. An item has to pass all of them,
  // on top of the filters of the connector it comes from
  lazy val filters: Seq[McpItemFilters] = itemFilters.getOrElse(McpItemFilters(
    includeFunctions = includeFunctions,
    excludeFunctions = excludeFunctions,
    includeResources = includeResources,
    excludeResources = excludeResources,
    includeResourceTemplates = includeResourceTemplates,
    excludeResourceTemplates = excludeResourceTemplates,
    includeResourceTemplateUris = includeResourceTemplateUris,
    excludeResourceTemplateUris = excludeResourceTemplateUris,
    includePrompts = includePrompts,
    excludePrompts = excludePrompts,
  ) +: rulesApart.map { case (allow, disallow) => McpItemFilters(allowRules = allow, disallowRules = disallow) })

  def applyFiltersTo(connector: McpConnector): McpConnector = connector.copy(restrictedBy = connector.restrictedBy ++ filters)

  // the functions, the resources and the prompts of the server itself pass its filters as the ones of its connectors do.
  // `ctx` is the json of the request, what the rules look at
  def exposesFunction(name: String, ctx: => JsValue)(using env: Env): Boolean = filters.forall(_.allowsTool(name, ctx))
  def exposesResource(name: String, uri: String, ctx: => JsValue)(using env: Env): Boolean = filters.forall(_.allowsResource(name, uri, ctx))
  def exposesPrompt(name: String, ctx: => JsValue)(using env: Env): Boolean = filters.forall(_.allowsPrompt(name, ctx))

  // scope→tool authorization: the tool's required scopes (its own entry, or the "*" default) must all be
  // present in the caller's granted scopes. No entry (and no "*") => the tool is open.
  // the scopes `toolScopes` are checked against: the ones of the OAuth token of the caller, else the ones its api key
  // carries in its `mcp_scopes` metadata (comma or space separated). A key without that metadata grants none, as
  // before.
  def grantedScopes(attrs: TypedMap): Set[String] =
    attrs.get(McpOAuthFilterUtils.McpGrantedScopesKey).getOrElse {
      attrs.get(otoroshi.plugins.Keys.ApiKeyKey).flatMap(_.metadata.get("mcp_scopes"))
        .map(_.split("[,\\s]+").map(_.trim).filter(_.nonEmpty).toSet)
        .getOrElse(Set.empty[String])
    }

  def toolAllowedForScopes(toolName: String, granted: Set[String]): Boolean = {
    val required = toolScopes.getOrElse(toolName, toolScopes.getOrElse("*", Seq.empty))
    required.forall(s => s != McpRestrictions.UnreadableScope && granted.contains(s))
  }

  /**
   * Build the `capabilities` block advertised in the MCP `initialize` response based on
   * what's actually configured. Probes the referenced connectors and includes each
   * capability only when at least one connector exposes something in it. Local workflow
   * functions (`functionRefs`) count as tools. The resources and the prompts are the ones the caller can list.
   */
  def computeCapabilities(attrs: TypedMap, includeLogging: Boolean)(using env: Env, ec: ExecutionContext): Future[JsObject] = {
    val ext = env.adminExtensions.extension[AiExtension].get
    lazy val ctx = McpConnectorRules.context(attrs)
    val hasLocalFunctions = functionRefs.flatMap(r => ext.states.toolFunction(r)).exists(f => exposesFunction(f.name, ctx))
    val connectors = mcpRefs.flatMap(r => ext.states.mcpConnector(r)).map(applyFiltersTo)

    def anyNonEmpty[T](probe: McpConnector => Future[Seq[T]]): Future[Boolean] =
      Future
        .sequence(connectors.map(c => probe(c).recover { case _ => Seq.empty[T] }))
        .map(_.exists(_.nonEmpty))

    val toolsF     = if (connectors.isEmpty) Future.successful(false) else anyNonEmpty(_.listTools(attrs))
    val resourcesF = McpProxyLogic.resourcesList(this, attrs).map(_.nonEmpty)
    val templatesF = McpProxyLogic.templatesList(this, attrs).map(_.nonEmpty)
    val promptsF   = McpProxyLogic.promptsList(this, attrs).map(_.nonEmpty)

    for {
      hasTools     <- toolsF
      hasResources <- resourcesF
      hasTemplates <- templatesF
      hasPrompts   <- promptsF
    } yield {
      var caps: JsObject = Json.obj()
      if (hasLocalFunctions || hasTools) caps = caps ++ Json.obj("tools" -> Json.obj())
      val hasApps = apps.exists(a => resourceAllowedFor(a.name, a.uri, attrs))
      if (hasResources || hasTemplates) caps = caps ++ Json.obj("resources" -> Json.obj())
      if (hasPrompts) caps = caps ++ Json.obj("prompts" -> Json.obj())
      if (includeLogging)                caps = caps ++ Json.obj("logging" -> Json.obj())
      // the MCP Apps extension, only when the server serves an app
      if (hasApps) caps = caps ++ Json.obj("extensions" -> Json.obj(McpApp.ExtensionId -> Json.obj("mimeTypes" -> Json.arr(McpApp.MimeType))))
      caps
    }
  }
}

object McpProxyEndpointConfig {
  // said by the logs and at the save of a server (see `audienceUnreadable`)
  val UnreadableAudience = "'validate_audience' needs 'use_introspection' when 'opaque_token' is on: the userinfo endpoint does not tell the audience of a token"

  // the answer of a route whose virtual server does not exist or is disabled
  val NotServed: Result = Results.NotFound(Json.obj(
    "error" -> "not_found",
    "error_details" -> "no MCP virtual server is exposed on this route"
  ))

  def enabledServer(id: String)(using env: Env): Option[McpVirtualServer] =
    env.adminExtensions.extension[AiExtension].flatMap(_.states.mcpVirtualServer(id)).filter(_.enabled)

  val configFlow: Seq[String] = Seq(
    "server_ref",
    "name", "version",
    "protocol_version",
    "cache_ttl_ms",
    "refs", "mcp_refs",
    "expose_as_meta", "meta_semantic_search",
    "enforce_oauth",
    "validate_audience",
    "allowed_audiences",
    "opaque_token",
    "use_introspection",
    "tool_scopes",
    "tool_cache_ttls",
    "tool_rate_limits",
    "auth_module_ref",
    "auth_prm_url",
    "emit_audit_events",
    "include_functions", "exclude_functions",
    "include_resources", "exclude_resources",
    "include_resource_templates", "exclude_resource_templates",
    "include_resource_template_uris", "exclude_resource_template_uris",
    "include_prompts", "exclude_prompts",
    "allow_rules", "disallow_rules",
    "resources", "resource_fetch_allowed_hosts",
    "prompts",
    "overlays",
    "zero_trust",
  )
  val configSchema: Option[JsObject] = Some(Json.obj(
    "server_ref" -> Json.obj(
      "type" -> "select",
      "label" -> "MCP Virtual Server",
      "props" -> Json.obj(
        "optionsFrom" -> s"/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/mcp-virtual-servers",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      ),
    ),
    "name" -> Json.obj(
      "type" -> "string",
      "label" -> "MCP server name"
    ),
    "version" -> Json.obj(
      "type" -> "string",
      "label" -> "MCP server version"
    ),
    "protocol_version" -> Json.obj(
      "type" -> "select",
      "label" -> "MCP protocol version (Streamable HTTP)",
      "props" -> Json.obj(
        "options" -> Json.arr(
          Json.obj("label" -> "2025-11-25 (initialize handshake)", "value" -> McpProtocol.V2025_11_25),
          Json.obj("label" -> "2026-07-28 (stateless, also serves 2025-11-25 clients)", "value" -> McpProtocol.V2026_07_28),
        )
      )
    ),
    "cache_ttl_ms" -> Json.obj(
      "type" -> "number",
      "label" -> "Cacheable results TTL in ms (2026-07-28)"
    ),
    "enforce_oauth" -> Json.obj(
      "type" -> "bool",
      "label" -> "Enforce OAuth"
    ),
    "validate_audience" -> Json.obj(
      "type" -> "bool",
      "label" -> "Validate token audience (RFC 8707). With opaque tokens, needs the introspection"
    ),
    "allowed_audiences" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Other audiences accepted, besides the URL of the server"
    ),
    "opaque_token" -> Json.obj(
      "type" -> "bool",
      "label" -> "Opaque access token (validate remotely)"
    ),
    "use_introspection" -> Json.obj(
      "type" -> "bool",
      "label" -> "Use RFC 7662 introspection for opaque tokens (else userinfo)"
    ),
    "tool_scopes" -> Json.obj(
      "type" -> "any",
      "label" -> "Tool → required scopes (RBAC)",
      "props" -> Json.obj(
        "language" -> "json",
        "height" -> "150px"
      )
    ),
    "tool_cache_ttls" -> Json.obj(
      "type" -> "any",
      "label" -> "Tool → cache TTL (seconds)",
      "props" -> Json.obj(
        "language" -> "json",
        "height" -> "120px"
      )
    ),
    "tool_rate_limits" -> Json.obj(
      "type" -> "any",
      "label" -> "Tool → rate limit (calls/min per consumer)",
      "props" -> Json.obj(
        "language" -> "json",
        "height" -> "120px"
      )
    ),
    "emit_audit_events" -> Json.obj(
      "type" -> "bool",
      "label" -> "Emit audit events"
    ),
    "auth_prm_url" -> Json.obj(
      "type" -> "string",
      "label" -> "OAuth PRM URL"
    ),
    "auth_module_ref" -> Json.obj(
      "type"  -> "select",
      "label" -> s"Auth. module",
      "props" -> Json.obj(
        "optionsFrom"        -> "/bo/api/proxy/apis/security.otoroshi.io/v1/auth-modules",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id"
        )
      )
    ),
    "refs" -> Json.obj(
      "type" -> "select",
      "array" -> true,
      "label" -> s"LLM Tool Functions",
      "props" -> Json.obj(
        "optionsFrom" -> s"/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/tool-functions",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      ),
    ),
    "mcp_refs" -> Json.obj(
      "type" -> "select",
      "array" -> true,
      "label" -> s"MCP Connectors",
      "props" -> Json.obj(
        "optionsFrom" -> s"/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/mcp-connectors",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id",
        ),
      ),
    ),
    "expose_as_meta" -> Json.obj(
      "type" -> "bool",
      "label" -> "Expose as meta (tool virtualization)"
    ),
    "meta_semantic_search" -> Json.obj(
      "type" -> "bool",
      "label" -> "Meta: enable semantic tool search"
    ),
    "include_functions" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Include functions"
    ),
    "exclude_functions" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Exclude functions"
    ),
    "include_resources" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Include resources"
    ),
    "exclude_resources" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Exclude resources"
    ),
    "include_resource_templates" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Include resource templates"
    ),
    "exclude_resource_templates" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Exclude resource templates"
    ),
    "include_resource_template_uris" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Include resource template URIs"
    ),
    "exclude_resource_template_uris" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Exclude resource template URIs"
    ),
    "include_prompts" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Include prompts"
    ),
    "exclude_prompts" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Exclude prompts"
    ),
    "allow_rules" -> Json.obj(
      "type" -> "any",
      "label" -> "Allow rules",
      "props" -> Json.obj(
        "language" -> "json",
        "height" -> "150px"
      )
    ),
    "disallow_rules" -> Json.obj(
      "type" -> "any",
      "label" -> "Disallow rules",
      "props" -> Json.obj(
        "language" -> "json",
        "height" -> "150px"
      )
    ),
    "resources" -> Json.obj(
      "type" -> "any",
      "label" -> "Managed resources",
      "props" -> Json.obj(
        "language" -> "json",
        "height" -> "300px"
      )
    ),
    "resource_fetch_allowed_hosts" -> Json.obj(
      "type" -> "string",
      "array" -> true,
      "label" -> "Resource fetch allowed hosts"
    ),
    "prompts" -> Json.obj(
      "type" -> "any",
      "label" -> "Managed prompts",
      "props" -> Json.obj(
        "language" -> "json",
        "height" -> "300px"
      )
    ),
    "overlays" -> Json.obj(
      "type" -> "any",
      "label" -> "Item overlays",
      "props" -> Json.obj(
        "language" -> "json",
        "height" -> "300px"
      )
    ),
    "zero_trust" -> Json.obj(
      "type" -> "any",
      "label" -> "Zero-Trust controls (pinning / guardrails / redaction)",
      "props" -> Json.obj(
        "language" -> "json",
        "height" -> "300px"
      )
    )
  ))
  val default = McpProxyEndpointConfig(
    name = None,
    version = None,
    functionRefs = Seq.empty,
    mcpRefs = Seq.empty,
  )
  val format = new Format[McpProxyEndpointConfig] {
    override def writes(o: McpProxyEndpointConfig): JsValue = Json.obj(
      "server_ref" -> o.serverRef.map(_.json).getOrElse(JsNull).asValue,
      "name" -> o.name.map(_.json).getOrElse(JsNull).asValue,
      "version" -> o.version.map(_.json).getOrElse(JsNull).asValue,
      "enforce_oauth" -> o.enforceOAuth,
      "validate_audience" -> o.validateAudience,
      "opaque_token" -> o.opaqueToken,
      "use_introspection" -> o.useIntrospection,
      "tool_scopes" -> JsObject(o.toolScopes.toSeq.map { case (k, v) => (k, JsArray(v.map(JsString.apply))) }),
      "tool_cache_ttls" -> JsObject(o.toolCacheTtls.toSeq.map { case (k, v) => (k, JsNumber(BigDecimal(v))) }),
      "tool_rate_limits" -> JsObject(o.toolRateLimits.toSeq.map { case (k, v) => (k, JsNumber(BigDecimal(v))) }),
      "auth_module_ref" -> o.authModuleRef.map(_.json).getOrElse(JsNull).asValue,
      "auth_prm_url" -> o.authPrmUrl.map(_.json).getOrElse(JsNull).asValue,
      "refs" -> o.functionRefs,
      "mcp_refs" -> o.mcpRefs,
      "expose_as_meta" -> o.exposeAsMeta,
      "meta_semantic_search" -> o.metaSemanticSearch,
      "emit_audit_events" -> o.emitAuditEvents,
      "include_functions" -> o.includeFunctions,
      "exclude_functions" -> o.excludeFunctions,
      "include_resources" -> o.includeResources,
      "exclude_resources" -> o.excludeResources,
      "include_resource_templates" -> o.includeResourceTemplates,
      "exclude_resource_templates" -> o.excludeResourceTemplates,
      "include_resource_template_uris" -> o.includeResourceTemplateUris,
      "exclude_resource_template_uris" -> o.excludeResourceTemplateUris,
      "include_prompts" -> o.includePrompts,
      "exclude_prompts" -> o.excludePrompts,
      "allow_rules" -> o.allowRules.json,
      "disallow_rules" -> o.disallowRules.json,
      "resources" -> JsArray(o.resources.map(_.json)),
      "resource_fetch_allowed_hosts" -> o.resourceFetchAllowedHosts,
      "prompts" -> JsArray(o.prompts.map(_.json)),
      "overlays" -> o.overlays.json,
      "zero_trust" -> o.zeroTrust.json,
      "protocol_version" -> o.protocolVersion.map(_.json).getOrElse(JsNull).asValue,
      "cache_ttl_ms" -> o.cacheTtlMs.map(v => JsNumber(BigDecimal(v))).getOrElse(JsNull).asValue,
    ) ++ JsObject(Seq(
      // written only when set: a config without them gives the same json as before they existed
      o.instructions.map(i => "instructions" -> JsString(i)),
      Option.when(o.connectorOptions.nonEmpty)("connector_options" -> JsObject(o.connectorOptions.toSeq.map { case (k, v) => (k, v.json) })),
      Option.when(o.structuredResults)("structured_results" -> JsBoolean(true)),
      Option.when(o.resourcesPassthrough)("resources_passthrough" -> JsBoolean(true)),
      Option.when(o.capturePayloads)("capture_payloads" -> JsBoolean(true)),
      Option.when(o.auditHttpRequest)("audit_http_request" -> JsBoolean(true)),
      Option.when(o.appBindings.nonEmpty)("app_bindings" -> JsArray(o.appBindings.map(_.json))),
      Option.when(o.chatgptCompat)("chatgpt_compat" -> JsBoolean(true)),
      Option.when(o.publicTools.nonEmpty)("public_tools" -> JsArray(o.publicTools.map(JsString.apply))),
      Option.when(o.publicResources.nonEmpty)("public_resources" -> JsArray(o.publicResources.map(JsString.apply))),
      Option.when(o.publicPrompts.nonEmpty)("public_prompts" -> JsArray(o.publicPrompts.map(JsString.apply))),
      Option.when(o.allowedAudiences.nonEmpty)("allowed_audiences" -> JsArray(o.allowedAudiences.map(JsString.apply))),
    ).flatten)
    override def reads(json: JsValue): JsResult[McpProxyEndpointConfig] = Try {
      McpRestrictions.warnUnreadable(json.select("name").asOptString.orElse(json.select("server_ref").asOptString).map(n => s"the MCP server '$n'").getOrElse("an MCP server set in a plugin"), json)
      val singleRef = json.select("ref").asOpt[String].map(r => Seq(r)).getOrElse(Seq.empty)
      val refs = json.select("refs").asOpt[Seq[String]].getOrElse(Seq.empty)
      val allRefs = refs ++ singleRef
      McpProxyEndpointConfig(
        serverRef = json.select("server_ref").asOptString.filter(_.trim.nonEmpty),
        name = json.select("name").asOptString.filter(_.trim.nonEmpty),
        version = json.select("version").asOptString.filter(_.trim.nonEmpty),
        enforceOAuth = json.select("enforce_oauth").asOptBoolean.getOrElse(false),
        validateAudience = json.select("validate_audience").asOptBoolean.getOrElse(false),
        opaqueToken = json.select("opaque_token").asOptBoolean.getOrElse(false),
        useIntrospection = json.select("use_introspection").asOptBoolean.getOrElse(false),
        toolScopes = McpRestrictions.toolScopes(json),
        toolCacheTtls = json.select("tool_cache_ttls").asOpt[Map[String, Long]].getOrElse(Map.empty),
        toolRateLimits = McpRestrictions.toolRateLimits(json),
        authModuleRef = json.select("auth_module_ref").asOptString,
        authPrmUrl = json.select("auth_prm_url").asOptString,
        functionRefs = allRefs,
        mcpRefs = json.select("mcp_refs").asOpt[Seq[String]].getOrElse(Seq.empty),
        exposeAsMeta = json.select("expose_as_meta").asOptBoolean.getOrElse(false),
        metaSemanticSearch = json.select("meta_semantic_search").asOptBoolean.getOrElse(false),
        emitAuditEvents = json.select("emit_audit_events").asOptBoolean.getOrElse(false),
        includeFunctions = McpRestrictions.names(json, "include_functions"),
        excludeFunctions = McpRestrictions.names(json, "exclude_functions"),
        includeResources = McpRestrictions.names(json, "include_resources"),
        excludeResources = McpRestrictions.names(json, "exclude_resources"),
        includeResourceTemplates = McpRestrictions.names(json, "include_resource_templates"),
        excludeResourceTemplates = McpRestrictions.names(json, "exclude_resource_templates"),
        includeResourceTemplateUris = McpRestrictions.names(json, "include_resource_template_uris"),
        excludeResourceTemplateUris = McpRestrictions.names(json, "exclude_resource_template_uris"),
        includePrompts = McpRestrictions.names(json, "include_prompts"),
        excludePrompts = McpRestrictions.names(json, "exclude_prompts"),
        allowRules = json.select("allow_rules").asOpt(using McpConnectorRules.format).getOrElse(McpConnectorRules.empty),
        disallowRules = json.select("disallow_rules").asOpt(using McpConnectorRules.format).getOrElse(McpConnectorRules.empty),
        resources = json.select("resources").asOpt[Seq[JsValue]].getOrElse(Seq.empty).flatMap(v => McpStaticResource.format.reads(v).asOpt),
        resourceFetchAllowedHosts = json.select("resource_fetch_allowed_hosts").asOpt[Seq[String]].getOrElse(Seq.empty),
        prompts = json.select("prompts").asOpt[Seq[JsValue]].getOrElse(Seq.empty).flatMap(v => McpStaticPrompt.format.reads(v).asOpt),
        overlays = json.select("overlays").asOpt(using McpItemOverlays.format).getOrElse(McpItemOverlays.empty),
        zeroTrust = json.select("zero_trust").asOpt(using McpZeroTrustConfig.format).getOrElse(McpZeroTrustConfig.empty),
        protocolVersion = json.select("protocol_version").asOptString.map(_.trim).filter(McpProtocol.ExposableVersions.contains),
        cacheTtlMs = json.select("cache_ttl_ms").asOpt[Long].filter(_ >= 0L),
        instructions = json.select("instructions").asOptString.filter(_.trim.nonEmpty),
        connectorOptions = json.select("connector_options").asOpt[JsObject].map(_.value.toMap.flatMap { case (k, v) =>
          McpConnectorExposure.format.reads(v).asOpt.map(k -> _)
        }).getOrElse(Map.empty),
        structuredResults = json.select("structured_results").asOptBoolean.getOrElse(false),
        resourcesPassthrough = json.select("resources_passthrough").asOptBoolean.getOrElse(false),
        capturePayloads = json.select("capture_payloads").asOptBoolean.getOrElse(false),
        auditHttpRequest = json.select("audit_http_request").asOptBoolean.getOrElse(false),
        appBindings = json.select("app_bindings").asOpt[Seq[JsValue]].getOrElse(Seq.empty).flatMap(v => McpAppBinding.format.reads(v).asOpt),
        chatgptCompat = json.select("chatgpt_compat").asOptBoolean.getOrElse(false),
        publicTools = json.select("public_tools").asOpt[Seq[String]].getOrElse(Seq.empty).map(_.trim).filter(_.nonEmpty),
        publicResources = json.select("public_resources").asOpt[Seq[String]].getOrElse(Seq.empty).map(_.trim).filter(_.nonEmpty),
        publicPrompts = json.select("public_prompts").asOpt[Seq[String]].getOrElse(Seq.empty).map(_.trim).filter(_.nonEmpty),
        allowedAudiences = json.select("allowed_audiences").asOpt[Seq[String]].getOrElse(Seq.empty).map(_.trim).filter(_.nonEmpty),
      )
    } match {
      case Failure(exception) => JsError(exception.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

object McpAuditHelper {

  // per-request holder for the json-rpc response envelope, so the audit event can log the actual
  // response (mcp_response) instead of null. attrs is mutable and shared for the whole request.
  val responseKey: TypedKey[JsValue] = TypedKey[JsValue]("cloud-apim.ai-gateway.mcp.response")
  def record(attrs: TypedMap, response: JsValue): Unit = {
    attrs.put(responseKey -> response)
    ()
  }
  def recorded(attrs: TypedMap): JsValue = attrs.get(responseKey).getOrElse(JsNull)

  // the methods that have metrics of their own: a method is written by the caller, the others are counted together
  private val MeteredMethods = Set(
    "initialize", "ping", "shutdown", "exit", "cancelled",
    "tools/list", "tools/call",
    "resources/list", "resources/read", "resources/templates/list",
    "prompts/list", "prompts/get",
    "server/discover", "subscriptions/listen",
    "notifications/initialized", "notifications/cancelled", "notifications/progress", "notifications/roots/list_changed",
  )
  def metricNameOf(method: String): String = if (MeteredMethods.contains(method)) method.replace('/', '.') else "other"

  // Real-time metrics for the MCP server/exposition side (always on when env metrics are enabled,
  // independent of the opt-in `emit_audit_events`). Flat metric names with the method encoded in the name.
  def markMetrics(method: String, durationMs: Long, isError: Boolean)(using env: Env): Unit = {
    if (!env.metricsEnabled) return
    val m = metricNameOf(method)
    env.metrics.counterInc("mcp.server.calls")
    env.metrics.counterInc(s"mcp.server.$m.calls")
    if (isError) {
      env.metrics.counterInc("mcp.server.errors")
      env.metrics.counterInc(s"mcp.server.$m.errors")
    }
    env.metrics.timerUpdate(s"mcp.server.$m.duration", durationMs, java.util.concurrent.TimeUnit.MILLISECONDS)
  }

  // the name a caller of the gateway gives itself when it is not an MCP client (the playground of MCP Studio…)
  val ClientNameKey: TypedKey[String] = TypedKey[String]("cloud-apim.ai-gateway.mcp.client-name")

  private def jwtClaims(token: String): Option[JsObject] = Try {
    val parts = token.split("\\.")
    if (parts.length < 2) None
    else Some(Json.parse(java.util.Base64.getUrlDecoder.decode(parts(1))).as[JsObject])
  }.toOption.flatten

  /**
   * Who made a call, as far as the gateway can tell: the MCP client (the `clientInfo` it gives on `initialize` or in the
   * `_meta` of a 2026-07-28 request, else its user agent), the subject and the OAuth client of its token, the scopes it
   * was granted, and what the client says of the call (`ClientHints`: ChatGPT names its end user and its conversation).
   * Only what is known: an empty object for a call that says nothing of itself.
   */
  def identityOf(message: JsValue, attrs: TypedMap): JsObject = {
    val params = (message \ "params").asOpt[JsObject].getOrElse(Json.obj())
    val hints = ClientHints.of(params, attrs.get(otoroshi.plugins.Keys.RequestKey))
    val clientInfo = (params \ "_meta" \ "io.modelcontextprotocol/clientInfo").asOpt[JsObject].orElse((params \ "clientInfo").asOpt[JsObject])
    val userAgent = attrs.get(otoroshi.plugins.Keys.RequestKey).flatMap(_.headers.get("User-Agent")).map(_.take(300))
    val claims = attrs.get(McpOAuthFilterUtils.McpUserAuthTokenKey).flatMap(jwtClaims)
    val name = attrs.get(ClientNameKey)
      .orElse(clientInfo.flatMap(c => (c \ "name").asOpt[String]))
      .orElse(userAgent.map(McpClients.fromUserAgent))
    JsObject(Seq(
      name.map(n => "client_name" -> JsString(n)),
      clientInfo.flatMap(c => (c \ "version").asOpt[String]).map(v => "client_version" -> JsString(v)),
      userAgent.map(ua => "user_agent" -> JsString(ua)),
      claims.flatMap(c => (c \ "sub").asOpt[String]).map(v => "subject" -> JsString(v)),
      claims.flatMap(c => (c \ "azp").asOpt[String].orElse((c \ "client_id").asOpt[String])).map(v => "oauth_client_id" -> JsString(v)),
      attrs.get(McpOAuthFilterUtils.McpGrantedScopesKey).filter(_.nonEmpty).map(s => "granted_scopes" -> JsArray(s.toSeq.sorted.map(JsString.apply))),
    ).flatten) ++ hints
  }

  // the address of the client, as the gateway reads it (its trusted proxies and X-Forwarded-For)
  def clientIpOf(attrs: TypedMap)(using env: Env): JsObject =
    attrs.get(otoroshi.plugins.Keys.RequestKey).map(r => Json.obj("client_ip" -> r.theIpAddress)).getOrElse(Json.obj())

  // a header or a query parameter whose name says it holds a credential, whatever the list of Otoroshi
  private val SensitiveName = "(?i).*(auth|token|secret|passw|api[-_.]?key|cookie|credential|signature).*".r
  private val MaxHeaders = 100
  private val MaxValue = 1024
  // the headers the http server of the gateway adds itself: the raw uri would give the query unmasked
  private val ServerHeaders = Set("raw-request-uri", "remote-address", "tls-session-info", "timeout-access")

  /**
   * The http request of a call (`audit_http_request`), as it reached the gateway: method, scheme, host, path, query,
   * protocol and headers. The values of the headers holding a credential are masked, the ones Otoroshi masks in its
   * own events and any whose name says it holds one, and so are such query parameters; the headers the http server
   * adds itself (the raw uri, the remote address, the tls session) are left out. Nothing for a call that was
   * not an http request (the playground and the chat of the studio call the server in process).
   */
  def httpRequestOf(attrs: TypedMap)(using env: Env): JsObject =
    attrs.get(otoroshi.plugins.Keys.RequestKey)
      .map(r => Json.obj("http" -> httpRequestJson(r, otoroshi.events.GatewayEvent.credentialHeaders(env))))
      .getOrElse(Json.obj())

  def httpRequestJson(r: play.api.mvc.RequestHeader, credentials: Set[String]): JsObject = {
    val creds = credentials.map(_.toLowerCase)
    def sensitive(name: String): Boolean = creds.contains(name.toLowerCase) || SensitiveName.matches(name)
    def value(name: String, v: String): String = if (sensitive(name)) otoroshi.events.GatewayEvent.masked else v.take(MaxValue)
    Json.obj(
      "method" -> r.method,
      "scheme" -> (if (r.secure) "https" else "http"),
      "host" -> r.host,
      "path" -> r.path,
      "query" -> JsObject(r.queryString.toSeq.map { case (k, vs) => k -> JsArray(vs.map(v => JsString(value(k, v)))) }),
      "protocol" -> r.version,
      "headers" -> JsArray(r.headers.headers.filterNot { case (k, _) => ServerHeaders.contains(k.toLowerCase) }.take(MaxHeaders).map { case (k, v) => Json.obj("name" -> k, "value" -> value(k, v)) }),
    )
  }

  /**
   * The arguments and the result of a call, for the audit trail of a server that keeps them (`capture_payloads`): an
   * event of its own, so the calls table keeps only what a call was.
   */
  def emitPayload(method: String, requestPayload: JsValue, response: JsValue, duration: Long, error: Option[String], config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env): Unit = {
    val z = config.zeroTrust
    val arguments = (requestPayload \ "params" \ "arguments").asOpt[JsValue].orElse((requestPayload \ "params").asOpt[JsValue]).getOrElse(JsNull)
    val redacted = if (z.redactArguments && z.redactionActive) McpRedaction.redactJson(arguments, z) else arguments
    AuditEvent.generic("McpPayloadAudit") {
      Json.obj(
        "request_id" -> attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).map(JsString.apply).getOrElse(JsNull).asValue,
        "mcp_method" -> method,
        "mcp_target" -> (requestPayload \ "params" \ "name").asOpt[String].orElse((requestPayload \ "params" \ "uri").asOpt[String]).map(JsString.apply).getOrElse(JsNull).asValue,
        "arguments" -> redacted,
        "result" -> (response \ "result").asOpt[JsValue].getOrElse(JsNull).asValue,
        "rpc_error" -> (response \ "error").asOpt[JsValue].getOrElse(JsNull).asValue,
        "duration" -> duration,
        "status" -> (if (error.isEmpty) "success" else "error"),
        "user" -> EventCaller.user(attrs.get(otoroshi.plugins.Keys.UserKey)),
        "apikey" -> EventCaller.apikey(attrs.get(otoroshi.plugins.Keys.ApiKeyKey)),
        "route" -> EventCaller.route(attrs.get(otoroshi.next.plugins.Keys.RouteKey)),
      ) ++ identityOf(requestPayload, attrs) ++ clientIpOf(attrs)
    }.toAnalytics()
  }

  def emit(
    method: String,
    id: JsValue,
    requestPayload: JsValue,
    duration: Long,
    transport: String,
    error: Option[String],
    attrs: TypedMap,
    response: JsValue = JsNull,
    protocolVersion: Option[String] = None,
    // fields added to the event (the identity of the caller, see `identityOf`), none by default
    extra: JsObject = Json.obj(),
  )(using env: Env): Unit = {
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    // request_id = Otoroshi snowflake of the current request, for correlation across LLMUsageAudit /
    // McpAudit / McpClientAudit events.
    val requestId = attrs.get(otoroshi.plugins.Keys.SnowFlakeKey)
    AuditEvent.generic("McpAudit") {
      Json.obj(
        "request_id" -> requestId.map(JsString.apply).getOrElse(JsNull).asValue,
        "mcp_method" -> method,
        "mcp_id" -> id,
        "mcp_request_payload" -> requestPayload,
        "mcp_response" -> response,
        "transport" -> transport,
        "mcp_protocol_version" -> protocolVersion.map(JsString.apply).getOrElse(JsNull).asValue,
        "duration" -> duration,
        "status" -> (if (error.isEmpty) "success" else "error"),
        "error" -> error.map(_.json).getOrElse(JsNull).asValue,
        "user" -> EventCaller.user(user),
        "apikey" -> EventCaller.apikey(apikey),
        "route" -> EventCaller.route(route),
      ) ++ extra
    }.toAnalytics()
  }

  // `execute` (meta mode) is one message for the calls of several tools: each of them leaves the events a message of its
  // own would have left, `meta` being its transport
  def emitMetaCall(config: McpProxyEndpointConfig, tool: String, arguments: JsObject, result: Try[Either[String, JsObject]], duration: Long, attrs: TypedMap)(using env: Env): Unit = if (config.emitAuditEvents) {
    val message = Json.obj("method" -> "tools/call", "params" -> Json.obj("name" -> tool, "arguments" -> arguments))
    val outcome = result.toEither.left.map(_.getMessage).flatten
    val response = outcome match {
      case Left(reason)   => McpProtocol.jsonRpcError(JsNull, McpProtocol.ErrorCodes.InternalError, reason)
      case Right(payload) => McpProtocol.jsonRpcResult(JsNull, payload)
    }
    val error = outcome.left.toOption
    emit("tools/call", JsNull, message, duration, "meta", error, attrs, response, extra = identityOf(message, attrs) ++ ClientHints.current(attrs) ++ clientIpOf(attrs))
    if (config.capturePayloads) emitPayload("tools/call", message, response, duration, error, config, attrs)
  }
}

/**
 * What a client says of a call in its `_meta`, beside who it is. ChatGPT (OpenAI Apps SDK) sends on its tool calls the
 * anonymized id of its end user (`openai/subject`), of its conversation (`openai/session`) and of the organization
 * (`openai/organization`), and its locale (`openai/locale`, `webplus/i18n` for its older clients): kept as
 * `client_subject`, `client_session`, `client_organization` and `client_locale`. They are hints, never an identity
 * the gateway trusts. The location it also sends (`openai/userLocation`) is not kept.
 */
object ClientHints {

  // the hints of the call at hand, read once by the endpoint serving it (what the connectors forward)
  val Key: TypedKey[JsObject] = TypedKey[JsObject]("cloud-apim.ai-gateway.mcp.ClientHints")

  // field -> the `_meta` keys and the request headers that carry it, in this order
  private val Keys: Seq[(String, Seq[String], Seq[String])] = Seq(
    ("client_subject", Seq("openai/subject"), Seq("x-openai-subject", "x-subject-id")),
    ("client_session", Seq("openai/session"), Seq("x-openai-session", "x-session-id")),
    ("client_organization", Seq("openai/organization"), Seq("x-openai-organization")),
    ("client_locale", Seq("openai/locale", "webplus/i18n"), Seq.empty),
    ("client_request_id", Seq.empty, Seq("x-request-id")),
  )

  def of(params: JsObject, request: Option[play.api.mvc.RequestHeader] = None): JsObject = {
    val meta = (params \ "_meta").asOpt[JsObject].getOrElse(Json.obj())
    JsObject(Keys.flatMap { case (field, metaKeys, headers) =>
      (metaKeys.view.flatMap(k => (meta \ k).asOpt[String]) ++ headers.view.flatMap(h => request.flatMap(_.headers.get(h))))
        .map(_.trim).find(_.nonEmpty).map(v => field -> JsString(v.take(256)))
    })
  }

  // the hints of the current call: the ones the endpoint read, else the ones of the request headers
  def current(attrs: TypedMap): JsObject = attrs.get(Key).getOrElse(of(Json.obj(), attrs.get(otoroshi.plugins.Keys.RequestKey)))

  /**
   * What a connector that forwards the hints (`forward_client_hints`) adds to its calls: the headers an MCP server
   * behind the gateway reads them from (`x-openai-subject`, `x-openai-session`, `x-openai-organization`), and the
   * request id, the one of the client or else the one of the gateway, so both audit trails meet.
   */
  def upstreamHeaders(attrs: TypedMap): Map[String, String] = {
    val hints = current(attrs)
    def h(field: String) = (hints \ field).asOpt[String]
    Seq(
      h("client_subject").map("x-openai-subject" -> _),
      h("client_session").map("x-openai-session" -> _),
      h("client_organization").map("x-openai-organization" -> _),
      h("client_request_id").orElse(attrs.get(otoroshi.plugins.Keys.SnowFlakeKey)).map("x-request-id" -> _),
    ).flatten.toMap
  }

  // and what it adds to the `_meta` of a forwarded `tools/call`, the way ChatGPT sends them
  def upstreamMeta(attrs: TypedMap): JsObject = {
    val hints = current(attrs)
    JsObject(Seq("client_subject" -> "openai/subject", "client_session" -> "openai/session", "client_organization" -> "openai/organization", "client_locale" -> "openai/locale")
      .flatMap { case (field, key) => (hints \ field).asOpt[String].map(v => key -> JsString(v)) })
  }
}

/**
 * An url written for every host a server answers on: `{scheme}` and `{host}` are those of the request (a server with
 * several addresses gives each its own protected resource). An url without them is used as it is.
 */
object McpHostTemplate {
  def resolve(template: String, scheme: String, host: String): String =
    if (!template.contains("{host}") && !template.contains("{scheme}")) template
    else template.replace("{scheme}", scheme).replace("{host}", host)
}

/** The usual MCP clients, told by their user agent when they do not say who they are */
object McpClients {
  private val known: Seq[(String, String)] = Seq(
    "claude-code" -> "Claude Code",
    "claude-user" -> "Claude",
    "claude" -> "Claude",
    "anthropic" -> "Claude",
    "openai-mcp" -> "ChatGPT",
    "chatgpt" -> "ChatGPT",
    "openai" -> "OpenAI",
    "cursor" -> "Cursor",
    "visual studio code" -> "VS Code",
    "vscode" -> "VS Code",
    "windsurf" -> "Windsurf",
    "mcp-inspector" -> "MCP Inspector",
    "inspector" -> "MCP Inspector",
    "mistral" -> "Le Chat",
    "goose" -> "Goose",
    "gemini" -> "Gemini",
  )
  def fromUserAgent(ua: String): String = {
    val lower = ua.toLowerCase
    known.collectFirst { case (k, v) if lower.contains(k) => v }.getOrElse(ua.split("[ /;(]").headOption.filter(_.nonEmpty).getOrElse("unknown"))
  }
}

// ── Zero-Trust MCP ────────────────────────────────────────────────────────────────────────────────────────
// A. Anti-rug-pull: fingerprint a tool's security-relevant fields and pin them (Trust-On-First-Use), backed by
// the cluster-wide rawDataStore. A later mutation of an already-pinned tool is detected. Self-contained, no LLM.

sealed trait PinVerdict
object PinVerdict {
  case object Ok extends PinVerdict
  case object FirstSeen extends PinVerdict
  case class Mutated(previous: String, current: String) extends PinVerdict
}

object McpToolPinning {

  // Stable, canonical string for a JSON value: object keys are sorted recursively so the fingerprint is
  // insensitive to upstream key ordering (only real content changes flip the hash).
  def canonicalize(v: JsValue): String = v match {
    case o: JsObject => o.fields.sortBy(_._1).map { case (k, vv) => Json.stringify(JsString(k)) + ":" + canonicalize(vv) }.mkString("{", ",", "}")
    case a: JsArray  => a.value.map(canonicalize).mkString("[", ",", "]")
    case other       => Json.stringify(other)
  }

  // Fingerprint only the fields an attacker would mutate in a rug-pull: name, description, inputSchema,
  // annotations. Other volatile fields (e.g. _meta) are intentionally excluded.
  def fingerprint(toolJson: JsObject): String = {
    def field(name: String): JsValue = (toolJson \ name).asOpt[JsValue].getOrElse(JsNull)
    val relevant = Json.obj(
      "name" -> field("name"),
      "description" -> field("description"),
      "inputSchema" -> field("inputSchema"),
      "annotations" -> field("annotations"),
    )
    canonicalize(relevant).sha256
  }

  private def pinKey(ident: String, epoch: Long, tool: String)(using env: Env): String =
    s"${env.storageRoot}:llmext:mcp:pin:$epoch:${ident.sha256}:$tool"

  // TOFU check: an explicit pinned hash (config) is authoritative; otherwise the first sighting is pinned in
  // the datastore and subsequent sightings are compared against it.
  def check(z: McpZeroTrustConfig, ident: String, toolJson: JsObject)(using env: Env, ec: ExecutionContext): Future[PinVerdict] = {
    val tool = (toolJson \ "name").asOpt[String].getOrElse("")
    val fp = fingerprint(toolJson)
    z.pinnedHashes.get(tool) match {
      case Some(expected) => Future.successful(if (expected == fp) PinVerdict.Ok else PinVerdict.Mutated(expected, fp))
      case None =>
        val key = pinKey(ident, z.pinningEpoch, tool)
        env.datastores.rawDataStore.get(key).flatMap {
          case Some(bs) =>
            val prev = bs.utf8String
            Future.successful(if (prev == fp) PinVerdict.Ok else PinVerdict.Mutated(prev, fp))
          case None =>
            env.datastores.rawDataStore.set(key, ByteString(fp), None).map(_ => PinVerdict.FirstSeen)
        }
    }
  }
}

// B. Guardrail scanning: run the existing guardrails engine against an arbitrary piece of text (a tool
// description or a tool result), sourced from an explicit list of GuardrailItems instead of a provider's
// guardrails. Short-circuits on the first Denied; an erroring guardrail is skipped (never blocks).
object McpZeroTrust {
  def scan(items: Seq[GuardrailItem], text: String, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[GuardrailResult] = {
    val msg = ChatMessage.userStrInput(text)
    def loop(seq: Seq[GuardrailItem]): Future[GuardrailResult] = seq.headOption match {
      case None => Future.successful(GuardrailResult.GuardrailPass)
      case Some(item) if !item.enabled => loop(seq.tail)
      case Some(item) => Guardrails.get(item.guardrailId) match {
        case None => Future.successful(GuardrailResult.GuardrailDenied(Guardrails.unknown(item))) // nothing told that the text is fine
        case Some(g) => g.pass(Seq(msg), item.config, None, None, attrs).flatMap {
          case GuardrailResult.GuardrailPass => loop(seq.tail)
          case GuardrailResult.GuardrailTransform(_) => loop(seq.tail) // scan only blocks on denial; transforms aren't applied here
          case denied @ GuardrailResult.GuardrailDenied(_) => Future.successful(denied)
          case GuardrailResult.GuardrailError(_) => loop(seq.tail) // an internal guardrail error must not block
        }.recoverWith { case _ => loop(seq.tail) }
      }
    }
    loop(items)
  }
}

// C. Redaction: deterministic (no LLM) masking of PII/secrets in tool arguments and results.
object McpRedaction {
  // (kind -> (regex, replacement)). Applied in this fixed precedence order so specific patterns (jwt, keys)
  // run before the greedy generic_api_key one; only the kinds the user enabled are applied.
  private val builtinOrder: Seq[String] = Seq("private_key", "jwt", "aws_key", "email", "credit_card", "ssn", "ipv4", "generic_api_key")
  private val builtins: Map[String, (scala.util.matching.Regex, String)] = Map(
    "private_key" -> ("""-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----""".r, "«redacted:private_key»"),
    "jwt" -> ("""eyJ[A-Za-z0-9_\-]+\.[A-Za-z0-9_\-]+\.[A-Za-z0-9_\-]+""".r, "«redacted:jwt»"),
    "aws_key" -> ("""\b(?:AKIA|ASIA)[0-9A-Z]{16}\b""".r, "«redacted:aws_key»"),
    "email" -> ("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""".r, "«redacted:email»"),
    "credit_card" -> ("""\b\d(?:[ -]?\d){12,15}\b""".r, "«redacted:card»"),
    "ssn" -> ("""\b\d{3}-\d{2}-\d{4}\b""".r, "«redacted:ssn»"),
    "ipv4" -> ("""\b(?:\d{1,3}\.){3}\d{1,3}\b""".r, "«redacted:ip»"),
    "generic_api_key" -> ("""\b[A-Za-z0-9_\-]{32,}\b""".r, "«redacted:secret»"),
  )
  def redactText(text: String, z: McpZeroTrustConfig): String = {
    var out = text
    builtinOrder.filter(z.redactionBuiltins.contains).foreach { k =>
      builtins.get(k).foreach { case (rx, rep) => out = rx.replaceAllIn(out, java.util.regex.Matcher.quoteReplacement(rep)) }
    }
    z.redactionRules.foreach { r =>
      Try(r.regex.r).toOption.foreach { rx => out = rx.replaceAllIn(out, java.util.regex.Matcher.quoteReplacement(r.replacement)) }
    }
    out
  }
  // recursively redact every string leaf of a JSON value
  def redactJson(v: JsValue, z: McpZeroTrustConfig): JsValue = v match {
    case JsString(s)      => JsString(redactText(s, z))
    case o: JsObject      => JsObject(o.fields.map { case (k, vv) => (k, redactJson(vv, z)) })
    case a: JsArray       => JsArray(a.value.map(vv => redactJson(vv, z)))
    case other            => other
  }
}

// Emits a correlated audit/analytics event (+ metrics) whenever a zero-trust control fires. Routes through the
// existing data-exporter pipeline (SIEM/Kafka/ES/...) like McpAudit. `blocked` distinguishes monitor vs enforce.
object McpZeroTrustAudit {
  def alert(kind: String, tool: String, detail: JsObject, blocked: Boolean, attrs: TypedMap)(using env: Env): Unit = {
    if (env.metricsEnabled) {
      env.metrics.counterInc(s"mcp.zerotrust.$kind.alerts")
      if (blocked) env.metrics.counterInc(s"mcp.zerotrust.$kind.blocks")
    }
    val user = attrs.get(otoroshi.plugins.Keys.UserKey)
    val apikey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    val route = attrs.get(otoroshi.next.plugins.Keys.RouteKey)
    val requestId = attrs.get(otoroshi.plugins.Keys.SnowFlakeKey)
    AuditEvent.generic("McpZeroTrustAlert") {
      Json.obj(
        "request_id" -> requestId.map(JsString.apply).getOrElse(JsNull).asValue,
        "zerotrust_kind" -> kind, // rugpull | guardrail | redaction
        "mcp_tool" -> tool,
        "blocked" -> blocked,
        "detail" -> detail,
        "user" -> EventCaller.user(user),
        "apikey" -> EventCaller.apikey(apikey),
        "route" -> EventCaller.route(route),
      )
    }.toAnalytics()
  }
}

// Shared tools/list + tools/call logic for the 3 MCP exposure transports (sse / websocket / streamable-http).
// For Http connectors it forwards the raw upstream JSON-RPC payloads (full fidelity: _meta, annotations,
// outputSchema, structuredContent, rich content). For every other connector it falls back to the langchain4j
// ToolSpecification path, enriched with _meta/annotations/title recovered from ToolSpecification.metadata().
object McpProxyLogic {

  private def textPayload(res: String): JsObject = Json.obj("content" -> Json.arr(Json.obj("type" -> "text", "text" -> res)))

  // the local tool functions of the server the caller can see
  private def ownFunctions(config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env): Seq[LlmToolFunction] = {
    val ext = env.adminExtensions.extension[AiExtension].get
    lazy val ctx = McpConnectorRules.context(attrs)
    config.functionRefs.flatMap(r => ext.states.toolFunction(r)).filter(f => config.exposesFunction(f.name, ctx))
  }

  // In meta mode, the tools of the connectors are behind the 5 virtualization tools (list_servers / list_tools /
  // get_tool_schema / search_tools / execute), as the ones of a Meta connector. Local functions stay listed directly,
  // and resources/prompts are not affected.
  private def isMetaTool(config: McpProxyEndpointConfig, name: String, attrs: TypedMap)(using env: Env): Boolean =
    config.exposeAsMeta && MetaMcpClient.toolSpecsByName.contains(name) && !ownFunctions(config, attrs).exists(_.name == name)

  private def metaTools(config: McpProxyEndpointConfig)(using env: Env, ec: ExecutionContext): MetaMcpTools = {
    val ext = env.adminExtensions.extension[AiExtension].get
    val connectors = config.mcpRefs.flatMap(r => ext.states.mcpConnector(r)).filter(_.enabled)
    new MetaMcpTools(connectors.map(c => new MetaConnector(config, c)), config.metaSemanticSearch)
  }

  // The meta tool behind a name, when it is served by one: by this server in meta mode, or by one of its connectors of kind
  // `meta`
  private def metaToolOf(config: McpProxyEndpointConfig, name: String, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Option[String]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    lazy val connectors = itemConnectors(config)
    // the tools of these connectors are known without asking a server
    def gives(c: McpConnector): Boolean = c.transport.isMeta && {
      val shown = MetaMcpClient.toolSpecs.map(_.name()).filter(c.allowsTool(_, ctx))
      config.connectorOptions.get(c.id).map(_.upstreamOf(name, shown).isDefined).getOrElse(shown.contains(name))
    }
    if (isMetaTool(config, name, attrs)) Future.successful(Some(name))
    else if (config.exposeAsMeta || !connectors.exists(gives) || ownFunctions(config, attrs).exists(_.name == name)) Future.successful(None)
    else resolveExposedTool(config, connectors, name, attrs).map(_.collect { case (c, upstream) if c.transport.isMeta => upstream })
  }

  // A connector of a server behind the meta tools: the server is in meta mode, or has a connector of kind `meta`, whose
  // filters add to the ones of the server (`filters`). Its tools are the ones of this server with nothing but the connector,
  // out of the meta mode: they have the names, the restrictions, the limits, the cache and the controls the server gives them.
  private class MetaConnector(config: McpProxyEndpointConfig, connector: McpConnector, filters: Option[Seq[McpItemFilters]] = None)(using env: Env, ec: ExecutionContext) extends MetaServer {
    private val alone = config.copy(exposeAsMeta = false, functionRefs = Seq.empty, mcpRefs = Seq(connector.id), itemFilters = filters.orElse(config.itemFilters))
    override def name: String = connector.name
    override def description: String = connector.description
    // not told to a caller who can use none of its tools. When they can not be listed, `list_tools` says why
    override def listed(attrs: TypedMap): Future[Boolean] = toolsList(alone, attrs).map(_.nonEmpty).recover { case _ => true }
    override def tools(attrs: TypedMap): Future[Seq[MetaTool]] = toolsList(alone, attrs).map(_.map { t =>
      new MetaTool((t \ "name").asOpt[String].getOrElse(""), (t \ "description").asOpt[String].getOrElse(""), (t \ "inputSchema").asOpt[JsValue].getOrElse(Json.obj()))
    })
    override def call(tool: String, arguments: JsValue, attrs: TypedMap): Future[Either[String, JsValue]] = {
      val args = arguments.asOpt[JsObject].getOrElse(Json.obj())
      val start = System.currentTimeMillis()
      callTool(alone, tool, args, attrs).map {
        case Left(unknown) if unknown == tool => Left(s"unknown tool '$tool'")
        case other                            => other
      }.andThen {
        case result => McpAuditHelper.emitMetaCall(config, tool, args, result, System.currentTimeMillis() - start, attrs)
      }.map(_.flatMap { payload =>
        val text = resultText(payload)
        if ((payload \ "isError").asOpt[Boolean].contains(true)) Left(text)
        else Right((payload \ "structuredContent").asOpt[JsObject].getOrElse(if (text.isEmpty) payload else MetaMcpClient.resultOf(text)))
      })
    }
  }

  // Full "tools" array: local tool functions + every mcp connector's tools.
  def toolsList(config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Seq[JsValue]] = {
    val localThunks: Seq[JsValue] = ownFunctions(config, attrs).map { wf =>
      val required: JsArray = wf.required.map(v => JsArray(v.map(_.json))).getOrElse(JsArray(wf.parameters.value.keySet.toSeq.map(_.json)))
      Json.obj(
        "name" -> wf.name,
        "description" -> wf.description,
        "inputSchema" -> Json.obj("type" -> "object", "properties" -> wf.parameters, "required" -> required),
      ) ++
        wf.outputSchema.map(v => Json.obj("outputSchema" -> v)).getOrElse(Json.obj()) ++
        wf.annotations.map(v => Json.obj("annotations" -> v)).getOrElse(Json.obj()) ++
        wf.meta.map(v => Json.obj("_meta" -> v)).getOrElse(Json.obj())
    }
    val connectorTools: Future[Seq[Seq[JsValue]]] = if (config.exposeAsMeta) Future.successful(Seq(MetaMcpClient.toolSpecs.map(McpSupport.toolSpecToJson)))
    else Future.sequence(itemConnectors(config).map { c =>
      val listed = if (c.isRawHttpTransport) {
        c.rawListTools(attrs).map(_.map(_.asInstanceOf[JsValue])).recoverWith { case _ => c.listTools(attrs).map(_.map(McpSupport.toolSpecToJson)) }
      } else {
        c.listTools(attrs).map(_.map(McpSupport.toolSpecToJson))
      }
      // the prefix, the names and the selection the server gives the tools of this connector, if any
      config.connectorOptions.get(c.id) match {
        case None           => listed
        case Some(exposure) => listed.map(exposure.expose)
      }
    })
    connectorTools.flatMap { perConnector =>
      // for ChatGPT, every tool is listed with the scopes it needs: calling one without them asks for them
      // a tool the api key of the caller may not use is not listed at all: no scope would open it
      val afterScope = (localThunks ++ perConnector.flatten).filter {
        case o: JsObject =>
          val name = (o \ "name").asOpt[String].getOrElse("")
          config.keyAllowsTool(name, attrs) && (config.chatgptCompat || config.toolAllowedFor(name, attrs))
        case _           => true
      }
      // Zero-Trust: anti-rug-pull pinning + description guardrail scan, before overlays are applied.
      applyZeroTrustToList(config, afterScope, attrs).map { kept =>
        kept.map {
          case o: JsObject => config.withSecuritySchemes(config.withAppMeta(config.overlays.applyTool(o)))
          case other       => other
        }
      }
    }
  }

  // Config identity used to namespace per-config datastore keys (pins, cache). Matches the cache `ident`.
  private def ztIdent(config: McpProxyEndpointConfig): String =
    config.serverRef.getOrElse(config.mcpRefs.mkString(",") + "|" + config.functionRefs.mkString(","))

  // Applies the two list-time zero-trust controls (A. pinning, B. description scan) to the tool list. A tool is
  // dropped only when the corresponding `*Enforce` flag is on; otherwise it stays and only an alert is emitted.
  private def applyZeroTrustToList(config: McpProxyEndpointConfig, tools: Seq[JsValue], attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Seq[JsValue]] = {
    val z = config.zeroTrust
    if (!z.pinningEnabled && !z.scanDescriptions) Future.successful(tools)
    else {
      val ident = ztIdent(config)
      Future.traverse(tools) {
        case o: JsObject =>
          val tool = (o \ "name").asOpt[String].getOrElse("")
          val pinF: Future[Boolean] =
            if (z.pinningEnabled) McpToolPinning.check(z, ident, o).map {
              case PinVerdict.Mutated(prev, curr) =>
                McpZeroTrustAudit.alert("rugpull", tool, Json.obj("previous" -> prev, "current" -> curr, "phase" -> "list"), z.pinningEnforce, attrs)
                !z.pinningEnforce
              case _ => true
            } else Future.successful(true)
          pinF.flatMap {
            case false => Future.successful(Option.empty[JsValue]) // dropped by pinning enforce
            case true =>
              if (z.scanDescriptions) {
                val text = Seq((o \ "name").asOpt[String], (o \ "description").asOpt[String]).flatten.mkString("\n")
                McpZeroTrust.scan(z.descriptionGuardrails, text, attrs).map {
                  case GuardrailResult.GuardrailDenied(msg) =>
                    McpZeroTrustAudit.alert("guardrail", tool, Json.obj("phase" -> "description", "reason" -> msg), z.guardrailsEnforce, attrs)
                    if (z.guardrailsEnforce) Option.empty[JsValue] else Some(o: JsValue)
                  case _ => Some(o: JsValue)
                }
              } else Future.successful(Some(o: JsValue))
          }
        case other => Future.successful(Some(other))
      }.map(_.flatten)
    }
  }

  // Identity of the caller for per-tool rate limiting: apikey > user > subject (or client) of the token > bearer
  // token > address of the caller.
  private def consumerKey(attrs: TypedMap)(using env: Env): String = {
    attrs.get(otoroshi.plugins.Keys.ApiKeyKey).map(ak => s"apikey:${ak.clientId}")
      .orElse(attrs.get(otoroshi.plugins.Keys.UserKey).map(u => s"user:${u.email}"))
      .orElse(attrs.get(McpOAuthFilterUtils.McpTokenSubjectKey).map(s => s"tok-$s"))
      .orElse(attrs.get(McpOAuthFilterUtils.McpUserAuthTokenKey).map(t => s"tok:${t.sha256.take(16)}"))
      .orElse(attrs.get(otoroshi.plugins.Keys.RequestKey).map(r => s"ip:${r.theIpAddress}"))
      .getOrElse("anon")
  }

  // The server the calls of a tool are counted for, and their results kept for: the virtual server, else what tells the
  // config of a plugin from another
  private def serverIdent(config: McpProxyEndpointConfig): String =
    config.resolvedFrom.getOrElse(s"${ztIdent(config)}|${config.name.getOrElse("")}").sha256.take(16)

  // Per-tool, per-consumer fixed-window (60s) rate limit of a server, backed by the shared datastore (cluster-wide).
  private def rateLimitAllows(config: McpProxyEndpointConfig, name: String, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Boolean] = {
    val limit = config.toolRateLimits.get(name).orElse(config.toolRateLimits.get("*")).getOrElse(0L)
    if (limit == McpRestrictions.UnreadableLimit) Future.successful(false)
    else if (limit <= 0L) Future.successful(true)
    else {
      val window = System.currentTimeMillis() / 60000L
      val key = s"${env.storageRoot}:llmext:mcp:rl:${serverIdent(config)}:${consumerKey(attrs)}:$name:$window"
      env.datastores.rawDataStore.incrby(key, 1L).flatMap { count =>
        (if (count == 1L) env.datastores.rawDataStore.pexpire(key, 60000L) else Future.successful(true)).map(_ => count <= limit)
      }
    }
  }

  // Per-tool result cache (opt-in via toolCacheTtls), backed by the shared datastore. Only successful
  // results are cached; the key includes the config identity to avoid cross-server collisions. The cached
  // value is the already-secured payload (post result-scan + redaction), so cache hits stay clean and the
  // guardrails don't re-run on every hit: two servers that do not show or secure their tools the same way do not share
  // it. A connector that calls its server for the caller has a result for each of the callers its server tells apart.
  // What a meta tool answers is never kept, see `callTool`.
  private def cachedCallTool(config: McpProxyEndpointConfig, name: String, arguments: JsObject, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[String, JsObject]] = {
    val ttl = config.toolCacheTtls.get(name).orElse(config.toolCacheTtls.get("*")).getOrElse(0L)
    if (ttl <= 0L) securedCallTool(config, name, arguments, attrs)
    else {
      val settings = Seq(config.filters, config.zeroTrust, config.connectorOptions, config.structuredResults).mkString("|").sha256
      val ident = (Seq(serverIdent(config), ztIdent(config), settings) ++ itemConnectors(config).flatMap(_.callerTarget(attrs))).mkString("|")
      val key = s"${env.storageRoot}:llmext:mcp:cache:${(ident + "|" + name + "|" + arguments.stringify).sha256}"
      def computeAndStore(): Future[Either[String, JsObject]] =
        securedCallTool(config, name, arguments, attrs).flatMap {
          case Right(payload) => env.datastores.rawDataStore.set(key, ByteString(payload.stringify), Some(ttl * 1000L)).map(_ => Right(payload))
          case left           => Future.successful(left) // denied/blocked results are never cached
        }
      env.datastores.rawDataStore.get(key).flatMap {
        case Some(bs) => Try(Json.parse(bs.utf8String).as[JsObject]).toOption match {
          case Some(jo) => rulesAllowCached(config, name, attrs).map(allowed => if (allowed) Right(jo) else Left(name))
          case None     => computeAndStore()
        }
        case None     => computeAndStore()
      }
    }
  }

  // The cache is shared by the callers, and a rule can refuse a tool to some of them: with rules, a cached result is only
  // given to a caller the tool is listed to
  private def rulesAllowCached(config: McpProxyEndpointConfig, name: String, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Boolean] = {
    val ruled = (config.filters ++ itemConnectors(config).flatMap(_.filters)).exists(_.hasToolRules)
    if (!ruled) Future.successful(true)
    else toolsList(config, attrs).map(_.exists(t => (t \ "name").asOpt[String].contains(name)))
  }

  // Text content of a tool result payload (the main prompt-injection vector seen by the LLM).
  private def resultText(payload: JsObject): String =
    (payload \ "content").asOpt[Seq[JsValue]].getOrElse(Seq.empty).flatMap(c => (c \ "text").asOpt[String]).mkString("\n")

  // Executes the tool then applies the two result-time zero-trust controls (B. result guardrail scan,
  // C. result redaction). A scan denial under enforce returns Left (blocked, never cached).
  private def securedCallTool(config: McpProxyEndpointConfig, name: String, arguments: JsObject, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[String, JsObject]] = {
    val z = config.zeroTrust
    callToolInternal(config, name, arguments, attrs).flatMap {
      case Right(payload) =>
        val scanned: Future[Either[String, JsObject]] =
          if (z.scanResults) McpZeroTrust.scan(z.resultGuardrails, resultText(payload), attrs).map {
            case GuardrailResult.GuardrailDenied(msg) =>
              McpZeroTrustAudit.alert("guardrail", name, Json.obj("phase" -> "result", "reason" -> msg), z.guardrailsEnforce, attrs)
              if (z.guardrailsEnforce) Left(s"tool result blocked: $msg") else Right(payload)
            case _ => Right(payload)
          } else Future.successful(Right(payload))
        scanned.map {
          case Right(p) if z.redactResults && z.redactionActive =>
            val redacted = McpRedaction.redactJson(p, z).asOpt[JsObject].getOrElse(p)
            if (redacted != p) McpZeroTrustAudit.alert("redaction", name, Json.obj("phase" -> "result"), blocked = false, attrs)
            Right(redacted)
          case other => other
        }
      case left => Future.successful(left)
    }
  }

  // At call time (defense in depth): if any list-time control is in enforce mode, the tool must still be a
  // member of the secured tools/list. This blocks direct calls to a tool that pinning or a description
  // guardrail removed — even from a client that never issued tools/list.
  private def pinningCallCheck(config: McpProxyEndpointConfig, name: String, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Option[String]] = {
    val z = config.zeroTrust
    val enforcesListMembership = (z.pinningEnabled && z.pinningEnforce) || (z.scanDescriptions && z.guardrailsEnforce)
    if (!enforcesListMembership) Future.successful(None)
    else toolsList(config, attrs).map { secured =>
      val present = secured.exists { case o: JsObject => (o \ "name").asOpt[String].contains(name); case _ => false }
      if (present) None else Some(s"tool '$name' blocked: failed zero-trust list checks")
    }
  }

  // Resolves and executes a tool call. Left = unknown tool / denied, Right = the result payload. Pipeline:
  // scope→tool authorization → zero-trust list re-check (enforce) → argument redaction → per-tool rate limit
  // → per-tool result cache (wrapping execution + result scan + result redaction).
  def callTool(config: McpProxyEndpointConfig, name: String, arguments: JsObject, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[String, JsObject]] = {
    val z = config.zeroTrust
    // a tool the api key may not use is unknown to it, as a tool hidden by scopes is
    if (!config.keyAllowsTool(name, attrs)) Future.successful(Left(name))
    else if (!config.toolAllowedFor(name, attrs)) Future.successful(if (config.chatgptCompat) Right(config.copy(authPrmUrl = config.authPrmUrl.map(u =>
      attrs.get(otoroshi.plugins.Keys.RequestKey).map(r => McpHostTemplate.resolve(u, r.theProtocol, r.theHost)).getOrElse(u))).insufficientScope(name, signedIn = !config.anonymous(attrs))) else Left(name))
    else pinningCallCheck(config, name, attrs).flatMap {
      case Some(deny) => Future.successful(Left(deny))
      case None =>
        val redactedArgs = if (z.redactArguments && z.redactionActive) McpRedaction.redactJson(arguments, z).asOpt[JsObject].getOrElse(arguments) else arguments
        rateLimitAllows(config, name, attrs).flatMap {
          case false => Future.successful(Left(s"rate limit exceeded for tool '$name'"))
          case true  => metaToolOf(config, name, attrs).flatMap {
            // the calls it carries come here one by one, and are counted, cached and scanned then
            case Some("execute") => callToolInternal(config, name, redactedArgs, attrs)
            // the quotas of the tool calls of the consumer, when a plugin of the route says them (McpToolsQuota)
            case metaTool        => McpToolsQuota.allows(attrs).flatMap {
              case Some(reason)              => Future.successful(Left(reason))
              // what it answers depends on the caller
              case None if metaTool.nonEmpty => securedCallTool(config, name, redactedArgs, attrs)
              case None                      => cachedCallTool(config, name, redactedArgs, attrs)
            }
          }
        }
    }
  }

  // The answer of a local function with `structuredResults`: its text, the json object it answered as
  // `structuredContent`, and `isError` when it failed (no response, or a status of 400 or more)
  private def structuredPayload(res: com.cloud.apim.otoroshi.extensions.aigateway.entities.LlmToolFunctionResult): JsObject = {
    val structured = Try(Json.parse(res.text)).toOption.collect { case o: JsObject => o }
    textPayload(res.text) ++
      structured.map(o => Json.obj("structuredContent" -> o)).getOrElse(Json.obj()) ++
      (if (res.isError) Json.obj("isError" -> true) else Json.obj())
  }

  // calls `upstream` on the connector that serves it
  private def callOnConnector(c: McpConnector, upstream: String, arguments: JsObject, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[String, JsObject]] = {
    if (c.isRawHttpTransport) {
      c.rawCallTool(upstream, arguments.stringify, attrs).map(Right(_)).recoverWith { case _ =>
        c.call(upstream, arguments.stringify, attrs).map(res => Right(textPayload(res)))
      }
    } else {
      c.call(upstream, arguments.stringify, attrs).map(res => Right(textPayload(res)))
    }
  }

  // With exposure options, an exposed name is resolved to its connector and its upstream name, the first connector
  // exposing it winning (as the first connector listing a name always did)
  private def resolveExposedTool(config: McpProxyEndpointConfig, connectors: Seq[McpConnector], name: String, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Option[(McpConnector, String)]] = {
    connectors.foldLeft(Future.successful(Option.empty[(McpConnector, String)])) { (acc, c) =>
      acc.flatMap {
        case found @ Some(_) => Future.successful(found)
        case None =>
          c.listTools(attrs).map(_.map(_.name())).recover { case _ => Seq.empty[String] }.map { upstreams =>
            config.connectorOptions.get(c.id) match {
              case None           => upstreams.find(_ == name).map(u => (c, u))
              case Some(exposure) => exposure.upstreamOf(name, upstreams).map(u => (c, u))
            }
          }
      }
    }
  }

  private def callToolInternal(config: McpProxyEndpointConfig, name: String, arguments: JsObject, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[String, JsObject]] = {
    val functionsMap = ownFunctions(config, attrs).map(f => (f.name, f)).toMap
    functionsMap.get(name) match {
      case Some(function) if config.structuredResults => function.callDetailed(arguments.stringify, attrs).map(res => Right(structuredPayload(res)))
      case Some(function) => function.call(arguments.stringify, attrs).map(res => Right(textPayload(res)))
      case None if isMetaTool(config, name, attrs) => metaTools(config).call(name, arguments, attrs).map { case (isError, text) =>
        Right(textPayload(text) ++ (if (isError) Json.obj("isError" -> true) else Json.obj()))
      }
      case None if config.exposeAsMeta => Future.successful(Left(name))
      case None =>
        val mcpConnectors = itemConnectors(config)
        if (config.connectorOptions.nonEmpty) {
          resolveExposedTool(config, mcpConnectors, name, attrs).flatMap {
            case None                  => Future.successful(Left(name))
            case Some((c, upstream))   => callOnConnector(c, upstream, arguments, attrs)
          }
        } else {
          mcpConnectors.find(c => c.listToolsBlocking(attrs).exists(_.name() == name)) match {
            case None => Future.successful(Left(name))
            case Some(c) => callOnConnector(c, name, arguments, attrs)
          }
        }
    }
  }

  // The connectors asked for their resources and their templates, and for their prompts: none for a caller that did not
  // sign in when the server opens none of them
  private def resourceConnectors(config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Seq[McpConnector] =
    if (config.anonymous(attrs) && config.publicResources.isEmpty) Seq.empty else itemConnectors(config)
  private def promptConnectors(config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Seq[McpConnector] =
    if (config.anonymous(attrs) && config.publicPrompts.isEmpty) Seq.empty else itemConnectors(config)
  private def itemConnectors(config: McpProxyEndpointConfig)(using env: Env, ec: ExecutionContext): Seq[McpConnector] = {
    val ext = env.adminExtensions.extension[AiExtension].get
    config.mcpRefs.flatMap(r => ext.states.mcpConnector(r)).map(config.applyFiltersTo).map { c =>
      // what is behind a connector of kind `meta` is served by this server too, as in meta mode
      if (c.transport.isMeta) c.copy(servedBehind = Some(behind => new MetaConnector(config, behind, Some(c.filters.map(_.behindMeta))))) else c
    }
  }

  // Full "resources" array: this server's managed (static) resources + every connector's resources.
  def resourcesList(config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Seq[JsValue]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    val mcpConnectors = resourceConnectors(config, attrs)
    val staticJson: Seq[JsValue] = config.resources.filter(r => config.exposesResource(r.name, r.uri, ctx) && config.resourceAllowedFor(r.name, r.uri, attrs)).map(_.listJson)
    // recover per connector: a connector that doesn't support resources/list (-32601) must not break the aggregate
    Future.sequence(mcpConnectors.map { c =>
      if (config.resourcesPassthrough && c.isRawHttpTransport) c.rawListResources(attrs).recover { case _ => Nil }
      else c.listResources(attrs).recover { case _ => Nil }.map(_.map(McpSupport.resourceToJson))
    }).map { perConnector =>
      // an uri is listed once, by what answers it on resources/read: the server's own resources, then its apps, then
      // the first connector listing it (a source serving the same app as the server, two sources sharing a resource)
      val own = config.resources.map(_.uri).toSet
      val apps = config.apps.filterNot(a => own.contains(a.uri))
      val taken = own ++ apps.map(_.uri)
      val seen = scala.collection.mutable.Set.empty[String]
      val fromConnectors = perConnector.flatten
        .filter(r => config.resourceAllowedFor((r \ "name").asOpt[String].getOrElse(""), (r \ "uri").asOpt[String].getOrElse(""), attrs))
        .filter(r => (r \ "uri").asOpt[String].forall(u => !taken.contains(u) && seen.add(u)))
      (staticJson ++ fromConnectors).map {
        case o: JsObject => config.overlays.applyResource(o)
        case other => other
      } ++ apps.filter(a => config.resourceAllowedFor(a.name, a.uri, attrs)).map(_.listJson)
    }
  }

  // Reads a resource by uri. Managed (static) resources take precedence; otherwise it falls back to the
  // upstream connectors. Returns the `contents` array (empty when nothing matches, or when the caller can not list it).
  def readResource(config: McpProxyEndpointConfig, uri: String, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Seq[JsObject]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    config.resources.find(_.uri == uri) match {
      case Some(res) if config.exposesResource(res.name, res.uri, ctx) && config.resourceAllowedFor(res.name, res.uri, attrs) =>
        res.read(attrs, config.resourceFetchAllowedHosts, config.emitAuditEvents).map(Seq(_))
      case Some(_) => Future.successful(Seq.empty)
      case None if config.appBindings.nonEmpty && config.apps.exists(_.uri == uri) =>
        Future.successful(config.apps.find(_.uri == uri).filter(a => config.resourceAllowedFor(a.name, a.uri, attrs)).map(_.contentsJson).toSeq)
      case None =>
        val mcpConnectors = resourceConnectors(config, attrs)
        if (config.resourcesPassthrough) readResourcePassthrough(config, mcpConnectors, uri, attrs)
        else Future.sequence(mcpConnectors.map(c => c.listResources(attrs).recover { case _ => Nil }.map(resources => (c, resources)))).flatMap { connectorsWithResources =>
          val matchingConnectors = connectorsWithResources.collect {
            case (connector, resources) if resources.exists(r => r.uri() == uri && config.resourceAllowedFor(r.name(), uri, attrs)) => connector
          }
          Future.sequence(matchingConnectors.map(_.readResource(uri, attrs))).map { results =>
            results.flatten.headOption.map(_.contents().asScala.toSeq.map(McpSupport.resourceContentsToJson)).getOrElse(Seq.empty)
          }
        }
    }
  }

  // `resources/read` with `resourcesPassthrough`: the http connectors answer as their server does (with the `_meta`
  // of the contents), the others through langchain4j, as before. The first connector listing the uri answers.
  private def readResourcePassthrough(config: McpProxyEndpointConfig, connectors: Seq[McpConnector], uri: String, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Seq[JsObject]] = {
    connectors.foldLeft(Future.successful(Option.empty[Seq[JsObject]])) { (acc, c) =>
      acc.flatMap {
        case found @ Some(_) => Future.successful(found)
        case None =>
          if (c.isRawHttpTransport) {
            c.rawListResources(attrs).recover { case _ => Nil }.flatMap { resources =>
              if (resources.exists(r => (r \ "uri").asOpt[String].contains(uri) && config.resourceAllowedFor((r \ "name").asOpt[String].getOrElse(""), uri, attrs))) c.rawReadResource(uri, attrs)
              else Future.successful(None)
            }
          } else {
            c.listResources(attrs).recover { case _ => Nil }.flatMap { resources =>
              if (resources.exists(r => r.uri() == uri && config.resourceAllowedFor(r.name(), uri, attrs))) c.readResource(uri, attrs).map(_.map(_.contents().asScala.toSeq.map(McpSupport.resourceContentsToJson)))
              else Future.successful(None)
            }
          }
      }
    }.map(_.getOrElse(Seq.empty))
  }

  // Full "resourceTemplates" array: every connector's resource templates (no managed templates), overlaid.
  def templatesList(config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Seq[JsValue]] = {
    val mcpConnectors = resourceConnectors(config, attrs)
    // recover per connector: a connector that doesn't support resources/templates/list (-32601) must not break the aggregate
    Future.sequence(mcpConnectors.map { c =>
      if (config.resourcesPassthrough && c.isRawHttpTransport) c.rawListResourceTemplates(attrs).recover { case _ => Nil }
      else c.listResourceTemplates(attrs).recover { case _ => Nil }.map(_.map(McpSupport.resourceTemplateToJson))
    }).map(perConnector => perConnector.flatten
      .filter(t => config.resourceAllowedFor((t \ "name").asOpt[String].getOrElse(""), (t \ "uriTemplate").asOpt[String].getOrElse(""), attrs))
      .map(config.overlays.applyResourceTemplate).map(_.asInstanceOf[JsValue]))
  }

  // Full "prompts" array: this server's managed (static) prompts + every connector's prompts.
  def promptsList(config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Seq[JsValue]] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    val mcpConnectors = promptConnectors(config, attrs)
    val staticJson: Seq[JsValue] = config.prompts.filter(p => config.exposesPrompt(p.name, ctx) && config.promptAllowedFor(p.name, attrs) && p.available).map(_.listJson)
    // recover per connector: a connector that doesn't support prompts/list (-32601) must not break the aggregate
    Future.sequence(mcpConnectors.map(c => c.listPrompts(attrs).recover { case _ => Nil })).map(perConnector => (staticJson ++ perConnector.flatten.filter(p => config.promptAllowedFor(p.name(), attrs)).map(McpSupport.promptToJson)).map {
      case o: JsObject => config.overlays.applyPrompt(o)
      case other => other
    })
  }

  // Resolves a prompts/get. Managed (static) prompts take precedence; otherwise it falls back to the upstream
  // connectors. Returns the `{ description, messages }` payload (empty when the caller can not list the prompt).
  def getPrompt(config: McpProxyEndpointConfig, name: String, arguments: Map[String, Object], attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[JsObject] = {
    lazy val ctx = McpConnectorRules.context(attrs)
    config.prompts.find(p => p.name == name && p.available) match {
      case Some(prompt) if config.exposesPrompt(name, ctx) && config.promptAllowedFor(name, attrs) =>
        Future.successful(prompt.getJson(arguments.view.mapValues(_.toString).toMap, attrs))
      case own =>
        val mcpConnectors = if (own.isDefined || !config.promptAllowedFor(name, attrs)) Seq.empty else promptConnectors(config, attrs)
        Future.sequence(mcpConnectors.map(c => c.listPrompts(attrs).recover { case _ => Nil }.map(prompts => (c, prompts)))).flatMap { connectorsWithPrompts =>
          val matchingConnectors = connectorsWithPrompts.collect {
            case (connector, prompts) if prompts.exists(_.name() == name) => connector
          }
          Future.sequence(matchingConnectors.map(_.getPrompt(name, arguments, attrs))).map { results =>
            val result = results.flatten.headOption
            Json.obj(
              "description" -> result.map(_.description()).getOrElse("").json,
              "messages" -> JsArray(result.map(_.messages().asScala).getOrElse(Seq.empty).map { m =>
                Json.obj(
                  "role" -> m.role().name().toLowerCase,
                  "content" -> McpSupport.promptContentToJson(m.content()),
                )
              }),
            )
          }
        }
    }
  }
}

case class SseSession(
  sessionId: String,
  canceledRequests: TrieMap[Long, Unit] = new TrieMap[Long, Unit](),
  ready: AtomicBoolean = new AtomicBoolean(false),
  finished: AtomicBoolean = new AtomicBoolean(false),
  ref: AtomicReference[SourceQueueWithComplete[JsValue]] = new AtomicReference[SourceQueueWithComplete[JsValue]]()
) {

  def init(): Source[JsValue, ?] = {
    val stream = Source
      .queue[JsValue](1000, OverflowStrategy.dropHead)
      .takeWhile(_ => !finished.get())
      .mapMaterializedValue { v =>
        ref.set(v)
      }
    stream
  }

  def send(id: Long, payload: JsValue)(using ec: ExecutionContext): Unit = {
    if (!canceledRequests.contains(id)) {
      Option(ref.get()).foreach(_.offer(Json.obj(
        "jsonrpc" -> "2.0",
        "id" -> id,
        "result" -> payload
      )))/*.debug(o => println(s"session ${sessionId} send- ${o.stringify}"))).andThen {
        case t => println(t)
      })*/
    }
  }

  def sendError(id: Long, code: Int, message: String, data: JsValue): Unit = {
    if (!canceledRequests.contains(id)) {
      Option(ref.get()).foreach(_.offer(Json.obj(
        "jsonrpc" -> "2.0",
        "id" -> id,
        "error" -> Json.obj(
          "code" -> code,
          "message" -> message,
          "data" -> data,
        )
      )))//.debug(o => println(s"session ${sessionId} error - ${o.stringify}"))))
    }
  }
}

class McpSseEndpoint extends NgBackendCall with NgAccessValidator {

  override def name: String = "Cloud APIM - MCP SSE Endpoint (deprecated)"
  override def description: Option[String] = "Exposes tool functions as an MCP server using the SSE Transport (deprecated)".some

  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))
  override def steps: Seq[NgStep] = Seq(NgStep.ValidateAccess, NgStep.CallBackend)
  override def useDelegates: Boolean = false
  override def defaultConfigObject: Option[NgPluginConfig] = Some(McpProxyEndpointConfig.default)

  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = McpProxyEndpointConfig.configFlow
  override def configSchema: Option[JsObject] = McpProxyEndpointConfig.configSchema

  private val sessions = new TrieMap[String, SseSession]()

  override def start(env: Env): Future[Unit] = {
    env.adminExtensions.extension[AiExtension].foreach { ext =>
      ext.logger.info("the 'MCP SSE Endpoint' plugin is available !")
    }
    ().vfuture
  }

  override def access(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    McpOAuthFilterUtils.access(ctx, internalName)
  }

  def error(status: Int, msg: String): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    // println(s"http error: ${status} - ${msg}")
    NgProxyEngineError.NgResultProxyEngineError(Results.Status(status)(Json.obj("error" -> msg))).leftf
  }

  def jsonRpcResponse(id: Long, payload: JsValue)(using attrs: TypedMap): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val envelope = Json.obj(
      "jsonrpc" -> "2.0",
      "id" -> id,
      "result" -> payload
    )
    McpAuditHelper.record(attrs, envelope)
    BackendCallResponse(NgPluginHttpResponse.fromResult(Results.Ok(envelope)), None).rightf
  }

  def emptyResp(id: Long)(using attrs: TypedMap): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    jsonRpcResponse(id, Json.obj())
  }

  def initialize(id: Long, request: JsValue, session: SseSession, config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    given _attrs: TypedMap = attrs
    config.computeCapabilities(attrs, includeLogging = false).flatMap { capabilities =>
      val response = Json.obj(
        "protocolVersion" -> McpProtocol.negotiateLegacy(request.select("params").select("protocolVersion").asOpt[String]),
        "capabilities" -> capabilities,
        "serverInfo" -> Json.obj("name" ->
          config.name.getOrElse("otoroshi-sse-endpoint").json,
          "version" -> config.version.getOrElse("1.0.0").json,
        ),
      ) ++ config.instructions.map(i => Json.obj("instructions" -> i)).getOrElse(Json.obj())
      session.send(id, response)
      jsonRpcResponse(id, response)
    }
  }

  def getToolList(id: Long, session: SseSession, config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    given _attrs: TypedMap = attrs
    McpProxyLogic.toolsList(config, attrs).flatMap { tools =>
      val response = Json.obj("tools" -> JsArray(tools))
      session.send(id, response)
      jsonRpcResponse(id, response)
    }
  }

  def toolsCall(id: Long, session: SseSession, request: JsValue, config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    given _attrs: TypedMap = attrs
    val params = request.select("params").asOpt[JsObject].getOrElse(Json.obj())
    val name = params.select("name").asString
    val arguments = params.select("arguments").asOpt[JsObject].getOrElse(Json.obj())
    McpProxyLogic.callTool(config, name, arguments, attrs).flatMap {
      case Left(unknown) =>
        session.sendError(id, 0, s"unknown function ${unknown}", Json.obj("name" -> unknown))
        error(400, s"unknown function ${unknown}")
      case Right(payload) =>
        session.send(id, payload)
        jsonRpcResponse(id, payload)
    }
  }

  def getResourcesList(id: Long, session: SseSession, config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    given _attrs: TypedMap = attrs
    McpProxyLogic.resourcesList(config, attrs).flatMap { resources =>
      val payload = Json.obj("resources" -> JsArray(resources))
      session.send(id, payload)
      jsonRpcResponse(id, payload)
    }
  }

  def getPromptsList(id: Long, session: SseSession, config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    given _attrs: TypedMap = attrs
    McpProxyLogic.promptsList(config, attrs).flatMap { prompts =>
      val payload = Json.obj("prompts" -> JsArray(prompts))
      session.send(id, payload)
      jsonRpcResponse(id, payload)
    }
  }

  def getTemplatesList(id: Long, session: SseSession, config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    given _attrs: TypedMap = attrs
    McpProxyLogic.templatesList(config, attrs).flatMap { templates =>
      val payload = Json.obj("resourceTemplates" -> JsArray(templates))
      session.send(id, payload)
      jsonRpcResponse(id, payload)
    }
  }

  def readResource(id: Long, json: JsValue, session: SseSession, config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    given _attrs: TypedMap = attrs
    json.select("params").select("uri").asOpt[String] match {
      case None => jsonRpcResponse(id, Json.obj("error" -> "missing uri parameter"))
      case Some(uri) =>
        McpProxyLogic.readResource(config, uri, attrs).flatMap { contents =>
          val payload = Json.obj("contents" -> JsArray(contents))
          session.send(id, payload)
          jsonRpcResponse(id, payload)
        }
    }
  }

  def getPromptHandler(id: Long, json: JsValue, session: SseSession, config: McpProxyEndpointConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    given _attrs: TypedMap = attrs
    json.select("params").select("name").asOpt[String] match {
      case None => jsonRpcResponse(id, Json.obj("error" -> "missing name parameter"))
      case Some(name) =>
        val arguments: Map[String, Object] = json.select("params").select("arguments").asOpt[JsObject].map { obj =>
          obj.value.view.mapValues(v => v.asOpt[String].getOrElse(v.stringify).asInstanceOf[Object]).toMap
        }.getOrElse(Map.empty)
        McpProxyLogic.getPrompt(config, name, arguments, attrs).flatMap { payload =>
          session.send(id, payload)
          jsonRpcResponse(id, payload)
        }
    }
  }

  override def callBackend(ctx: NgbBackendCallContext, delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    ctx.cachedConfig(internalName)(McpProxyEndpointConfig.format).getOrElse(McpProxyEndpointConfig.default).resolve() match {
      case None         => NgProxyEngineError.NgResultProxyEngineError(McpProxyEndpointConfig.NotServed).leftf
      case Some(config) => serve(ctx, config)
    }
  }

  private def serve(ctx: NgbBackendCallContext, config: McpProxyEndpointConfig)(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    if (ctx.request.method.toLowerCase() == "get") {
      val sessionId = if (env.isDev) ctx.request.queryParam("sessionId").getOrElse(IdGenerator.token(16)) else IdGenerator.token(16)
      val session = SseSession(sessionId)
      // println(s"adding session: ${sessionId}")
      sessions.put(sessionId, session)
      val sessionSource: Source[ByteString, ?] = session.init().map(v => s"event: message\ndata: ${v.stringify}\n\n".byteString)
      val source: Source[ByteString, ?] = Source.single(ByteString(s"event: endpoint\ndata: ${ctx.rawRequest.path}?sessionId=${sessionId}\n\n"))
        .concat(sessionSource)
        .alsoTo(Sink.onComplete {
          case _ =>
            // println(s"removing session: ${sessionId}")
            sessions.remove(sessionId)
        })
      BackendCallResponse.apply(NgPluginHttpResponse(
        status = 200,
        headers = Map(
          "Content-Type" -> "text/event-stream",
          "Transfer-Encoding" -> "chunked",
        ),
        cookies = Seq.empty,
        body = source
      ), None).rightf
    } else if (ctx.request.hasBody && ctx.request.method.toLowerCase() == "post") {
      ctx.request.queryParam("sessionId") match {
        case None => error(400, s"no session not found")
        case Some(sessionId) => {
          sessions.get(sessionId) match {
            case None =>
              val count = ctx.request.queryParam("redirectCount").map(_.toInt).getOrElse(0)
              if (count < 10) {
                // println("redirect")
                val nextCount = count + 1
                NgProxyEngineError.NgResultProxyEngineError(Results.SeeOther(s"${ctx.rawRequest.theProtocol}://${ctx.rawRequest.theHost}${ctx.request.path}?sessionId=${sessionId}&redirectCount=${nextCount}")).leftf
              } else {
                error(400, s"session not found: ${sessionId}")
              }
            case Some(session) => {
              ctx.request.body.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
                // println(s"received client command raw ${sessionId} : ${bodyRaw.utf8String}")
                Try(bodyRaw.utf8String.parseJson) match {
                  case Failure(_) => error(400,"error while parsing json-rpc payload")
                  case Success(json) => {
                    given _attrs: TypedMap = ctx.attrs
                    val id = json.select("id").asOpt[Long].getOrElse(0L)
                    val method = json.select("method").asOpt[String].getOrElse("--")
                    val start = System.currentTimeMillis()
                    val result: Future[Either[NgProxyEngineError, BackendCallResponse]] = method match {
                      case "initialize" => initialize(id, json, session, config, ctx.attrs)
                      case "shutdown" => {
                        session.finished.set(true)
                        session.send(id, Json.obj())
                        emptyResp(id)
                      }
                      case "exit" => {
                        session.finished.set(true)
                        session.send(id, Json.obj())
                        emptyResp(id)
                      }
                      case "ping" => {
                        session.send(id, Json.obj())
                        jsonRpcResponse(id, Json.obj())
                      }
                      case "cancelled" => {
                        session.canceledRequests.put(id, ())
                        emptyResp(id)
                      }
                      case "notifications/cancelled" => {
                        session.canceledRequests.put(id, ())
                        emptyResp(id)
                      }
                      case "notifications/initialized" => {
                        session.ready.set(true)
                        emptyResp(id)
                      }
                      case "tools/list" if session.ready.get() => getToolList(id, session, config, ctx.attrs)
                      case "resources/list" if session.ready.get() => getResourcesList(id, session, config, ctx.attrs)
                      case "resources/read" if session.ready.get() => readResource(id, json, session, config, ctx.attrs)
                      case "resources/templates/list" if session.ready.get() => getTemplatesList(id, session, config, ctx.attrs)
                      case "prompts/list" if session.ready.get() => getPromptsList(id, session, config, ctx.attrs)
                      case "prompts/get" if session.ready.get() => getPromptHandler(id, json, session, config, ctx.attrs)
                      case "tools/call" if session.ready.get() => toolsCall(id, session, json, config, ctx.attrs)
                      case _ => {
                        jsonRpcResponse(id, Json.obj("error" -> "method unsupported", "error_details" -> Json.obj("method" -> method, "ready" -> session.ready.get())))
                      }
                    }
                    result.onComplete { r =>
                      val dur = System.currentTimeMillis() - start
                      McpAuditHelper.markMetrics(method, dur, isError = !r.toOption.exists(_.isRight))
                      if (config.emitAuditEvents) {
                        // the request posting the message, when the server keeps it
                        val http = if (config.auditHttpRequest) McpAuditHelper.httpRequestOf(ctx.attrs) else Json.obj()
                        r match {
                          case Success(Right(_)) =>
                            McpAuditHelper.emit(method, JsNumber(id), json, dur, "sse", None, ctx.attrs, McpAuditHelper.recorded(ctx.attrs), extra = http)
                          case Success(Left(_)) =>
                            McpAuditHelper.emit(method, JsNumber(id), json, dur, "sse", Some("proxy_engine_error"), ctx.attrs, McpAuditHelper.recorded(ctx.attrs), extra = http)
                          case Failure(ex) =>
                            McpAuditHelper.emit(method, JsNumber(id), json, dur, "sse", Some(ex.getMessage), ctx.attrs, extra = http)
                        }
                      }
                    }
                    result
                  }
                }
              }
            }
          }
        }
      }
    } else {
      NgProxyEngineError.NgResultProxyEngineError(Results.BadRequest(Json.obj("error" -> "bad request"))).leftf
    }
  }
}

class McpWebsocketEndpoint extends NgWebsocketBackendPlugin with NgAccessValidator {

  override def name: String = "Cloud APIM - MCP WebSocket Endpoint (experimental)"
  override def description: Option[String] = "Exposes tool functions as an MCP server using the (non-official, experimental) WebSocket Transport".some

  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))
  override def steps: Seq[NgStep] = Seq(NgStep.ValidateAccess, NgStep.CallBackend)
  override def defaultConfigObject: Option[NgPluginConfig] = Some(McpProxyEndpointConfig.default)

  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = McpProxyEndpointConfig.configFlow
  override def configSchema: Option[JsObject] = McpProxyEndpointConfig.configSchema

  override def start(env: Env): Future[Unit] = {
    env.adminExtensions.extension[AiExtension].foreach { ext =>
      ext.logger.info("the 'MCP WebSocket Endpoint' plugin is available !")
    }
    ().vfuture
  }

  override def access(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    McpOAuthFilterUtils.access(ctx, internalName)
  }

  override def callBackend(ctx: NgWebsocketPluginContext)(using env: Env, ec: ExecutionContext): Flow[Message, Message, ?] = {
    ctx.cachedConfig(internalName)(McpProxyEndpointConfig.format).getOrElse(McpProxyEndpointConfig.default).resolve() match {
      // refused by `access` already
      case None         => Flow.fromSinkAndSourceCoupled(Sink.ignore, Source.empty[Message])
      case Some(config) => ActorFlow
        .actorRef(out => McpActor.props(out, config, env, ctx.attrs))(using env.otoroshiActorSystem, env.otoroshiMaterializer)
    }
  }
}

object McpActor {
  def props(out: ActorRef, config: McpProxyEndpointConfig, env: Env, attrs: TypedMap) = Props(new McpActor(out, config, env, attrs))
}

class McpActor(out: ActorRef, config: McpProxyEndpointConfig, env: Env, attrs: TypedMap) extends Actor {

  given ec: ExecutionContext = env.otoroshiExecutionContext

  val ready = new AtomicBoolean(false)
  val canceledRequests = new TrieMap[Long, Unit]()

  def send(msg: JsValue): Unit = {
    val id = msg.select("id").asLong
    if (!canceledRequests.contains(id)) {
      out ! play.api.http.websocket.TextMessage(msg.stringify)
    }
  }

  def jsonRpcResponse(id: Long, payload: JsValue): JsValue = {
    Json.obj(
      "jsonrpc" -> "2.0",
      "id" -> id,
      "result" -> payload
    )
  }

  def jsonRpcError(id: Long, code: Int, message: String, data: JsValue): JsValue = {
    Json.obj(
      "jsonrpc" -> "2.0",
      "id" -> id,
      "result" -> Json.obj(
        "code" -> code,
        "message" -> message,
        "data" -> data
      )
    )
  }

  def emptyResp(id: Long): JsValue = {
    jsonRpcResponse(id, Json.obj())
  }

  def initialize(id: Long, request: JsValue): Future[JsValue] = {
    given e: Env = env
    given ec: ExecutionContext = env.otoroshiExecutionContext
    config.computeCapabilities(attrs, includeLogging = false).map { capabilities =>
      val response = Json.obj(
        "protocolVersion" -> McpProtocol.negotiateLegacy(request.select("params").select("protocolVersion").asOpt[String]),
        "capabilities" -> capabilities,
        "serverInfo" -> Json.obj(
          "name" -> config.name.getOrElse("otoroshi-ws-endpoint").json,
          "version" -> config.version.getOrElse("1.0.0").json,
        ),
      ) ++ config.instructions.map(i => Json.obj("instructions" -> i)).getOrElse(Json.obj())
      jsonRpcResponse(id, response)
    }
  }

  def getToolList(id: Long, config: McpProxyEndpointConfig, attrs: TypedMap): Future[JsValue] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    McpProxyLogic.toolsList(config, attrs).map { tools =>
      jsonRpcResponse(id, Json.obj("tools" -> JsArray(tools)))
    }
  }

  def toolsCall(id: Long, request: JsValue, config: McpProxyEndpointConfig, attrs: TypedMap): Future[JsValue] = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    given ev: Env = env
    val params = request.select("params").asOpt[JsObject].getOrElse(Json.obj())
    val name = params.select("name").asString
    val arguments = params.select("arguments").asOpt[JsObject].getOrElse(Json.obj())
    McpProxyLogic.callTool(config, name, arguments, attrs).map {
      case Left(unknown) => jsonRpcError(id, 400, s"unknown function ${unknown}", Json.obj())
      case Right(payload) => jsonRpcResponse(id, payload)
    }
  }

  def getResourcesList(id: Long, attrs: TypedMap): Future[JsValue] = {
    McpProxyLogic.resourcesList(config, attrs)(using env, ec).map { resources =>
      jsonRpcResponse(id, Json.obj("resources" -> JsArray(resources)))
    }(using ec)
  }

  def getPromptsList(id: Long, attrs: TypedMap): Future[JsValue] = {
    McpProxyLogic.promptsList(config, attrs)(using env, ec).map { prompts =>
      jsonRpcResponse(id, Json.obj("prompts" -> JsArray(prompts)))
    }(using ec)
  }

  def getTemplatesList(id: Long, attrs: TypedMap): Future[JsValue] = {
    McpProxyLogic.templatesList(config, attrs)(using env, ec).map { templates =>
      jsonRpcResponse(id, Json.obj("resourceTemplates" -> JsArray(templates)))
    }(using ec)
  }

  def readResource(id: Long, json: JsValue, attrs: TypedMap): Future[JsValue] = {
    json.select("params").select("uri").asOpt[String] match {
      case None => jsonRpcResponse(id, Json.obj("error" -> "missing uri parameter")).vfuture
      case Some(uri) =>
        McpProxyLogic.readResource(config, uri, attrs)(using env, ec).map { contents =>
          jsonRpcResponse(id, Json.obj("contents" -> JsArray(contents)))
        }(using ec)
    }
  }

  def getPromptHandler(id: Long, json: JsValue, attrs: TypedMap): Future[JsValue] = {
    json.select("params").select("name").asOpt[String] match {
      case None => jsonRpcResponse(id, Json.obj("error" -> "missing name parameter")).vfuture
      case Some(name) =>
        val arguments: Map[String, Object] = json.select("params").select("arguments").asOpt[JsObject].map { obj =>
          obj.value.view.mapValues(v => v.asOpt[String].getOrElse(v.stringify).asInstanceOf[Object]).toMap
        }.getOrElse(Map.empty)
        McpProxyLogic.getPrompt(config, name, arguments, attrs)(using env, ec).map { payload =>
          jsonRpcResponse(id, payload)
        }(using ec)
    }
  }

  def handle(data: String): Unit = {
    // println(s"handle ws raw message: ${data}")
    // a server that is disabled, or deleted, closes the connections opened before
    if (!config.stillServed(using env)) self ! PoisonPill
    else Try(data.parseJson) match {
      case Failure(_) => send(jsonRpcError(0, 400, "error while parsing json-rpc payload", Json.obj()))
      case Success(json) => {
        val id = json.select("id").asOpt[Long].getOrElse(0L)
        val method = json.select("method").asOpt[String].getOrElse("--")
        val start = System.currentTimeMillis()
        val resp: Future[JsValue] = method match {
          case "initialize" => initialize(id, json)
          case "shutdown" => {
            self ! PoisonPill
            emptyResp(id).vfuture
          }
          case "exit" => {
            self ! PoisonPill
            emptyResp(id).vfuture
          }
          case "ping" => jsonRpcResponse(id, Json.obj()).vfuture
          case "cancelled" => {
            canceledRequests.put(id, ())
            emptyResp(id).vfuture
          }
          case "notifications/cancelled" => {
            canceledRequests.put(id, ())
            emptyResp(id).vfuture
          }
          case "notifications/initialized" => {
            ready.set(true)
            emptyResp(id).vfuture
          }
          case "tools/list" if ready.get() => getToolList(id, config, attrs)
          case "resources/list" if ready.get() => getResourcesList(id, attrs)
          case "resources/read" if ready.get() => readResource(id, json, attrs)
          case "resources/templates/list" if ready.get() => getTemplatesList(id, attrs)
          case "prompts/list" if ready.get() => getPromptsList(id, attrs)
          case "prompts/get" if ready.get() => getPromptHandler(id, json, attrs)
          case "tools/call" if ready.get() => toolsCall(id, json, config, attrs)
          case _ => {
            jsonRpcResponse(id, Json.obj("error" -> "method unsupported", "error_details" -> Json.obj("method" -> method, "ready" -> ready.get()))).vfuture
          }
        }
        resp.onComplete { r =>
          val dur = System.currentTimeMillis() - start
          McpAuditHelper.markMetrics(method, dur, isError = r.isFailure)(using env)
          if (config.emitAuditEvents) {
            r match {
              case Success(response) =>
                McpAuditHelper.emit(method, JsNumber(id), json, dur, "websocket", None, attrs, response)(using env)
              case Failure(ex) =>
                McpAuditHelper.emit(method, JsNumber(id), json, dur, "websocket", Some(ex.getMessage), attrs)(using env)
            }
          }
        }
        resp.map(r => send(r))(using env.otoroshiExecutionContext)
      }
    }
  }

  override def receive: Receive = {
    case play.api.http.websocket.TextMessage(data)                => handle(data)
    case play.api.http.websocket.BinaryMessage(data)              => handle(data.utf8String)
    case play.api.http.websocket.PingMessage(_)                   => out ! play.api.http.websocket.PongMessage(ByteString.empty)
    case play.api.http.websocket.CloseMessage(statusCode, reason) => self ! PoisonPill
    case play.api.http.websocket.PongMessage(_)                   => ()
    case m                                                        =>  {
      AiExtension.logger.debug(s"unhandled websocket message: ${m.getClass.getName}")
    }
  }
}

class McpRespEndpoint extends NgBackendCall with NgAccessValidator {

  override def name: String = "Cloud APIM - MCP Streamable HTTP Endpoint"
  override def description: Option[String] = "Exposes tool functions as an MCP server using the streamable HTTP Transport (MCP 2025-11-25 or stateless 2026-07-28)".some

  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))
  override def steps: Seq[NgStep] = Seq(NgStep.ValidateAccess, NgStep.CallBackend)
  override def useDelegates: Boolean = false
  override def defaultConfigObject: Option[NgPluginConfig] = Some(McpProxyEndpointConfig.default)

  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = McpProxyEndpointConfig.configFlow
  override def configSchema: Option[JsObject] = McpProxyEndpointConfig.configSchema

  override def start(env: Env): Future[Unit] = {
    env.adminExtensions.extension[AiExtension].foreach { ext =>
      ext.logger.info("the 'MCP Streamable HTTP Endpoint' plugin is available !")
    }
    ().vfuture
  }

  override def access(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    McpOAuthFilterUtils.access(ctx, internalName)
  }

  override def callBackend(ctx: NgbBackendCallContext, delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    ctx.cachedConfig(internalName)(McpProxyEndpointConfig.format).getOrElse(McpProxyEndpointConfig.default).resolve() match {
      case None         => NgProxyEngineError.NgResultProxyEngineError(McpProxyEndpointConfig.NotServed).leftf
      case Some(config) => McpStreamableHttpServer.handle(ctx, McpProxyEndpointBackend(config))
    }
  }
}

case class McpProtectedResourceMetadataConfig(
  serverRef: Option[String] = None,
  authModuleRef: Option[String] = None,
  resource: Option[String] = None,
  scopesSupported: Option[Seq[String]] = None,
  bearerMethodsSupported: Seq[String] = Seq("header", "query"),
  resourceDocumentation: Option[String] = None,
) extends NgPluginConfig {
  def json: JsValue = McpProtectedResourceMetadataConfig.format.writes(this)
  // effective auth module: the explicit authModuleRef, else the one configured on the referenced MCP
  // virtual server (so the preset can drive both plugins from just a server ref).
  def effectiveAuthModuleRef(using env: Env): Option[String] = authModuleRef.orElse {
    serverRef
      .flatMap(r => env.adminExtensions.extension[AiExtension].flatMap(_.states.mcpVirtualServer(r)))
      .flatMap(_.config.authModuleRef)
  }
}

object McpProtectedResourceMetadataConfig {
  val configFlow: Seq[String] = Seq(
    "server_ref",
    "auth_module_ref",
    "resource",
    "scopes_supported",
    "bearer_methods_supported",
    "resource_documentation",
  )
  val configSchema: Option[JsObject] = Some(Json.obj(
    "server_ref" -> Json.obj(
      "type"  -> "select",
      "label" -> "MCP Virtual Server",
      "props" -> Json.obj(
        "optionsFrom"        -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/mcp-virtual-servers",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id"
        )
      )
    ),
    "auth_module_ref" -> Json.obj(
      "type"  -> "select",
      "label" -> "Auth. module",
      "props" -> Json.obj(
        "optionsFrom"        -> "/bo/api/proxy/apis/security.otoroshi.io/v1/auth-modules",
        "optionsTransformer" -> Json.obj(
          "label" -> "name",
          "value" -> "id"
        )
      )
    ),
    "resource" -> Json.obj(
      "type"  -> "string",
      "label" -> "Resource identifier"
    ),
    "scopes_supported" -> Json.obj(
      "type"  -> "string",
      "array" -> true,
      "label" -> "Scopes supported (override)"
    ),
    "bearer_methods_supported" -> Json.obj(
      "type"  -> "string",
      "array" -> true,
      "label" -> "Bearer methods supported"
    ),
    "resource_documentation" -> Json.obj(
      "type"  -> "string",
      "label" -> "Resource documentation URL"
    ),
  ))
  val default = McpProtectedResourceMetadataConfig()
  val format = new Format[McpProtectedResourceMetadataConfig] {
    override def writes(o: McpProtectedResourceMetadataConfig): JsValue = Json.obj(
      "server_ref" -> o.serverRef.map(_.json).getOrElse(JsNull).asValue,
      "auth_module_ref" -> o.authModuleRef.map(_.json).getOrElse(JsNull).asValue,
      "resource" -> o.resource.map(_.json).getOrElse(JsNull).asValue,
      "scopes_supported" -> o.scopesSupported.map(s => JsArray(s.map(_.json))).getOrElse(JsNull).asValue,
      "bearer_methods_supported" -> o.bearerMethodsSupported,
      "resource_documentation" -> o.resourceDocumentation.map(_.json).getOrElse(JsNull).asValue,
    )
    override def reads(json: JsValue): JsResult[McpProtectedResourceMetadataConfig] = Try {
      McpProtectedResourceMetadataConfig(
        serverRef = json.select("server_ref").asOptString.filter(_.trim.nonEmpty),
        authModuleRef = json.select("auth_module_ref").asOptString,
        resource = json.select("resource").asOptString.filter(_.trim.nonEmpty),
        scopesSupported = json.select("scopes_supported").asOpt[Seq[String]].filter(_.nonEmpty),
        bearerMethodsSupported = json.select("bearer_methods_supported").asOpt[Seq[String]].getOrElse(Seq("header", "query")),
        resourceDocumentation = json.select("resource_documentation").asOptString.filter(_.trim.nonEmpty),
      )
    } match {
      case Failure(exception) => JsError(exception.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

class McpProtectedResourceMetadata extends NgBackendCall {

  override def name: String = "Cloud APIM - MCP Protected Resource Metadata document"
  override def description: Option[String] = "Exposes the OAuth 2.0 Protected Resource Metadata (RFC 9728) document for MCP endpoints".some

  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))
  override def steps: Seq[NgStep] = Seq(NgStep.CallBackend)
  override def useDelegates: Boolean = false
  override def defaultConfigObject: Option[NgPluginConfig] = Some(McpProtectedResourceMetadataConfig.default)

  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = McpProtectedResourceMetadataConfig.configFlow
  override def configSchema: Option[JsObject] = McpProtectedResourceMetadataConfig.configSchema

  override def start(env: Env): Future[Unit] = {
    env.adminExtensions.extension[AiExtension].foreach { ext =>
      ext.logger.info("the 'MCP Protected Resource Metadata' plugin is available !")
    }
    ().vfuture
  }

  override def callBackend(ctx: NgbBackendCallContext, delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val config = ctx.cachedConfig(internalName)(McpProtectedResourceMetadataConfig.format).getOrElse(McpProtectedResourceMetadataConfig.default)
    config.effectiveAuthModuleRef match {
      case None =>
        NgProxyEngineError.NgResultProxyEngineError(
          Results.BadRequest(Json.obj("error" -> "no auth. module configured"))
        ).leftf
      case Some(authModuleId) =>
        env.proxyState.authModule(authModuleId) match {
          case None =>
            NgProxyEngineError.NgResultProxyEngineError(
              Results.BadRequest(Json.obj("error" -> "auth. module not found"))
            ).leftf
          case Some(m) =>
            m match {
              case oidcModule: OAuth2ModuleConfig => {
                val resource = config.resource.map(McpHostTemplate.resolve(_, ctx.rawRequest.theProtocol, ctx.rawRequest.theHost))
                  .getOrElse(s"${ctx.rawRequest.theProtocol}://${ctx.rawRequest.theHost}")
                val authorizationServer = oidcModule
                    .oidConfig
                    .filter(_.trim.nonEmpty)
                    .filter(_.endsWith("/.well-known/openid-configuration"))
                    .map(_.replace("/.well-known/openid-configuration", ""))
                    .getOrElse(Uri(oidcModule.authorizeUrl).copy(path = Uri.Path./).toString())
                val scopes = config.scopesSupported.getOrElse {
                  oidcModule.scope.split("\\s+").filter(_.nonEmpty).toSeq
                }
                val jwksUri = oidcModule.jwtVerifier.flatMap {
                  case jwks: JWKSAlgoSettings => Some(jwks.url)
                  case _ => None
                }
                var prmJson = Json.obj(
                  "resource" -> resource,
                  "bearer_methods_supported" -> config.bearerMethodsSupported,
                )
                prmJson = prmJson ++ Json.obj("authorization_servers" -> Json.arr(authorizationServer))
                if (scopes.nonEmpty) {
                  prmJson = prmJson ++ Json.obj("scopes_supported" -> scopes)
                }
                if (jwksUri.isDefined) {
                  prmJson = prmJson ++ Json.obj("jwks_uri" -> jwksUri.get)
                }
                if (config.resourceDocumentation.isDefined) {
                  prmJson = prmJson ++ Json.obj("resource_documentation" -> config.resourceDocumentation.get)
                }
                BackendCallResponse(
                  NgPluginHttpResponse.fromResult(Results.Ok(prmJson).as("application/json")),
                  None
                ).rightf
              }
              case _ =>
                NgProxyEngineError.NgResultProxyEngineError(
                  Results.BadRequest(Json.obj("error" -> "auth. module is not an OAuth2/OIDC module"))
                ).leftf
            }
        }
    }
  }
}

// Preset that wires a full "protected MCP server over Streamable HTTP" on a single route, driven by one
// MCP virtual server reference:
//  - the MCP Streamable HTTP endpoint (McpRespEndpoint) on a customizable path (default /mcp)
//  - the OAuth Protected Resource Metadata document (RFC 9728) on the standard well-known path
// The virtual server carries the OAuth settings (enforce_oauth, auth module, audience binding, scopes, ...),
// so both child plugins are fully configured from just the server ref.
case class ProtectedMcpStreamableHttpPresetConfig(
  serverRef: Option[String] = None,
  mcpPath: String = "/mcp",
) extends NgPluginConfig {
  def json: JsValue = ProtectedMcpStreamableHttpPresetConfig.format.writes(this)
}

object ProtectedMcpStreamableHttpPresetConfig {
  val default = ProtectedMcpStreamableHttpPresetConfig()
  val configFlow: Seq[String] = Seq("server_ref", "mcp_path", "well_known_path")
  val configSchema: Option[JsObject] = Some(Json.obj(
    "server_ref" -> Json.obj(
      "type"  -> "select",
      "label" -> "MCP Virtual Server",
      "props" -> Json.obj(
        "optionsFrom"        -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/mcp-virtual-servers",
        "optionsTransformer" -> Json.obj("label" -> "name", "value" -> "id")
      )
    ),
    "mcp_path" -> Json.obj("type" -> "string", "label" -> "MCP endpoint path")))
  val format = new Format[ProtectedMcpStreamableHttpPresetConfig] {
    override def writes(o: ProtectedMcpStreamableHttpPresetConfig): JsValue = Json.obj(
      "server_ref" -> o.serverRef.map(_.json).getOrElse(JsNull).asValue,
      "mcp_path" -> o.mcpPath,
    )
    override def reads(json: JsValue): JsResult[ProtectedMcpStreamableHttpPresetConfig] = Try {
      ProtectedMcpStreamableHttpPresetConfig(
        serverRef = json.select("server_ref").asOptString.filter(_.trim.nonEmpty),
        mcpPath = json.select("mcp_path").asOptString.filter(_.trim.nonEmpty).getOrElse("/mcp"),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
  }
}

class ProtectedMcpStreamableHttpPreset extends NgPresetPlugin {

  override def name: String = "Cloud APIM - Protected MCP Streamable HTTP"
  override def description: Option[String] =
    "Preset: exposes an MCP virtual server over Streamable HTTP on a custom path (default /mcp), protected by OAuth, and serves the OAuth Protected Resource Metadata (RFC 9728) document on the well-known path - all driven by a single MCP virtual server reference.".some
  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"), NgPluginCategory.Custom("Presets"))
  override def steps: Seq[NgStep] = Seq(NgStep.ValidateAccess, NgStep.CallBackend)
  override def defaultConfigObject: Option[NgPluginConfig] = Some(ProtectedMcpStreamableHttpPresetConfig.default)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = ProtectedMcpStreamableHttpPresetConfig.configFlow
  override def configSchema: Option[JsObject] = ProtectedMcpStreamableHttpPresetConfig.configSchema

  override def expand(ctx: NgPresetPluginContext): Seq[NgPluginInstance] = {
    val config = ProtectedMcpStreamableHttpPresetConfig.format.reads(ctx.config).getOrElse(ProtectedMcpStreamableHttpPresetConfig.default)
    Seq(
      // 1. MCP Streamable HTTP endpoint on the (customizable) MCP path, configured from the virtual server
      NgPluginInstance(
        plugin = NgPluginHelper.pluginId[McpRespEndpoint],
        include = Seq(config.mcpPath),
        config = NgPluginInstanceConfig(McpProxyEndpointConfig.default.copy(serverRef = config.serverRef).json.asObject)
      ),
      // 2. OAuth Protected Resource Metadata (RFC 9728) on the standard well-known path
      NgPluginInstance(
        plugin = NgPluginHelper.pluginId[McpProtectedResourceMetadata],
        config = NgPluginInstanceConfig(McpProtectedResourceMetadataConfig.default.copy(serverRef = config.serverRef).json.asObject)
      ),
    )
  }
}

// ── MCP Registry (publish-only) ───────────────────────────────────────────────────────────────────────────
// Projects governed MCP virtual servers to the official MCP registry `server.json` format, so registry-aware
// MCP clients can discover the sanctioned servers and connect through the gateway. Publish-only: a virtual
// server is listed iff it is enabled and `registry.published`. The `remotes.url` is taken from the manually-set
// `registry.url` (auto-deriving it by scanning the routes that expose the server is deferred).
object McpRegistry {

  val schemaUrl = "https://static.modelcontextprotocol.io/schemas/2025-12-11/server.schema.json"
  val defaultNamespace = "io.cloud-apim"

  // reverse-DNS-ish name "<namespace>/<slug>": keep [a-z0-9], collapse the rest to '-', trim leading/trailing '-'.
  def slugifyName(name: String): String = {
    val slug = name.trim.toLowerCase.replaceAll("[^a-z0-9]+", "-").replaceAll("(^-+|-+$)", "")
    s"$defaultNamespace/${if (slug.isEmpty) "server" else slug}"
  }

  def registryName(vs: McpVirtualServer): String =
    vs.registry.name.filter(_.trim.nonEmpty).getOrElse(slugifyName(vs.name))

  // Standard server.json document (+ the registry-official `_meta` envelope that carries the status).
  def serverJson(vs: McpVirtualServer): JsObject = {
    val r = vs.registry
    val title: String = r.title.filter(_.trim.nonEmpty).getOrElse(vs.name)
    var js = Json.obj(
      "$schema" -> schemaUrl,
      "name" -> registryName(vs),
      "description" -> vs.description,
      "title" -> title,
      "version" -> r.version,
    )
    r.url.filter(_.trim.nonEmpty).foreach { url =>
      js = js ++ Json.obj("remotes" -> Json.arr(Json.obj("type" -> "streamable-http", "url" -> url)))
    }
    js ++ Json.obj("_meta" -> Json.obj(
      // registry-managed metadata (server.json itself has no status field)
      "io.modelcontextprotocol.registry/official" -> Json.obj(
        "status" -> (if (r.deprecated) "deprecated" else "active"),
        "isLatest" -> true,
      ),
      // our own governance extension (reverse-DNS namespaced, does not break the standard)
      "com.cloud-apim.otoroshi/governance" -> Json.obj(
        "id" -> vs.id,
        "tags" -> JsArray(vs.tags.map(JsString.apply)),
      ),
    ))
  }

  private def published(servers: Seq[McpVirtualServer]): Seq[McpVirtualServer] =
    servers.filter(s => s.enabled && s.registry.published)

  // Applies a registry's server *selection* on top of publication, so different routes can expose different
  // curated subsets (different registries):
  //   "refs"   -> only the listed virtual-server ids
  //   "tags"   -> only servers carrying at least one of the listed tags
  //   "tenant" -> only servers in the route's tenant
  //   anything else ("all", the default) -> every published server
  def select(servers: Seq[McpVirtualServer], mode: String, refs: Seq[String], tags: Seq[String], routeTenant: Option[String]): Seq[McpVirtualServer] = {
    val pub = published(servers)
    mode match {
      case "refs"   => pub.filter(s => refs.contains(s.id))
      case "tags"   => pub.filter(s => s.tags.exists(tags.contains))
      case "tenant" => routeTenant.fold(pub)(t => pub.filter(s => s.location.tenant.value == t))
      case _        => pub
    }
  }

  // generous default so a governed (curated) catalogue fits in one page; `?limit=` can lower it, capped.
  val defaultPageSize = 200
  val maxPageSize = 1000

  // opaque cursor = base64url(offset). Anything unreadable is treated as the first page.
  def encodeCursor(offset: Int): String =
    java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(offset.toString.getBytes(java.nio.charset.StandardCharsets.UTF_8))
  def decodeCursor(cursor: String): Option[Int] =
    Try(new String(java.util.Base64.getUrlDecoder.decode(cursor), java.nio.charset.StandardCharsets.UTF_8).trim.toInt).toOption.filter(_ >= 0)

  // `GET /v0/servers` body: one page of published servers + cursor metadata. `metadata.count` is the size of
  // THIS page; `metadata.next_cursor` is present only when more servers remain (its absence = last page).
  def listing(servers: Seq[McpVirtualServer], cursor: Option[String] = None, limit: Option[Int] = None): JsObject = {
    val pub = published(servers)
    val size = limit.map(l => math.max(1, math.min(l, maxPageSize))).getOrElse(defaultPageSize)
    val offset = cursor.flatMap(decodeCursor).getOrElse(0)
    val page = pub.slice(offset, offset + size)
    val nextOffset = offset + page.size
    val metadata = Json.obj("count" -> page.size) ++ (if (nextOffset < pub.size) Json.obj("next_cursor" -> encodeCursor(nextOffset)) else Json.obj())
    Json.obj("servers" -> JsArray(page.map(serverJson)), "metadata" -> metadata)
  }

  // `GET /v0/servers/{name}` body, by the (possibly namespaced) registry name.
  def findByName(servers: Seq[McpVirtualServer], name: String): Option[JsObject] =
    published(servers).find(s => registryName(s) == name).map(serverJson)
}

case class McpRegistryWellKnownConfig(
  registryUrl: Option[String] = None,
  schemaVersion: String = "2025-12-11",
) extends NgPluginConfig {
  def json: JsValue = McpRegistryWellKnownConfig.format.writes(this)
}

object McpRegistryWellKnownConfig {
  val default = McpRegistryWellKnownConfig()
  val configFlow: Seq[String] = Seq("registry_url", "schema_version")
  val configSchema: Option[JsObject] = Some(Json.obj(
    "registry_url" -> Json.obj("type" -> "string", "label" -> "Registry API base URL (default: this host + /v0)"),
    "schema_version" -> Json.obj("type" -> "string", "label" -> "server.json schema version"),
  ))
  val format = new Format[McpRegistryWellKnownConfig] {
    override def writes(o: McpRegistryWellKnownConfig): JsValue = Json.obj(
      "registry_url" -> o.registryUrl.map(_.json).getOrElse(JsNull).asValue,
      "schema_version" -> o.schemaVersion,
    )
    override def reads(json: JsValue): JsResult[McpRegistryWellKnownConfig] = Try {
      McpRegistryWellKnownConfig(
        registryUrl = json.select("registry_url").asOptString.filter(_.trim.nonEmpty),
        schemaVersion = json.select("schema_version").asOptString.filter(_.trim.nonEmpty).getOrElse("2025-12-11"),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
  }
}

// Discovery pointer: advertises where the registry REST API lives. The exact `.well-known` path/format for an
// MCP *registry* is not strongly standardized yet, so the path is set on the route and the document is kept
// minimal & configurable; we will align it if/when the spec firms up.
class McpRegistryWellKnown extends NgBackendCall {
  override def name: String = "Cloud APIM - MCP Registry discovery (.well-known)"
  override def description: Option[String] = "Advertises the MCP registry REST API endpoint (discovery document).".some
  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))
  override def steps: Seq[NgStep] = Seq(NgStep.CallBackend)
  override def useDelegates: Boolean = false
  override def defaultConfigObject: Option[NgPluginConfig] = Some(McpRegistryWellKnownConfig.default)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = McpRegistryWellKnownConfig.configFlow
  override def configSchema: Option[JsObject] = McpRegistryWellKnownConfig.configSchema

  override def callBackend(ctx: NgbBackendCallContext, delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val config = ctx.cachedConfig(internalName)(McpRegistryWellKnownConfig.format).getOrElse(McpRegistryWellKnownConfig.default)
    val registryUrl = config.registryUrl.filter(_.trim.nonEmpty).getOrElse(s"${ctx.rawRequest.theProtocol}://${ctx.rawRequest.theHost}/v0")
    val doc = Json.obj(
      "registry" -> registryUrl,
      "servers_endpoint" -> s"$registryUrl/servers",
      "schema_version" -> config.schemaVersion,
      "server_json_schema" -> McpRegistry.schemaUrl,
    )
    BackendCallResponse(NgPluginHttpResponse.fromResult(Results.Ok(doc).as("application/json")), None).rightf
  }
}

// `selectorMode` chooses which published servers this registry exposes: "all" (default), "refs" (the listed
// server ids), "tags" (servers with any of the listed tags), or "tenant" (everything published in the route's
// tenant). This lets several routes act as different registries, each exposing a curated subset.
case class McpRegistryApiConfig(
  basePath: String = "/v0",
  selectorMode: String = "all",
  selectorRefs: Seq[String] = Seq.empty,
  selectorTags: Seq[String] = Seq.empty,
) extends NgPluginConfig {
  def json: JsValue = McpRegistryApiConfig.format.writes(this)
}

object McpRegistryApiConfig {
  val default = McpRegistryApiConfig()
  val configFlow: Seq[String] = Seq("base_path", "selector_mode", "selector_refs", "selector_tags")
  val configSchema: Option[JsObject] = Some(Json.obj(
    "base_path" -> Json.obj("type" -> "string", "label" -> "API base path (default /v0)"),
    "selector_mode" -> Json.obj(
      "type" -> "select",
      "label" -> "Expose",
      "props" -> Json.obj("options" -> Json.arr(
        Json.obj("label" -> "All published servers", "value" -> "all"),
        Json.obj("label" -> "Selected servers (by ref)", "value" -> "refs"),
        Json.obj("label" -> "Servers with any of these tags", "value" -> "tags"),
        Json.obj("label" -> "All published in the route's tenant", "value" -> "tenant"),
      ))
    ),
    "selector_refs" -> Json.obj(
      "type" -> "select",
      "array" -> true,
      "label" -> "Servers (Expose = by ref)",
      "props" -> Json.obj(
        "optionsFrom" -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/mcp-virtual-servers",
        "optionsTransformer" -> Json.obj("label" -> "name", "value" -> "id"),
      )
    ),
    "selector_tags" -> Json.obj("type" -> "string", "array" -> true, "label" -> "Tags (Expose = by tag)"),
  ))
  val format = new Format[McpRegistryApiConfig] {
    override def writes(o: McpRegistryApiConfig): JsValue = Json.obj(
      "base_path" -> o.basePath,
      "selector_mode" -> o.selectorMode,
      "selector_refs" -> o.selectorRefs,
      "selector_tags" -> o.selectorTags,
    )
    override def reads(json: JsValue): JsResult[McpRegistryApiConfig] = Try {
      McpRegistryApiConfig(
        basePath = json.select("base_path").asOptString.filter(_.trim.nonEmpty).getOrElse("/v0"),
        selectorMode = json.select("selector_mode").asOptString.filter(_.trim.nonEmpty).getOrElse("all"),
        selectorRefs = json.select("selector_refs").asOpt[Seq[String]].getOrElse(Seq.empty),
        selectorTags = json.select("selector_tags").asOpt[Seq[String]].getOrElse(Seq.empty),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
  }
}

// Standard MCP registry REST API (publish-only): `GET …/servers` (list) and `GET …/servers/{name}` (one),
// projecting the published MCP virtual servers to server.json. The `{name}` segment may be namespaced (it can
// contain a '/'), so everything after the last `/servers/` is taken as the name.
class McpRegistryApi extends NgBackendCall {
  override def name: String = "Cloud APIM - MCP Registry API"
  override def description: Option[String] = "Serves the published MCP virtual servers as a standard MCP registry (server.json) over /v0/servers.".some
  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))
  override def steps: Seq[NgStep] = Seq(NgStep.CallBackend)
  override def useDelegates: Boolean = false
  override def defaultConfigObject: Option[NgPluginConfig] = Some(McpRegistryApiConfig.default)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = McpRegistryApiConfig.configFlow
  override def configSchema: Option[JsObject] = McpRegistryApiConfig.configSchema

  override def callBackend(ctx: NgbBackendCallContext, delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val config = ctx.cachedConfig(internalName)(McpRegistryApiConfig.format).getOrElse(McpRegistryApiConfig.default)
    val allServers = env.adminExtensions.extension[AiExtension].get.states.allMcpVirtualServers()
    // restrict to the subset this registry exposes (all / by ref / by tag / route's tenant)
    val servers = McpRegistry.select(allServers, config.selectorMode, config.selectorRefs, config.selectorTags, Some(ctx.route.location.tenant.value))
    val path = ctx.rawRequest.thePath
    val marker = "/servers"
    val i = path.lastIndexOf(marker)
    val rest = (if (i < 0) "" else path.substring(i + marker.length)).stripSuffix("/")
    val result = rest match {
      case "" =>
        val cursor = ctx.rawRequest.getQueryString("cursor").filter(_.trim.nonEmpty)
        val limit = ctx.rawRequest.getQueryString("limit").flatMap(s => Try(s.trim.toInt).toOption)
        Results.Ok(McpRegistry.listing(servers, cursor, limit)).as("application/json")
      case s  =>
        val nm = java.net.URLDecoder.decode(s.stripPrefix("/"), "UTF-8")
        McpRegistry.findByName(servers, nm) match {
          case Some(js) => Results.Ok(js).as("application/json")
          case None     => Results.NotFound(Json.obj("error" -> s"server '$nm' not found")).as("application/json")
        }
    }
    BackendCallResponse(NgPluginHttpResponse.fromResult(result), None).rightf
  }
}

// Preset that wires the full MCP registry on a single route in one click:
//  - the discovery document (McpRegistryWellKnown) on the .well-known path (default /.well-known/mcp-registry)
//  - the standard registry REST API (McpRegistryApi) on the API base path (default /v0, matching /v0/.*)
// Both serve the published MCP virtual servers as standard server.json.
case class McpRegistryPresetConfig(
  wellKnownPath: String = "/.well-known/mcp-registry",
  apiBasePath: String = "/v0",
  registryUrl: Option[String] = None,
  schemaVersion: String = "2025-12-11",
  selectorMode: String = "all",
  selectorRefs: Seq[String] = Seq.empty,
  selectorTags: Seq[String] = Seq.empty,
) extends NgPluginConfig {
  def json: JsValue = McpRegistryPresetConfig.format.writes(this)
}

object McpRegistryPresetConfig {
  val default = McpRegistryPresetConfig()
  val configFlow: Seq[String] = Seq("well_known_path", "api_base_path", "registry_url", "schema_version", "selector_mode", "selector_refs", "selector_tags")
  val configSchema: Option[JsObject] = Some(Json.obj(
    "well_known_path" -> Json.obj("type" -> "string", "label" -> "Discovery .well-known path"),
    "api_base_path" -> Json.obj("type" -> "string", "label" -> "Registry API base path"),
    "registry_url" -> Json.obj("type" -> "string", "label" -> "Registry API base URL (optional, default: this host + base path)"),
    "schema_version" -> Json.obj("type" -> "string", "label" -> "server.json schema version"),
    "selector_mode" -> Json.obj(
      "type" -> "select",
      "label" -> "Expose",
      "props" -> Json.obj("possibleValues" -> Json.arr(
        Json.obj("label" -> "All published servers", "value" -> "all"),
        Json.obj("label" -> "Selected servers (by ref)", "value" -> "refs"),
        Json.obj("label" -> "Servers with any of these tags", "value" -> "tags"),
        Json.obj("label" -> "All published in the route's tenant", "value" -> "tenant"),
      ))
    ),
    "selector_refs" -> Json.obj(
      "type" -> "select",
      "array" -> true,
      "label" -> "Servers (Expose = by ref)",
      "props" -> Json.obj(
        "optionsFrom" -> "/bo/api/proxy/apis/ai-gateway.extensions.cloud-apim.com/v1/mcp-virtual-servers",
        "optionsTransformer" -> Json.obj("label" -> "name", "value" -> "id"),
      )
    ),
    "selector_tags" -> Json.obj("type" -> "string", "array" -> true, "label" -> "Tags (Expose = by tag)"),
  ))
  val format = new Format[McpRegistryPresetConfig] {
    override def writes(o: McpRegistryPresetConfig): JsValue = Json.obj(
      "well_known_path" -> o.wellKnownPath,
      "api_base_path" -> o.apiBasePath,
      "registry_url" -> o.registryUrl.map(_.json).getOrElse(JsNull).asValue,
      "schema_version" -> o.schemaVersion,
      "selector_mode" -> o.selectorMode,
      "selector_refs" -> o.selectorRefs,
      "selector_tags" -> o.selectorTags,
    )
    override def reads(json: JsValue): JsResult[McpRegistryPresetConfig] = Try {
      McpRegistryPresetConfig(
        wellKnownPath = json.select("well_known_path").asOptString.filter(_.trim.nonEmpty).getOrElse("/.well-known/mcp-registry"),
        apiBasePath = json.select("api_base_path").asOptString.filter(_.trim.nonEmpty).getOrElse("/v0"),
        registryUrl = json.select("registry_url").asOptString.filter(_.trim.nonEmpty),
        schemaVersion = json.select("schema_version").asOptString.filter(_.trim.nonEmpty).getOrElse("2025-12-11"),
        selectorMode = json.select("selector_mode").asOptString.filter(_.trim.nonEmpty).getOrElse("all"),
        selectorRefs = json.select("selector_refs").asOpt[Seq[String]].getOrElse(Seq.empty),
        selectorTags = json.select("selector_tags").asOpt[Seq[String]].getOrElse(Seq.empty),
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
  }
}

class McpRegistryPreset extends NgPresetPlugin {

  override def name: String = "Cloud APIM - MCP Registry"
  override def description: Option[String] =
    "Preset: serves the MCP registry in one click - the discovery .well-known document and the standard /v0/servers API - projecting the published MCP virtual servers to server.json.".some
  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"), NgPluginCategory.Custom("Presets"))
  override def steps: Seq[NgStep] = Seq(NgStep.CallBackend)
  override def defaultConfigObject: Option[NgPluginConfig] = Some(McpRegistryPresetConfig.default)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = McpRegistryPresetConfig.configFlow
  override def configSchema: Option[JsObject] = McpRegistryPresetConfig.configSchema

  override def expand(ctx: NgPresetPluginContext): Seq[NgPluginInstance] = {
    val config = McpRegistryPresetConfig.format.reads(ctx.config).getOrElse(McpRegistryPresetConfig.default)
    Seq(
      // 1. discovery document on the .well-known path
      NgPluginInstance(
        plugin = NgPluginHelper.pluginId[McpRegistryWellKnown],
        include = Seq(config.wellKnownPath),
        config = NgPluginInstanceConfig(McpRegistryWellKnownConfig.default.copy(registryUrl = config.registryUrl, schemaVersion = config.schemaVersion).json.asObject)
      ),
      // 2. standard registry REST API on the base path (matches /<base>/.*)
      NgPluginInstance(
        plugin = NgPluginHelper.pluginId[McpRegistryApi],
        include = Seq(s"${config.apiBasePath}/.*"),
        config = NgPluginInstanceConfig(McpRegistryApiConfig.default.copy(
          basePath = config.apiBasePath,
          selectorMode = config.selectorMode,
          selectorRefs = config.selectorRefs,
          selectorTags = config.selectorTags,
        ).json.asObject)
      ),
    )
  }
}

// Scans the gateway's routes to find where a (published) MCP virtual server is exposed, derives the public
// streamable-http URL and detects the auth — used by the registry UI assistant to fill `registry.url` (which
// stays the source of truth: the projection never scans). Best-effort: the gateway can't reliably know its own
// public URL behind a proxy, so the result is a suggestion the admin confirms.
object McpExpositionScanner {

  private def mcpEndpointIds: Set[String] = Set(
    NgPluginHelper.pluginId[McpRespEndpoint],
    NgPluginHelper.pluginId[McpSseEndpoint],
    NgPluginHelper.pluginId[McpWebsocketEndpoint],
  )
  private def protectedPresetId: String = NgPluginHelper.pluginId[ProtectedMcpStreamableHttpPreset]
  // the unified LLM API serves its virtual server on `/mcp`, under its own config field
  private def unifiedApiId: String = NgPluginHelper.pluginId[OpenAiCompatApi]
  // the consumer preset expands into ApikeyCalls + mandatory tags: a route carrying it wants an apikey
  private val apikeyPluginIds = Set("cp:otoroshi.next.plugins.ApikeyCalls", "cp:otoroshi.next.plugins.MandatoryConsumerPreset")
  private val mtlsPluginId = "cp:otoroshi.next.plugins.NgHasClientCertValidator"
  private val forceHttpsPluginId = "cp:otoroshi.next.plugins.ForceHttpsTraffic"

  // ── pure helpers (unit-tested) ───────────────────────────────────────────────────────────────────────────

  // https://<host[/frontend-path]><exposition-path>, normalizing slashes. Scheme is assumed https (Otoroshi
  // default; it isn't stored on the route — which is exactly why the admin confirms the suggestion).
  def deriveUrl(domainAndPathRaw: String, includePath: Option[String], forceHttps: Boolean)(using env: Env): String = {
    val base = domainAndPathRaw.trim.stripSuffix("/")
    val p = includePath.map(_.trim).filter(_.nonEmpty).map(s => if (s.startsWith("/")) s else "/" + s).getOrElse("")
    val url = if (forceHttps) {
      s"https://$base$p"
    } else {
      s"http://$base$p"
    }
    val uri = Uri(url)
    val port = if (forceHttps) env.exposedHttpsPortInt else env.exposedHttpPortInt
    uri.copy(authority = uri.authority.copy(port = port)).toString()
  }

  def detectAuth(enforceOauth: Boolean, isProtectedPreset: Boolean, hasApikey: Boolean, hasMtls: Boolean): (String, Seq[String]) = {
    if (enforceOauth || isProtectedPreset) ("oauth", Seq.empty)
    else if (hasApikey) ("apikey", Seq("Route is protected by an Otoroshi apikey, not OAuth - standard MCP clients expect OAuth discovery (RFC 9728) and won't send an apikey. Consider exposing it with OAuth."))
    else if (hasMtls) ("mtls", Seq("Route is protected by mTLS - this can't be expressed in server.json; MCP clients must be configured with a client certificate out-of-band."))
    else ("none", Seq("Route has no authentication - the published MCP server would be unauthenticated."))
  }

  def slotReferences(pluginId: String, configRaw: JsObject, vsId: String): Boolean =
    if (pluginId == unifiedApiId) (configRaw \ "mcp_server_ref").asOpt[String].contains(vsId)
    else (mcpEndpointIds.contains(pluginId) || pluginId == protectedPresetId) &&
      (configRaw \ "server_ref").asOpt[String].contains(vsId)

  // exposition path: the preset carries it as `mcp_path` (defaulting to /mcp, like the preset itself); the
  // unified LLM API always serves it on `/mcp`; a raw MCP endpoint carries it as its `include` pattern, and
  // with no pattern it serves the route root (None).
  def slotPath(pluginId: String, configRaw: JsObject, includePaths: Seq[String]): Option[String] =
    if (pluginId == protectedPresetId) (configRaw \ "mcp_path").asOpt[String].filter(_.trim.nonEmpty).orElse("/mcp".some)
    else if (pluginId == unifiedApiId) "/mcp".some
    else includePaths.headOption.filter(_.trim.nonEmpty)

  // ── glue ─────────────────────────────────────────────────────────────────────────────────────────────────

  case class Candidate(routeId: String, routeName: String, url: String, auth: String, warnings: Seq[String]) {
    def json: JsObject = Json.obj(
      "route_id" -> routeId,
      "route_name" -> routeName,
      "url" -> url,
      "auth" -> auth,
      "warnings" -> warnings,
    )
  }

  def scan(vsId: String, visible: NgRoute => Boolean)(using env: Env): Seq[Candidate] = {
    env.proxyState.allRoutes().filter(r => r.enabled && visible(r)).flatMap { route =>
      val slots = route.plugins.slots.filter(_.enabled)
      val mcpSlots = slots.filter(s => slotReferences(s.plugin, s.config.raw, vsId))
      if (mcpSlots.isEmpty) Seq.empty
      else {
        val hasApikey = slots.exists(s => apikeyPluginIds.contains(s.plugin))
        val hasMtls = slots.exists(_.plugin == mtlsPluginId)
        val hasForceHttps = slots.exists(_.plugin == forceHttpsPluginId)
        mcpSlots.flatMap { slot =>
          val isPreset = slot.plugin == protectedPresetId
          val enforceOauth = (slot.config.raw \ "enforce_oauth").asOpt[Boolean].getOrElse(false)
          val (auth, warnings) = detectAuth(enforceOauth, isPreset, hasApikey, hasMtls)
          val path = slotPath(slot.plugin, slot.config.raw, slot.include)
          route.frontend.domains.map { dp =>
            Candidate(route.id, route.name, deriveUrl(dp.raw, path, hasForceHttps), auth, warnings)
          }
        }
      }
    }.distinct
  }
}
