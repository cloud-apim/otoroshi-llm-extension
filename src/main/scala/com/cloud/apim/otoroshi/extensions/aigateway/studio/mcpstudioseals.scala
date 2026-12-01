package com.cloud.apim.otoroshi.extensions.aigateway.studio

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.cloud.apim.otoroshi.extensions.aigateway.analytics.{McpCallsProjection, McpPayloadsProjection}
import io.vertx.sqlclient.{Pool, Row, Tuple => VertxTuple}
import otoroshi.env.Env
import otoroshi.models.{OutputMode, RSAKPAlgoSettings}
import otoroshi.next.analytics.exporter.{UserAnalyticsExporterRegistry, UserAnalyticsExporterSettings}
import otoroshi.ssl.DynamicSSLEngineProvider
import otoroshi.ssl.pki.models.{GenCsrQuery, GenKeyPairQuery}
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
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
 * of the hashes of its rows (RFC 6962: `H(0x00 || row)` for a leaf, `H(0x01 || left || right)` for a node), their
 * count, the first and the last of them, and the hash of the seal before it, so the seals of a trail are a chain. Its
 * hash is signed (a JWT, RS256) with a key pair of Otoroshi, whose public key is published as a JWKS.
 *
 * Verifying a seal reads its rows again: a row changed, removed or added after the seal changes the root or the count,
 * a seal changed breaks its hash and its signature, a seal removed breaks the chain. What a seal does not prove: the
 * rows that never reached the table, the rows newer than the last seal, and a trail sealed again from scratch by
 * someone holding the key: the anchors (`McpAuditAnchors`) are there for that.
 *
 * A row hashes as `<id>\n<instant in micros>\n<its columns>`: every column of the table the trail knows
 * (`Trail.columns`), the stored event and what was read of it, so a column changed alone (the tool, the status, the
 * duration) is found too.
 */
object McpAuditSeals {

  val Version = 1
  val Issuer = "otoroshi-mcp-studio"
  private val logger = Logger("otoroshi-extension-mcp-studio-audit-seals")

  final case class Head(seq: Long, toTs: OffsetDateTime, toId: String, hash: String)
  val Genesis: Head = Head(0L, OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC), "", "0" * 64)

  /**
   * A table sealed in a chain of its own. Its columns are the ones the seals of version 1 know: a column added to the
   * table later changes no seal.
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

  def sha256(bytes: Array[Byte]): Array[Byte] = MessageDigest.getInstance("SHA-256").digest(bytes)
  def hex(bytes: Array[Byte]): String = bytes.map(b => f"$b%02x").mkString
  def unhex(value: String): Array[Byte] = value.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray

  def leafOf(id: String, tsMicros: Long, raw: String): Array[Byte] =
    sha256(Array(0.toByte) ++ s"$id\n$tsMicros\n$raw".getBytes(StandardCharsets.UTF_8))

  /** RFC 6962: the last node of an odd level goes up as it is */
  def merkleRoot(leaves: Seq[Array[Byte]]): String =
    if (leaves.isEmpty) hex(sha256(Array.emptyByteArray))
    else {
      var level = leaves.toVector
      while (level.size > 1) {
        level = level.grouped(2).map {
          case Vector(a, b) => sha256(Array(1.toByte) ++ a ++ b)
          case Vector(a)    => a
          case other        => other.head
        }.toVector
      }
      hex(level.head)
    }

  // the trail of the calls, the first one, is written without its name, as its first seals were
  def canonical(trail: String, tenant: String, seq: Long, fromUs: Long, fromId: String, toUs: Long, toId: String, count: Int, root: String, prev: String): String = {
    val scope = if (trail == Calls.name) tenant else s"$trail|$tenant"
    s"mcp-audit-seal|v$Version|$scope|$seq|$fromUs|$fromId|$toUs|$toId|$count|$root|$prev"
  }

  def hashOf(trail: String, tenant: String, seq: Long, fromUs: Long, fromId: String, toUs: Long, toId: String, count: Int, root: String, prev: String): String =
    hex(sha256(canonical(trail, tenant, seq, fromUs, fromId, toUs, toId, count, root, prev).getBytes(StandardCharsets.UTF_8)))

  def micros(ts: OffsetDateTime): Long = ts.toEpochSecond * 1000000L + ts.getNano / 1000L

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // sql
  /////////////////////////////////////////////////////////////////////////////////////////////////

  def table(s: UserAnalyticsExporterSettings): String = s.prefixedTable("cloudapim_mcp_audit_seals")

  def createSql(s: UserAnalyticsExporterSettings): Seq[String] = Seq(
    s"""CREATE TABLE IF NOT EXISTS ${table(s)} (
       |  tenant       TEXT        NOT NULL,
       |  trail        TEXT        NOT NULL DEFAULT 'calls',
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
       |  kid          TEXT        NOT NULL,
       |  signature    TEXT        NOT NULL,
       |  PRIMARY KEY (tenant, trail, seq)
       |);""".stripMargin,
    // the tables of the first seals had the calls only: their seals are the ones of the trail of the calls
    s"ALTER TABLE ${table(s)} ADD COLUMN IF NOT EXISTS trail TEXT NOT NULL DEFAULT 'calls';",
    s"""DO $$$$
       |DECLARE pk TEXT;
       |BEGIN
       |  SELECT c.conname INTO pk FROM pg_constraint c
       |   WHERE c.conrelid = '${table(s)}'::regclass AND c.contype = 'p'
       |     AND NOT EXISTS (SELECT 1 FROM pg_attribute a WHERE a.attrelid = c.conrelid AND a.attnum = ANY(c.conkey) AND a.attname = 'trail');
       |  IF pk IS NOT NULL THEN
       |    EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I, ADD PRIMARY KEY (tenant, trail, seq)', '${table(s)}', pk);
       |  END IF;
       |END
       |$$$$;""".stripMargin,
    s"CREATE INDEX IF NOT EXISTS idx_${s.tablePrefix}_camseal_trail_to ON ${table(s)} (tenant, trail, to_ts);",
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

  /////////////////////////////////////////////////////////////////////////////////////////////////
  // sealing
  /////////////////////////////////////////////////////////////////////////////////////////////////

  def sign(algorithm: Algorithm, kid: String, trail: String, tenant: String, seq: Long, first: Sealed, last: Sealed, count: Int, root: String, prev: String, hash: String): String =
    JWT.create()
      .withKeyId(kid)
      .withIssuer(Issuer)
      .withIssuedAt(java.util.Date.from(Instant.now()))
      .withClaim("v", Integer.valueOf(Version))
      .withClaim("trail", trail)
      .withClaim("tenant", tenant)
      .withClaim("seq", java.lang.Long.valueOf(seq))
      .withClaim("from_us", java.lang.Long.valueOf(first.us))
      .withClaim("from_id", first.id)
      .withClaim("to_us", java.lang.Long.valueOf(last.us))
      .withClaim("to_id", last.id)
      .withClaim("count", Integer.valueOf(count))
      .withClaim("root", root)
      .withClaim("prev", prev)
      .withClaim("hash", hash)
      .sign(algorithm)

  /**
   * Seals the rows of every tenant of the trails older than `before`, `batch` rows a seal, `maxSeals` seals a tenant
   * at most per run (the rest goes with the next runs). Gives the seals made.
   */
  def sealAll(s: UserAnalyticsExporterSettings, pool: Pool, kid: String, algorithm: Algorithm, before: OffsetDateTime, trails: Seq[Trail] = Seq(Calls), batch: Int = 5000, maxSeals: Int = 20)(using ec: ExecutionContext): Future[Seq[JsObject]] =
    ensureTable(s, pool).flatMap { _ =>
      trails.foldLeft(Future.successful(Seq.empty[JsObject])) { (acc, trail) =>
        acc.flatMap { done =>
          tenants(s, pool, trail).flatMap { tenants =>
            tenants.foldLeft(Future.successful(done)) { (acc2, tenant) =>
              acc2.flatMap(done2 => sealTenant(s, pool, kid, algorithm, trail, tenant, before, batch, maxSeals).map(done2 ++ _))
            }
          }
        }
      }
    }

  def sealTenant(s: UserAnalyticsExporterSettings, pool: Pool, kid: String, algorithm: Algorithm, trail: Trail, tenant: String, before: OffsetDateTime, batch: Int, maxSeals: Int)(using ec: ExecutionContext): Future[Seq[JsObject]] = {
    def loop(head: Head, left: Int, made: Seq[JsObject]): Future[Seq[JsObject]] =
      if (left <= 0) Future.successful(made)
      else rowsAfter(s, pool, trail, tenant, head, before, batch).flatMap { rows =>
        if (rows.isEmpty) Future.successful(made)
        else {
          val seq = head.seq + 1
          val (first, last) = (rows.head, rows.last)
          val root = merkleRoot(rows.map(_.leaf))
          val hash = hashOf(trail.name, tenant, seq, first.us, first.id, last.us, last.id, rows.size, root, head.hash)
          val signature = sign(algorithm, kid, trail.name, tenant, seq, first, last, rows.size, root, head.hash, hash)
          run(pool,
            s"""INSERT INTO ${table(s)} (tenant, trail, seq, sealed_at, from_ts, from_us, from_id, to_ts, to_us, to_id, row_count, merkle_root, prev_hash, hash, kid, signature)
               |VALUES ($$1, $$2, $$3, now(), $$4, $$5, $$6, $$7, $$8, $$9, $$10, $$11, $$12, $$13, $$14, $$15) ON CONFLICT DO NOTHING RETURNING seq""".stripMargin,
            Seq(tenant, trail.name, java.lang.Long.valueOf(seq), first.ts, java.lang.Long.valueOf(first.us), first.id, last.ts, java.lang.Long.valueOf(last.us), last.id,
              Integer.valueOf(rows.size), root, head.hash, hash, kid, signature)
          ).flatMap { inserted =>
            // another writer sealed it first: what is stored wins, the next run starts from it
            if (inserted.isEmpty) Future.successful(made)
            else loop(Head(seq, last.ts, last.id, hash), left - 1, made :+ Json.obj("trail" -> trail.name, "tenant" -> tenant, "seq" -> seq, "count" -> rows.size, "root" -> root))
          }
        }
      }
    headOf(s, pool, trail, tenant).flatMap(head => loop(head, maxSeals, Seq.empty))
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
    "kid" -> r.getString("kid"),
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
    "kid" -> r.getString("kid"),
    "signature" -> r.getString("signature"),
  )

  /**
   * Checks the seals of a trail of a tenant over a period (the ones holding rows of it, `maxSeals` at most): their
   * signature, their hash, their chain, and their rows read again.
   */
  def verify(s: UserAnalyticsExporterSettings, pool: Pool, algorithmOf: String => Option[Algorithm], tenant: String, from: Instant, to: Instant, trail: Trail = Calls, maxSeals: Int = 200)(using ec: ExecutionContext): Future[JsObject] =
    for {
      _     <- ensureTable(s, pool)
      seals <- run(pool, s"SELECT * FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND to_ts >= $$3 AND from_ts <= $$4 ORDER BY seq LIMIT $maxSeals",
        Seq(tenant, trail.name, OffsetDateTime.ofInstant(from, ZoneOffset.UTC), OffsetDateTime.ofInstant(to, ZoneOffset.UTC)))
      start <- seals.headOption.map(_.getLong("seq").longValue()) match {
        case Some(seq) if seq > 1 =>
          run(pool, s"SELECT seq, to_ts, to_id, hash FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND seq = $$3", Seq(tenant, trail.name, java.lang.Long.valueOf(seq - 1)))
            .map(_.headOption.map(headOf).getOrElse(Head(-1L, Genesis.toTs, "", "")))
        case _ => Future.successful(Genesis)
      }
      there <- exists(pool, trail.source(s))
      checked <- seals.foldLeft(Future.successful((start, Seq.empty[JsObject]))) { case (acc, row) =>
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
            val count = row.getInteger("row_count").intValue()
            val root = row.getString("merkle_root")
            val prevHash = row.getString("prev_hash")
            val hash = row.getString("hash")
            val expected = hashOf(trail.name, tenant, seq, row.getLong("from_us").longValue(), row.getString("from_id"), row.getLong("to_us").longValue(), toId, count, root, prevHash)
            if (expected != hash) issues += "the seal was changed: its hash is not the one of what it holds"
            algorithmOf(row.getString("kid")) match {
              case None => issues += s"its key ${row.getString("kid")} is gone: its signature can not be checked"
              case Some(algorithm) =>
                Try(JWT.require(algorithm).withIssuer(Issuer).build().verify(row.getString("signature"))).toOption match {
                  case None => issues += "its signature is not valid"
                  case Some(jwt) =>
                    val signedTrail = Option(jwt.getClaim("trail").asString()).getOrElse(Calls.name)
                    if (jwt.getClaim("hash").asString() != hash || jwt.getClaim("tenant").asString() != tenant || jwt.getClaim("seq").asLong() != seq || signedTrail != trail.name)
                      issues += "its signature is the one of another seal"
                }
            }
            if (prev.seq < 0) issues += "the seal before it is missing"
            else if (!contiguous) issues += s"the seals ${prev.seq + 1} to ${seq - 1} are missing"
            else if (prev.hash.nonEmpty && prevHash != prev.hash) issues += "the chain is broken: the seal before it is not the one it was made after"
            val actualRoot = merkleRoot(rows.map(_.leaf))
            if (rows.size != count) issues += s"${count} ${trail.noun} were sealed, ${rows.size} are there now"
            else if (actualRoot != root) issues += s"${trail.noun} were changed since they were sealed"
            val all = issues.result()
            (Head(seq, toTs, toId, hash), results :+ (sealJson(row) ++ Json.obj("ok" -> all.isEmpty, "issues" -> all)))
          }
        }
      }
      last <- headOf(s, pool, trail, tenant)
      unsealed <- unsealedAfter(s, pool, trail, tenant, last)
    } yield {
      val results = checked._2
      Json.obj(
        "trail" -> trail.name,
        "tenant" -> tenant,
        "intact" -> results.forall(_.select("ok").asOpt[Boolean].contains(true)),
        "checked" -> results.size,
        "rows" -> results.map(_.select("count").asOpt[Int].getOrElse(0)).sum,
        "altered" -> results.count(r => !r.select("ok").asOpt[Boolean].contains(true)),
        "seals" -> results,
        "sealed_until" -> (if (last.seq == 0) JsNull else JsNumber(last.toTs.toInstant.toEpochMilli)).as[JsValue],
        "last_seq" -> last.seq,
        "unsealed" -> unsealed,
      )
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
    ensureTable(s, pool).flatMap(_ => run(pool, s"SELECT DISTINCT kid FROM ${table(s)} WHERE tenant = $$1", Seq(tenant)).map(_.map(_.getString("kid"))))

  /** the last seal of a trail of a tenant, and the rows not sealed yet */
  def status(s: UserAnalyticsExporterSettings, pool: Pool, tenant: String, trail: Trail = Calls)(using ec: ExecutionContext): Future[JsObject] =
    for {
      _        <- ensureTable(s, pool)
      last     <- run(pool, s"SELECT * FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 ORDER BY seq DESC LIMIT 1", Seq(tenant, trail.name)).map(_.headOption)
      head      = last.map(headOf).getOrElse(Genesis)
      unsealed <- unsealedAfter(s, pool, trail, tenant, head)
    } yield Json.obj(
      "trail" -> trail.name,
      "last" -> last.map(sealJson).getOrElse(JsNull).as[JsValue],
      "sealed_until" -> last.map(r => JsNumber(r.getOffsetDateTime("to_ts").toInstant.toEpochMilli)).getOrElse(JsNull).as[JsValue],
      "unsealed" -> unsealed,
    )

  /**
   * The seals of a trail of a tenant over a period as they are stored, from the first one of the period to `upTo` at
   * least (the head an anchor holds), with the rows of each when `withRows`: what the verification script of the
   * auditors reads.
   */
  def exportSeals(s: UserAnalyticsExporterSettings, pool: Pool, tenant: String, trail: Trail, from: Instant, to: Instant, upTo: Long, withRows: Boolean, maxSeals: Int = 2000)(using ec: ExecutionContext): Future[Seq[JsObject]] =
    for {
      _      <- ensureTable(s, pool)
      first  <- run(pool, s"SELECT min(seq) AS a, max(seq) AS b FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND to_ts >= $$3 AND from_ts <= $$4",
        Seq(tenant, trail.name, OffsetDateTime.ofInstant(from, ZoneOffset.UTC), OffsetDateTime.ofInstant(to, ZoneOffset.UTC)))
      bounds  = first.headOption.flatMap(r => Option(r.getLong("a")).map(a => (a.longValue(), Option(r.getLong("b")).map(_.longValue()).getOrElse(a.longValue()))))
      seals  <- bounds match {
        case None => Future.successful(Seq.empty[Row])
        case Some((a, b)) =>
          // the seal before the first one too: the chain of the first one starts from it
          run(pool, s"SELECT * FROM ${table(s)} WHERE tenant = $$1 AND trail = $$2 AND seq >= $$3 AND seq <= $$4 ORDER BY seq LIMIT $maxSeals",
            Seq(tenant, trail.name, java.lang.Long.valueOf(math.max(1L, a - 1)), java.lang.Long.valueOf(math.max(b, upTo))))
      }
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
 * The keys of the seals: a key pair certificate of Otoroshi (RSA, its private key never leaves the gateway), the one
 * the danger zone names, else one created for them the first time a seal is made. The seals say which key signed them,
 * old keys keep verifying the seals they signed.
 */
object McpAuditSealKeys {

  val DefaultCertId = "mcp-studio-audit-seals"
  private val logger = Logger("otoroshi-extension-mcp-studio-audit-seals")

  def certIdOf(env: Env): String = McpStudioConfig.current(env).sealsKeypair.getOrElse(DefaultCertId)

  def algorithmOf(kid: String)(using env: Env): Option[Algorithm] = RSAKPAlgoSettings(256, kid).asAlgorithm(OutputMode)

  /** the key to sign with, created when it is the default one and missing */
  def ensure(env: Env)(using ec: ExecutionContext): Future[Option[String]] = {
    given Env = env
    val id = certIdOf(env)
    if (DynamicSSLEngineProvider.certificates.contains(id)) Future.successful(Some(id))
    else env.datastores.certificatesDataStore.findById(id).flatMap {
      case Some(_) => Future.successful(Some(id))
      case None if id != DefaultCertId =>
        logger.warn(s"the key pair $id of the audit seals does not exist: nothing is sealed")
        Future.successful(None)
      case None =>
        env.pki.genKeyPair(GenKeyPairQuery("rsa", 2048)).flatMap {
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

  /** the public keys of the seals, as a JWKS: what anyone needs to check a seal */
  def jwks(kids: Seq[String]): JsObject = Json.obj("keys" -> JsArray(kids.distinct.flatMap { kid =>
    DynamicSSLEngineProvider.certificates.get(kid).flatMap(c => Option(c.cryptoKeyPair.getPublic)).collect { case pub: RSAPublicKey =>
      Json.parse(new com.nimbusds.jose.jwk.RSAKey.Builder(pub).keyID(kid).algorithm(com.nimbusds.jose.JWSAlgorithm.RS256).keyUse(com.nimbusds.jose.jwk.KeyUse.SIGNATURE).build().toJSONString)
    }
  }))
}

/**
 * The leader seals the audit trail every `audit_seals.interval_seconds` of the danger zone (60 by default), once
 * `audit_seals.enabled` is on and a user analytics exporter is running.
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
          McpAuditSealKeys.ensure(env).flatMap {
            case None => Future.successful(())
            case Some(kid) =>
              McpAuditSealKeys.algorithmOf(kid) match {
                case None => logger.warn(s"the key pair $kid of the audit seals is not an RSA key pair"); Future.successful(())
                case Some(algorithm) =>
                  val before = OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(config.sealsLag)
                  McpAuditSeals.sealAll(settings, pool, kid, algorithm, before, config.sealedTrails).flatMap { made =>
                    if (made.nonEmpty) logger.debug(s"${made.size} seal(s) of the audit trail made")
                    if (config.anchoringEnabled) McpAuditAnchoring.run(env, settings, pool, kid, algorithm, config) else Future.successful(())
                  }
              }
          }
      }.recover { case e: Throwable => logger.error("error while sealing the audit trail of mcp studio", e) }
        .andThen { case _ => running.set(false) }
    }
  }
}
