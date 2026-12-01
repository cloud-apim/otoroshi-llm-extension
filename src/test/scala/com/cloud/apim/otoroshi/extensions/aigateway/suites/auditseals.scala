package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.auth0.jwt.algorithms.Algorithm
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
import java.security.interfaces.{RSAPrivateKey, RSAPublicKey}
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
  private def tsa(url: String = tsaUrl) = McpAuditTsaConfig(url, Map.empty, Seq.empty, Seq.empty, 5.seconds)
  private def stamp(url: String = tsaUrl): Int = await(McpAuditAnchors.stampPending(settings, pool, url, d => McpAuditTimestamps.stamp(tsa(url), d, post)))
  private def copy(): Int = await(McpAuditAnchors.copyPending(settings, pool, copier, stamped = true, Future.successful(Json.obj("keys" -> Json.arr()))))
  private def anchor(every: FiniteDuration = Duration.Zero): Seq[JsObject] =
    await(McpAuditAnchors.makeAll(settings, pool, "kid-1", key, every)).filter(a => (a \ "tenant").as[String] == "globex")
  private def anchors(trusted: Seq[X509Certificate] = Seq(rootCert), copies: Option[McpAuditCopier] = Some(copier)): JsObject =
    await(McpAuditAnchors.verify(settings, pool, _ => Some(key), "globex", Instant.EPOCH, Instant.now().plusSeconds(3600), trusted, stamped = true, copies))
  private def anchorIssues(report: JsObject): Seq[(Long, Seq[String])] =
    (report \ "anchors").as[Seq[JsObject]].filterNot(a => (a \ "ok").as[Boolean]).map(a => ((a \ "seq").as[Long], (a \ "issues").as[Seq[String]]))
  private def anchorsTable = McpAuditAnchors.table(settings)
  private def payloadsTable = McpPayloadsProjection.table(settings)
  private def reseal(): Unit = await(McpAuditSeals.sealAll(settings, pool, "kid-1", key, now(), McpAuditSeals.Trails, batch = 3))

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
    val payloads = await(McpAuditSeals.verify(settings, pool, _ => Some(key), "globex", Instant.EPOCH, Instant.now().plusSeconds(3600), McpAuditSeals.Payloads))
    assertEquals((payloads \ "intact").as[Boolean], true, payloads.toString)
    assertEquals((payloads \ "rows").as[Int], 4)
    // what the tool answered, changed afterwards
    sql(s"CREATE TABLE ${settings.schema}.payload_backup AS SELECT id, raw FROM $payloadsTable WHERE id = 'g2'")
    sql(s"UPDATE $payloadsTable SET raw = to_jsonb(replace(raw #>> '{}', 'sunny 2', 'stormy')) WHERE id = 'g2'")
    val altered = await(McpAuditSeals.verify(settings, pool, _ => Some(key), "globex", Instant.EPOCH, Instant.now().plusSeconds(3600), McpAuditSeals.Payloads))
    assertEquals(issuesOf(altered), Seq(1L -> Seq("payloads were changed since they were sealed")))
    assertEquals((verify("globex") \ "intact").as[Boolean], true)
    sql(s"UPDATE $payloadsTable p SET raw = b.raw FROM ${settings.schema}.payload_backup b WHERE p.id = b.id")
    // a payload seal is not a call seal: the trail is in what is signed
    val callSeal = sql(s"SELECT hash, signature FROM $table WHERE tenant = 'globex' AND trail = 'calls' AND seq = 1").head
    sql(s"UPDATE $table SET hash = $$1, signature = $$2 WHERE tenant = 'globex' AND trail = 'payloads' AND seq = 1", Seq(callSeal.getString("hash"), callSeal.getString("signature")))
    val swapped = await(McpAuditSeals.verify(settings, pool, _ => Some(key), "globex", Instant.EPOCH, Instant.now().plusSeconds(3600), McpAuditSeals.Payloads))
    assert(issuesOf(swapped).find(_._1 == 1L).exists(_._2.contains("its signature is the one of another seal")), swapped.toString)
  }

  test("a payload seal put back as it was verifies again") {
    sql(s"DELETE FROM $table WHERE tenant = 'globex' AND trail = 'payloads'")
    reseal()
    val payloads = await(McpAuditSeals.verify(settings, pool, _ => Some(key), "globex", Instant.EPOCH, Instant.now().plusSeconds(3600), McpAuditSeals.Payloads))
    assertEquals((payloads \ "intact").as[Boolean], true, payloads.toString)
  }

  test("the seals of a table made before the trails are the seals of the calls") {
    val legacy = settings.copy(tablePrefix = "legacy")
    val t = McpAuditSeals.table(legacy)
    sql(s"""CREATE TABLE $t (tenant TEXT NOT NULL, seq BIGINT NOT NULL, sealed_at TIMESTAMPTZ NOT NULL, from_ts TIMESTAMPTZ NOT NULL, from_us BIGINT NOT NULL,
           |from_id TEXT NOT NULL, to_ts TIMESTAMPTZ NOT NULL, to_us BIGINT NOT NULL, to_id TEXT NOT NULL, row_count INTEGER NOT NULL, merkle_root TEXT NOT NULL,
           |prev_hash TEXT NOT NULL, hash TEXT NOT NULL, kid TEXT NOT NULL, signature TEXT NOT NULL, PRIMARY KEY (tenant, seq))""".stripMargin)
    sql(s"INSERT INTO $t VALUES ('default', 1, now(), now(), 1, 'a', now(), 2, 'b', 2, 'root', 'prev', 'hash', 'kid', 'sig')")
    await(McpAuditSeals.ensureTable(legacy, pool))
    assertEquals(sql(s"SELECT trail FROM $t").map(_.getString("trail")), Seq("calls"))
    // the payloads have their own numbers
    sql(s"INSERT INTO $t (tenant, trail, seq, sealed_at, from_ts, from_us, from_id, to_ts, to_us, to_id, row_count, merkle_root, prev_hash, hash, kid, signature) VALUES ('default', 'payloads', 1, now(), now(), 1, 'a', now(), 2, 'b', 2, 'root', 'prev', 'hash', 'kid', 'sig')")
    assertEquals(sql(s"SELECT count(*) AS n FROM $t").head.getLong("n").longValue(), 2L)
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
    assert((doc \ "timestamp" \ "token").asOpt[String].isDefined)
    assertEquals((doc \ "hash").as[String], McpAuditSeals.hex(McpAuditSeals.sha256((doc \ "canonical").as[String].getBytes("UTF-8"))))
    assert(objects.containsKey("mcp-audit/globex/latest.json"))
    assert(objects.containsKey("mcp-audit/keys.json"))
    assertEquals(objects.get("mcp-audit/globex/latest.json").headers.get("x-amz-object-lock-mode"), None)
    val report = anchors()
    assertEquals((report \ "intact").as[Boolean], true, report.toString)
    val a1 = (report \ "anchors").as[Seq[JsObject]].head
    assertEquals((a1 \ "authority_trusted").asOpt[Boolean], Some(true), a1.toString)
    assertEquals((a1 \ "warnings").as[Seq[String]], Seq.empty)
    assert((a1 \ "authority").as[String].contains("Test TSA"))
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
    val tokens = sql(s"SELECT seq, tsa_token FROM $anchorsTable WHERE tenant = 'globex' ORDER BY seq").map(r => r.getLong("seq").longValue() -> r.getString("tsa_token")).toMap
    sql(s"UPDATE $anchorsTable SET tsa_token = $$1 WHERE tenant = 'globex' AND seq = 1", Seq(tokens(2L)))
    val swapped = anchorIssues(anchors(copies = None))
    assertEquals(swapped, Seq(1L -> Seq("the timestamp is the one of something else: it is not over the hash of the anchor")))
    sql(s"UPDATE $anchorsTable SET tsa_token = $$1 WHERE tenant = 'globex' AND seq = 1", Seq(tokens(1L)))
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
    assert(row.getString("tsa_error").startsWith("the timestamp authority could not be reached"), row.getString("tsa_error"))
    assertEquals(row.getInteger("tsa_attempts").intValue(), 1)
    copy()
    val waiting = (anchors() \ "anchors").as[Seq[JsObject]].find(a => (a \ "seq").as[Long] == 3L).get
    assertEquals((waiting \ "ok").as[Boolean], true)
    assert((waiting \ "warnings").as[Seq[String]].exists(_.startsWith("not stamped yet: the timestamp authority could not be reached")), waiting.toString)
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
}
