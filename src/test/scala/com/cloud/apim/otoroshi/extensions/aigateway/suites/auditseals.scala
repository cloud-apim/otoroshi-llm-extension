package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.analytics.{McpCallsProjection, McpPayloadsProjection}
import com.cloud.apim.otoroshi.extensions.aigateway.studio.*
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.Materializer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.oiw.OIWObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.{AlgorithmIdentifier, BasicConstraints, ExtendedKeyUsage, Extension, KeyPurposeId, KeyUsage}
import org.bouncycastle.cert.jcajce.{JcaCertStore, JcaX509CertificateConverter, JcaX509v3CertificateBuilder}
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoGeneratorBuilder
import org.bouncycastle.operator.jcajce.{JcaContentSignerBuilder, JcaDigestCalculatorProviderBuilder}
import org.bouncycastle.tsp.{TSPAlgorithms, TimeStampRequest, TimeStampResponseGenerator, TimeStampTokenGenerator}
import io.vertx.pgclient.{PgBuilder, PgConnectOptions}
import io.vertx.sqlclient.{Pool, PoolOptions, Row, Tuple => VertxTuple}
import org.testcontainers.containers.wait.strategy.Wait
import otoroshi.next.analytics.exporter.UserAnalyticsExporterSettings
import play.api.libs.json.*

import java.math.BigInteger
import java.net.{InetSocketAddress, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.security.cert.X509Certificate
import java.security.{KeyPair, KeyPairGenerator, MessageDigest}
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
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

  private def rsaPair(): KeyPair = {
    val gen = KeyPairGenerator.getInstance("RSA")
    gen.initialize(2048)
    gen.generateKeyPair()
  }
  private val rsaKeys = rsaPair()
  private val otherRsaKeys = rsaPair()
  private val key = McpAuditSigner(Seq(McpAuditSigningKey(McpAuditCrypto.RsaSha512, "kid-1", rsaKeys.getPrivate)))
  // the keys of the post-quantum mode, made like the extension makes them
  private val mlDsa = McpAuditStoredKey.make(McpAuditCrypto.MlDsa87, McpAuditKeyStore.Seals)
  private val slhDsa = McpAuditStoredKey.make(McpAuditCrypto.SlhDsa256s, McpAuditKeyStore.Seals)
  private val pqKey = McpAuditSigner(Seq(mlDsa.signing, slhDsa.signing))
  private val publicKeys: Map[String, McpAuditPublicKey] =
    Map("kid-1" -> McpAuditPublicKey("kid-1", McpAuditCrypto.RsaSha512, rsaKeys.getPublic), mlDsa.kid -> mlDsa.public, slhDsa.kid -> slhDsa.public)
  private val otherPublicKeys: Map[String, McpAuditPublicKey] = publicKeys + ("kid-1" -> McpAuditPublicKey("kid-1", McpAuditCrypto.RsaSha512, otherRsaKeys.getPublic))

  private def await[A](f: Future[A]): A = Await.result(f, 60.seconds)

  private def sql(query: String, values: Seq[AnyRef] = Seq.empty): Seq[Row] = {
    val p = Promise[Seq[Row]]()
    pool.preparedQuery(query).execute(VertxTuple.from(values.toArray)).onComplete(ar => if (ar.succeeded()) p.trySuccess(ar.result().iterator().asScala.toList) else p.tryFailure(ar.cause()))
    await(p.future)
  }

  private val base = Instant.now().minusSeconds(1800).toEpochMilli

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
    sql(McpPayloadsProjection.createTableSql(settings))
    McpPayloadsProjection.indexStatements(settings).foreach(s => sql(s))
    system = ActorSystem("mcp-audit-seals-suite")
    tsaServer = fakeTsa()
    s3Server = fakeS3()
  }

  override def afterAll(): Unit = {
    if (pool != null) pool.close()
    if (container != null) container.stop()
    if (tsaServer != null) tsaServer.stop(0)
    if (s3Server != null) s3Server.stop(0)
    if (system != null) system.terminate()
  }

  private val now = () => OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(1)
  private def verify(tenant: String = "default", keys: Map[String, McpAuditPublicKey] = publicKeys, trail: McpAuditSeals.Trail = McpAuditSeals.Calls): JsObject =
    await(McpAuditSeals.verify(settings, pool, keys.get, tenant, Instant.EPOCH, Instant.now().plusSeconds(3600), trail))
  // seals what is there, then signs the heads (`every`: how old the last signature must be, `later`: a time to come)
  private def sealAndSign(trails: Seq[McpAuditSeals.Trail] = Seq(McpAuditSeals.Calls), batch: Int = 3, signer: McpAuditSigner = key, every: FiniteDuration = Duration.Zero, later: FiniteDuration = 1.minute): Seq[JsObject] = {
    val made = await(McpAuditSeals.sealAll(settings, pool, now(), trails, batch = batch))
    await(McpAuditSeals.signAll(settings, pool, signer, every, trails, Instant.now().plusMillis(later.toMillis)))
    made
  }
  private def warningsOf(report: JsObject): Seq[(Long, Seq[String])] =
    (report \ "seals").as[Seq[JsObject]].filter(s => (s \ "warnings").as[Seq[String]].nonEmpty).map(s => ((s \ "seq").as[Long], (s \ "warnings").as[Seq[String]]))
  private def issuesOf(report: JsObject): Seq[(Long, Seq[String])] =
    (report \ "seals").as[Seq[JsObject]].filterNot(s => (s \ "ok").as[Boolean]).map(s => ((s \ "seq").as[Long], (s \ "issues").as[Seq[String]]))
  private def table = McpAuditSeals.table(settings)
  private def calls = McpCallsProjection.table(settings)

  test("the merkle root of RFC 6962 with SHA-512, an odd level going up as it is") {
    val leaves = (1 to 3).map(i => McpAuditSeals.leafOf(s"c$i", i.toLong, "{}"))
    assertEquals(leaves.head.length, 64)
    val h = (b: Array[Byte]) => McpAuditSeals.sha512(b)
    val expected = McpAuditSeals.hex(h(Array(1.toByte) ++ h(Array(1.toByte) ++ leaves(0) ++ leaves(1)) ++ leaves(2)))
    assertEquals(McpAuditSeals.merkleRoot(leaves), expected)
    assertEquals(McpAuditSeals.merkleRoot(leaves.take(1)), McpAuditSeals.hex(leaves.head))
  }

  test("the calls of each tenant are sealed in chained seals, the head signed, and verify") {
    val made = sealAndSign()
    assertEquals(made.count(s => (s \ "tenant").as[String] == "default"), 3)
    assertEquals(made.count(s => (s \ "tenant").as[String] == "acme"), 1)
    // nothing new: nothing sealed again
    assertEquals(sealAndSign().size, 0)
    val seals = sql(s"SELECT seq, prev_hash, hash, row_count, signatures::text AS signatures FROM $table WHERE tenant = 'default' ORDER BY seq")
    assertEquals(seals.map(_.getInteger("row_count").intValue()), Seq(3, 3, 1))
    assertEquals(seals(1).getString("prev_hash"), seals(0).getString("hash"))
    assertEquals(seals(0).getString("prev_hash"), "0" * 128)
    assertEquals(seals(0).getString("hash").length, 128)
    // only the head is signed: its signature holds the seals before it
    assertEquals(seals.map(r => Option(r.getString("signatures")).isDefined), Seq(false, false, true))
    assertEquals(McpAuditSignatures.algsOf(Json.parse(seals(2).getString("signatures"))), Seq(McpAuditCrypto.RsaSha512))
    val report = verify()
    assertEquals((report \ "intact").as[Boolean], true, report.toString)
    assertEquals((report \ "seals").as[Seq[JsObject]].map(s => (s \ "held").as[Boolean]), Seq(true, true, true))
    assertEquals((report \ "unsigned_seals").as[Long], 0L)
    assertEquals((report \ "algorithms").as[Seq[String]], Seq(McpAuditCrypto.RsaSha512))
    assertEquals(warningsOf(report), Seq.empty)
    assertEquals((report \ "checked").as[Int], 3)
    assertEquals((report \ "rows").as[Int], 7)
    assertEquals((report \ "unsealed").as[Long], 0L)
    assertEquals((verify("acme") \ "rows").as[Int], 3)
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
    sealAndSign()
    val report = verify()
    assertEquals((report \ "intact").as[Boolean], true, report.toString)
    assertEquals((report \ "checked").as[Int], 4)
    assertEquals((report \ "unsealed").as[Long], 0L)
  }

  test("a seal changed, signed by another key, or removed is found") {
    // the signed seals only carry a signature: the heads of each run
    val signedSeqs = sql(s"SELECT seq FROM $table WHERE tenant = 'default' AND signatures IS NOT NULL ORDER BY seq").map(_.getLong("seq").longValue())
    assertEquals(issuesOf(verify(keys = otherPublicKeys)), signedSeqs.map(_ -> Seq("its RSA-SHA512 signature is not valid")))
    val root = sql(s"SELECT merkle_root FROM $table WHERE tenant = 'default' AND seq = 2").head.getString("merkle_root")
    sql(s"UPDATE $table SET merkle_root = 'forged' WHERE tenant = 'default' AND seq = 2")
    assert(issuesOf(verify()).find(_._1 == 2L).exists(_._2.contains("the seal was changed: its hash is not the one of what it holds")), verify().toString)
    sql(s"UPDATE $table SET merkle_root = $$1 WHERE tenant = 'default' AND seq = 2", Seq(root))
    assertEquals((verify() \ "intact").as[Boolean], true)
    sql(s"DELETE FROM $table WHERE tenant = 'default' AND seq = 2")
    assertEquals(issuesOf(verify()), Seq(3L -> Seq("the seals 2 to 2 are missing")))
  }

  test("the head is signed when the last signature is old enough, and that signature holds the seals before it") {
    insert((1 to 3).map(i => call(s"i$i", "initech", base + i * 1000L)))
    sealAndSign(batch = 1, every = 15.minutes, later = Duration.Zero)
    assertEquals(sql(s"SELECT seq FROM $table WHERE tenant = 'initech' AND signatures IS NOT NULL").map(_.getLong("seq").longValue()), Seq(3L))
    // two more seals, the last signature is too recent: not signed yet
    insert((4 to 5).map(i => call(s"i$i", "initech", base + i * 1000L)))
    sealAndSign(batch = 1, every = 15.minutes, later = Duration.Zero)
    val waiting = verify("initech")
    assertEquals((waiting \ "intact").as[Boolean], true, waiting.toString)
    assertEquals((waiting \ "unsigned_seals").as[Long], 2L)
    assertEquals(warningsOf(waiting), Seq(4L -> Seq("not signed yet"), 5L -> Seq("not signed yet")))
    // a quarter of an hour later the head is signed, and holds the two seals before it
    sealAndSign(batch = 1, every = 15.minutes, later = 16.minutes)
    assertEquals(sql(s"SELECT seq FROM $table WHERE tenant = 'initech' AND signatures IS NOT NULL ORDER BY seq").map(_.getLong("seq").longValue()), Seq(3L, 5L))
    val signed = verify("initech")
    assertEquals(warningsOf(signed), Seq.empty)
    assertEquals((signed \ "seals").as[Seq[JsObject]].forall(s => (s \ "held").as[Boolean]), true, signed.toString)
    // a seal changed between two signatures: no signature holds the seals before it anymore
    val hash4 = sql(s"SELECT hash FROM $table WHERE tenant = 'initech' AND seq = 4").head.getString("hash")
    sql(s"UPDATE $table SET hash = $$1 WHERE tenant = 'initech' AND seq = 4", Seq("f" * 128))
    val broken = verify("initech")
    assert(issuesOf(broken).exists(_._1 == 4L), broken.toString)
    assertEquals(warningsOf(broken).find(_._1 == 4L), None)
    sql(s"UPDATE $table SET hash = $$1 WHERE tenant = 'initech' AND seq = 4", Seq(hash4))
    assertEquals((verify("initech") \ "intact").as[Boolean], true)
  }

  test("a long period is checked by pages until its end, or goes on from where it stopped") {
    insert((1 to 7).map(i => call(s"u$i", "umbrella", base + i * 1000L)))
    sealAndSign(batch = 1)
    def paged(after: Long = 0L, within: FiniteDuration = 1.minute, most: Int = 200): JsObject =
      await(McpAuditSeals.verify(settings, pool, publicKeys.get, "umbrella", Instant.EPOCH, Instant.now().plusSeconds(3600), after = after, pageSize = 2, within = within, most = most))
    // the same report, whatever the pages
    val whole = paged()
    assertEquals((whole \ "intact").as[Boolean], true, whole.toString)
    assertEquals((whole \ "complete").as[Boolean], true)
    assertEquals((whole \ "checked").as[Int], 7)
    assertEquals((whole \ "rows").as[Int], 7)
    assertEquals((whole \ "seals").as[JsArray], (verify("umbrella") \ "seals").as[JsArray])
    // a call changed under the last seal
    sql(s"UPDATE $calls SET tool = 'delete_everything' WHERE id = 'u7'")
    val changed = Seq(7L -> Seq("calls were changed since they were sealed"))
    assertEquals(issuesOf(paged()), changed)
    // out of time after a page: never intact, and what is left is said
    val first = paged(within = Duration.Zero)
    assertEquals(issuesOf(first), Seq.empty)
    assertEquals((first \ "intact").as[Boolean], false, first.toString)
    assertEquals((first \ "complete").as[Boolean], false)
    assertEquals((first \ "checked").as[Int], 2)
    assertEquals((first \ "left").as[Int], 5)
    assertEquals((first \ "next").as[Long], 2L)
    // the rest, from there
    val rest = paged(after = 2L)
    assertEquals((rest \ "complete").as[Boolean], true)
    assertEquals((rest \ "checked").as[Int], 5)
    assertEquals(issuesOf(rest), changed)
    // a seal missing between two pages
    sql(s"CREATE TABLE ${settings.schema}.umbrella_backup AS SELECT * FROM $table WHERE tenant = 'umbrella'")
    sql(s"DELETE FROM $table WHERE tenant = 'umbrella' AND seq = 3")
    assert(issuesOf(paged()).contains(4L -> Seq("the seals 3 to 3 are missing")), paged().toString)
    assert(issuesOf(paged(after = 2L)).contains(4L -> Seq("the seals 3 to 3 are missing")))
    sql(s"DELETE FROM $table WHERE tenant = 'umbrella'")
    sql(s"INSERT INTO $table SELECT * FROM ${settings.schema}.umbrella_backup")
    // past the most it lists, only the seals with something to say, all of them counted
    val short = paged(most = 3)
    assertEquals((short \ "checked").as[Int], 7)
    assertEquals((short \ "altered").as[Int], 1)
    assertEquals((short \ "seals").as[Seq[JsObject]].map(x => (x \ "seq").as[Long]), Seq(7L))
    sql(s"UPDATE $calls SET tool = 'get_weather' WHERE id = 'u7'")
    assertEquals((paged() \ "intact").as[Boolean], true)
  }

  test("a proof has all the seals and the anchors of its period, or is refused") {
    def seals(max: Int) = await(McpAuditSeals.exportSeals(settings, pool, "umbrella", McpAuditSeals.Calls, Instant.EPOCH, Instant.now().plusSeconds(3600), 0L, withRows = false, maxSeals = max))
    assertEquals(seals(7).size, 7)
    assertEquals(intercept[AiStudioApiError](seals(6)).status, 400)
    await(McpAuditAnchors.makeAll(settings, pool, key, Duration.Zero))
    def anchored(max: Int) = await(McpAuditAnchors.exportAnchors(settings, pool, "umbrella", Instant.EPOCH, Instant.now().plusSeconds(3600), maxAnchors = max))
    assertEquals(anchored(1).size, 1)
    assertEquals(intercept[AiStudioApiError](anchored(0)).status, 400)
  }

  test("the anchors of a long period are checked by pages too") {
    (8 to 11).foreach { i =>
      insert(Seq(call(s"u$i", "umbrella", base + i * 1000L)))
      sealAndSign(batch = 1)
      await(McpAuditAnchors.makeAll(settings, pool, key, Duration.Zero))
    }
    def paged(after: Long = 0L, within: FiniteDuration = 1.minute): JsObject =
      await(McpAuditAnchors.verify(settings, pool, publicKeys.get, "umbrella", Instant.EPOCH, Instant.now().plusSeconds(3600), Seq.empty, Seq.empty, stamped = false, None, after = after, pageSize = 2, within = within))
    val whole = paged()
    assertEquals((whole \ "intact").as[Boolean], true, whole.toString)
    assertEquals((whole \ "checked").as[Int], 5)
    // the last anchor changed
    sql(s"UPDATE $anchorsTable SET prev_hash = 'other' WHERE tenant = 'umbrella' AND seq = 5")
    assertEquals(anchorIssues(paged()).map(_._1), Seq(5L))
    val first = paged(within = Duration.Zero)
    assertEquals((first \ "intact").as[Boolean], false)
    assertEquals((first \ "complete").as[Boolean], false)
    assertEquals((first \ "next").as[Long], 2L)
    assertEquals((first \ "left").as[Int], 3)
    val rest = paged(after = 2L)
    assertEquals((rest \ "checked").as[Int], 3)
    assertEquals(anchorIssues(rest).map(_._1), Seq(5L))
    // these anchors are no one else's business: the next tests count the ones waiting
    sql(s"DELETE FROM $anchorsTable WHERE tenant = 'umbrella'")
    sql(s"DELETE FROM $table WHERE tenant = 'umbrella'")
    sql(s"DELETE FROM $calls WHERE tenant = 'umbrella'")
  }

  test("a seal made long after its rows says so") {
    insert(Seq(call("old1", "hooli", Instant.now().minusSeconds(3 * 3600).toEpochMilli)))
    sealAndSign()
    assertEquals(warningsOf(verify("hooli")), Seq(1L -> Seq("sealed 3 hours after its last call")))
  }

  test("switched to post-quantum, the head is signed at once with ML-DSA-87 and SLH-DSA, holding the classic seals before it") {
    insert(Seq(call("i6", "initech", base + 6000L)))
    // the last signature is recent, but made with other algorithms: signed at once
    sealAndSign(batch = 1, signer = pqKey, every = 15.minutes, later = Duration.Zero)
    val head = sql(s"SELECT seq, prev_hash, signatures::text AS signatures FROM $table WHERE tenant = 'initech' ORDER BY seq DESC LIMIT 1").head
    assertEquals(head.getLong("seq").longValue(), 6L)
    assertEquals(McpAuditSignatures.algsOf(Json.parse(head.getString("signatures"))), Seq(McpAuditCrypto.MlDsa87, McpAuditCrypto.SlhDsa256s))
    val report = verify("initech")
    assertEquals((report \ "intact").as[Boolean], true, report.toString)
    assertEquals((report \ "algorithms").as[Seq[String]], Seq(McpAuditCrypto.MlDsa87, McpAuditCrypto.SlhDsa256s))
    assertEquals((report \ "period_algorithms").as[Seq[String]], Seq(McpAuditCrypto.MlDsa87, McpAuditCrypto.RsaSha512, McpAuditCrypto.SlhDsa256s))
    // the same chain: the post-quantum seal follows the last classic one
    assertEquals(head.getString("prev_hash"), sql(s"SELECT hash FROM $table WHERE tenant = 'initech' AND seq = 5").head.getString("hash"))
    // a hybrid is never there by half
    val sigs = Json.parse(head.getString("signatures")).as[Seq[JsObject]]
    sql(s"UPDATE $table SET signatures = $$1::text::jsonb WHERE tenant = 'initech' AND seq = 6", Seq(Json.stringify(JsArray(sigs.filter(s => (s \ "alg").as[String] == McpAuditCrypto.MlDsa87)))))
    assertEquals(issuesOf(verify("initech")), Seq(6L -> Seq("its signatures are not a whole set: ML-DSA-87")))
    // a signature that is not the one of the seal
    val forged = sigs.map(s => if ((s \ "alg").as[String] == McpAuditCrypto.MlDsa87) s ++ Json.obj("sig" -> McpAuditCrypto.b64(McpAuditCrypto.sign(McpAuditCrypto.MlDsa87, mlDsa.privateKey, "something else".getBytes))) else s)
    sql(s"UPDATE $table SET signatures = $$1::text::jsonb WHERE tenant = 'initech' AND seq = 6", Seq(Json.stringify(JsArray(forged))))
    assertEquals(issuesOf(verify("initech")), Seq(6L -> Seq("its ML-DSA-87 signature is not valid")))
    // without its key
    sql(s"UPDATE $table SET signatures = $$1::text::jsonb WHERE tenant = 'initech' AND seq = 6", Seq(head.getString("signatures")))
    assert(issuesOf(verify("initech", keys = publicKeys - slhDsa.kid)).find(_._1 == 6L).exists(_._2.exists(_.startsWith(s"its key ${slhDsa.kid} is gone"))))
    assertEquals((verify("initech") \ "intact").as[Boolean], true)
    // a head signed in the classic mode, nothing new since: signed again at once, its first signature kept
    sealAndSign(batch = 1, signer = pqKey, every = 15.minutes, later = Duration.Zero)
    val acme = sql(s"SELECT seq, signatures::text AS signatures FROM $table WHERE tenant = 'acme' ORDER BY seq DESC LIMIT 1").head
    assertEquals(McpAuditSignatures.algsOf(Json.parse(acme.getString("signatures"))), Seq(McpAuditCrypto.MlDsa87, McpAuditCrypto.RsaSha512, McpAuditCrypto.SlhDsa256s))
    val acmeReport = verify("acme")
    assertEquals((acmeReport \ "intact").as[Boolean], true, acmeReport.toString)
    // and not again
    assertEquals(await(McpAuditSeals.signAll(settings, pool, pqKey, 15.minutes, Seq(McpAuditSeals.Calls), Instant.now())).count(o => (o \ "tenant").as[String] == "acme"), 0)
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // payloads, anchors, timestamps and copies
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private var system: ActorSystem = null
  private var tsaServer: HttpServer = null
  private var s3Server: HttpServer = null
  private lazy val materializer: Materializer = Materializer(system)
  private given Materializer = materializer

  private def rsa(): KeyPair = {
    val gen = KeyPairGenerator.getInstance("RSA")
    gen.initialize(2048)
    gen.generateKeyPair()
  }
  private val converter = new JcaX509CertificateConverter()
  private def certificate(subject: String, issuer: String, pub: java.security.PublicKey, signer: java.security.PrivateKey, ca: Boolean): X509Certificate = {
    val now = System.currentTimeMillis()
    val builder = new JcaX509v3CertificateBuilder(new X500Name(s"CN=$issuer"), BigInteger.valueOf(now), new java.util.Date(now - 86400000L), new java.util.Date(now + 365L * 86400000L), new X500Name(s"CN=$subject"), pub)
    if (ca) {
      builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true))
      builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign))
    } else builder.addExtension(Extension.extendedKeyUsage, true, new ExtendedKeyUsage(KeyPurposeId.id_kp_timeStamping))
    converter.getCertificate(builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(signer)))
  }
  // a timestamp authority like the real ones: a root, and the certificate it stamps with, issued by the root
  private val rootKeys = rsa()
  private val rootCert = certificate("Test TSA Root", "Test TSA Root", rootKeys.getPublic, rootKeys.getPrivate, ca = true)
  private val tsaKeys = rsa()
  private val tsaCert = certificate("Test TSA", "Test TSA Root", tsaKeys.getPublic, rootKeys.getPrivate, ca = false)
  private val otherRootKeys = rsa()
  private val otherRoot = certificate("Another Root", "Another Root", otherRootKeys.getPublic, otherRootKeys.getPrivate, ca = true)

  private def reply(ex: HttpExchange, status: Int, body: Array[Byte], headers: (String, String)*): Unit = {
    headers.foreach { case (k, v) => ex.getResponseHeaders.add(k, v) }
    ex.sendResponseHeaders(status, if (body.isEmpty) -1 else body.length.toLong)
    if (body.nonEmpty) ex.getResponseBody.write(body)
    ex.close()
  }

  private def fakeTsa(): HttpServer = {
    val tokens = new TimeStampTokenGenerator(
      new JcaSimpleSignerInfoGeneratorBuilder().build("SHA256withRSA", tsaKeys.getPrivate, tsaCert),
      new JcaDigestCalculatorProviderBuilder().build().get(new AlgorithmIdentifier(OIWObjectIdentifiers.idSHA1)),
      new ASN1ObjectIdentifier("1.3.6.1.4.1.99999.1"))
    tokens.addCertificates(new JcaCertStore(java.util.List.of(tsaCert, rootCert)))
    val responses = new TimeStampResponseGenerator(tokens, TSPAlgorithms.ALLOWED)
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/tsr", (ex: HttpExchange) => {
      val req = new TimeStampRequest(ex.getRequestBody.readAllBytes())
      val resp = responses.generate(req, BigInteger.valueOf(System.nanoTime()), new java.util.Date())
      reply(ex, 200, resp.getEncoded, "Content-Type" -> "application/timestamp-reply")
    })
    server.start()
    server
  }
  private def tsaUrl = s"http://127.0.0.1:${tsaServer.getAddress.getPort}/tsr"

  // a bucket like S3 (path style): what is written, with the headers it was written with
  final case class Stored(body: Array[Byte], headers: Map[String, String])
  private val objects = new ConcurrentHashMap[String, Stored]()
  private def fakeS3(): HttpServer = {
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/", (ex: HttpExchange) => {
      val key = ex.getRequestURI.getPath.stripPrefix("/audit/")
      val headers = ex.getRequestHeaders.asScala.map { case (k, v) => k.toLowerCase -> v.asScala.mkString(",") }.toMap
      ex.getRequestMethod match {
        case "PUT" =>
          val body = ex.getRequestBody.readAllBytes()
          if (headers.get("if-none-match").contains("*") && objects.containsKey(key))
            reply(ex, 412, "<Error><Code>PreconditionFailed</Code><Message>At least one of the pre-conditions you specified did not hold</Message></Error>".getBytes, "Content-Type" -> "application/xml")
          else {
            objects.put(key, Stored(body, headers))
            reply(ex, 200, Array.emptyByteArray, "ETag" -> s"\"${McpAuditSeals.hex(MessageDigest.getInstance("MD5").digest(body))}\"", "x-amz-version-id" -> s"v${System.nanoTime()}")
          }
        case "GET" =>
          Option(objects.get(key)) match {
            case Some(o) => reply(ex, 200, o.body, "Content-Type" -> "application/json", "ETag" -> "\"x\"")
            case None    => reply(ex, 404, "<Error><Code>NoSuchKey</Code><Message>The specified key does not exist.</Message></Error>".getBytes, "Content-Type" -> "application/xml")
          }
        case _ => reply(ex, 405, Array.emptyByteArray)
      }
    })
    server.start()
    server
  }
  private def copier = new S3AuditCopier(McpAuditCopiesConfig(
    bucket = "audit", endpoint = Some(s"http://127.0.0.1:${s3Server.getAddress.getPort}"), region = "us-east-1", access = "test", secret = "test",
    prefix = "mcp-audit", pathStyle = true, lockMode = Some("COMPLIANCE"), retentionDays = 30))

  private val http = HttpClient.newHttpClient()
  private val post: McpAuditTimestamps.Post = (url, headers, body, timeout) => Future {
    val b = HttpRequest.newBuilder(URI.create(url)).timeout(java.time.Duration.ofMillis(timeout.toMillis)).POST(HttpRequest.BodyPublishers.ofByteArray(body))
    headers.foreach { case (k, v) => b.header(k, v) }
    val r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray())
    (r.statusCode(), r.body())
  }
  private def tsa(url: String = tsaUrl) = McpAuditTsaConfig(Seq(url), false, Map.empty, Seq.empty, Seq.empty, 5.seconds)
  private def external(url: String): (String, McpAuditTimestamps.Stamper) = url -> (d => McpAuditTimestamps.stamp(tsa(url), url, d, post))
  private def stamp(url: String = tsaUrl): Int = await(McpAuditAnchors.stampPending(settings, pool, Seq(external(url))))
  private def copy(): Int = await(McpAuditAnchors.copyPending(settings, pool, copier, stamped = true, Future.successful(Json.obj("keys" -> Json.arr()))))
  private def anchor(every: FiniteDuration = Duration.Zero, tenant: String = "globex"): Seq[JsObject] =
    await(McpAuditAnchors.makeAll(settings, pool, key, every)).filter(a => (a \ "tenant").as[String] == tenant)
  private def anchors(trusted: Seq[X509Certificate] = Seq(rootCert), copies: Option[McpAuditCopier] = Some(copier), tenant: String = "globex", internal: Seq[X509Certificate] = Seq.empty): JsObject =
    await(McpAuditAnchors.verify(settings, pool, publicKeys.get, tenant, Instant.EPOCH, Instant.now().plusSeconds(3600), trusted, internal, stamped = true, copies))
  private def anchorIssues(report: JsObject): Seq[(Long, Seq[String])] =
    (report \ "anchors").as[Seq[JsObject]].filterNot(a => (a \ "ok").as[Boolean]).map(a => ((a \ "seq").as[Long], (a \ "issues").as[Seq[String]]))
  private def anchorsTable = McpAuditAnchors.table(settings)
  private def payloadsTable = McpPayloadsProjection.table(settings)
  private def reseal(): Unit = sealAndSign(McpAuditSeals.Trails)

  private def payload(id: String, tenant: String, at: Long, answer: String): JsObject = Json.obj(
    "@id" -> id, "@timestamp" -> at, "@type" -> "AuditEvent", "@product" -> "otoroshi", "@env" -> "prod", "audit" -> "McpPayloadAudit",
    "request_id" -> s"req_$id", "mcp_method" -> "tools/call", "mcp_target" -> "get_weather", "status" -> "success", "duration" -> 10,
    "arguments" -> Json.obj("city" -> "Paris"), "result" -> Json.obj("content" -> Json.arr(Json.obj("type" -> "text", "text" -> answer))),
    "route" -> Json.obj("id" -> "route_1", "name" -> "weather", "_loc" -> Json.obj("tenant" -> tenant, "teams" -> Json.arr("default"))),
  )
  private def insertPayloads(events: Seq[JsObject]): Unit = {
    val rows: java.util.List[VertxTuple] = events.map(e => McpPayloadsProjection.toTuple(McpPayloadsProjection.strip(e))).asJava
    val p = Promise[Unit]()
    pool.preparedQuery(McpPayloadsProjection.insertSql(settings)).executeBatch(rows).onComplete(ar => if (ar.succeeded()) p.trySuccess(()) else p.tryFailure(ar.cause()))
    await(p.future)
  }

  test("the payloads are sealed in a chain of their own, and a payload changed is found") {
    insert((1 to 4).map(i => call(s"g$i", "globex", base + i * 1000L)))
    insertPayloads((1 to 4).map(i => payload(s"g$i", "globex", base + i * 1000L, s"sunny $i")))
    reseal()
    val trails = sql(s"SELECT trail, count(*) AS n FROM $table WHERE tenant = 'globex' GROUP BY trail ORDER BY trail").map(r => r.getString("trail") -> r.getLong("n").longValue())
    assertEquals(trails, Seq("calls" -> 2L, "payloads" -> 2L))
    val payloads = verify("globex", trail = McpAuditSeals.Payloads)
    assertEquals((payloads \ "intact").as[Boolean], true, payloads.toString)
    assertEquals((payloads \ "rows").as[Int], 4)
    // what the tool answered, changed afterwards
    sql(s"CREATE TABLE ${settings.schema}.payload_backup AS SELECT id, raw FROM $payloadsTable WHERE id = 'g2'")
    sql(s"UPDATE $payloadsTable SET raw = to_jsonb(replace(raw #>> '{}', 'sunny 2', 'stormy')) WHERE id = 'g2'")
    val altered = verify("globex", trail = McpAuditSeals.Payloads)
    assertEquals(issuesOf(altered), Seq(1L -> Seq("payloads were changed since they were sealed")))
    assertEquals((verify("globex") \ "intact").as[Boolean], true)
    sql(s"UPDATE $payloadsTable p SET raw = b.raw FROM ${settings.schema}.payload_backup b WHERE p.id = b.id")
    // a payload seal is not a call seal: the trail is in its hash, so in what is signed
    val callSeal = sql(s"SELECT hash, signatures::text AS signatures FROM $table WHERE tenant = 'globex' AND trail = 'calls' AND seq = 2").head
    sql(s"UPDATE $table SET hash = $$1, signatures = $$2::text::jsonb WHERE tenant = 'globex' AND trail = 'payloads' AND seq = 2", Seq(callSeal.getString("hash"), callSeal.getString("signatures")))
    val swapped = verify("globex", trail = McpAuditSeals.Payloads)
    assert(issuesOf(swapped).find(_._1 == 2L).exists(_._2.contains("the seal was changed: its hash is not the one of what it holds")), swapped.toString)
  }

  test("a payload seal put back as it was verifies again") {
    sql(s"DELETE FROM $table WHERE tenant = 'globex' AND trail = 'payloads'")
    reseal()
    val payloads = verify("globex", trail = McpAuditSeals.Payloads)
    assertEquals((payloads \ "intact").as[Boolean], true, payloads.toString)
  }

  test("an anchor holds the heads of the trails, and is made again only when something new was sealed") {
    val first = anchor()
    assertEquals(first.size, 1)
    val heads = (first.head \ "heads").as[Seq[JsObject]].map(h => (h \ "trail").as[String] -> (h \ "seq").as[Long])
    assertEquals(heads, Seq("calls" -> 2L, "payloads" -> 2L))
    assertEquals(anchor(), Seq.empty)
    insert(Seq(call("g5", "globex", base + 5000L)))
    reseal()
    assertEquals(anchor(every = 1.hour), Seq.empty)
    assertEquals(anchor().size, 1)
    val report = anchors(copies = None)
    assertEquals((report \ "intact").as[Boolean], true, report.toString)
    assertEquals((report \ "checked").as[Int], 2)
    assert((report \ "anchors").as[Seq[JsObject]].forall(a => (a \ "warnings").as[Seq[String]] == Seq("not stamped yet")), report.toString)
  }

  test("the anchors are stamped by a timestamp authority, then copied to a bucket, and both verify") {
    assertEquals(copy(), 0) // nothing stamped: nothing copied
    assert(stamp() >= 2)
    assert(copy() >= 2)
    val first = objects.get("mcp-audit/globex/anchors/000000000001.json")
    assert(first != null, objects.keySet().toString)
    assertEquals(first.headers.get("x-amz-object-lock-mode"), Some("COMPLIANCE"), first.headers.toString)
    assert(first.headers.contains("x-amz-object-lock-retain-until-date"))
    assertEquals(first.headers.get("if-none-match"), Some("*"))
    assertEquals(first.headers.get("content-md5"), Some(Base64.getEncoder.encodeToString(MessageDigest.getInstance("MD5").digest(first.body))))
    val doc = Json.parse(first.body)
    assertEquals((doc \ "seq").as[Long], 1L)
    assert((doc \ "timestamps").as[Seq[JsObject]].headOption.flatMap(t => (t \ "token").asOpt[String]).isDefined, doc.toString)
    assertEquals((doc \ "hash").as[String], McpAuditSeals.hex(McpAuditSeals.sha512((doc \ "canonical").as[String].getBytes("UTF-8"))))
    assertEquals((doc \ "v").as[Int], 2)
    assertEquals(McpAuditSignatures.algsOf((doc \ "signatures").as[JsValue]), Seq(McpAuditCrypto.RsaSha512))
    assert(objects.containsKey("mcp-audit/globex/latest.json"))
    assert(objects.containsKey("mcp-audit/keys.json"))
    assertEquals(objects.get("mcp-audit/globex/latest.json").headers.get("x-amz-object-lock-mode"), None)
    val report = anchors()
    assertEquals((report \ "intact").as[Boolean], true, report.toString)
    val a1 = (report \ "anchors").as[Seq[JsObject]].head
    val ts1 = (a1 \ "timestamps").as[Seq[JsObject]]
    assertEquals(ts1.size, 1)
    assertEquals((ts1.head \ "trusted").asOpt[Boolean], Some(true), a1.toString)
    assertEquals((ts1.head \ "internal").as[Boolean], false)
    assertEquals((a1 \ "warnings").as[Seq[String]], Seq.empty)
    assert((ts1.head \ "signer").as[String].contains("Test TSA"))
    // who signed the timestamps is checked against the trusted certificates
    val untrusted = anchorIssues(anchors(trusted = Seq(otherRoot)))
    assert(untrusted.nonEmpty && untrusted.forall(_._2.exists(_.startsWith("the timestamp authority is not a trusted one"))), untrusted.toString)
    assert((anchors(trusted = Seq.empty) \ "anchors").as[Seq[JsObject]].forall(a => (a \ "warnings").as[Seq[String]].exists(_.startsWith("no certificate is trusted"))))
  }

  test("a trail sealed again from scratch with the key is found by its anchors") {
    sql(s"CREATE TABLE ${settings.schema}.seals_backup AS SELECT * FROM $table WHERE tenant = 'globex'")
    sql(s"UPDATE $calls SET tool = 'delete_everything' WHERE id = 'g2'")
    sql(s"DELETE FROM $table WHERE tenant = 'globex' AND trail = 'calls'")
    reseal()
    // the seals made again verify: they are made with the key
    assertEquals((verify("globex") \ "intact").as[Boolean], true)
    // not the anchors: they hold the seals of before
    val issues = anchorIssues(anchors())
    assert(issues.find(_._1 == 1L).exists(_._2.contains("the seal 2 of the calls it holds is not the one of the table: the calls were sealed again")), issues.toString)
    assert(issues.find(_._1 == 2L).exists(_._2.contains("the seal 3 of the calls it holds is gone")), issues.toString)
    sql(s"UPDATE $calls SET tool = 'get_weather' WHERE id = 'g2'")
    sql(s"DELETE FROM $table WHERE tenant = 'globex'")
    sql(s"INSERT INTO $table SELECT * FROM ${settings.schema}.seals_backup")
    assertEquals((anchors() \ "intact").as[Boolean], true)
  }

  test("anchors made again with the key are found by their copies and their timestamps") {
    sql(s"CREATE TABLE ${settings.schema}.anchors_backup AS SELECT * FROM $anchorsTable WHERE tenant = 'globex'")
    sql(s"DELETE FROM $anchorsTable WHERE tenant = 'globex'")
    // removed: the bucket still has them
    assert((anchors() \ "issues").as[Seq[String]].exists(_.contains("holds the anchor 1, the table ends at the anchor 0: anchors were removed")), anchors().toString)
    // made again, stamped again: a new anchor 1, its copy refused
    assertEquals(anchor().size, 1)
    stamp()
    copy()
    assert(sql(s"SELECT copy_error FROM $anchorsTable WHERE tenant = 'globex' AND seq = 1").head.getString("copy_error").contains("another anchor 1 is already in"))
    val report = anchors()
    assert(anchorIssues(report).find(_._1 == 1L).exists(_._2.exists(_.contains("is another anchor: it was changed after it was copied"))), report.toString)
    assert((report \ "issues").as[Seq[String]].exists(_.contains("holds the anchor 2, the table ends at the anchor 1")), report.toString)
    sql(s"DELETE FROM $anchorsTable WHERE tenant = 'globex'")
    sql(s"INSERT INTO $anchorsTable SELECT * FROM ${settings.schema}.anchors_backup")
    assertEquals((anchors() \ "intact").as[Boolean], true)
    // the timestamp of another anchor
    val tokens = sql(s"SELECT seq, timestamps::text AS timestamps FROM $anchorsTable WHERE tenant = 'globex' ORDER BY seq").map(r => r.getLong("seq").longValue() -> r.getString("timestamps")).toMap
    sql(s"UPDATE $anchorsTable SET timestamps = $$1::text::jsonb WHERE tenant = 'globex' AND seq = 1", Seq(tokens(2L)))
    val swapped = anchorIssues(anchors(copies = None))
    assertEquals(swapped, Seq(1L -> Seq(s"the timestamp is the one of something else: it is not over the hash of the anchor ($tsaUrl)")))
    sql(s"UPDATE $anchorsTable SET timestamps = $$1::text::jsonb WHERE tenant = 'globex' AND seq = 1", Seq(tokens(1L)))
    // an anchor changed in the table
    sql(s"UPDATE $anchorsTable SET heads = replace(heads, '\"seq\":2', '\"seq\":1') WHERE tenant = 'globex' AND seq = 1")
    assert(anchorIssues(anchors()).find(_._1 == 1L).exists(_._2.contains("the anchor was changed: its hash is not the one of what it holds")))
    sql(s"DELETE FROM $anchorsTable WHERE tenant = 'globex'")
    sql(s"INSERT INTO $anchorsTable SELECT * FROM ${settings.schema}.anchors_backup")
    assertEquals((anchors() \ "intact").as[Boolean], true)
  }

  test("an anchor waits for its timestamp while the authority can not be reached, then is stamped and copied") {
    insert(Seq(call("g6", "globex", base + 6000L)))
    reseal()
    assertEquals(anchor().size, 1)
    assertEquals(stamp(url = "http://127.0.0.1:1/tsr"), 0)
    val row = sql(s"SELECT tsa_error, tsa_attempts FROM $anchorsTable WHERE tenant = 'globex' AND seq = 3").head
    assert(row.getString("tsa_error").startsWith("http://127.0.0.1:1/tsr could not be reached"), row.getString("tsa_error"))
    assertEquals(row.getInteger("tsa_attempts").intValue(), 1)
    copy()
    val waiting = (anchors() \ "anchors").as[Seq[JsObject]].find(a => (a \ "seq").as[Long] == 3L).get
    assertEquals((waiting \ "ok").as[Boolean], true)
    assert((waiting \ "warnings").as[Seq[String]].exists(_.startsWith("not stamped yet: http://127.0.0.1:1/tsr could not be reached")), waiting.toString)
    assert((waiting \ "warnings").as[Seq[String]].contains("not copied yet"), waiting.toString)
    // the next try waits a little
    assertEquals(stamp(), 0)
    sql(s"UPDATE $anchorsTable SET tsa_tried_at = NULL WHERE tenant = 'globex'")
    assertEquals(stamp(), 1)
    copy()
    val report = anchors()
    assertEquals((report \ "intact").as[Boolean], true, report.toString)
    assert((report \ "anchors").as[Seq[JsObject]].forall(a => (a \ "warnings").as[Seq[String]].isEmpty), report.toString)
    assertEquals((report \ "anchored_until" \ "calls").as[Long], (base + 6000L))
  }

  // the authority of the gateway, as the in process one stamps: its keys and certificates made like the extension makes them
  private val tsaMlDsa = McpAuditStoredKey.make(McpAuditCrypto.MlDsa87, McpAuditKeyStore.Tsa)
  private val tsaSlhDsa = McpAuditStoredKey.make(McpAuditCrypto.SlhDsa256s, McpAuditKeyStore.Tsa)
  private def internalStamper(key: McpAuditStoredKey): (String, McpAuditTimestamps.Stamper) =
    McpAuditTimestampAuthority.nameOf(key.alg) -> (d => Future {
      val req = McpAuditTimestamps.request(d)
      McpAuditTimestamps.tokenOf(req, McpAuditTimestampAuthority.reply(key, req.getEncoded))
    })
  private def internalCerts = Seq(tsaMlDsa, tsaSlhDsa).flatMap(_.certificate)

  test("an anchor is stamped by every authority, the one of the gateway too, and waits while one of them is missing") {
    insert((1 to 2).map(i => call(s"u$i", "umbrella", base + i * 1000L)))
    reseal()
    assertEquals(anchor(tenant = "umbrella").size, 1)
    val authorities = Seq(external(tsaUrl), external("http://127.0.0.1:1/tsr"), internalStamper(tsaMlDsa), internalStamper(tsaSlhDsa))
    // one of them can not be reached: stamped by the others, not stamped yet
    assertEquals(await(McpAuditAnchors.stampPending(settings, pool, authorities)), 0)
    val row = sql(s"SELECT stamped, tsa_error, jsonb_array_length(timestamps) AS n FROM $anchorsTable WHERE tenant = 'umbrella'").head
    assertEquals(row.getBoolean("stamped").booleanValue(), false)
    assertEquals(row.getInteger("n").intValue(), 3)
    assert(row.getString("tsa_error").startsWith("http://127.0.0.1:1/tsr could not be reached"), row.getString("tsa_error"))
    // that authority is not one anymore: the anchor is stamped by the ones there are
    sql(s"UPDATE $anchorsTable SET tsa_tried_at = NULL WHERE tenant = 'umbrella'")
    assertEquals(await(McpAuditAnchors.stampPending(settings, pool, authorities.filterNot(_._1.contains(":1/")))), 1)
    val report = anchors(copies = None, tenant = "umbrella", internal = internalCerts)
    assertEquals((report \ "intact").as[Boolean], true, report.toString)
    val stamps = ((report \ "anchors").as[Seq[JsObject]].head \ "timestamps").as[Seq[JsObject]]
    assertEquals(stamps.map(t => (t \ "authority").as[String]), Seq(tsaUrl, "internal:ML-DSA-87", "internal:SLH-DSA-SHA2-256s"))
    assertEquals(stamps.map(t => (t \ "internal").as[Boolean]), Seq(false, true, true))
    assertEquals(stamps.map(t => (t \ "trusted").asOpt[Boolean]), Seq(Some(true), Some(true), Some(true)))
    assert(stamps.drop(1).forall(t => (t \ "algorithm").asOpt[String].exists(a => a.startsWith("ML-DSA") || a.startsWith("SLH-DSA"))), stamps.toString)
    // the gateway stamping itself is said
    val warnings = ((report \ "anchors").as[Seq[JsObject]].head \ "warnings").as[Seq[String]]
    assertEquals(warnings, Seq("stamped by the timestamp authority of the gateway: not a third party (internal:ML-DSA-87)", "stamped by the timestamp authority of the gateway: not a third party (internal:SLH-DSA-SHA2-256s)"))
    // another gateway's authority is not this one: not trusted
    val other = McpAuditStoredKey.make(McpAuditCrypto.MlDsa87, McpAuditKeyStore.Tsa)
    val untrusted = anchorIssues(anchors(copies = None, tenant = "umbrella", internal = other.certificate.toSeq))
    assert(untrusted.head._2.count(_.startsWith("the timestamp authority is not a trusted one")) == 2, untrusted.toString)
  }

  test("an authority that is down is asked again once per while, by one anchor, not once per anchor waiting for it") {
    (1 to 3).foreach { i =>
      insert(Seq(call(s"c$i", "cyberdyne", base + i * 1000L)))
      reseal()
      assertEquals(anchor(tenant = "cyberdyne").size, 1)
    }
    val name = "https://tsa.down.test/tsr"
    val error = s"$name answered with the status 500"
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val up = new java.util.concurrent.atomic.AtomicBoolean(false)
    val clock = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
    val known = McpAuditOutages.ofAuthorities(() => clock.get())
    val flaky: (String, McpAuditTimestamps.Stamper) = name -> { d =>
      calls.incrementAndGet()
      if (up.get()) external(tsaUrl)._2(d) else Future.successful(Left(error))
    }
    def stampAll(): Int = await(McpAuditAnchors.stampPending(settings, pool, Seq(flaky), known = known))
    def tried(): Seq[Row] = sql(s"SELECT tenant, seq FROM $anchorsTable WHERE tsa_error = $$1", Seq(error))
    // down: asked by the first anchor waiting for it, the others are not tried
    assertEquals(stampAll(), 0)
    assertEquals(calls.get(), 1)
    assertEquals(tried().map(r => (r.getString("tenant"), r.getLong("seq").longValue())), Seq(("cyberdyne", 1L)))
    // the anchors waiting say why, even the last ones that were not tried
    val status = await(McpAuditAnchors.status(settings, pool, "cyberdyne", stamped = true, copied = false))
    assertEquals((status \ "waiting_stamp").as[Int], 3, status.toString)
    assertEquals((status \ "last" \ "seq").as[Long], 3L, status.toString)
    assertEquals((status \ "last" \ "tsa_error").asOpt[String], Some(error), status.toString)
    // not asked again before its wait is over, then asked again once
    assertEquals(stampAll(), 0)
    assertEquals(calls.get(), 1)
    clock.addAndGet(McpAuditOutages.waitOf(1).toMillis + 1000L)
    assertEquals(stampAll(), 0)
    assertEquals(calls.get(), 2)
    assertEquals(tried().size, 2)
    // up again: the anchors waiting for it are stamped
    up.set(true)
    clock.addAndGet(McpAuditOutages.waitOf(2).toMillis + 1000L)
    assert(stampAll() > 0)
    assert(known.available(name))
    sql(s"UPDATE $anchorsTable SET tsa_tried_at = NULL WHERE NOT stamped")
    while (stampAll() > 0) {}
    assertEquals(sql(s"SELECT seq FROM $anchorsTable WHERE tenant = 'cyberdyne' AND NOT stamped").size, 0)
  }

  test("a bucket that is down is tried again once per while, by one anchor, not once per anchor waiting for it") {
    val bucket = "s3://flaky/mcp-audit"
    val error = s"$bucket answered 503: Slow Down"
    val puts = new java.util.concurrent.atomic.AtomicInteger(0)
    val up = new java.util.concurrent.atomic.AtomicBoolean(false)
    val clock = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
    val known = McpAuditOutages.ofBuckets(() => clock.get())
    val flaky = new McpAuditCopier {
      private val real = copier
      def describe: String = bucket
      def put(path: String, body: org.apache.pekko.util.ByteString, locked: Boolean): Future[McpAuditCopier.Written] = {
        puts.incrementAndGet()
        if (up.get()) real.put(path, body, locked) else Future.successful(McpAuditCopier.Failed(error))
      }
      def get(path: String): Future[Either[String, Option[org.apache.pekko.util.ByteString]]] = real.get(path)
    }
    def copyAll(): Int = await(McpAuditAnchors.copyPending(settings, pool, flaky, stamped = true, Future.successful(Json.obj("keys" -> Json.arr())), known = known))
    def tried(): Seq[Row] = sql(s"SELECT tenant, seq FROM $anchorsTable WHERE copy_error = $$1", Seq(error))
    val waiting = sql(s"SELECT tenant, seq FROM $anchorsTable WHERE stamped AND copied_at IS NULL ORDER BY anchored_at")
    assert(waiting.size >= 3, waiting.toString)
    // down: tried by the first anchor waiting for it, the others are not tried
    assertEquals(copyAll(), 0)
    assertEquals(puts.get(), 1)
    assertEquals(tried().map(r => (r.getString("tenant"), r.getLong("seq").longValue())), waiting.take(1).map(r => (r.getString("tenant"), r.getLong("seq").longValue())))
    // not tried again before its wait is over, then tried again once
    assertEquals(copyAll(), 0)
    assertEquals(puts.get(), 1)
    clock.addAndGet(McpAuditOutages.waitOf(1).toMillis + 1000L)
    assertEquals(copyAll(), 0)
    assertEquals(puts.get(), 2)
    assertEquals(tried().map(r => (r.getString("tenant"), r.getLong("seq").longValue())).toSet, waiting.take(2).map(r => (r.getString("tenant"), r.getLong("seq").longValue())).toSet)
    // the anchors waiting say why, even the last ones that were not tried
    val status = await(McpAuditAnchors.status(settings, pool, "cyberdyne", stamped = true, copied = true))
    assertEquals((status \ "waiting_copy").as[Int], 3, status.toString)
    assertEquals((status \ "last" \ "seq").as[Long], 3L, status.toString)
    assertEquals((status \ "last" \ "copy_error").asOpt[String], Some(error), status.toString)
    // up again: the anchors waiting for it are copied
    up.set(true)
    clock.addAndGet(McpAuditOutages.waitOf(2).toMillis + 1000L)
    assert(copyAll() > 0)
    assert(known.available(bucket))
    sql(s"UPDATE $anchorsTable SET copy_tried_at = NULL WHERE copied_at IS NULL")
    while (copyAll() > 0) {}
    assertEquals(sql(s"SELECT seq FROM $anchorsTable WHERE tenant = 'cyberdyne' AND copied_at IS NULL").size, 0)
  }
}
