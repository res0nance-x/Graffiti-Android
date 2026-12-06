package r3.pke

import r3.encryption.hkdfSha256
import r3.encryption.pbkdf2Sha256
import r3.hash.hash256
import r3.io.Writable
import r3.util.srnd
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import javax.crypto.KeyAgreement

const val P521_ALGO_ID: Byte = 0x02
const val P521_COORDINATE_BYTES = 66
const val P521_COMPRESSED_POINT_BYTES = 1 + P521_COORDINATE_BYTES // 67 bytes
const val P521_SIGNATURE_BYTES = P521_COORDINATE_BYTES * 2 // 132 bytes
const val IDENTITY_PBKDF2_ITERATIONS = 210_000

val p521Spec: ECParameterSpec by lazy {
	val params = AlgorithmParameters.getInstance("EC")
	params.init(ECGenParameterSpec("secp521r1"))
	params.getParameterSpec(ECParameterSpec::class.java)
}

val p521Prime: BigInteger by lazy { (p521Spec.curve.field as ECFieldFp).p }
val p521A: BigInteger by lazy { p521Spec.curve.a }
val p521B: BigInteger by lazy { p521Spec.curve.b }
val p521Order: BigInteger by lazy { p521Spec.order }
val p521Generator: ECPoint by lazy { p521Spec.generator }
private val p521SqrtExp: BigInteger by lazy { p521Prime.add(BigInteger.ONE).shiftRight(2) }

fun BigInteger.toFixedUnsignedBytes(size: Int = P521_COORDINATE_BYTES): ByteArray {
	require(signum() >= 0) { "BigInteger must be non-negative" }
	val raw = toByteArray()
	val bytes = if (raw.size > 1 && raw[0] == 0.toByte()) {
		raw.copyOfRange(1, raw.size)
	} else {
		raw
	}
	require(bytes.size <= size) { "BigInteger exceeds $size bytes: ${bytes.size}" }
	val out = ByteArray(size)
	System.arraycopy(bytes, 0, out, size - bytes.size, bytes.size)
	return out
}

fun isValidCurvePoint(point: ECPoint): Boolean {
	if (point == ECPoint.POINT_INFINITY) return false
	val x = point.affineX
	val y = point.affineY
	val p = p521Prime
	if (x < BigInteger.ZERO || x >= p || y < BigInteger.ZERO || y >= p) return false
	val lhs = y.multiply(y).mod(p)
	val rhs = x.multiply(x).mod(p).add(p521A).multiply(x).add(p521B).mod(p)
	return lhs == rhs
}

fun validateCurvePoint(point: ECPoint) {
	require(isValidCurvePoint(point)) { "Point is not a valid point on secp521r1" }
}

fun encodeCompressedPoint(point: ECPoint): ByteArray {
	validateCurvePoint(point)
	val out = ByteArray(P521_COMPRESSED_POINT_BYTES)
	out[0] = if (point.affineY.testBit(0)) 0x03.toByte() else 0x02.toByte()
	val xBytes = point.affineX.toFixedUnsignedBytes(P521_COORDINATE_BYTES)
	System.arraycopy(xBytes, 0, out, 1, P521_COORDINATE_BYTES)
	return out
}

fun decodeCompressedPoint(bytes: ByteArray): ECPoint {
	require(bytes.size == P521_COMPRESSED_POINT_BYTES) {
		"Compressed P-521 point must be $P521_COMPRESSED_POINT_BYTES bytes, got ${bytes.size}"
	}
	val prefix = bytes[0].toInt() and 0xFF
	require(prefix == 0x02 || prefix == 0x03) {
		"Invalid compressed point prefix: 0x${prefix.toString(16)}"
	}
	val p = p521Prime
	val x = BigInteger(1, bytes, 1, P521_COORDINATE_BYTES)
	require(x < p) { "Point X coordinate out of field range" }

	val rhs = x.multiply(x).mod(p).add(p521A).multiply(x).add(p521B).mod(p)
	var y = rhs.modPow(p521SqrtExp, p)
	require(y.multiply(y).mod(p) == rhs) { "Point is not on secp521r1 curve" }

	val wantOdd = (prefix == 0x03)
	if (y.testBit(0) != wantOdd) {
		y = p.subtract(y)
	}
	return ECPoint(x, y)
}

fun randomCurveScalar(): BigInteger {
	val range = p521Order.subtract(BigInteger.ONE)
	return BigInteger(1, srnd.getByteArray(80)).mod(range).add(BigInteger.ONE)
}

private data class JacobianPoint(val x: BigInteger, val y: BigInteger, val z: BigInteger) {
	val isInfinity: Boolean get() = z.signum() == 0
}

private val JACOBIAN_INFINITY = JacobianPoint(BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

private fun jacobianDouble(pt: JacobianPoint): JacobianPoint {
	if (pt.isInfinity || pt.y.signum() == 0) return JACOBIAN_INFINITY
	val p = p521Prime
	val y2 = pt.y.multiply(pt.y).mod(p)
	val s = pt.x.multiply(y2).shiftLeft(2).mod(p)
	val z2 = pt.z.multiply(pt.z).mod(p)
	val z4 = z2.multiply(z2).mod(p)
	val m = pt.x.multiply(pt.x).multiply(BigInteger.valueOf(3))
		.add(p521A.multiply(z4))
		.mod(p)
	val x3 = m.multiply(m).subtract(s.shiftLeft(1)).mod(p)
	val y4 = y2.multiply(y2).mod(p)
	val y3 = m.multiply(s.subtract(x3)).subtract(y4.shiftLeft(3)).mod(p)
	val z3 = pt.y.multiply(pt.z).shiftLeft(1).mod(p)
	return JacobianPoint(x3, y3, z3)
}

private fun jacobianAdd(p1: JacobianPoint, p2: JacobianPoint): JacobianPoint {
	if (p1.isInfinity) return p2
	if (p2.isInfinity) return p1
	val p = p521Prime
	val z1z1 = p1.z.multiply(p1.z).mod(p)
	val z2z2 = p2.z.multiply(p2.z).mod(p)
	val u1 = p1.x.multiply(z2z2).mod(p)
	val u2 = p2.x.multiply(z1z1).mod(p)
	val s1 = p1.y.multiply(p2.z).mod(p).multiply(z2z2).mod(p)
	val s2 = p2.y.multiply(p1.z).mod(p).multiply(z1z1).mod(p)
	if (u1 == u2) {
		return if (s1 == s2) jacobianDouble(p1) else JACOBIAN_INFINITY
	}
	val h = u2.subtract(u1).mod(p)
	val r = s2.subtract(s1).mod(p)
	val h2 = h.multiply(h).mod(p)
	val h3 = h.multiply(h2).mod(p)
	val u1h2 = u1.multiply(h2).mod(p)
	val x3 = r.multiply(r).subtract(h3).subtract(u1h2.shiftLeft(1)).mod(p)
	val y3 = r.multiply(u1h2.subtract(x3)).subtract(s1.multiply(h3)).mod(p)
	val z3 = h.multiply(p1.z).mod(p).multiply(p2.z).mod(p)
	return JacobianPoint(x3, y3, z3)
}

fun scalarMultiplyG(scalar: BigInteger): ECPoint {
	require(scalar >= BigInteger.ONE && scalar < p521Order) { "Scalar out of range" }
	val g = p521Generator
	val base = JacobianPoint(g.affineX, g.affineY, BigInteger.ONE)
	var acc = JACOBIAN_INFINITY
	var cur = base
	val bits = p521Order.bitLength()
	for (i in 0 until bits) {
		if (scalar.testBit(i)) {
			acc = jacobianAdd(acc, cur)
		}
		cur = jacobianDouble(cur)
	}
	require(!acc.isInfinity) { "Scalar multiplication resulted in point at infinity" }
	val p = p521Prime
	val zInv = acc.z.modInverse(p)
	val zInv2 = zInv.multiply(zInv).mod(p)
	val zInv3 = zInv2.multiply(zInv).mod(p)
	val x = acc.x.multiply(zInv2).mod(p)
	val y = acc.y.multiply(zInv3).mod(p)
	return ECPoint(x, y).also { validateCurvePoint(it) }
}

fun toEcPrivateKey(scalar: BigInteger): ECPrivateKey {
	val kf = KeyFactory.getInstance("EC")
	return kf.generatePrivate(ECPrivateKeySpec(scalar, p521Spec)) as ECPrivateKey
}

fun toEcPublicKey(point: ECPoint): ECPublicKey {
	validateCurvePoint(point)
	val kf = KeyFactory.getInstance("EC")
	return kf.generatePublic(ECPublicKeySpec(point, p521Spec)) as ECPublicKey
}

fun ecdhSharedSecret(privateScalar: BigInteger, peerPoint: ECPoint): ByteArray {
	validateCurvePoint(peerPoint)
	val ka = KeyAgreement.getInstance("ECDH")
	ka.init(toEcPrivateKey(privateScalar))
	ka.doPhase(toEcPublicKey(peerPoint), true)
	val raw = ka.generateSecret()
	val normalized = BigInteger(1, raw).toFixedUnsignedBytes(P521_COORDINATE_BYTES)
	require(normalized.any { it != 0.toByte() }) { "ECDH produced all-zero shared secret" }
	return normalized
}

fun compareUnsignedBytes(a: ByteArray, b: ByteArray): Int {
	val len = minOf(a.size, b.size)
	for (i in 0 until len) {
		val ai = a[i].toInt() and 0xFF
		val bi = b[i].toInt() and 0xFF
		if (ai != bi) return ai - bi
	}
	return a.size - b.size
}

fun computePeerKeyBytes(dhPublic: ECPoint, signPublic: ECPoint): ByteArray {
	val baos = ByteArrayOutputStream(24 + P521_COMPRESSED_POINT_BYTES * 2)
	baos.write("graffiti-p521-peer-key".toByteArray(Charsets.UTF_8))
	baos.write(encodeCompressedPoint(dhPublic))
	baos.write(encodeCompressedPoint(signPublic))
	return baos.toByteArray().hash256()
}

fun deriveDhSharedKey(
	sharedSecretBytes: ByteArray,
	ephemeralPublic: ECPoint,
	staticPublic: ECPoint,
	info: String = "graffiti-p521-dh-kek"
): ByteArray {
	require(sharedSecretBytes.size == P521_COORDINATE_BYTES) {
		"Invalid ECDH shared secret size: ${sharedSecretBytes.size}"
	}
	val salt = encodeCompressedPoint(ephemeralPublic) + encodeCompressedPoint(staticPublic)
	return hkdfSha256(
		ikm = sharedSecretBytes,
		salt = salt,
		info = info.toByteArray(Charsets.UTF_8),
		length = 32
	)
}

fun buildMetaSignTranscript(
	author: PeerKey,
	recipient: IdentityKey,
	my: ECPoint,
	ePass: ByteArray,
	contentKey: ContentKey,
	eMeta: ByteArray
): ByteArray {
	val baos = ByteArrayOutputStream()
	DataOutputStream(baos).use { dos ->
		dos.write("graffiti-p521-emeta".toByteArray(Charsets.UTF_8))
		dos.write(author.arr)
		dos.write(recipient.arr)
		dos.write(encodeCompressedPoint(my))
		dos.writeInt(ePass.size)
		dos.write(ePass)
		dos.write(contentKey.arr)
		dos.writeInt(eMeta.size)
		dos.write(eMeta)
	}
	return baos.toByteArray()
}

class Identity(
	val dhSecret: BigInteger,
	val signSecret: BigInteger
) : Writable {
	init {
		require(dhSecret >= BigInteger.ONE && dhSecret < p521Order) {
			"dhSecret out of P-521 scalar range"
		}
		require(signSecret >= BigInteger.ONE && signSecret < p521Order) {
			"signSecret out of P-521 scalar range"
		}
	}

	val dhPublic: ECPoint = scalarMultiplyG(dhSecret)
	val signPublic: ECPoint = scalarMultiplyG(signSecret)
	val key: IdentityKey = IdentityKey(computePeerKeyBytes(dhPublic, signPublic))

	private val signPrivateKey: ECPrivateKey by lazy { toEcPrivateKey(signSecret) }

	constructor() : this(randomCurveScalar(), randomCurveScalar())

	constructor(str: String) : this(
		pbkdf2Sha256(
			password = str.toCharArray(),
			salt = "graffiti-p521-identity-seed".toByteArray(Charsets.UTF_8),
			iterations = IDENTITY_PBKDF2_ITERATIONS,
			keyLengthBytes = 32
		)
	)

	constructor(seed: ByteArray) : this(
		deriveSecretFromSeed(seed, "dh-secret"),
		deriveSecretFromSeed(seed, "sign-secret")
	)

	fun sign(istream: InputStream): Signature {
		val signer = java.security.Signature.getInstance("SHA512withECDSA")
		signer.initSign(signPrivateKey)
		val buf = ByteArray(8192)
		var read = istream.read(buf)
		while (read >= 0) {
			if (read > 0) signer.update(buf, 0, read)
			read = istream.read(buf)
		}
		val der = signer.sign()
		return Signature.fromDer(der)
	}

	fun sign(arr: ByteArray): Signature {
		return sign(ByteArrayInputStream(arr))
	}

	fun signMeta(
		to: Peer,
		my: ECPoint,
		ePass: ByteArray,
		contentKey: ContentKey,
		eMeta: ByteArray
	): Signature {
		return sign(
			buildMetaSignTranscript(
				author = PeerKey(this.key.arr),
				recipient = IdentityKey(to.key.arr),
				my = my,
				ePass = ePass,
				contentKey = contentKey,
				eMeta = eMeta
			)
		)
	}

	fun asPeer(): Peer {
		return Peer(dhPublic, signPublic)
	}

	fun deriveSharedSecretKey(my: ECPoint): ByteArray {
		val sharedBytes = ecdhSharedSecret(dhSecret, my)
		return deriveDhSharedKey(sharedBytes, my, dhPublic)
	}

	override fun write(dos: DataOutputStream) {
		dos.writeByte(P521_ALGO_ID.toInt())
		dos.write(dhSecret.toFixedUnsignedBytes(P521_COORDINATE_BYTES))
		dos.write(signSecret.toFixedUnsignedBytes(P521_COORDINATE_BYTES))
	}

	companion object {
		private fun deriveSecretFromSeed(seed: ByteArray, domain: String): BigInteger {
			val raw = hkdfSha256(
				ikm = seed,
				salt = "graffiti-p521-id".toByteArray(Charsets.UTF_8),
				info = domain.toByteArray(Charsets.UTF_8),
				length = 80
			)
			val range = p521Order.subtract(BigInteger.ONE)
			return BigInteger(1, raw).mod(range).add(BigInteger.ONE)
		}

		fun read(dis: DataInputStream): Identity {
			val algo = dis.readByte()
			if (algo != P521_ALGO_ID) {
				throw java.io.IOException("Unsupported Identity algorithm version: $algo")
			}
			val dhBytes = ByteArray(P521_COORDINATE_BYTES)
			val signBytes = ByteArray(P521_COORDINATE_BYTES)
			dis.readFully(dhBytes)
			dis.readFully(signBytes)
			return Identity(BigInteger(1, dhBytes), BigInteger(1, signBytes))
		}
	}

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (javaClass != other?.javaClass) return false
		other as Identity
		return key == other.key
	}

	override fun hashCode(): Int = key.hashCode()

	override fun toString(): String = "Identity: $key"
}
