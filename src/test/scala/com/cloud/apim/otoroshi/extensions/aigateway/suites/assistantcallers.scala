package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, PersistentMemory}
import org.apache.pekko.stream.scaladsl.Source
import org.joda.time.DateTime
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.AssistantMcpEndpoint
import play.api.libs.json.*
import play.api.libs.typedmap.TypedMap
import play.api.mvc.Headers
import play.api.mvc.request.{RemoteConnection, RequestFactory, RequestTarget}
import reactor.core.publisher.Mono

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt

// The calls the assistant makes to the admin api: what they can do depends on its api key and on who it works for.
class AssistantCallersSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  given env: Env = otoroshi.env
  def ext: AiExtension = env.adminExtensions.extension[AiExtension].get

  // ------------------------------------------------------------------------------------------------ the model

  // the requests the model wants to send to the admin api, and what it was last asked
  val wanted = new AtomicReference[JsArray](Json.arr())
  val asked = new AtomicReference[JsValue](JsNull)

  // it calls `execute` once, then answers with what the tool gave
  val (modelPort, _) = createTestServerWithRoutes("assistant-model", routes => routes.post("/v1/chat/completions", (req, response) => req.receive().aggregate().asString().flatMap { raw =>
    val body = Json.parse(raw)
    asked.set(body)
    val last = body.select("messages").as[Seq[JsObject]].last
    val answer = if (last.select("role").asString == "tool" || wanted.get().value.isEmpty) Json.obj("role" -> "assistant", "content" -> last.select("content").asString)
    else Json.obj("role" -> "assistant", "content" -> "", "tool_calls" -> Json.arr(Json.obj(
      "id" -> "call_1", "type" -> "function", "function" -> Json.obj("name" -> "execute", "arguments" -> Json.obj("requests" -> wanted.get()).stringify),
    )))
    response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(Json.obj(
      "id" -> "chatcmpl-1", "object" -> "chat.completion", "created" -> 1700000000, "model" -> "a-model",
      "choices" -> Json.arr(Json.obj("index" -> 0, "finish_reason" -> "stop", "message" -> answer)),
      "usage" -> Json.obj("prompt_tokens" -> 1, "completion_tokens" -> 1, "total_tokens" -> 2),
    ).stringify)).`then`()
  }))

  // ------------------------------------------------------------------------------------------------ the entities

  def location(tenant: String, teams: String*): EntityLocation = EntityLocation(TenantId(tenant), teams.map(TeamId.apply))

  def provider(id: String, loc: EntityLocation, metadata: Map[String, String] = Map.empty, memory: Option[String] = None): AiProvider = AiProvider(
    id = id, name = id, provider = "openai", location = loc, metadata = metadata, memory = memory,
    connection = Json.obj("base_url" -> s"http://localhost:$modelPort/v1", "token" -> "sk-test", "timeout" -> 10000),
    options = Json.obj("model" -> "a-model"),
  )

  def adminApikey(id: String, loc: EntityLocation, rights: Option[UserRights]): ApiKey = ApiKey(
    clientId = id, clientSecret = s"$id-secret", clientName = id, location = loc,
    authorizedEntities = Seq(ServiceGroupIdentifier(env.backOfficeGroupId)),
    metadata = rights.map(r => Map("otoroshi-access-rights" -> r.json.stringify)).getOrElse(Map.empty),
  )

  def rights(tenant: String, teams: String*): UserRights = UserRights.varargs(UserRight(TenantAccess(tenant), teams.map(t => TeamAccess(t))))

  val memory = PersistentMemory(EntityLocation.default, "assistant-memory", "assistant-memory", "", Seq.empty, Map.empty, "local", Json.obj("options" -> Json.obj()))

  // the owner of a personal admin api key, with rights a route of the team one could use
  lazy val bob = SimpleOtoroshiAdmin(
    username = "bob@acme.io", password = "--", label = "bob", createdAt = new DateTime(1700000000000L), typ = OtoroshiAdminType.SimpleAdmin,
    metadata = Map.empty, rights = rights("acme:rw", "one:rw"), location = location("acme", "one"), adminEntityValidators = Map.empty,
  )

  override def beforeAll(): Unit = {
    super.beforeAll()
    env.datastores.simpleAdminDataStore.registerUser(bob).awaitf(10.seconds)
    Seq(
      provider("assistant", EntityLocation.default),
      provider("assistant-with-memory", EntityLocation.default, memory = Some(memory.id)),
      provider("marked", EntityLocation.default, metadata = Map("otoroshi_assistant" -> "true")),
      provider("acme-one", location("acme", "one")),
      provider("acme-two", location("acme", "two")),
      provider("umbrella-one", location("umbrella", "one")),
    ).foreach(p => assert(client.forLlmEntity("providers").upsertEntity(p).awaitf(10.seconds).createdOrUpdated, p.id))
    assert(client.forLlmEntity("persistent-memories").upsertEntity(memory).awaitf(10.seconds).createdOrUpdated)
    Seq(
      adminApikey("everything", EntityLocation.default, None),
      adminApikey("acme-writer", location("acme", "one"), Some(rights("acme:rw", "*:rw"))),
      adminApikey("acme-reader", location("acme", "one"), Some(rights("acme:r", "*:r"))),
      adminApikey("acme-team-one", location("acme", "one"), Some(rights("acme:rw", "one:rw"))),
      adminApikey("acme-everything", location("acme", "one"), None),
      adminApikey("acme-all-organizations", location("acme", "one"), Some(rights("*:rw", "one:rw"))),
      adminApikey("acme-team-two", location("acme", "two"), Some(rights("acme:rw", "one:rw"))),
      adminApikey("umbrella-everything", location("umbrella", "one"), None),
      adminApikey("shared", location("*", "*"), Some(rights("acme:r", "one:r"))),
      adminApikey("personal", location("acme", "one"), Some(UserRights.empty)).applyOn(k => k.copy(metadata = k.metadata ++ PersonalAdminApikeyOwner.of(bob).metadata)),
    ).foreach(k => assert(client.forEntity("apim.otoroshi.io", "v1", "apikeys").upsertEntity(k).awaitf(10.seconds).createdOrUpdated, k.clientId))
    routes.values.foreach(r => assert(client.forEntity("proxy.otoroshi.io", "v1", "routes").upsertEntity(r).awaitf(10.seconds).createdOrUpdated, r.id))
    await(5.seconds)
  }

  def settings(json: JsObject): Unit = {
    val config = env.datastores.globalConfigDataStore.latest()
    val all = Json.obj("enabled" -> true, "provider" -> "assistant", "allow_api_usage" -> true, "allow_api_write" -> true, "allow_api_delete" -> true) ++ json
    assert(config.copy(extensions = config.extensions + ("cloud-apim_extensions_LlmExtension" -> Json.obj("otoroshiassistant" -> all))).save().awaitf(10.seconds))
    await(500.millis)
  }

  def get(name: String, url: String): JsObject = Json.obj("name" -> name, "method" -> "GET", "url" -> url)
  val providers = "/apis/ai-gateway.extensions.cloud-apim.com/v1/providers"

  def bodyOf(result: JsValue, name: String): JsValue = result.select(name).select("body").asOptString.map(Json.parse).getOrElse(result.select(name).select("body").asValue)
  def statusOf(result: JsValue, name: String): Int = result.select(name).select("status").asInt

  // the ids an `execute` listing the providers gave
  def listed(result: JsValue): Set[String] = bodyOf(result, "list").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map(_.select("id").asString).toSet

  // ------------------------------------------------------------------------------------------------ the backoffice

  def user(name: String, rights: UserRights): BackOfficeUser = BackOfficeUser(
    randomId = name, name = name, email = s"$name@acme.io", profile = Json.obj("email" -> s"$name@acme.io"), authConfigId = "none", simpleLogin = true,
    tags = Seq.empty, metadata = Map.empty, rights = rights, adminEntityValidators = Map.empty,
  )
  val superAdmin = user("root", UserRights.superAdmin)
  val writer = user("writer", rights("acme:rw", "one:rw"))
  val reader = user("reader", rights("acme:r", "*:r"))
  val stranger = user("stranger", rights("umbrella:rw", "*:rw"))

  // the status and the answer of the assistant to a user of the backoffice
  def chat(caller: Option[BackOfficeUser], tenant: String, message: String): (Int, JsValue) = {
    val request = RequestFactory.plain.createRequestHeader(
      RemoteConnection("127.0.0.1", secure = false, None), "POST", RequestTarget("/", "/", Map.empty), "HTTP/1.1", Headers("Otoroshi-Tenant" -> tenant), TypedMap.empty,
    )
    val body = Json.obj("stream" -> false, "messages" -> Json.arr(Json.obj("role" -> "user", "content" -> message))).stringify.byteString
    val result = ext.assistant.handleAssistantCompletion(null, request, caller, Some(Source.single(body))).awaitf(30.seconds)
    (result.header.status, result.body.consumeData.awaitf(10.seconds).utf8String.parseJson)
  }

  def answer(caller: BackOfficeUser, tenant: String, requests: JsObject*): String = {
    wanted.set(JsArray(requests))
    val (status, json) = chat(Some(caller), tenant, "do it")
    assertEquals(status, 200, json.stringify)
    json.select("choices").as[Seq[JsObject]].head.select("message").select("content").asString
  }
  def execute(caller: BackOfficeUser, tenant: String, requests: JsObject*): JsValue = Json.parse(answer(caller, tenant, requests*))

  test("the assistant reads what its user can read") {
    settings(Json.obj("apikey" -> "everything"))
    val list = get("list", providers)
    assertEquals(listed(execute(reader, "acme", list)), Set("acme-one", "acme-two"))
    assertEquals(listed(execute(writer, "acme", list)), Set("acme-one"))
    assertEquals(listed(execute(stranger, "umbrella", list)), Set("umbrella-one"))
    assertEquals(listed(execute(stranger, "acme", list)), Set.empty[String], "the organization asked for gives no right")
    assert(Set("assistant", "acme-one", "acme-two", "umbrella-one").subsetOf(listed(execute(superAdmin, "default", list))))
  }

  test("the assistant writes what its user can write") {
    settings(Json.obj("apikey" -> "everything"))
    def statuses(caller: BackOfficeUser, id: String, loc: EntityLocation): (Int, Int) = {
      val result = execute(caller, "acme",
        Json.obj("name" -> "create", "method" -> "POST", "url" -> providers, "body" -> provider(id, loc).json),
        Json.obj("name" -> "delete", "method" -> "DELETE", "url" -> s"$providers/$id"),
      )
      (statusOf(result, "create"), statusOf(result, "delete"))
    }
    def refused(statuses: (Int, Int)): Boolean = statuses._1 >= 400 && statuses._2 >= 400
    assertEquals(statuses(writer, "acme-new", location("acme", "one"))._1, 201)
    assert(refused(statuses(writer, "umbrella-new", location("umbrella", "one"))))
    assert(refused(statuses(reader, "acme-other", location("acme", "one"))))
    val result = execute(reader, "acme", Json.obj("name" -> "delete", "method" -> "DELETE", "url" -> s"$providers/acme-one"), get("config", "/api/globalconfig"))
    assertEquals(statusOf(result, "delete"), 401)
    assertEquals(statusOf(result, "config"), 403, "only the super admins read the danger zone")
    assertEquals(statusOf(execute(superAdmin, "default", get("config", "/api/globalconfig")), "config"), 200)
  }

  test("the api key of the settings still limits what the assistant does") {
    settings(Json.obj("apikey" -> "acme-writer"))
    val list = get("list", providers)
    assertEquals(listed(execute(superAdmin, "acme", list)), Set("acme-one", "acme-two"))
    assertEquals(listed(execute(writer, "acme", list)), Set("acme-one"))
    assertEquals(listed(execute(stranger, "umbrella", list)), Set.empty[String])
    assertEquals(statusOf(execute(superAdmin, "default", get("config", "/api/globalconfig")), "config"), 403)
    settings(Json.obj("apikey" -> "acme-reader"))
    val result = execute(writer, "acme", list, Json.obj("name" -> "delete", "method" -> "DELETE", "url" -> s"$providers/acme-one"))
    assertEquals(listed(result), Set("acme-one"))
    assertEquals(statusOf(result, "delete"), 401)
  }

  test("the query of a request is sent with it") {
    settings(Json.obj("apikey" -> "everything"))
    val result = execute(superAdmin, "default", get("list", s"$providers?fields=id&filter.id=acme-one"))
    assertEquals(listed(result), Set("acme-one"))
  }

  test("without an api key in its settings, the assistant does not call the admin api") {
    Seq(Json.obj(), Json.obj("apikey" -> ""), Json.obj("apikey" -> "gone")).foreach { json =>
      settings(json)
      assert(answer(superAdmin, "default", get("list", providers)).startsWith("Error: admin API credentials are not configured"), json.stringify)
    }
  }

  test("the provider of the assistant is the one of its settings") {
    settings(Json.obj("provider" -> JsNull))
    assertEquals(ext.assistant.isEnabled, false)
    settings(Json.obj("provider" -> "assistant"))
    assertEquals(ext.assistant.isEnabled, true)
    assertEquals(chat(None, "default", "hello")._1, 401)
  }

  test("each user has a conversation of their own in the memory of the provider") {
    settings(Json.obj("provider" -> "assistant-with-memory"))
    wanted.set(Json.arr())
    chat(Some(writer), "acme", "the first question of the writer")
    chat(Some(reader), "acme", "the question of the reader")
    assert(!asked.get().stringify.contains("of the writer"), asked.get().stringify)
    chat(Some(writer), "acme", "the second question of the writer")
    assert(asked.get().stringify.contains("the first question of the writer"), asked.get().stringify)
    assert(!asked.get().stringify.contains("of the reader"), asked.get().stringify)
  }

  // ------------------------------------------------------------------------------------------------ the mcp endpoint

  // one for each location and api key the tests use
  lazy val routes: Map[(EntityLocation, String), NgRoute] = (for {
    loc <- Seq(location("acme", "one"), location("acme", "one", "two"), location("acme", "*"), location("*", "one"), location("umbrella", "one"), EntityLocation.default)
    key <- Seq("", "gone", "everything", "acme-team-one", "acme-writer", "acme-everything", "acme-all-organizations", "acme-team-two", "umbrella-everything", "shared", "personal")
  } yield (loc, key)).zipWithIndex.map { case ((loc, key), idx) =>
    (loc, key) -> NgRoute(
      location = loc, id = s"assistant-mcp-$idx", name = s"assistant mcp $idx", description = "", tags = Seq.empty, metadata = Map.empty,
      enabled = true, debugFlow = false, capture = false, exportReporting = false,
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"assistant-mcp-$idx.oto.tools"))),
      backend = NgBackend.empty.copy(targets = Seq(NgTarget.default)),
      plugins = NgPlugins(Seq(NgPluginInstance(
        plugin = s"cp:${classOf[AssistantMcpEndpoint].getName}",
        config = NgPluginInstanceConfig(Json.obj("apikey" -> key, "allow_api_usage" -> true, "allow_api_write" -> true, "allow_api_delete" -> true)),
      ))),
    )
  }.toMap

  // what the tool gives to whoever calls the route of a location with this api key
  def tool(loc: EntityLocation, key: String, name: String, arguments: JsObject): String = {
    val resp = client.call("POST", s"http://${routes((loc, key)).frontend.domains.head.raw}:$port/", Map.empty, Some(Json.obj(
      "jsonrpc" -> "2.0", "id" -> 1, "method" -> "tools/call", "params" -> Json.obj("name" -> name, "arguments" -> arguments),
    ))).awaitf(30.seconds)
    assertEquals(resp.status, 200, resp.body)
    resp.json.select("result").select("content").as[Seq[JsObject]].head.select("text").asString
  }

  // the providers it lists, none when the api key is refused
  def endpoint(loc: EntityLocation, key: String): Option[Set[String]] = {
    val text = tool(loc, key, "execute", Json.obj("requests" -> Json.arr(get("list", providers))))
    if (text.startsWith("Error: the api key of this endpoint cannot be used by its route")) None else Some(listed(Json.parse(text)))
  }

  val acmeOne = location("acme", "one")

  test("a route uses an api key of its organization and teams that gives nothing more") {
    settings(Json.obj())
    assertEquals(endpoint(acmeOne, "acme-team-one"), Some(Set("acme-one")))
    assertEquals(endpoint(acmeOne, "shared"), Some(Set("acme-one")))
  }

  test("a route does not use an api key of another organization or team") {
    settings(Json.obj())
    assertEquals(endpoint(acmeOne, "umbrella-everything"), None)
    assertEquals(endpoint(acmeOne, "everything"), None)
    assertEquals(endpoint(acmeOne, "acme-team-two"), None)
    assertEquals(endpoint(location("acme", "one", "two"), "acme-team-one"), None, "a member of the team two can write this route")
  }

  test("a route does not use an api key with more rights than its organization and teams") {
    settings(Json.obj())
    Seq("acme-writer", "acme-everything", "acme-all-organizations", "personal").foreach(key => assertEquals(endpoint(acmeOne, key), None, key))
    assertEquals(endpoint(EntityLocation.default, "everything"), None)
    // anybody can write them, in any organization or in any team
    assertEquals(endpoint(location("*", "one"), "shared"), None)
    assertEquals(endpoint(location("acme", "*"), "shared"), None)
  }

  test("the super admins let the routes use other api keys, where these are") {
    settings(Json.obj("mcp_endpoint_apikeys" -> Json.arr("acme-everything", "umbrella-everything", "acme-writer")))
    assertEquals(endpoint(acmeOne, "acme-writer"), Some(Set("acme-one", "acme-two")))
    assert(endpoint(acmeOne, "acme-everything").exists(_.contains("umbrella-one")))
    assertEquals(endpoint(acmeOne, "acme-all-organizations"), None, "not one of the list")
    assertEquals(endpoint(acmeOne, "umbrella-everything"), None)
    assertEquals(endpoint(location("acme", "*"), "acme-everything"), None)
  }

  test("a route without a usable api key keeps the tools that need none") {
    settings(Json.obj())
    Seq("", "gone").foreach { key =>
      val text = tool(EntityLocation.default, key, "execute", Json.obj("requests" -> Json.arr(get("list", providers))))
      assert(text.startsWith("Error: admin API credentials are not configured"), text)
    }
    assert(tool(acmeOne, "umbrella-everything", "doc", Json.obj("topic" -> "biscuit")).contains("biscuit"))
  }
}
