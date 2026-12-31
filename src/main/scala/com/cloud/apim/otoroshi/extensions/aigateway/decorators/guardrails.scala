package com.cloud.apim.otoroshi.extensions.aigateway.decorators

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import com.cloud.apim.otoroshi.extensions.aigateway.{AiMetrics, ChatCallKind, ChatClient, ChatGeneration, ChatMessage, ChatPrompt, ChatResponse, ChatResponseChunk, ChatResponseMetadata, InputChatMessage, OutputChatMessage, ResponsesStreamAccumulator}
import com.cloud.apim.otoroshi.extensions.aigateway.guardrails.*
import otoroshi.env.Env
import otoroshi.utils.{JsonPathValidator, TypedMap}
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.{Format, JsArray, JsBoolean, JsError, JsNull, JsObject, JsResult, JsString, JsSuccess, JsValue, Json}

import scala.collection.concurrent.TrieMap
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

sealed trait GuardrailsCallPhase
object GuardrailsCallPhase {
  case object Before extends GuardrailsCallPhase
  case object After extends GuardrailsCallPhase
}

// What a provider does of a streamed answer its guardrails have to judge
object GuardrailsStream {
  val Buffer = "buffer" // read until its end, judged as a blocking one, then sent. The same for a value nobody knows
  val Refuse = "refuse" // the caller has to ask for it without a stream
  val Skip = "skip"     // sent as it comes, nothing judges it
  private val modes = Seq(Buffer, Refuse, Skip)

  def validateJson(json: Option[JsValue]): Either[String, Unit] = json match {
    case None | Some(JsNull) => Right(())
    case Some(JsString(mode)) if modes.contains(mode) => Right(())
    case Some(_) => Left(s"guardrails_stream must be one of ${modes.mkString(", ")}")
  }

  private val logger = play.api.Logger("cloud-apim-llm-extension-guardrails")
  private val skipped = new TrieMap[String, Unit]()
  // once per provider
  def warnSkipped(provider: AiProvider): Unit = if (skipped.putIfAbsent(provider.id, ()).isEmpty) {
    logger.warn(s"the provider '${provider.name}' (${provider.id}) has guardrails on its answers and 'guardrails_stream' set to '$Skip': the ones it streams are not judged")
  }
}

object Guardrails {
  private val logger = play.api.Logger("cloud-apim-llm-extension-guardrails")
  val empty = Guardrails(Seq.empty)
  val format = new Format[Guardrails] {
    override def reads(json: JsValue): JsResult[Guardrails] = Try {
      Guardrails(readItems(json))
    } match {
      case Failure(exception) => JsError(exception.getMessage)
      case Success(v) => JsSuccess(v)
    }
    override def writes(o: Guardrails): JsValue = JsArray(o.items.map(_.json))
  }
  def get(name: String): Option[Guardrail] = possibleGuardrails.get(name)
  // every item of the list: one that can not be read is kept as a guardrail nobody knows, see `unknown`
  def readItems(json: JsValue): Seq[GuardrailItem] = json.asOpt[Seq[JsValue]].getOrElse(Seq.empty).map { item =>
    GuardrailItem.format.reads(item).asOpt.getOrElse(GuardrailItem(enabled = true, before = true, after = true, guardrailId = "", config = Json.obj()))
  }
  // a guardrail that does not exist (an id misspelled, or known by a newer version only) judged nothing: the messages
  // it was written for are not to be used as if it did
  def unknown(item: GuardrailItem): String = {
    val message = if (item.guardrailId.isBlank) "a guardrail has no 'id'" else s"unknown guardrail '${item.guardrailId}'"
    logger.error(s"$message, the messages it should judge are refused. The known ones are ${possibleGuardrails.keys.toSeq.sorted.mkString(", ")}")
    message
  }
  // what an entity is not saved with. A guardrail that is not enabled can be anything
  def validateJson(name: String, json: Option[JsValue]): Either[String, Unit] = json match {
    case None | Some(JsNull) => Right(())
    case Some(JsArray(items)) => items.zipWithIndex.flatMap {
      case (item: JsObject, idx) =>
        Seq("enabled", "before", "after").find(f => item.value.get(f).exists { case JsNull | JsBoolean(_) => false; case _ => true }).map(f => s"$name[$idx].$f must be a boolean")
          .orElse(item.select("enabled").asOpt[Boolean].filter(identity).flatMap { _ =>
            item.select("id").asOpt[String].filterNot(_.isBlank) match {
              case None => Some(s"$name[$idx].id is required")
              case Some(id) if !possibleGuardrails.contains(id) => Some(s"$name[$idx].id: unknown guardrail '$id', expected one of ${possibleGuardrails.keys.toSeq.sorted.mkString(", ")}")
              case _ => None
            }
          })
      case (_, idx) => Some(s"$name[$idx] must be an object")
    }.headOption.toLeft(())
    case Some(_) => Left(s"$name must be an array")
  }
  // the guardrails asking a chat model to judge the messages: `provider` (`ref` for faithfulness) and `model` in their config
  val llmJudged: Set[String] = Set("llm", "gibberish", "pif", "moderation", "secrets_leakage", "prompt_injection", "auto_secrets_leakage", "toxic_language", "racial_bias", "gender_bias", "personal_health_information", "faithfulness")
  // the guardrails running the code of somebody, which is given the whole call
  val programmable: Set[String] = Set("wasm", "quickjs", "workflow")
  val possibleGuardrails: Map[String, Guardrail] = Map(
    "regex" -> new RegexGuardrail(),
    "webhook" -> new WebhookGuardrail(),
    "llm" -> new LLMGuardrail(),
    "gibberish" -> new GibberishGuardrail(),
    "pif" -> new PersonalInformationsGuardrail(),
    "moderation" -> new LanguageModerationGuardrail(),
    "secrets_leakage" -> new SecretsLeakageGuardrail(),
    "prompt_injection" -> new PromptInjectionGuardrail(),
    "auto_secrets_leakage" -> new AutoSecretsLeakageGuardrail(),
    "toxic_language" -> new ToxicLanguageGuardrail(),
    "racial_bias" -> new RacialBiasGuardrail(),
    "gender_bias" -> new GenderBiasGuardrail(),
    "personal_health_information" -> new PersonalHealthInformationGuardrail(),
    "sentences" -> new SentencesCountGuardrail(),
    "words" -> new WordsCountGuardrail(),
    "characters" -> new CharactersCountGuardrail(),
    "contains" -> new ContainsGuardrail(),
    "semantic_contains" -> new SemanticContainsGuardrail(),
    "wasm" -> new WasmGuardrail(),
    "quickjs" -> new QuickJsGuardrail(),
    "moderation_model" -> new ModerationGuardrail(),
    "decision_model" -> new DecisionGuardrail(),
    "faithfulness" -> new FaithfulnessGuardrail(),
    "workflow" -> new WorkflowGuardrail(),
    "rampart" -> new RampartPiiGuardrail(),
  )
/*
[
  {
    "enabled": true,
    "before": true,
    "after": true,
    "id": "gibberish",
    "config": {
      "provider": "provider_f98538b5-6d59-426c-8127-cb583a9fa763"
    }
  }
]
*/
}
case class Guardrails(items: Seq[GuardrailItem]) {

  def nonEmpty: Boolean = items.nonEmpty
  def isEmpty: Boolean = items.isEmpty
  def json: JsValue = Guardrails.format.writes(this)

  // the guardrails of a phase that apply to a call, with the ones nobody knows, which refuse it
  private def applying(callPhase: GuardrailsCallPhase, attrs: TypedMap)(using env: Env): Seq[(GuardrailItem, Option[Guardrail])] = {
    items.filter(_.enabled).map { item =>
      (item, Guardrails.get(item.guardrailId))
    }.filter { guardrail =>
      callPhase match {
        case GuardrailsCallPhase.Before => guardrail._1.before && guardrail._2.forall(_.isBefore)
        case GuardrailsCallPhase.After => guardrail._1.after && guardrail._2.forall(_.isAfter)
      }
    }.filter(_._1.appliesTo(attrs))
  }

  def judges(callPhase: GuardrailsCallPhase, attrs: TypedMap)(using env: Env): Boolean = applying(callPhase, attrs).nonEmpty

  def call(callPhase: GuardrailsCallPhase, messages: Seq[ChatMessage], originalProvider: AiProvider, chatClient: ChatClient, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[GuardrailResult] =
    callAndKeep(callPhase, messages, originalProvider, chatClient, attrs).map(_._1)

  // the same, with the messages as they can be kept: rewritten too, without what a guardrail puts back in them
  def callAndKeep(callPhase: GuardrailsCallPhase, messages: Seq[ChatMessage], originalProvider: AiProvider, chatClient: ChatClient, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[(GuardrailResult, Seq[ChatMessage])] = {

    val allGuardrails = originalProvider.guardrails.applying(callPhase, attrs)

    // runs a single guardrail over the current messages, returning either a terminal result
    // (deny/error) or the resulting messages (possibly rewritten through GuardrailTransform)
    def runOne(guardrail: Guardrail, config: JsObject, current: Seq[ChatMessage]): Future[Either[GuardrailResult, Seq[ChatMessage]]] = {
      if (guardrail.manyMessages) {
        guardrail.pass(current, config, originalProvider.some, chatClient.some, attrs).map {
          case GuardrailResult.GuardrailPass => Right(current)
          case GuardrailResult.GuardrailTransform(msgs) => Right(msgs)
          case d @ GuardrailResult.GuardrailDenied(_) => Left(d)
          case e @ GuardrailResult.GuardrailError(_) => Left(e)
        }
      } else {
        def loop(remaining: Seq[ChatMessage], acc: Seq[ChatMessage]): Future[Either[GuardrailResult, Seq[ChatMessage]]] = {
          if (remaining.isEmpty) {
            (Right(acc): Either[GuardrailResult, Seq[ChatMessage]]).vfuture
          } else {
            val head = remaining.head
            guardrail.pass(Seq(head), config, originalProvider.some, chatClient.some, attrs).flatMap {
              case GuardrailResult.GuardrailPass => loop(remaining.tail, acc :+ head)
              case GuardrailResult.GuardrailTransform(msgs) => loop(remaining.tail, acc ++ msgs)
              case d @ GuardrailResult.GuardrailDenied(_) => (Left(d): Either[GuardrailResult, Seq[ChatMessage]]).vfuture
              case e @ GuardrailResult.GuardrailError(_) => (Left(e): Either[GuardrailResult, Seq[ChatMessage]]).vfuture
            }
          }
        }
        loop(current, Seq.empty)
      }
    }

    def nextGuardrail(seq: Seq[(GuardrailItem, Option[Guardrail])], current: Seq[ChatMessage], kept: Seq[ChatMessage]): Future[(GuardrailResult, Seq[ChatMessage])] = {
      def refused(result: GuardrailResult): (GuardrailResult, Seq[ChatMessage]) = (result, Seq.empty)
      if (seq.isEmpty) {
        (if (current != messages) GuardrailResult.GuardrailTransform(current) else GuardrailResult.GuardrailPass, kept).vfuture
      } else {
        val head = seq.head
        val kind = head._1.guardrailId
        head._2.map(guardrail => runOne(guardrail, head._1.config, current)).getOrElse(Left(GuardrailResult.GuardrailError(Guardrails.unknown(head._1))).vfuture).flatMap {
          case Left(d @ GuardrailResult.GuardrailDenied(_)) => AiMetrics.markGuardrail(kind, "deny"); refused(d).vfuture
          case Left(e @ GuardrailResult.GuardrailError(_)) => AiMetrics.markGuardrail(kind, "error"); refused(e).vfuture
          case Left(other) => refused(other).vfuture
          case Right(newMessages) =>
            if (newMessages != current) AiMetrics.markGuardrail(kind, "transform") else AiMetrics.markGuardrail(kind, "pass")
            val nowKept: Future[Seq[ChatMessage]] = head._2 match {
              case Some(guardrail) if newMessages != current && !guardrail.putsBack(head._1.config) =>
                // once something was put back, what is kept is rewritten apart
                if (kept == current) newMessages.vfuture else runOne(guardrail, head._1.config, kept).map(_.getOrElse(Seq.empty))
              case _ => kept.vfuture
            }
            nowKept.flatMap(k => nextGuardrail(seq.tail, newMessages, k))
        }.recover {
          case e => AiMetrics.markGuardrail(kind, "error"); refused(GuardrailResult.GuardrailDenied(e.getMessage))
        }
      }
    }

    nextGuardrail(allGuardrails, messages, messages)
  }
}

object GuardrailFilter {
  val format = new Format[GuardrailFilter] {
    override def reads(json: JsValue): JsResult[GuardrailFilter] = Try {
      GuardrailFilter(
        from = json.select("from").asOpt[String].getOrElse(""),
        value = json.select("value").asOpt[String].getOrElse(""),
      )
    } match {
      case Failure(exception) => JsError(exception.getMessage)
      case Success(v) => JsSuccess(v)
    }
    override def writes(o: GuardrailFilter): JsValue = Json.obj(
      "from" -> o.from,
      "value" -> o.value,
    )
  }
}

/**
 * What a call must look like for a guardrail to apply to it. `from` is read on the call with the
 * expression language (`${apikey.id}`, `${user.email}`, `${req.ip}`, `${req.headers.x-team}`…) and `value`
 * is what it must match, with the operators of the otoroshi json validators: a plain value for an exact
 * match, then `Not(...)`, `Regex(...)`, `RegexNot(...)`, `Wildcard(...)`, `Contains(...)`,
 * `ContainsNot(...)`, `ContainedIn(a, b)`, `NotContainedIn(a, b)`, `IsDefined()` and `NotDefined()`.
 *
 * What the call does not carry — no api key, no user, an unknown expression — is read as absent: only
 * `NotDefined()` matches it, so a filter never applies to a call it cannot read.
 */
case class GuardrailFilter(from: String, value: String) {

  private lazy val validator = JsonPathValidator("$.value", JsString(value))

  def json: JsValue = GuardrailFilter.format.writes(this)

  def matches(attrs: TypedMap)(using env: Env): Boolean = {
    val resolved = from.evaluateEl(attrs)
    val payload = if (resolved == "bad-expr" || resolved.startsWith("no-")) Json.obj() else Json.obj("value" -> resolved)
    Try(validator.validate(payload)).getOrElse(false)
  }
}

object GuardrailItem {
  val format = new Format[GuardrailItem] {
    override def reads(json: JsValue): JsResult[GuardrailItem] = if (!json.isInstanceOf[JsObject]) JsError("a guardrail must be an object") else Try {
      GuardrailItem(
        enabled = json.select("enabled").asOpt[Boolean].getOrElse(false),
        before = json.select("before").asOpt[Boolean].getOrElse(false),
        after = json.select("after").asOpt[Boolean].getOrElse(false),
        // without one, it is a guardrail nobody knows (see Guardrails.unknown)
        guardrailId = json.select("id").asOpt[String].getOrElse(""),
        config = json.select("config").asOpt[JsObject].getOrElse(Json.obj()),
        // entities stored before consumer filters existed have none: the guardrail applies to every call
        filters = json.select("filters").asOpt[Seq[JsObject]].map(_.flatMap(f => GuardrailFilter.format.reads(f).asOpt)).getOrElse(Seq.empty),
      )
    } match {
      case Failure(exception) => JsError(exception.getMessage)
      case Success(v) => JsSuccess(v)
    }
    override def writes(o: GuardrailItem): JsValue = Json.obj(
      "enabled" -> o.enabled,
      "before" -> o.before,
      "after" -> o.after,
      "id" -> o.guardrailId,
      "config" -> o.config,
      "filters" -> JsArray(o.filters.map(_.json)),
    )
  }
}

case class GuardrailItem(enabled: Boolean, before: Boolean, after: Boolean, guardrailId: String, config: JsObject, filters: Seq[GuardrailFilter] = Seq.empty) {

  def json: JsValue = GuardrailItem.format.writes(this)

  // without a filter a guardrail applies to every call, with filters only to the calls matching them all
  def appliesTo(attrs: TypedMap)(using env: Env): Boolean = filters.isEmpty || filters.forall(_.matches(attrs))
}

object ChatClientWithGuardrailsValidation {
  def applyIfPossible(tuple: (AiProvider, ChatClient, Env)): ChatClient = {
    if (tuple._1.guardrails.nonEmpty) {
      new ChatClientWithGuardrailsValidation(tuple._1, tuple._2)
    } else {
      tuple._2
    }
  }
}

sealed trait GuardrailResult

object GuardrailResult {
  case object GuardrailPass extends GuardrailResult
  case class GuardrailDenied(message: String) extends GuardrailResult
  case class GuardrailError(error: String) extends GuardrailResult
  // a guardrail can rewrite the messages it inspected (e.g. PII redaction) and let the
  // (possibly transformed) messages flow downstream instead of just passing/denying
  case class GuardrailTransform(messages: Seq[ChatMessage]) extends GuardrailResult
}

trait Guardrail {
  def isBefore: Boolean
  def isAfter: Boolean
  def manyMessages: Boolean
  // whether the texts it rewrites get back values that were taken out of the prompt: they are for the caller, a memory does
  // not keep them
  def putsBack(config: JsObject): Boolean = false
  def pass(messages: Seq[ChatMessage], config: JsObject, provider: Option[AiProvider], chatClient: Option[ChatClient], attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[GuardrailResult]
}

class ChatClientWithGuardrailsValidation(originalProvider: AiProvider, val chatClient: ChatClient) extends DecoratorChatClient {

  private def deniedResponse(msg: String): ChatResponse = ChatResponse(
    Seq(ChatGeneration(ChatMessage.output(role = "assistant", content = msg, prefix = None, raw = Json.obj()))),
    ChatResponseMetadata.empty,
    Json.obj(),
  )

  // the text a text completion comes before (`suffix`): the providers read it in the body, not in the prompt
  private def suffixOf(kind: ChatCallKind, body: JsValue): Option[String] = kind match {
    case ChatCallKind.Completion => body.select("suffix").asOpt[String].filter(_.nonEmpty)
    case _ => None
  }

  // resolves the Before phase: Left = short-circuit result to render (deny/error),
  // Right = the effective prompt and body to forward (original on pass, rewritten on transform)
  private def resolveBefore(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[GuardrailResult, (ChatPrompt, JsValue)]] = {
    val suffix = suffixOf(kind, originalBody)
    // judged as one more message of the caller, the last one
    val messages = originalPrompt.messages ++ suffix.map(s => ChatMessage.userStrInput(s))
    originalProvider.guardrails.call(GuardrailsCallPhase.Before, messages, originalProvider, chatClient, attrs).map {
      case GuardrailResult.GuardrailPass => Right((originalPrompt, originalBody))
      case GuardrailResult.GuardrailTransform(newMessages) =>
        val inputs = newMessages.collect { case i: InputChatMessage => i }
        if (suffix.isEmpty) Right((originalPrompt.copy(messages = inputs), originalBody))
        // which one is the suffix can not be told anymore
        else if (inputs.size != messages.size) Left(GuardrailResult.GuardrailError("the prompt and its suffix can not be told apart once rewritten"))
        else Right((originalPrompt.copy(messages = inputs.init), originalBody.asObject ++ Json.obj("suffix" -> inputs.last.content)))
      case other => Left(other)
    }
  }

  // what the caller gets when the guardrails do not let the prompt or the answer go through
  private def refused(result: GuardrailResult, phase: String): Either[JsValue, ChatResponse] = result match {
    case GuardrailResult.GuardrailDenied(msg) if originalProvider.guardrailsFailOnDeny => Left(Json.obj("error" -> "guardrail_denied", "error_description" -> msg, "phase" -> phase))
    case GuardrailResult.GuardrailDenied(msg) => Right(deniedResponse(msg))
    case GuardrailResult.GuardrailError(err) => Left(Json.obj("error" -> "bad_request", "error_description" -> err, "phase" -> phase))
    case _ => Left(Json.obj("error" -> "bad_request", "error_description" -> "unexpected guardrail result", "phase" -> phase))
  }

  // runs the After phase on the messages of an answer: `send` makes the answer of the messages as the guardrails leave them
  // (re-inflated placeholders...), `deny` the one of a refusal
  private def judge[T](messages: Seq[OutputChatMessage], attrs: TypedMap)(send: Seq[OutputChatMessage] => T)(deny: ChatResponse => T)(using ec: ExecutionContext, env: Env): Future[JudgedAnswer[T]] = {
    originalProvider.guardrails.callAndKeep(GuardrailsCallPhase.After, messages, originalProvider, chatClient, attrs).map {
      case (GuardrailResult.GuardrailPass, _) => JudgedAnswer(Right(send(messages)))
      case (GuardrailResult.GuardrailTransform(newMessages), kept) =>
        val outputs = newMessages.collect { case o: OutputChatMessage => o }
        // size mismatch: skip re-inflation rather than drop generations
        JudgedAnswer(Right(send(if (outputs.size == messages.size) outputs else messages)), Some(kept).filter(_ != messages))
      case (refusal, _) =>
        val answer = refused(refusal, "after")
        JudgedAnswer(answer.map(deny), Some(answer.toOption.toSeq.flatMap(_.generations.map(_.message))))
    }
  }

  private def judgeAnswer(response: ChatResponse, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[JudgedAnswer[ChatResponse]] =
    judge(response.generations.map(_.message), attrs)(messages => response.copy(generations = response.generations.zip(messages).map { case (g, m) => g.copy(message = m) }))(identity)

  // a streamed answer is judged as a blocking one, once it is whole, then sent chunk by chunk as it came
  private def judgeStream(source: Source[ChatResponseChunk, ?], model: String, attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[JudgedAnswer[Source[ChatResponseChunk, ?]]] = {
    given Materializer = env.otoroshiMaterializer
    source.runWith(Sink.seq).transformWith {
      // nothing judged what came before the failure
      case Failure(e) => JudgedAnswer[Source[ChatResponseChunk, ?]](Left(FirstTokenWatch.errorOf(e)), Some(Seq.empty)).vfuture
      case Success(chunks) =>
        val answers = chunks.flatMap(_.choices).groupBy(_.index).toSeq.sortBy(_._1).map { case (index, choices) =>
          val answer = new ResponsesStreamAccumulator()
          answer.accumulate(ChatResponseChunk("", 0L, model, choices))
          (index, OutputChatMessage("assistant", answer.wholeText, None, Json.obj("message" -> answer.chatMessage)))
        }
        judge[Source[ChatResponseChunk, ?]](answers.map(_._2), attrs) { messages =>
          val rewritten = answers.zip(messages).collect { case ((index, before), after) if after.content != before.content => index -> after.content }.toMap
          Source(withTexts(chunks, rewritten))
        } { denial =>
          // what the answer consumed was consumed
          val consumed = chunks.map(_.copy(choices = Seq.empty)).filter(c => c.usage.isDefined || c.costs.isDefined || c.impacts.isDefined || c.budget.isDefined)
          denial.toSource(model).concat(Source(consumed))
        }
    }
  }

  // the new text of a choice goes out in one piece, where its text started
  private def withTexts(chunks: Seq[ChatResponseChunk], texts: Map[Long, String]): Seq[ChatResponseChunk] = {
    val sent = scala.collection.mutable.Set.empty[Long]
    chunks.map { chunk =>
      chunk.copy(choices = chunk.choices.map { choice =>
        if (!texts.contains(choice.index) || choice.delta.content.forall(_.isEmpty)) choice
        else choice.copy(delta = choice.delta.copy(content = if (sent.add(choice.index)) texts.get(choice.index) else None))
      })
    }
  }

  override def invoke(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, ChatResponse]] = {
    resolveBefore(kind, originalPrompt, attrs, originalBody).flatMap {
      case Left(result) => refused(result, "before").vfuture
      case Right((effectivePrompt, effectiveBody)) => chatClient match {
        // a refused answer is not remembered
        case memory: ChatClientWithPersistentMemory => memory.invokeJudged(kind, effectivePrompt, attrs, effectiveBody)(r => judgeAnswer(r, attrs))
        case client => client.invoke(kind, effectivePrompt, attrs, effectiveBody).flatMap {
          case Left(err) => Left(err).vfuture
          case Right(r) => judgeAnswer(r, attrs).map(_.sent)
        }
      }
    }
  }

  override def invokeStream(kind: ChatCallKind, originalPrompt: ChatPrompt, attrs: TypedMap, originalBody: JsValue)(using ec: ExecutionContext, env: Env): Future[Either[JsValue, Source[ChatResponseChunk, ?]]] = {
    val model = originalBody.select("model").asOpt[String].getOrElse("model")
    val judged = originalProvider.guardrails.judges(GuardrailsCallPhase.After, attrs)
    val mode = originalProvider.guardrailsStream
    if (judged && mode == GuardrailsStream.Refuse) {
      return Left(Json.obj("error" -> "bad_request", "error_description" -> "the answers of this provider are judged by guardrails before they are sent, they can not be streamed", "phase" -> "before")).vfuture
    }
    if (judged && mode == GuardrailsStream.Skip) GuardrailsStream.warnSkipped(originalProvider)
    resolveBefore(kind, originalPrompt, attrs, originalBody).flatMap {
      case Left(result) => refused(result, "before").map(_.toSource(model)).vfuture
      case Right((effectivePrompt, effectiveBody)) if judged && mode != GuardrailsStream.Skip => chatClient match {
        case memory: ChatClientWithPersistentMemory => memory.invokeStreamJudged(kind, effectivePrompt, attrs, effectiveBody)(source => judgeStream(source, model, attrs))
        case client => client.invokeStream(kind, effectivePrompt, attrs, effectiveBody).flatMap {
          case Left(err) => Left(err).vfuture
          case Right(source) => judgeStream(source, model, attrs).map(_.sent)
        }
      }
      case Right((effectivePrompt, effectiveBody)) => chatClient.invokeStream(kind, effectivePrompt, attrs, effectiveBody)
    }
  }
}
