package com.cloud.apim.otoroshi.extensions.aigateway.studio

import org.apache.pekko.util.ByteString
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.{ExtendedKeyUsage, Extension, KeyPurposeId, KeyUsage}
import org.bouncycastle.cert.jcajce.{JcaCertStore, JcaX509CertificateConverter, JcaX509v3CertificateBuilder}
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder
import org.bouncycastle.jcajce.spec.{MLDSAParameterSpec, SLHDSAParameterSpec}
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.DefaultDigestAlgorithmIdentifierFinder
import org.bouncycastle.operator.jcajce.{JcaContentSignerBuilder, JcaDigestCalculatorProviderBuilder}
import org.bouncycastle.tsp.{TSPAlgorithms, TimeStampRequest, TimeStampResponseGenerator, TimeStampTokenGenerator}
import otoroshi.env.Env
import otoroshi.ssl.DynamicSSLEngineProvider
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.cert.{CertificateFactory, X509Certificate}
import java.security.interfaces.{ECPrivateKey, ECPublicKey, RSAPrivateKey, RSAPublicKey}
import java.security.spec.{PKCS8EncodedKeySpec, X509EncodedKeySpec}
import java.security.{KeyFactory, KeyPair, KeyPairGenerator, MessageDigest, PrivateKey, Provider, PublicKey, SecureRandom, Security, Signature}
import java.util.{Base64, Date}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/**
 * The algorithms of the seals and the anchors of the audit trail. A seal or an anchor is signed over the message
 * `mcp-audit-<kind>|<its hash>` (pure, no context), by one key in the classic mode (RSA or ECDSA, with SHA-512, a key
 * pair certificate of Otoroshi) or by two keys at once in the post-quantum mode (ML-DSA-87 and SLH-DSA-SHA2-256s, a
 * lattice and a hash based one, kept by the extension). Its signatures are a json list `{alg, kid, sig}`.
 */
object McpAuditCrypto {

  val RsaSha512 = "RSA-SHA512"
  val EcdsaSha512 = "ECDSA-SHA512"
  val MlDsa87 = "ML-DSA-87"
  val SlhDsa256s = "SLH-DSA-SHA2-256s"
  val PostQuantum: Seq[String] = Seq(MlDsa87, SlhDsa256s)
  // the sets of algorithms a seal or an anchor is signed with: a hybrid is never there by half
  val AcceptedSets: Seq[Set[String]] = Seq(Set(RsaSha512), Set(EcdsaSha512), PostQuantum.toSet)
  def isPostQuantum(alg: String): Boolean = PostQuantum.contains(alg)

  // registered by Otoroshi (the tls of the gateway), here when it is not (the tests)
  lazy val provider: Provider = Option(Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)).getOrElse {
    val p = new BouncyCastleProvider()
    Security.addProvider(p)
    p
  }

  def sha512(bytes: Array[Byte]): Array[Byte] = MessageDigest.getInstance("SHA-512").digest(bytes)
  def sha256(bytes: Array[Byte]): Array[Byte] = MessageDigest.getInstance("SHA-256").digest(bytes)
  def hex(bytes: Array[Byte]): String = bytes.map(b => f"$b%02x").mkString
  def unhex(value: String): Array[Byte] = value.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray
  def b64(bytes: Array[Byte]): String = Base64.getEncoder.encodeToString(bytes)
  def unb64(value: String): Array[Byte] = Base64.getDecoder.decode(value)

  /** what a seal (`seal`) or an anchor (`anchor`) is signed over */
  def messageOf(kind: String, hash: String): Array[Byte] = s"mcp-audit-$kind|$hash".getBytes(StandardCharsets.UTF_8)

  private def signatureOf(alg: String): Signature = alg match {
    case RsaSha512   => Signature.getInstance("SHA512withRSA")
    case EcdsaSha512 => Signature.getInstance("SHA512withECDSA")
    case MlDsa87     => Signature.getInstance("ML-DSA", provider)
    case SlhDsa256s  => Signature.getInstance("SLH-DSA", provider)
    case other       => throw new IllegalArgumentException(s"unknown signature algorithm $other")
  }

  def sign(alg: String, key: PrivateKey, message: Array[Byte]): Array[Byte] = {
    val s = signatureOf(alg)
    s.initSign(key)
    s.update(message)
    s.sign()
  }

  def verify(alg: String, key: PublicKey, message: Array[Byte], signature: Array[Byte]): Boolean = Try {
    val s = signatureOf(alg)
    s.initVerify(key)
    s.update(message)
    s.verify(signature)
  }.getOrElse(false)

  /** the algorithm a key pair certificate of Otoroshi signs with */
  def classicAlgOf(key: java.security.Key): Option[String] = key match {
    case _: RSAPrivateKey | _: RSAPublicKey => Some(RsaSha512)
    case _: ECPrivateKey | _: ECPublicKey   => Some(EcdsaSha512)
    case _                                  => None
  }

  def generate(alg: String): KeyPair = alg match {
    case MlDsa87 =>
      val g = KeyPairGenerator.getInstance("ML-DSA", provider)
      g.initialize(MLDSAParameterSpec.ml_dsa_87, new SecureRandom())
      g.generateKeyPair()
    case SlhDsa256s =>
      val g = KeyPairGenerator.getInstance("SLH-DSA", provider)
      g.initialize(SLHDSAParameterSpec.slh_dsa_sha2_256s, new SecureRandom())
      g.generateKeyPair()
    case other => throw new IllegalArgumentException(s"no key is made here for $other")
  }

  private def familyOf(alg: String): String = alg match {
    case MlDsa87    => "ML-DSA"
    case SlhDsa256s => "SLH-DSA"
    case other      => throw new IllegalArgumentException(s"unknown post-quantum algorithm $other")
  }
  def publicKeyOf(alg: String, der: Array[Byte]): PublicKey = KeyFactory.getInstance(familyOf(alg), provider).generatePublic(new X509EncodedKeySpec(der))
  def privateKeyOf(alg: String, der: Array[Byte]): PrivateKey = KeyFactory.getInstance(familyOf(alg), provider).generatePrivate(new PKCS8EncodedKeySpec(der))

  def pem(kind: String, der: Array[Byte]): String =
    s"-----BEGIN $kind-----\n${Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der)}\n-----END $kind-----"

  /** a key named by its algorithm and its public key: whoever has the key can tell it is the one named */
  def kidOf(alg: String, publicDer: Array[Byte]): String = s"${alg.toLowerCase}-${hex(sha256(publicDer)).take(16)}"

  def certificateOf(der: Array[Byte]): X509Certificate =
    CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der)).asInstanceOf[X509Certificate]

  /** the certificate of the timestamp authority of the extension: self-signed, for timestamping only */
  def timestampCertificate(alg: String, keys: KeyPair, name: String): X509Certificate = {
    val now = System.currentTimeMillis()
    val subject = new X500Name(s"CN=$name")
    val builder = new JcaX509v3CertificateBuilder(subject, BigInteger.valueOf(now), new Date(now - 3600000L), new Date(now + 20L * 365L * 86400000L), subject, keys.getPublic)
    builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature))
    builder.addExtension(Extension.extendedKeyUsage, true, new ExtendedKeyUsage(KeyPurposeId.id_kp_timeStamping))
    new JcaX509CertificateConverter().setProvider(provider).getCertificate(builder.build(new JcaContentSignerBuilder(alg).setProvider(provider).build(keys.getPrivate)))
  }
}

final case class McpAuditSigningKey(alg: String, kid: String, privateKey: PrivateKey)

final case class McpAuditPublicKey(kid: String, alg: String, key: PublicKey) {
  def pem: String = McpAuditCrypto.pem("PUBLIC KEY", key.getEncoded)
  def json: JsObject = Json.obj("kid" -> kid, "alg" -> alg, "pem" -> pem)
}

/** the keys a seal or an anchor is signed with, all of them each time */
final case class McpAuditSigner(keys: Seq[McpAuditSigningKey]) {
  def algs: Set[String] = keys.map(_.alg).toSet
  def postQuantum: Boolean = keys.exists(k => McpAuditCrypto.isPostQuantum(k.alg))
  def sign(message: Array[Byte]): JsArray =
    JsArray(keys.map(k => Json.obj("alg" -> k.alg, "kid" -> k.kid, "sig" -> McpAuditCrypto.b64(McpAuditCrypto.sign(k.alg, k.privateKey, message)))))
}

object McpAuditSignatures {

  def listOf(signatures: JsValue): Seq[JsObject] = signatures.asOpt[Seq[JsObject]].getOrElse(Seq.empty)
  def algsOf(signatures: JsValue): Seq[String] = listOf(signatures).flatMap(_.select("alg").asOpt[String]).sorted
  def describe(signatures: JsValue): JsArray = JsArray(listOf(signatures).map(s => Json.obj("alg" -> s.select("alg").asOpt[String], "kid" -> s.select("kid").asOpt[String])))

  /** checks the signatures of a seal or an anchor over `message`: gives what is wrong with them */
  def check(signatures: JsValue, message: Array[Byte], keyOf: String => Option[McpAuditPublicKey]): Seq[String] = {
    val list = listOf(signatures)
    if (list.isEmpty) Seq("it carries no signature")
    else {
      val issues = Seq.newBuilder[String]
      list.foreach { s =>
        val alg = s.select("alg").asOpt[String].getOrElse("?")
        val kid = s.select("kid").asOpt[String].getOrElse("?")
        keyOf(kid) match {
          case None                    => issues += s"its key $kid is gone: its $alg signature can not be checked"
          case Some(k) if k.alg != alg => issues += s"its $alg signature names the key $kid, a ${k.alg} key"
          case Some(k) =>
            val sig = s.select("sig").asOpt[String].flatMap(v => Try(McpAuditCrypto.unb64(v)).toOption).getOrElse(Array.emptyByteArray)
            if (!McpAuditCrypto.verify(alg, k.key, message, sig)) issues += s"its $alg signature is not valid"
        }
      }
      // whole sets only (a seal signed in the classic mode, then switched to post-quantum, carries both)
      val algs = list.flatMap(_.select("alg").asOpt[String]).toSet
      val partial = McpAuditCrypto.AcceptedSets.filter(set => set.exists(algs.contains) && !set.forall(algs.contains)).flatMap(_.filter(algs.contains))
      val unknown = algs.filterNot(a => McpAuditCrypto.AcceptedSets.exists(_.contains(a)))
      if (partial.nonEmpty || unknown.nonEmpty) issues += s"its signatures are not a whole set: ${(partial.toSeq ++ unknown.toSeq).distinct.sorted.mkString(" + ")}"
      issues.result()
    }
  }
}

/**
 * A key of the extension: the post-quantum keys of the seals (`seals`) and of its timestamp authority (`tsa`, with its
 * certificate). Otoroshi certificates only hold RSA, EC and DSA keys, so these ones are kept by the extension, in its
 * datastore, made the first time they are needed and never removed: the seals they signed keep verifying.
 */
final case class McpAuditStoredKey(kid: String, alg: String, purpose: String, publicDer: Array[Byte], privateDer: Array[Byte], certDer: Option[Array[Byte]], createdAt: Long) {
  lazy val publicKey: PublicKey = McpAuditCrypto.publicKeyOf(alg, publicDer)
  lazy val privateKey: PrivateKey = McpAuditCrypto.privateKeyOf(alg, privateDer)
  lazy val certificate: Option[X509Certificate] = certDer.map(McpAuditCrypto.certificateOf)
  def signing: McpAuditSigningKey = McpAuditSigningKey(alg, kid, privateKey)
  def public: McpAuditPublicKey = McpAuditPublicKey(kid, alg, publicKey)
  def json: JsObject = Json.obj(
    "kid" -> kid, "alg" -> alg, "purpose" -> purpose, "public" -> McpAuditCrypto.b64(publicDer), "private" -> McpAuditCrypto.b64(privateDer),
    "created_at" -> createdAt,
  ) ++ certDer.map(c => Json.obj("certificate" -> McpAuditCrypto.b64(c))).getOrElse(Json.obj())
}

object McpAuditStoredKey {
  def from(json: JsValue): Option[McpAuditStoredKey] = Try(McpAuditStoredKey(
    kid = json.select("kid").as[String],
    alg = json.select("alg").as[String],
    purpose = json.select("purpose").as[String],
    publicDer = McpAuditCrypto.unb64(json.select("public").as[String]),
    privateDer = McpAuditCrypto.unb64(json.select("private").as[String]),
    certDer = json.select("certificate").asOpt[String].map(McpAuditCrypto.unb64),
    createdAt = json.select("created_at").asOpt[Long].getOrElse(0L),
  )).toOption

  def make(alg: String, purpose: String): McpAuditStoredKey = {
    val keys = McpAuditCrypto.generate(alg)
    val der = keys.getPublic.getEncoded
    val cert = if (purpose == McpAuditKeyStore.Tsa) Some(McpAuditCrypto.timestampCertificate(alg, keys, s"MCP Studio timestamp authority ($alg)").getEncoded) else None
    McpAuditStoredKey(McpAuditCrypto.kidOf(alg, der), alg, purpose, der, keys.getPrivate.getEncoded, cert, System.currentTimeMillis())
  }
}

object McpAuditKeyStore {

  val Seals = "seals"
  val Tsa = "tsa"
  private val logger = Logger("otoroshi-extension-mcp-studio-audit-seals")
  private val cache = new java.util.concurrent.ConcurrentHashMap[String, McpAuditStoredKey]()

  private def keyOf(env: Env, purpose: String, alg: String): String = s"${env.storageRoot}:extensions:cloud-apim:mcp-studio:audit-keys:$purpose:${alg.toLowerCase}"

  def get(env: Env, purpose: String, alg: String)(using ec: ExecutionContext): Future[Option[McpAuditStoredKey]] = {
    val k = keyOf(env, purpose, alg)
    Option(cache.get(k)) match {
      case Some(key) => Future.successful(Some(key))
      case None =>
        env.datastores.rawDataStore.get(k)(using ec, env).map(_.flatMap(b => McpAuditStoredKey.from(Json.parse(b.utf8String)))).map { found =>
          found.foreach(key => cache.put(k, key))
          found
        }
    }
  }

  /** the key of a purpose and an algorithm, made when there is none (the first one written wins, between leaders) */
  def ensure(env: Env, purpose: String, alg: String)(using ec: ExecutionContext): Future[McpAuditStoredKey] =
    get(env, purpose, alg).flatMap {
      case Some(key) => Future.successful(key)
      case None =>
        Future(McpAuditStoredKey.make(alg, purpose)).flatMap { made =>
          env.datastores.rawDataStore.setnx(keyOf(env, purpose, alg), ByteString(Json.stringify(made.json)), None)(using ec, env).flatMap { written =>
            if (written) logger.info(s"the $alg key ${made.kid} of the audit trail ($purpose) was made")
            get(env, purpose, alg).map(_.getOrElse(made))
          }
        }
    }

  /** the post-quantum keys made so far */
  def all(env: Env)(using ec: ExecutionContext): Future[Seq[McpAuditStoredKey]] =
    Future.sequence(for { purpose <- Seq(Seals, Tsa); alg <- McpAuditCrypto.PostQuantum } yield get(env, purpose, alg)).map(_.flatten)
}

object McpAuditSigners {

  /** the keys the seals and the anchors are signed with now: the post-quantum ones, or the key pair of the danger zone */
  def current(env: Env, config: McpStudioConfig)(using ec: ExecutionContext): Future[Option[McpAuditSigner]] =
    if (config.sealsPostQuantum)
      Future.sequence(McpAuditCrypto.PostQuantum.map(alg => McpAuditKeyStore.ensure(env, McpAuditKeyStore.Seals, alg))).map(keys => Some(McpAuditSigner(keys.map(_.signing))))
    else McpAuditSealKeys.ensure(env).map(_.flatMap(classic))

  def classic(certId: String): Option[McpAuditSigner] =
    DynamicSSLEngineProvider.certificates.get(certId).flatMap(c => Option(c.cryptoKeyPair)).flatMap { kp =>
      McpAuditCrypto.classicAlgOf(kp.getPrivate).map(alg => McpAuditSigner(Seq(McpAuditSigningKey(alg, certId, kp.getPrivate))))
    }

  private def classicPublic(kid: String): Option[McpAuditPublicKey] =
    DynamicSSLEngineProvider.certificates.get(kid).flatMap(c => Option(c.cryptoKeyPair)).flatMap { kp =>
      McpAuditCrypto.classicAlgOf(kp.getPublic).map(alg => McpAuditPublicKey(kid, alg, kp.getPublic))
    }

  /** the public key of any key that signs the audit trail: the keys of the extension, the key pairs of Otoroshi */
  def lookup(env: Env)(using ec: ExecutionContext): Future[String => Option[McpAuditPublicKey]] =
    McpAuditKeyStore.all(env).map { stored =>
      val keys = stored.map(k => k.kid -> k.public).toMap
      (kid: String) => keys.get(kid).orElse(classicPublic(kid))
    }

  /** the certificates of the timestamp authority of the extension (none before it stamped anything) */
  def timestampCertificates(env: Env)(using ec: ExecutionContext): Future[Seq[X509Certificate]] =
    McpAuditKeyStore.all(env).map(_.filter(_.purpose == McpAuditKeyStore.Tsa).flatMap(_.certificate))
}

/**
 * The timestamp authority of the extension (RFC 3161), post-quantum: one token per key, signed with ML-DSA-87 or with
 * SLH-DSA-SHA2-256s. Run in process (`anchoring.tsa.internal`, not a third party: a warning says so), or behind the
 * `McpAuditTimestampAuthority` plugin of another Otoroshi, which is one.
 */
object McpAuditTimestampAuthority {

  // a policy of our own, an oid made of a uuid (ITU-T X.667): no registration needed
  val Policy = new ASN1ObjectIdentifier("2.25.207584958426311836580744937851217498541")
  def nameOf(alg: String): String = s"internal:$alg"

  def reply(key: McpAuditStoredKey, request: Array[Byte]): Array[Byte] = {
    val cert = key.certificate.getOrElse(throw new IllegalStateException(s"the key ${key.kid} has no certificate"))
    val digests = new JcaDigestCalculatorProviderBuilder().setProvider(McpAuditCrypto.provider).build()
    val signer = new JcaContentSignerBuilder(key.alg).setProvider(McpAuditCrypto.provider).build(key.privateKey)
    val tokens = new TimeStampTokenGenerator(
      new JcaSignerInfoGeneratorBuilder(digests).build(signer, cert),
      digests.get(new DefaultDigestAlgorithmIdentifierFinder().find("SHA-256")),
      Policy)
    tokens.addCertificates(new JcaCertStore(java.util.List.of(cert)))
    new TimeStampResponseGenerator(tokens, TSPAlgorithms.ALLOWED)
      .generate(new TimeStampRequest(request), new BigInteger(64, new SecureRandom()), new Date())
      .getEncoded
  }

  /** stamps a digest in process, with the key of an algorithm */
  def stamper(env: Env, alg: String)(using ec: ExecutionContext): Array[Byte] => Future[Either[String, McpAuditTimestamps.Stamp]] = digest =>
    McpAuditKeyStore.ensure(env, McpAuditKeyStore.Tsa, alg).map { key =>
      val req = McpAuditTimestamps.request(digest)
      McpAuditTimestamps.tokenOf(req, reply(key, req.getEncoded))
    }.recover { case e: Throwable => Left(s"the timestamp authority of the gateway failed: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}") }
}
