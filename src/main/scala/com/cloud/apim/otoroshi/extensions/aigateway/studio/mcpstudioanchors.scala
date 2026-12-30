package com.cloud.apim.otoroshi.extensions.aigateway.studio

import com.cloud.apim.otoroshi.extensions.aigateway.studio.McpAuditSeals.{hex, run, sha512, unhex}
import io.vertx.sqlclient.{Pool, Row}
import org.apache.pekko.http.scaladsl.model.{ContentTypes, StatusCodes}
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.connectors.s3.AccessStyle.{PathAccessStyle, VirtualHostAccessStyle}
import org.apache.pekko.stream.connectors.s3.scaladsl.S3
import org.apache.pekko.stream.connectors.s3.{ApiVersion, MemoryBufferType, S3Attributes, S3Exception, S3Headers, S3Settings}
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.util.ByteString
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.{JcaX509CertificateConverter, JcaX509CertificateHolder}
import org.bouncycastle.cms.CMSSignedData
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder
import org.bouncycastle.operator.DefaultAlgorithmNameFinder
import org.bouncycastle.tsp.{TSPAlgorithms, TimeStampRequest, TimeStampRequestGenerator, TimeStampResponse, TimeStampToken}
import otoroshi.env.Env
import otoroshi.next.analytics.exporter.UserAnalyticsExporterSettings
import otoroshi.ssl.DynamicSSLEngineProvider
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.libs.ws.WSBodyWritables.given
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.regions.providers.AwsRegionProvider

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.cert.{CertPathBuilder, CertStore, CertificateFactory, CollectionCertStoreParameters, PKIXBuilderParameters, TrustAnchor, X509CertSelector, X509Certificate}
import java.security.{MessageDigest, SecureRandom}
import java.time.temporal.ChronoUnit
import java.time.{Instant, OffsetDateTime, ZoneOffset}
import java.util.Base64
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success, Try}

/////////////////////////////////////////////////////////////////////////////////////////////////
// configuration
/////////////////////////////////////////////////////////////////////////////////////////////////

/**
 * The timestamp authorities of the anchors: RFC 3161 authorities over http (their urls, the headers they want, an api
 * key, and the certificates they are trusted for, in PEM or as ids of certificates of Otoroshi), and the one of the
 * gateway, in process (`internal`), which is not a third party.
 */
final case class McpAuditTsaConfig(urls: Seq[String], internal: Boolean, headers: Map[String, String], trustedPems: Seq[String], trustedRefs: Seq[String], timeout: FiniteDuration) {
  def trusted: Seq[X509Certificate] =
    (trustedPems.flatMap(McpAuditTimestamps.certificatesOf) ++ trustedRefs.flatMap(id => DynamicSSLEngineProvider.certificates.get(id).toSeq.flatMap(_.certificates))).distinct
  /** the names of the authorities every anchor is stamped by */
  def authorities: Seq[String] = urls ++ (if (internal) McpAuditCrypto.PostQuantum.map(McpAuditTimestampAuthority.nameOf) else Seq.empty)
  def resolved(env: Env)(using ec: ExecutionContext): Future[McpAuditTsaConfig] =
    Future.sequence(headers.toSeq.map { case (k, v) => env.vaults.fillSecretsAsync("mcp-studio-audit-tsa", v).map(k -> _) }).map(h => copy(headers = h.toMap))
}

object McpAuditTsaConfig {
  def from(json: JsObject): Option[McpAuditTsaConfig] = {
    val urls = (json.select("urls").asOpt[Seq[String]].getOrElse(Seq.empty) ++ json.select("url").asOptString.toSeq).map(_.trim).filter(_.nonEmpty).distinct
    val internal = json.select("internal").asOptBoolean.getOrElse(false)
    if (urls.isEmpty && !internal) None
    else Some(McpAuditTsaConfig(
      urls = urls,
      internal = internal,
      headers = json.select("headers").asOpt[Map[String, String]].getOrElse(Map.empty),
      trustedPems = json.select("trusted_certs").asOpt[Seq[String]].getOrElse(json.select("trusted_certs").asOptString.toSeq).filter(_.trim.nonEmpty),
      trustedRefs = json.select("trusted_cert_refs").asOpt[Seq[String]].getOrElse(Seq.empty).map(_.trim).filter(_.nonEmpty),
      timeout = json.select("timeout_ms").asOpt[Long].filter(_ > 0).getOrElse(10000L).millis,
    ))
  }
}

/**
 * The bucket the anchors are copied to (S3, or any server speaking its api), with the object lock retention of the
 * copies when the bucket has object lock on.
 */
final case class McpAuditCopiesConfig(bucket: String, endpoint: Option[String], region: String, access: String, secret: String, prefix: String, pathStyle: Boolean, lockMode: Option[String], retentionDays: Int) {
  def describe: String = s"s3://$bucket${if (prefix.isEmpty) "" else s"/$prefix"}"
  def resolved(env: Env)(using ec: ExecutionContext): Future[McpAuditCopiesConfig] = for {
    a <- env.vaults.fillSecretsAsync("mcp-studio-audit-s3", access)
    s <- env.vaults.fillSecretsAsync("mcp-studio-audit-s3", secret)
  } yield copy(access = a, secret = s)
}

object McpAuditCopiesConfig {
  def from(json: JsObject): Option[McpAuditCopiesConfig] = json.select("bucket").asOptString.map(_.trim).filter(_.nonEmpty).map { bucket =>
    val endpoint = json.select("endpoint").asOptString.map(_.trim).filter(_.nonEmpty)
    McpAuditCopiesConfig(
      bucket = bucket,
      endpoint = endpoint,
      region = json.select("region").asOptString.map(_.trim).filter(_.nonEmpty).getOrElse("us-east-1"),
      access = json.select("access").asOptString.getOrElse(""),
      secret = json.select("secret").asOptString.getOrElse(""),
      prefix = json.select("prefix").asOptString.map(_.trim.stripPrefix("/").stripSuffix("/")).getOrElse("mcp-audit"),
      // the servers other than AWS mostly want paths, AWS wants hosts
      pathStyle = json.select("path_style").asOptBoolean.getOrElse(endpoint.isDefined),
      lockMode = json.select("object_lock_mode").asOptString.map(_.trim.toUpperCase).filter(m => m == "COMPLIANCE" || m == "GOVERNANCE"),
      retentionDays = json.select("retention_days").asOpt[Int].filter(_ > 0).getOrElse(365),
    )
  }
}

/////////////////////////////////////////////////////////////////////////////////////////////////
// timestamps (RFC 3161)
/////////////////////////////////////////////////////////////////////////////////////////////////

object McpAuditTimestamps {

  final case class Stamp(token: Array[Byte], time: Instant)

  /**
   * What was found checking a token: its time, who signed it and with what, whether they are trusted, whether it is the
   * authority of the gateway itself, and what is wrong
   */
  final case class Check(time: Option[Instant], authority: Option[String], algorithm: Option[String], trusted: Option[Boolean], internal: Boolean, issues: Seq[String], warnings: Seq[String])

  type Post = (String, Seq[(String, String)], Array[Byte], FiniteDuration) => Future[(Int, Array[Byte])]
  type Stamper = Array[Byte] => Future[Either[String, Stamp]]

  def certificatesOf(pem: String): Seq[X509Certificate] =
    Try(CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(pem.trim.getBytes(StandardCharsets.UTF_8))).asScala.toSeq.collect { case c: X509Certificate => c })
      .getOrElse(Seq.empty)

  def request(digest: Array[Byte]): TimeStampRequest = {
    val gen = new TimeStampRequestGenerator()
    gen.setCertReq(true)
    gen.generate(TSPAlgorithms.SHA512, digest, new java.math.BigInteger(64, new SecureRandom()))
  }

  /** the token of an answer of a timestamp authority, checked against the request (imprint, nonce) */
  def tokenOf(req: TimeStampRequest, body: Array[Byte]): Either[String, Stamp] =
    Try {
      val resp = new TimeStampResponse(body)
      resp.validate(req)
      Option(resp.getTimeStampToken) match {
        case None        => Left(s"the timestamp authority refused the request: ${Option(resp.getStatusString).getOrElse(s"status ${resp.getStatus}")}")
        case Some(token) => Right(Stamp(token.getEncoded, token.getTimeStampInfo.getGenTime.toInstant))
      }
    } match {
      case Success(result) => result
      case Failure(e)      => Left(s"the answer of the timestamp authority is not valid: ${e.getMessage}")
    }

  /** asks a timestamp authority for a token over a digest */
  def stamp(config: McpAuditTsaConfig, url: String, digest: Array[Byte], post: Post)(using ec: ExecutionContext): Future[Either[String, Stamp]] = {
    val req = request(digest)
    post(url, ("Content-Type" -> "application/timestamp-query") +: config.headers.toSeq, req.getEncoded, config.timeout)
      .map { case (status, body) => if (status != 200) Left(s"$url answered with the status $status") else tokenOf(req, body) }
      .recover { case e: Throwable => Left(s"$url could not be reached: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}") }
  }

  def wsPost(env: Env): Post = (url, headers, body, timeout) =>
    env.Ws.url(url).withRequestTimeout(timeout).withHttpHeaders(headers*).post(body).map(r => (r.status, r.bodyAsBytes.toArray))(using env.otoroshiExecutionContext)

  /** the authorities of the danger zone, each with how it stamps */
  def stampers(env: Env, config: McpAuditTsaConfig)(using ec: ExecutionContext): Seq[(String, Stamper)] =
    config.urls.map(url => url -> ((digest: Array[Byte]) => stamp(config, url, digest, wsPost(env)))) ++
      (if (config.internal) McpAuditCrypto.PostQuantum.map(alg => McpAuditTimestampAuthority.nameOf(alg) -> McpAuditTimestampAuthority.stamper(env, alg)) else Seq.empty)

  private def trustedPath(signer: X509Certificate, others: Seq[X509Certificate], trusted: Seq[X509Certificate], at: java.util.Date): Either[String, Unit] =
    if (trusted.contains(signer)) Right(())
    else Try {
      val selector = new X509CertSelector()
      selector.setCertificate(signer)
      val params = new PKIXBuilderParameters(trusted.map(c => new TrustAnchor(c, null)).toSet.asJava, selector)
      params.setRevocationEnabled(false)
      params.setDate(at)
      params.addCertStore(CertStore.getInstance("Collection", new CollectionCertStoreParameters((signer +: others).asJava)))
      CertPathBuilder.getInstance("PKIX").build(params)
      ()
    }.toEither.left.map(e => Option(e.getMessage).getOrElse(e.getClass.getSimpleName))

  /**
   * Checks a token: it is over `digest` (SHA-512), it is signed by the certificate it names, and that certificate is
   * one of `trusted` or chains to one of them (at the time of the token), or is one of the authority of the gateway
   * (`internal`, trusted, with a warning: it is not a third party).
   */
  def check(token: Array[Byte], digest: Array[Byte], trusted: Seq[X509Certificate], internal: Seq[X509Certificate] = Seq.empty): Check =
    Try {
      val tst = new TimeStampToken(new CMSSignedData(token))
      val info = tst.getTimeStampInfo
      val time = info.getGenTime.toInstant
      val issues = Seq.newBuilder[String]
      val warnings = Seq.newBuilder[String]
      if (info.getMessageImprintAlgOID != TSPAlgorithms.SHA512) issues += "the timestamp is not over a SHA-512 hash"
      if (!java.util.Arrays.equals(info.getMessageImprintDigest, digest)) issues += "the timestamp is the one of something else: it is not over the hash of the anchor"
      val converter = new JcaX509CertificateConverter().setProvider(McpAuditCrypto.provider)
      val inToken = tst.getCertificates.getMatches(null).asScala.toSeq.collect { case h: X509CertificateHolder => h }
      val signer = (inToken ++ (trusted ++ internal).map(c => new JcaX509CertificateHolder(c))).find(h => tst.getSID.`match`(h))
      val algorithm = Try(tst.toCMSSignedData.getSignerInfos.getSigners.asScala.head.getEncryptionAlgOID)
        .toOption.map(oid => new DefaultAlgorithmNameFinder().getAlgorithmName(new org.bouncycastle.asn1.ASN1ObjectIdentifier(oid)))
      var trust: Option[Boolean] = None
      var ours = false
      signer match {
        case None => issues += "the certificate of the timestamp authority is not in the token: its signature can not be checked"
        case Some(holder) =>
          Try(tst.validate(new JcaSimpleSignerInfoVerifierBuilder().setProvider(McpAuditCrypto.provider).build(holder))) match {
            case Failure(e) => issues += s"the signature of the timestamp is not valid: ${e.getMessage}"
            case Success(_) =>
          }
          val cert = converter.getCertificate(holder)
          ours = internal.contains(cert)
          if (ours) {
            trust = Some(true)
            warnings += "stamped by the timestamp authority of the gateway: not a third party"
          } else if (trusted.isEmpty) warnings += "no certificate is trusted for the timestamp authority: who signed the timestamp is not checked"
          else trustedPath(cert, inToken.map(converter.getCertificate), trusted, java.util.Date.from(time)) match {
            case Left(err) => trust = Some(false); issues += s"the timestamp authority is not a trusted one ($err)"
            case Right(_)  => trust = Some(true)
          }
      }
      Check(Some(time), signer.map(_.getSubject.toString), algorithm, trust, ours, issues.result(), warnings.result())
    } match {
      case Success(c) => c
      case Failure(e) => Check(None, None, None, None, false, Seq(s"the timestamp is not a valid token: ${e.getMessage}"), Seq.empty)
    }
}

/**
 * The third parties of the anchors that failed (timestamp authorities, buckets), as the leader knows them. One that
 * failed is not tried again before a while, longer each time (an hour at most): one that is down is tried once per
 * while, not once per anchor waiting for it, and the logs say so when it fails, again when its error changes or every
 * hour it stays down, and when it is back.
 */
final class McpAuditOutages(waiting: String, back: String, clock: () => Long = () => System.currentTimeMillis()) {

  import McpAuditOutages.*

  private val down = new scala.collection.concurrent.TrieMap[String, Down]()

  /** the last error of one that failed */
  def error(name: String): Option[String] = down.get(name).map(_.error)

  /** one that did not fail, or whose wait is over */
  def available(name: String): Boolean = down.get(name).forall(_.retryAt <= clock())

  def failed(name: String, error: String): Unit = {
    val now = clock()
    val before = down.get(name)
    val failures = before.map(_.failures + 1).getOrElse(1)
    val wait = waitOf(failures)
    val warn = before.forall(b => b.error != error || now - b.warnedAt >= 1.hour.toMillis)
    down.put(name, Down(before.map(_.since).getOrElse(now), failures, error, now + wait.toMillis, if (warn) now else before.map(_.warnedAt).getOrElse(now)))
    val since = before.map(b => s", failing since ${Instant.ofEpochMilli(b.since)}").getOrElse("")
    val message = s"${if (error.contains(name)) error else s"$name: $error"}: $waiting$since, it is tried again in ${wait.toMinutes} min"
    if (warn) logger.warn(message) else logger.debug(message)
  }

  def succeeded(name: String): Unit = down.remove(name).foreach { d =>
    logger.info(s"$name $back, after failing for ${(clock() - d.since) / 60000L} min")
  }
}

object McpAuditOutages {
  private val logger = Logger("otoroshi-extension-mcp-studio-audit-seals")
  private final case class Down(since: Long, failures: Int, error: String, retryAt: Long, warnedAt: Long)
  /** the wait after failures in a row, the one of the anchors that failed: 2, 4, 8 … 60 minutes */
  def waitOf(failures: Int): FiniteDuration = math.min(60L, 1L << math.min(failures, 6)).minutes
  def ofAuthorities(clock: () => Long = () => System.currentTimeMillis()) = new McpAuditOutages("the anchors wait for its timestamps", "stamps the anchors again", clock)
  def ofBuckets(clock: () => Long = () => System.currentTimeMillis()) = new McpAuditOutages("the anchors wait for their copies", "takes the copies of the anchors again", clock)
  /** the timestamp authorities and the buckets as the leader, which stamps and copies the anchors, knows them */
  val authorities: McpAuditOutages = ofAuthorities()
  val buckets: McpAuditOutages = ofBuckets()
}

/////////////////////////////////////////////////////////////////////////////////////////////////
// copies
/////////////////////////////////////////////////////////////////////////////////////////////////

/** where the anchors are copied to, out of reach of the gateway once written (object lock) */
trait McpAuditCopier {
  def describe: String
  /** writes a file; when `locked`, for the retention of the bucket and never over a file already there */
  def put(path: String, body: ByteString, locked: Boolean): Future[McpAuditCopier.Written]
  def get(path: String): Future[Either[String, Option[ByteString]]]
}

object McpAuditCopier {
  sealed trait Written
  final case class Done(version: Option[String]) extends Written
  case object AlreadyThere extends Written
  final case class Failed(error: String) extends Written
}

final class S3AuditCopier(config: McpAuditCopiesConfig)(using ec: ExecutionContext, mat: Materializer) extends McpAuditCopier {

  private val attrs = {
    val base = S3Settings(
      bufferType = MemoryBufferType,
      credentialsProvider = StaticCredentialsProvider.create(AwsBasicCredentials.create(config.access, config.secret)),
      s3RegionProvider = new AwsRegionProvider { override def getRegion: Region = Region.of(config.region) },
      listBucketApiVersion = ApiVersion.ListBucketVersion2,
      // the connector sends the headers it is told it may send only: none when the settings are not read from a config
      allowedHeaders = Map(
        "PutObject" -> Set("Content-MD5", "If-None-Match", "x-amz-object-lock-mode", "x-amz-object-lock-retain-until-date"),
        "GetObject" -> Set.empty[String],
      )
    ).withAccessStyle(if (config.pathStyle) PathAccessStyle else VirtualHostAccessStyle)
    S3Attributes.settings(config.endpoint.fold(base)(base.withEndpointUrl))
  }

  private def keyOf(path: String): String = if (config.prefix.isEmpty) path else s"${config.prefix}/$path"
  private def errorOf(e: Throwable): String = e match {
    case s3: S3Exception => s"$describe answered ${s3.statusCode.intValue()}: ${s3.message}"
    case other           => s"$describe could not be reached: ${Option(other.getMessage).getOrElse(other.getClass.getSimpleName)}"
  }

  def describe: String = config.describe

  def put(path: String, body: ByteString, locked: Boolean): Future[McpAuditCopier.Written] = {
    // object lock wants the md5 of what is written
    val md5 = Base64.getEncoder.encodeToString(MessageDigest.getInstance("MD5").digest(body.toArray))
    val lock = config.lockMode.filter(_ => locked).map { mode =>
      Map("x-amz-object-lock-mode" -> mode, "x-amz-object-lock-retain-until-date" -> Instant.now().plus(config.retentionDays.toLong, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString)
    }.getOrElse(Map.empty)
    // a copy is written once: never a second version over the first one
    val once = if (locked) Map("If-None-Match" -> "*") else Map.empty[String, String]
    S3.putObject(config.bucket, keyOf(path), Source.single(body), body.length.toLong, ContentTypes.`application/json`, S3Headers().withCustomHeaders(Map("Content-MD5" -> md5) ++ lock ++ once))
      .withAttributes(attrs)
      .runWith(Sink.head)
      .map(meta => McpAuditCopier.Done(meta.versionId))
      .recover {
        case e: S3Exception if e.statusCode == StatusCodes.PreconditionFailed => McpAuditCopier.AlreadyThere
        case e: Throwable                                                    => McpAuditCopier.Failed(errorOf(e))
      }
  }

  def get(path: String): Future[Either[String, Option[ByteString]]] =
    S3.getObject(config.bucket, keyOf(path))
      .withAttributes(attrs)
      .runFold(ByteString.empty)(_ ++ _)
      .map(bytes => Right(Some(bytes)))
      .recover {
        case e: S3Exception if e.statusCode == StatusCodes.NotFound => Right(None)
        case e: Throwable                                           => Left(errorOf(e))
      }
}

/////////////////////////////////////////////////////////////////////////////////////////////////
// anchors
/////////////////////////////////////////////////////////////////////////////////////////////////

/**
 * The anchors of the audit trail: every `interval_minutes` (an hour by default) and when something new was sealed, the
 * leader writes, for each tenant, the heads of its chains of seals (the last seal of each trail, whose hash holds all
 * the seals before it) in an anchor, itself chained and signed like the seals. An anchor is then
 *
 *  - stamped by timestamp authorities (RFC 3161): third parties sign that its hash existed at a given time (the
 *    authority of the gateway, in process, is not one: a warning says so);
 *  - copied to a bucket (S3, object lock): a third party keeps it out of reach of the gateway.
 *
 * Someone holding the key of the seals can seal a trail again from scratch, the seals then verify; what they can not
 * do is change what was stamped and copied: the seals sealed again are not the ones the anchors hold, the anchors made
 * again are not the ones stamped (their timestamps are for other hashes) nor the ones in the bucket.
 *
 * Both are optional, apart: an anchor waits for the timestamps of all the authorities before being copied, so the copy
 * holds them.
 */
object McpAuditAnchors {

  val Version = 2
  private val logger = Logger("otoroshi-extension-mcp-studio-audit-seals")

  final case class TrailHead(trail: String, seq: Long, toUs: Long, hash: String) {
    def json: JsObject = Json.obj("trail" -> trail, "seq" -> seq, "to_us" -> toUs, "hash" -> hash)
  }

  def headsText(heads: Seq[TrailHead]): String = Json.stringify(JsArray(heads.sortBy(_.trail).map(_.json)))
  def headsOf(text: String): Seq[TrailHead] =
    Try(Json.parse(text).as[Seq[JsObject]].map(o => TrailHead(o.select("trail").as[String], o.select("seq").as[Long], o.select("to_us").as[Long], o.select("hash").as[String])))
      .getOrElse(Seq.empty)

  def canonical(tenant: String, seq: Long, anchoredUs: Long, heads: Seq[TrailHead], prev: String): String =
    s"mcp-audit-anchor|v$Version|$tenant|$seq|$anchoredUs|${heads.sortBy(_.trail).map(h => s"${h.trail}:${h.seq}:${h.toUs}:${h.hash}").mkString(",")}|$prev"

  def hashOf(tenant: String, seq: Long, anchoredUs: Long, heads: Seq[TrailHead], prev: String): String =
    hex(sha512(canonical(tenant, seq, anchoredUs, heads, prev).getBytes(StandardCharsets.UTF_8)))

  def messageOf(hash: String): Array[Byte] = McpAuditCrypto.messageOf("anchor", hash)

  def table(s: UserAnalyticsExporterSettings): String = s.prefixedTable("cloudapim_mcp_anchors")
  private def seals(s: UserAnalyticsExporterSettings): String = McpAuditSeals.table(s)

  def createSql(s: UserAnalyticsExporterSettings): Seq[String] = Seq(
    s"""CREATE TABLE IF NOT EXISTS ${table(s)} (
       |  tenant         TEXT        NOT NULL,
       |  seq            BIGINT      NOT NULL,
       |  anchored_at    TIMESTAMPTZ NOT NULL,
       |  anchored_us    BIGINT      NOT NULL,
       |  heads          TEXT        NOT NULL,
       |  prev_hash      TEXT        NOT NULL,
       |  hash           TEXT        NOT NULL,
       |  signatures     JSONB       NOT NULL,
       |  timestamps     JSONB       NOT NULL DEFAULT '[]'::jsonb,
       |  stamped        BOOLEAN     NOT NULL DEFAULT false,
       |  tsa_attempts   INTEGER     NOT NULL DEFAULT 0,
       |  tsa_tried_at   TIMESTAMPTZ,
       |  tsa_error      TEXT,
       |  copy_key       TEXT,
       |  copy_version   TEXT,
       |  copied_at      TIMESTAMPTZ,
       |  copy_attempts  INTEGER     NOT NULL DEFAULT 0,
       |  copy_tried_at  TIMESTAMPTZ,
       |  copy_error     TEXT,
       |  PRIMARY KEY (tenant, seq)
       |);""".stripMargin,
    s"CREATE INDEX IF NOT EXISTS idx_${s.tablePrefix}_camanchors_at ON ${table(s)} (tenant, anchored_at);",
    s"CREATE INDEX IF NOT EXISTS idx_${s.tablePrefix}_camanchors_pending ON ${table(s)} (anchored_at) WHERE NOT stamped OR copied_at IS NULL;",
  )

  def ensureTables(s: UserAnalyticsExporterSettings, pool: Pool)(using ec: ExecutionContext): Future[Unit] =
    McpAuditSeals.ensureTable(s, pool).flatMap(_ => McpAuditSeals.ensure(table(s), createSql(s), pool))

  private val Columns = "tenant, seq, anchored_at, anchored_us, heads, prev_hash, hash, signatures::text AS signatures, timestamps::text AS timestamps, stamped, tsa_attempts, tsa_tried_at, tsa_error, copy_key, copy_version, copied_at, copy_error"

  private def micros(i: Instant): Long = i.getEpochSecond * 1000000L + i.getNano / 1000L
  private def instantOf(us: Long): Instant = Instant.ofEpochSecond(us / 1000000L, (us % 1000000L) * 1000L)
  private def odt(i: Instant): OffsetDateTime = OffsetDateTime.ofInstant(i, ZoneOffset.UTC)
  private def safe(tenant: String): String = tenant.replaceAll("[^A-Za-z0-9._-]", "_")
  def pathOf(tenant: String, seq: Long): String = f"${safe(tenant)}/anchors/$seq%012d.json"
  def latestPathOf(tenant: String): String = s"${safe(tenant)}/latest.json"
  val KeysPath = "keys.json"

  private def signaturesOf(r: Row): JsValue = Option(r.getString("signatures")).flatMap(t => Try(Json.parse(t)).toOption).getOrElse(JsArray())
  private def timestampsOf(r: Row): Seq[JsObject] = Option(r.getString("timestamps")).flatMap(t => Try(Json.parse(t).as[Seq[JsObject]]).toOption).getOrElse(Seq.empty)

  /** the last seal of each trail of a tenant */
  def headsNow(s: UserAnalyticsExporterSettings, pool: Pool, tenant: String)(using ec: ExecutionContext): Future[Seq[TrailHead]] =
    run(pool, s"SELECT DISTINCT ON (trail) trail, seq, to_us, hash FROM ${seals(s)} WHERE tenant = $$1 ORDER BY trail, seq DESC", Seq(tenant))
      .map(_.map(r => TrailHead(r.getString("trail"), r.getLong("seq").longValue(), r.getLong("to_us").longValue(), r.getString("hash"))))

  private def lastOf(s: UserAnalyticsExporterSettings, pool: Pool, tenant: String)(using ec: ExecutionContext): Future[Option[Row]] =
    run(pool, s"SELECT $Columns FROM ${table(s)} WHERE tenant = $$1 ORDER BY seq DESC LIMIT 1", Seq(tenant)).map(_.headOption)

  /** anchors the heads of every tenant whose last anchor is older than `every` and something was sealed since */
  def makeAll(s: UserAnalyticsExporterSettings, pool: Pool, signer: McpAuditSigner, every: FiniteDuration, now: Instant = Instant.now())(using ec: ExecutionContext): Future[Seq[JsObject]] =
    for {
      _       <- ensureTables(s, pool)
      tenants <- McpAuditSeals.tenantsOf(pool, seals(s))
      made    <- tenants.foldLeft(Future.successful(Seq.empty[JsObject])) { (acc, tenant) =>
        acc.flatMap(done => makeFor(s, pool, signer, tenant, every, now).map(done ++ _))
      }
    } yield made

  def makeFor(s: UserAnalyticsExporterSettings, pool: Pool, signer: McpAuditSigner, tenant: String, every: FiniteDuration, now: Instant)(using ec: ExecutionContext): Future[Option[JsObject]] =
    for {
      heads <- headsNow(s, pool, tenant)
      last  <- lastOf(s, pool, tenant)
      made  <- {
        val same = last.exists(r => r.getString("heads") == headsText(heads))
        val due = last.forall(r => !r.getOffsetDateTime("anchored_at").toInstant.plusMillis(every.toMillis).isAfter(now))
        if (heads.isEmpty || same || !due) Future.successful(None)
        else {
          val seq = last.map(_.getLong("seq").longValue() + 1).getOrElse(1L)
          val prev = last.map(_.getString("hash")).getOrElse(McpAuditSeals.Zero)
          val us = micros(now)
          val hash = hashOf(tenant, seq, us, heads, prev)
          Future(signer.sign(messageOf(hash))).flatMap { signatures =>
            run(pool,
              s"""INSERT INTO ${table(s)} (tenant, seq, anchored_at, anchored_us, heads, prev_hash, hash, signatures)
                 |VALUES ($$1, $$2, $$3, $$4, $$5, $$6, $$7, $$8::text::jsonb) ON CONFLICT DO NOTHING RETURNING seq""".stripMargin,
              Seq(tenant, java.lang.Long.valueOf(seq), odt(instantOf(us)), java.lang.Long.valueOf(us), headsText(heads), prev, hash, Json.stringify(signatures))
            ).map(inserted => inserted.headOption.map(_ => Json.obj("tenant" -> tenant, "seq" -> seq, "hash" -> hash, "heads" -> JsArray(heads.map(_.json)))))
          }
        }
      }
    } yield made

  // a step failed, its next try waits a little longer each time, an hour at most
  private val Backoff = "least(60, power(2, ATTEMPTS)) * interval '1 minute'"

  /**
   * Has the anchors not stamped yet stamped by the authorities that did not stamp them yet, `limit` anchors at most: an
   * anchor is stamped once every authority did. An authority that failed waits (`known`) before being asked again,
   * by the first anchor missing its timestamp: the anchors after it are left as they are, not tried. Gives how many
   * anchors were stamped.
   */
  def stampPending(s: UserAnalyticsExporterSettings, pool: Pool, authorities: Seq[(String, McpAuditTimestamps.Stamper)], limit: Int = 10, known: McpAuditOutages = McpAuditOutages.authorities)(using ec: ExecutionContext): Future[Int] = {
    def stampsOf(names: Seq[String]): String = Json.stringify(JsArray(names.map(name => Json.obj("authority" -> name))))
    if (authorities.isEmpty) Future.successful(0)
    else ensureTables(s, pool).flatMap { _ =>
      // not the anchors that only miss the timestamps of authorities that failed and wait: they are not tried. The ones
      // that miss none (an authority is not one anymore) are stamped as they are
      run(pool,
        s"""SELECT tenant, seq, hash, timestamps::text AS timestamps FROM ${table(s)} WHERE NOT stamped
           |AND NOT (timestamps @> $$1::text::jsonb AND NOT timestamps @> $$2::text::jsonb)
           |AND (tsa_tried_at IS NULL OR tsa_tried_at < now() - ${Backoff.replace("ATTEMPTS", "tsa_attempts")}) ORDER BY anchored_at LIMIT $limit""".stripMargin,
        Seq(stampsOf(authorities.map(_._1).filter(known.available)), stampsOf(authorities.map(_._1))))
    }.flatMap { rows =>
      rows.foldLeft(Future.successful(0)) { (acc, row) =>
        acc.flatMap { done =>
          val key: Seq[AnyRef] = Seq(row.getString("tenant"), row.getLong("seq"))
          val existing = timestampsOf(row)
          val missing = authorities.filterNot { case (name, _) => existing.exists(_.select("authority").asOpt[String].contains(name)) }
          missing.foldLeft(Future.successful((existing, Seq.empty[String], false))) { case (acc2, (name, stamper)) =>
            acc2.flatMap { case (stamps, errors, tried) =>
              if (!known.available(name)) Future.successful((stamps, errors :+ known.error(name).getOrElse(name), tried))
              else stamper(unhex(row.getString("hash"))).map {
                case Right(st) =>
                  known.succeeded(name)
                  (stamps :+ Json.obj("authority" -> name, "time" -> st.time.toString, "token" -> Base64.getEncoder.encodeToString(st.token)), errors, true)
                case Left(err) =>
                  known.failed(name, err)
                  (stamps, errors :+ err, true)
              }
            }
          }.flatMap {
            // every authority it misses failed on an anchor before it: not tried
            case (_, errors, false) if errors.nonEmpty => Future.successful(done)
            case (stamps, errors, _) =>
              val complete = errors.isEmpty
              run(pool, s"UPDATE ${table(s)} SET timestamps = $$3::text::jsonb, stamped = $$4, tsa_error = $$5, tsa_tried_at = now(), tsa_attempts = tsa_attempts + 1 WHERE tenant = $$1 AND seq = $$2",
                key ++ Seq(Json.stringify(JsArray(stamps)), java.lang.Boolean.valueOf(complete), (if (complete) null else errors.mkString(", ")))).map(_ => if (complete) done + 1 else done)
          }
        }
      }
    }
  }

  /** an anchor as it is copied, and as it is given to the auditors: everything needed to check it elsewhere */
  def documentOf(r: Row): JsObject = {
    val tenant = r.getString("tenant")
    val seq = r.getLong("seq").longValue()
    val us = r.getLong("anchored_us").longValue()
    val heads = headsOf(r.getString("heads"))
    Json.obj(
      "type" -> "mcp-audit-anchor",
      "v" -> Version,
      "tenant" -> tenant,
      "seq" -> seq,
      "anchored_at" -> instantOf(us).toString,
      "anchored_us" -> us,
      "heads" -> JsArray(heads.map(_.json)),
      "prev_hash" -> r.getString("prev_hash"),
      "hash" -> r.getString("hash"),
      "canonical" -> canonical(tenant, seq, us, heads, r.getString("prev_hash")),
      "signatures" -> signaturesOf(r),
      "timestamps" -> JsArray(timestampsOf(r)),
    )
  }

  /**
   * Copies the anchors not copied yet, `limit` at most, the ones stamped only when `stamped` (timestamp authorities are
   * set), then the last anchor of each tenant copied (`latest.json`) and the public keys (`keys.json`). A bucket that
   * failed waits (`known`) before being tried again, by the first anchor not copied: the anchors after it are left as
   * they are, not tried. Gives how many were copied.
   */
  def copyPending(s: UserAnalyticsExporterSettings, pool: Pool, copier: McpAuditCopier, stamped: Boolean, keys: => Future[JsObject], limit: Int = 10, known: McpAuditOutages = McpAuditOutages.buckets)(using ec: ExecutionContext): Future[Int] = {
    val bucket = copier.describe
    if (!known.available(bucket)) Future.successful(0)
    else ensureTables(s, pool).flatMap { _ =>
      run(pool,
        s"""SELECT $Columns FROM ${table(s)} WHERE copied_at IS NULL AND (NOT $$1::boolean OR stamped)
           |AND (copy_tried_at IS NULL OR copy_tried_at < now() - ${Backoff.replace("ATTEMPTS", "copy_attempts")}) ORDER BY anchored_at LIMIT $limit""".stripMargin,
        Seq(java.lang.Boolean.valueOf(stamped)))
    }.flatMap { rows =>
      rows.foldLeft(Future.successful((Set.empty[String], 0))) { (acc, row) =>
        acc.flatMap { case done @ (tenants, count) =>
          val tenant = row.getString("tenant")
          val key: Seq[AnyRef] = Seq(tenant, row.getLong("seq"))
          val path = pathOf(tenant, row.getLong("seq").longValue())
          def copied(version: Option[String]) = {
            known.succeeded(bucket)
            run(pool, s"UPDATE ${table(s)} SET copy_key = $$3, copy_version = $$4, copied_at = now(), copy_error = NULL, copy_tried_at = now(), copy_attempts = copy_attempts + 1 WHERE tenant = $$1 AND seq = $$2",
              key ++ Seq(path, version.orNull)).map(_ => (tenants + tenant, count + 1))
          }
          // the bucket failing is said once for all the anchors waiting for it, an anchor that can not be copied each time
          def failed(err: String, bucketDown: Boolean) = {
            if (bucketDown) known.failed(bucket, err)
            else {
              known.succeeded(bucket)
              logger.warn(s"the anchor ${row.getLong("seq")} of $tenant could not be copied: $err")
            }
            run(pool, s"UPDATE ${table(s)} SET copy_error = $$3, copy_tried_at = now(), copy_attempts = copy_attempts + 1 WHERE tenant = $$1 AND seq = $$2", key :+ err).map(_ => done)
          }
          // the bucket failed on an anchor before it: not tried
          if (!known.available(bucket)) Future.successful(done)
          else copier.put(path, ByteString(Json.prettyPrint(documentOf(row))), locked = true).flatMap {
            case McpAuditCopier.Done(version) => copied(version)
            // written before without the table knowing it (a step that failed after it), or another anchor
            case McpAuditCopier.AlreadyThere =>
              copier.get(path).flatMap {
                case Right(Some(bytes)) if Try(Json.parse(bytes.utf8String)).toOption.exists(doc => same(doc, row)) => copied(None)
                case Right(_)  => failed(s"another anchor ${row.getLong("seq")} is already in $bucket", bucketDown = false)
                case Left(err) => failed(err, bucketDown = true)
              }
            case McpAuditCopier.Failed(err) => failed(err, bucketDown = true)
          }
        }
      }.flatMap { case (tenants, count) =>
        if (tenants.isEmpty) Future.successful(0)
        else {
          val latest = tenants.toSeq.foldLeft(Future.successful(())) { (acc, tenant) =>
            acc.flatMap { _ =>
              run(pool, s"SELECT $Columns FROM ${table(s)} WHERE tenant = $$1 AND copied_at IS NOT NULL ORDER BY seq DESC LIMIT 1", Seq(tenant)).flatMap {
                case Seq(row) => copier.put(latestPathOf(tenant), ByteString(Json.prettyPrint(documentOf(row))), locked = false).map(_ => ())
                case _        => Future.successful(())
              }
            }
          }
          latest.flatMap(_ => keys).flatMap(k => copier.put(KeysPath, ByteString(Json.prettyPrint(k)), locked = false)).map(_ => count)
        }
      }
    }
  }

  private val KidsOf = "SELECT DISTINCT jsonb_array_elements(signatures)->>'kid' AS kid FROM"

  /** the keys that signed the seals and the anchors */
  def allKids(s: UserAnalyticsExporterSettings, pool: Pool)(using ec: ExecutionContext): Future[Seq[String]] =
    ensureTables(s, pool).flatMap(_ => run(pool, s"$KidsOf ${seals(s)} WHERE signatures IS NOT NULL UNION $KidsOf ${table(s)}").map(_.flatMap(r => Option(r.getString("kid")))))

  def kids(s: UserAnalyticsExporterSettings, pool: Pool, tenant: String)(using ec: ExecutionContext): Future[Seq[String]] =
    ensureTables(s, pool).flatMap(_ => run(pool, s"$KidsOf ${table(s)} WHERE tenant = $$1", Seq(tenant)).map(_.flatMap(r => Option(r.getString("kid")))))

  private def doneOf(r: Row, stamped: Boolean, copied: Boolean): Boolean =
    (!stamped || r.getBoolean("stamped").booleanValue()) && (!copied || r.getOffsetDateTime("copied_at") != null)

  private def anchoredUntil(r: Option[Row]): JsObject =
    Json.obj("anchored_until" -> r.map(row => JsObject(headsOf(row.getString("heads")).map(h => h.trail -> JsNumber(h.toUs / 1000L)))).getOrElse(JsNull).as[JsValue])

  private def stampedAt(r: Row): JsValue =
    timestampsOf(r).flatMap(_.select("time").asOpt[String]).flatMap(t => Try(Instant.parse(t)).toOption).maxOption.map(t => JsNumber(t.toEpochMilli)).getOrElse(JsNull)

  /** the last anchor of a tenant, the last one done (stamped and copied when they are set), and what is waiting */
  def status(s: UserAnalyticsExporterSettings, pool: Pool, tenant: String, stamped: Boolean, copied: Boolean)(using ec: ExecutionContext): Future[JsObject] =
    for {
      _       <- ensureTables(s, pool)
      rows    <- run(pool, s"SELECT $Columns FROM ${table(s)} WHERE tenant = $$1 ORDER BY seq DESC LIMIT 200", Seq(tenant))
    } yield {
      val done = rows.find(r => doneOf(r, stamped, copied))
      val last = rows.headOption
      // why the anchors wait: while an authority or the bucket is down, only one anchor tries it again, the last ones are not tried
      val stampError = rows.iterator.filterNot(_.getBoolean("stamped").booleanValue()).flatMap(r => Option(r.getString("tsa_error"))).nextOption()
      val copyError = rows.iterator.filter(_.getOffsetDateTime("copied_at") == null).flatMap(r => Option(r.getString("copy_error"))).nextOption()
      Json.obj(
        "last" -> last.map(r => Json.obj(
          "seq" -> r.getLong("seq").longValue(),
          "anchored_at" -> r.getOffsetDateTime("anchored_at").toInstant.toEpochMilli,
          "stamped_at" -> (if (r.getBoolean("stamped").booleanValue()) stampedAt(r) else JsNull),
          "copied_at" -> Option(r.getOffsetDateTime("copied_at")).map(t => JsNumber(t.toInstant.toEpochMilli)).getOrElse(JsNull).as[JsValue],
          "tsa_error" -> Option(r.getString("tsa_error")).orElse(stampError).map(JsString.apply).getOrElse(JsNull).as[JsValue],
          "copy_error" -> Option(r.getString("copy_error")).orElse(copyError).map(JsString.apply).getOrElse(JsNull).as[JsValue],
          "algorithms" -> McpAuditSignatures.algsOf(signaturesOf(r)),
          "authorities" -> timestampsOf(r).flatMap(_.select("authority").asOpt[String]),
        )).getOrElse(JsNull).as[JsValue],
        "waiting_stamp" -> (if (stamped) rows.count(r => !r.getBoolean("stamped").booleanValue()) else 0),
        "waiting_copy" -> (if (copied) rows.count(_.getOffsetDateTime("copied_at") == null) else 0),
      ) ++ anchoredUntil(done)
    }

  private def same(doc: JsValue, r: Row): Boolean =
    doc.select("hash").asOpt[String].contains(r.getString("hash")) &&
      doc.select("signatures").asOpt[JsValue].contains(signaturesOf(r)) &&
      doc.select("prev_hash").asOpt[String].contains(r.getString("prev_hash")) &&
      doc.select("timestamps").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap(_.select("token").asOpt[String]) == timestampsOf(r).flatMap(_.select("token").asOpt[String])

  // a page of anchors checked, its last anchor (what the next page is chained to), and the last one done
  private final case class CheckedPage(anchors: Seq[JsObject], last: Option[(Long, String)], done: Option[Row])

  /**
   * Checks the anchors of a tenant made from `from` to `to`, or the ones after the anchor `after`: their hash, signatures
   * and chain, the seals they hold against the seals of the table, their timestamps, and their copy in the bucket. Read by
   * pages, for `within` at most, and reported the way the seals are (see `McpAuditSeals.verify`).
   */
  def verify(
      s: UserAnalyticsExporterSettings,
      pool: Pool,
      keyOf: String => Option[McpAuditPublicKey],
      tenant: String,
      from: Instant,
      to: Instant,
      trusted: Seq[X509Certificate],
      internal: Seq[X509Certificate],
      stamped: Boolean,
      copier: Option[McpAuditCopier],
      after: Long = 0L,
      pageSize: Int = 100,
      within: FiniteDuration = 1.day,
      most: Int = McpAuditListing.Most
  )(using ec: ExecutionContext): Future[JsObject] = {
    val deadline = within.fromNow
    def pages(listed: McpAuditListing, prev: Option[(Long, String)], done: Option[Row]): Future[(McpAuditListing, Long, Long, Option[Row])] = {
      val seq = prev.map(_._1).getOrElse(after)
      verifyPage(s, pool, keyOf, tenant, from, to, trusted, internal, stamped, copier, prev, seq, pageSize).flatMap { page =>
        val all = listed.add(page.anchors, most)
        val next = page.last.map(_._1).getOrElse(seq)
        val lastDone = page.done.orElse(done)
        if (page.anchors.size < pageSize) Future.successful((all, next, 0L, lastDone))
        else if (deadline.isOverdue())
          run(pool, s"SELECT count(*) AS n FROM ${table(s)} WHERE tenant = $$1 AND anchored_at >= $$2 AND anchored_at <= $$3 AND seq > $$4", Seq(tenant, odt(from), odt(to), java.lang.Long.valueOf(next)))
            .map(r => (all, next, r.headOption.map(_.getLong("n").longValue()).getOrElse(0L), lastDone))
        else pages(all, page.last, lastDone)
      }
    }
    for {
      _       <- ensureTables(s, pool)
      // the anchor the check goes on after, when it is still there
      start   <- if (after <= 0) Future.successful(None)
                 else run(pool, s"SELECT seq, hash FROM ${table(s)} WHERE tenant = $$1 AND seq = $$2", Seq(tenant, java.lang.Long.valueOf(after))).map(_.headOption.map(r => (r.getLong("seq").longValue(), r.getString("hash"))))
      (listed, seq, left, done) <- pages(McpAuditListing.empty, start, None)
      lastRow <- lastOf(s, pool, tenant)
      lastSeq  = lastRow.map(_.getLong("seq").longValue()).getOrElse(0L)
      // an anchor after the last one of the table in the bucket: the last ones were removed
      next    <- copier match {
        case None    => Future.successful(None)
        case Some(c) => c.get(pathOf(tenant, lastSeq + 1)).map(Some(_))
      }
    } yield {
      val generalIssues = next match {
        case Some(Right(Some(_))) => Seq(s"${copier.map(_.describe).getOrElse("the bucket")} holds the anchor ${lastSeq + 1}, the table ends at the anchor $lastSeq: anchors were removed")
        case _                    => Seq.empty
      }
      Json.obj(
        "tenant" -> tenant,
        "intact" -> (left == 0 && generalIssues.isEmpty && listed.altered == 0),
        "complete" -> (left == 0),
        "checked" -> listed.checked,
        "left" -> left,
        "next" -> seq,
        "altered" -> listed.altered,
        "anchors" -> listed.items,
        "issues" -> generalIssues,
        "stamped" -> stamped,
        "copies" -> copier.map(c => JsString(c.describe)).getOrElse(JsNull).as[JsValue],
        "last_seq" -> lastSeq,
      ) ++ anchoredUntil(done)
    }
  }

  // the first `pageSize` anchors of a period after the anchor `after`, chained to `chained` when it is known
  private def verifyPage(
      s: UserAnalyticsExporterSettings,
      pool: Pool,
      keyOf: String => Option[McpAuditPublicKey],
      tenant: String,
      from: Instant,
      to: Instant,
      trusted: Seq[X509Certificate],
      internal: Seq[X509Certificate],
      stamped: Boolean,
      copier: Option[McpAuditCopier],
      chained: Option[(Long, String)],
      after: Long,
      pageSize: Int
  )(using ec: ExecutionContext): Future[CheckedPage] =
    for {
      rows    <- run(pool, s"SELECT $Columns FROM ${table(s)} WHERE tenant = $$1 AND anchored_at >= $$2 AND anchored_at <= $$3 AND seq > $$4 ORDER BY seq LIMIT $pageSize",
        Seq(tenant, odt(from), odt(to), java.lang.Long.valueOf(after)))
      before  <- rows.headOption.map(_.getLong("seq").longValue()).filter(_ > 1) match {
        case Some(_) if chained.isDefined => Future.successful(chained)
        case Some(seq) => run(pool, s"SELECT seq, hash FROM ${table(s)} WHERE tenant = $$1 AND seq = $$2", Seq(tenant, java.lang.Long.valueOf(seq - 1))).map(_.headOption.map(r => (r.getLong("seq").longValue(), r.getString("hash"))).orElse(Some((-1L, ""))))
        case None      => Future.successful(Some((0L, McpAuditSeals.Zero)))
      }
      heads    = rows.flatMap(r => headsOf(r.getString("heads")))
      stored  <- if (heads.isEmpty) Future.successful(Map.empty[(String, Long), String])
                 else run(pool, s"SELECT trail, seq, hash FROM ${seals(s)} WHERE tenant = $$1 AND seq = ANY($$2)", Seq(tenant, heads.map(h => java.lang.Long.valueOf(h.seq)).distinct.toArray))
                   .map(_.map(r => (r.getString("trail"), r.getLong("seq").longValue()) -> r.getString("hash")).toMap)
      // the copy of every anchor is read, the ones the table says were not copied too
      copies  <- copier match {
        case None => Future.successful(Map.empty[Long, Either[String, Option[ByteString]]])
        case Some(c) =>
          rows.foldLeft(Future.successful(Map.empty[Long, Either[String, Option[ByteString]]])) { (acc, r) =>
            acc.flatMap(m => c.get(pathOf(tenant, r.getLong("seq").longValue())).map(res => m + (r.getLong("seq").longValue() -> res)))
          }
      }
    } yield {
      var prev = before
      val results = rows.map { r =>
        val issues = Seq.newBuilder[String]
        val warnings = Seq.newBuilder[String]
        val seq = r.getLong("seq").longValue()
        val us = r.getLong("anchored_us").longValue()
        val anchorHeads = headsOf(r.getString("heads"))
        val hash = r.getString("hash")
        val prevHash = r.getString("prev_hash")
        if (hashOf(tenant, seq, us, anchorHeads, prevHash) != hash) issues += "the anchor was changed: its hash is not the one of what it holds"
        issues ++= McpAuditSignatures.check(signaturesOf(r), messageOf(hash), keyOf)
        prev match {
          case Some((p, _)) if p < 0              => issues += "the anchor before it is missing"
          case Some((p, _)) if p != seq - 1       => issues += s"the anchors ${p + 1} to ${seq - 1} are missing"
          case Some((_, h)) if h != prevHash      => issues += "the chain is broken: the anchor before it is not the one it was made after"
          case _                                  =>
        }
        prev = Some((seq, hash))
        anchorHeads.foreach { h =>
          stored.get((h.trail, h.seq)) match {
            case None                      => issues += s"the seal ${h.seq} of the ${h.trail} it holds is gone"
            case Some(sh) if sh != h.hash  => issues += s"the seal ${h.seq} of the ${h.trail} it holds is not the one of the table: the ${h.trail} were sealed again"
            case _                         =>
          }
        }
        val made = instantOf(us)
        val checks = timestampsOf(r).map { ts =>
          val name = ts.select("authority").asOpt[String].getOrElse("?")
          val c = ts.select("token").asOpt[String].flatMap(t => Try(Base64.getDecoder.decode(t)).toOption) match {
            case None        => McpAuditTimestamps.Check(None, None, None, None, false, Seq("its token is not readable"), Seq.empty)
            case Some(token) => McpAuditTimestamps.check(token, unhex(hash), trusted, internal)
          }
          issues ++= c.issues.map(i => s"$i ($name)")
          warnings ++= c.warnings.map(w => s"$w ($name)")
          c.time.foreach { t =>
            if (t.isBefore(made.minusSeconds(300))) issues += s"it was stamped before it was made ($name)"
            else if (t.isAfter(made.plus(1, ChronoUnit.DAYS))) warnings += s"it was stamped ${java.time.Duration.between(made, t).toHours} hours after it was made ($name)"
          }
          Json.obj(
            "authority" -> name,
            "time" -> c.time.map(t => JsNumber(t.toEpochMilli)).getOrElse(JsNull).as[JsValue],
            "signer" -> c.authority.map(JsString.apply).getOrElse(JsNull).as[JsValue],
            "algorithm" -> c.algorithm.map(JsString.apply).getOrElse(JsNull).as[JsValue],
            "trusted" -> c.trusted.map(JsBoolean.apply).getOrElse(JsNull).as[JsValue],
            "internal" -> c.internal,
          )
        }
        if (stamped && !r.getBoolean("stamped").booleanValue()) warnings += Option(r.getString("tsa_error")).map(e => s"not stamped yet: $e").getOrElse("not stamped yet")
        copier.foreach { c =>
          val copied = r.getString("copy_key") != null
          copies.get(seq) match {
            case Some(Right(None)) =>
              if (copied) issues += s"its copy is gone from ${c.describe}"
              else warnings += Option(r.getString("copy_error")).map(e => s"not copied yet: $e").getOrElse("not copied yet")
            case Some(Right(Some(bytes))) =>
              Try(Json.parse(bytes.utf8String)).toOption match {
                case Some(doc) if same(doc, r) =>
                case _                         => issues += s"its copy in ${c.describe} is another anchor: it was changed after it was copied"
              }
            case Some(Left(err)) => warnings += s"its copy could not be read: $err"
            case None            =>
          }
        }
        if (copier.isEmpty && r.getString("copy_key") != null) warnings += "the copies are not set anymore: its copy was not read"
        val all = issues.result()
        Json.obj(
          "seq" -> seq,
          "anchored_at" -> made.toEpochMilli,
          "heads" -> JsArray(anchorHeads.map(_.json)),
          "hash" -> hash,
          "signatures" -> McpAuditSignatures.describe(signaturesOf(r)),
          "timestamps" -> checks,
          "stamped_at" -> stampedAt(r),
          "copied_at" -> Option(r.getOffsetDateTime("copied_at")).map(t => JsNumber(t.toInstant.toEpochMilli)).getOrElse(JsNull).as[JsValue],
          "copy" -> Option(r.getString("copy_key")).map(k => JsString(copier.map(c => s"${c.describe}/$k").getOrElse(k))).getOrElse(JsNull).as[JsValue],
          "ok" -> all.isEmpty,
          "issues" -> all,
          "warnings" -> warnings.result().distinct,
        )
      }
      CheckedPage(results, rows.lastOption.map(r => (r.getLong("seq").longValue(), r.getString("hash"))), rows.reverse.find(r => doneOf(r, stamped, copier.isDefined)))
    }

  /** the anchors of a tenant made from `from` to `to`, as documents, for the auditors: more than `maxAnchors` are refused */
  def exportAnchors(s: UserAnalyticsExporterSettings, pool: Pool, tenant: String, from: Instant, to: Instant, maxAnchors: Int = McpAuditProof.MaxAnchors)(using ec: ExecutionContext): Future[Seq[JsObject]] =
    ensureTables(s, pool).flatMap { _ =>
      run(pool, s"SELECT $Columns FROM ${table(s)} WHERE tenant = $$1 AND anchored_at >= $$2 AND anchored_at <= $$3 ORDER BY seq LIMIT ${maxAnchors + 1}", Seq(tenant, odt(from), odt(to))).map { rows =>
        McpAuditProof.within(rows.size, maxAnchors, "anchors")
        rows.map(documentOf)
      }
    }
}

/** what a check lists: everything up to `most`, then what has something to say only (what is altered first) */
final case class McpAuditListing(items: Seq[JsObject], checked: Int, altered: Int) {
  private def ok(o: JsObject): Boolean = o.select("ok").asOpt[Boolean].contains(true)
  def add(more: Seq[JsObject], most: Int): McpAuditListing = {
    val all = items ++ more
    val count = checked + more.size
    val listed =
      if (count <= most) all
      else {
        val (fine, broken) = all.partition(ok)
        val kept = broken.take(most)
        (kept ++ fine.filter(_.select("warnings").asOpt[Seq[String]].exists(_.nonEmpty)).take(most - kept.size)).sortBy(_.select("seq").asOpt[Long].getOrElse(0L))
      }
    McpAuditListing(listed, count, altered + more.count(o => !ok(o)))
  }
}

object McpAuditListing {
  val Most = 200
  val empty: McpAuditListing = McpAuditListing(Seq.empty, 0, 0)
}

object McpAuditProof {
  // what goes in a proof, at most: past it, a shorter period. The seals of a week and the anchors of two months, with
  // the default intervals
  val MaxSeals = 10000
  val MaxAnchors = 2000
  // the rows that go with their seals
  val MaxRows = 50000
  def within(count: Int, max: Int, what: String): Unit =
    if (count > max) throw AiStudioApiError.badRequest(s"this period has more than $max $what, the most a proof holds: narrow the period")
  def pemOf(cert: X509Certificate): String = McpAuditCrypto.pem("CERTIFICATE", cert.getEncoded)
}

/**
 * What the leader does after sealing, when `audit_seals.anchoring.enabled` is on: anchor, stamp, copy.
 */
object McpAuditAnchoring {

  def run(env: Env, s: UserAnalyticsExporterSettings, pool: Pool, signer: McpAuditSigner, config: McpStudioConfig)(using ec: ExecutionContext): Future[Unit] = {
    given Materializer = env.otoroshiMaterializer
    for {
      _      <- McpAuditAnchors.makeAll(s, pool, signer, config.anchorEvery)
      tsa    <- config.timestamps.map(_.resolved(env).map(Some(_))).getOrElse(Future.successful(None))
      _      <- tsa match {
        case None    => Future.successful(0)
        case Some(t) => McpAuditAnchors.stampPending(s, pool, McpAuditTimestamps.stampers(env, t))
      }
      copies <- config.copies.map(_.resolved(env).map(Some(_))).getOrElse(Future.successful(None))
      _      <- copies match {
        case None    => Future.successful(0)
        case Some(c) => McpAuditAnchors.copyPending(s, pool, new S3AuditCopier(c), stamped = tsa.isDefined, keysDocument(env, s, pool))
      }
    } yield ()
  }

  /** what the bucket keeps next to the anchors: the public keys that signed them, the certificates of the authority of the gateway */
  def keysDocument(env: Env, s: UserAnalyticsExporterSettings, pool: Pool)(using ec: ExecutionContext): Future[JsObject] =
    for {
      kids  <- McpAuditAnchors.allKids(s, pool)
      keyOf <- McpAuditSigners.lookup(env)
      certs <- McpAuditSigners.timestampCertificates(env)
    } yield Json.obj("keys" -> McpAuditSealKeys.publicKeys(keyOf, kids), "internal_timestamp_authority" -> certs.map(McpAuditProof.pemOf))

  /** the copier of the danger zone, to read the copies back */
  def copier(env: Env, config: McpStudioConfig)(using ec: ExecutionContext): Future[Option[McpAuditCopier]] = {
    given Materializer = env.otoroshiMaterializer
    config.copies.map(_.resolved(env).map(c => Some(new S3AuditCopier(c)))).getOrElse(Future.successful(None))
  }
}
