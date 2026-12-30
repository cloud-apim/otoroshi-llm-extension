package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.ChatClient
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.ModelCall
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvidersCatalog
import otoroshi.el.GlobalExpressionLanguage
import otoroshi.env.Env
import otoroshi.gateway.Errors
import otoroshi.next.plugins.NgCustomThrottling
import otoroshi.next.plugins.api.*
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import play.api.mvc.{Result, Results}

import scala.concurrent.{ExecutionContext, Future}
import scala.util.*

case class LlmTokensRateLimitingValidatorConfig(
  windowMillis: String,
  groupExpr: String,
  _throttlingQuota: String,
  // the types of model the limit is for, the text ones when there is none
  modelTypes: Seq[String] = Seq.empty,
  // whether a call of these types is refused when nothing will tell what it consumed
  rejectUncountable: Boolean = false,
) extends NgPluginConfig {
  def json: JsValue = LlmTokensRateLimitingValidatorConfig.format.writes(this)

  // Whether the limit is on the calls to models rather than on the requests of the route: it names types of model,
  // or one of its expressions reads the provider or the model, which nobody knows before the call is made
  def onModelCalls: Boolean = modelTypes.nonEmpty || Seq(windowMillis, groupExpr, _throttlingQuota).exists(_.contains("ctx.ai."))

  def limitedTypes: Seq[String] = if (modelTypes.isEmpty) Seq(AiProvidersCatalog.Text) else modelTypes

  def throttlingQuota(ctx: NgAccessContext, env: Env): Long = {
    _throttlingQuota.trim match {
      case expr if expr.contains("${") && expr.contains("}") => {
        GlobalExpressionLanguage.apply(
          value = expr,
          req = ctx.request.some,
          service = ctx.route.legacy.some,
          route = ctx.route.some,
          apiKey = ctx.apikey,
          user = ctx.user,
          context = Map.empty,
          attrs = ctx.attrs,
          env = env
        ).toLong
      }
      case value => value.trim.toLong
    }
  }
}

object LlmTokensRateLimitingValidatorConfig {
  val LlmTokensRateLimitingValidatorKey = play.api.libs.typedmap.TypedKey[Map[String, String]]("LlmTokensRateLimitingValidatorKey")
  val format = new Format[LlmTokensRateLimitingValidatorConfig] {
    override def reads(json: JsValue): JsResult[LlmTokensRateLimitingValidatorConfig] = Try {
      LlmTokensRateLimitingValidatorConfig(
        windowMillis = json.select("window_millis").asOpt[String].filterNot(_.isBlank).getOrElse(LlmTokensRateLimitingValidatorConfig.default.windowMillis),
        _throttlingQuota = json.select("throttling_quota").asOpt[String].filterNot(_.isBlank).getOrElse(LlmTokensRateLimitingValidatorConfig.default._throttlingQuota),
        groupExpr = json.select("group_expr").asOpt[String].filterNot(_.isBlank).getOrElse(LlmTokensRateLimitingValidatorConfig.default.groupExpr),
        modelTypes = json.select("model_types").asOpt[Seq[String]].getOrElse(Seq.empty).map(_.trim.toLowerCase).filter(_.nonEmpty).distinct,
        rejectUncountable = json.select("reject_uncountable").asOpt[Boolean].getOrElse(false),
      )
    } match {
      case Failure(exception) => JsError(exception.getMessage)
      case Success(value) => JsSuccess(value)
    }
    override def writes(o: LlmTokensRateLimitingValidatorConfig): JsValue = Json.obj(
      "window_millis" -> o.windowMillis,
      "throttling_quota" -> o._throttlingQuota,
      "group_expr" -> o.groupExpr,
    ) ++ (if (o.modelTypes.isEmpty) Json.obj() else Json.obj("model_types" -> o.modelTypes)) ++
      (if (o.rejectUncountable) Json.obj("reject_uncountable" -> true) else Json.obj())
  }
  val default = LlmTokensRateLimitingValidatorConfig("10000", "${route.id}", "1000")
  val configFlow = Seq(
    "window_millis",
    "throttling_quota",
    "group_expr",
    "model_types",
    "reject_uncountable",
  )
  val configSchema = Some(Json.obj(
    "window_millis" -> Json.obj(
      "type" -> "string",
      "suffix" -> "millis.",
      "label" -> "Time window"
    ),
    "throttling_quota" -> Json.obj(
      "type" -> "string",
      "suffix" -> "tokens",
      "label" -> "Max consumption",
      "help" -> "a number, or an expression that can hold another one, with a value after a colon when it finds nothing: ${apikey.metadata.${ctx.ai.provider.kind}.max:10000}"
    ),
    "group_expr" -> Json.obj(
      "type" -> "string",
      "label" -> "Group by",
      "help" -> "what is counted apart, as an expression: ${apikey.id}, ${route.id}... and the model called: ${ctx.ai.provider.id}, ${ctx.ai.provider.name}, ${ctx.ai.provider.kind}, ${ctx.ai.model}, ${ctx.ai.model.type}"
    ),
    "model_types" -> Json.obj(
      "type" -> "select",
      "array" -> true,
      "label" -> "Types of model",
      "help" -> "the calls the limit is for, among text, embedding, moderation, image, audio, video, ocr and decision models. The text ones when nothing is selected. OCR models count pages, on a counter of their own",
      "props" -> Json.obj(
        "options" -> JsArray(LlmTokensRateLimits.countedTypes.map { case (label, value) => Json.obj("label" -> label, "value" -> value) })
      )
    ),
    "reject_uncountable" -> Json.obj(
      "type" -> "bool",
      "label" -> "Refuse what can not be counted",
      "help" -> "refuse the calls of the selected types that never tell what they consume, like text to speech, instead of letting them through uncounted"
    ),
  ))
}

/**
 * The limits of a route on the calls to models themselves. The plugin runs before the body of the request is read:
 * the provider and the model a call ends up on, after a router, a load balancer or a fallback, are only known when
 * the call is made. The plugin leaves its limits in the attributes of the request, every type of model checks them
 * before it calls its model (`ModelCallAdmission`) and counts what the call consumed once it knows it, at the end of
 * the stream for a streamed one. The calls the gateway makes on its own (guardrails, routers, semantic cache...) have
 * attributes of their own, and are not counted.
 */
object LlmTokensRateLimits {

  import StringImpls.*

  val countedTypes: Seq[(String, String)] = Seq(
    "Text" -> AiProvidersCatalog.Text,
    "Embedding" -> AiProvidersCatalog.Embedding,
    "Moderation" -> AiProvidersCatalog.Moderation,
    "Image" -> AiProvidersCatalog.Image,
    "Audio" -> AiProvidersCatalog.Audio,
    "Video" -> AiProvidersCatalog.Video,
    "OCR (pages)" -> AiProvidersCatalog.Ocr,
    "Decision" -> AiProvidersCatalog.Decision,
  )

  private val ConfigsKey = play.api.libs.typedmap.TypedKey[Seq[LlmTokensRateLimitingValidatorConfig]]("cloud-apim.ai-gateway.LlmTokensRateLimits")
  private val StateKey = play.api.libs.typedmap.TypedKey[Map[String, String]]("cloud-apim.ai-gateway.LlmTokensRateLimitsState")
  private val CountedKey = play.api.libs.typedmap.TypedKey[Long]("cloud-apim.ai-gateway.LlmTokensRateLimitsCounted")

  // `unit` is what the limit counts: pages and tokens never add up
  private case class Limit(unit: String, name: String, group: String, windowMillis: Long, max: Long) {
    def key(using env: Env): String = NgCustomThrottling.throttlingKey(name, group)
  }

  def add(attrs: TypedMap, config: LlmTokensRateLimitingValidatorConfig): Unit =
    attrs.update(ConfigsKey)(current => current.getOrElse(Seq.empty) :+ config)

  // the calls of an agent started by another one are limited like the ones of the agent that starts it
  def inherit(outer: TypedMap, child: TypedMap): Unit = {
    outer.get(ConfigsKey).foreach(v => child.put(ConfigsKey -> v))
    outer.get(StateKey).foreach(v => child.put(StateKey -> v))
  }

  private def configsOf(attrs: TypedMap, call: ModelCall): Seq[LlmTokensRateLimitingValidatorConfig] =
    attrs.get(ConfigsKey).getOrElse(Seq.empty).filter(_.limitedTypes.contains(call.modelType))

  def concern(attrs: TypedMap, call: ModelCall): Boolean = configsOf(attrs, call).nonEmpty

  private val innermost = "\\$\\{([^{}]*)\\}".r

  // An expression can hold others, `${apikey.metadata.${ctx.ai.provider.kind}.max}`, which the expression language does
  // not read: the inner ones are evaluated first. Their values can come from the caller, like the model it asks for:
  // what has a meaning in an expression (`:` gives a default value) is replaced, they can only be a part of a name
  @annotation.tailrec
  def flatten(expr: String)(eval: String => String): String = {
    def held(start: Int): Boolean = expr.lastIndexOf("${", start - 1) > expr.lastIndexOf("}", start - 1)
    innermost.findAllMatchIn(expr).find(m => m.start > 0 && held(m.start)) match {
      case None    => expr
      case Some(m) => flatten(expr.substring(0, m.start) + eval(m.matched).replaceAll("[^A-Za-z0-9_./@-]", "_") + expr.substring(m.end))(eval)
    }
  }

  private def limitsOf(attrs: TypedMap, call: ModelCall)(using env: Env): Seq[Limit] = {
    val context = attrs.get(otoroshi.plugins.Keys.ElCtxKey).getOrElse(Map.empty[String, String]) ++ call.context
    def eval(expr: String): String = evalFlat(flatten(expr)(evalFlat))
    def evalFlat(expr: String): String = GlobalExpressionLanguage.apply(
      value = expr,
      req = attrs.get(otoroshi.plugins.Keys.RequestKey),
      service = attrs.get(otoroshi.next.plugins.Keys.RouteKey).map(_.legacy),
      route = attrs.get(otoroshi.next.plugins.Keys.RouteKey),
      apiKey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey),
      user = attrs.get(otoroshi.plugins.Keys.UserKey),
      context = context,
      attrs = attrs,
      env = env
    ).trim
    val default = LlmTokensRateLimitingValidatorConfig.default
    val unit = if (call.modelType == AiProvidersCatalog.Ocr) "pages" else "tokens"
    configsOf(attrs, call).map { config =>
      val window = eval(config.windowMillis).toLongOrElse(default.windowMillis.toLong)
      Limit(
        unit = unit,
        // limits on other types, or on another window, have counters of their own: a route can have several of them
        name = s"LlmTokensRateLimitingValidator-usage-${config.limitedTypes.sorted.mkString("+")}-$window-$unit",
        group = eval(config.groupExpr),
        windowMillis = window,
        max = eval(config._throttlingQuota).toLongOrElse(default._throttlingQuota.toLong),
      )
    }.distinct
  }

  private def refusal(status: Int, message: String, flag: String): JsObject = Json.obj("error" -> message, flag -> true, "status" -> status)

  def isRefusal(err: JsValue): Boolean =
    err.select("rate_limit_exceeded").asOpt[Boolean].contains(true) || err.select("usage_not_countable").asOpt[Boolean].contains(true)

  /** Why the call is refused, if it is */
  def refusalOf(attrs: TypedMap, call: ModelCall, countable: Boolean)(using ec: ExecutionContext, env: Env): Future[Option[JsObject]] = {
    if (!countable) {
      if (configsOf(attrs, call).exists(_.rejectUncountable)) refusal(403, "the usage of this call can not be counted", "usage_not_countable").some.vfuture
      else None.vfuture
    } else {
      Future.sequence(limitsOf(attrs, call).map { limit =>
        env.datastores.rawDataStore.get(limit.key).map(value => (limit, value.map(_.utf8String.toLongOrElse(0L)).getOrElse(0L)))
      }).flatMap { states =>
        // the headers of the answer are the ones of the limit the call is the closest to
        states.sortBy { case (limit, current) => limit.max - current }.headOption.foreach { case (limit, current) => keepState(attrs, limit, current) }
        states.find { case (limit, current) => current > limit.max } match {
          case None => None.vfuture
          case Some((limit, _)) => env.datastores.rawDataStore.pttl(limit.key).map { ttl =>
            val error = refusal(429, s"too many ${limit.unit} used", "rate_limit_exceeded")
            (if (ttl > 0L) error ++ Json.obj("retry_after" -> ((ttl + 999L) / 1000L).toString) else error).some
          }
        }
      }
    }
  }

  /** Counts what a call consumed, when it tells it */
  def count(attrs: TypedMap, call: ModelCall, consumed: Option[Long])(using ec: ExecutionContext, env: Env): Unit = {
    consumed.filter(_ > 0L).filter(_ => concern(attrs, call)).foreach { increment =>
      attrs.put(CountedKey -> increment)
      limitsOf(attrs, call).foreach { limit =>
        env.clusterAgent.incrementCustomThrottling(limit.name, limit.group, increment, limit.windowMillis)
        NgCustomThrottling.updateQuotas(limit.name, limit.group, increment, limit.max, limit.windowMillis)
      }
    }
  }

  private def headerOf(name: String, unit: String): String = s"X-Llm-Ratelimit-$name-${unit.capitalize}"

  // Where the limit stands before the call. The audit event of the call reads it as the state of the rate limit of the
  // route, unless the route has a limit on its requests as well, and adds what the call consumed by itself
  private def keepState(attrs: TypedMap, limit: Limit, current: Long): Unit = {
    val state = Map(
      "X-Llm-Ratelimit-Window-Millis" -> limit.windowMillis.toString,
      headerOf("Max", limit.unit) -> limit.max.toString,
      headerOf("Remaining", limit.unit) -> Math.max(limit.max - current, 0L).toString,
      headerOf("Consumed", limit.unit) -> current.toString,
    )
    val audited = LlmTokensRateLimitingValidatorConfig.LlmTokensRateLimitingValidatorKey
    if (attrs.get(audited).forall(s => attrs.get(StateKey).contains(s))) attrs.put(audited -> state)
    attrs.put(StateKey -> state)
  }

  /** Where the call stands, itself included unless it is still streaming its answer */
  def headersOf(attrs: TypedMap): Map[String, String] = {
    val state = attrs.get(StateKey).getOrElse(Map.empty[String, String])
    Seq("tokens", "pages").find(unit => state.contains(headerOf("Max", unit))) match {
      case None => Map.empty
      case Some(unit) =>
        val max = state(headerOf("Max", unit)).toLongOrElse(0L)
        val consumed = state(headerOf("Consumed", unit)).toLongOrElse(0L) + attrs.get(CountedKey).getOrElse(0L)
        state ++ Map(headerOf("Remaining", unit) -> Math.max(max - consumed, 0L).toString, headerOf("Consumed", unit) -> consumed.toString)
    }
  }

  // the same state in the analytics event of the request
  def analyticsOf(headers: Map[String, String]): JsObject = {
    val unit = if (headers.contains(headerOf("Max", "pages"))) "pages" else "tokens"
    def value(name: String): JsValue = JsNumber(BigDecimal(headers.get(name).map(_.toLongOrElse(-1L)).getOrElse(-1L)))
    Json.obj(
      s"max_$unit" -> value(headerOf("Max", unit)),
      "window_millis" -> value("X-Llm-Ratelimit-Window-Millis"),
      s"consumed_$unit" -> value(headerOf("Consumed", unit)),
      s"remaining_$unit" -> value(headerOf("Remaining", unit)),
    )
  }
}

object StringImpls {
  extension (s: String) {
    def toLongOrElse(default: Long): Long = if (s.isEmpty) default else Try(s.toLong).getOrElse(default)
  }
}

class LlmTokensRateLimitingValidator extends NgAccessValidator with NgRequestTransformer {

  import StringImpls.*

  override def steps: Seq[NgStep]                = Seq(NgStep.ValidateAccess, NgStep.TransformResponse)
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"), NgPluginCategory.AccessControl)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = LlmTokensRateLimitingValidatorConfig.configFlow
  override def configSchema: Option[JsObject] = LlmTokensRateLimitingValidatorConfig.configSchema
  override def name: String = "Cloud APIM - LLM Tokens rate limiting"
  override def description: Option[String] = """This plugin limits the number of LLM used on a period of time.""".stripMargin.some
  override def defaultConfigObject: Option[NgPluginConfig] = LlmTokensRateLimitingValidatorConfig.default.some

  override def transformsError: Boolean = true
  override def transformsRequest: Boolean = true
  override def transformsResponse: Boolean = true

  private val defaultExpr = "LlmTokensRateLimitingValidator-usage"

  override def start(env: Env): Future[Unit] = {
    env.adminExtensions.extension[AiExtension].foreach { ext =>
      ext.logger.info("the 'LLM Tokens rate limiting' plugin is available !")
    }
    ().vfuture
  }

  private def throttlingKey(name: String, group: String, ctx: NgAccessContext)(using env: Env): String = {
    NgCustomThrottling.throttlingKey(computeExpr(name, ctx, env), computeExpr(group, ctx, env))
  }

  private def computeExpr(expr: String, ctx: NgAccessContext, env: Env): String = {
    GlobalExpressionLanguage.apply(
      value = expr,
      req = ctx.request.some,
      service = ctx.route.legacy.some,
      route = ctx.route.some,
      apiKey = ctx.apikey,
      user = ctx.user,
      context = Map.empty,
      attrs = ctx.attrs,
      env = env
    )
  }

  private def computeExprAfter(expr: String, ctx: NgTransformerResponseContext, env: Env): String = {
    GlobalExpressionLanguage.apply(
      value = expr,
      req = ctx.request.some,
      service = ctx.route.legacy.some,
      route = ctx.route.some,
      user = ctx.attrs.get(otoroshi.plugins.Keys.UserKey),
      apiKey = ctx.attrs.get(otoroshi.plugins.Keys.ApiKeyKey),
      context = Map.empty,
      attrs = ctx.attrs,
      env = env
    )
  }

  private def computeExprAfter(expr: String, ctx: NgTransformerErrorContext, env: Env): String = {
    GlobalExpressionLanguage.apply(
      value = expr,
      req = ctx.request.some,
      service = ctx.route.legacy.some,
      route = ctx.route.some,
      user = ctx.attrs.get(otoroshi.plugins.Keys.UserKey),
      apiKey = ctx.attrs.get(otoroshi.plugins.Keys.ApiKeyKey),
      context = Map.empty,
      attrs = ctx.attrs,
      env = env
    )
  }

  // the tokens it counted: none when the usage of the call is not known yet
  private def updateQuotas(ctx: NgTransformerResponseContext, qconf: LlmTokensRateLimitingValidatorConfig)(using ec: ExecutionContext, env: Env): Future[Long] = {
    ctx.attrs.get(ChatClient.ApiUsageKey).map { usage =>
      val increment = usage.usage.totalTokens
      ctx.attrs.update(LlmTokensRateLimitingValidatorConfig.LlmTokensRateLimitingValidatorKey) { map =>
        val max = map.flatMap(_.get("X-Llm-Ratelimit-Max-Tokens")).getOrElse("0").toLongOrElse(0L)
        val past_consumed = map.flatMap(_.get("X-Llm-Ratelimit-Consumed-Tokens")).getOrElse("0").toLongOrElse(0L)
        val consumed = (past_consumed + increment)
        val remaining = max - consumed
        val remaining_max =  Math.max(remaining, 0).toString
        val consumed_str = consumed.toString
        map.getOrElse(Map.empty) ++ Map(
          "X-Llm-Ratelimit-Remaining-Tokens" -> remaining_max,
          "X-Llm-Ratelimit-Consumed-Tokens" -> consumed_str,
        )

      }
      incrementQuotas(ctx, qconf, increment).map(_ => increment)
    }.getOrElse(0L.vfuture)
  }

  private def incrementQuotas(ctx: NgTransformerResponseContext, qconf: LlmTokensRateLimitingValidatorConfig, increment: Long)(using ec: ExecutionContext, env: Env): Future[Unit] = {
    val group = computeExprAfter(qconf.groupExpr, ctx, env)
    val expr  = computeExprAfter(defaultExpr, ctx, env)
    val windowMillis = computeExprAfter(qconf.windowMillis, ctx, env).trim.toLongOrElse(10000)
    env.clusterAgent.incrementCustomThrottling(expr, group, increment, windowMillis)
    val max = ctx.attrs.get(LlmTokensRateLimitingValidatorConfig.LlmTokensRateLimitingValidatorKey).flatMap(_.get("X-Llm-Ratelimit-Max-Tokens")).getOrElse("0").toLongOrElse(0L)
    NgCustomThrottling.updateQuotas(expr, group, increment, max, windowMillis).map(_ => ())
  }

  // A streamed answer says what it consumed at its end, when its headers are long gone: what `counted` misses is
  // counted there. The headers and the audit event of the call are left alone, the event adds the usage by itself
  private def countAtTheEnd(ctx: NgTransformerResponseContext, qconf: LlmTokensRateLimitingValidatorConfig, counted: Long)(using ec: ExecutionContext, env: Env): Source[ByteString, ?] = {
    ctx.otoroshiResponse.body.watchTermination() { (mat, done) =>
      done.onComplete { _ =>
        val missed = ctx.attrs.get(ChatClient.ApiUsageKey).map(_.usage.totalTokens).getOrElse(0L) - counted
        if (missed > 0L) incrementQuotas(ctx, qconf, missed)
      }
      mat
    }
  }

  private def updateQuotas(ctx: NgTransformerErrorContext, qconf: LlmTokensRateLimitingValidatorConfig)(using ec: ExecutionContext, env: Env): Future[Unit] = {
    val group = computeExprAfter(qconf.groupExpr, ctx, env)
    val expr  = computeExprAfter(defaultExpr, ctx, env)
    val windowMillis = computeExprAfter(qconf.windowMillis, ctx, env).trim.toLongOrElse(10000L)
    ctx.attrs.get(ChatClient.ApiUsageKey).map { usage =>
      val increment = usage.usage.totalTokens
      //println(s"incrementing '${env.storageRoot}:plugins:custom-throttling:${group}:second:$expr' of ${increment} in ${windowMillis} ms")
      ctx.attrs.update(LlmTokensRateLimitingValidatorConfig.LlmTokensRateLimitingValidatorKey) { map =>
        val max = map.flatMap(_.get("X-Llm-Ratelimit-Max-Tokens")).getOrElse("0").toLongOrElse(0L)
        val past_consumed = map.flatMap(_.get("X-Llm-Ratelimit-Consumed-Tokens")).getOrElse("0").toLongOrElse(0L)
        val consumed = (past_consumed + increment)
        val remaining = max - consumed
        val remaining_max =  Math.max(remaining, 0).toString
        val consumed_str = consumed.toString
        map.getOrElse(Map.empty) ++ Map(
          "X-Llm-Ratelimit-Remaining-Tokens" -> remaining_max,
          "X-Llm-Ratelimit-Consumed-Tokens" -> consumed_str,
        )
      }
      env.clusterAgent.incrementCustomThrottling(expr, group, increment, windowMillis)
      val max = ctx.attrs.get(LlmTokensRateLimitingValidatorConfig.LlmTokensRateLimitingValidatorKey).flatMap(_.get("X-Llm-Ratelimit-Max-Tokens")).getOrElse("0").toLongOrElse(0L)
      NgCustomThrottling.updateQuotas(expr, group, increment, max, windowMillis).map(_ => ())
    }.getOrElse(().vfuture)
  }

  private def withingQuotas(
                             ctx: NgAccessContext,
                             qconf: LlmTokensRateLimitingValidatorConfig
                           )(using ec: ExecutionContext, env: Env): Future[Boolean] = {
    val value = qconf.throttlingQuota(ctx, env)
    val key = throttlingKey(computeExpr(defaultExpr, ctx, env), computeExpr(qconf.groupExpr, ctx, env), ctx)
    // println(s"checking '${key}' under ${value}")
    env.datastores.rawDataStore
      .get(key)
      .map { opt =>
        val current = opt.map(_.utf8String.toLongOrElse(0L)).getOrElse(0L)
        ctx.attrs.update(LlmTokensRateLimitingValidatorConfig.LlmTokensRateLimitingValidatorKey) { map =>
          val max = value.toString
          val remaining = value - current
          val remaining_max = Math.max(remaining, 0).toString
          val consumed = current
          val consumed_str = consumed.toString
          map.getOrElse(Map.empty) ++ Map(
            "X-Llm-Ratelimit-Max-Tokens" -> max,
            "X-Llm-Ratelimit-Remaining-Tokens" -> remaining_max,
            "X-Llm-Ratelimit-Consumed-Tokens" -> consumed_str,
          )
        }
        current <= value
      }
  }

  private def tooMuchTokens(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    Errors
      .craftResponseResult(
        "too many tokens used",
        Results.TooManyRequests,
        ctx.request,
        None,
        None,
        duration = ctx.report.getDurationNow(),
        overhead = ctx.report.getOverheadInNow(),
        attrs = ctx.attrs,
        maybeRoute = ctx.route.some
      )
      .map(r => NgAccess.NgDenied(r))
  }

  override def access(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    val config = ctx.cachedConfig(internalName)(LlmTokensRateLimitingValidatorConfig.format).getOrElse(LlmTokensRateLimitingValidatorConfig.default)
    if (config.onModelCalls) {
      LlmTokensRateLimits.add(ctx.attrs, config)
      NgAccess.NgAllowed.vfuture
    } else {
      val windowMillis = computeExpr(config.windowMillis, ctx, env).trim
      ctx.attrs.put(LlmTokensRateLimitingValidatorConfig.LlmTokensRateLimitingValidatorKey -> Map(
        "X-Llm-Ratelimit-Window-Millis" -> windowMillis
      ))
      withingQuotas(ctx, config) flatMap {
        case true => NgAccess.NgAllowed.vfuture
        case false => tooMuchTokens(ctx)
      }
    }
  }

  // the calls to models check and count the limits themselves: only their state is left to give
  private def modelCallsHeaders(ctx: NgTransformerResponseContext): NgPluginHttpResponse = {
    val headers = LlmTokensRateLimits.headersOf(ctx.attrs)
    if (headers.nonEmpty) {
      ctx.attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) { current =>
        val data = current.flatMap(_.asOpt[JsObject]).getOrElse(Json.obj())
        val entry = LlmTokensRateLimits.analyticsOf(headers)
        val entries = data.select("ai-consumer-rate-limit").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
        if (entries.contains(entry)) data else data ++ Json.obj("ai-consumer-rate-limit" -> (entries :+ entry))
      }
    }
    ctx.otoroshiResponse.copy(headers = ctx.otoroshiResponse.headers ++ headers)
  }

  override def transformResponse(ctx: NgTransformerResponseContext)(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpResponse]] = {
    val config = ctx.cachedConfig(internalName)(LlmTokensRateLimitingValidatorConfig.format).getOrElse(LlmTokensRateLimitingValidatorConfig.default)
    if (config.onModelCalls) modelCallsHeaders(ctx).rightf
    else updateQuotas(ctx, config).map { counted =>
      val headers = ctx.attrs.get(LlmTokensRateLimitingValidatorConfig.LlmTokensRateLimitingValidatorKey).getOrElse(Map.empty[String, String])
      ctx.attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
        case Some(oldValue @ JsObject(_)) => {
          val entry = Json.obj(
            "max_tokens" -> headers.get("X-Llm-Ratelimit-Max-Tokens").map(_.toInt).getOrElse(-1).json,
            "window_millis" -> headers.get("X-Llm-Ratelimit-Window-Millis").map(_.toInt).getOrElse(-1).json,
            "consumed_tokens" -> headers.get("X-Llm-Ratelimit-Consumed-Tokens").map(_.toInt).getOrElse(-1).json,
            "remaining_tokens" -> headers.get("X-Llm-Ratelimit-Remaining-Tokens").map(_.toInt).getOrElse(-1).json,
          )
          val arr = oldValue.select("ai-consumer-rate-limit").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
          oldValue ++ Json.obj("ai-consumer-rate-limit" -> (arr :+ entry))
        }
        case _ => Json.obj()
      }
      ctx.otoroshiResponse.copy(
        headers = ctx.otoroshiResponse.headers ++ headers,
        body = countAtTheEnd(ctx, config, counted),
      ).right
    }
  }

  override def transformError(ctx: NgTransformerErrorContext)(using env: Env, ec: ExecutionContext, mat: Materializer): Future[NgPluginHttpResponse] = {
    val config = ctx.cachedConfig(internalName)(LlmTokensRateLimitingValidatorConfig.format).getOrElse(LlmTokensRateLimitingValidatorConfig.default)
    if (config.onModelCalls) ctx.otoroshiResponse.vfuture
    else updateQuotas(ctx, config).map { _ =>
      val headers = ctx.attrs.get(LlmTokensRateLimitingValidatorConfig.LlmTokensRateLimitingValidatorKey).getOrElse(Map.empty[String, String])
      ctx.attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
        case Some(oldValue @ JsObject(_)) => {
          val entry = Json.obj(
            "max_tokens" -> headers.get("X-Llm-Ratelimit-Max-Tokens").map(_.toInt).getOrElse(-1).json,
            "window_millis" -> headers.get("X-Llm-Ratelimit-Window-Millis").map(_.toInt).getOrElse(-1).json,
            "consumed_tokens" -> headers.get("X-Llm-Ratelimit-Consumed-Tokens").map(_.toInt).getOrElse(-1).json,
            "remaining_tokens" -> headers.get("X-Llm-Ratelimit-Remaining-Tokens").map(_.toInt).getOrElse(-1).json,
          )
          val arr = oldValue.select("ai-consumer-rate-limit").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
          oldValue ++ Json.obj("ai-consumer-rate-limit" -> (arr :+ entry))
        }
        case _ => Json.obj()
      }
      ctx.otoroshiResponse.copy(
        headers = ctx.otoroshiResponse.headers ++ headers,
      )
    }
  }

  override def afterRequest(ctx: NgAfterRequestContext)(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Unit] = {
    // val config = ctx.cachedConfig(internalName)(LlmTokensRateLimitingValidatorConfig.format).getOrElse(LlmTokensRateLimitingValidatorConfig.default)
    // updateQuotas(ctx, config)
    ().vfuture
  }
}