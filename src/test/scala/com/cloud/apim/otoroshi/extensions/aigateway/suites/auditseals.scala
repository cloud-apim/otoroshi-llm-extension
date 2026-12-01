package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.auth0.jwt.algorithms.Algorithm
import com.cloud.apim.otoroshi.extensions.aigateway.analytics.McpCallsProjection
import com.cloud.apim.otoroshi.extensions.aigateway.studio.McpAuditSeals
import io.vertx.pgclient.{PgBuilder, PgConnectOptions}
import io.vertx.sqlclient.{Pool, PoolOptions, Row, Tuple => VertxTuple}
import org.testcontainers.containers.wait.strategy.Wait
import otoroshi.next.analytics.exporter.UserAnalyticsExporterSettings
import play.api.libs.json.*

import java.security.KeyPairGenerator
import java.security.interfaces.{RSAPrivateKey, RSAPublicKey}
import java.time.{Instant, OffsetDateTime, ZoneOffset}
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters.*

/**
 * The seals of the audit trail, on a real PostgreSQL: chained, signed, and every change made to the calls or to the
 * seals after them found when they are verified.
 */
class McpAuditSealsSuite extends munit.FunSuite {

  private val dockerThere: Boolean = {
    if (Option(System.getenv("DOCKER_API_VERSION")).forall(_.trim.isEmpty) && Option(System.getProperty("api.version")).forall(_.trim.isEmpty))
      System.setProperty("api.version", "1.41")
    try org.testcontainers.DockerClientFactory.instance().isDockerAvailable
    catch { case _: Throwable => false }
  }

  override def munitIgnore: Boolean = !dockerThere
  override val munitTimeout = Duration(5, "min")

  private given ec: ExecutionContext = ExecutionContext.global

  private var container: LlmAnalyticsPgContainer = null
  private var pool: Pool = null
  private lazy val settings = UserAnalyticsExporterSettings(host = container.getHost, port = container.getMappedPort(5432), database = "otoroshi", user = "otoroshi", password = "otoroshi")

  private def keys() = {
    val gen = KeyPairGenerator.getInstance("RSA")
    gen.initialize(2048)
    val kp = gen.generateKeyPair()
    Algorithm.RSA256(kp.getPublic.asInstanceOf[RSAPublicKey], kp.getPrivate.asInstanceOf[RSAPrivateKey])
  }
  private val key = keys()
  private val otherKey = keys()

  private def await[A](f: Future[A]): A = Await.result(f, 60.seconds)

  private def sql(query: String, values: Seq[AnyRef] = Seq.empty): Seq[Row] = {
    val p = Promise[Seq[Row]]()
    pool.preparedQuery(query).execute(VertxTuple.from(values.toArray)).onComplete(ar => if (ar.succeeded()) p.trySuccess(ar.result().iterator().asScala.toList) else p.tryFailure(ar.cause()))
    await(p.future)
  }

  private val base = Instant.now().minusSeconds(3600).toEpochMilli

  private def call(id: String, tenant: String, at: Long): JsObject = Json.obj(
    "@id" -> id, "@timestamp" -> at, "@type" -> "AuditEvent", "@product" -> "otoroshi", "@env" -> "prod", "audit" -> "McpAudit",
    "request_id" -> s"req_$id", "mcp_method" -> "tools/call",
    "mcp_request_payload" -> Json.obj("jsonrpc" -> "2.0", "id" -> 1, "method" -> "tools/call", "params" -> Json.obj("name" -> "get_weather")),
    "route" -> Json.obj("id" -> "route_1", "name" -> "weather", "_loc" -> Json.obj("tenant" -> tenant, "teams" -> Json.arr("default"))),
    "duration" -> 10, "status" -> "success",
  )

  private def insert(events: Seq[JsObject]): Unit = {
    val rows: java.util.List[VertxTuple] = events.map(e => McpCallsProjection.toTuple(McpCallsProjection.strip(e))).asJava
    val p = Promise[Unit]()
    pool.preparedQuery(McpCallsProjection.insertSql(settings)).executeBatch(rows).onComplete(ar => if (ar.succeeded()) p.trySuccess(()) else p.tryFailure(ar.cause()))
    await(p.future)
  }

  private val defaults = (1 to 7).map(i => call(s"d$i", "default", base + i * 1000L))
  private val acme = (1 to 3).map(i => call(s"a$i", "acme", base + i * 1000L))

  override def beforeAll(): Unit = if (dockerThere) {
    container = new LlmAnalyticsPgContainer()
      .withExposedPorts(Integer.valueOf(5432))
      .withEnv("POSTGRES_USER", "otoroshi")
      .withEnv("POSTGRES_PASSWORD", "otoroshi")
      .withEnv("POSTGRES_DB", "otoroshi")
      .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\n", 2))
    container.start()
    pool = PgBuilder.pool()
      .connectingTo(new PgConnectOptions().setHost(settings.host).setPort(settings.port).setDatabase(settings.database).setUser(settings.user).setPassword(settings.password))
      .`with`(new PoolOptions().setMaxSize(4))
      .build()
    sql(s"CREATE SCHEMA IF NOT EXISTS ${settings.schema};")
    sql(McpCallsProjection.createTableSql(settings))
    McpCallsProjection.indexStatements(settings).foreach(s => sql(s))
    insert(defaults ++ acme)
  }

  override def afterAll(): Unit = {
    if (pool != null) pool.close()
    if (container != null) container.stop()
  }

  private val now = () => OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(1)
  private def verify(tenant: String = "default", algorithm: Algorithm = key): JsObject =
    await(McpAuditSeals.verify(settings, pool, _ => Some(algorithm), tenant, Instant.EPOCH, Instant.now().plusSeconds(3600)))
  private def issuesOf(report: JsObject): Seq[(Long, Seq[String])] =
    (report \ "seals").as[Seq[JsObject]].filterNot(s => (s \ "ok").as[Boolean]).map(s => ((s \ "seq").as[Long], (s \ "issues").as[Seq[String]]))
  private def table = McpAuditSeals.table(settings)
  private def calls = McpCallsProjection.table(settings)

  test("the merkle root of RFC 6962, an odd level going up as it is") {
    val leaves = (1 to 3).map(i => McpAuditSeals.leafOf(s"c$i", i.toLong, "{}"))
    val h = (b: Array[Byte]) => McpAuditSeals.sha256(b)
    val expected = McpAuditSeals.hex(h(Array(1.toByte) ++ h(Array(1.toByte) ++ leaves(0) ++ leaves(1)) ++ leaves(2)))
    assertEquals(McpAuditSeals.merkleRoot(leaves), expected)
    assertEquals(McpAuditSeals.merkleRoot(leaves.take(1)), McpAuditSeals.hex(leaves.head))
  }

  test("the calls of each tenant are sealed in chained, signed seals, and verify") {
    val made = await(McpAuditSeals.sealAll(settings, pool, "kid-1", key, now(), batch = 3))
    assertEquals(made.count(s => (s \ "tenant").as[String] == "default"), 3)
    assertEquals(made.count(s => (s \ "tenant").as[String] == "acme"), 1)
    // nothing new: nothing sealed again
    assertEquals(await(McpAuditSeals.sealAll(settings, pool, "kid-1", key, now(), batch = 3)).size, 0)
    val seals = sql(s"SELECT seq, prev_hash, hash, row_count FROM $table WHERE tenant = 'default' ORDER BY seq")
    assertEquals(seals.map(_.getInteger("row_count").intValue()), Seq(3, 3, 1))
    assertEquals(seals(1).getString("prev_hash"), seals(0).getString("hash"))
    assertEquals(seals(0).getString("prev_hash"), "0" * 64)
    val report = verify()
    assertEquals((report \ "intact").as[Boolean], true, report.toString)
    assertEquals((report \ "checked").as[Int], 3)
    assertEquals((report \ "calls").as[Int], 7)
    assertEquals((report \ "unsealed").as[Long], 0L)
    assertEquals((verify("acme") \ "calls").as[Int], 3)
    val status = await(McpAuditSeals.status(settings, pool, "default"))
    assertEquals((status \ "last" \ "seq").as[Long], 3L)
  }

  test("a call changed, removed or added after its seal is found") {
    // the stored event, kept aside to be put back as it was
    sql(s"CREATE TABLE ${settings.schema}.raw_backup AS SELECT id, raw FROM $calls WHERE id = 'd2'")
    sql(s"UPDATE $calls SET raw = to_jsonb('tampered'::text) WHERE id = 'd2'")
    assertEquals(issuesOf(verify()), Seq(1L -> Seq("calls were changed since they were sealed")))
    sql(s"UPDATE $calls c SET raw = b.raw FROM ${settings.schema}.raw_backup b WHERE c.id = b.id")
    assertEquals((verify() \ "intact").as[Boolean], true)
    // a column alone, what the audit trail shows
    sql(s"UPDATE $calls SET tool = 'delete_everything' WHERE id = 'd3'")
    assertEquals(issuesOf(verify()), Seq(1L -> Seq("calls were changed since they were sealed")))
    sql(s"UPDATE $calls SET tool = 'get_weather' WHERE id = 'd3'")
    assertEquals((verify() \ "intact").as[Boolean], true)
    sql(s"DELETE FROM $calls WHERE id = 'd5'")
    assertEquals(issuesOf(verify()), Seq(2L -> Seq("3 calls were sealed, 2 are there now")))
    insert(defaults.filter(e => (e \ "@id").as[String] == "d5"))
    assertEquals((verify() \ "intact").as[Boolean], true)
    // a call written later, in a period already sealed
    insert(Seq(call("d1b", "default", base + 1500L)))
    assertEquals(issuesOf(verify()), Seq(1L -> Seq("3 calls were sealed, 4 are there now")))
    sql(s"DELETE FROM $calls WHERE id = 'd1b'")
    assertEquals((verify() \ "intact").as[Boolean], true)
  }

  test("the new calls are sealed after the last seal, in the same chain") {
    insert(Seq(call("d8", "default", base + 8000L), call("d9", "default", base + 9000L)))
    assertEquals((verify() \ "unsealed").as[Long], 2L)
    await(McpAuditSeals.sealAll(settings, pool, "kid-1", key, now(), batch = 3))
    val report = verify()
    assertEquals((report \ "intact").as[Boolean], true, report.toString)
    assertEquals((report \ "checked").as[Int], 4)
    assertEquals((report \ "unsealed").as[Long], 0L)
  }

  test("a seal changed, signed by another key, or removed is found") {
    assertEquals(issuesOf(verify(algorithm = otherKey)).map(_._2.head).distinct, Seq("its signature is not valid"))
    val root = sql(s"SELECT merkle_root FROM $table WHERE tenant = 'default' AND seq = 2").head.getString("merkle_root")
    sql(s"UPDATE $table SET merkle_root = 'forged' WHERE tenant = 'default' AND seq = 2")
    assert(issuesOf(verify()).find(_._1 == 2L).exists(_._2.contains("the seal was changed: its hash is not the one of what it holds")), verify().toString)
    sql(s"UPDATE $table SET merkle_root = $$1 WHERE tenant = 'default' AND seq = 2", Seq(root))
    assertEquals((verify() \ "intact").as[Boolean], true)
    sql(s"DELETE FROM $table WHERE tenant = 'default' AND seq = 2")
    assertEquals(issuesOf(verify()), Seq(3L -> Seq("the seals 2 to 2 are missing")))
  }
}
