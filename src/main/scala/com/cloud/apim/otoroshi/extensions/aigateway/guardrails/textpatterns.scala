package com.cloud.apim.otoroshi.extensions.aigateway.guardrails

import com.github.blemale.scaffeine.Scaffeine

import java.util.regex.Pattern
import scala.util.Try

/**
 * The `allow` and `deny` patterns of the regex guardrail and of the prompt validators. `.` is any character, new lines
 * included.
 *  - an `allow` pattern describes the whole message
 *  - a `deny` pattern is looked for anywhere in the message. One that accepts an empty text (`\s*`) would be found in
 *    every message: it describes the whole message too
 */
object TextPatterns {

  private val patterns = Scaffeine().maximumSize(5000).build[String, TextPattern]()

  private def of(pattern: String): TextPattern = patterns.get(pattern, new TextPattern(_))

  /** `texts`: the texts of one message, one for each of its parts */
  def accepts(texts: Seq[String], allow: Seq[String], deny: Seq[String]): Boolean = {
    val whole = texts.mkString(". ")
    // the parts are also read as one text: this is how they are given to a model
    val readings = if (texts.size > 1) Seq(whole, texts.mkString) else Seq(whole)
    val denied = deny.exists(dn => readings.exists(of(dn).isFoundIn))
    val allowed = allow.isEmpty || allow.exists(al => of(al).describes(whole))
    !denied && allowed
  }
}

class TextPattern(source: String) {

  private val whole: Pattern = Pattern.compile(source, Pattern.DOTALL)
  private val acceptsEmpty: Boolean = whole.matcher("").matches()

  // the alternatives of the pattern, and if one that starts with `.*` it is enough to try it from the first character:
  // trying the next ones finds nothing more, and takes a time that grows with the square of the size of the text
  private lazy val alternatives: Seq[(Pattern, Boolean)] = Try {
    val flags = TextPattern.leadingFlags.findFirstIn(source).getOrElse("")
    val body = source.substring(flags.length)
    if (flags.contains("x") || TextPattern.tied.findFirstIn(body).isDefined) Seq((whole, false))
    else TextPattern.branches(body).map(branch => (Pattern.compile(flags + branch, Pattern.DOTALL), TextPattern.leadingAny.findFirstIn(branch).isDefined))
  }.getOrElse(Seq((whole, false)))

  def describes(text: String): Boolean = whole.matcher(text).matches()

  def isFoundIn(text: String): Boolean = if (acceptsEmpty) describes(text) else alternatives.exists {
    case (pattern, fromStart) =>
      val matcher = pattern.matcher(text)
      if (fromStart) matcher.lookingAt() else matcher.find()
  }
}

object TextPattern {

  private val leadingFlags = "^(?:\\(\\?[a-zA-Z]+\\))+".r
  private val leadingAny = "^(?:\\.|\\[\\\\s\\\\S\\]|\\[\\\\S\\\\s\\])[*+](?!\\+)".r
  // references to a group and flags set on the way: the alternatives can not be read one without the others
  private val tied = "\\\\[1-9k]|\\(\\?[a-zA-Z-]+\\)".r

  // the `(`, `)` and `|` of a pattern that are not characters to find, with the number of groups open after them
  private def structure(pattern: String): Seq[(Int, Char, Int)] = {
    val found = Seq.newBuilder[(Int, Char, Int)]
    var (i, depth, classes) = (0, 0, 0)
    while (i < pattern.length) {
      pattern.charAt(i) match {
        case '\\' if pattern.startsWith("\\Q", i) =>
          val end = pattern.indexOf("\\E", i + 2)
          i = if (end < 0) pattern.length else end + 1
        case '\\' => i += 1
        case '[' => classes += 1
        case ']' if classes > 0 => classes -= 1
        case c @ ('(' | ')' | '|') if classes == 0 =>
          if (c == '(') depth += 1 else if (c == ')') depth -= 1
          found += ((i, c, depth))
        case _ =>
      }
      i += 1
    }
    found.result()
  }

  // `(a|b)|c` is `a`, `b` and `c`
  private def branches(pattern: String): Seq[String] = {
    val marks = structure(pattern)
    val cuts = marks.collect { case (i, '|', 0) => i }
    if (cuts.nonEmpty) {
      (-1 +: cuts).zip(cuts :+ pattern.length).flatMap { case (from, to) => branches(pattern.substring(from + 1, to)) }
    } else if (pattern.startsWith("(") && marks.collectFirst { case (i, ')', 0) => i }.contains(pattern.length - 1)) {
      if (pattern.startsWith("(?:")) branches(pattern.substring(3, pattern.length - 1))
      else if (pattern.startsWith("(?")) Seq(pattern)
      else branches(pattern.substring(1, pattern.length - 1))
    } else {
      Seq(pattern)
    }
  }
}
