package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.decorators.RoutingPath
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatMessage, ChatPrompt, LlmExtensionOneOtoroshiServerPerSuite}
import org.apache.pekko.stream.scaladsl.Sink
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import reactor.core.publisher.{Flux, Mono}

import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.DurationInt
import scala.util.Try

// Load balancers and routers can be the targets of one another. A call goes through each of them once: the targets
// that lead back to one it already goes through are left aside, and the call ends when there is no other one.
class RoutingPathsSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  class Upstream(name: String, status: Int, content: String = "hello") {
    val calls = new AtomicInteger(0)
    private def chunk(delta: JsObject, finish: JsValue): String = "data: " + Json.obj("id" -> "chatcmpl-1", "object" -> "chat.completion.chunk", "created" -> 1700000000,
      "model" -> "gpt-4o-mini", "choices" -> Json.arr(Json.obj("index" -> 0, "delta" -> delta, "finish_reason" -> finish))).stringify + "\n\n"
    val (port, _) = createTestServerWithRoutes(s"routing-paths-$name", routes => routes
      .post("/v1/chat/completions", (req, response) => req.receive().aggregate().asString().flatMap { body =>
        calls.incrementAndGet()
        if (status == 200 && Json.parse(body).select("stream").asOpt[Boolean].contains(true)) {
          response.status(200).addHeader("Content-Type", "text/event-stream").sendString(Flux.just(
            chunk(Json.obj("role" -> "assistant", "content" -> content), JsNull), chunk(Json.obj(), JsString("stop")), "data: [DONE]\n\n")).`then`()
        } else {
          val answer = if (status == 200) Json.obj(
            "id" -> "chatcmpl-1", "object" -> "chat.completion", "created" -> 1700000000, "model" -> "gpt-4o-mini",
            "choices" -> Json.arr(Json.obj("index" -> 0, "finish_reason" -> "stop", "message" -> Json.obj("role" -> "assistant", "content" -> content))),
            "usage" -> Json.obj("prompt_tokens" -> 10, "completion_tokens" -> 5, "total_tokens" -> 15),
          ) else Json.obj("error" -> Json.obj("message" -> "the server had an error"))
          response.status(status).addHeader("Content-Type", "application/json").sendString(Mono.just(answer.stringify)).`then`()
        }
      })
    )
  }

  val serving = new Upstream("serving", 200)
  val failing = new Upstream("failing", 500)

  def provider(id: String, kind: String, options: JsObject, connection: JsObject = Json.obj(), fallback: Option[String] = None): AiProvider =
    AiProvider(id = id, name = id, provider = kind, connection = connection, options = options, providerFallback = fallback)
  def llm(id: String, upstream: Upstream, fallback: Option[String] = None): AiProvider =
    provider(id, "openai", Json.obj("model" -> "gpt-4o-mini"), Json.obj("base_url" -> s"http://localhost:${upstream.port}/v1", "token" -> "sk-test", "timeout" -> 10000), fallback)
  def balancer(id: String, targets: String*): AiProvider = provider(id, "loadbalancer", Json.obj("refs" -> targets))
  def router(id: String, targets: String*): AiProvider = provider(id, "otoroshi", Json.obj("mode" -> "code-router", "code_router_refs" -> targets))

  // ids that do not meet the ones of another run
  val run: String = UUID.randomUUID().toString.take(8)
  def id(name: String): String = s"provider_${name}_$run"

  def ext: AiExtension = otoroshi.env.adminExtensions.extension[AiExtension].get
  val prompt = ChatPrompt(Seq(ChatMessage.userStrInput("hello")))

  // the providers are deleted once the test is done, which also stops a call that would go on without end
  def saved[A](providers: AiProvider*)(f: => A): A = {
    providers.foreach(p => assert(client.forLlmEntity("providers").upsertEntity(p).awaitf(10.seconds).createdOrUpdated, s"${p.name} should be saved"))
    await(2.seconds)
    try f finally providers.foreach(p => client.forLlmEntity("providers").deleteEntity(p).awaitf(10.seconds))
  }

  def call(provider: AiProvider, attrs: TypedMap = TypedMap.empty): Either[JsValue, String] = {
    given env: Env = otoroshi.env
    ext.states.provider(provider.id).get.getChatClient().get.call(prompt, attrs, Json.obj())(using ec, env).awaitf(15.seconds)
      .map(_.headGeneration.message.content)
  }

  def stream(provider: AiProvider): Either[JsValue, String] = {
    given env: Env = otoroshi.env
    ext.states.provider(provider.id).get.getChatClient().get.stream(prompt, TypedMap.empty, Json.obj())(using ec, env).awaitf(15.seconds)
      .map(_.runWith(Sink.seq)(using mat).awaitf(15.seconds).flatMap(_.choices.flatMap(_.delta.content)).mkString)
  }

  test("load balancers that only target each other answer an error") {
    val (a, b, c) = (balancer(id("a"), id("b")), balancer(id("b"), id("c")), balancer(id("c"), id("a")))
    saved(a, b, c) {
      Seq(Try(call(a)), Try(stream(a))).foreach { result =>
        assert(result.isSuccess, s"the call should end: $result")
        assert(result.get.isLeft, s"no provider can answer: $result")
      }
    }
  }

  test("a load balancer picks the targets that do not lead back to it") {
    val (a, b) = (balancer(id("a"), id("b")), balancer(id("b"), id("a"), id("llm")))
    saved(llm(id("llm"), serving), a, b) {
      (1 to 6).foreach(_ => assertEquals(call(a), Right("hello")))
      assertEquals(stream(a), Right("hello"))
      // one call after the other with the same attributes: each one has its own path
      val attrs = TypedMap.empty
      (1 to 4).foreach(_ => assertEquals(call(a, attrs), Right("hello")))
      (1 to 4).foreach(_ => assertEquals(call(b, attrs), Right("hello")))
    }
  }

  test("routers and load balancers that target each other are asked once each") {
    val (r1, r2, lb) = (router(id("r1"), id("r2"), id("lb")), router(id("r2"), id("r1"), id("lb")), balancer(id("lb"), id("r1"), id("r2")))
    saved(r1, r2, lb) {
      Seq(r1, r2, lb).foreach { p =>
        val result = Try(call(p))
        assert(result.isSuccess && result.get.isLeft, s"${p.name}: $result")
      }
    }
    val withLlm = router(id("r2"), id("r1"), id("llm"))
    saved(llm(id("llm"), serving), r1, withLlm, lb)(assertEquals(call(r1), Right("hello")))
  }

  test("what a router asks on its way does not lead back to it") {
    val classified = provider(id("auto"), "otoroshi", Json.obj("mode" -> "auto-router", "auto_router_refs" -> Seq(id("llm"), id("other")), "auto_router_classifier_ref" -> id("lb")))
    val fusion = provider(id("fusion"), "otoroshi", Json.obj("mode" -> "fusion-router", "fusion_router_refs" -> Seq(id("llm"), id("lb"))))
    saved(llm(id("llm"), serving), llm(id("other"), serving), classified, fusion, balancer(id("lb"), id("auto"), id("fusion"))) {
      assertEquals(call(classified), Right("hello"))
      assertEquals(call(fusion), Right("hello"))
    }
  }

  test("the classifier of a router does not fall back on the router") {
    val classified = provider(id("auto"), "otoroshi", Json.obj("mode" -> "auto-router", "auto_router_refs" -> Seq(id("llm"), id("other")), "auto_router_classifier_ref" -> id("broken")))
    saved(llm(id("llm"), serving), llm(id("other"), serving), classified, llm(id("broken"), failing, Some(id("auto")))) {
      failing.calls.set(0)
      assertEquals(call(classified), Right("hello"))
      assertEquals(failing.calls.get(), 1, "the router does not start again")
    }
  }

  test("the candidates of a router that fall back on it are asked once each") {
    val candidates = (1 to 6).map(i => llm(id(s"candidate$i"), failing, Some(id("router"))))
    // behind another router, or a load balancer, the call goes through the same one
    val providers = candidates ++ Seq(router(id("router"), candidates.map(_.id)*), router(id("outer"), id("router")), balancer(id("lb"), id("router")))
    saved(providers*) {
      providers.takeRight(3).foreach { p =>
        val attrs = TypedMap.empty
        (1 to 2).foreach { _ =>
          failing.calls.set(0)
          val result = Try(call(p, attrs))
          assert(result.isSuccess && result.get.isLeft, s"${p.name}: $result")
          assertEquals(failing.calls.get(), candidates.size, p.name)
        }
        failing.calls.set(0)
        assert(Try(stream(p)).toOption.exists(_.isLeft), p.name)
        assertEquals(failing.calls.get(), candidates.size, s"${p.name}, streamed")
      }
      // called without the router, one of them falls back on it: the others are its candidates
      failing.calls.set(0)
      assert(call(candidates.head).isLeft)
      assertEquals(failing.calls.get(), candidates.size + 1)
    }
    saved((candidates :+ llm(id("llm"), serving) :+ router(id("router"), (candidates.map(_.id) :+ id("llm"))*))*) {
      failing.calls.set(0)
      assertEquals(call(providers(candidates.size)), Right("hello"))
      assertEquals(failing.calls.get(), candidates.size)
    }
  }

  test("a target can fall back on its load balancer, which picks another one") {
    val lb = balancer(id("lb"), id("broken"), id("llm"))
    saved(llm(id("broken"), failing, Some(id("lb"))), llm(id("llm"), serving), lb) {
      failing.calls.set(0)
      (1 to 6).foreach(_ => assertEquals(call(lb), Right("hello")))
      assert(failing.calls.get() > 0, "the first target should have been picked")
    }
    // and nobody turns round when none of them answers
    val none = balancer(id("lb"), id("broken"), id("broken2"))
    saved(llm(id("broken"), failing, Some(id("lb"))), llm(id("broken2"), failing, Some(id("lb"))), none) {
      failing.calls.set(0)
      val result = Try(call(none))
      assert(result.isSuccess && result.get.isLeft, s"$result")
      assert(failing.calls.get() <= 4, s"${failing.calls.get()} calls")
    }
  }

  test("the calls made through many routers that target each other are bounded") {
    val ids = (1 to 7).map(i => id(s"dense$i"))
    val routers = ids.map(i => router(i, (id("broken") +: ids.filterNot(_ == i))*))
    saved((llm(id("broken"), failing) +: routers)*) {
      failing.calls.set(0)
      val result = Try(call(routers.head))
      assert(result.isSuccess && result.get.isLeft, s"$result")
      assert(failing.calls.get() <= RoutingPath.maxHops, s"${failing.calls.get()} calls")
    }
  }

  test("the models of load balancers that target each other are listed once") {
    val a = provider(id("a"), "loadbalancer", Json.obj("refs" -> Json.arr(id("b"), Json.obj("ref" -> id("llm"), "model" -> "model-a"))))
    val b = provider(id("b"), "loadbalancer", Json.obj("refs" -> Json.arr(id("a"), Json.obj("ref" -> id("llm"), "model" -> "model-b"))))
    saved(llm(id("llm"), serving), a, b) {
      given env: Env = otoroshi.env
      val attrs = TypedMap.empty
      (1 to 2).foreach { _ =>
        val models = Try(ext.states.provider(a.id).get.getChatClient().get.listModels(raw = false, attrs)(using ec).awaitf(10.seconds))
        assert(models.isSuccess, s"the listing should end: $models")
        assertEquals(models.get.toOption.map(_.toSet), Some(Set("model-a", "model-b")))
      }
    }
  }
}
