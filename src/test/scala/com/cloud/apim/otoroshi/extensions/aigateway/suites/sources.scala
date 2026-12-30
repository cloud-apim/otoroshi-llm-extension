package com.cloud.apim.otoroshi.extensions.aigateway.suites

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*

// Rules on the sources of the extension that the compiler does not check. What runs in a gateway goes through a logger,
// that a level turns on and off, and the events name their caller through EventCaller.
class SourcesSuite extends munit.FunSuite {

  val root: Path = Paths.get("src/main/scala")

  lazy val sources: Seq[(String, String)] = {
    val files = Files.walk(root)
    try files.iterator().asScala.filter(_.toString.endsWith(".scala")).toList
      .map(f => root.relativize(f).toString -> Files.readString(f, StandardCharsets.UTF_8))
    finally files.close()
  }

  // the code alone, line by line: comments are blanked, and the texts too unless `texts` is true
  def code(source: String, texts: Boolean = false): String = {
    val out = new StringBuilder
    var i = 0
    def copy(until: Int, visible: Boolean): Unit = {
      source.substring(i, until).foreach(c => out.append(if (visible || c == '\n') c else ' '))
      i = until
    }
    def end(of: String, from: Int): Int = source.indexOf(of, from) match {
      case -1 => source.length
      case n => n + of.length
    }
    while (i < source.length) {
      if (source.startsWith("//", i)) copy(source.indexOf('\n', i) match { case -1 => source.length; case n => n }, visible = false)
      else if (source.startsWith("/*", i)) copy(end("*/", i + 2), visible = false)
      else if (source.startsWith("\"\"\"", i)) copy(end("\"\"\"", i + 3), visible = texts)
      else if (source.charAt(i) == '"') {
        var j = i + 1
        while (j < source.length && source.charAt(j) != '"' && source.charAt(j) != '\n') j += (if (source.charAt(j) == '\\') 2 else 1)
        copy(math.min(j + 1, source.length), visible = texts)
      }
      else if (source.startsWith("'\\", i)) copy(end("'", i + 3), visible = texts)
      else if (source.charAt(i) == '\'' && i + 2 < source.length && source.charAt(i + 2) == '\'') copy(i + 3, visible = texts)
      else copy(i + 1, visible = true)
    }
    out.toString
  }

  val prints = """\b(println|debugPrintln|printf)\b|\bSystem\s*\.\s*(out|err)\b""".r
  val wholeCallers = """"(user|apikey)"\s*->[^\n]*\bmap\(_\.json\)""".r

  def found(what: scala.util.matching.Regex, texts: Boolean): Seq[String] = for {
    (file, source) <- sources
    (line, idx) <- code(source, texts).linesIterator.toSeq.zipWithIndex
    if what.findFirstIn(line).isDefined
  } yield s"$file:${idx + 1}"

  test("comments and texts are told from the code") {
    val sample =
      """val a = "*/*" ; println(a)
        |// println(b)
        |val b = 'x' ; val quote = '"' ; b.debugPrintln
        |/* println(c)
        |   println(d) */
        |val c = "println(\"e\")" ; val d = '\'' ; System.out.write(1)
        |val e = s"${f("g")}" // println(e)
        |""".stripMargin
    val lines = code(sample).linesIterator.toSeq
    assertEquals(lines.size, 7)
    assertEquals(lines.zipWithIndex.filter(l => prints.findFirstIn(l._1).isDefined).map(_._2 + 1), Seq(1, 3, 6))
    assert(code(sample, texts = true).contains("println(\\\"e\\\")"))
  }

  test("nothing is printed on the standard output") {
    assert(sources.size > 100, s"the sources are not in ${root.toAbsolutePath}")
    assertEquals(found(prints, texts = false), Seq.empty[String], "use a logger, with names and sizes and no content")
  }

  test("the events do not hold the whole api key nor the whole user") {
    assertEquals(found(wholeCallers, texts = true), Seq.empty[String], "use EventCaller")
  }
}
