package r3.pke

import r3.hash.fromUBase64
import r3.hash.toUBase64
import r3.io.Writable
import r3.io.serialize
import r3.io.toDataInputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.interfaces.ECPublicKey
import java.security.spec.ECPoint

class SharedKey(val my: ECPoint, val key: ByteArray) {
	operator fun component1(): ECPoint = my
	operator fun component2(): ByteArray = key
}

class Peer(val dhPublic: ECPoint, val signPublic: ECPoint) : Writable {
	init {
		validateCurvePoint(dhPublic)
		validateCurvePoint(signPublic)
	}

	val key: PeerKey = PeerKey(computePeerKeyBytes(dhPublic, signPublic))
	private val signPublicKey: ECPublicKey by lazy { toEcPublicKey(signPublic) }

	fun verify(arr: ByteArray, sign: Signature): Boolean {
		return verify(ByteArrayInputStream(arr), sign)
	}

	fun verify(stream: InputStream, sign: Signature): Boolean {
		val der = sign.toDerOrNull() ?: return false
		return try {
			val verifier = java.security.Signature.getInstance("SHA512withECDSA")
			verifier.initVerify(signPublicKey)
			val buf = ByteArray(8192)
			var read = stream.read(buf)
			while (read >= 0) {
				if (read > 0) verifier.update(buf, 0, read)
				read = stream.read(buf)
			}
			verifier.verify(der)
		} catch (_: Exception) {
			false
		}
	}

	fun createShared(): SharedKey {
		val y = randomCurveScalar()
		val my = scalarMultiplyG(y)
		val sharedBytes = ecdhSharedSecret(y, dhPublic)
		val kek = deriveDhSharedKey(sharedBytes, my, dhPublic)
		return SharedKey(my, kek)
	}

	override fun write(dos: DataOutputStream) {
		dos.writeByte(P521_ALGO_ID.toInt())
		dos.write(encodeCompressedPoint(dhPublic))
		dos.write(encodeCompressedPoint(signPublic))
	}

	companion object {
		fun read(dis: DataInputStream): Peer {
			val algo = dis.readByte()
			if (algo != P521_ALGO_ID) {
				throw IOException("Unsupported Peer algorithm version: $algo")
			}
			val dhBytes = ByteArray(P521_COMPRESSED_POINT_BYTES)
			dis.readFully(dhBytes)
			val signBytes = ByteArray(P521_COMPRESSED_POINT_BYTES)
			dis.readFully(signBytes)

			return try {
				Peer(decodeCompressedPoint(dhBytes), decodeCompressedPoint(signBytes))
			} catch (e: IllegalArgumentException) {
				throw IOException("Invalid P-521 Peer point: ${e.message}", e)
			}
		}

		fun import(map: Map<String, String>): Peer {
			val data = map["data"]?.fromUBase64() ?: error("No data field found")
			return read(data.toDataInputStream())
		}
	}

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (javaClass != other?.javaClass) return false
		other as Peer
		return key == other.key
	}

	override fun hashCode(): Int = key.hashCode()

	override fun toString(): String = "Peer: " + key.serialize().toUBase64()
}
