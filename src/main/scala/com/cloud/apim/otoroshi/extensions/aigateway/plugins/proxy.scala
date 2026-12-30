package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins

import org.apache.pekko.stream.Materializer
import org.apache.pekko.util.ByteString
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, ToolsSelection}
import com.cloud.apim.otoroshi.extensions.aigateway.plugins.{AiPluginRefConfig, AiPluginRefsConfig, AiPluginsKeys, PromptValidatorConfig}
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatMessage, ChatPrompt}
import otoroshi.env.Env
import otoroshi.next.plugins.api.*
import otoroshi.next.proxy.NgProxyEngineError
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import play.api.mvc.{Result, Results}

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try
import scala.util.matching.Regex

object AiLlmProxy {

  private val expression = "@\\{([^}]*)\\}".r
  // in front of an expression that stands for a json value of the template, and not for a piece of one of its texts
  private val valueMark = "\u0000"

  /**
   * The json of a template, with its expressions still to be replaced: a value never changes the structure of the
   * messages. An expression can be anywhere in a text, or outside of the quotes in place of a value.
   */
  def parseTemplate(template: String): Try[JsValue] = Try {
    val json = new StringBuilder()
    var inText = false
    var i = 0
    while (i < template.length) {
      val end = if (template.startsWith("@{", i)) template.indexOf('}', i) else -1
      if (end > -1) {
        val expr = template.substring(i, end + 1)
        // the path of an expression may hold quotes, written as in a json text or not
        if (!inText) json.append(Json.stringify(JsString(valueMark + expr)))
        else if (expr.replaceAll("\\\\.", "").contains("\"")) json.append(Json.stringify(JsString(expr)).drop(1).dropRight(1))
        else json.append(expr)
        i = end + 1
      } else if (inText && template.charAt(i) == '\\' && i + 1 < template.length) {
        json.append(template.substring(i, i + 2))
        i += 2
      } else {
        if (template.charAt(i) == '"') inText = !inText
        json.append(template.charAt(i))
        i += 1
      }
    }
    Json.parse(json.toString)
  }

  def applyTemplate(template: String, context: JsValue): Seq[JsObject] = {

    def lookup(path: String): JsValue = {
      (if (path.startsWith("$")) context.atPath(path) else context.at(path)).asOpt[JsValue].getOrElse(JsNull)
    }

    def textOf(value: JsValue): String = value match {
      case JsString(str) => str
      case other => other.stringify
    }

    def fill(value: JsValue): JsValue = value match {
      case JsString(expression(path)) => lookup(path) match {
        // the parts of a content
        case arr @ JsArray(items) if items.nonEmpty && items.forall(_.isInstanceOf[JsObject]) => arr
        case other => JsString(textOf(other))
      }
      case JsString(str) if str.startsWith(valueMark) => str.drop(valueMark.length) match {
        case expression(path) => lookup(path)
        case _ => JsNull
      }
      case JsString(str) => JsString(replaced(str))
      case JsArray(items) => JsArray(items.map(fill))
      case obj: JsObject => JsObject(obj.fields.map { case (key, item) => replaced(key) -> fill(item) })
      case other => other
    }

    def replaced(str: String): String = expression.replaceAllIn(str, m => Regex.quoteReplacement(textOf(lookup(m.group(1)))))

    fill(parseTemplate(template).get).asOpt[Seq[JsObject]].getOrElse(Seq.empty)
  }
}

class AiLlmProxy extends NgBackendCall {

  override def name: String = "Cloud APIM - LLM Proxy"
  override def description: Option[String] = "Delegates call to a LLM provider".some

  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))
  override def steps: Seq[NgStep] = Seq(NgStep.CallBackend)
  override def useDelegates: Boolean = false
  override def defaultConfigObject: Option[NgPluginConfig] = Some(AiPluginRefsConfig.default)

  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = AiPluginRefsConfig.configFlow
  override def configSchema: Option[JsObject] = AiPluginRefsConfig.configSchema("LLM provider", "providers")

  override def start(env: Env): Future[Unit] = {
    env.adminExtensions.extension[AiExtension].foreach { ext =>
      ext.logger.info("the 'LLM Proxy' plugin is available !")
    }
    ().vfuture
  }

  def call(_jsonBody: JsValue, config: AiPluginRefsConfig, ctx: NgbBackendCallContext)(using ec: ExecutionContext, env: Env): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    // the tools this call asks for, when it names them: the body goes on without the field
    val (jsonBody, allowedTools): (JsValue, Option[Seq[String]]) = ToolsSelection.extract(AiPluginRefsConfig.extractProviderFromModelInBody(_jsonBody, config))
    val provider: Option[AiProvider] = jsonBody.select("provider").asOpt[String].filter(v => config.refs.contains(v)).flatMap { r =>
      env.adminExtensions.extension[AiExtension].flatMap(_.states.provider(r))
    }.orElse(
      config.refs.headOption.flatMap { r =>
        env.adminExtensions.extension[AiExtension].flatMap(_.states.provider(r))
      }
    ).map(p => ToolsSelection.narrow(p, allowedTools))
    provider.flatMap(_.getChatClient()) match {
      case None => Left(NgProxyEngineError.NgResultProxyEngineError(Results.InternalServerError(Json.obj("error" -> "provider not found")))).vfuture // TODO: rewrite error
      case Some(client) => {
        val stream = ctx.request.queryParam("stream").contains("true") || ctx.request.header("x-stream").contains("true") || jsonBody.select("stream").asOpt[Boolean].contains(true)
        val requestMessages = ctx.attrs.get(AiPluginsKeys.PromptTemplateKey) match {
          case None => jsonBody.select("messages").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
          case Some(template) => {
            val context = Json.obj(
              "request" -> (ctx.json.asObject ++ Json.obj(
                "route"              -> ctx.route.json,
                "request"            -> ctx.request.json
              )),
              "body" -> jsonBody,
              "properties" -> Json.obj(), // TODO: from conf
            )
            AiLlmProxy.applyTemplate(template, context)
          }
        }
        if (PromptValidatorConfig.accepts(requestMessages, ctx.attrs)) {
          val (preContextMessages, postContextMessages) = ctx.attrs.get(AiPluginsKeys.PromptContextKey).getOrElse((Seq.empty, Seq.empty))
          val messages = (preContextMessages ++ requestMessages ++ postContextMessages).map { obj =>
            val role = obj.select("role").asOpt[String].getOrElse("user")
            val content = obj.select("content").asOpt[String].getOrElse("")
            val prefix = obj.select("prefix").asOptBoolean
            ChatMessage.input(role, content, prefix, obj)
          }
          if (stream) {
            client.tryStream(ChatPrompt(messages), ctx.attrs, jsonBody).map {
              case Left(err) => Left(ChatErrorResults.openai(err))
              case Right(source) => {
                val finalSource = source.map(_.eventSource(env))
                Right(BackendCallResponse(NgPluginHttpResponse.fromResult(Results.Ok.chunked(finalSource).as("text/event-stream")), None))
              }
            }
          } else {
            client.call(ChatPrompt(messages), ctx.attrs, jsonBody).map {
              case Left(err) => Left(ChatErrorResults.openai(err))
              case Right(response) => Right(BackendCallResponse(NgPluginHttpResponse.fromResult(Results.Ok(response.json(env)).withHeaders(response.metadata.cacheHeaders.toSeq*)), None))
            }
          }
        } else {
          Left(NgProxyEngineError.NgResultProxyEngineError(Results.BadRequest(Json.obj("error" -> "bad_request", "error_description" -> "invalid request")))).vfuture // TODO: rewrite error
        }
      }
    }
  }

  override def callBackend(ctx: NgbBackendCallContext, delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    if (ctx.request.hasBody) {
      ctx.request.body.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
        try {
          val jsonBody = bodyRaw.utf8String.parseJson
          val config = ctx.cachedConfig(internalName)(AiPluginRefsConfig.format).getOrElse(AiPluginRefsConfig.default)
          call(jsonBody, config, ctx)
        } catch {
          case e: Throwable => NgProxyEngineError.NgResultProxyEngineError(Results.BadRequest(Json.obj("error" -> "bad_request", "error_details" -> e.getMessage))).leftf
        }
      }
    } else {
      val config = ctx.cachedConfig(internalName)(AiPluginRefsConfig.format).getOrElse(AiPluginRefsConfig.default)
      call(Json.obj(), config, ctx)
    }
  }
}

class AiPromptValidator extends NgAccessValidator {

  override def name: String = "Cloud APIM - LLM Proxy - prompt validator"
  override def description: Option[String] = "Validate request before hitting a LLM provider. MUST be used in addition to the LLM proxy plugin".some
  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))

  override def steps: Seq[NgStep] = Seq(NgStep.ValidateAccess)
  override def defaultConfigObject: Option[NgPluginConfig] = Some(PromptValidatorConfig.default)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = Seq("allow", "deny")
  override def configSchema: Option[JsObject] = Some(Json.obj(
    "allow" -> Json.obj(
      "type" -> "array",
      "array" -> true,
      "format" -> JsNull,
      "suffix" -> "regex",
      "label" -> "Allow regex",
    ),
    "deny" -> Json.obj(
      "type" -> "array",
      "array" -> true,
      "format" -> JsNull,
      "suffix" -> "regex",
      "label" -> "Deny regex"
    )
  ))

  override def start(env: Env): Future[Unit] = {
    env.adminExtensions.extension[AiExtension].foreach { ext =>
      ext.logger.info("the 'LLM Proxy - prompt validator' plugin is available !")
    }
    ().vfuture
  }

  override def access(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    val config = ctx.cachedConfig(internalName)(PromptValidatorConfig.format).getOrElse(PromptValidatorConfig.default)
    ctx.attrs.get(AiPluginsKeys.PromptValidatorsKey) match {
      case None => ctx.attrs.put(AiPluginsKeys.PromptValidatorsKey -> Seq(config))
      case Some(seq) => ctx.attrs.put(AiPluginsKeys.PromptValidatorsKey -> (seq ++ Seq(config)))
    }
    NgAccess.NgAllowed.vfuture
  }
}

class AiPromptTemplate extends NgRequestTransformer {

  override def name: String = "Cloud APIM - LLM Proxy - prompt template"
  override def description: Option[String] = "Create a LLM request based on a template. MUST be used in addition to the LLM proxy plugin".some
  override def core: Boolean = false
  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))

  override def steps: Seq[NgStep] = Seq(NgStep.TransformRequest)
  override def defaultConfigObject: Option[NgPluginConfig] = Some(AiPluginRefConfig.default)
  override def noJsForm: Boolean = true
  override def configFlow: Seq[String] = AiPluginRefConfig.configFlow
  override def configSchema: Option[JsObject] = AiPluginRefConfig.configSchema("Prompt Template", "prompt-templates")

  override def start(env: Env): Future[Unit] = {
    env.adminExtensions.extension[AiExtension].foreach { ext =>
      ext.logger.info("the 'LLM Proxy - prompt template' plugin is available !")
    }
    ().vfuture
  }

  override def transformRequest(ctx: NgTransformerRequestContext)(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpRequest]] = {
    val config = ctx.cachedConfig(internalName)(AiPluginRefConfig.format).getOrElse(AiPluginRefConfig.default)
    env.adminExtensions.extension[AiExtension].flatMap(_.states.template(config.ref)) match {
      case None => Left(Results.InternalServerError(Json.obj("error" -> "template not found"))).vfuture // TODO: rewrite error
      case Some(template) => {
        ctx.attrs.put(AiPluginsKeys.PromptTemplateKey -> template.template)
        ctx.otoroshiRequest.rightf
      }
    }
  }
}

class AiPromptContext extends NgRequestTransformer {

  override def name: String = "Cloud APIM - LLM Proxy - prompt context"

  override def description: Option[String] = "Enhance a LLM request based with a context. MUST be used in addition to the LLM proxy plugin".some

  override def core: Boolean = false

  override def visibility: NgPluginVisibility = NgPluginVisibility.NgUserLand

  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Cloud APIM"), NgPluginCategory.Custom("AI - LLM"))

  override def steps: Seq[NgStep] = Seq(NgStep.TransformRequest)

  override def defaultConfigObject: Option[NgPluginConfig] = Some(AiPluginRefConfig.default)

  override def noJsForm: Boolean = true

  override def configFlow: Seq[String] = AiPluginRefConfig.configFlow

  override def configSchema: Option[JsObject] = AiPluginRefConfig.configSchema("Prompt Context", "prompt-contexts")

  override def transformsError: Boolean = false

  override def transformsResponse: Boolean = false

  override def transformsRequest: Boolean = true

  override def start(env: Env): Future[Unit] = {
    env.adminExtensions.extension[AiExtension].foreach { ext =>
      ext.logger.info("the 'LLM Proxy - prompt context' plugin is available !")
    }
    ().vfuture
  }

  override def transformRequest(ctx: NgTransformerRequestContext)(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpRequest]] = {
    val config = ctx.cachedConfig(internalName)(AiPluginRefConfig.format).getOrElse(AiPluginRefConfig.default)
    env.adminExtensions.extension[AiExtension].flatMap(_.states.context(config.ref)) match {
      case None => Left(Results.InternalServerError(Json.obj("error" -> "context not found"))).vfuture // TODO: rewrite error
      case Some(context) => {
        ctx.attrs.get(AiPluginsKeys.PromptContextKey) match {
          case None => ctx.attrs.put(AiPluginsKeys.PromptContextKey -> (context.preMessages, context.postMessages))
          case Some((pre, post)) => ctx.attrs.put(AiPluginsKeys.PromptContextKey -> ((pre ++ context.preMessages), (post ++ context.postMessages)))
        }
        ctx.otoroshiRequest.rightf
      }
    }
  }
}