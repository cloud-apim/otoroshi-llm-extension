package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AudioModel, DecisionModel, EmbeddingModel, ImageModel, ModerationModel, OcrModel, VideoModel}
import com.cloud.apim.otoroshi.extensions.aigateway.providers.{ProviderTargetAttempts, ProviderTargets, TargetSelection}
import com.cloud.apim.otoroshi.extensions.aigateway.*
import org.apache.pekko.stream.scaladsl.Sink
import otoroshi.env.Env
import otoroshi.models.EntityLocation
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServerResponse

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.{Base64, UUID}
import scala.concurrent.duration.DurationInt

// The targets of the models of other types than text: the same configuration, selection, pushed states and admin api
// as the targets of a provider (`ProviderTargetsSuite`), each type wrapping its own calls.
class ModelTargetsSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  private def send(response: HttpServerResponse, status: Int, body: JsValue) =
    response.status(status).addHeader("Content-Type", "application/json").sendString(Mono.just(body.stringify)).`then`()

  // an embeddings server answering a vector of one value, its own, or failing with `status`. One per case: a server
  // of the suite does not take many calls
  class EmbeddingUpstream(val name: String, value: Float, status: Int = 200) {
    val calls = new AtomicInteger(0)
    val (port, _) = createTestServerWithRoutes(s"embedding-targets-$name", routes => routes
      .post("/v1/embeddings", (req, response) => req.receive().aggregate().asString().flatMap { _ =>
        calls.incrementAndGet()
        if (status != 200) send(response, status, Json.obj("error" -> Json.obj("message" -> s"$name refuses", "type" -> "server_error")))
        else send(response, 200, Json.obj(
          "object" -> "list",
          "model" -> "text-embedding-3-small",
          "data" -> Json.arr(Json.obj("object" -> "embedding", "index" -> 0, "embedding" -> Json.arr(value))),
          "usage" -> Json.obj("prompt_tokens" -> 1, "total_tokens" -> 1),
        ))
      })
    )
    def url: String = s"http://localhost:${port}/v1"
    def target(weight: Int = 1): JsObject = Json.obj("id" -> name, "base_url" -> url, "weight" -> weight)
  }

  // a server of the System One api, answering or failing with `status`
  class DecisionUpstream(val name: String, status: Int = 200) {
    val calls = new AtomicInteger(0)
    val (port, _) = createTestServerWithRoutes(s"decision-targets-$name", routes => routes
      .post("/v1/systemone", (req, response) => req.receive().aggregate().asString().flatMap { body =>
        calls.incrementAndGet()
        if (status == 422) send(response, 422, Json.obj("detail" -> Json.arr(Json.obj("type" -> "too_long", "loc" -> Json.arr("body", "questions"), "msg" -> "too many questions"))))
        else if (status != 200) send(response, status, Json.obj("detail" -> Json.obj("error_type" -> "overloaded_error", "message" -> s"$name is overloaded")))
        else send(response, 200, Json.obj(
          "model" -> Json.parse(body).select("model").asOpt[String].getOrElse("jev"),
          "answers" -> Json.obj("urgent" -> Json.obj("type" -> "noul", "noul" -> 0.9)),
          "usage" -> Json.obj("input_tokens" -> 10, "output_tokens" -> 2),
        ))
      })
    )
    def url: String = s"http://localhost:${port}/v1"
    def target(weight: Int = 1): JsObject = Json.obj("id" -> name, "base_url" -> url, "weight" -> weight)
  }

  def embeddingModel(name: String, connection: JsObject, pushedState: Option[JsObject] = None): EmbeddingModel = {
    val json = EmbeddingModel(
      location = EntityLocation.default,
      id = s"embedding-model_${UUID.randomUUID()}",
      name = name,
      description = "",
      tags = Seq.empty,
      metadata = Map.empty,
      provider = "openai",
      config = Json.obj(
        "connection" -> (Json.obj("token" -> "sk-test", "timeout" -> 10000) ++ connection),
        "options" -> Json.obj("model" -> "text-embedding-3-small"),
      ),
    ).json.asObject ++ pushedState.map(p => Json.obj("pushed_state" -> p)).getOrElse(Json.obj())
    EmbeddingModel.format.reads(json).get
  }

  def decisionModel(name: String, connection: JsObject, fallback: Option[String] = None, pushedState: Option[JsObject] = None): DecisionModel = {
    val json = DecisionModel(
      location = EntityLocation.default,
      id = s"decision-model_${UUID.randomUUID()}",
      name = name,
      description = "",
      tags = Seq.empty,
      metadata = Map.empty,
      provider = "systemone-compatible",
      config = Json.obj(
        "connection" -> (Json.obj("token" -> "xxx", "timeout" -> 10000) ++ connection),
        "options" -> Json.obj("model" -> "jev-1.13.0"),
      ),
      fallbackRef = fallback,
    ).json.asObject ++ pushedState.map(p => Json.obj("pushed_state" -> p)).getOrElse(Json.obj())
    DecisionModel.format.reads(json).get
  }

  def save(models: (EmbeddingModel | DecisionModel)*): Unit = {
    models.foreach {
      case m: EmbeddingModel => assert(client.forLlmEntity("embedding-models").upsertEntity(m).awaitf(10.seconds).createdOrUpdated, s"${m.name} should be saved")
      case m: DecisionModel => assert(client.forLlmEntity("decision-models").upsertEntity(m).awaitf(10.seconds).createdOrUpdated, s"${m.name} should be saved")
    }
    await(1.second)
  }

  def ext: AiExtension = otoroshi.env.adminExtensions.extension[AiExtension].get

  val basic: String = Base64.getEncoder.encodeToString("admin-api-apikey-id:admin-api-apikey-secret".getBytes(StandardCharsets.UTF_8))

  def api(method: String, path: String, body: Option[JsValue] = None): (Int, JsValue) = {
    val resp = client.call(method, s"http://otoroshi-api.oto.tools:$port/api/extensions/cloud-apim/extensions/ai-extension/$path",
      Map("Authorization" -> s"Basic $basic"), body).awaitf(10.seconds)
    (resp.status, scala.util.Try(resp.json).getOrElse(JsNull))
  }

  // the value of the vector (the target that served the call), or the error, and the target audited
  def embed(m: EmbeddingModel): (Either[JsValue, Float], Option[JsObject]) = {
    given env: Env = otoroshi.env
    val attrs = TypedMap.empty
    val result = ext.states.embeddingModel(m.id).get.getEmbeddingModelClient().get
      .embed(EmbeddingClientInputOptions(Seq("hello")), Json.obj("input" -> "hello"), attrs)(using otoroshi.executionContext, env)
      .awaitf(30.seconds)
    (result.map(_.embeddings.head.vector.head), ProviderTargetAttempts.of(attrs, m.id))
  }

  val request: JsObject = Json.obj(
    "state" -> "The checkout has been failing for every customer for the last hour.",
    "questions" -> Json.obj("urgent" -> Json.obj("type" -> "noul", "instructions" -> "Is this support request urgent ?")),
  )

  def decide(m: DecisionModel): (Either[JsValue, String], Option[JsObject]) = {
    given env: Env = otoroshi.env
    val attrs = TypedMap.empty
    val result = ext.states.decisionModel(m.id).get.getDecisionModelClient().get
      .decide(DecisionModelClientInputOptions.format.reads(request).get, request, attrs)(using otoroshi.executionContext, env)
      .awaitf(30.seconds)
    (result.map(_.model), ProviderTargetAttempts.of(attrs, m.id))
  }

  test("a model without targets keeps its single url, and its json does not change") {
    val e = embeddingModel("one url", Json.obj("base_url" -> "http://localhost:1/v1"))
    val d = decisionModel("one url", Json.obj("base_url" -> "http://localhost:1/v1"))
    assert(ProviderTargets.of(e).isEmpty)
    assert(ProviderTargets.of(d).isEmpty)
    assertEquals(EmbeddingModel.format.reads(e.json).get.json, e.json)
    assertEquals(DecisionModel.format.reads(d.json).get.json, d.json)
    assert(e.json.select("pushed_state").isEmpty, "no pushed_state is written when there is none")
    assert(d.json.select("pushed_state").isEmpty, "no pushed_state is written when there is none")
    // a base url holding several urls makes targets, as for a provider
    val comma = embeddingModel("comma separated", Json.obj("base_url" -> "http://a.test/v1, http://b.test/v1"))
    assertEquals(ProviderTargets.of(comma).map(_.id), Seq("http://a.test/v1", "http://b.test/v1"))
  }

  test("an embedding model spreads its calls over its targets, and leaves a failing target to the next one") {
    val a = new EmbeddingUpstream("rr-a", 1.0f)
    val b = new EmbeddingUpstream("rr-b", 2.0f)
    val spread = embeddingModel("spread", Json.obj("base_url" -> a.url, "targets" -> Json.arr(a.target(), b.target())))
    val failing = new EmbeddingUpstream("retry-failing", 0.0f, 500)
    val ok = new EmbeddingUpstream("retry-ok", 3.0f)
    val retried = embeddingModel("retried", Json.obj("base_url" -> ok.url, "targets" -> Json.arr(failing.target(), ok.target())))
    save(spread, retried)

    val served = (1 to 2).map(_ => embed(spread))
    assertEquals(served.map(_._1.toOption.get).sorted, Seq(1.0f, 2.0f))
    served.foreach { case (_, target) => assertEquals(target.flatMap(_.select("attempts").asOpt[Int]), Some(1)) }

    val (answer, target) = embed(retried)
    assertEquals(answer, Right(3.0f))
    assertEquals(target.flatMap(_.select("id").asOpt[String]), Some("retry-ok"))
    assertEquals(target.flatMap(_.select("attempts").asOpt[Int]), Some(2))
    assertEquals(failing.calls.get(), 1)
  }

  test("the states of embedding and decision models are pushed by type or in batch, read back and cleared") {
    val a = new EmbeddingUpstream("states-a", 1.0f)
    val b = new EmbeddingUpstream("states-b", 2.0f)
    val c = new DecisionUpstream("states-c")
    val e = embeddingModel("pushed embeddings", Json.obj("base_url" -> a.url, "targets" -> Json.arr(a.target(), b.target())), pushedState = Some(Json.obj("enabled" -> true)))
    val d = decisionModel("pushed decisions", Json.obj("base_url" -> c.url, "targets" -> Json.arr(c.target())), pushedState = Some(Json.obj("enabled" -> true)))
    save(e, d)

    val (pushStatus, pushed) = api("PUT", s"embedding-models/${e.id}/states", Some(Json.obj("states" -> Json.arr(
      Json.obj("target" -> "states-a", "status" -> "saturated", "ttl" -> 60000, "reason" -> "queue full"),
    ))))
    assertEquals(pushStatus, 200, pushed.stringify)
    assertEquals(pushed.select("accepted").asOpt[Int], Some(1))

    val (batchStatus, batch) = api("PUT", "providers-states", Some(Json.obj("states" -> Json.arr(
      Json.obj("provider" -> d.id, "target" -> "states-c", "status" -> "down", "ttl" -> 60000),
      Json.obj("provider" -> e.id, "target" -> "nope", "status" -> "down", "ttl" -> 60000),
    ))))
    assertEquals(batchStatus, 200, batch.stringify)
    assertEquals(batch.select("accepted").asOpt[Int], Some(1), batch.stringify)
    assertEquals(batch.select("rejected").as[JsArray].value.head.select("error").asOpt[String], Some("unknown target 'nope'"))

    // the saturated target gets no call
    assertEquals((1 to 2).map(_ => embed(e)._1.toOption.get), Seq(2.0f, 2.0f))
    assertEquals(a.calls.get(), 0)

    val (readStatus, view) = api("GET", s"decision-models/${d.id}/states")
    assertEquals(readStatus, 200, view.stringify)
    val target = view.select("targets").as[JsArray].value.head
    assertEquals(target.select("pushed").select("status").asOpt[String], Some("down"))
    assertEquals(target.select("usable").asOpt[Boolean], Some(false))
    assertEquals(view.select("provider").select("usable").asOpt[Boolean], Some(false))
    // the routes of a type only know the entities of that type
    assertEquals(api("GET", s"providers/${e.id}/states")._1, 404)
    assertEquals(api("GET", s"embedding-models/${d.id}/states")._1, 404)

    val (deleteStatus, deleted) = api("DELETE", s"embedding-models/${e.id}/states")
    assertEquals(deleteStatus, 200, deleted.stringify)
    val (_, cleared) = api("GET", s"embedding-models/${e.id}/states")
    val first = cleared.select("targets").as[JsArray].value.find(_.select("id").asOpt[String].contains("states-a")).get
    assertEquals(first.select("pushed").select("stale").asOpt[Boolean], Some(true), cleared.stringify)
    assertEquals(first.select("usable").asOpt[Boolean], Some(true), cleared.stringify)
  }

  test("a decision target that refuses the request is not asked elsewhere, one that fails is") {
    val refusing = new DecisionUpstream("refusing", 422)
    val other = new DecisionUpstream("refusing-other")
    val refused = decisionModel("refused", Json.obj("base_url" -> refusing.url, "targets" -> Json.arr(refusing.target(), other.target())))
    val failing = new DecisionUpstream("overloaded", 503)
    val ok = new DecisionUpstream("overloaded-ok")
    val retried = decisionModel("retried", Json.obj("base_url" -> ok.url, "targets" -> Json.arr(failing.target(), ok.target())))
    save(refused, retried)

    val (refusal, _) = decide(refused)
    assertEquals(refusal.left.toOption.flatMap(_.select("status").asOpt[Int]), Some(422), s"${refusal}")
    assertEquals(other.calls.get(), 0, "a request every copy would refuse is not asked to another one")

    val (answer, target) = decide(retried)
    assert(answer.isRight, s"the second target should have answered: ${answer}")
    assertEquals(target.flatMap(_.select("id").asOpt[String]), Some("overloaded-ok"))
    assertEquals(target.flatMap(_.select("attempts").asOpt[Int]), Some(2))
    assertEquals(failing.calls.get(), 1)
  }

  test("no target of a decision model left: its fallback answers, and a model said down hands over at once") {
    val x = new DecisionUpstream("none-x")
    val backup = new DecisionUpstream("none-backup")
    val fallback = decisionModel("fallback of targets", Json.obj("base_url" -> backup.url))
    // nothing was pushed and the targets are down until something says otherwise
    val down = Json.obj("enabled" -> true, "stale_as" -> "down")
    val withFallback = decisionModel("no target, a fallback", Json.obj("base_url" -> x.url, "targets" -> Json.arr(x.target())), Some(fallback.id), Some(down))
    val alone = decisionModel("no target, no fallback", Json.obj("base_url" -> x.url, "targets" -> Json.arr(x.target())), pushedState = Some(down))
    val wholeDown = decisionModel("the whole model down", Json.obj("base_url" -> x.url), Some(fallback.id), Some(down))
    save(fallback, withFallback, alone, wholeDown)

    assert(decide(withFallback)._1.isRight, "the fallback takes over when no target is left")
    val (rejected, _) = decide(alone)
    assertEquals(rejected.left.toOption.flatMap(_.select("status").asOpt[Int]), Some(503), s"${rejected}")
    assertEquals(rejected.left.toOption.flatMap(_.select("body").select("detail").select("error_type").asOpt[String]), Some("no_target_available"), s"${rejected}")
    assert(decide(wholeDown)._1.isRight, "a model whose state is down hands the call over to its fallback")
    assertEquals(x.calls.get(), 0, "no call reached a server said down")
    assertEquals(backup.calls.get(), 2)
  }

  test("targets are refused on a kind that does not build its client on a base url, and are checked") {
    def create(resource: String, json: JsObject): Int = client.forLlmEntity(resource).createRaw(json).awaitf(10.seconds).status
    val targets = Json.arr(Json.obj("id" -> "one", "base_url" -> "https://one.example.com/v1"))
    val local = Json.obj("id" -> s"embedding-model_${UUID.randomUUID()}", "name" -> "local with targets", "provider" -> "all-minilm-l6-v2",
      "config" -> Json.obj("connection" -> Json.obj("targets" -> targets)))
    assertEquals(create("embedding-models", local), 400)
    val cloudflare = Json.obj("id" -> s"decision-model_${UUID.randomUUID()}", "name" -> "cloudflare with targets", "provider" -> "cloudflare",
      "config" -> Json.obj("connection" -> Json.obj("account_id" -> "a", "token" -> "t", "targets" -> targets)))
    assertEquals(create("decision-models", cloudflare), 400)
    val noUrl = Json.obj("id" -> s"embedding-model_${UUID.randomUUID()}", "name" -> "target without url", "provider" -> "openai",
      "config" -> Json.obj("connection" -> Json.obj("base_url" -> "https://api.openai.com/v1", "targets" -> Json.arr(Json.obj("id" -> "one")))))
    assertEquals(create("embedding-models", noUrl), 400)
    val badState = Json.obj("id" -> s"decision-model_${UUID.randomUUID()}", "name" -> "bad pushed state", "provider" -> "systemone-compatible",
      "config" -> Json.obj("connection" -> Json.obj("base_url" -> "http://localhost:8000/v1")), "pushed_state" -> Json.obj("enabled" -> true, "stale_as" -> "saturated"))
    assertEquals(create("decision-models", badState), 400)
    val fine = Json.obj("id" -> s"embedding-model_${UUID.randomUUID()}", "name" -> "with targets", "provider" -> "openai",
      "config" -> Json.obj("connection" -> Json.obj("base_url" -> "https://one.example.com/v1", "targets" -> targets)))
    assert(Set(200, 201).contains(create("embedding-models", fine)), "a valid model with targets is accepted")
  }

  // a server answering `body` on `path`, or failing with `status`
  class Upstream(val name: String, path: String, status: Int, contentType: String, body: String) {
    val calls = new AtomicInteger(0)
    val (port, _) = createTestServerWithRoutes(s"model-targets-$name", routes => routes
      .post(path, (req, response) => req.receive().aggregate().asString().flatMap { _ =>
        calls.incrementAndGet()
        if (status != 200) send(response, status, Json.obj("error" -> Json.obj("message" -> s"$name refuses", "type" -> "server_error")))
        else response.status(200).addHeader("Content-Type", contentType).sendString(Mono.just(body)).`then`()
      })
    )
    def url: String = s"http://localhost:${port}/v1"
    def root: String = s"http://localhost:${port}"
    def target(base: String = url): JsObject = Json.obj("id" -> name, "base_url" -> base, "weight" -> 1)
  }

  // the json of a model of one of the other types, with its targets
  def modelJson(prefix: String, kind: String, connection: JsObject, extra: JsObject = Json.obj()): JsObject = Json.obj(
    "id" -> s"${prefix}_${UUID.randomUUID()}",
    "name" -> s"$prefix with targets",
    "provider" -> kind,
    "config" -> (Json.obj("connection" -> (Json.obj("token" -> "sk-test", "timeout" -> 10000) ++ connection)) ++ extra),
  )

  test("moderation, image, audio, video and ocr models leave a failing target to the next one") {
    given env: Env = otoroshi.env
    given ec: scala.concurrent.ExecutionContext = otoroshi.executionContext
    def pair(name: String, path: String, contentType: String, body: String): (Upstream, Upstream) =
      (new Upstream(s"$name-failing", path, 500, contentType, body), new Upstream(s"$name-ok", path, 200, contentType, body))
    def connection(failing: Upstream, ok: Upstream, root: Boolean = false): JsObject = {
      val (f, o) = if (root) (failing.root, ok.root) else (failing.url, ok.url)
      Json.obj("base_url" -> o, "targets" -> Json.arr(failing.target(f), ok.target(o)))
    }
    // the target that served the call, after one that failed
    def servedAfterOneFailure(id: String, attrs: TypedMap, failing: Upstream): Unit = {
      val served = ProviderTargetAttempts.of(attrs, id)
      assertEquals(served.flatMap(_.select("attempts").asOpt[Int]), Some(2), s"$id: $served")
      assert(served.flatMap(_.select("id").asOpt[String]).exists(_.endsWith("-ok")), s"$id: $served")
      // a first target was tried and failed (`attempts`): the fake server only counts the calls it read, a call cut
      // before that is a failure all the same
      assert(failing.calls.get() <= 1, s"$id: the failing target is tried once at most")
    }

    val (mf, mo) = pair("moderation", "/v1/moderations", "application/json",
      Json.obj("id" -> "modr-1", "model" -> "omni-moderation-latest", "results" -> Json.arr(Json.obj("flagged" -> false, "categories" -> Json.obj(), "category_scores" -> Json.obj()))).stringify)
    val moderation = ModerationModel.format.reads(modelJson("moderation-model", "openai", connection(mf, mo), Json.obj("options" -> Json.obj("model" -> "omni-moderation-latest")))).get
    val (imf, imo) = pair("image", "/v1/images/generations", "application/json", Json.obj("created" -> 1, "data" -> Json.arr(Json.obj("b64_json" -> "aGV5"))).stringify)
    val image = ImageModel.format.reads(modelJson("image-model", "openai", connection(imf, imo), Json.obj("options" -> Json.obj("generation" -> Json.obj("model" -> "gpt-image-1"))))).get
    val (af, ao) = pair("speech", "/v1/audio/speech", "audio/mpeg", "fake-audio")
    val audio = AudioModel.format.reads(modelJson("audio-model", "openai", connection(af, ao), Json.obj("tts" -> Json.obj("model" -> "gpt-4o-mini-tts", "voice" -> "alloy")))).get
    val (vf, vo) = pair("video", "/dream-machine/v1/generations", "application/json", Json.obj("created_at" -> 1, "assets" -> Json.obj("video" -> "https://videos.test/1.mp4")).stringify)
    val video = VideoModel.format.reads(modelJson("video-model", "luma", connection(vf, vo, root = true), Json.obj("options" -> Json.obj("model" -> "ray-2")))).get
    val (of, oo) = pair("ocr", "/v1/ocr", "application/json", Json.obj("model" -> "mistral-ocr-latest", "pages" -> Json.arr(Json.obj("index" -> 0, "markdown" -> "hello"))).stringify)
    val ocr = OcrModel.format.reads(modelJson("ocr-model", "mistral", connection(of, oo), Json.obj("options" -> Json.obj("model" -> "mistral-ocr-latest")))).get
    assert(client.forLlmEntity("moderation-models").upsertEntity(moderation).awaitf(10.seconds).createdOrUpdated)
    assert(client.forLlmEntity("image-models").upsertEntity(image).awaitf(10.seconds).createdOrUpdated)
    assert(client.forLlmEntity("audio-models").upsertEntity(audio).awaitf(10.seconds).createdOrUpdated)
    assert(client.forLlmEntity("video-models").upsertEntity(video).awaitf(10.seconds).createdOrUpdated)
    assert(client.forLlmEntity("ocr-models").upsertEntity(ocr).awaitf(10.seconds).createdOrUpdated)
    await(1.second)

    val moderationAttrs = TypedMap.empty
    val moderated = ext.states.moderationModel(moderation.id).get.getModerationModelClient().get
      .moderate(ModerationModelClientInputOptions.text("hello"), Json.obj("input" -> "hello"), moderationAttrs).awaitf(30.seconds)
    assert(moderated.isRight, s"${moderated}")
    servedAfterOneFailure(moderation.id, moderationAttrs, mf)

    val imageAttrs = TypedMap.empty
    val generated = ext.states.imageModel(image.id).get.getImageModelClient().get
      .generate(ImageModelClientGenerationInputOptions(prompt = "a cat"), Json.obj("prompt" -> "a cat"), imageAttrs).awaitf(30.seconds)
    assert(generated.isRight, s"${generated}")
    servedAfterOneFailure(image.id, imageAttrs, imf)

    // the speech is streamed: its target is busy until the stream ends
    val audioAttrs = TypedMap.empty
    val speech = ext.states.audioModel(audio.id).get.getAudioModelClient().get
      .textToSpeech(AudioModelClientTextToSpeechInputOptions(input = "hello"), Json.obj("input" -> "hello"), audioAttrs).awaitf(30.seconds)
    assert(speech.isRight, s"${speech}")
    val okTarget = ProviderTargets.of(audio).find(_.id == ao.name).get
    assertEquals(TargetSelection.inFlightOf(audio, okTarget), 1, "the target is busy while its speech streams")
    val bytes = speech.toOption.get._1.runWith(Sink.fold(org.apache.pekko.util.ByteString.empty)(_ ++ _))(using otoroshi.materializer).awaitf(10.seconds)
    assertEquals(bytes.utf8String, "fake-audio")
    await(200.millis)
    assertEquals(TargetSelection.inFlightOf(audio, okTarget), 0, "the target is free once its speech ended")
    servedAfterOneFailure(audio.id, audioAttrs, af)

    val videoAttrs = TypedMap.empty
    val videoResult = ext.states.videoModel(video.id).get.getVideoModelClient().get
      .generate(VideoModelClientTextToVideoInputOptions(prompt = "a cat"), Json.obj("prompt" -> "a cat"), videoAttrs).awaitf(30.seconds)
    assert(videoResult.isRight, s"${videoResult}")
    servedAfterOneFailure(video.id, videoAttrs, vf)

    val ocrAttrs = TypedMap.empty
    val read = ext.states.ocrModel(ocr.id).get.getOcrModelClient().get
      .ocr(OcrModelClientInputOptions(url = Some("https://documents.test/1.pdf")), Json.obj(), ocrAttrs).awaitf(30.seconds)
    assertEquals(read.map(_.text), Right("hello"))
    servedAfterOneFailure(ocr.id, ocrAttrs, of)
  }

  test("the states api and the validation know the moderation, image, audio, video and ocr models") {
    def create(resource: String, json: JsObject): Int = client.forLlmEntity(resource).createRaw(json).awaitf(10.seconds).status
    val targets = Json.obj("base_url" -> "https://one.test/v1", "targets" -> Json.arr(Json.obj("id" -> "one", "base_url" -> "https://one.test/v1")))
    val pushed = Json.obj("pushed_state" -> Json.obj("enabled" -> true))
    Seq(
      ("moderation-models", "moderation-model", "openai"),
      ("image-models", "image-model", "openai"),
      ("audio-models", "audio-model", "openai"),
      ("video-models", "video-model", "luma"),
      ("ocr-models", "ocr-model", "mistral"),
    ).foreach { case (resource, prefix, kind) =>
      val json = modelJson(prefix, kind, targets) ++ pushed
      assert(Set(200, 201).contains(create(resource, json)), s"$resource with targets should be accepted")
      await(1.second)
      val (pushStatus, push) = api("PUT", s"$resource/${json.select("id").as[String]}/states", Some(Json.obj("states" -> Json.arr(Json.obj("target" -> "one", "status" -> "draining", "ttl" -> 60000)))))
      assertEquals(pushStatus, 200, s"$resource: ${push}")
      assertEquals(push.select("accepted").asOpt[Int], Some(1), s"$resource: ${push}")
      val (readStatus, view) = api("GET", s"$resource/${json.select("id").as[String]}/states")
      assertEquals(readStatus, 200, s"$resource: ${view}")
      assertEquals(view.select("targets").as[JsArray].value.head.select("pushed").select("status").asOpt[String], Some("draining"), s"$resource: ${view}")
    }
    // the kinds that do not build their client on a base url keep refusing targets
    assertEquals(create("image-models", modelJson("image-model", "azure-openai", targets ++ Json.obj("resource_name" -> "r", "deployment_id" -> "d"))), 400)
    assertEquals(create("audio-models", modelJson("audio-model", "ovh-ai-endpoints", targets)), 400)
    assertEquals(create("ocr-models", modelJson("ocr-model", "mistral", Json.obj("targets" -> Json.arr(Json.obj("id" -> "one", "base_url" -> "not an url"))))), 400)
  }
}
