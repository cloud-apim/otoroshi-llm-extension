package com.cloud.apim.otoroshi.extensions.aigateway.guardrails

import ai.djl.huggingface.tokenizers.{Encoding, HuggingFaceTokenizer}
import ai.djl.huggingface.tokenizers.jni.CharSpan
import ai.onnxruntime.{OnnxTensor, OrtEnvironment, OrtSession}
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.{Guardrail, GuardrailResult}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatClient, ChatMessage, InputChatMessage, OutputChatMessage}
import io.netty.util.NetUtil
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.{JsObject, Json}
import play.api.libs.typedmap.TypedKey

import java.nio.LongBuffer
import java.nio.charset.StandardCharsets
import java.util.regex.Pattern
import scala.compiletime.uninitialized
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future}

// a detected PII span, with char offsets relative to the text it was detected in
case class PiiSpan(entity: String, start: Int, end: Int, score: Float)

// allocates stable placeholders (e.g. [GIVEN_NAME_1]) for redacted values. Stable means the same value
// always maps to the same placeholder, which keeps redactions consistent across messages / turns.
class PlaceholderAllocator {
  private val counters = mutable.Map.empty[String, Int]
  private val byValue = mutable.LinkedHashMap.empty[(String, String), String]
  private val placeholderToValue = mutable.LinkedHashMap.empty[String, String]

  def placeholderFor(entity: String, value: String): String = {
    val key = (entity, value.trim.toLowerCase)
    byValue.get(key) match {
      case Some(ph) => ph
      case None =>
        val n = counters.getOrElse(entity, 0) + 1
        counters(entity) = n
        val ph = s"[${entity}_${n}]"
        byValue(key) = ph
        placeholderToValue(ph) = value
        ph
    }
  }

  def mapping: Map[String, String] = placeholderToValue.toMap
}

// The Rampart inference engine: ONNX token-classification model + deterministic recognizers + redaction.
// Loaded once and reused (the ONNX session and tokenizer are heavy and thread-safe for inference).
class RampartEngine(onnxModelBytes: Array[Byte], tokenizerJsonPath: java.nio.file.Path, configJsonString: String) {

  private val ortEnv: OrtEnvironment = OrtEnvironment.getEnvironment
  private val session: OrtSession = ortEnv.createSession(onnxModelBytes, new OrtSession.SessionOptions())
  private val inputNames: java.util.Set[String] = session.getInputNames
  private val tokenizer: HuggingFaceTokenizer = HuggingFaceTokenizer.newInstance(tokenizerJsonPath)
  private val id2label: Array[String] = {
    val cfg = Json.parse(configJsonString).as[JsObject]
    val map = (cfg \ "id2label").as[JsObject]
    val arr = new Array[String](map.keys.size)
    map.fields.foreach { case (k, v) => arr(k.toInt) = v.as[String] }
    arr
  }

  // ---- detection -----------------------------------------------------------

  // all PII spans in a piece of text: deterministic recognizers (high precision) unioned with the model,
  // deterministic taking precedence on overlap. Only entities in `enabled` are returned.
  def detectAll(text: String, minScore: Float, enabled: Set[String]): Seq[PiiSpan] = {
    if (text == null || text.isEmpty) Seq.empty
    else {
      val det = deterministicDetect(text).filter(s => enabled.contains(s.entity))
      val mdl = modelDetect(text, minScore, enabled)
      RampartEngine.resolveOverlaps(text, det, mdl)
    }
  }

  /** only the deterministic recognizers (email, url, ip, ssn, credit card): no model inference, orders of
    * magnitude cheaper. Meant for high volume paths like data exporters, where running the model on every
    * event is not affordable. */
  def detectDeterministic(text: String, enabled: Set[String]): Seq[PiiSpan] = {
    if (text == null || text.isEmpty) Seq.empty
    else RampartEngine.resolveOverlaps(text, deterministicDetect(text).filter(s => enabled.contains(s.entity)), Seq.empty)
  }

  private def deterministicDetect(text: String): Seq[PiiSpan] = {
    val out = mutable.ListBuffer.empty[PiiSpan]
    RampartEngine.simplePatterns.foreach { case (entity, rx) =>
      val m = rx.matcher(text)
      while (m.find()) out += PiiSpan(entity, m.start(), m.end(), 1f)
    }
    RampartEngine.ipv6Addresses(text).foreach { case (start, end) => out += PiiSpan("IP_ADDRESS", start, end, 1f) }
    RampartEngine.cardNumbers(text).foreach { case (start, end) => out += PiiSpan("CREDIT_CARD", start, end, 1f) }
    out.toList
  }

  private def modelDetect(text: String, minScore: Float, enabled: Set[String]): Seq[PiiSpan] = {
    RampartEngine.chunk(text, RampartEngine.MaxChars, RampartEngine.OverlapChars).flatMap { case (offset, chunkText) =>
      detectChunk(chunkText, minScore, enabled).map(s => s.copy(start = s.start + offset, end = s.end + offset))
    }
  }

  // a chunk that holds more tokens than the model reads (json, tables, punctuation: up to one token per character) is
  // read in smaller ones
  private def detectChunk(text: String, minScore: Float, enabled: Set[String]): Seq[PiiSpan] = {
    val enc = tokenizer.encode(text)
    // the tokenizer cuts what it gives at its own limit: a full encoding may be one that was cut
    if (enc.getIds.length >= RampartEngine.MaxTokens && text.length > RampartEngine.MinChunkChars) {
      val overlap = math.min(RampartEngine.OverlapChars, text.length / 8)
      RampartEngine.chunk(text, text.length / 2 + overlap, overlap).flatMap { case (offset, part) =>
        detectChunk(part, minScore, enabled).map(s => s.copy(start = s.start + offset, end = s.end + offset))
      }
    } else {
      // the tokenizer counts characters, a java string counts an emoji as two
      val size = text.codePointCount(0, text.length)
      def charOffset(offset: Int): Int = if (size == text.length) offset else text.offsetByCodePoints(0, math.min(offset, size))
      detectTokens(enc, minScore, enabled).map(s => s.copy(start = charOffset(s.start), end = charOffset(s.end)))
    }
  }

  private def detectTokens(enc: Encoding, minScore: Float, enabled: Set[String]): Seq[PiiSpan] = {
    val ids = enc.getIds.take(RampartEngine.MaxTokens)
    val mask = enc.getAttentionMask.take(RampartEngine.MaxTokens)
    val types = enc.getTypeIds.take(RampartEngine.MaxTokens)
    val spans = enc.getCharTokenSpans
    val seq = ids.length
    val shape = Array(1L, seq.toLong)
    val inputs = new java.util.HashMap[String, OnnxTensor]()
    val t1 = OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(ids), shape)
    val t2 = OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(mask), shape)
    inputs.put("input_ids", t1)
    inputs.put("attention_mask", t2)
    val t3 = if (inputNames.contains("token_type_ids")) {
      val t = OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(types), shape)
      inputs.put("token_type_ids", t)
      t
    } else null
    val result = session.run(inputs)
    try {
      val logits = result.get(0).getValue.asInstanceOf[Array[Array[Array[Float]]]](0) // [seq][numLabels]
      decodeBio(logits, spans, minScore, enabled, seq)
    } finally {
      t1.close(); t2.close(); if (t3 != null) t3.close(); result.close()
    }
  }

  // merges consecutive B-/I- tokens of the same entity into char spans, applying the recall-biased floor
  private def decodeBio(logits: Array[Array[Float]], spans: Array[CharSpan], minScore: Float, enabled: Set[String], seq: Int): Seq[PiiSpan] = {
    val out = mutable.ListBuffer.empty[PiiSpan]
    var curEntity: String = null
    var curStart = -1
    var curEnd = -1
    var curScore = 1f
    def flush(): Unit = {
      if (curEntity != null) { out += PiiSpan(curEntity, curStart, curEnd, curScore); curEntity = null }
    }
    val n = math.min(seq, math.min(logits.length, spans.length))
    var i = 0
    while (i < n) {
      val (arg, p) = RampartEngine.softmaxArgmax(logits(i))
      val label = id2label(arg)
      val span = spans(i)
      if (label != "O" && p >= minScore && span != null && enabled.contains(label.substring(2))) {
        val entity = label.substring(2)
        val isB = label.charAt(0) == 'B'
        if (curEntity == entity && !isB && span.getStart >= curEnd) {
          curEnd = span.getEnd
          curScore = math.min(curScore, p)
        } else {
          flush()
          curEntity = entity; curStart = span.getStart; curEnd = span.getEnd; curScore = p
        }
      } else {
        flush()
      }
      i += 1
    }
    flush()
    out.toList
  }

  // ---- redaction -----------------------------------------------------------

  // rewrites `text`, replacing each detected span with its stable placeholder (left-to-right, reading offsets
  // from the original text so they stay valid). The allocator is shared across messages for cross-message stability.
  def redactText(text: String, spans: Seq[PiiSpan], alloc: PlaceholderAllocator): String = {
    if (spans.isEmpty) text
    else {
      val sorted = spans.sortBy(_.start)
      val sb = new StringBuilder()
      var cursor = 0
      sorted.foreach { s =>
        if (s.start >= cursor && s.end <= text.length && s.start < s.end) {
          sb.append(text.substring(cursor, s.start))
          sb.append(alloc.placeholderFor(s.entity, text.substring(s.start, s.end)))
          cursor = s.end
        }
      }
      sb.append(text.substring(cursor))
      sb.toString
    }
  }
}

object RampartEngine {

  val MaxTokens: Int = 512   // what the model reads at once
  val MaxChars: Int = 800    // ~< 512 tokens for Latin scripts, detectChunk cuts the denser ones again
  val OverlapChars: Int = 64 // two chunks share their limit, so that a value is seen whole by one of them
  private val MinChunkChars: Int = 32

  // deterministic, high-precision recognizers for structured identifiers the model does not label by itself
  private val simplePatterns: Seq[(String, Pattern)] = Seq(
    "EMAIL" -> Pattern.compile("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}"""),
    "URL" -> Pattern.compile("""(?:https?://|www\.)[^\s"'<>)\]}]+""", Pattern.CASE_INSENSITIVE), // stop at quotes/brackets to stay safe on raw JSON bodies
    "IP_ADDRESS" -> Pattern.compile("""\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)\b"""),
    "SSN" -> Pattern.compile("""\b\d{3}-\d{2}-\d{4}\b""")
  )
  private val ccCandidate: Pattern = Pattern.compile("""\b(?:\d[ -]?){13,19}\b""")
  private val ipv6Candidate: Pattern = Pattern.compile("""[0-9A-Fa-f:.]{3,}""")

  // the lengths of the numbers of the card networks, by prefix
  private def knownCard(digits: String): Boolean = {
    def prefix(size: Int): Int = digits.take(size).toInt
    val (two, three, four) = (prefix(2), prefix(3), prefix(4))
    val size = digits.length
    if (digits.charAt(0) == '4') size == 13 || size == 16 || size == 19                                     // Visa
    else if ((two >= 51 && two <= 55) || (four >= 2221 && four <= 2720)) size == 16                         // Mastercard
    else if (two == 34 || two == 37) size == 15                                                             // American Express
    else if (two == 36 || two == 38 || two == 39 || (three >= 300 && three <= 305)) size >= 14              // Diners Club
    else if (two == 35 || two == 60 || two == 62 || two == 64 || two == 65 || two == 81 || two == 82) size >= 16 // JCB, Discover, UnionPay, RuPay
    else if (two == 50 || (two >= 56 && two <= 69)) size >= 13                                              // Maestro
    else false
  }

  /** The card numbers of a text, as (start, end). A number is written in one piece or in groups separated by a space or a
    * dash, and other numbers (an expiry date, a security code, an amount) can be written the same way next to it: when
    * the whole run of digits is not a card number, the ones that begin and end with a group of the run are looked for. */
  def cardNumbers(text: String): Seq[(Int, Int)] = {
    val out = mutable.ListBuffer.empty[(Int, Int)]
    val m = ccCandidate.matcher(text)
    while (m.find()) {
      if (luhnValid(m.group())) out += ((m.start(), text.lastIndexWhere(isDigit, m.end() - 1) + 1))
    }
    digitRuns(text).foreach { groups =>
      var first = 0
      while (first < groups.size) {
        var last = first
        var size = groups(first)._2 - groups(first)._1
        val ends = mutable.ListBuffer.empty[Int]
        // only the last group of a card number can be a short one
        var more = size >= 4
        while (more) {
          if (size >= 13 && size <= 19) ends += last
          more = last + 1 < groups.size && size < 19 && groups(last)._2 - groups(last)._1 >= 4
          if (more) { last += 1; size += groups(last)._2 - groups(last)._1 }
        }
        ends.reverseIterator.find { end =>
          val digits = text.substring(groups(first)._1, groups(end)._2).filter(isDigit)
          luhnValid(digits) && knownCard(digits)
        } match {
          case Some(end) => out += ((groups(first)._1, groups(end)._2)); first = end + 1
          case None      => first += 1
        }
      }
    }
    out.toList
  }

  // the runs of digits of a text, each one as the (start, end) of its groups, separated by one space or one dash
  private def digitRuns(text: String): Seq[IndexedSeq[(Int, Int)]] = {
    val runs = mutable.ListBuffer.empty[IndexedSeq[(Int, Int)]]
    var run = Vector.empty[(Int, Int)]
    def close(): Unit = { if (run.nonEmpty) runs += run; run = Vector.empty }
    var i = 0
    while (i < text.length) {
      if (isDigit(text.charAt(i))) {
        val start = i
        while (i < text.length && isDigit(text.charAt(i))) i += 1
        // digits stuck to letters are a part of an identifier
        val stuck = (start > 0 && isWord(text.charAt(start - 1))) || (i < text.length && isWord(text.charAt(i)))
        if (stuck) close()
        else {
          val follows = run.nonEmpty && run.last._2 == start - 1 && (text.charAt(start - 1) == ' ' || text.charAt(start - 1) == '-')
          if (!follows) close()
          run = run :+ ((start, i))
        }
      } else i += 1
    }
    close()
    runs.toList
  }

  private def isDigit(c: Char): Boolean = c >= '0' && c <= '9'
  private def isWord(c: Char): Boolean = c == '_' || Character.isLetterOrDigit(c)

  /** The IPv6 addresses of a text, as (start, end): everything made of hexadecimal digits and colons that reads as one. */
  def ipv6Addresses(text: String): Seq[(Int, Int)] = {
    val out = mutable.ListBuffer.empty[(Int, Int)]
    val m = ipv6Candidate.matcher(text)
    while (m.find()) {
      var start = m.start()
      var end = m.end()
      // the punctuation around the address: `ip:2001:db8::1`, `... is 2001:db8::1.`, `2001:db8::1: down`
      while (start < end && (text.charAt(start) == '.' || (text.charAt(start) == ':' && !text.startsWith("::", start)))) start += 1
      while (end > start && (text.charAt(end - 1) == '.' || (text.charAt(end - 1) == ':' && !text.startsWith("::", end - 2)))) end -= 1
      val alone = (start == 0 || !isWord(text.charAt(start - 1))) && (end == text.length || !isWord(text.charAt(end)))
      // `a::b` is a valid address and also how some languages write a name: an address has a digit
      if (alone && end - start <= 45) {
        val candidate = text.substring(start, end)
        if (candidate.count(_ == ':') >= 2 && candidate.exists(isDigit) && NetUtil.isValidIpV6Address(candidate)) out += ((start, end))
      }
    }
    out.toList
  }

  /** The spans to act on, without overlap and without losing anything of what was found. The recognizers win over the
    * model: what the model marked around one of their findings is kept as a span of its own. */
  def resolveOverlaps(text: String, deterministic: Seq[PiiSpan], model: Seq[PiiSpan]): Seq[PiiSpan] = {
    // spans that overlap become one, named after the longest
    def merged(spans: Seq[PiiSpan]): Seq[PiiSpan] = {
      val kept = mutable.ListBuffer.empty[PiiSpan]
      var longest = 0
      spans.filter(s => s.start < s.end).sortBy(s => (s.start, -(s.end - s.start))).foreach { s =>
        kept.lastOption match {
          case Some(last) if s.start < last.end =>
            val length = s.end - s.start
            val entity = if (length > longest) s.entity else last.entity
            longest = math.max(longest, length)
            kept(kept.size - 1) = PiiSpan(entity, last.start, math.max(last.end, s.end), math.min(last.score, s.score))
          case _ =>
            longest = s.end - s.start
            kept += s
        }
      }
      kept.toList
    }
    val first = merged(deterministic)
    // the parts of a span that no recognizer covers, without the spaces and the punctuation left at the cuts
    def uncovered(s: PiiSpan): Seq[PiiSpan] = {
      val over = first.filter(d => d.start < s.end && s.start < d.end)
      if (over.isEmpty) Seq(s)
      else {
        val starts = s.start +: over.map(_.end)
        val ends = over.map(_.start) :+ s.end
        starts.zip(ends).flatMap { case (from, to) =>
          var (start, end) = (from, to)
          while (start < end && !Character.isLetterOrDigit(text.charAt(start))) start += 1
          while (end > start && !Character.isLetterOrDigit(text.charAt(end - 1))) end -= 1
          if (start < end) Some(s.copy(start = start, end = end)) else None
        }
      }
    }
    (first ++ merged(model).flatMap(uncovered)).sortBy(_.start)
  }

  def luhnValid(s: String): Boolean = {
    val d = s.filter(_.isDigit)
    if (d.length < 13 || d.length > 19) false
    else {
      var sum = 0
      var alt = false
      var i = d.length - 1
      while (i >= 0) {
        var n = d.charAt(i) - '0'
        if (alt) { n *= 2; if (n > 9) n -= 9 }
        sum += n
        alt = !alt
        i -= 1
      }
      sum % 10 == 0
    }
  }

  // softmax probability of the argmax label = exp(0) / sum(exp(x - max)) = 1 / sum(exp(x - max))
  def softmaxArgmax(row: Array[Float]): (Int, Float) = {
    var max = Float.NegativeInfinity
    var arg = 0
    var i = 0
    while (i < row.length) { if (row(i) > max) { max = row(i); arg = i }; i += 1 }
    var sum = 0.0
    i = 0
    while (i < row.length) { sum += math.exp(row(i) - max); i += 1 }
    (arg, (1.0 / sum).toFloat)
  }

  // splits text into windows of at most `maxChars`, breaking on whitespace to avoid splitting a token. A window begins up
  // to `overlap` characters before the end of the previous one
  def chunk(text: String, maxChars: Int, overlap: Int = 0): Seq[(Int, String)] = {
    if (text.length <= maxChars) Seq((0, text))
    else {
      // never between the two halves of an emoji
      def whole(i: Int): Int = if (i > 0 && i < text.length && Character.isLowSurrogate(text.charAt(i)) && Character.isHighSurrogate(text.charAt(i - 1))) i - 1 else i
      val buf = mutable.ListBuffer.empty[(Int, String)]
      var start = 0
      while (start < text.length) {
        var end = math.min(start + maxChars, text.length)
        if (end < text.length) {
          var ws = end
          while (ws > start + 1 && !text.charAt(ws - 1).isWhitespace) ws -= 1
          end = if (ws > start + 1) ws else math.max(whole(end), start + 1)
        }
        buf += ((start, text.substring(start, end)))
        start = if (end == text.length || overlap <= 0) end else {
          val back = math.max(end - overlap, start + 1)
          var ws = back
          while (ws < end && !text.charAt(ws).isWhitespace) ws += 1
          if (ws + 1 < end) ws + 1 else math.max(whole(back), start + 1)
        }
      }
      buf.toList
    }
  }

  private def resourceBytes(path: String)(using env: Env): Array[Byte] = {
    val is = env.environment.resourceAsStream(path).getOrElse(throw new RuntimeException(s"rampart: resource not found '$path'"))
    try {
      val buffer = new java.io.ByteArrayOutputStream()
      val data = new Array[Byte](16384)
      var n = is.read(data)
      while (n != -1) { buffer.write(data, 0, n); n = is.read(data) }
      buffer.toByteArray
    } finally is.close()
  }

  // the DJL tokenizer loads from a filesystem path, so extract the bundled tokenizer.json to a temp file once
  private def resourceToTemp(path: String)(using env: Env): java.nio.file.Path = {
    val tmp = java.nio.file.Files.createTempFile("rampart-tokenizer-", ".json")
    java.nio.file.Files.write(tmp, resourceBytes(path))
    tmp.toFile.deleteOnExit()
    tmp
  }

  @volatile private var _instance: RampartEngine = uninitialized

  def get(using env: Env): RampartEngine = {
    val ref = _instance
    if (ref != null) ref
    else synchronized {
      if (_instance == null) {
        val base = "cloudapim/extensions/ai/models/rampart"
        _instance = new RampartEngine(
          resourceBytes(s"$base/model_q4.onnx"),
          resourceToTemp(s"$base/tokenizer.json"),
          new String(resourceBytes(s"$base/config.json"), StandardCharsets.UTF_8)
        )
      }
      _instance
    }
  }

  // builds an engine straight from files on disk (used by tests, no otoroshi Env required)
  def fromPaths(onnx: java.nio.file.Path, tokenizer: java.nio.file.Path, config: java.nio.file.Path): RampartEngine =
    new RampartEngine(
      java.nio.file.Files.readAllBytes(onnx),
      tokenizer,
      new String(java.nio.file.Files.readAllBytes(config), StandardCharsets.UTF_8)
    )
}

object RampartPiiGuardrail {
  // entities redacted by default (the model's "redact by default" set + the deterministic structured ones).
  // CITY / STATE / ZIP_CODE are intentionally kept (coarse geo markers).
  val defaultEntities: Set[String] = Set(
    "GIVEN_NAME", "SURNAME", "PHONE", "TAX_ID", "BANK_ACCOUNT", "ROUTING_NUMBER",
    "GOVERNMENT_ID", "PASSPORT", "DRIVERS_LICENSE", "BUILDING_NUMBER", "STREET_NAME",
    "SECONDARY_ADDRESS", "EMAIL", "URL", "SSN", "CREDIT_CARD", "IP_ADDRESS"
  )
  // mapping placeholder -> original value, stored in attrs by the Before phase for After re-inflation
  val mappingKey: TypedKey[Map[String, String]] = TypedKey[Map[String, String]]("cloud-apim.ai-gateway.rampart.mapping")
  private val logger = play.api.Logger("cloud-apim-rampart-guardrail")
}

// Local, fast, deterministic PII guardrail backed by the Rampart ONNX model. Depending on `action` it can
// redact (rewrite the prompt with stable placeholders), block (deny when PII is found), or flag (log only).
// With `reinflate=true` and the After phase enabled, placeholders are restored in the response.
class RampartPiiGuardrail extends Guardrail {

  override def isBefore: Boolean = true
  override def isAfter: Boolean = true
  override def manyMessages: Boolean = true // sees the whole conversation at once -> stable placeholders across turns
  // it only rewrites an answer to re-inflate it, then
  override def putsBack(config: JsObject): Boolean = config.select("reinflate").asOpt[Boolean].getOrElse(false)

  override def pass(messages: Seq[ChatMessage], config: JsObject, provider: Option[AiProvider], chatClient: Option[ChatClient], attrs: TypedMap)(using ec: ExecutionContext, env: Env): Future[GuardrailResult] = {
    val action = config.select("action").asOpt[String].getOrElse("redact").toLowerCase.trim
    val minScore = config.select("min_score").asOpt[Double].orElse(config.select("min_score").asOpt[String].map(_.toDouble)).getOrElse(0.4).toFloat
    val entities = config.select("entities").asOpt[Seq[String]].map(_.toSet).getOrElse(RampartPiiGuardrail.defaultEntities)
    val reinflate = config.select("reinflate").asOpt[Boolean].getOrElse(false)

    val isAfterPhase = messages.nonEmpty && messages.forall(_.isInstanceOf[OutputChatMessage])
    val engine = RampartEngine.get

    if (isAfterPhase && reinflate) {
      attrs.get(RampartPiiGuardrail.mappingKey) match {
        case Some(mapping) if mapping.nonEmpty =>
          val nm = messages.map {
            case o: OutputChatMessage => o.transformContent(t => reinflateText(t, mapping))
            case m => m
          }
          if (nm == messages) GuardrailResult.GuardrailPass.vfuture
          else GuardrailResult.GuardrailTransform(nm).vfuture
        case _ => GuardrailResult.GuardrailPass.vfuture
      }
    } else {
      applyAction(messages, engine, action, minScore, entities, attrs, store = !isAfterPhase).vfuture
    }
  }

  private def applyAction(messages: Seq[ChatMessage], engine: RampartEngine, action: String, minScore: Float, entities: Set[String], attrs: TypedMap, store: Boolean)(using env: Env): GuardrailResult = {
    action match {
      case "block" =>
        if (messages.exists(m => engine.detectAll(m.wholeTextContent, minScore, entities).nonEmpty)) {
          GuardrailResult.GuardrailDenied("request blocked: personal information detected")
        } else {
          GuardrailResult.GuardrailPass
        }
      case "flag" =>
        if (messages.exists(m => engine.detectAll(m.wholeTextContent, minScore, entities).nonEmpty)) {
          RampartPiiGuardrail.logger.info("[rampart] personal information detected in messages")
        }
        GuardrailResult.GuardrailPass
      case _ => // redact
        val alloc = new PlaceholderAllocator()
        val nm = messages.map {
          case i: InputChatMessage => i.transformContent(t => engine.redactText(t, engine.detectAll(t, minScore, entities), alloc))
          case o: OutputChatMessage => o.transformContent(t => engine.redactText(t, engine.detectAll(t, minScore, entities), alloc))
          case m => m
        }
        if (alloc.mapping.isEmpty) {
          GuardrailResult.GuardrailPass
        } else {
          if (store) attrs.put(RampartPiiGuardrail.mappingKey -> alloc.mapping)
          GuardrailResult.GuardrailTransform(nm)
        }
    }
  }

  private def reinflateText(text: String, mapping: Map[String, String]): String = {
    mapping.foldLeft(text) { case (acc, (placeholder, original)) => acc.replace(placeholder, original) }
  }
}
