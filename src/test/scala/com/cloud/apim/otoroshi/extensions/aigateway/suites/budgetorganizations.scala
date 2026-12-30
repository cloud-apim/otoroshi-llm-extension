package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.entities.AiProvider
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.extensions.{AdminExtensionBackofficeAuthRoute, AdminExtensionRouterContext}
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.*
import play.api.libs.ws.WSResponse
import play.api.mvc.{RequestHeader, Result}
import play.api.mvc.Headers
import play.api.mvc.request.{RemoteConnection, RequestFactory, RequestTarget}
import play.api.libs.typedmap.TypedMap as PlayTypedMap

import java.nio.charset.StandardCharsets
import java.util.{Base64, UUID}
import scala.concurrent.Future
import scala.concurrent.duration.DurationInt

// A budget belongs to an organization: it counts the calls made in this organization, and its consumption is read,
// reset and extended by those who can read or write the budget. The budget of every organization (the tenant `*`)
// counts all the calls, and is in the hands of the super admins.
class BudgetOrganizationsSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  def ext: AiExtension = otoroshi.env.adminExtensions.extension[AiExtension].get

  def basicOf(id: String, secret: String): String = Base64.getEncoder.encodeToString(s"$id:$secret".getBytes(StandardCharsets.UTF_8))
  val root: String = basicOf("admin-api-apikey-id", "admin-api-apikey-secret")

  def admin(method: String, path: String, body: JsValue = null, auth: String = root, tenant: String = "default"): WSResponse =
    client.call(method, s"http://otoroshi-api.oto.tools:$port$path", Map("Authorization" -> s"Basic $auth", "Otoroshi-Tenant" -> tenant), Option(body)).awaitf(30.seconds)

  val entities = "/apis/ai-gateway.extensions.cloud-apim.com/v1/ai-budgets"
  val api = "/api/extensions/cloud-apim/extensions/ai-extension"

  // an api key of the admin api with the rights of its `otoroshi-access-rights` metadata
  def adminApikey(id: String, tenant: String): String = {
    val url = "/apis/apim.otoroshi.io/v1/apikeys"
    val created = admin("POST", url, admin("GET", s"$url/_template").json.as[JsObject] ++ Json.obj(
      "clientId" -> id,
      "clientSecret" -> s"$id-secret",
      "clientName" -> id,
      "authorizedEntities" -> Json.arr("group_admin-api-group"),
      "metadata" -> Json.obj("otoroshi-access-rights" -> Json.arr(Json.obj("tenant" -> tenant, "teams" -> Json.arr("*"))).stringify),
    ))
    assert(created.status == 200 || created.status == 201, created.body)
    basicOf(id, s"$id-secret")
  }

  def budget(name: String, tenant: String, scope: JsObject = Json.obj("models" -> Json.arr("shared-model"))): JsObject = Json.obj(
    "_loc" -> Json.obj("tenant" -> tenant, "teams" -> Json.arr("default")),
    "id" -> s"budget_${name}_${UUID.randomUUID()}",
    "name" -> name,
    "description" -> "",
    "enabled" -> true,
    "duration" -> Json.obj("value" -> 1, "unit" -> "year"),
    "limits" -> Json.obj("total_tokens" -> 1000000),
    "scope" -> scope,
    "action_on_exceed" -> Json.obj("mode" -> "block", "alert_on_exceed" -> false, "alert_on_almost_exceed" -> false),
    "extensions" -> Json.obj("enabled" -> true, "max_per_cycle" -> 5, "limits" -> Json.obj("total_tokens" -> 10)),
  )
  def idOf(budget: JsObject): String = budget.select("id").asString

  val acme = budget("acme", "acme")
  val umbrella = budget("umbrella", "umbrella")
  val default = budget("default", "default")
  val everyone = budget("everyone", "*")
  // named by the metadata of the api key of another organization
  val referenced = budget("referenced", "umbrella", Json.obj("extract_from_apikey_meta" -> true))

  lazy val acmeWriter = adminApikey("budgets-acme-writer", "acme:rw")
  lazy val acmeReader = adminApikey("budgets-acme-reader", "acme:r")

  override def beforeAll(): Unit = {
    super.beforeAll()
    Seq(acme, umbrella, default, everyone, referenced).foreach { b =>
      val created = admin("POST", entities, b)
      assert(created.status == 200 || created.status == 201, created.body)
    }
    acmeWriter
    acmeReader
    await(6.seconds)
  }

  def location(tenant: String): EntityLocation = EntityLocation(TenantId(tenant), Seq(TeamId.default))

  def key(tenant: String, metadata: Map[String, String] = Map.empty): ApiKey =
    ApiKey(clientId = "key_1", clientSecret = "secret", clientName = "app", authorizedEntities = Seq.empty, metadata = metadata, location = location(tenant))

  def provider(tenant: String): AiProvider =
    AiProvider(id = "provider_1", name = "provider", provider = "openai", connection = Json.obj(), options = Json.obj(), location = location(tenant))

  // the names of the budgets that count a call
  def counting(route: Option[String], apikey: Option[ApiKey] = None, provider: Option[AiProvider] = None): Set[String] = {
    val ctx = Json.obj("route" -> route.map(tenant => Json.obj("_loc" -> Json.obj("tenant" -> tenant, "teams" -> Json.arr("default")))).getOrElse(JsNull).as[JsValue])
    ext.datastores.budgetsDataStore.findMatchingBudgets(ctx, apikey, None, provider, Some("shared-model")).awaitf(10.seconds).map(_.name).toSet
  }

  test("a budget counts the calls of its organization, the one of every organization counts them all") {
    assertEquals(counting(Some("acme")), Set("acme", "everyone"))
    assertEquals(counting(Some("umbrella")), Set("umbrella", "everyone"))
    assertEquals(counting(Some("another")), Set("everyone"))
  }

  test("the organization of a call is the one of its route, then of its api key, then of its provider") {
    assertEquals(counting(Some("acme"), Some(key("umbrella")), Some(provider("default"))), Set("acme", "everyone"))
    assertEquals(counting(None, Some(key("umbrella")), Some(provider("default"))), Set("umbrella", "everyone"))
    assertEquals(counting(None, None, Some(provider("acme"))), Set("acme", "everyone"))
    assertEquals(counting(Some("*"), Some(key("umbrella"))), Set("umbrella", "everyone"), "a route of every organization does not tell which one it is")
    assertEquals(counting(None), Set("default", "everyone"))
  }

  test("a budget named by the metadata of a consumer is one of its organization") {
    val metadata = Map("ai_budget_ref" -> idOf(referenced))
    assertEquals(counting(None, Some(key("umbrella", metadata))), Set("umbrella", "referenced", "everyone"))
    assertEquals(counting(None, Some(key("acme", metadata))), Set("acme", "everyone"))
  }

  // (read the consumption, list the partitions, reset, take an extension, cancel the extensions)
  def statuses(b: JsObject, auth: String, tenant: String): Seq[Int] = Seq(
    admin("GET", s"$api/budgets/${idOf(b)}/consumption", null, auth, tenant),
    admin("GET", s"$api/budgets/${idOf(b)}/partitions", null, auth, tenant),
    admin("POST", s"$api/budgets/${idOf(b)}/consumption/_reset", null, auth, tenant),
    admin("POST", s"$api/budgets/${idOf(b)}/consumption/_extend", null, auth, tenant),
    admin("DELETE", s"$api/budgets/${idOf(b)}/consumption/_extend", null, auth, tenant),
  ).map(_.status)

  // the partitions of a budget that has none are a 400, once the caller can read it
  test("the admin api reads, resets and extends the budgets the api key can read or write") {
    assertEquals(statuses(acme, acmeWriter, "acme"), Seq(200, 400, 200, 200, 200))
    assertEquals(statuses(acme, acmeReader, "acme"), Seq(200, 400, 403, 403, 403))
    assertEquals(statuses(umbrella, acmeWriter, "acme"), Seq(404, 404, 404, 404, 404))
    assertEquals(statuses(umbrella, acmeWriter, "umbrella"), Seq(404, 404, 404, 404, 404))
    assertEquals(statuses(everyone, acmeWriter, "acme"), Seq(404, 404, 404, 404, 404))
    Seq(acme, umbrella, everyone).foreach(b => assertEquals(statuses(b, root, "default"), Seq(200, 400, 200, 200, 200), b.select("name").asString))
  }

  def user(rights: UserRight*): BackOfficeUser = BackOfficeUser(
    randomId = "user", name = "user", email = "user@acme.io", profile = Json.obj(), authConfigId = "none", simpleLogin = false,
    tags = Seq.empty, metadata = Map.empty, rights = UserRights(rights), location = EntityLocation.default, adminEntityValidators = Map.empty,
  )

  type Handler = (AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute], RequestHeader, Option[BackOfficeUser], Option[Source[ByteString, ?]]) => Future[Result]

  def backoffice(b: JsObject, caller: Option[BackOfficeUser]): Seq[Int] = {
    def run(method: String, handler: Handler): Int = {
      val request = RequestFactory.plain.createRequestHeader(
        RemoteConnection("127.0.0.1", secure = false, None), method,
        RequestTarget(s"/?budget=${idOf(b)}", "/", Map("budget" -> Seq(idOf(b)))), "HTTP/1.1", Headers(), PlayTypedMap.empty,
      )
      handler(null, request, caller, None).awaitf(10.seconds).header.status
    }
    Seq(
      run("GET", ext.handleRemainingBudget),
      run("GET", ext.handleBudgetPartitionsBackoffice),
      run("POST", ext.handleRemainingBudgetReset),
      run("POST", ext.handleBudgetExtendBackoffice),
      run("DELETE", ext.handleBudgetExtendBackoffice),
    )
  }

  test("the backoffice follows the rights of its user the same way") {
    val writer = user(UserRight(TenantAccess("acme:rw"), Seq(TeamAccess("*"))))
    val reader = user(UserRight(TenantAccess("acme:r"), Seq(TeamAccess("*:r"))))
    val superAdmin = user(UserRight.superAdmin)
    assertEquals(backoffice(acme, Some(writer)), Seq(200, 400, 200, 200, 200))
    assertEquals(backoffice(acme, Some(reader)), Seq(200, 400, 403, 403, 403))
    Seq(umbrella, everyone).foreach(b => assertEquals(backoffice(b, Some(writer)), Seq(404, 404, 404, 404, 404), b.select("name").asString))
    Seq(acme, umbrella, everyone).foreach(b => assertEquals(backoffice(b, Some(superAdmin)), Seq(200, 400, 200, 200, 200), b.select("name").asString))
    assertEquals(backoffice(acme, None), Seq(404, 404, 404, 404, 404))
  }

  def consumed(b: JsObject): Long = {
    given env: Env = otoroshi.env
    ext.states.budget(idOf(b)).get.getConsumptions().awaitf(10.seconds).totalTokens
  }

  test("what the workers of a cluster consumed is pushed with a key that has full rights, and only adds up") {
    def push(auth: String, tenant: String, amount: Int): Int =
      admin("PUT", s"$api/cluster/budgets/deltas", Json.obj("total_tokens" -> Json.obj(idOf(umbrella) -> amount)), auth, tenant).status
    val before = consumed(umbrella)
    assertEquals(push(acmeWriter, "acme", 100), 403)
    assertEquals(push(root, "default", 40), 200)
    assertEquals(push(root, "default", -30), 200)
    await(1.second)
    assertEquals(consumed(umbrella) - before, 40L)
  }

  test("a budget of every organization is written by a super admin") {
    def status(method: String, path: String, body: JsValue): Int = admin(method, s"$entities$path", body, acmeWriter, "acme").status
    val mine = budget("mine", "acme")
    val shared = budget("shared", "*")
    assert(Seq(200, 201).contains(status("POST", "", mine)), "an admin of an organization writes its budgets")
    assert(status("POST", "", shared) >= 400, "but not one of every organization")
    assert(status("PUT", s"/${idOf(mine)}", mine ++ Json.obj("_loc" -> shared.select("_loc").as[JsObject])) >= 400, "nor does one of its budgets become one")
    assert(status("DELETE", s"/${idOf(everyone)}", null) >= 400)
    await(3.seconds)
    assertEquals(ext.states.budget(idOf(mine)).map(_.location.tenant.value), Some("acme"))
    assertEquals(ext.states.budget(idOf(shared)), None)
    assert(ext.states.budget(idOf(everyone)).isDefined)
  }
}
