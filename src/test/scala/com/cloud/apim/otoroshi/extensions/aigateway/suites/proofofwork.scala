package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import otoroshi.env.Env
import otoroshi.models.EntityLocation
import otoroshi.next.models.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.{Pow, PowConfig, ProofOfWorkPlugin}
import play.api.libs.json.{JsObject, Json}
import play.api.libs.ws.WSResponse
import reactor.core.publisher.Mono

import java.math.BigInteger
import java.time.Instant
import scala.concurrent.duration.DurationInt

// The LLM Bots blocker: what a visitor has to solve is signed and checked without having been stored, for the route
// that gave it, during its ttl and once.
class ProofOfWorkSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  given env: Env = otoroshi.env

  val secret = "a-secret-for-the-tests"

  val (backendPort, _) = createTestServerWithRoutes("pow-backend", routes => routes
    .get("/page", (_, response) => response.status(200).addHeader("Content-Type", "text/plain").sendString(Mono.just("the page")))
  )

  def route(name: String, config: JsObject): NgRoute = NgRoute(
    location = EntityLocation.default,
    id = s"route_pow_$name",
    name = s"pow $name",
    description = "",
    tags = Seq.empty,
    metadata = Map.empty,
    enabled = true,
    debugFlow = false,
    capture = false,
    exportReporting = false,
    frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"pow-$name.oto.tools"))),
    backend = NgBackend.empty.copy(targets = Seq(NgTarget.default.copy(hostname = "127.0.0.1", port = backendPort, tls = false))),
    plugins = NgPlugins(Seq(NgPluginInstance(plugin = s"cp:${classOf[ProofOfWorkPlugin].getName}", config = NgPluginInstanceConfig(config)))),
  )

  lazy val setup: Unit = {
    val config = Json.obj("secret" -> secret, "difficulty" -> 6, "challenge_ttl_seconds" -> 60)
    val lists = config ++ Json.obj(
      "bind_ip" -> false, "bind_ua" -> false,
      "allowed_ips" -> Json.arr("10.0.0.0/8"), "allowed_user_agents" -> Json.arr("*Browser*", "BadBot*"), "allowed_headers" -> Json.obj("X-Team" -> "*"),
      "blocked_ips" -> Json.arr("10.6.6.0/24", "192.168.7.*"), "blocked_user_agents" -> Json.arr("BadBot*"), "blocked_headers" -> Json.obj("X-Known-Bad" -> "yes*"),
    )
    val shared = config ++ Json.obj("bind_ip" -> false, "bind_ua" -> false, "share_cookie" -> true)
    Seq(route("lists", lists), route("shared1", shared), route("shared2", shared), route("former", Json.obj("secret" -> "veryveryverysecretysecret", "bind_ip" -> false, "bind_ua" -> false)),
      route("one", config), route("two", config), route("short", config ++ Json.obj("challenge_ttl_seconds" -> 2)))
      .foreach(r => client.forEntity("proxy.otoroshi.io", "v1", "routes").upsertEntity(r).awaitf(10.seconds))
    var attempts = 0
    while (attempts < 40 && get("short").status != 200) { attempts += 1; await(500.millis) }
  }

  def get(name: String, headers: Map[String, String] = Map.empty): WSResponse =
    client.call("GET", s"http://pow-$name.oto.tools:$port/page", headers, None).awaitf(10.seconds)

  // the challenge written in the page
  def challengeOf(name: String): JsObject = {
    val page = get(name)
    assertEquals(page.status, 200)
    """const cRes = (\{.*\});""".r.findFirstMatchIn(page.body).map(m => Json.parse(m.group(1)).as[JsObject]).getOrElse(fail(s"no challenge in ${page.body}"))
  }

  // the way the page solves it, with the bits counted on the number itself
  def solve(challenge: String, difficulty: Int): JsObject = {
    val nonce = Iterator.from(0).find(n => zeroBits(Pow.sha256Hex(s"$challenge:$n")) >= difficulty).get
    Json.obj("challenge" -> challenge, "nonce" -> nonce.toString, "hash" -> Pow.sha256Hex(s"$challenge:$nonce"), "state" -> "")
  }

  def zeroBits(hex: String): Int = 256 - new BigInteger(hex, 16).bitLength()

  def answer(name: String, body: String): WSResponse =
    client.call("POST", s"http://pow-$name.oto.tools:$port/page", Map("Oto-LLm-Pow" -> body), None).awaitf(10.seconds)

  def storedKeys(): Seq[String] = env.datastores.rawDataStore.keys(s"${env.storageRoot}:extensions:*pow_challenge_tokens:*").awaitf(10.seconds)

  test("the leading zero bits of a hash are counted in binary") {
    assertEquals(Pow.leadingZeroBits("ff"), 0)
    assertEquals(Pow.leadingZeroBits("7f"), 1)
    assertEquals(Pow.leadingZeroBits("1f"), 3)
    assertEquals(Pow.leadingZeroBits("0f"), 4)
    assertEquals(Pow.leadingZeroBits("0a"), 4)
    assertEquals(Pow.leadingZeroBits("001"), 11)
    assertEquals(Pow.leadingZeroBits("0000"), 16)
    (0 until 5000).foreach { i =>
      val hash = Pow.sha256Hex(s"hash $i")
      assertEquals(Pow.leadingZeroBits(hash), zeroBits(hash), hash)
    }
  }

  test("a challenge is only read when it was signed for this route with this secret") {
    val challenge = Pow.PowChallenge.create(8)
    val signed = challenge.sign("route_a", secret)
    assertEquals(Pow.PowChallenge.verify(signed, "route_a", secret), Some(challenge))
    assertEquals(Pow.PowChallenge.verify(signed, "route_b", secret), None)
    assertEquals(Pow.PowChallenge.verify(signed, "route_a", "another secret"), None)
    val easier = signed.split("\\.").toSeq.updated(2, "1").mkString(".")
    assertEquals(Pow.PowChallenge.verify(easier, "route_a", secret), None)
    val later = signed.split("\\.").toSeq.updated(1, (Instant.now().getEpochSecond + 1000).toString).mkString(".")
    assertEquals(Pow.PowChallenge.verify(later, "route_a", secret), None)
    Seq("", "abcdefgh12345678", "a.b.c.d", "....", signed + ".", signed.take(20)).foreach(raw => assertEquals(Pow.PowChallenge.verify(raw, "route_a", secret), None, raw))
  }

  test("nothing is stored for the visitors that do not answer") {
    setup
    val before = storedKeys()
    (1 to 10).foreach(_ => challengeOf("one"))
    assertEquals(storedKeys().toSet, before.toSet)
  }

  test("a solved challenge gives a cookie that opens the route, once") {
    setup
    val challenge = challengeOf("one")
    assertEquals(challenge.select("difficulty").as[Int], 6)
    val solution = solve(challenge.select("challenge").asString, 6).stringify
    // the one of a route is no answer for another
    assertEquals(answer("two", solution).status, 403)
    val solved = answer("one", solution)
    assertEquals(solved.status, 204, solved.body)
    val cookie = solved.headers.collectFirst { case (k, v) if k.equalsIgnoreCase("Set-Cookie") => v.head.takeWhile(_ != ';') }.getOrElse(fail("no cookie"))
    assertEquals(get("one", Map("Cookie" -> cookie)).body, "the page")
    assertEquals(answer("one", solution).status, 403, "a challenge is used once")
  }

  test("a wrong or late answer is refused") {
    setup
    val raw = challengeOf("one").select("challenge").asString
    // not enough work
    val easy = Iterator.from(0).find(n => zeroBits(Pow.sha256Hex(s"$raw:$n")) < 6).get
    assertEquals(answer("one", Json.obj("challenge" -> raw, "nonce" -> easy.toString, "hash" -> Pow.sha256Hex(s"$raw:$easy")).stringify).status, 403)
    assertEquals(answer("one", (solve(raw, 6) ++ Json.obj("hash" -> ("0" * 64))).stringify).status, 403)
    Seq("{}", "not json", """{"challenge":12}""").foreach(body => assertEquals(answer("one", body).status, 403, body))
    val late = solve(challengeOf("short").select("challenge").asString, 6).stringify
    await(3.seconds)
    assertEquals(answer("short", late).status, 403)
  }

  // the cookie of a visitor that solved the challenge of a route
  def cookieOf(name: String): String = {
    val challenge = challengeOf(name)
    val solved = answer(name, solve(challenge.select("challenge").asString, challenge.select("difficulty").as[Int]).stringify)
    assertEquals(solved.status, 204, solved.body)
    solved.headers.collectFirst { case (k, v) if k.equalsIgnoreCase("Set-Cookie") => v.head.takeWhile(_ != ';') }.getOrElse(fail("no cookie"))
  }

  def opens(name: String, cookie: String): Boolean = get(name, Map("Cookie" -> cookie)).body == "the page"

  test("the blocked addresses, user agents and headers are refused, whatever allows them") {
    setup
    val cookie = cookieOf("lists")
    val allowed = Map("X-Forwarded-For" -> "10.1.2.3", "User-Agent" -> "a Browser", "X-Team" -> "docs")
    assertEquals(get("lists", allowed).body, "the page")
    assert(opens("lists", cookie))
    Seq(
      "X-Forwarded-For" -> "10.6.6.12",
      "X-Forwarded-For" -> "192.168.7.3",
      "User-Agent" -> "BadBot/1.0",
      "X-Known-Bad" -> "yes, it is",
    ).foreach { blocked =>
      assertEquals(get("lists", allowed + blocked).status, 403, s"$blocked, allowed otherwise")
      assertEquals(get("lists", Map("Cookie" -> cookie) + blocked).status, 403, s"$blocked, with a cookie")
      assertEquals(get("lists", Map(blocked)).status, 403, s"$blocked, without a cookie")
      val solving = client.call("POST", s"http://pow-lists.oto.tools:$port/page", Map("Oto-LLm-Pow" -> "{}", blocked), None).awaitf(10.seconds)
      assertEquals(solving.body, "forbidden", s"$blocked, solving a challenge")
    }
    assert(challengeOf("lists").keys.contains("challenge"), "the other ones are given a challenge")
  }

  test("a cookie opens the route that gave it, and the ones that share theirs") {
    setup
    val (one, shared) = (cookieOf("one"), cookieOf("shared1"))
    assert(opens("one", one))
    assert(!opens("two", one), "another route with the same secret")
    assert(!opens("shared1", one))
    assert(opens("shared1", shared))
    assert(opens("shared2", shared))
    assert(!opens("one", shared))
  }

  test("a plugin without a secret of its own signs with the one of otoroshi") {
    setup
    assertEquals(PowConfig.default.secret, None)
    assertEquals(new ProofOfWorkPlugin().defaultConfigObject.map(_.json.select("secret").asOptString), Some(None))
    Seq("veryveryverysecretysecret", "", " ").foreach(value => assertEquals(PowConfig.format.reads(Json.obj("secret" -> value)).get.secret, None, value))
    assertEquals(PowConfig.format.reads(Json.obj("secret" -> secret)).get.secret, Some(secret))
    val token = Pow.PowToken(Instant.now().getEpochSecond + 60, None, None)
    def signedWith(value: String): Seq[String] = Seq(value, Pow.routeSecret("route_pow_former", value)).map(key => s"oto_llm_pow=${Pow.signToken(token, key)}")
    signedWith("veryveryverysecretysecret").foreach(cookie => assert(!opens("former", cookie)))
    assertEquals(signedWith(env.otoroshiSecret).map(cookie => opens("former", cookie)), Seq(false, true))
    assert(opens("former", cookieOf("former")))
  }
}
