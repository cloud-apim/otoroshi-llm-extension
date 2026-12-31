package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.entities.EntityRights
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.extensions.{AdminExtensionBackofficeAuthRoute, AdminExtensionRouterContext}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.McpRespEndpoint
import play.api.libs.json.*
import play.api.libs.typedmap.TypedMap as PlayTypedMap
import play.api.mvc.request.{RemoteConnection, RequestFactory, RequestTarget}
import play.api.mvc.{Headers, RequestHeader, Result}
import reactor.core.publisher.Mono

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.Future
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

// The pages of the backoffice try the entities they edit: the one of a form with the rights to save it, a saved one with
// the right to read it
class BackofficeRightsSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  def ext: AiExtension = otoroshi.env.adminExtensions.extension[AiExtension].get
  given env: Env = otoroshi.env

  // "<path> <credentials>" of the calls received. The first segment of the path tells the saved entity from the form
  val received = new ConcurrentLinkedQueue[String]()
  def calls(): Seq[String] = { val all = received.asScala.toSeq; received.clear(); all }

  val (upstream, _) = createTestServer("backoffice-upstream", (req, response) => {
    val path = req.uri().takeWhile(_ != '?')
    val from = path.split("/").filter(_.nonEmpty).headOption.getOrElse("")
    val headers = req.requestHeaders()
    received.add(s"$path ${Option(headers.get("Authorization")).orElse(Option(headers.get("xi-api-key"))).getOrElse("-")}")
    val answer =
      if (path.endsWith("/models")) Json.obj("object" -> "list", "data" -> Json.arr(Json.obj("id" -> s"$from-model", "object" -> "model")))
      else if (path.endsWith("/voices")) Json.obj("voices" -> Json.arr(Json.obj("voice_id" -> from, "name" -> from)))
      else if (path.endsWith("/chat/completions")) Json.obj(
        "id" -> "chatcmpl", "object" -> "chat.completion", "created" -> 1700000000, "model" -> "gpt-4o-mini",
        "choices" -> Json.arr(Json.obj("index" -> 0, "message" -> Json.obj("role" -> "assistant", "content" -> s"hello from $from"), "finish_reason" -> "stop")),
        "usage" -> Json.obj("prompt_tokens" -> 1, "completion_tokens" -> 1, "total_tokens" -> 2),
      )
      else Json.obj("from" -> from)
    req.receive().aggregate().asString().defaultIfEmpty("").flatMap { _ =>
      response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(answer.stringify)).`then`()
    }
  })

  def loc(tenant: String): JsObject = Json.obj("tenant" -> tenant, "teams" -> Json.arr("default"))

  def provider(id: String, tenant: String, from: String = "saved", token: String = "saved-token"): JsObject = Json.obj(
    "_loc" -> loc(tenant),
    "id" -> id,
    "name" -> id,
    "provider" -> "openai",
    "connection" -> Json.obj("base_url" -> s"http://localhost:$upstream/$from/v1", "token" -> token, "timeout" -> 10000),
    "options" -> Json.obj("model" -> "gpt-4o-mini"),
  )

  def function(id: String, tenant: String): JsObject = Json.obj(
    "_loc" -> loc(tenant),
    "id" -> id,
    "name" -> id,
    "parameters" -> Json.obj(),
    "backend" -> Json.obj("kind" -> "Http", "options" -> Json.obj("url" -> s"http://localhost:$upstream/function", "method" -> "GET")),
  )

  def audioModel(id: String, tenant: String): JsObject = Json.obj(
    "_loc" -> loc(tenant),
    "id" -> id,
    "name" -> id,
    "provider" -> "elevenlabs",
    "config" -> Json.obj("connection" -> Json.obj("base_url" -> s"http://localhost:$upstream/form", "token" -> "a-token")),
  )

  def mcpServer(id: String, tenant: String): JsObject = Json.obj("_loc" -> loc(tenant), "id" -> id, "name" -> id, "enabled" -> true)

  def route(id: String, tenant: String): JsObject = Json.obj(
    "_loc" -> loc(tenant),
    "id" -> id,
    "name" -> id,
    "enabled" -> true,
    "frontend" -> Json.obj("domains" -> Json.arr(s"$id.oto.tools")),
    "backend" -> Json.obj("targets" -> Json.arr(Json.obj("hostname" -> "localhost", "port" -> upstream, "tls" -> false))),
    "plugins" -> Json.arr(Json.obj("plugin" -> NgPluginHelper.pluginId[McpRespEndpoint], "enabled" -> true, "config" -> Json.obj("server_ref" -> "mcp-acme"))),
  )

  override def beforeAll(): Unit = {
    super.beforeAll()
    def save(group: String, plural: String, entity: JsObject): Unit = {
      val resp = client.forEntity(group, "v1", plural).upsertRaw(entity.select("id").asString, entity).awaitf(20.seconds)
      assert(resp.createdOrUpdated, resp.state)
    }
    def saveAi(plural: String, entity: JsObject): Unit = save("ai-gateway.extensions.cloud-apim.com", plural, entity)
    Seq(provider("provider-acme", "acme"), provider("provider-umbrella", "umbrella")).foreach(saveAi("providers", _))
    Seq(function("function-acme", "acme"), function("function-umbrella", "umbrella")).foreach(saveAi("tool-functions", _))
    Seq(audioModel("audio-acme", "acme"), audioModel("audio-umbrella", "umbrella")).foreach(saveAi("audio-models", _))
    Seq(mcpServer("mcp-acme", "acme"), mcpServer("mcp-umbrella", "umbrella")).foreach(saveAi("mcp-virtual-servers", _))
    Seq(route("route-acme", "acme"), route("route-umbrella", "umbrella")).foreach(save("proxy.otoroshi.io", "routes", _))
    await(6.seconds)
  }

  def user(rights: JsObject*): Option[BackOfficeUser] = BackOfficeUser(
    randomId = "user", name = "user", email = "user@acme.io", profile = Json.obj(), authConfigId = "none", simpleLogin = false,
    tags = Seq.empty, metadata = Map.empty, rights = UserRights(rights.map(r => UserRight.format.reads(r).get)),
    location = EntityLocation.default, adminEntityValidators = Map.empty,
  ).some

  val superAdmin = user(Json.obj("tenant" -> "*:rw", "teams" -> Json.arr("*:rw")))
  val writer = user(Json.obj("tenant" -> "acme:rw", "teams" -> Json.arr("*:rw")))
  val reader = user(Json.obj("tenant" -> "acme:r", "teams" -> Json.arr("*:r")))
  val stranger = user(Json.obj("tenant" -> "umbrella:rw", "teams" -> Json.arr("*:rw")))
  // everything of the organization, but its prompts only for the kinds
  val prompts = user(Json.obj("tenant" -> "acme:rw", "teams" -> Json.arr("*:rw"), "authorized_entities_read" -> Json.arr("prompts"), "authorized_entities_write" -> Json.arr("prompts")))

  type Handler = (AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], RequestHeader, Option[BackOfficeUser], Option[Source[ByteString, ?]]) => Future[Result]

  def call(handler: Handler, caller: Option[BackOfficeUser], body: JsValue = JsNull, query: Map[String, String] = Map.empty): (Int, JsValue) = {
    val request = RequestFactory.plain.createRequestHeader(
      RemoteConnection("127.0.0.1", secure = false, None), "POST", RequestTarget("/", "/", query.view.mapValues(v => Seq(v)).toMap), "HTTP/1.1", Headers(), PlayTypedMap.empty,
    )
    val result = handler(null, request, caller, Some(Source.single(body.stringify.byteString))).awaitf(20.seconds)
    (result.header.status, result.body.dataStream.runWith(Sink.fold(ByteString.empty)(_ ++ _)).awaitf(10.seconds).utf8String.parseJson)
  }

  def testProvider(form: JsObject, caller: Option[BackOfficeUser]): (Int, JsValue) = call(ext.handleProviderTest, caller, Json.obj(
    "provider" -> form.select("id").asValue, "edited" -> form, "history" -> Json.arr(Json.obj("role" -> "user", "content" -> "hi")),
  ))

  def models(form: JsObject, caller: Option[BackOfficeUser]): (Int, JsValue) = call(ext.handleProviderModelsFetch, caller, form, Map("force" -> "true"))

  val home: String = sys.env("HOME")
  def form(id: String, tenant: String): JsObject = provider(id, tenant, "form", "${vault://env/HOME}")

  test("the provider of a form is tried by who can save it, with what its vault references stand for") {
    Seq(superAdmin, writer).foreach { caller =>
      val (status, answer) = testProvider(form("provider-acme", "acme"), caller)
      assertEquals(status, 200)
      assert(answer.stringify.contains("hello from form"), answer.stringify)
      assertEquals(calls(), Seq(s"/form/v1/chat/completions Bearer $home"))
      assertEquals(models(form("provider-new", "acme"), caller)._2.select("models").as[Seq[String]], Seq("form-model"))
      assertEquals(calls(), Seq(s"/form/v1/models Bearer $home"))
    }
  }

  test("who can only read a provider tries the saved one") {
    val (status, answer) = testProvider(form("provider-acme", "acme"), reader)
    assertEquals(status, 200)
    assert(answer.stringify.contains("hello from saved"), answer.stringify)
    assertEquals(calls(), Seq("/saved/v1/chat/completions Bearer saved-token"))
    assertEquals(models(form("provider-acme", "acme"), reader)._2.select("models").as[Seq[String]], Seq("saved-model"))
    assertEquals(calls(), Seq("/saved/v1/models Bearer saved-token"))
  }

  test("a provider that can neither be saved nor read is not tried") {
    val refused = Seq(
      "a reader, on a provider that is not saved" -> (form("provider-new", "acme"), reader),
      "another organization" -> (form("provider-acme", "acme"), stranger),
      "the id of a provider of another organization" -> (form("provider-umbrella", "acme"), writer),
      "no organization, so the default one" -> (form("provider-new", "acme") - "_loc", writer),
      "rights on other kinds" -> (form("provider-acme", "acme"), prompts),
      "nobody" -> (form("provider-acme", "acme"), None),
    )
    refused.foreach { case (name, (entity, caller)) =>
      Seq(testProvider(entity, caller), models(entity, caller)).foreach { case (status, answer) =>
        assertEquals(status, 403, name)
        assertEquals(answer, Json.obj("done" -> false, "error" -> "you need the right to write this provider to try it"), name)
      }
    }
    assertEquals(calls(), Seq.empty)
  }

  test("prompts, templates and contexts are tried with the providers the user can read") {
    def tryAll(id: String, caller: Option[BackOfficeUser]): Seq[JsValue] = Seq(
      call(ext.handlePromptTest, caller, Json.obj("provider" -> id, "prompt" -> "hi")),
      call(ext.handleTemplateTest, caller, Json.obj("provider" -> id, "template" -> """[{"role":"user","content":"hi"}]""")),
      call(ext.handleContextTest, caller, Json.obj("provider" -> id, "context" -> Json.arr(Json.obj("role" -> "system", "content" -> "hi")), "role" -> "user", "content" -> "hi")),
    ).map(_._2)
    val notFound = Json.obj("done" -> false, "error" -> "no provider found")
    Seq(superAdmin, writer, reader).foreach(caller => tryAll("provider-acme", caller).foreach(r => assertEquals(r.select("done").asOpt[Boolean], Some(true), r.stringify)))
    assertEquals(calls().size, 9)
    assertEquals(tryAll("provider-umbrella", writer), Seq.fill(3)(notFound))
    Seq(stranger, prompts, None).foreach(caller => assertEquals(tryAll("provider-acme", caller), Seq.fill(3)(notFound)))
    assertEquals(calls(), Seq.empty)
  }

  test("a function is run by who can save it") {
    def run(id: String, tenant: String, caller: Option[BackOfficeUser]): Int =
      call(ext.handleFunctionTest, caller, Json.obj("function" -> function(id, tenant), "parameters" -> "{}"))._1
    assertEquals(Seq(superAdmin, writer).map(run("function-acme", "acme", _)), Seq(200, 200))
    assertEquals(run("function-new", "acme", writer), 200)
    assertEquals(calls(), Seq.fill(3)("/function -"))
    assertEquals(Seq(reader, stranger, prompts, None).map(run("function-acme", "acme", _)), Seq(403, 403, 403, 403))
    assertEquals(run("function-umbrella", "acme", writer), 403)
    assertEquals(run("function-new", "umbrella", writer), 403)
    assertEquals(calls(), Seq.empty)
  }

  test("the voices of an audio model are listed by who can save it") {
    def voices(id: String, tenant: String, caller: Option[BackOfficeUser]): Int = call(ext.handleGenAudioVoicesFetch, caller, audioModel(id, tenant))._1
    assertEquals(Seq(superAdmin, writer).map(voices("audio-acme", "acme", _)), Seq(200, 200))
    assertEquals(calls(), Seq.fill(2)("/form/v2/voices a-token"))
    assertEquals(Seq(reader, stranger, prompts, None).map(voices("audio-acme", "acme", _)), Seq(403, 403, 403, 403))
    assertEquals(voices("audio-umbrella", "acme", writer), 403)
    assertEquals(calls(), Seq.empty)
  }

  test("the routes that expose an mcp server are the ones the user can read") {
    def routes(server: String, caller: Option[BackOfficeUser]): (Int, Set[String]) = {
      val (status, answer) = call(ext.handleMcpExpositionRoutesScan, caller, query = Map("server" -> server))
      (status, answer.select("candidates").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map(_.select("route_id").asString).toSet)
    }
    assertEquals(routes("mcp-acme", superAdmin), (200, Set("route-acme", "route-umbrella")))
    assertEquals(routes("mcp-acme", reader), (200, Set("route-acme")))
    assertEquals(routes("mcp-acme", stranger), (403, Set.empty[String]))
    assertEquals(routes("mcp-umbrella", reader), (403, Set.empty[String]))
  }

  test("the rights on an entity follow its organization, its teams and its kind") {
    def rights(caller: Option[BackOfficeUser]): (Boolean, Boolean) = {
      val r = EntityRights.of(ext.states.provider("provider-acme").get, caller)
      (r.canRead, r.canWrite)
    }
    assertEquals(rights(superAdmin), (true, true))
    assertEquals(rights(writer), (true, true))
    assertEquals(rights(reader), (true, false))
    assertEquals(rights(stranger), (false, false))
    assertEquals(rights(prompts), (false, false))
    assertEquals(rights(user(Json.obj("tenant" -> "acme:rw", "teams" -> Json.arr("another:rw")))), (false, false))
    assertEquals(rights(user(Json.obj("tenant" -> "acme:rw", "teams" -> Json.arr("*:rw"), "authorized_entities_read" -> Json.arr("*"), "authorized_entities_write" -> Json.arr("prompts")))), (true, false))
    assertEquals(rights(None), (false, false))
  }
}
