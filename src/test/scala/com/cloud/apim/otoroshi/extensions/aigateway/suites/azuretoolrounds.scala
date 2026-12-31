package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.providers.*
import com.cloud.apim.otoroshi.extensions.aigateway.*
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import com.cloud.apim.otoroshi.extensions.aigateway.entities.ProviderMcpTools
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.libs.ws.WSResponse

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.DurationInt
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*

// The url of an Azure OpenAI resource is made of its name, no call can be sent to a server of the suite: the calls
// are answered by the api itself. The model asks for a tool each time it is allowed to.
class AzureToolRoundsSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  class AlwaysCallingTools extends AzureOpenAiApi("res", "dep", "v1", Some("key"), None, 30.seconds, otoroshi.env) {
    val bodies = new ConcurrentLinkedQueue[JsValue]()

    // stops a run that goes past any limit of the suite
    private def received(body: Option[JsValue]): Boolean = {
      bodies.add(body.get)
      if (bodies.size() > 50) sys.error("too many rounds")
      !body.get.select("tool_choice").asOptString.contains("none")
    }
    private val toolCall = Json.obj("index" -> 0, "id" -> "call_1", "type" -> "function", "function" -> Json.obj("name" -> "search___unknown", "arguments" -> "{}"))

    override def call(method: String, path: String, body: Option[JsValue], acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, AzureOpenAiApiResponse]] = {
      val choice = if (received(body)) Json.obj("finish_reason" -> "tool_calls", "message" -> Json.obj("role" -> "assistant", "tool_calls" -> Json.arr(toolCall)))
                   else Json.obj("finish_reason" -> "stop", "message" -> Json.obj("role" -> "assistant", "content" -> "done"))
      AzureOpenAiApiResponse(200, Map.empty, Json.obj("choices" -> Json.arr(choice))).rightf
    }

    private def chunk(delta: JsObject, finish: JsValue): AzureOpenAiChatResponseChunk =
      AzureOpenAiChatResponseChunk(Json.obj("id" -> "1", "choices" -> Json.arr(Json.obj("delta" -> delta, "finish_reason" -> finish))))

    override def stream(method: String, path: String, body: Option[JsValue], acc: UsageAccumulator)(using ec: ExecutionContext): Future[Either[JsValue, (Source[AzureOpenAiChatResponseChunk, ?], WSResponse)]] = {
      val chunks = if (received(body)) List(
        chunk(Json.obj("role" -> "assistant", "tool_calls" -> Json.arr(toolCall)), JsNull), chunk(Json.obj(), JsString("tool_calls")), chunk(Json.obj(), JsNull),
      ) else List(chunk(Json.obj("content" -> "done"), JsNull), chunk(Json.obj(), JsString("stop")))
      (Source(chunks), null.asInstanceOf[WSResponse]).rightf
    }
  }

  val body: JsObject = Json.obj("messages" -> Json.arr(), "tools" -> Json.arr(Json.obj("type" -> "function", "function" -> Json.obj("name" -> "search___unknown"))))

  // the rounds that were asked without their tools: the last one only
  def check(api: AlwaysCallingTools, rounds: Int): Unit = {
    val choices = api.bodies.asScala.toSeq.map(_.select("tool_choice").asOptString)
    assertEquals(choices, Seq.fill(rounds)(Option.empty[String]) :+ Some("none"))
  }

  test("a call runs the tools of the model for max_function_calls rounds, then asks for its answer") {
    val api = new AlwaysCallingTools
    val resp = api.callWithToolSupport("POST", "/chat/completions", Some(body), ProviderMcpTools.none, TypedMap.empty, Map.empty, 3, 0, new UsageAccumulator())(using ec).awaitf(30.seconds)
    assertEquals(resp.toOption.get.body.at("choices.0.message.content").asOptString, Some("done"))
    check(api, 3)
  }

  test("a stream does the same") {
    val api = new AlwaysCallingTools
    val chunks = api.streamWithToolSupport("POST", "/chat/completions", Some(body), ProviderMcpTools.none, TypedMap.empty, Map.empty, 3, 0, new UsageAccumulator())(using ec)
      .awaitf(30.seconds).toOption.get._1.runWith(Sink.seq)(using mat).awaitf(30.seconds)
    assertEquals(chunks.flatMap(_.choices.flatMap(_.delta).flatMap(_.content)).mkString, "done")
    check(api, 3)
  }

  test("a call without tools is sent as it is") {
    val api = new AlwaysCallingTools
    api.callWithToolSupport("POST", "/chat/completions", Some(body - "tools"), ProviderMcpTools.none, TypedMap.empty, Map.empty, 0, 0, new UsageAccumulator())(using ec).awaitf(30.seconds)
    assertEquals(api.bodies.asScala.toSeq, Seq[JsValue](body - "tools"))
  }

  test("max_function_calls is read from the options of the provider") {
    assertEquals(AzureOpenAiChatClientOptions.fromJson(Json.obj("max_function_calls" -> 3)).maxFunctionCalls, 3)
    assertEquals(AzureOpenAiChatClientOptions.fromJson(Json.obj()).maxFunctionCalls, 10)
    assertEquals(AzureOpenAiChatClientOptions.fromJson(AzureOpenAiChatClientOptions(maxFunctionCalls = 4).json).maxFunctionCalls, 4)
  }
}
