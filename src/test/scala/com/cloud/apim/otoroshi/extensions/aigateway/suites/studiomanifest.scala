package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.studio.StudioManifest
import play.api.libs.json.Json

// The page of a studio loads the script of its entry and every style it needs, whatever the build put where.
class StudioManifestSuite extends munit.FunSuite {

  val assets = "/extensions/assets/cloud-apim/extensions/ai-extension/studio"

  test("a manifest with a single entry gives the script and the styles of the entry, as it always did") {
    val manifest = Json.parse(
      """{"src/main.jsx":{"file":"assets/main-CsT-z-nx.js","name":"main","src":"src/main.jsx","isEntry":true,
        |"dynamicImports":["src/App.jsx"],"css":["assets/main-BN6BKQ7O.css"]},
        |"src/App.jsx":{"file":"assets/App-x.js","isDynamicEntry":true}}""".stripMargin)
    assertEquals(StudioManifest.entryAssets(manifest, "src/main.jsx", assets), (Seq(s"$assets/assets/main-CsT-z-nx.js"), Seq(s"$assets/assets/main-BN6BKQ7O.css")))
  }

  test("with two entries, each gets the styles of the chunks it imports first, then its own") {
    val manifest = Json.parse(
      """{"src/main.jsx":{"file":"assets/main-a.js","isEntry":true,"imports":["_shared.js"],"dynamicImports":["src/App.jsx"]},
        |"src/mcp/main.jsx":{"file":"assets/mcp-b.js","isEntry":true,"imports":["_shared.js"],"css":["assets/mcp-b.css"]},
        |"_shared.js":{"file":"assets/shared.js","css":["assets/shared.css"],"imports":["_deeper.js"]},
        |"_deeper.js":{"file":"assets/deeper.js","css":["assets/deeper.css"],"imports":["_shared.js"]}}""".stripMargin)
    assertEquals(StudioManifest.entryAssets(manifest, "src/main.jsx", assets)._2, Seq(s"$assets/assets/deeper.css", s"$assets/assets/shared.css"))
    assertEquals(StudioManifest.entryAssets(manifest, "src/mcp/main.jsx", assets), (Seq(s"$assets/assets/mcp-b.js"), Seq(s"$assets/assets/deeper.css", s"$assets/assets/shared.css", s"$assets/assets/mcp-b.css")))
  }

  test("an entry the manifest does not have gives nothing") {
    assertEquals(StudioManifest.entryAssets(Json.obj(), "src/main.jsx", assets), (Seq.empty[String], Seq.empty[String]))
  }

  test("the build of the studios serves both studios with their styles") {
    val stream = getClass.getClassLoader.getResourceAsStream("cloudapim/extensions/ai/studio/manifest.json")
    assert(stream != null, "the build of the studios is in the resources: run `mise run studio:build` (it is not committed)")
    val manifest = Json.parse(stream)
    Seq("src/main.jsx", "src/mcp/main.jsx").foreach { entry =>
      val (scripts, styles) = StudioManifest.entryAssets(manifest, entry, assets)
      assertEquals(scripts.size, 1, entry)
      assert(styles.nonEmpty, s"$entry has its styles")
    }
  }
}
