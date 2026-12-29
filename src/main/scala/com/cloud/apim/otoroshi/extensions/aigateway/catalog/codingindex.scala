package com.cloud.apim.otoroshi.extensions.aigateway.catalog

import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import scala.util.Try

/**
 * How good a model is, from the Epoch Capabilities Index (ECI) of Epoch AI (https://epoch.ai/benchmarks/eci): one
 * score for each model, computed over many benchmarks, coding ones included. The data is under CC BY 4.0, credited in
 * the `NOTICE` file and in the documentation of the router. It is bundled as Epoch publishes it in
 * `data/coding-index.json`, refreshed by `scripts/update-data-files.mjs`: the names and the scale are worked out here.
 *
 * Epoch names a model as its vendor does (`Gemini 2.5 Pro (Jun 2025)`), a provider in its own way: with a vendor path,
 * a snapshot date, dashes, or as the name of a deployment. A model gets the score of the longest name it carries, made
 * of whole words so that `o3` is not found in `gemini-pro3`, and never the score of an earlier version (`gpt-5` is not
 * the score of `gpt-5.5`) nor of a larger model (`gpt-5` is not the score of `gpt-5-nano`). A model nobody scored has no
 * score: the router ranks it last.
 */
final class CodingIndex(models: Seq[CodingIndex.Model]) {

  import CodingIndex.*

  private case class Entry(joined: String, unordered: (Seq[String], Seq[String]), score: Double)

  // the longest names first: the most specific one wins
  private val entries: Seq[Entry] = namesOf(models).collect {
    case (name, model) if name.nonEmpty => Entry(name.mkString, unordered(name), model.score)
  }.sortBy(e => -e.joined.length)

  val size: Int = models.size

  def scoreFor(model: String): Option[Double] = {
    val runs = runsOf(words(model))
    // whole words, wherever the name is cut: `Qwen 3.8 Max`, `qwen3.8-max` and `qwen3-8-max` are the same model
    val joined = runs.map(_.mkString).toSet
    // the same words in another order: `claude-haiku-4-5` and `claude-4-5-haiku`
    lazy val reordered = runs.map(unordered).toSet
    entries.find(e => joined.contains(e.joined)).orElse(entries.find(e => reordered.contains(e.unordered))).map(_.score)
  }
}

object CodingIndex {

  val resource = "data/coding-index.json"

  // a model as Epoch names it, with the date it was released (`2025-06-05`) and its capabilities index
  case class Model(name: String, date: String, eci: Double) {
    val score: Double = scoreOf(eci)
  }

  // The ECI has no zero, and the quality floors of the router are a share of the best candidate. The scale is fixed, so
  // that a floor, or a score written by hand in a provider, means the same from one refresh to the next: 0 for the
  // models of 2023, 100 a little above the best ones of the end of 2026.
  private val zero = BigDecimal(115)
  private val hundred = BigDecimal(180)

  def scoreOf(eci: Double): Double =
    ((BigDecimal(eci) - zero) / (hundred - zero) * 100).max(0).setScale(1, BigDecimal.RoundingMode.HALF_UP).toDouble

  // what tells the versions of a model apart in its name, `(Jun 2025)`, `(MoE-236B, May 2024)` or `(0902)`, and how
  // it is served, `(hosted 397B-A17B)`
  private val note = "(?i)\\((?:hosted [^()]*|(?:[^()]*, )?[a-z]+ \\d{4}|\\d{4})\\)".r

  // what ends the name of a model, and that the providers do not always write
  private val endings = Set("it", "beta", "preview")

  // after the name of a model, the words that make it a smaller one
  private val smaller = Set("mini", "nano", "lite", "small", "tiny", "flash", "flashx", "micro", "air", "distill")

  private def words(name: String): Seq[String] = name.toLowerCase.split("[^a-z0-9]+").toSeq.filter(_.nonEmpty)

  private def number(word: String): Boolean = word.forall(_.isDigit)

  // one or two digits after a name are the rest of its version: `gpt-5` followed by `5` is another model
  private def versionPart(word: String): Boolean = word.length <= 2 && number(word)

  // the words of a name whatever their order, the numbers of its version keeping theirs: `glm-4.5` is not `glm-5.4`
  private def unordered(name: Seq[String]): (Seq[String], Seq[String]) = (name.sorted, name.filter(number))

  // the words of an id that follow each other and may name its model: what comes after them does not make it another one
  private def runsOf(named: Seq[String]): Seq[Seq[String]] = for {
    until <- 1 to named.size
    if !named.lift(until).exists(versionPart) && !named.drop(until).exists(smaller.contains)
    from <- 0 until until
  } yield named.slice(from, until)

  // The names a model is found under. The versions of a model share its name, which is the one of the last of them, and
  // each one is found with its date too (`gemini-2-5-pro-2025-06-05`, `gemini-2-5-pro-20250605`). A name is also found
  // without its ending, when no other model has that name.
  private def namesOf(models: Seq[Model]): Seq[(Seq[String], Model)] = {
    def byName(named: Seq[(Seq[String], Model)]): Map[String, Seq[(Seq[String], Model)]] = named.groupBy(_._1.mkString)
    def last(versions: Seq[(Seq[String], Model)]): (Seq[String], Model) = versions.maxBy(_._2.date)
    val named = byName(models.map(m => (words(note.replaceAllIn(m.name, " ")), m)))
    val shortened = byName(named.values.flatten.toSeq.collect { case (name, m) if name.lastOption.exists(endings.contains) => (name.init, m) })
    val dated = named.values.filter(_.size > 1).flatten.flatMap { case (name, m) =>
      val date = words(m.date)
      Seq((name ++ date, m), (name :+ date.mkString, m))
    }
    named.values.map(last).toSeq ++ (shortened -- named.keySet).values.map(last) ++ dated
  }

  // `{ "models": [ { "name": "Gemini 2.5 Pro (Jun 2025)", "date": "2025-06-05", "eci": 144.76 } ] }`
  def parse(json: JsValue): CodingIndex = new CodingIndex(
    json.select("models").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap { model =>
      for {
        name <- model.select("name").asOptString.map(_.trim).filter(_.nonEmpty)
        eci <- model.select("eci").asOpt[Double]
      } yield Model(name, model.select("date").asOptString.getOrElse(""), eci)
    }
  )

  // read once: an extension that cannot read its own data file routes on prices alone
  lazy val bundled: CodingIndex = Try {
    val stream = classOf[CodingIndex].getClassLoader.getResourceAsStream(resource)
    try parse(Json.parse(stream)) finally stream.close()
  }.getOrElse(new CodingIndex(Seq.empty))
}
