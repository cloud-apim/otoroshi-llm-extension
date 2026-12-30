package com.cloud.apim.otoroshi.extensions.aigateway.studio

import com.cloud.apim.otoroshi.extensions.aigateway.analytics.{McpCallsProjection, McpPayloadsProjection}
import io.vertx.sqlclient.{Pool, Row, Tuple => VertxTuple}
import otoroshi.env.Env
import otoroshi.next.analytics.exporter.{UserAnalyticsExporterRegistry, UserAnalyticsExporterSettings}
import otoroshi.ssl.DynamicSSLEngineProvider
import otoroshi.ssl.pki.models.{GenCsrQuery, GenKeyPairQuery}
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*

import java.nio.charset.StandardCharsets
import java.time.{Instant, OffsetDateTime, ZoneOffset}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * The seals of the audit trail of MCP Studio, kept in the database of the user analytics: one chain of seals per
 * tenant and per trail, the calls (`cloudapim_mcp_calls`) and, when the danger zone says so, the arguments and results
 * captured for them (`cloudapim_mcp_payloads`).
 *
 * Every so often the leader seals the rows of each tenant that are old enough not to be still on their way to the
 * table (`lag_seconds`), in the order of their instant then their id, a batch at a time: a seal holds the Merkle root
 * of the hashes of its rows (RFC 6962 with SHA-512: `H(0x00 || row)` for a leaf, `H(0x01 || left || right)` for a
 * node), their count, the first and the last of them, and the hash of the seal before it, so the seals of a trail are
 * a chain.
 *
 * The head of a chain is then signed (`McpAuditSigner`: RSA or ECDSA with SHA-512, or ML-DSA-87 and SLH-DSA together),
 * when it moved since the last signature and that one is old enough (`sign_every_minutes`), or when the algorithms
 * changed: a signature holds every seal before it through the chain, so a seal needs not be signed itself.
 *
 * Verifying a seal reads its rows again: a row changed, removed or added after the seal changes the root or the count,
 * a seal changed breaks its hash and the chain up to the signature that holds it, a seal removed breaks the chain.
 * What a seal does not prove: the rows that never reached the table, the rows newer than the last seal, the seals newer
 * than the last signature, and a trail sealed again from scratch by someone holding the key: the anchors
 * (`McpAuditAnchors`) are there for that.
 *
 * A row hashes as `<id>\n<instant in micros>\n<its columns>`: every column of the table the trail knows
 * (`Trail.columns`), the stored event and what was read of it, so a column changed alone (the tool, the status, the
 * duration) is found too.
 */
object McpAuditSeals {

  val Version = 2

  final case class Head(seq: Long, toTs: OffsetDateTime, toId: String, hash: String)
  val Zero: String = "0" * 128
  val Genesis: Head = Head(0L, OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC), "", Zero)
  // a seal made long after its last row: sealed late (sealing turned on later, or stopped for a while)
  val LateAfter: FiniteDuration = 1.hour

  /**
   * A table sealed in a chain of its own. Its columns are the ones the seals know: a column added to the table later
   * changes no seal.
   */
  final case class Trail(name: String, noun: String, source: UserAnalyticsExporterSettings => String, columns: Seq[String]) {
    private[studio] val select: String =
      s"id, ts, (extract(epoch from ts) * 1000000)::bigint AS us, jsonb_build_array(${columns.mkString(", ")})::text AS raw"
  }

  private val CommonColumns: Seq[String] =
    Seq("id", "ts", "env", "tenant", "teams", "route_id", "route_name", "api_id", "group_ids", "apikey_id", "user_email", "from_ip")

  val SealedColumns: Seq[String] = CommonColumns ++ Seq(
    "request_id", "side", "method", "tool", "target", "transport", "protocol_version", "connector_id", "connector_name",
    "apikey_name", "apikey_owner", "err", "tool_error", "error_message", "http_status", "duration_ms", "raw",
  )
  val PayloadColumns: Seq[String] = CommonColumns ++ Seq("request_id", "method", "target", "status", "client_name", "duration_ms", "raw")

  val Calls: Trail = Trail("calls", "calls", McpCallsProjection.table, SealedColumns)
  val Payloads: Trail = Trail("payloads", "payloads", McpPayloadsProjection.table, PayloadColumns)
  val Trails: Seq[Trail] = Seq(Calls, Payloads)
  def trailOf(name: String): Option[Trail] = Trails.find(_.name == name)

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // hashes
  /////////////////////////////////////////////////////////////////////////////////////////////////

  def sha512(bytes: Array[Byte]): Array[Byte] = McpAuditCrypto.sha512(bytes)
  def hex(bytes: Array[Byte]): String = McpAuditCrypto.hex(bytes)
  def unhex(value: String): Array[Byte] = McpAuditCrypto.unhex(value)

  def leafOf(id: String, tsMicros: Long, raw: String): Array[Byte] =
    sha512(Array(0.toByte) ++ s"$id\n$tsMicros\n$raw".getBytes(StandardCharsets.UTF_8))

  /** RFC 6962: the last node of an odd level goes up as it is */
  def merkleRoot(leaves: Seq[Array[Byte]]): String =
    if (leaves.isEmpty) hex(sha512(Array.emptyByteArray))
    else {
      var level = leaves.toVector
      while (level.size > 1) {
        level = level.grouped(2).map {
          case Vector(a, b) => sha512(Array(1.toByte) ++ a ++ b)
          case Vector(a)    => a
          case other        => other.head
        }.toVector
      }
      hex(level.head)
    }

  def canonical(trail: String, tenant: String, seq: Long, fromUs: Long, fromId: String, toUs: Long, toId: String, count: Int, root: String, prev: String): String =
    s"mcp-audit-seal|v$Version|$trail|$tenant|$seq|$fromUs|$fromId|$toUs|$toId|$count|$root|$prev"

  def hashOf(trail: String, tenant: String, seq: Long, fromUs: Long, fromId: String, toUs: Long, toId: String, count: Int, root: String, prev: String): String =
    hex(sha512(canonical(trail, tenant, seq, fromUs, fromId, toUs, toId, count, root, prev).getBytes(StandardCharsets.UTF_8)))

  def messageOf(hash: String): Array[Byte] = McpAuditCrypto.messageOf("seal", hash)

  def micros(ts: OffsetDateTime): Long = ts.toEpochSecond * 1000000L + ts.getNano / 1000L

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // sql
  /////////////////////////////////////////////////////////////////////////////////////////////////

  def table(s: UserAnalyticsExporterSettings): String = s.prefixedTable("cloudapim_mcp_seals")

  def createSql(s: UserAnalyticsExporterSettings): Seq[String] = Seq(
    s"""CREATE TABLE IF NOT EXISTS ${table(s)} (
       |  tenant       TEXT        NOT NULL,
       |  trail        TEXT        NOT NULL,
       |  seq          BIGINT      NOT NULL,
       |  sealed_at    TIMESTAMPTZ NOT NULL,
       |  from_ts      TIMESTAMPTZ NOT NULL,
       |  from_us      BIGINT      NOT NULL,
       |  from_id      TEXT        NOT NULL,
       |  to_ts        TIMESTAMPTZ NOT NULL,
       |  to_us        BIGINT      NOT NULL,
       |  to_id        TEXT        NOT NULL,
       |  row_count    INTEGER     NOT NULL,
       |  merkle_root  TEXT        NOT NULL,
       |  prev_hash    TEXT        NOT NULL,
       |  hash         TEXT        NOT NULL,
       |  signatures   JSONB,
       |  signed_at    TIMESTAMPTZ,
       |  PRIMARY KEY (tenant, trail, seq)
       |);""".stripMargin,
    s"CREATE INDEX IF NOT EXISTS idx_${s.tablePrefix}_camseals_trail_to ON ${table(s)} (tenant, trail, to_ts);",
    s"CREATE INDEX IF NOT EXISTS idx_${s.tablePrefix}_camseals_signed ON ${table(s)} (tenant, trail, seq) WHERE signatures IS NOT NULL;",
  )

  private[studio] def run(pool: Pool, sql: String, values: Seq[AnyRef] = Seq.empty): Future[Seq[Row]] = {
    val p = Promise[Seq[Row]]()
    pool.preparedQuery(sql).execute(VertxTuple.from(values.toArray)).onComplete { ar =>
      if (ar.succeeded()) p.trySuccess(ar.result().iterator().asScala.toList) else p.tryFailure(ar.cause())
    }
    p.future
  }

  // the statements that are not queries (a DO block), sent as they are
  private[studio] def runScript(pool: Pool, sql: String): Future[Unit] = {
    val p = Promise[Unit]()
    pool.query(sql).execute().onComplete(ar => if (ar.succeeded()) p.trySuccess(()) else p.tryFailure(ar.cause()))
    p.future
  }

  private val tablesReady = new AtomicReference[Set[String]](Set.empty)

  private[studio] def ensure(name: String, statements: Seq[String], pool: Pool)(using ec: ExecutionContext): Future[Unit] =
    if (tablesReady.get().contains(name)) Future.successful(())
    else statements.foldLeft(Future.successful(())) { (acc, sql) => acc.flatMap(_ => runScript(pool, sql)) }
      .map(_ => tablesReady.updateAndGet(_ + name)).map(_ => ())

  def ensureTable(s: UserAnalyticsExporterSettings, pool: Pool)(using ec: ExecutionContext): Future[Unit] = ensure(table(s), createSql(s), pool)

  private[studio] def exists(pool: Pool, table: String)(using ec: ExecutionContext): Future[Boolean] =
    run(pool, "SELECT to_regclass($1) IS NOT NULL AS ok", Seq(table)).map(_.headOption.exists(_.getBoolean("ok").booleanValue()))

  private def headOf(row: Row): Head = Head(row.getLong("seq"), row.getOffsetDateTime("to_ts"), row.getString("to_id"), row.getString("hash"))

  def headOf(s: UserAnalyticsExporterSettings, pool: Pool, trail: Trail, tenant: String)(using ec: ExecutionContext): Future[Head] =
    run(pool, s"SELECT seq, to_ts, to_id, hash FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 ORDER BY seq DESC LIMIT 1", Seq(tenant, trail.name))
      .map(_.headOption.map(headOf).getOrElse(Genesis))

  // the distinct tenants of a table, read along an index on (tenant, …) rather than through the whole table
  private[studio] def tenantsOf(pool: Pool, table: String)(using ec: ExecutionContext): Future[Seq[String]] =
    run(pool,
      s"""WITH RECURSIVE t AS (
         |  (SELECT tenant FROM $table WHERE tenant IS NOT NULL ORDER BY tenant LIMIT 1)
         |  UNION ALL
         |  SELECT (SELECT c.tenant FROM $table c WHERE c.tenant > t.tenant ORDER BY c.tenant LIMIT 1) FROM t WHERE t.tenant IS NOT NULL
         |) SELECT tenant FROM t WHERE tenant IS NOT NULL""".stripMargin).map(_.map(_.getString("tenant")))

  /** the tenants that have rows in a trail (none when its table does not exist yet) */
  def tenants(s: UserAnalyticsExporterSettings, pool: Pool, trail: Trail = Calls)(using ec: ExecutionContext): Future[Seq[String]] =
    exists(pool, trail.source(s)).flatMap(there => if (there) tenantsOf(pool, trail.source(s)) else Future.successful(Seq.empty))

  final case class Sealed(id: String, ts: OffsetDateTime, us: Long, raw: String) {
    def leaf: Array[Byte] = leafOf(id, us, raw)
  }
  private def rowOf(r: Row): Sealed = Sealed(r.getString("id"), r.getOffsetDateTime("ts"), r.getLong("us"), Option(r.getString("raw")).getOrElse(""))

  private def rowsAfter(s: UserAnalyticsExporterSettings, pool: Pool, trail: Trail, tenant: String, head: Head, before: OffsetDateTime, limit: Int)(using ec: ExecutionContext): Future[Seq[Sealed]] =
    run(pool, s"SELECT ${trail.select} FROM ${trail.source(s)} WHERE tenant = $$1 AND (ts, id) > ($$2, $$3) AND ts < $$4 ORDER BY ts, id LIMIT $limit",
      Seq(tenant, head.toTs, head.toId, before)).map(_.map(rowOf))

  // the rows after a position (or from it, when `inclusive`) up to another one, included
  private[studio] def rowsWithin(s: UserAnalyticsExporterSettings, pool: Pool, trail: Trail, tenant: String, fromTs: OffsetDateTime, fromId: String, inclusive: Boolean, toTs: OffsetDateTime, toId: String)(using ec: ExecutionContext): Future[Seq[Sealed]] =
    run(pool, s"SELECT ${trail.select} FROM ${trail.source(s)} WHERE tenant = $$1 AND (ts, id) ${if (inclusive) ">=" else ">"} ($$2, $$3) AND (ts, id) <= ($$4, $$5) ORDER BY ts, id",
      Seq(tenant, fromTs, fromId, toTs, toId)).map(_.map(rowOf))

  // the columns of a seal, its signatures as text
  private val Columns = "tenant, trail, seq, sealed_at, from_ts, from_us, from_id, to_ts, to_us, to_id, row_count, merkle_root, prev_hash, hash, signatures::text AS signatures, signed_at"

  private def signaturesOf(r: Row): Option[JsValue] = Option(r.getString("signatures")).flatMap(t => Try(Json.parse(t)).toOption)

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // sealing
  /////////////////////////////////////////////////////////////////////////////////////////////////

  /**
   * Seals the rows of every tenant of the trails older than `before`, `batch` rows a seal, `maxSeals` seals a tenant
   * at most per run (the rest goes with the next runs). Gives the seals made, not signed yet (`signAll`).
   */
  def sealAll(s: UserAnalyticsExporterSettings, pool: Pool, before: OffsetDateTime, trails: Seq[Trail] = Seq(Calls), batch: Int = 5000, maxSeals: Int = 20)(using ec: ExecutionContext): Future[Seq[JsObject]] =
    eachTenant(s, pool, trails)((trail, tenant) => sealTenant(s, pool, trail, tenant, before, batch, maxSeals))

  private def eachTenant(s: UserAnalyticsExporterSettings, pool: Pool, trails: Seq[Trail])(f: (Trail, String) => Future[Seq[JsObject]])(using ec: ExecutionContext): Future[Seq[JsObject]] =
    ensureTable(s, pool).flatMap { _ =>
      trails.foldLeft(Future.successful(Seq.empty[JsObject])) { (acc, trail) =>
        acc.flatMap { done =>
          tenants(s, pool, trail).flatMap { tenants =>
            tenants.foldLeft(Future.successful(done)) { (acc2, tenant) => acc2.flatMap(done2 => f(trail, tenant).map(done2 ++ _)) }
          }
        }
      }
    }

  def sealTenant(s: UserAnalyticsExporterSettings, pool: Pool, trail: Trail, tenant: String, before: OffsetDateTime, batch: Int, maxSeals: Int)(using ec: ExecutionContext): Future[Seq[JsObject]] = {
    def loop(head: Head, left: Int, made: Seq[JsObject]): Future[Seq[JsObject]] =
      if (left <= 0) Future.successful(made)
      else rowsAfter(s, pool, trail, tenant, head, before, batch).flatMap { rows =>
        if (rows.isEmpty) Future.successful(made)
        else {
          val seq = head.seq + 1
          val (first, last) = (rows.head, rows.last)
          val root = merkleRoot(rows.map(_.leaf))
          val hash = hashOf(trail.name, tenant, seq, first.us, first.id, last.us, last.id, rows.size, root, head.hash)
          run(pool,
            s"""INSERT INTO ${table(s)} (tenant, trail, seq, sealed_at, from_ts, from_us, from_id, to_ts, to_us, to_id, row_count, merkle_root, prev_hash, hash)
               |VALUES ($$1, $$2, $$3, now(), $$4, $$5, $$6, $$7, $$8, $$9, $$10, $$11, $$12, $$13) ON CONFLICT DO NOTHING RETURNING seq""".stripMargin,
            Seq(tenant, trail.name, java.lang.Long.valueOf(seq), first.ts, java.lang.Long.valueOf(first.us), first.id, last.ts, java.lang.Long.valueOf(last.us), last.id,
              Integer.valueOf(rows.size), root, head.hash, hash)
          ).flatMap { inserted =>
            // another writer sealed it first: what is stored wins, the next run starts from it
            if (inserted.isEmpty) Future.successful(made)
            else loop(Head(seq, last.ts, last.id, hash), left - 1, made :+ Json.obj("trail" -> trail.name, "tenant" -> tenant, "seq" -> seq, "count" -> rows.size, "root" -> root))
          }
        }
      }
    headOf(s, pool, trail, tenant).flatMap(head => loop(head, maxSeals, Seq.empty))
  }

  /**
   * Signs the head of the chains of the trails when it is not signed and the last signature is `every` old, or at once
   * when the algorithms of `signer` are not the ones of the last signature (switched to post-quantum): a head already
   * signed with other algorithms is then signed again, its first signatures kept. Gives the seals signed.
   */
  def signAll(s: UserAnalyticsExporterSettings, pool: Pool, signer: McpAuditSigner, every: FiniteDuration, trails: Seq[Trail] = Seq(Calls), now: Instant = Instant.now())(using ec: ExecutionContext): Future[Seq[JsObject]] =
    eachTenant(s, pool, trails)((trail, tenant) => signHead(s, pool, signer, trail, tenant, every, now).map(_.toSeq))

  def signHead(s: UserAnalyticsExporterSettings, pool: Pool, signer: McpAuditSigner, trail: Trail, tenant: String, every: FiniteDuration, now: Instant)(using ec: ExecutionContext): Future[Option[JsObject]] = {
    def algsOf(r: Row): Set[String] = signaturesOf(r).map(McpAuditSignatures.algsOf).getOrElse(Seq.empty).toSet
    // a SLH-DSA signature takes about a second: not on the thread of the pool
    def sign(head: Row, more: Boolean): Future[Option[JsObject]] =
      Future(signer.sign(messageOf(head.getString("hash")))).flatMap { signatures =>
        val set = if (more) s"signatures = signatures || $$4::text::jsonb" else s"signatures = $$4::text::jsonb"
        val when = if (more) "signatures IS NOT NULL" else "signatures IS NULL"
        run(pool, s"UPDATE ${table(s)} SET $set, signed_at = now() WHERE tenant = $$1 AND trail = $$2 AND seq = $$3 AND $when RETURNING seq",
          Seq(tenant, trail.name, head.getLong("seq"), Json.stringify(signatures)))
          .map(_.headOption.map(_ => Json.obj("trail" -> trail.name, "tenant" -> tenant, "seq" -> head.getLong("seq").longValue(), "algorithms" -> signer.algs.toSeq.sorted)))
      }
    run(pool, s"SELECT seq, hash, signatures::text AS signatures, signed_at FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 ORDER BY seq DESC LIMIT 1", Seq(tenant, trail.name)).flatMap {
      case Seq(head) if signaturesOf(head).isDefined =>
        if (signer.algs.subsetOf(algsOf(head))) Future.successful(None) else sign(head, more = true)
      case Seq(head) =>
        run(pool, s"SELECT signed_at, signatures::text AS signatures FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND signatures IS NOT NULL ORDER BY seq DESC LIMIT 1", Seq(tenant, trail.name)).flatMap { last =>
          val due = last.headOption.forall { r =>
            !signer.algs.subsetOf(algsOf(r)) || !r.getOffsetDateTime("signed_at").toInstant.plusMillis(every.toMillis).isAfter(now)
          }
          if (due) sign(head, more = false) else Future.successful(None)
        }
      case _ => Future.successful(None)
    }
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // verification
  /////////////////////////////////////////////////////////////////////////////////////////////////

  private def sealJson(r: Row): JsObject = Json.obj(
    "seq" -> r.getLong("seq").longValue(),
    "sealed_at" -> r.getOffsetDateTime("sealed_at").toInstant.toEpochMilli,
    "from" -> r.getOffsetDateTime("from_ts").toInstant.toEpochMilli,
    "to" -> r.getOffsetDateTime("to_ts").toInstant.toEpochMilli,
    "count" -> r.getInteger("row_count").intValue(),
    "merkle_root" -> r.getString("merkle_root"),
    "hash" -> r.getString("hash"),
    "signatures" -> signaturesOf(r).map(McpAuditSignatures.describe).getOrElse(JsNull).as[JsValue],
  )

  /** a seal as it is stored, everything needed to check it elsewhere */
  private[studio] def sealExport(r: Row): JsObject = Json.obj(
    "seq" -> r.getLong("seq").longValue(),
    "sealed_at" -> r.getOffsetDateTime("sealed_at").toInstant.toString,
    "from_us" -> r.getLong("from_us").longValue(),
    "from_id" -> r.getString("from_id"),
    "to_us" -> r.getLong("to_us").longValue(),
    "to_id" -> r.getString("to_id"),
    "count" -> r.getInteger("row_count").intValue(),
    "merkle_root" -> r.getString("merkle_root"),
    "prev_hash" -> r.getString("prev_hash"),
    "hash" -> r.getString("hash"),
    "signatures" -> signaturesOf(r).getOrElse(JsNull).as[JsValue],
    "signed_at" -> Option(r.getOffsetDateTime("signed_at")).map(t => JsString(t.toInstant.toString)).getOrElse(JsNull).as[JsValue],
  )

  private def expectedHash(r: Row, tenant: String, trail: Trail): String =
    hashOf(trail.name, tenant, r.getLong("seq").longValue(), r.getLong("from_us").longValue(), r.getString("from_id"), r.getLong("to_us").longValue(),
      r.getString("to_id"), r.getInteger("row_count").intValue(), r.getString("merkle_root"), r.getString("prev_hash"))

  /** the seals after `seq` up to the first signed one: what holds the last seals of a period */
  private def sealsUpToSignature(s: UserAnalyticsExporterSettings, pool: Pool, trail: Trail, tenant: String, seq: Long, max: Int = 2000)(using ec: ExecutionContext): Future[Seq[Row]] =
    run(pool, s"SELECT min(seq) AS n FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND seq > $$3 AND signatures IS NOT NULL", Seq(tenant, trail.name, java.lang.Long.valueOf(seq))).flatMap { r =>
      r.headOption.flatMap(x => Option(x.getLong("n"))).map(_.longValue()) match {
        case None       => Future.successful(Seq.empty)
        case Some(next) => run(pool, s"SELECT $Columns FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND seq > $$3 AND seq <= $$4 ORDER BY seq LIMIT $max",
          Seq(tenant, trail.name, java.lang.Long.valueOf(seq), java.lang.Long.valueOf(next)))
      }
    }

  /** the last signed seal of a trail of a tenant: its number, its time, its algorithms */
  private def lastSigned(s: UserAnalyticsExporterSettings, pool: Pool, trail: Trail, tenant: String)(using ec: ExecutionContext): Future[Option[Row]] =
    run(pool, s"SELECT seq, to_ts, signed_at, signatures::text AS signatures FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND signatures IS NOT NULL ORDER BY seq DESC LIMIT 1",
      Seq(tenant, trail.name)).map(_.headOption)

  private def signingJson(signed: Option[Row], last: Head): JsObject = Json.obj(
    "signed_until" -> signed.map(r => JsNumber(r.getOffsetDateTime("to_ts").toInstant.toEpochMilli)).getOrElse(JsNull).as[JsValue],
    "signed_at" -> signed.map(r => JsNumber(r.getOffsetDateTime("signed_at").toInstant.toEpochMilli)).getOrElse(JsNull).as[JsValue],
    "algorithms" -> signed.flatMap(signaturesOf).map(McpAuditSignatures.algsOf).getOrElse(Seq.empty[String]),
    "unsigned_seals" -> (last.seq - signed.map(_.getLong("seq").longValue()).getOrElse(0L)),
  )

  // a page of seals checked: the reports of its seals, the last one (what the next page is chained to), the algorithms
  private final case class CheckedPage(seals: Seq[JsObject], last: Option[Head], algorithms: Seq[String])

  // what a check found so far
  private final case class Checked(listed: McpAuditListing, rows: Long, unsigned: Int, last: Option[Head], algorithms: Seq[String]) {
    def add(page: CheckedPage, most: Int): Checked = Checked(
      listed.add(page.seals, most),
      rows + page.seals.map(_.select("count").asOpt[Long].getOrElse(0L)).sum,
      unsigned + page.seals.count(_.select("warnings").asOpt[Seq[String]].exists(_.contains(NotSigned))),
      page.last.orElse(last),
      (algorithms ++ page.algorithms).distinct,
    )
  }

  private val NotSigned = "not signed yet"

  /**
   * Checks the seals of a trail of a tenant over a period (the ones holding rows of it), or the ones after the seal
   * `after`: their hash, their chain, their rows read again, their signatures, and the signature that holds each of them
   * (theirs, or the next one through the chain).
   *
   * They are read by pages of `pageSize`, for `within` at most: past it, the report is not `complete`, never `intact`,
   * and `next` is the seal to go on after. It lists every seal checked up to `most` of them, then the ones with
   * something to say only.
   */
  def verify(
      s: UserAnalyticsExporterSettings,
      pool: Pool,
      keyOf: String => Option[McpAuditPublicKey],
      tenant: String,
      from: Instant,
      to: Instant,
      trail: Trail = Calls,
      after: Long = 0L,
      pageSize: Int = 200,
      within: FiniteDuration = 1.day,
      most: Int = McpAuditListing.Most
  )(using ec: ExecutionContext): Future[JsObject] = {
    val deadline = within.fromNow
    val period = Seq(tenant, trail.name, OffsetDateTime.ofInstant(from, ZoneOffset.UTC), OffsetDateTime.ofInstant(to, ZoneOffset.UTC))
    def leftAfter(seq: Long): Future[Long] =
      run(pool, s"SELECT count(*) AS n FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND to_ts >= $$3 AND from_ts <= $$4 AND seq > $$5", period :+ java.lang.Long.valueOf(seq))
        .map(_.headOption.map(_.getLong("n").longValue()).getOrElse(0L))
    def pages(done: Checked): Future[(Checked, Long)] =
      verifyPage(s, pool, keyOf, tenant, period, trail, done.last, done.last.map(_.seq).getOrElse(after), pageSize).flatMap { page =>
        val checked = done.add(page, most)
        if (page.seals.size < pageSize) Future.successful((checked, 0L))
        else if (deadline.isOverdue()) leftAfter(checked.last.map(_.seq).getOrElse(after)).map(left => (checked, left))
        else pages(checked)
      }
    for {
      _      <- ensureTable(s, pool)
      // the seal the check goes on after, when it is still there
      start  <- if (after <= 0) Future.successful(None)
                else run(pool, s"SELECT seq, to_ts, to_id, hash FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND seq = $$3", Seq(tenant, trail.name, java.lang.Long.valueOf(after))).map(_.headOption.map(headOf))
      (checked, left) <- pages(Checked(McpAuditListing.empty, 0L, 0, start, Seq.empty))
      last   <- headOf(s, pool, trail, tenant)
      signed <- lastSigned(s, pool, trail, tenant)
      unsealed <- unsealedAfter(s, pool, trail, tenant, last)
    } yield Json.obj(
      "trail" -> trail.name,
      "tenant" -> tenant,
      "intact" -> (left == 0 && checked.listed.altered == 0),
      "complete" -> (left == 0),
      "checked" -> checked.listed.checked,
      "left" -> left,
      "next" -> checked.last.map(_.seq).getOrElse(after),
      "rows" -> checked.rows,
      "altered" -> checked.listed.altered,
      "waiting_signature" -> checked.unsigned,
      "seals" -> checked.listed.items,
      "sealed_until" -> (if (last.seq == 0) JsNull else JsNumber(last.toTs.toInstant.toEpochMilli)).as[JsValue],
      "last_seq" -> last.seq,
      "unsealed" -> unsealed,
      "period_algorithms" -> checked.algorithms.sorted,
    ) ++ signingJson(signed, last)
  }

  // the first `pageSize` seals of a period after the seal `after`, chained to `prev` when it is known
  private def verifyPage(s: UserAnalyticsExporterSettings, pool: Pool, keyOf: String => Option[McpAuditPublicKey], tenant: String, period: Seq[AnyRef], trail: Trail, prev: Option[Head], after: Long, pageSize: Int)(using ec: ExecutionContext): Future[CheckedPage] =
    for {
      seals <- run(pool, s"SELECT $Columns FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND to_ts >= $$3 AND from_ts <= $$4 AND seq > $$5 ORDER BY seq LIMIT $pageSize", period :+ java.lang.Long.valueOf(after))
      start <- seals.headOption.map(_.getLong("seq").longValue()) match {
        case Some(_) if prev.isDefined => Future.successful(prev.get)
        case Some(seq) if seq > 1 =>
          run(pool, s"SELECT seq, to_ts, to_id, hash FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND seq = $$3", Seq(tenant, trail.name, java.lang.Long.valueOf(seq - 1)))
            .map(_.headOption.map(headOf).getOrElse(Head(-1L, Genesis.toTs, "", "")))
        case _ => Future.successful(Genesis)
      }
      following <- seals.lastOption match {
        case Some(last) if signaturesOf(last).isEmpty => sealsUpToSignature(s, pool, trail, tenant, last.getLong("seq").longValue())
        case _                                        => Future.successful(Seq.empty)
      }
      there <- exists(pool, trail.source(s))
      checked <- seals.foldLeft(Future.successful((start, Seq.empty[(JsObject, Boolean, Boolean)]))) { case (acc, row) =>
        acc.flatMap { case (prev, results) =>
          val seq = row.getLong("seq").longValue()
          val toTs = row.getOffsetDateTime("to_ts")
          val toId = row.getString("to_id")
          // the rows of the seal: after the one before it, or from its first row when the one before it is missing
          val contiguous = prev.seq == seq - 1
          val read =
            if (!there) Future.successful(Seq.empty[Sealed])
            else if (contiguous) rowsWithin(s, pool, trail, tenant, prev.toTs, prev.toId, inclusive = false, toTs, toId)
            else rowsWithin(s, pool, trail, tenant, row.getOffsetDateTime("from_ts"), row.getString("from_id"), inclusive = true, toTs, toId)
          read.map { rows =>
            val issues = Seq.newBuilder[String]
            val warnings = Seq.newBuilder[String]
            val count = row.getInteger("row_count").intValue()
            val root = row.getString("merkle_root")
            val prevHash = row.getString("prev_hash")
            val hash = row.getString("hash")
            val hashOk = expectedHash(row, tenant, trail) == hash
            if (!hashOk) issues += "the seal was changed: its hash is not the one of what it holds"
            val signatures = signaturesOf(row)
            val signatureIssues = signatures.map(sigs => McpAuditSignatures.check(sigs, messageOf(hash), keyOf)).getOrElse(Seq.empty)
            issues ++= signatureIssues
            if (prev.seq < 0) issues += "the seal before it is missing"
            else if (!contiguous) issues += s"the seals ${prev.seq + 1} to ${seq - 1} are missing"
            else if (prev.hash.nonEmpty && prevHash != prev.hash) issues += "the chain is broken: the seal before it is not the one it was made after"
            val actualRoot = merkleRoot(rows.map(_.leaf))
            if (rows.size != count) issues += s"${count} ${trail.noun} were sealed, ${rows.size} are there now"
            else if (actualRoot != root) issues += s"${trail.noun} were changed since they were sealed"
            val late = java.time.Duration.between(toTs.toInstant, row.getOffsetDateTime("sealed_at").toInstant)
            if (late.toMillis > LateAfter.toMillis) warnings += s"sealed ${if (late.toHours >= 48) s"${late.toDays} days" else if (late.toHours == 1) "an hour" else s"${late.toHours} hours"} after its last ${trail.noun.stripSuffix("s")}"
            val all = issues.result()
            val signedOk = signatures.isDefined && signatureIssues.isEmpty
            (Head(seq, toTs, toId, hash), results :+ (sealJson(row) ++ Json.obj("ok" -> all.isEmpty, "issues" -> all, "warnings" -> warnings.result(), "signed" -> signatures.isDefined), hashOk, signedOk))
          }
        }
      }
    } yield {
      // the seals after these ones, up to the signature that holds the last of them: their hash, their chain, that signature
      val holding = following.map { r =>
        val hash = r.getString("hash")
        val sigOk = signaturesOf(r).exists(sigs => McpAuditSignatures.check(sigs, messageOf(hash), keyOf).isEmpty)
        (r.getLong("seq").longValue(), hash, expectedHash(r, tenant, trail) == hash, sigOk)
      }
      // a seal is held by a signature when it is unchanged and signed itself, or chained to the next one, held
      val chain = checked._2.map { case (j, hashOk, signedOk) => ((j \ "seq").as[Long], (j \ "hash").as[String], hashOk, signedOk) } ++ holding
      val prevOf: Map[Long, String] = (seals ++ following).map(r => r.getLong("seq").longValue() -> r.getString("prev_hash")).toMap
      val held = chain.foldRight((Map.empty[Long, Boolean], Option.empty[(Long, Boolean)])) { case ((seq, hash, hashOk, signedOk), (acc, next)) =>
        val linked = next.exists { case (nseq, nheld) => nheld && nseq == seq + 1 && prevOf.get(nseq).contains(hash) }
        val h = hashOk && (signedOk || linked)
        (acc + (seq -> h), Some((seq, h)))
      }._1
      val lastSignature = chain.filter(_._4).map(_._1).maxOption.getOrElse(0L)
      val results = checked._2.map { case (j, _, _) =>
        val seq = (j \ "seq").as[Long]
        val isHeld = held.getOrElse(seq, false)
        // a seal with something wrong says so already
        val unheld =
          if (isHeld || !(j \ "ok").as[Boolean]) Seq.empty
          else if (seq < lastSignature) Seq("no signature holds it: the chain up to the next signature is broken")
          else Seq(NotSigned)
        val warnings = (j \ "warnings").as[Seq[String]] ++ unheld
        j ++ Json.obj("held" -> isHeld, "warnings" -> warnings)
      }
      CheckedPage(results, seals.lastOption.map(headOf), (seals ++ following).flatMap(signaturesOf).flatMap(McpAuditSignatures.algsOf).distinct)
    }

  private def unsealedAfter(s: UserAnalyticsExporterSettings, pool: Pool, trail: Trail, tenant: String, head: Head)(using ec: ExecutionContext): Future[Long] =
    exists(pool, trail.source(s)).flatMap {
      case false => Future.successful(0L)
      case true =>
        run(pool, s"SELECT count(*) AS n FROM ${trail.source(s)} WHERE tenant = $$1 AND (ts, id) > ($$2, $$3)", Seq(tenant, head.toTs, head.toId))
          .map(_.headOption.map(_.getLong("n").longValue()).getOrElse(0L))
    }

  /** the keys that signed the seals of a tenant */
  def kids(s: UserAnalyticsExporterSettings, pool: Pool, tenant: String)(using ec: ExecutionContext): Future[Seq[String]] =
    ensureTable(s, pool).flatMap(_ => run(pool, s"SELECT DISTINCT jsonb_array_elements(signatures)->>'kid' AS kid FROM ${table(s)} WHERE tenant = $$1 AND signatures IS NOT NULL", Seq(tenant))
      .map(_.flatMap(r => Option(r.getString("kid")))))

  /** the last seal of a trail of a tenant, the rows not sealed yet, the last signature */
  def status(s: UserAnalyticsExporterSettings, pool: Pool, tenant: String, trail: Trail = Calls)(using ec: ExecutionContext): Future[JsObject] =
    for {
      _        <- ensureTable(s, pool)
      last     <- run(pool, s"SELECT $Columns FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 ORDER BY seq DESC LIMIT 1", Seq(tenant, trail.name)).map(_.headOption)
      head      = last.map(headOf).getOrElse(Genesis)
      unsealed <- unsealedAfter(s, pool, trail, tenant, head)
      signed   <- lastSigned(s, pool, trail, tenant)
    } yield Json.obj(
      "trail" -> trail.name,
      "last" -> last.map(sealJson).getOrElse(JsNull).as[JsValue],
      "sealed_until" -> last.map(r => JsNumber(r.getOffsetDateTime("to_ts").toInstant.toEpochMilli)).getOrElse(JsNull).as[JsValue],
      "unsealed" -> unsealed,
    ) ++ signingJson(signed, head)

  /**
   * The seals of a trail of a tenant over a period as they are stored, from the first one of the period to `upTo` at
   * least (the head an anchor holds) and to the signature that holds the last of them, with the rows of each when
   * `withRows`: what the verification script of the auditors reads. A period with more than `maxSeals` is refused.
   */
  def exportSeals(s: UserAnalyticsExporterSettings, pool: Pool, tenant: String, trail: Trail, from: Instant, to: Instant, upTo: Long, withRows: Boolean, maxSeals: Int = McpAuditProof.MaxSeals)(using ec: ExecutionContext): Future[Seq[JsObject]] =
    for {
      _      <- ensureTable(s, pool)
      first  <- run(pool, s"SELECT min(seq) AS a, max(seq) AS b FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND to_ts >= $$3 AND from_ts <= $$4",
        Seq(tenant, trail.name, OffsetDateTime.ofInstant(from, ZoneOffset.UTC), OffsetDateTime.ofInstant(to, ZoneOffset.UTC)))
      bounds  = first.headOption.flatMap(r => Option(r.getLong("a")).map(a => (a.longValue(), Option(r.getLong("b")).map(_.longValue()).getOrElse(a.longValue()))))
      signed <- bounds match {
        case None         => Future.successful(None)
        case Some((_, b)) =>
          run(pool, s"SELECT min(seq) AS n FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND seq >= $$3 AND signatures IS NOT NULL", Seq(tenant, trail.name, java.lang.Long.valueOf(math.max(b, upTo))))
            .map(_.headOption.flatMap(r => Option(r.getLong("n"))).map(_.longValue()))
      }
      seals  <- bounds match {
        case None => Future.successful(Seq.empty[Row])
        case Some((a, b)) =>
          // the seal before the first one too: the chain of the first one starts from it
          run(pool, s"SELECT $Columns FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND seq >= $$3 AND seq <= $$4 ORDER BY seq LIMIT ${maxSeals + 1}",
            Seq(tenant, trail.name, java.lang.Long.valueOf(math.max(1L, a - 1)), java.lang.Long.valueOf(Seq(b, upTo, signed.getOrElse(0L)).max)))
      }
      _       = McpAuditProof.within(seals.size, maxSeals, "seals")
      there  <- exists(pool, trail.source(s))
      out    <- seals.foldLeft(Future.successful((Option.empty[Row], Seq.empty[JsObject]))) { case (acc, row) =>
        acc.flatMap { case (prev, done) =>
          val base = sealExport(row)
          if (!withRows || !there) Future.successful((Some(row), done :+ base))
          else {
            val read = prev.filter(_.getLong("seq").longValue() == row.getLong("seq").longValue() - 1) match {
              case Some(p) => rowsWithin(s, pool, trail, tenant, p.getOffsetDateTime("to_ts"), p.getString("to_id"), inclusive = false, row.getOffsetDateTime("to_ts"), row.getString("to_id"))
              case None    => rowsWithin(s, pool, trail, tenant, row.getOffsetDateTime("from_ts"), row.getString("from_id"), inclusive = true, row.getOffsetDateTime("to_ts"), row.getString("to_id"))
            }
            read.map(rows => (Some(row), done :+ (base ++ Json.obj("rows" -> JsArray(rows.map(r => Json.obj("id" -> r.id, "us" -> r.us, "raw" -> r.raw)))))))
          }
        }
      }
    } yield out._2
}

/**
 * The key pair of the seals in the classic mode: a key pair certificate of Otoroshi (RSA or EC, its private key never
 * leaves the gateway), the one the danger zone names, else one created for them the first time a seal is signed. The
 * signatures say which key signed them, old keys keep verifying the seals they signed. In the post-quantum mode the
 * keys are the ones of the extension (`McpAuditKeyStore`).
 */
object McpAuditSealKeys {

  val DefaultCertId = "mcp-studio-audit-seals"
  private val logger = Logger("otoroshi-extension-mcp-studio-audit-seals")

  def certIdOf(env: Env): String = McpStudioConfig.current(env).sealsKeypair.getOrElse(DefaultCertId)

  /** the key to sign with, created when it is the default one and missing */
  def ensure(env: Env)(using ec: ExecutionContext): Future[Option[String]] = {
    given Env = env
    val id = certIdOf(env)
    if (DynamicSSLEngineProvider.certificates.contains(id)) Future.successful(Some(id))
    else env.datastores.certificatesDataStore.findById(id).flatMap {
      case Some(_) => Future.successful(Some(id))
      case None if id != DefaultCertId =>
        logger.warn(s"the key pair $id of the audit seals does not exist: nothing is signed")
        Future.successful(None)
      case None =>
        env.pki.genKeyPair(GenKeyPairQuery("rsa", 3072)).flatMap {
          case Left(err) => logger.error(s"the key pair of the audit seals could not be made: $err"); Future.successful(None)
          case Right(kp) =>
            env.pki.genSelfSignedCert(GenCsrQuery(subject = Some("CN=MCP Studio audit seals"), duration = (10 * 365).days, existingKeyPair = Some(kp.keyPair))).flatMap {
              case Left(err) => logger.error(s"the certificate of the audit seals could not be made: $err"); Future.successful(None)
              case Right(resp) =>
                val cert = resp.toCert.copy(
                  id = DefaultCertId,
                  name = "MCP Studio - audit seals",
                  description = "The key pair that signs the seals of the audit trail of MCP Studio",
                  keypair = true,
                  exposed = true,
                )
                cert.save()(using ec, env).map(_ => Some(DefaultCertId))
            }
        }
    }
  }

  /** the public keys of the seals and the anchors, in PEM: what anyone needs to check their signatures */
  def publicKeys(keyOf: String => Option[McpAuditPublicKey], kids: Seq[String]): JsArray = JsArray(kids.distinct.flatMap(keyOf).map(_.json))
}

/**
 * The leader seals the audit trail every `audit_seals.interval_seconds` of the danger zone (60 by default), once
 * `audit_seals.enabled` is on and a user analytics exporter is running, then signs the heads of the chains.
 */
object McpAuditSealing {

  private val logger = Logger("otoroshi-extension-mcp-studio-audit-seals")
  private val lastRun = new AtomicReference[Long](0L)
  private val running = new AtomicBoolean(false)

  def tick(env: Env): Unit = {
    val config = McpStudioConfig.current(env)
    val leader = env.clusterConfig.mode.isOff || env.clusterConfig.mode.isLeader
    if (leader && config.enabled && config.sealsEnabled && System.currentTimeMillis() - lastRun.get() >= config.sealsInterval * 1000L && running.compareAndSet(false, true)) {
      lastRun.set(System.currentTimeMillis())
      given ec: ExecutionContext = env.otoroshiExecutionContext
      given Env = env
      UserAnalyticsExporterRegistry.activeRunning.flatMap {
        case None => Future.successful(())
        case Some((settings, pool)) =>
          val before = OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(config.sealsLag)
          McpAuditSeals.sealAll(settings, pool, before, config.sealedTrails).flatMap { made =>
            if (made.nonEmpty) logger.debug(s"${made.size} seal(s) of the audit trail made")
            McpAuditSigners.current(env, config).flatMap {
              case None =>
                logger.warn(s"the key pair ${McpAuditSealKeys.certIdOf(env)} of the audit seals is not an RSA or EC key pair: nothing is signed")
                Future.successful(())
              case Some(signer) =>
                McpAuditSeals.signAll(settings, pool, signer, config.sealsSignEvery, config.sealedTrails).flatMap { _ =>
                  if (config.anchoringEnabled) McpAuditAnchoring.run(env, settings, pool, signer, config) else Future.successful(())
                }
            }
          }
      }.recover { case e: Throwable => logger.error("error while sealing the audit trail of mcp studio", e) }
        .andThen { case _ => running.set(false) }
    }
  }
}
