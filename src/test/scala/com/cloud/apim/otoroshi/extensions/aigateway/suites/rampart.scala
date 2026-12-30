package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.guardrails.{PiiSpan, PlaceholderAllocator, RampartEngine, RampartPiiGuardrail}

import java.nio.file.Paths

// Smoke test for the bundled Rampart ONNX model. Validates that:
//  - model_q4.onnx (4-bit MatMulNBits) loads and runs in ONNX Runtime on the JVM
//  - the tokenizer + BIO decoding produce sensible spans
//  - deterministic recognizers (SSN/EMAIL/...) and stable placeholder redaction work
class RampartEngineSuite extends munit.FunSuite {

  private val modelDir = "src/main/resources/cloudapim/extensions/ai/models/rampart"
  private lazy val engine: RampartEngine = RampartEngine.fromPaths(
    Paths.get(s"$modelDir/model_q4.onnx"),
    Paths.get(s"$modelDir/tokenizer.json"),
    Paths.get(s"$modelDir/config.json"),
  )
  private val enabled: Set[String] = RampartPiiGuardrail.defaultEntities

  test("model loads (q4 / MatMulNBits) and detects a name + an SSN") {
    val spans = engine.detectAll("My name is Alex Rivera and my SSN is 472-81-0094.", 0.4f, enabled)
    val entities = spans.map(_.entity).toSet
    assert(spans.nonEmpty, "expected at least one span")
    assert(entities.contains("SSN"), s"expected SSN (deterministic), got $entities")
    assert(entities.contains("GIVEN_NAME") || entities.contains("SURNAME"), s"expected a name from the model, got $entities")
  }

  test("deterministic recognizers catch email and credit card (Luhn)") {
    val spans = engine.detectAll("mail me at alex@example.com, card 4242 4242 4242 4242", 0.4f, enabled)
    val entities = spans.map(_.entity).toSet
    assert(entities.contains("EMAIL"), s"expected EMAIL, got $entities")
    assert(entities.contains("CREDIT_CARD"), s"expected CREDIT_CARD (valid Luhn), got $entities")
  }

  test("redaction replaces values with stable placeholders") {
    val alloc = new PlaceholderAllocator()
    val text = "Email alex@example.com. Again: alex@example.com."
    val redacted = engine.redactText(text, engine.detectAll(text, 0.4f, enabled), alloc)
    assert(!redacted.contains("alex@example.com"), s"email not redacted: $redacted")
    assert(redacted.contains("[EMAIL_1]"), s"expected [EMAIL_1] in: $redacted")
    // same value => same placeholder (no [EMAIL_2])
    assert(!redacted.contains("[EMAIL_2]"), s"placeholder not stable: $redacted")
  }

  test("clean text yields no spans") {
    assertEquals(engine.detectAll("the weather is nice today", 0.4f, enabled), Seq.empty)
  }

  test("redact -> reinflate round-trips to the original text") {
    val alloc = new PlaceholderAllocator()
    val text = "Email alex@example.com and my SSN is 472-81-0094."
    val redacted = engine.redactText(text, engine.detectAll(text, 0.4f, enabled), alloc)
    val mapping = alloc.mapping
    assert(mapping.nonEmpty, "expected a non-empty mapping")
    // this is exactly what the guardrail's After phase does to re-inflate
    val restored = mapping.foldLeft(redacted) { case (acc, (ph, orig)) => acc.replace(ph, orig) }
    assertEquals(restored, text)
  }

  private def found(text: String, entity: String): Seq[String] =
    engine.detectDeterministic(text, enabled).filter(_.entity == entity).map(s => text.substring(s.start, s.end))

  test("a card number written next to other numbers is found alone") {
    assertEquals(found("card 4242 4242 4242 4242 12 27 123", "CREDIT_CARD"), Seq("4242 4242 4242 4242"))
    assertEquals(found("card 4242-4242-4242-4242-123", "CREDIT_CARD"), Seq("4242-4242-4242-4242"))
    assertEquals(found("4242424242424242 12/27 123", "CREDIT_CARD"), Seq("4242424242424242"))
    assertEquals(found("4242424242424242 1227", "CREDIT_CARD"), Seq("4242424242424242"))
    assertEquals(found("amex 3782 822463 10005 1227 1234.", "CREDIT_CARD"), Seq("3782 822463 10005"))
    assertEquals(found("order 12 4242 4242 4242 4242", "CREDIT_CARD"), Seq("4242 4242 4242 4242"))
    assertEquals(found("4242 4242 4242 4242 5555 5555 5555 4444 12", "CREDIT_CARD"), Seq("4242 4242 4242 4242", "5555 5555 5555 4444"))
    assertEquals(found("card 4242 4242 4242 4242 and more", "CREDIT_CARD"), Seq("4242 4242 4242 4242"))
  }

  test("other numbers are not card numbers") {
    Seq(
      "4242 4242 4242 4241 12 27", "call +33 6 12 34 56 78 90 12", "from 1788858331000 to 1788858332000", "2026 12 30 10 15 31 2026 12 30",
      "id a4242424242424242", "id 4242424242424242b", "1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16", "9" * 5000,
    ).foreach(text => assertEquals(found(text, "CREDIT_CARD"), Seq.empty, text.take(80)))
  }

  test("IPv6 addresses are found") {
    assertEquals(found("from 2001:db8::8a2e:370:7334 to fe80::1%eth0.", "IP_ADDRESS"), Seq("2001:db8::8a2e:370:7334", "fe80::1"))
    assertEquals(found("ip:2001:0db8:85a3:0000:0000:8a2e:0370:7334.", "IP_ADDRESS"), Seq("2001:0db8:85a3:0000:0000:8a2e:0370:7334"))
    assertEquals(found("""{"ip":"::1","peer":"[2001:db8::1]:443"}""", "IP_ADDRESS"), Seq("::1", "2001:db8::1"))
    assertEquals(found("::ffff:192.168.1.1 and 10.0.0.1", "IP_ADDRESS"), Seq("::ffff:192.168.1.1", "10.0.0.1"))
    assertEquals(found("2001:db8::1: unreachable", "IP_ADDRESS"), Seq("2001:db8::1"))
  }

  test("times, hardware addresses and names of code are not addresses") {
    Seq("at 12:30:45.123", "2026-12-30T10:15:31", "00:1A:2B:3C:4D:5E", "std::vector", "select '5'::int", "id::1", "a::b", "::", ":" * 5000)
      .foreach(text => assertEquals(found(text, "IP_ADDRESS"), Seq.empty, text.take(80)))
  }

  test("nothing of what is found is left out when findings overlap") {
    val text = "write to Alex Rivera alex@example.com now"
    def span(entity: String, value: String, score: Float = 1f): PiiSpan = PiiSpan(entity, text.indexOf(value), text.indexOf(value) + value.length, score)
    val email = span("EMAIL", "alex@example.com")
    def resolved(det: Seq[PiiSpan], model: Seq[PiiSpan]): Seq[(String, String)] =
      RampartEngine.resolveOverlaps(text, det, model).map(s => (s.entity, text.substring(s.start, s.end)))
    // the model began before the address and stopped in the middle of it
    assertEquals(resolved(Seq(email), Seq(span("SURNAME", "Rivera alex", 0.6f))), Seq("SURNAME" -> "Rivera", "EMAIL" -> "alex@example.com"))
    // and here it goes on after it
    assertEquals(resolved(Seq(email), Seq(span("SURNAME", "Rivera alex@example.com now", 0.6f))), Seq("SURNAME" -> "Rivera", "EMAIL" -> "alex@example.com", "SURNAME" -> "now"))
    assertEquals(resolved(Seq(email), Seq(span("GIVEN_NAME", "alex@", 0.6f))), Seq("EMAIL" -> "alex@example.com"))
    // two findings of the same layer become one
    assertEquals(resolved(Seq.empty, Seq(span("GIVEN_NAME", "Alex Riv", 0.6f), span("SURNAME", "Rivera", 0.6f))), Seq("GIVEN_NAME" -> "Alex Rivera"))
    // apart from each other, nothing changes
    assertEquals(resolved(Seq(email), Seq(span("GIVEN_NAME", "Alex", 0.6f), span("SURNAME", "Rivera", 0.6f))),
      Seq("GIVEN_NAME" -> "Alex", "SURNAME" -> "Rivera", "EMAIL" -> "alex@example.com"))
    val redacted = engine.redactText(text, RampartEngine.resolveOverlaps(text, Seq(email), Seq(span("SURNAME", "Rivera alex", 0.6f))), new PlaceholderAllocator())
    assertEquals(redacted, "write to Alex [SURNAME_1] [EMAIL_1] now")
  }

  test("a dense text is read to its end") {
    val padding = Seq.fill(130)("""{"a":[],""").mkString.take(640)
    val text = padding + """ "name":"My name is Alexander Rivera and I live in Boston" }"""
    val spans = engine.detectAll(text, 0.4f, enabled)
    val names = spans.filter(s => Set("GIVEN_NAME", "SURNAME").contains(s.entity)).map(s => text.substring(s.start, s.end))
    assert(names.exists(_.contains("Alexander")), s"the name after the dense part should be found, got $names")
    assert(names.exists(_.contains("Rivera")), s"the name after the dense part should be found, got $names")
  }

  test("emojis do not move what is found after them") {
    val text = "🎉🎉🎉 hello my name is Alexander Rivera."
    val redacted = engine.redactText(text, engine.detectAll(text, 0.4f, enabled), new PlaceholderAllocator())
    assertEquals(redacted, "🎉🎉🎉 hello my name is [GIVEN_NAME_1] [SURNAME_1].")
  }

  test("windows cover the whole text and share their limits") {
    val words = (1 to 400).map(i => s"word$i").mkString(" ")
    Seq(words, "x" * 3000, "🎉" * 1500, "x" + "🎉" * 1500, "x" * 5000000).foreach { text =>
      val windows = RampartEngine.chunk(text, 800, 64)
      assertEquals(windows.head._1, 0)
      assertEquals(windows.last._1 + windows.last._2.length, text.length)
      windows.foreach { case (start, part) => assertEquals(text.substring(start, start + part.length), part); assert(part.length <= 800); assert(!Character.isLowSurrogate(part.head)) }
      windows.zip(windows.tail).foreach { case ((start, part), (next, _)) => assert(next > start && next < start + part.length, "windows overlap") }
    }
    assertEquals(RampartEngine.chunk("short", 800, 64), Seq((0, "short")))
  }
}
