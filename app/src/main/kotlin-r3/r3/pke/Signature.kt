package r3.pke

import r3.hash.toUBase64
import r3.io.Writable
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.math.BigInteger

class Signature(val bytes: ByteArray) : Writable {
	init {
		require(bytes.size == P521_SIGNATURE_BYTES) {
			"P-521 signature must be $P521_SIGNATURE_BYTES bytes, got ${bytes.size}"
		}
	}

	val r: BigInteger get() = BigInteger(1, bytes, 0, P521_COORDINATE_BYTES)
	val s: BigInteger get() = BigInteger(1, bytes, P521_COORDINATE_BYTES, P521_COORDINATE_BYTES)

	fun toDerOrNull(): ByteArray? {
		val rVal = r
		val sVal = s
		if (rVal <= BigInteger.ZERO || rVal >= p521Order) return null
		if (sVal <= BigInteger.ZERO || sVal >= p521Order) return null

		val rDer = rVal.toByteArray()
		val sDer = sVal.toByteArray()
		val seqLen = 2 + rDer.size + 2 + sDer.size
		val out = ByteArrayOutputStream(3 + seqLen)
		out.write(0x30)
		if (seqLen >= 128) {
			out.write(0x81)
		}
		out.write(seqLen)
		out.write(0x02)
		out.write(rDer.size)
		out.write(rDer)
		out.write(0x02)
		out.write(sDer.size)
		out.write(sDer)
		return out.toByteArray()
	}

	override fun write(dos: DataOutputStream) {
		dos.writeByte(P521_ALGO_ID.toInt())
		dos.write(bytes)
	}

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (javaClass != other?.javaClass) return false
		other as Signature
		return bytes.contentEquals(other.bytes)
	}

	override fun hashCode(): Int = bytes.contentHashCode()

	override fun toString(): String = bytes.toUBase64()

	companion object {
		fun fromDer(der: ByteArray): Signature {
			var pos = 0
			fun nextByte(): Int {
				if (pos >= der.size) throw IOException("Truncated DER ECDSA signature")
				return der[pos++].toInt() and 0xFF
			}
			fun readLength(): Int {
				val b = nextByte()
				if (b < 0x80) return b
				val numBytes = b and 0x7F
				if (numBytes !in 1..2) throw IOException("Invalid DER length encoding")
				var len = 0
				repeat(numBytes) {
					len = (len shl 8) or nextByte()
				}
				return len
			}

			if (nextByte() != 0x30) throw IOException("Expected DER SEQUENCE")
			val seqLen = readLength()
			if (pos + seqLen != der.size) throw IOException("DER SEQUENCE length mismatch")

			fun readInt(): BigInteger {
				if (nextByte() != 0x02) throw IOException("Expected DER INTEGER")
				val len = readLength()
				if (len <= 0 || pos + len > der.size) throw IOException("Invalid DER INTEGER length")
				val intBytes = der.copyOfRange(pos, pos + len)
				pos += len
				val v = BigInteger(intBytes)
				if (v <= BigInteger.ZERO || v >= p521Order) {
					throw IOException("ECDSA signature scalar out of range")
				}
				return v
			}

			val rVal = readInt()
			val sVal = readInt()
			if (pos != der.size) throw IOException("Trailing bytes in DER ECDSA signature")

			val raw = ByteArray(P521_SIGNATURE_BYTES)
			val rBytes = rVal.toFixedUnsignedBytes(P521_COORDINATE_BYTES)
			val sBytes = sVal.toFixedUnsignedBytes(P521_COORDINATE_BYTES)
			System.arraycopy(rBytes, 0, raw, 0, P521_COORDINATE_BYTES)
			System.arraycopy(sBytes, 0, raw, P521_COORDINATE_BYTES, P521_COORDINATE_BYTES)
			return Signature(raw)
		}

		fun read(dis: DataInputStream): Signature {
			val algo = dis.readByte()
			if (algo != P521_ALGO_ID) {
				throw IOException("Unsupported Signature algorithm version: $algo")
			}
			val bytes = ByteArray(P521_SIGNATURE_BYTES)
			dis.readFully(bytes)
			return Signature(bytes)
		}
	}
}
