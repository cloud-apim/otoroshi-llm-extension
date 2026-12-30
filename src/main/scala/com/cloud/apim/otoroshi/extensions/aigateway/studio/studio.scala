package com.cloud.apim.otoroshi.extensions.aigateway.studio

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Source, StreamConverters}
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.catalog.{FreeOffers, ModelEndpoints, ModelsMetadata}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, AudioModel, ImageModel}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.SystemOneProviders
import otoroshi.env.Env
import otoroshi.models.{BackOfficeUser, EntityLocation, PrivateAppsUser}
import otoroshi.next.models.{NgRoute, NgTarget}
import otoroshi.next.plugins.api.{NgBackendCall, NgPluginHttpRequest, NgbBackendCallContext}
import otoroshi.next.proxy.NgProxyEngineError
import otoroshi.next.extensions.*
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.http.HttpEntity
import play.api.libs.json.*
import play.api.mvc.{RequestHeader, Result, Results}

import scala.concurrent.duration.DurationInt
import scala.concurrent.{ExecutionContext, Future}

/**
 * Global configuration of AI Studio, edited from the Otoroshi danger zone and stored in
 * `globalConfig.extensions.cloud-apim_extensions_LlmExtension.aistudio`.
 */
case class AiStudioConfig(raw: JsObject) {
  def enabled: Boolean = raw.select("enabled").asOptBoolean.getOrElse(true)
  def domain(env: Env): String = raw.select("domain").asOptString.map(_.trim).filter(_.nonEmpty).getOrElse(env.domain)
  def exposure: String = raw.select("exposure").asOptString.filter(v => v == "subdomain" || v == "path").getOrElse("subdomain")
  def routePath: String = raw.select("route_path").asOptString.map(_.trim).filter(_.startsWith("/")).getOrElse("/v1")
  def publicScheme(env: Env): String = raw.select("public_scheme").asOptString.filter(_.nonEmpty).getOrElse(env.exposedRootScheme)
  def publicPort(env: Env): String = raw.select("public_port").asOpt[JsValue] match {
    case Some(JsNumber(v)) if v.toInt == 80 || v.toInt == 443 => ""
    case Some(JsNumber(v))                                    => s":${v.toInt}"
    case Some(JsString(v)) if v.trim.nonEmpty                 => if (v.trim.startsWith(":")) v.trim else s":${v.trim}"
    case _                                                    => env.bestExposedPort
  }
  def conversationsStore: String = raw.select("conversations_store").asOptString.filter(v => v == "redis" || v == "postgresql").getOrElse("redis")
  def conversationsPgUri: Option[String] = raw.select("conversations_postgresql_uri").asOptString.map(_.trim).filter(_.nonEmpty)
  def conversationsPgSchema: String = raw.select("conversations_postgresql_schema").asOptString.map(_.trim).filter(_.matches("^[a-zA-Z_][a-zA-Z0-9_]{0,62}$")).getOrElse("public")
  def conversationsPgPoolSize: Int = raw.select("conversations_postgresql_pool_size").asOpt[Int].filter(_ > 0).getOrElse(5)
  // whether the studio proposes the free offers of the providers
  def freeOffers: Boolean = raw.select("free_offers").asOptBoolean.getOrElse(true)
  def quota(name: String): Long = raw.select(name).asOpt[Long].getOrElse(10000000L)

  def frontendJson(env: Env): JsObject = Json.obj(
    "enabled" -> enabled,
    "domain" -> domain(env),
    "exposure" -> exposure,
    "route_path" -> routePath,
    "public_scheme" -> publicScheme(env),
    "public_port" -> publicPort(env),
    "default_throttling_quota" -> quota("default_throttling_quota"),
    "default_daily_quota" -> quota("default_daily_quota"),
    "default_monthly_quota" -> quota("default_monthly_quota"),
    "conversations_store" -> conversationsStore,
    "free_offers" -> freeOffers,
  )
}

object AiStudioConfig {
  val configKey: String = AiExtension.id.value.replace(".", "_")
  def current(env: Env): AiStudioConfig = {
    val gc = env.datastores.globalConfigDataStore.latest()(using env.otoroshiExecutionContext, env)
    AiStudioConfig(gc.extensions.get(configKey).flatMap(_.select("aistudio").asOpt[JsObject]).getOrElse(Json.obj()))
  }
}

/**
 * Reads the vite manifest of the studios build (ui/ai-studio): the script of an entry, and its styles.
 */
object StudioManifest {
  // The styles of the chunks the entry imports, then its own: with two entries (AI Studio, MCP Studio), vite puts
  // the styles they share in a chunk of their own, that the entry only imports (see the backend integration guide
  // of vite). A manifest of a single entry gives the styles of the entry, as it always did.
  def entryAssets(manifest: JsValue, name: String, assetsPath: String): (Seq[String], Seq[String]) = {
    val entry = manifest.select(name).asOpt[JsObject].getOrElse(Json.obj())
    val js = entry.select("file").asOptString.toSeq.map(f => s"$assetsPath/$f")
    def stylesOf(key: String, seen: Set[String]): Seq[String] = {
      val chunk = manifest.select(key).asOpt[JsObject].getOrElse(Json.obj())
      val imported = chunk.select("imports").asOpt[Seq[String]].getOrElse(Seq.empty).filterNot(seen.contains)
      imported.flatMap(i => stylesOf(i, seen ++ imported + i)) ++ chunk.select("css").asOpt[Seq[String]].getOrElse(Seq.empty)
    }
    val css = stylesOf(name, Set(name)).distinct.map(f => s"$assetsPath/$f")
    (js, css)
  }
}

class AiStudio(env: Env, ext: AiExtension) {

  private given ec: ExecutionContext = env.otoroshiExecutionContext
  private given mat: Materializer = env.otoroshiMaterializer
  private given ev: Env = env

  val basePath = "/extensions/cloud-apim/ai-studio"
  val assetsPath = "/extensions/assets/cloud-apim/extensions/ai-extension/studio"
  val apiPath = "/extensions/cloud-apim/extensions/ai-extension/studio"
  private val resourcesRoot = "cloudapim/extensions/ai/studio"

  private val assetsCache = new UnboundedTrieMap[String, Option[ByteString]]()

  private lazy val redisConversations: ConversationStore = new RedisConversationStore(env, ext)
  private val pgConversations = new UnboundedTrieMap[String, PostgresConversationStore]()

  // resolved on every call so a change in the danger zone applies right away
  def conversations: Future[ConversationStore] = {
    val config = AiStudioConfig.current(env)
    (config.conversationsStore, config.conversationsPgUri) match {
      case ("postgresql", Some(rawUri)) =>
        env.vaults.fillSecretsAsync("ai-studio-conversations", rawUri).map { uri =>
          val key = s"$uri|${config.conversationsPgSchema}|${config.conversationsPgPoolSize}".sha256
          pgConversations.getOrElseUpdate(key, new PostgresConversationStore(env, uri, config.conversationsPgSchema, config.conversationsPgPoolSize))
        }
      case _ => redisConversations.vfuture
    }
  }

  private def readResource(path: String): Option[ByteString] = {
    def read() = env.environment.resourceAsStream(path).map { stream =>
      StreamConverters.fromInputStream(() => stream).runFold(ByteString.empty)(_ ++ _).awaitf(10.seconds)
    }
    if (env.isDev) read() else assetsCache.getOrElseUpdate(path, read())
  }

  private def unauthorized: Future[Result] = Results.Unauthorized(Json.obj("error" -> "unauthorized", "error_description" -> "you're not logged in")).vfuture

  private def canRead(user: BackOfficeUser, location: EntityLocation): Boolean =
    user.rights.canReadTeams(location.tenant, location.teams)

  private def canWrite(user: BackOfficeUser, location: EntityLocation): Boolean =
    user.rights.canWriteTeams(location.tenant, location.teams)

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // page and assets
  /////////////////////////////////////////////////////////////////////////////////////////////////

  // the scripts and the styles of an entry of the build (`src/main.jsx` for AI Studio, `src/mcp/main.jsx` for
  // MCP Studio, see ui/ai-studio/vite.config.js): both studios are one build, served from the same assets
  def entryAssets(name: String = "src/main.jsx"): (Seq[String], Seq[String]) = {
    readResource(s"$resourcesRoot/manifest.json").map(_.utf8String.parseJson) match {
      case None => (Seq.empty, Seq.empty)
      case Some(manifest) => StudioManifest.entryAssets(manifest, name, assetsPath)
    }
  }

  val themePreference = "ai_studio_theme"

  def themeOf(u: BackOfficeUser): Future[String] =
    env.datastores.adminPreferencesDatastore.getPreference(u.email, themePreference)
      .map(_.flatMap(_.asOpt[String]).filter(t => t == "light" || t == "dark" || t == "system").getOrElse("system"))
      .recover { case _ => "system" }

  private def bootstrapJson(u: BackOfficeUser, config: AiStudioConfig, theme: String): JsObject = Json.obj(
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
      case Some(u) => themeOf(u).map(theme => Results.Ok(bootstrapJson(u, AiStudioConfig.current(env), theme)))
    }
  }

  def handlePage(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    user match {
      case None =>
        Results.Redirect("/bo/dashboard")
          .addingToSession("bo-redirect-after-login" -> s"${env.rootScheme}${req.host}${req.uri}")(using req)
          .vfuture
      case Some(u) =>
        val config = AiStudioConfig.current(env)
        if (!config.enabled) {
          Results.NotFound(Json.obj("error" -> "not_found", "error_description" -> "AI Studio is disabled")).vfuture
        } else themeOf(u).map { theme =>
          val bootstrap = bootstrapJson(u, config, theme).stringify.replace("<", "\\u003c")
          val (scripts, styles) = entryAssets()
          val html =
            s"""<!doctype html>
               |<html lang="en">
               |<head>
               |  <meta charset="utf-8" />
               |  <meta name="viewport" content="width=device-width, initial-scale=1" />
               |  <title>AI Studio - Otoroshi</title>
               |  <link rel="icon" type="image/png" href="/__otoroshi_assets/images/otoroshi-logo-color.png" />
               |  <script>window.__AI_STUDIO__ = $bootstrap;(function(){try{var t=window.__AI_STUDIO__.theme;if(t!=='dark'&&t!=='light'){t=window.matchMedia&&window.matchMedia('(prefers-color-scheme: dark)').matches?'dark':'light'}document.documentElement.setAttribute('data-theme',t)}catch(e){}})();</script>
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

  private def contentTypeOf(path: String): String = path.split("\\.").lastOption.map(_.toLowerCase) match {
    case Some("js")    => "application/javascript"
    case Some("css")   => "text/css"
    case Some("json")  => "application/json"
    case Some("svg")   => "image/svg+xml"
    case Some("png")   => "image/png"
    case Some("woff2") => "font/woff2"
    case Some("woff")  => "font/woff"
    case _             => "application/octet-stream"
  }

  def handleAsset(ctx: AdminExtensionRouterContext[AdminExtensionAssetRoute], req: RequestHeader): Future[Result] = {
    val path = req.path.stripPrefix(assetsPath).stripPrefix("/")
    if (path.isEmpty || path.contains("..") || path == "manifest.json") {
      Results.NotFound("not found").vfuture
    } else {
      readResource(s"$resourcesRoot/$path") match {
        case None => Results.NotFound("not found").vfuture
        case Some(bytes) =>
          val immutable = path.startsWith("assets/")
          Results.Ok(bytes)
            .as(contentTypeOf(path))
            .withHeaders("Cache-Control" -> (if (immutable && !env.isDev) "public, max-age=31536000, immutable" else "no-cache"))
            .vfuture
      }
    }
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // api
  /////////////////////////////////////////////////////////////////////////////////////////////////

  def handleCatalog(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    user match {
      case None => unauthorized
      case Some(_) => AiStudioCatalog.enrichedJson.map(providers => Results.Ok(Json.obj("providers" -> providers)))
    }
  }

  private def withWorkspaceRoute(wsId: String, user: BackOfficeUser, write: Boolean)(f: otoroshi.next.models.NgRoute => Future[Result]): Future[Result] = {
    env.datastores.routeDataStore.findById(s"route_ai_studio_$wsId").flatMap {
      case None => Results.NotFound(Json.obj("error" -> "not_found", "error_description" -> "workspace not found")).vfuture
      case Some(route) if !route.metadata.get("ai_studio_workspace").contains(wsId) =>
        Results.NotFound(Json.obj("error" -> "not_found", "error_description" -> "workspace not found")).vfuture
      case Some(route) if (write && !canWrite(user, route.location)) || !canRead(user, route.location) =>
        Results.Forbidden(Json.obj("error" -> "forbidden", "error_description" -> "you cannot access this workspace")).vfuture
      case Some(route) => f(route)
    }
  }

  // Serves a call of the studio chat for the backoffice user (see callWorkspace)
  def handleWorkspaceCall(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    user match {
      case None => unauthorized
      case Some(u) =>
        val wsId = ctx.named("id").getOrElse("--")
        withWorkspaceRoute(wsId, u, write = false) { route =>
          callWorkspace(route, wsId, req, studioUser(u.email, u.name), body)
        }
    }
  }

  // Serves a call of the studio chat with the OpenAI compatible plugin of the workspace route, invoked
  // in process for a studio user: no api key, no http hop. The engine is bypassed, so only what the
  // plugin and the providers do applies (guardrails, budgets, fallbacks, costs, audit), and the studio
  // user becomes the request user so usage and budgets can be tracked per user. The backoffice route
  // calls it for the backoffice user, the studio admin api on behalf of the user it names.
  def callWorkspace(route: NgRoute, wsId: String, req: RequestHeader, requestUser: PrivateAppsUser, body: Option[Source[ByteString, ?]]): Future[Result] = {
    val slot = route.plugins.slots.find(s => s.plugin == openAiCompatPlugin && s.enabled)
    (slot, env.scriptManager.getAnyScript[NgBackendCall](openAiCompatPlugin)) match {
      case _ if !route.enabled =>
        Results.Forbidden(Json.obj("error" -> "forbidden", "error_description" -> "this workspace is disabled")).vfuture
      case (None, _) =>
        Results.NotFound(Json.obj("error" -> "not_found", "error_description" -> "the workspace route has no enabled OpenAI compatible plugin")).vfuture
      case (_, Left(err)) =>
        Results.InternalServerError(Json.obj("error" -> "internal_error", "error_description" -> s"OpenAI compatible plugin not available: $err")).vfuture
      case (Some(instance), Right(plugin)) =>
        body.map(_.runFold(ByteString.empty)(_ ++ _)).getOrElse(ByteString.empty.vfuture).flatMap { bytes =>
          val domain = route.frontend.domains.head
          val path = req.path.split(s"/workspaces/$wsId/proxy", 2).lastOption.filter(_.nonEmpty).getOrElse("/")
          val query = req.rawQueryString match {
            case "" => ""
            case q  => s"?$q"
          }
          val snowflake = env.snowflakeGenerator.nextIdStr()
          val headers = Map(
            "Host" -> domain.domain,
            "Accept" -> req.headers.get("Accept").getOrElse("application/json"),
          ) ++ req.headers.get("Content-Type").map(ct => "Content-Type" -> ct) ++
            (if (bytes.nonEmpty) Map("Content-Length" -> bytes.size.toString) else Map.empty)
          val request = NgPluginHttpRequest(
            url = s"${AiStudioConfig.current(env).publicScheme(env)}://${domain.domain}${domain.path.stripSuffix("/")}$path$query",
            method = req.method,
            headers = headers,
            cookies = Seq.empty,
            version = req.version,
            clientCertificateChain = () => None,
            body = if (bytes.isEmpty) Source.empty else Source.single(bytes),
            backend = None
          )
          // what the proxy engine puts in the attributes and the plugins of the extension read
          val attrs = otoroshi.utils.TypedMap.empty.put(
            otoroshi.plugins.Keys.RequestKey -> req,
            otoroshi.plugins.Keys.SnowFlakeKey -> snowflake,
            otoroshi.plugins.Keys.RequestTimestampKey -> org.joda.time.DateTime.now(),
            otoroshi.plugins.Keys.RequestStartKey -> System.currentTimeMillis(),
            otoroshi.plugins.Keys.ElCtxKey -> Map("requestId" -> snowflake, "requestSnowflake" -> snowflake),
            otoroshi.plugins.Keys.UserKey -> requestUser,
            otoroshi.next.plugins.Keys.RouteKey -> route,
          )
          val callCtx = NgbBackendCallContext(
            snowflake = snowflake,
            rawRequest = req,
            request = request,
            route = route,
            backend = route.backend.targets.headOption.getOrElse(NgTarget.default),
            user = Some(requestUser),
            apikey = None,
            config = instance.config.raw,
            globalConfig = env.datastores.globalConfigDataStore.latest().plugins.config,
            attrs = attrs,
            idx = route.plugins.slots.indexOf(instance),
          )
          val noDelegates = () => Left(NgProxyEngineError.NgResultProxyEngineError(Results.NotFound(Json.obj("error" -> "not_found")))).vfuture
          plugin.callBackend(callCtx, noDelegates).flatMap {
            case Left(err) => err.asResult()
            case Right(resp) =>
              val r = resp.response
              val skipped = Set("content-type", "content-length", "transfer-encoding")
              Results.Status(r.status)
                .sendEntity(HttpEntity.Streamed(r.body, r.header("Content-Length").flatMap(_.toLongOption), r.header("Content-Type")))
                .withHeaders(r.headers.toSeq.filterNot { case (k, _) => skipped.contains(k.toLowerCase) }*)
                .vfuture
          }.recover { case e: Throwable =>
            Results.InternalServerError(Json.obj("error" -> "internal_error", "error_description" -> e.getMessage))
          }
        }
    }
  }

  // the studio user, as the request user the plugins see (audit events, budgets scoped on users)
  def studioUser(email: String, name: String): PrivateAppsUser = PrivateAppsUser(
    randomId = s"ai-studio-${email.sha256.take(16)}",
    name = name,
    email = email,
    profile = Json.obj("email" -> email, "name" -> name),
    realm = "ai-studio",
    authConfigId = "ai-studio",
    otoroshiData = None,
    tags = Seq("ai-studio"),
    metadata = Map("ai_studio_user" -> "true"),
    location = EntityLocation.default,
  )

  private val openAiCompatPlugin = "cp:otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.OpenAiCompatApi"

  private val modalityEndpoints = Map(
    "image" -> "images_generations",
    "embedding" -> "embeddings",
    "moderation" -> "moderations",
    "ocr" -> "ocr",
    "video" -> "videos",
  )

  /**
   * What an entity of this modality can be called for, whatever model the call names: it serves every model
   * of its kind on its connection, not only the one it carries as a default. An audio entity speaks and
   * transcribes only through the sections that are on, the way its client reads them. An image entity edits,
   * and an audio entity translates, only when its client can: most providers draw, or transcribe, and nothing
   * else, whatever their sections say.
   */
  private def endpointsOf(entity: JsValue, modality: String): Seq[String] = {
    val config = entity.select("config").asOpt[JsValue].getOrElse(Json.obj())
    def on(name: String): Boolean = Seq(config.select(name), config.select("options").select(name))
      .flatMap(_.select("enabled").asOpt[Boolean]).headOption.getOrElse(true)
    modality match {
      case "image" =>
        val client = ImageModel.format.reads(entity).asOpt.flatMap(_.getImageModelClient())
        Seq(
          Option.when(client.map(_.supportsGeneration).getOrElse(on("generation")))("images_generations"),
          Option.when(client.map(_.supportsEdit).getOrElse(on("edition")))("images_edits"),
        ).flatten
      case "audio" =>
        val client = AudioModel.format.reads(entity).asOpt.flatMap(_.getAudioModelClient())
        Seq(
          Option.when(on("tts"))("audio_speech"),
          Option.when(on("stt"))("audio_transcriptions"),
          Option.when(client.map(_.supportsTranslation).getOrElse(on("translate")))("audio_translations"),
        ).flatten
      // both decision apis, the one the provider speaks first
      case "decision" => ModelEndpoints.decisions(entity.select("provider").asOptString.getOrElse(""))
      case other   => modalityEndpoints.get(other).toSeq
    }
  }

  /**
   * The models an entity of this modality serves, each with the endpoint it is called on. An audio model
   * carries two of them: a voice, served on `/audio/speech`, and a transcription model, served on
   * `/audio/transcriptions` — they are two different models and both belong in the listing. The same goes for
   * the model an image entity edits with, when it is not the one it draws with. The model of another entity is
   * served on every endpoint of the entity, `endpoints`.
   */
  private def modelsOf(config: JsValue, modality: String, endpoints: Seq[String]): Seq[(String, String)] = {
    val options = config.select("options")
    def modelIn(values: JsLookupResult*): Option[String] = values
      .filterNot(_.select("enabled").asOpt[Boolean].contains(false))
      .flatMap(v => v.select("model").asOptString.orElse(v.select("model_id").asOptString))
      .map(_.trim).find(_.nonEmpty)
    val endpoint = modalityEndpoints.getOrElse(modality, "")
    modality match {
      case "image" => modelIn(options.select("generation"), options).toSeq.map(m => (m, endpoint)) ++
        modelIn(options.select("edition")).toSeq.map(m => (m, "images_edits"))
      case "audio" => modelIn(config.select("tts"), options.select("tts")).toSeq.map(m => (m, "audio_speech")) ++
        modelIn(config.select("stt"), options.select("stt")).toSeq.map(m => (m, "audio_transcriptions")) ++
        modelIn(config.select("translate"), options.select("translation")).toSeq.map(m => (m, "audio_translations"))
      case _ => modelIn(options).toSeq.flatMap(m => endpoints.map(e => (m, e)))
    }
  }

  def handleWorkspaceModels(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    user match {
      case None => unauthorized
      case Some(u) =>
        val wsId = ctx.named("id").getOrElse("--")
        val force = req.getQueryString("force").contains("true")
        withWorkspaceRoute(wsId, u, write = false) { route =>
          val config = route.plugins.slots.find(_.plugin == openAiCompatPlugin).map(_.config.raw).getOrElse(Json.obj())
          workspaceModels(config, force).map(json => Results.Ok(json))
        }
    }
  }

  // Lists the models reachable through the workspace endpoint, with the same ids as the
  // `/models` endpoint of the OpenAI compatible plugin (`<provider>/<model>` when several providers).
  // `config` is the config of the OpenAI compatible plugin of the workspace route.
  /**
   * Why a provider could not list its models, in words. Providers report it as `bad response code: <status>`,
   * which tells an operator nothing about what to go and fix — and the most common one, by far, is a key that
   * was mistyped or has expired.
   */
  def modelsListingError(err: JsValue): JsObject = {
    val raw = err.select("error").asOpt[String].orElse(err.asOpt[String]).getOrElse(err.stringify)
    val status = "bad response code: (\\d+)".r.findFirstMatchIn(raw).map(_.group(1).toInt)
    val message = status match {
      case Some(401) | Some(403) => "the provider rejected the credentials, check the API key"
      case Some(404)             => "the provider has no models endpoint here, check the base URL"
      case Some(408)             => "the provider did not answer in time"
      case Some(429)             => "the provider is rate limiting the gateway, try again later"
      case Some(s) if s >= 500   => s"the provider is failing (HTTP $s)"
      case Some(s)               => s"the provider refused the request (HTTP $s)"
      case None                  => raw
    }
    Json.obj("error" -> message, "error_details" -> err)
  }

  def workspaceModels(config: JsValue, force: Boolean): Future[JsObject] = {
    ext.modelsCatalog.load().flatMap(_ => listWorkspaceModels(config, force))
  }

  // How a model is shown, as in the `/models` listings of the gateway. Its `id` is what a request names, and it
  // is `<connection>###<model>` when the model has a slash of its own: an id to send, not one to read.
  private def ownedBy(name: String, model: String): JsObject = Json.obj(
    "owned_by" -> name,
    "owned_by_with_model" -> s"${name} / ${model}",
  )

  // a model of the listing with what the gateway knows of it: types, cost, api, capabilities, limits, prices
  private def described(model: JsObject, provider: AiProvider, modality: String, endpoints: Seq[String] = Seq.empty, servable: Seq[String] = Seq.empty): JsObject = {
    val metadata = ModelsMetadata.describe(provider, model.select("model").asString, modality).metadata
    // the entity says which endpoints serve this model, which beats what the catalog guesses from its name. The
    // catalog still knows what else the model does (`gpt-image-1` draws and edits): those of its endpoints the
    // entity can be asked for are added
    val catalog = metadata.select("endpoints").asOpt[Seq[String]].getOrElse(Seq.empty).filter(servable.contains)
    val known = if (endpoints.isEmpty) metadata else metadata ++ Json.obj("endpoints" -> JsArray((endpoints ++ catalog).distinct.map(JsString.apply)))
    // a model of a free offer, or the router over them: the chat reminds what that means for what is written there
    val free = Seq(FreeOffers.offerKey, FreeOffers.routerKey).exists(provider.metadata.contains)
    model ++ Json.obj("metadata" -> known) ++ (if (free) Json.obj("free_offer" -> true) else Json.obj())
  }

  private def listWorkspaceModels(config: JsValue, force: Boolean): Future[JsObject] = {
    def refs(key: String): Seq[String] = config.select(key).asOpt[Seq[String]].getOrElse(Seq.empty)
    val textRefs = refs("language_model_refs")
    val now = System.currentTimeMillis() / 1000
    val fuText: Future[Seq[(JsObject, Seq[JsObject])]] = Future.sequence(textRefs.map { ref =>
      // the datastore rather than the state, so a provider connected a second ago is already listed (the
      // state is only refreshed every `otoroshi.next.state-sync-interval`), and *and fill secrets* because
      // the token is about to be used to call the provider — a raw `${vault://…}` gets a 401
      ext.datastores.providersDatastore.findByIdAndFillSecrets(ref).flatMap {
        case None => (Json.obj("id" -> ref, "error" -> "provider not found"), Seq.empty[JsObject]).vfuture
        case Some(provider) =>
          val info = Json.obj(
            "id" -> provider.id,
            "name" -> provider.name,
            "slug" -> provider.slugName,
            "kind" -> provider.provider,
            "modality" -> "text",
            "default_model" -> provider.options.select("model").asOptString.map(JsString.apply).getOrElse(JsNull).as[JsValue],
            // the workspace endpoint serves both for every text provider, converting the call when it has to
            "endpoints" -> Json.arr("chat_completions", "responses"),
          )
          // a router only lists the routing models that have candidates, and its named endpoints (the router
          // checks their candidates when they are saved)
          def usable(model: String): Boolean = provider.provider != "otoroshi" ||
            provider.options.select("endpoints").asOpt[JsObject].exists(_.keys.contains(model)) ||
            provider.options.select(s"${model.replace("-", "_")}_refs").asOpt[JsArray].exists(_.value.nonEmpty)
          def toModels(models: Seq[String]): Seq[JsObject] = models.filter(usable).map { model =>
            val id = if (textRefs.size == 1) model else if (model.contains("/")) s"${provider.slugName}###$model" else s"${provider.slugName}/$model"
            described(Json.obj("id" -> id, "model" -> model, "provider" -> provider.slugName, "provider_id" -> provider.id, "provider_kind" -> provider.provider, "modality" -> "text", "created" -> now) ++ ownedBy(provider.name, model), provider, "text")
          }
          val token = provider.connection.select("token").asOptString.getOrElse("--")
          // the listing is filtered by the model settings of the provider (access, known costs)
          val key = s"${provider.id}-$token-${provider.models.json.stringify}".sha256
          ext.modelsCache.getIfPresent(key).filterNot(_ => force) match {
            case Some(models) => (info, toModels(models)).vfuture
            case None =>
              provider.getChatClient() match {
                case None => (info ++ Json.obj("error" -> "no client"), Seq.empty[JsObject]).vfuture
                case Some(client) =>
                  client.listModels(false, otoroshi.utils.TypedMap.empty).map {
                    case Left(err) =>
                      val fallback = provider.options.select("model").asOptString.toSeq
                      (info ++ modelsListingError(err), toModels(fallback))
                    case Right(models) =>
                      ext.modelsCache.put(key, models)
                      (info, toModels(models))
                  }.recover { case e: Throwable =>
                    (info ++ modelsListingError(JsString(e.getMessage)), toModels(provider.options.select("model").asOptString.toSeq))
                  }
              }
          }
      }
    })
    val others: Seq[(String, String, String => Future[Option[JsValue]])] = Seq(
      ("embedding", "embedding_model_refs", id => ext.datastores.embeddingModelsDataStore.findById(id).map(_.map(_.json))),
      ("image", "image_model_refs", id => ext.datastores.imageModelsDataStore.findById(id).map(_.map(_.json))),
      ("audio", "audio_model_refs", id => ext.datastores.AudioModelsDataStore.findById(id).map(_.map(_.json))),
      ("moderation", "moderation_model_refs", id => ext.datastores.moderationModelsDataStore.findById(id).map(_.map(_.json))),
      ("ocr", "ocr_model_refs", id => ext.datastores.ocrModelsDataStore.findById(id).map(_.map(_.json))),
      ("decision", "decision_model_refs", id => ext.datastores.decisionModelsDataStore.findById(id).map(_.map(_.json))),
    )
    val fuOthers: Future[Seq[(JsObject, Seq[JsObject])]] = Future.sequence(others.flatMap { case (modality, key, find) =>
      val all = refs(key)
      all.map { ref =>
        find(ref).map {
          case None => (Json.obj("id" -> ref, "modality" -> modality, "error" -> "entity not found"), Seq.empty[JsObject])
          case Some(entity) =>
            val name = entity.select("name").asOptString.getOrElse(ref)
            val slug = entity.select("metadata").select("endpoint_name").asOptString
              .orElse(entity.select("metadata").select("provider_name").asOptString)
              .getOrElse(name).slugifyWithSlash.replaceAll("-+", "_")
            val endpoints = endpointsOf(entity, modality)
            val served = modelsOf(entity.select("config").asOpt[JsValue].getOrElse(Json.obj()), modality, endpoints)
            val config = entity.select("config").asOpt[JsValue].getOrElse(Json.obj())
            val info = Json.obj(
              "id" -> ref, "name" -> name, "slug" -> slug, "kind" -> entity.select("provider").asOptString.getOrElse("--").json,
              "modality" -> modality,
              "default_model" -> served.headOption.map(m => JsString(m._1)).getOrElse(JsNull).as[JsValue],
              // what this connection can be asked for, whichever model of its kind the call names
              "endpoints" -> JsArray(endpoints.map(JsString.apply)),
            )
            val kind = entity.select("provider").asOptString.getOrElse("--")
            // a decision made by a text provider is billed as the chat call it is: the model is described, and
            // priced, the way that provider serves it
            val billedKind = Option.when(kind == SystemOneProviders.LlmEmulation)(config.at("connection.provider").asOptString).flatten
              .flatMap(textRef => ext.states.provider(textRef)).map(_.provider).getOrElse(kind)
            // enough of a provider to describe the model: its kind and the metadata costs tracking reads
            val provider = AiProvider(id = ref, name = name, provider = billedKind, metadata = entity.select("metadata").asOpt[Map[String, String]].getOrElse(Map.empty), connection = Json.obj(), options = Json.obj())
            // one entry per model, with every endpoint it is served on (the same model can do both ways of audio)
            val models = served.map(_._1).distinct.map { m =>
              val endpointsOfModel = served.collect { case (model, endpoint) if model == m && endpoint.nonEmpty => endpoint }.distinct
              val id = if (all.size == 1) m else if (m.contains("/")) s"$slug###$m" else s"$slug/$m"
              described(Json.obj("id" -> id, "model" -> m, "provider" -> slug, "provider_id" -> ref, "provider_kind" -> kind, "modality" -> modality, "created" -> now) ++ ownedBy(name, m), provider, modality, endpointsOfModel, endpoints)
            }
            (info, models)
        }
      }
    })
    for {
      text <- fuText
      other <- fuOthers
    } yield {
      val all = text ++ other
      Json.obj(
        "providers" -> JsArray(all.map(_._1)),
        "models" -> JsArray(all.flatMap(_._2)),
      )
    }
  }

  private def bodyJson(body: Option[Source[ByteString, ?]]): Future[JsValue] = body match {
    case None => JsNull.vfuture
    case Some(src) => src.runFold(ByteString.empty)(_ ++ _).map(b => if (b.isEmpty) JsNull else b.utf8String.parseJson)
  }

  private def userKey(user: BackOfficeUser): String = user.email.sha256.take(24)

  def handleConversations(ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], req: RequestHeader, user: Option[BackOfficeUser], body: Option[Source[ByteString, ?]]): Future[Result] = {
    user match {
      case None => unauthorized
      case Some(u) =>
        val wsId = ctx.named("id").getOrElse("--")
        val convId = ctx.named("cid")
        withWorkspaceRoute(wsId, u, write = false) { _ =>
          conversations.flatMap { store =>
            (req.method, convId) match {
              case ("GET", None) =>
                store.list(wsId, userKey(u)).map(list => Results.Ok(JsArray(list)))
              case ("GET", Some(cid)) =>
                store.get(wsId, userKey(u), cid).map {
                  case None => Results.NotFound(Json.obj("error" -> "not_found"))
                  case Some(c) => Results.Ok(c)
                }
              case (method, Some(cid)) if method == "PUT" || method == "POST" =>
                bodyJson(body).flatMap {
                  case obj: JsObject =>
                    val conv = obj ++ Json.obj("id" -> cid, "updated_at" -> System.currentTimeMillis())
                    store.save(wsId, userKey(u), cid, conv).map(_ => Results.Ok(conv))
                  case _ => Results.BadRequest(Json.obj("error" -> "bad_request", "error_description" -> "conversation must be a json object")).vfuture
                }
              case ("DELETE", Some(cid)) =>
                store.delete(wsId, userKey(u), cid).map(_ => Results.NoContent)
              case _ => Results.MethodNotAllowed(Json.obj("error" -> "method_not_allowed")).vfuture
            }
          }.recover { case e: Throwable =>
            Results.InternalServerError(Json.obj("error" -> "conversations_store_error", "error_description" -> e.getMessage))
          }
        }
    }
  }

  def backofficeRoutes: Seq[AdminExtensionBackofficeAuthRoute] = Seq(
    AdminExtensionBackofficeAuthRoute("GET", basePath, wantsBody = false, handle = handlePage),
    AdminExtensionBackofficeAuthRoute("GET", s"$basePath/*", wantsBody = false, handle = handlePage),
    AdminExtensionBackofficeAuthRoute("GET", s"$apiPath/bootstrap", wantsBody = false, handle = handleBootstrap),
    AdminExtensionBackofficeAuthRoute("GET", s"$apiPath/catalog", wantsBody = false, handle = handleCatalog),
    AdminExtensionBackofficeAuthRoute("GET", s"$apiPath/workspaces/:id/models", wantsBody = false, handle = handleWorkspaceModels),
    AdminExtensionBackofficeAuthRoute("GET", s"$apiPath/workspaces/:id/proxy/*", wantsBody = false, handle = handleWorkspaceCall),
    AdminExtensionBackofficeAuthRoute("POST", s"$apiPath/workspaces/:id/proxy/*", wantsBody = true, handle = handleWorkspaceCall),
    AdminExtensionBackofficeAuthRoute("GET", s"$apiPath/workspaces/:id/conversations", wantsBody = false, handle = handleConversations),
    AdminExtensionBackofficeAuthRoute("GET", s"$apiPath/workspaces/:id/conversations/:cid", wantsBody = false, handle = handleConversations),
    AdminExtensionBackofficeAuthRoute("PUT", s"$apiPath/workspaces/:id/conversations/:cid", wantsBody = true, handle = handleConversations),
    AdminExtensionBackofficeAuthRoute("DELETE", s"$apiPath/workspaces/:id/conversations/:cid", wantsBody = false, handle = handleConversations),
  )

  def assetRoutes: Seq[AdminExtensionAssetRoute] = Seq(
    AdminExtensionAssetRoute(s"$assetsPath/*", handle = handleAsset)
  )
}

/**
 * Chat conversations of the AI Studio playground, scoped by workspace and by backoffice user.
 */
trait ConversationStore {
  def list(workspace: String, user: String): Future[Seq[JsObject]]
  def get(workspace: String, user: String, id: String): Future[Option[JsObject]]
  def save(workspace: String, user: String, id: String, conversation: JsObject): Future[Unit]
  def delete(workspace: String, user: String, id: String): Future[Unit]
}

class RedisConversationStore(env: Env, ext: AiExtension) extends ConversationStore {

  private given ec: ExecutionContext = env.otoroshiExecutionContext
  private given ev: Env = env

  private def prefix(workspace: String, user: String) =
    s"${env.storageRoot}:extensions:${ext.id.cleanup}:ai-studio:conversations:$workspace:$user"

  override def list(workspace: String, user: String): Future[Seq[JsObject]] = {
    env.datastores.rawDataStore.keys(s"${prefix(workspace, user)}:*").flatMap { keys =>
      if (keys.isEmpty) Seq.empty[JsObject].vfuture
      else env.datastores.rawDataStore.mget(keys).map { values =>
        values.flatten
          .flatMap(v => scala.util.Try(v.utf8String.parseJson.asObject).toOption)
          .map(c => Json.obj(
            "id" -> c.select("id").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
            "title" -> c.select("title").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
            "model" -> c.select("model").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
            "updated_at" -> c.select("updated_at").asOpt[JsValue].getOrElse(JsNull).as[JsValue],
          ))
          .sortBy(c => -c.select("updated_at").asOpt[Long].getOrElse(0L))
      }
    }
  }

  override def get(workspace: String, user: String, id: String): Future[Option[JsObject]] =
    env.datastores.rawDataStore.get(s"${prefix(workspace, user)}:$id").map(_.flatMap(v => scala.util.Try(v.utf8String.parseJson.asObject).toOption))

  override def save(workspace: String, user: String, id: String, conversation: JsObject): Future[Unit] =
    env.datastores.rawDataStore.set(s"${prefix(workspace, user)}:$id", conversation.stringify.byteString, None).map(_ => ())

  override def delete(workspace: String, user: String, id: String): Future[Unit] =
    env.datastores.rawDataStore.del(Seq(s"${prefix(workspace, user)}:$id")).map(_ => ())
}

/**
 * Conversations stored in PostgreSQL, through an otoroshi stateful client (one pool per database uri).
 */
class PostgresConversationStore(env: Env, uri: String, schema: String, poolSize: Int) extends ConversationStore {

  import otoroshi.storage.drivers.reactivepg.pgimplicits.*
  import io.vertx.sqlclient.{Pool, Row, Tuple => VertxTuple}
  import scala.jdk.CollectionConverters.*

  private given ec: ExecutionContext = env.otoroshiExecutionContext

  private val table = s"$schema.ai_studio_conversations"

  private def pool: Pool = env.statefulClientsManager.client(s"ai-studio-conversations-${uri.sha256.take(12)}", otoroshi.statefulclients.PgStatefulClientConfig(uri, poolSize))

  private lazy val ready: Future[Unit] = {
    val ddl = Seq(
      s"CREATE SCHEMA IF NOT EXISTS $schema",
      s"""CREATE TABLE IF NOT EXISTS $table (
         |  workspace  TEXT        NOT NULL,
         |  user_key   TEXT        NOT NULL,
         |  id         TEXT        NOT NULL,
         |  title      TEXT,
         |  model      TEXT,
         |  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
         |  updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
         |  data       JSONB       NOT NULL,
         |  PRIMARY KEY (workspace, user_key, id)
         |)""".stripMargin,
      s"CREATE INDEX IF NOT EXISTS idx_ai_studio_conversations_updated ON $table (workspace, user_key, updated_at DESC)",
    )
    ddl.foldLeft(Future.successful(())) { (acc, sql) => acc.flatMap(_ => pool.query(sql).executeAsync().map(_ => ())) }
  }

  private def run(sql: String, values: AnyRef*): Future[Seq[Row]] = ready.flatMap { _ =>
    pool.preparedQuery(sql).execute(VertxTuple.from(values.toArray)).scala.map(_.iterator().asScala.toList)
  }

  override def list(workspace: String, user: String): Future[Seq[JsObject]] =
    run(s"SELECT id, title, model, (extract(epoch from updated_at) * 1000)::bigint FROM $table WHERE workspace = $$1 AND user_key = $$2 ORDER BY updated_at DESC LIMIT 500", workspace, user).map { rows =>
      rows.map { r =>
        Json.obj(
          "id" -> r.getString(0),
          "title" -> Option(r.getString(1)).map(JsString.apply).getOrElse(JsNull).as[JsValue],
          "model" -> Option(r.getString(2)).map(JsString.apply).getOrElse(JsNull).as[JsValue],
          "updated_at" -> r.getLong(3).longValue(),
        )
      }
    }

  override def get(workspace: String, user: String, id: String): Future[Option[JsObject]] =
    run(s"SELECT data::text FROM $table WHERE workspace = $$1 AND user_key = $$2 AND id = $$3", workspace, user, id).map { rows =>
      rows.headOption.flatMap(r => scala.util.Try(Json.parse(r.getString(0)).asObject).toOption)
    }

  override def save(workspace: String, user: String, id: String, conversation: JsObject): Future[Unit] =
    run(
      s"""INSERT INTO $table (workspace, user_key, id, title, model, data, updated_at) VALUES ($$1, $$2, $$3, $$4, $$5, $$6::jsonb, now())
         |ON CONFLICT (workspace, user_key, id) DO UPDATE SET title = EXCLUDED.title, model = EXCLUDED.model, data = EXCLUDED.data, updated_at = now()""".stripMargin,
      workspace, user, id, conversation.select("title").asOptString.orNull, conversation.select("model").asOptString.orNull, conversation.stringify
    ).map(_ => ())

  override def delete(workspace: String, user: String, id: String): Future[Unit] =
    run(s"DELETE FROM $table WHERE workspace = $$1 AND user_key = $$2 AND id = $$3", workspace, user, id).map(_ => ())
}
