package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.catalog.CodingIndex
import com.cloud.apim.otoroshi.extensions.aigateway.decorators.OtoroshiRouterChatClient
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

// The code router ranks its candidates on how good they are: the capabilities index of Epoch AI, bundled with the
// gateway and keyed by the name the vendor of a model gives it. A provider names the same model in its own way, and a
// model must never be given the score of another one.
class CodingIndexSuite extends munit.FunSuite {

  private def model(name: String, eci: Double, date: String = "2026-01-15"): JsObject = Json.obj("name" -> name, "date" -> date, "eci" -> eci)

  // an index of invented models: what is tested is how a model is found, not what the bundled file holds. On the scale
  // of the scores, 6.5 points of the capabilities index are 10 points
  val index = CodingIndex.parse(Json.obj("models" -> Json.arr(
    model("Acme-5", 141.0),
    model("Acme-5.5", 154.0),
    model("Acme-5.5 Mini", 134.5),
    model("X3", 128.0),
    model("Bolt 3.7 Max", 147.5),
    model("Muse Small 4.5", 137.75),
    model("Zeta-5.4", 160.5),
    // the versions of a model, whose name is the one of the last of them
    model("Nova 2.5 Pro (Mar 2026)", 121.5, "2026-03-25"),
    model("Nova 2.5 Pro (Jun 2026)", 128.0, "2026-06-05"),
    model("Nova 2.5 Pro (May 2026)", 124.75, "2026-05-06"),
    model("Orbit 1.8 Max", 134.5, "2026-08-02"),
    model("Orbit1.8 Max (0902)", 141.0, "2026-09-01"),
    model("Deep-V2 (MoE-236B, May 2024)", 121.5),
    // what a name says of how a model is published
    model("Gem 4 31B IT", 134.5),
    model("Rok 4.3 Beta", 141.0),
    model("Large 4 Preview", 128.0),
    model("Large 4", 154.0),
    model("Plus 3 (hosted 397B-A17B)", 147.5),
    model("Coder 2 (7B)", 121.5),
    // models of 2023
    model("Relic 1", 74.8),
    Json.obj("name" -> "No Score", "date" -> "2026-01-15"),
  )))

  test("a model is found under the name its provider gives it") {
    assertEquals(index.size, 20, "a model without a score is not in the index")
    Seq("Acme-5.5", "acme-5-5", "acme-5.5", "ACME-5.5", "vendor/acme-5.5", "acme-5.5:free", "acme-5.5-2026-04-01", "acme-5.5-20260401", "acme-5.5-latest", "my-acme-5-5-deployment", "acme-5.5-low", "acme-5.5-fast").foreach { name =>
      assertEquals(index.scoreFor(name), Some(60.0), name)
    }
  }

  test("the most specific name wins") {
    assertEquals(index.scoreFor("acme-5.5-mini"), Some(30.0))
    assertEquals(index.scoreFor("vendor/acme-5.5-mini-2026-04-01"), Some(30.0))
  }

  test("a model is not given the score of an earlier version, nor of a name it only looks like") {
    assertEquals(index.scoreFor("acme-5"), Some(40.0))
    assertEquals(index.scoreFor("acme-5-2026-04-01"), Some(40.0), "a snapshot date is not a version")
    assertEquals(index.scoreFor("acme-5.7"), None, "5.7 is not 5")
    assertEquals(index.scoreFor("acme-5.5.1"), None, "5.5.1 is not 5.5")
    assertEquals(index.scoreFor("acme-6"), None)
    // `x3` is a model: it is not found in a name that merely ends the same way
    assertEquals(index.scoreFor("x3"), Some(20.0))
    assertEquals(index.scoreFor("vortex-3"), None)
    assertEquals(index.scoreFor("vortex3"), None)
    assertEquals(index.scoreFor(""), None)
    assertEquals(index.scoreFor("a-model-nobody-scored"), None)
  }

  test("a smaller model is not given the score of the larger one") {
    Seq("mini", "nano", "lite", "small", "tiny", "flash", "flashx", "micro", "air", "distill-qwen-7b").foreach { size =>
      assertEquals(index.scoreFor(s"acme-5-${size}"), None, size)
      assertEquals(index.scoreFor(s"vendor/acme-5-${size}-20260401"), None, size)
    }
    assertEquals(index.scoreFor("acme-5-codex-mini"), None, "whatever comes in between")
    assertEquals(index.scoreFor("acme-5-codex"), Some(40.0), "another word does not make it smaller")
    assertEquals(index.scoreFor("nano-gateway/acme-5"), Some(40.0), "nor does what comes before the name")
  }

  test("a name cut differently, or written in another order, is the same model") {
    Seq("bolt3-7-max", "bolt-3.7-max", "bolt3.7-max", "bolt37-max", "vendor.bolt3-7-max-v1:0", "bolt3.7-max-thinking", "bolt3-7-max:variant1").foreach { name =>
      assertEquals(index.scoreFor(name), Some(50.0), name)
    }
    assertEquals(index.scoreFor("muse-4-5-small"), Some(35.0), "the provider puts the version before the size")
    assertEquals(index.scoreFor("muse-4-5-small-20260401"), Some(35.0))
    assertEquals(index.scoreFor("vendor.muse-4-5-small-20260401-v1:0"), Some(35.0), "inside the id of a cloud provider too")
    assertEquals(index.scoreFor("muse-4-6-small"), None)
  }

  test("the numbers of a version are not swapped") {
    assertEquals(index.scoreFor("zeta-5.4"), Some(70.0))
    assertEquals(index.scoreFor("zeta-4.5"), None, "4.5 is not 5.4")
    assertEquals(index.scoreFor("zeta-4.5-air"), None)
    assertEquals(index.scoreFor("muse-5-4-small"), None)
  }

  test("a model that has several versions is the last one, unless it is named with a date") {
    Seq("nova-2.5-pro", "vendor/nova-2-5-pro", "nova-2.5-pro-latest", "nova-2.5-pro-preview-tts").foreach { name =>
      assertEquals(index.scoreFor(name), Some(20.0), name)
    }
    assertEquals(index.scoreFor("nova-2-5-pro-2026-03-25"), Some(10.0))
    assertEquals(index.scoreFor("vendor/nova-2.5-pro-20260325"), Some(10.0))
    assertEquals(index.scoreFor("nova-2.5-pro@20260506"), Some(15.0))
    assertEquals(index.scoreFor("nova-2.5-pro-20260605"), Some(20.0))
    assertEquals(index.scoreFor("nova-2.5-pro-20260701"), Some(20.0), "a version Epoch did not score is the last one")
    // two spellings of the same name
    assertEquals(index.scoreFor("orbit1.8-max"), Some(40.0))
    assertEquals(index.scoreFor("orbit-1.8-max"), Some(40.0))
    assertEquals(index.scoreFor("orbit-1.8-max-0902"), Some(40.0))
    assertEquals(index.scoreFor("orbit-1.8-max-2026-08-02"), Some(30.0))
    assertEquals(index.scoreFor("deep-v2"), Some(10.0))
  }

  test("what a name says of how the model is published can be left out") {
    assertEquals(index.scoreFor("gem-4-31b-it"), Some(30.0))
    assertEquals(index.scoreFor("gem-4-31b"), Some(30.0))
    assertEquals(index.scoreFor("rok-4.3"), Some(40.0))
    assertEquals(index.scoreFor("plus3"), Some(50.0))
    assertEquals(index.scoreFor("large-4"), Some(60.0), "a model that has the name keeps it")
    assertEquals(index.scoreFor("large-4-preview"), Some(20.0))
    assertEquals(index.scoreFor("coder-2-7b"), Some(10.0), "a size is part of the name")
    assertEquals(index.scoreFor("coder-2"), None)
  }

  test("the capabilities index is read on a fixed scale") {
    assertEquals(CodingIndex.scoreOf(115.0), 0.0)
    assertEquals(CodingIndex.scoreOf(147.5), 50.0)
    assertEquals(CodingIndex.scoreOf(164.24), 75.8)
    assertEquals(CodingIndex.scoreOf(180.0), 100.0)
    assertEquals(CodingIndex.scoreOf(186.5), 110.0, "a better model than the ones of today is still ranked above them")
    assertEquals(index.scoreFor("relic-1"), Some(0.0), "a model below the scale is scored, with nothing")
  }

  test("the index bundled with the gateway is the one the router reads") {
    val bundled = Json.parse(getClass.getClassLoader.getResourceAsStream(CodingIndex.resource))
    assert(bundled.select("origin").asOptString.exists(_.contains("epoch.ai")), "the file says where it comes from")
    assert(bundled.select("credit").asOptString.exists(c => c.contains("Epoch AI") && c.contains("CC BY 4.0")), "with the credit its license asks for")
    val models = bundled.select("models").as[Seq[JsObject]].map(m => (m.select("name").asString, m.select("eci").as[Double]))
    assert(models.nonEmpty, "the bundled index has models")
    assertEquals(CodingIndex.bundled.size, models.size, "every model of the file is in the index")
    // the models Epoch sets its scale with: with other values, `CodingIndex.scoreOf` has to be worked out again
    assertEquals(models.toMap.get("Claude 3.5 Sonnet"), Some(130.0))
    assertEquals(models.toMap.get("GPT-5"), Some(150.0))
    // the name of a model without its version: `Claude 3.5 Sonnet` and `Claude 3.5 Sonnet (October 2024)` share it
    def bare(name: String): String = name.takeWhile(_ != '(').toLowerCase.replaceAll("[^a-z0-9]", "")
    val shared = models.groupBy(m => bare(m._1)).filter(_._2.size > 1).keySet
    models.foreach { case (name, eci) =>
      val score = OtoroshiRouterChatClient.codingScoreFor(name)
      assert(score.isDefined, s"${name} should be scored")
      if (!shared.contains(bare(name))) assertEquals(score, Some(CodingIndex.scoreOf(eci)), s"${name} should be scored as the file says")
    }
  }
}
