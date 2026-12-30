package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.catalog.{FreeOffer, FreeOffers}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import com.cloud.apim.otoroshi.extensions.aigateway.studio.{FreeOfferTrial, OpenRouterSignIn}
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.libs.ws.WSResponse
import reactor.core.publisher.Mono
import reactor.netty.http.server.{HttpServerRequest, HttpServerResponse}

import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

// The offers bundled with the extension: what is shown, and what it takes to connect them
class FreeOffersCatalogSuite extends munit.FunSuite {

  private val offers = FreeOffers.bundled

  test("every offer is called by a kind of the gateway, on https, with a model it serves for free") {
    assert(offers.all.size > 40, offers.all.size.toString)
    assert(offers.credit.contains("freellmapihub.com"), offers.credit)
    offers.all.foreach { offer =>
      assert(AiProvider.supportedProviders.contains(offer.provider), s"${offer.id}: ${offer.provider}")
      if (offer.provider == FreeOffers.genericKind) {
        val url = offer.baseUrl(offer.fields.map(f => f.select("name").asString -> "abc").toMap).get
        assert(url.startsWith("https://") && !url.contains("{"), s"${offer.id}: $url")
      } else assertEquals(offer.baseUrl(Map.empty), None, offer.id)
      offer.include.foreach(regex => java.util.regex.Pattern.compile(regex))
      offer.model.foreach(model => assert(offer.serves(model), s"${offer.id} does not serve $model"))
    }
    assertEquals(offers.all.map(_.id).distinct.size, offers.all.size)
  }

  test("a pasted key belongs to one offer") {
    val envs = offers.all.flatMap(o => o.json.select("env").as[Seq[String]].distinct.map(_ -> o.id)) ++
      offers.all.flatMap(o => o.fields.flatMap(_.select("env").asOpt[Seq[String]].getOrElse(Seq.empty)).map(_ -> o.id))
    envs.groupBy(_._1).foreach { case (name, same) => assertEquals(same.map(_._2).distinct.size, 1, s"$name: $same") }
    val prefixes = offers.all.flatMap(o => o.json.select("prefixes").as[Seq[String]].map(_ -> o.id))
    assertEquals(prefixes.map(_._1).distinct.size, prefixes.size, prefixes.toString)
    assert(prefixes.size >= 8, prefixes.toString)
  }

  test("our file names offers that exist, and one works without an account") {
    val stream = getClass.getClassLoader.getResourceAsStream("data/custom-free-offers.json")
    val setups = try Json.parse(stream) finally stream.close()
    val known = {
      val data = getClass.getClassLoader.getResourceAsStream("data/free-offers.json")
      try Json.parse(data).select("offers").as[Seq[JsObject]].map(_.select("id").asString) finally data.close()
    }
    setups.select("offers").as[JsObject].keys.foreach(id => assert(known.contains(id), s"$id is not an offer any more"))
    val start = offers.start.get
    assertEquals(start.id, "kilo-gateway")
    assert(start.json.select("conditions").as[Seq[String]].nonEmpty)
  }

  test("an account that also sells models only serves the free ones") {
    val openrouter = offers.find("openrouter").get
    assert(openrouter.serves("google/gemma-4-31b-it:free") && openrouter.serves("openrouter/free"))
    assert(!openrouter.serves("openai/gpt-4o") && !openrouter.serves("openrouter/auto"))
    // the models an offer lists are names, not regular expressions
    val zai = offers.find("zai-glm").get
    assert(zai.serves("glm-4.5-flash") && !zai.serves("glm-4x5-flash") && !zai.serves("glm-5.3"))
    // every model of a free plan is served when the plan has nothing else
    assertEquals(offers.find("groq").get.include, Seq.empty)
  }

  test("the model an account starts with is one it lists, a free one") {
    val offer = FreeOffer("acme", Json.obj("name" -> "Acme", "models" -> Json.arr("listed-a", "listed-b")), Json.obj("model" -> "best"))
    assertEquals(FreeOfferTrial.candidates(offer, Seq("other", "listed-b", "best")).take(2), Seq("best", "listed-b"))
    assertEquals(FreeOfferTrial.candidates(offer, Seq("other-embed-1", "other-chat")), Seq("other-chat"))
    // an api that lists nothing: what the offer says
    assertEquals(FreeOfferTrial.candidates(offer, Seq.empty), Seq("best", "listed-a", "listed-b"))
    assertEquals(FreeOfferTrial.candidates(offer, Seq("models/best")), Seq("models/best"))
    // what is listed and not free is not tried
    val free = FreeOffer("acme", Json.obj("name" -> "Acme"), Json.obj("only" -> Json.arr(".*:free")))
    assertEquals(FreeOfferTrial.candidates(free, Seq("a", "b:free")), Seq("b:free"))
    assertEquals(FreeOfferTrial.candidates(free, Seq("a")), Seq.empty)
  }

  test("the sign in of OpenRouter: a challenge for its verifier, and a page to come back to that is ours") {
    // the example of RFC 7636
    assertEquals(OpenRouterSignIn.challengeOf("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"), "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM")
    val json = OpenRouterSignIn.authorize(Some("https://studio.acme.com/x?offer=openrouter"), "AI Studio").toOption.get
    val url = json.select("url").asString
    assert(url.startsWith("https://openrouter.ai/auth?callback_url=https%3A%2F%2Fstudio.acme.com%2Fx%3Foffer%3Dopenrouter"), url)
    assert(url.contains(s"code_challenge=${OpenRouterSignIn.challengeOf(json.select("code_verifier").asString)}"), url)
    assert(url.contains(s"state=${json.select("state").asString}"), url)
    // the verifier never leaves in the url
    assert(!url.contains(json.select("code_verifier").asString))
    assertEquals(json.select("paste_code").asOpt[Boolean], Some(false))
    val headless = OpenRouterSignIn.authorize(None, "AI Studio").toOption.get
    assert(!headless.select("url").asString.contains("callback_url"))
    assertEquals(headless.select("paste_code").asOpt[Boolean], Some(true))
    Seq("http://studio.acme.com/x", "javascript:alert(1)", "https://user:pwd@acme.com", "ftp://acme.com", "nope").foreach { bad =>
      assert(OpenRouterSignIn.authorize(Some(bad), "AI Studio").isLeft, bad)
    }
    assert(OpenRouterSignIn.authorize(Some("http://localhost:5173/x"), "AI Studio").isRight)
  }
}

// Trying the free offers from the studio: a workspace in one call, accounts added with their key, one router over them
class FreeOffersSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  private def answer(response: HttpServerResponse, status: Int, body: JsValue): org.reactivestreams.Publisher[Void] =
    response.status(status).addHeader("Content-Type", "application/json").sendString(Mono.just(body.stringify)).`then`()

  private def completion(model: String, text: String): JsObject = Json.obj(
    "id" -> "chatcmpl-free", "object" -> "chat.completion", "created" -> 1700000000, "model" -> model,
    "choices" -> Json.arr(Json.obj("index" -> 0, "message" -> Json.obj("role" -> "assistant", "content" -> text), "finish_reason" -> "stop")),
    "usage" -> Json.obj("prompt_tokens" -> 10, "completion_tokens" -> 5, "total_tokens" -> 15),
  )

  // one fake server for every offer, told apart by their path: what it got, and what it answers to a key
  private case class Call(offer: String, authorization: Option[String], model: String)
  private val calls = new ConcurrentLinkedQueue[Call]()
  private val down = new AtomicReference[Set[String]](Set.empty)
  private val limited_ = new AtomicReference[Set[String]](Set.empty)

  private def chat(offer: String)(req: HttpServerRequest, response: HttpServerResponse): org.reactivestreams.Publisher[Void] =
    req.receive().aggregate().asString().flatMap { raw =>
      val model = Json.parse(raw).select("model").asOptString.getOrElse("")
      val auth = Option(req.requestHeaders().get("Authorization"))
      calls.add(Call(offer, auth, model))
      val publisher = auth match {
        case _ if down.get().contains(offer)       => answer(response, 503, Json.obj("error" -> Json.obj("message" -> "try later")))
        case _ if limited_.get().contains(offer)   => answer(response, 429, Json.obj("error" -> Json.obj("message" -> "you reached your daily limit")))
        case Some(a) if a.endsWith("bad-key")      => answer(response, 401, Json.obj("error" -> Json.obj("message" -> "Incorrect API key provided: bad-key")))
        case Some(a) if a.endsWith("empty-key")    => answer(response, 429, Json.obj("error" -> Json.obj("message" -> "daily limit reached")))
        case Some("Bearer xxx")                    => answer(response, 401, Json.obj("error" -> Json.obj("message" -> "INVALID_TOKEN")))
        case _                                     => answer(response, 200, completion(model, s"hello from $offer"))
      }
      Mono.from(publisher)
    }

  private def models(ids: String*)(req: HttpServerRequest, response: HttpServerResponse): org.reactivestreams.Publisher[Void] =
    answer(response, 200, Json.obj("data" -> ids.map(id => Json.obj("id" -> id))))

  private val (freePort, _) = createTestServerWithRoutes("free-offers", routes => routes
    .get("/open/models", (req, response) => models("open/chat:free", "open/paid")(req, response))
    .post("/open/chat/completions", (req, response) => chat("open")(req, response))
    .get("/acme/models", (req, response) => models("acme-1")(req, response))
    .post("/acme/chat/completions", (req, response) => chat("acme")(req, response))
    .get("/zeta/models", (req, response) => models("zeta-1")(req, response))
    .post("/zeta/chat/completions", (req, response) => chat("zeta")(req, response))
  )

  private def offer(id: String, extra: JsObject = Json.obj()): JsObject =
    Json.obj("id" -> id, "name" -> id.capitalize, "type" -> "perpetual", "offer" -> "free", "limits" -> "a few", "base_url" -> s"http://127.0.0.1:$freePort/$id") ++ extra

  override def beforeAll(): Unit = {
    super.beforeAll()
    FreeOffers.replaceWith(Some(new FreeOffers(
      Json.obj("credit" -> "fake", "version" -> "1.2.3", "offers" -> Json.arr(offer("open"), offer("acme"), offer("zeta", Json.obj("base_url" -> s"http://127.0.0.1:$freePort/{account}")), offer("hidden"))),
      Json.obj("offers" -> Json.obj(
        "open"   -> Json.obj("kind" -> "kilo", "base_url" -> s"http://127.0.0.1:$freePort/open", "start" -> true, "rank" -> 90, "only" -> Json.arr(".*:free"), "conditions" -> Json.arr("nothing personal")),
        "acme"   -> Json.obj("kind" -> "openai-compatible", "rank" -> 10, "model" -> "acme-1", "quota" -> Json.obj("scope" -> "account", "reset" -> Json.obj("every" -> "day", "zone" -> "UTC"))),
        "zeta"   -> Json.obj("kind" -> "openai-compatible", "rank" -> 20, "fields" -> Json.arr(Json.obj("name" -> "account", "label" -> "Account id", "pattern" -> "^[a-z]+$"))),
        "hidden" -> Json.obj("excluded" -> "no chat"),
      )),
    )))
  }

  override def afterAll(): Unit = {
    FreeOffers.replaceWith(None)
    super.afterAll()
  }

  private val basic: String = Base64.getEncoder.encodeToString("admin-api-apikey-id:admin-api-apikey-secret".getBytes(StandardCharsets.UTF_8))

  private def studio(method: String, path: String, body: JsValue = null, headers: Map[String, String] = Map.empty): WSResponse =
    client.call(method, s"http://otoroshi-api.oto.tools:$port/api/extensions/cloud-apim/extensions/ai-extension/studio$path", Map("Authorization" -> s"Basic $basic") ++ headers, Option(body)).awaitf(60.seconds)

  private def expect(resp: WSResponse, status: Int): JsValue = {
    assertEquals(resp.status, status, resp.body)
    if (resp.body.isEmpty) Json.obj() else resp.json
  }

  private def providers(wsId: String): Seq[JsObject] = {
    val resp = client.call("GET", s"http://otoroshi-api.oto.tools:$port/apis/ai-gateway.extensions.cloud-apim.com/v1/providers", Map("Authorization" -> s"Basic $basic"), None).awaitf(30.seconds)
    resp.json.as[Seq[JsObject]].filter(_.select("metadata").select("ai_studio_workspace").asOptString.contains(wsId))
  }

  private def router(wsId: String): Option[JsObject] = providers(wsId).find(_.select("provider").asString == "otoroshi")

  private def refs(wsId: String): Seq[String] = {
    val names = providers(wsId).map(p => p.select("id").asString -> p.select("name").asString).toMap
    router(wsId).toSeq.flatMap(_.at("options.endpoints.auto.code_router_refs").as[Seq[JsObject]]).map(e => names.getOrElse(e.select("ref").asString, "gone"))
  }

  private def ask(wsId: String, model: String): WSResponse = studio("POST", s"/workspaces/$wsId/proxy/chat/completions",
    Json.obj("model" -> model, "messages" -> Json.arr(Json.obj("role" -> "user", "content" -> "hey"))), Map("AI-Studio-User-Email" -> "ann@acme.com"))

  private def result(json: JsValue, id: String): JsObject = json.select("results").as[Seq[JsObject]].find(_.select("offer").asString == id).get

  test("trying the studio takes one call, once the conditions are accepted") {
    val listed = expect(studio("GET", "/free-offers"), 200)
    assertEquals(listed.select("offers").as[Seq[JsObject]].map(_.select("id").asString), Seq("acme", "zeta", "open"))
    // nothing is connected without it
    expect(studio("POST", "/free-offers/_start", Json.obj()), 400)
    expect(studio("POST", "/free-offers/_start", Json.obj("accept" -> false)), 400)
    // an offer that does not answer leaves no workspace behind
    down.set(Set("open"))
    val before = expect(studio("GET", "/workspaces"), 200).as[Seq[JsObject]].size
    assert(expect(studio("POST", "/free-offers/_start", Json.obj("accept" -> true)), 502).select("error_description").asString.contains("Open"))
    assertEquals(expect(studio("GET", "/workspaces"), 200).as[Seq[JsObject]].size, before)
    down.set(Set.empty)

    val started = expect(studio("POST", "/free-offers/_start", Json.obj("accept" -> true)), 200)
    val wsId = started.at("workspace.id").asString
    assertEquals(started.at("workspace.name").asString, "Free playground")
    assertEquals(started.select("model").asString, "free/auto")
    // the free model of the account, its paid one left out, and no key sent anywhere
    val open = providers(wsId).find(_.select("name").asString == "kilo").get
    assertEquals(open.at("options.model").asString, "open/chat:free")
    assertEquals(open.at("models.include").as[Seq[String]], Seq(".*:free"))
    assertEquals(open.at("metadata.ai_studio_free_offer").asString, "open")
    assertEquals(open.at("metadata.ai_studio_free_offer_version").asString, "1.2.3")
    assert(open.at("metadata.ai_studio_free_offer_accepted_by").asOptString.exists(_.nonEmpty))
    // asked again, the same workspace answers
    val again = expect(studio("POST", "/free-offers/_start", Json.obj("accept" -> true)), 200)
    assertEquals(again.at("workspace.id").asString, wsId)
    assertEquals(result(again, "open").select("status").asString, "ready")
    assertEquals(providers(wsId).size, 2)
    // the models say they are free, for the chat to say what that means
    val listing = expect(studio("GET", s"/workspaces/$wsId/models"), 200).select("models").as[Seq[JsObject]]
    assertEquals(listing.map(_.select("id").asString).toSet, Set("kilo###open/chat:free", "free/auto"))
    assert(listing.forall(_.select("free_offer").asOpt[Boolean].contains(true)), listing.toString)
    val chatted = expect(ask(wsId, "free/auto"), 200)
    assertEquals(chatted.at("choices").as[Seq[JsObject]].head.at("message.content").asString, "hello from open")
    expect(studio("DELETE", s"/workspaces/$wsId"), 204)
  }

  test("accounts are tried, then connected one per offer, and the router goes to the best one first") {
    val wsId = expect(studio("POST", "/workspaces", Json.obj("name" -> "Free accounts")), 201).select("id").asString
    def add(accounts: JsObject*): JsValue = expect(studio("POST", s"/workspaces/$wsId/free-offers", Json.obj("accept" -> true, "accounts" -> accounts)), 200)
    expect(studio("POST", s"/workspaces/$wsId/free-offers", Json.obj("accounts" -> Json.arr(Json.obj("offer" -> "acme", "token" -> "good-key")))), 400)
    expect(studio("POST", s"/workspaces/$wsId/free-offers", Json.obj("accept" -> true, "accounts" -> Json.arr(Json.obj("offer" -> "acme")))), 400)
    expect(studio("POST", s"/workspaces/$wsId/free-offers", Json.obj("accept" -> true, "accounts" -> Json.arr(Json.obj("offer" -> "hidden", "token" -> "good-key")))), 400)
    // several accounts at the same provider is what most of them forbid
    expect(studio("POST", s"/workspaces/$wsId/free-offers", Json.obj("accept" -> true, "accounts" -> Json.arr(Json.obj("offer" -> "acme", "token" -> "a,b")))), 400)
    expect(studio("POST", s"/workspaces/$wsId/free-offers", Json.obj("accept" -> true, "accounts" -> Json.arr(Json.obj("offer" -> "acme", "token" -> "a"), Json.obj("offer" -> "acme", "token" -> "b")))), 400)
    // the id of the account is a part of the url: it is checked
    expect(studio("POST", s"/workspaces/$wsId/free-offers", Json.obj("accept" -> true, "accounts" -> Json.arr(Json.obj("offer" -> "zeta", "token" -> "good-key", "fields" -> Json.obj("account" -> "../acme"))))), 400)

    // a bad key is told, without the key, and the others are connected
    val first = add(Json.obj("offer" -> "acme", "token" -> "bad-key"), Json.obj("offer" -> "zeta", "token" -> "good-key", "fields" -> Json.obj("account" -> "zeta")), Json.obj("offer" -> "open"))
    assertEquals(result(first, "acme").select("status").asString, "refused")
    assert(!result(first, "acme").select("message").asString.contains("bad-key"), first.stringify)
    assertEquals(result(first, "zeta").select("status").asString, "added")
    assertEquals(result(first, "open").select("status").asString, "added")
    assertEquals(refs(wsId), Seq("zeta", "kilo"))
    // a key whose limit is reached is a good key
    val limited = result(add(Json.obj("offer" -> "acme", "token" -> "empty-key")), "acme")
    assertEquals(limited.select("status").asString, "added")
    assert(limited.select("message").asString.contains("daily limit reached"), limited.stringify)
    assertEquals(refs(wsId).toSet, Set("zeta", "kilo", "acme"))
    // another key for the same offer replaces the first one
    val replaced = result(add(Json.obj("offer" -> "acme", "token" -> "good-key")), "acme")
    assertEquals(replaced.select("status").asString, "updated")
    assertEquals(providers(wsId).count(_.at("metadata.ai_studio_free_offer").asOptString.contains("acme")), 1)
    assertEquals(providers(wsId).find(_.select("name").asString == "acme").get.at("connection.token").asString, "good-key")
    // no secret in what comes back
    val state = expect(studio("GET", s"/workspaces/$wsId/free-offers"), 200)
    assert(!state.stringify.contains("good-key"))
    assertEquals(state.select("model").asString, "free/auto")
    assertEquals(state.select("offers").as[Seq[JsObject]].flatMap(_.select("connection").select("name").asOptString).toSet, Set("acme", "zeta", "kilo"))

    // the best account answers first, until its limit is reached: the next ones do meanwhile, and it can be asked again
    assertEquals(expect(ask(wsId, "free/auto"), 200).at("choices").as[Seq[JsObject]].head.at("message.content").asString, "hello from acme")

    val acmeId = expect(studio("GET", s"/workspaces/$wsId/providers"), 200).as[Seq[JsObject]].find(_.select("name").asString == "acme").get.select("id").asString
    def limits: Seq[JsObject] = expect(studio("GET", s"/workspaces/$wsId/providers/$acmeId"), 200).select("exhausted").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
    limited_.set(Set("acme"))
    assertEquals(expect(ask(wsId, "free/auto"), 200).at("choices").as[Seq[JsObject]].head.at("message.content").asString, "hello from zeta")
    assertEquals(limits.map(_.select("until_from").asString), Seq("offer"))
    limited_.set(Set.empty)
    calls.clear()
    assertEquals(expect(ask(wsId, "free/auto"), 200).at("choices").as[Seq[JsObject]].head.at("message.content").asString, "hello from zeta")
    assertEquals(calls.asScala.toSeq.map(_.offer), Seq("zeta"))
    expect(studio("DELETE", s"/workspaces/$wsId/providers/$acmeId/quota"), 204)
    assertEquals(limits, Seq.empty)
    assertEquals(expect(ask(wsId, "free/auto"), 200).at("choices").as[Seq[JsObject]].head.at("message.content").asString, "hello from acme")

    // a candidate taken out of the router stays out when another account changes, a deleted account leaves it
    val connections = expect(studio("GET", s"/workspaces/$wsId/providers"), 200).as[Seq[JsObject]]
    def idOf(name: String): String = connections.find(_.select("name").asString == name).get.select("id").asString
    assertEquals(connections.find(_.select("name").asString == "acme").get.select("free_offer").asString, "acme")
    expect(studio("DELETE", s"/workspaces/$wsId/providers/${idOf("zeta")}"), 204)
    assertEquals(refs(wsId).toSet, Set("kilo", "acme"))
    expect(studio("DELETE", s"/workspaces/$wsId/providers/${idOf("kilo")}"), 204)
    expect(studio("DELETE", s"/workspaces/$wsId/providers/${idOf("acme")}"), 204)
    assertEquals(router(wsId), None)
    expect(studio("DELETE", s"/workspaces/$wsId"), 204)
  }

  test("a provider called without a key gets no authorization at all, the others keep what they were sent") {
    def headersOf(kind: String, connection: JsObject): Option[String] = {
      calls.clear()
      val provider = AiProvider(id = "keyless", name = "keyless", provider = kind, connection = Json.obj("base_url" -> s"http://127.0.0.1:$freePort/open") ++ connection, options = Json.obj("model" -> "open/chat:free"))
      val prompt = com.cloud.apim.otoroshi.extensions.aigateway.ChatPrompt(Seq(com.cloud.apim.otoroshi.extensions.aigateway.ChatMessage.input("user", "hey", None, Json.obj())))
      provider.getRawChatClient()(using otoroshi.env).get.call(prompt, _root_.otoroshi.utils.TypedMap.empty, Json.obj())(using otoroshi.executionContext, otoroshi.env).awaitf(30.seconds)
      calls.asScala.head.authorization
    }
    assertEquals(headersOf("kilo", Json.obj()), None)
    assertEquals(headersOf("kilo", Json.obj("token" -> "")), None)
    assertEquals(headersOf("kilo", Json.obj("token" -> "mine")), Some("Bearer mine"))
    assertEquals(headersOf("sambanova", Json.obj()), Some("Bearer xxx"))
  }
}
