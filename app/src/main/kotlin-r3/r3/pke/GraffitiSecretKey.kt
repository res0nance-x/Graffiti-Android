package r3.pke

import r3.encryption.aesGcmDecrypt
import r3.encryption.aesGcmEncrypt
import r3.encryption.pbkdf2Sha256
import r3.io.serialize
import r3.source.Source
import r3.source.StringWritable
import r3.util.srnd
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.security.GeneralSecurityException

/**
 * Thrown when a `.gsk` (Graffiti Secret Key) file cannot be decrypted due to a wrong
 * password or header/ciphertext tampering.
 */
class InvalidSecretKeyPasswordException(
	message: String = "INVALID_PASSWORD",
	cause: Throwable? = null
) : IllegalArgumentException(message, cause)

data class ImportedSecretKey(
	val identity: Identity,
	val label: String,
	val createdAt: Long
)

/**
 * Password-protected `.gsk` ("Graffiti Secret Key") serialization for [Identity].
 *
 * Wire format:
 * - [0..3]:   ASCII magic `"GSK1"`
 * - [4..5]:   Format version (`1`, big-endian Short)
 * - [6..7]:   KDF ID (`1` = PBKDF2-HMAC-SHA256, big-endian Short)
 * - [8..11]:  PBKDF2 iteration count (big-endian Int)
 * - [12..43]: 32-byte random per-export salt
 * - [44..55]: 12-byte random AES-GCM nonce
 * - [56..]:   AES-256-GCM ciphertext + 16-byte tag (AAD = bytes [0..43])
 *             Plaintext = Identity (133 B) || label (StringWritable) || createdAt (Long)
 */
object GraffitiSecretKey {
	val MAGIC = byteArrayOf('G'.code.toByte(), 'S'.code.toByte(), 'K'.code.toByte(), '1'.code.toByte())
	const val VERSION: Short = 1
	const val KDF_PBKDF2_HMAC_SHA256: Short = 1
	const val DEFAULT_ITERATIONS = 210_000
	const val MIN_ITERATIONS = 100_000
	const val MAX_ITERATIONS = 10_000_000
	const val SALT_SIZE = 32
	const val PREFIX_SIZE = 44 // 4 magic + 2 version + 2 kdfId + 4 iterations + 32 salt
	const val MIN_GSK_SIZE = PREFIX_SIZE + 12 + 133 + 4 + 8 + 16 // 217 bytes
	const val MAX_GSK_SIZE = 16 * 1024 // 16 KB safety cap
	const val MAX_LABEL_BYTES = 256

	fun isSecretKey(bytes: ByteArray): Boolean {
		if (bytes.size < MAGIC.size) return false
		for (i in MAGIC.indices) {
			if (bytes[i] != MAGIC[i]) return false
		}
		return true
	}

	fun isSecretKey(source: Source): Boolean {
		return try {
			source.createInputStream().use { stream ->
				val buf = ByteArray(MAGIC.size)
				var totalRead = 0
				while (totalRead < MAGIC.size) {
					val r = stream.read(buf, totalRead, MAGIC.size - totalRead)
					if (r < 0) break
					totalRead += r
				}
				totalRead == MAGIC.size && buf.contentEquals(MAGIC)
			}
		} catch (_: Exception) {
			false
		}
	}

	fun export(
		identity: Identity,
		password: String,
		label: String = "",
		iterations: Int = DEFAULT_ITERATIONS
	): ByteArray {
		val chars = password.toCharArray()
		return try {
			export(identity, chars, label, iterations)
		} finally {
			chars.fill('\u0000')
		}
	}

	fun export(
		identity: Identity,
		password: CharArray,
		label: String = "",
		iterations: Int = DEFAULT_ITERATIONS
	): ByteArray {
		if (password.isEmpty()) {
			throw IllegalArgumentException("PASSWORD_REQUIRED")
		}
		require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) {
			"PBKDF2 iterations out of allowed range [$MIN_ITERATIONS, $MAX_ITERATIONS]: $iterations"
		}
		val labelBytes = label.toByteArray(Charsets.UTF_8)
		require(labelBytes.size <= MAX_LABEL_BYTES) {
			"Label exceeds maximum length of $MAX_LABEL_BYTES bytes"
		}

		val salt = srnd.getByteArray(SALT_SIZE)
		val prefixBaos = ByteArrayOutputStream(PREFIX_SIZE)
		DataOutputStream(prefixBaos).use { dos ->
			dos.write(MAGIC)
			dos.writeShort(VERSION.toInt())
			dos.writeShort(KDF_PBKDF2_HMAC_SHA256.toInt())
			dos.writeInt(iterations)
			dos.write(salt)
		}
		val prefix = prefixBaos.toByteArray()

		val ptBaos = ByteArrayOutputStream(160)
		DataOutputStream(ptBaos).use { dos ->
			identity.write(dos)
			StringWritable(label).write(dos)
			dos.writeLong(System.currentTimeMillis())
		}
		val plaintext = ptBaos.toByteArray()

		val kek = pbkdf2Sha256(password, salt, iterations, 32)
		val encrypted = try {
			aesGcmEncrypt(kek, plaintext, aad = prefix)
		} finally {
			kek.fill(0)
			plaintext.fill(0)
		}

		val out = ByteArray(PREFIX_SIZE + encrypted.size)
		System.arraycopy(prefix, 0, out, 0, PREFIX_SIZE)
		System.arraycopy(encrypted, 0, out, PREFIX_SIZE, encrypted.size)
		return out
	}

	fun import(bytes: ByteArray, password: String): ImportedSecretKey {
		val chars = password.toCharArray()
		return try {
			import(bytes, chars)
		} finally {
			chars.fill('\u0000')
		}
	}

	fun import(source: Source, password: String): ImportedSecretKey {
		val bytes = source.createInputStream().use { istream ->
			val raw = istream.readNBytes(MAX_GSK_SIZE + 1)
			if (raw.size > MAX_GSK_SIZE) {
				throw IOException("GSK file exceeds maximum allowed size ($MAX_GSK_SIZE bytes)")
			}
			raw
		}
		return import(bytes, password)
	}

	fun import(bytes: ByteArray, password: CharArray): ImportedSecretKey {
		if (password.isEmpty()) {
			throw IllegalArgumentException("PASSWORD_REQUIRED")
		}
		if (bytes.size < MIN_GSK_SIZE) {
			throw IOException("GSK payload is truncated or invalid (${bytes.size} bytes)")
		}
		if (bytes.size > MAX_GSK_SIZE) {
			throw IOException("GSK payload exceeds maximum allowed size (${bytes.size} bytes)")
		}
		if (!isSecretKey(bytes)) {
			throw IOException("Invalid GSK magic header (expected GSK1)")
		}

		val version = (((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)).toShort()
		if (version != VERSION) {
			throw IOException("Unsupported GSK version: $version")
		}

		val kdfId = (((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)).toShort()
		if (kdfId != KDF_PBKDF2_HMAC_SHA256) {
			throw IOException("Unsupported GSK KDF: $kdfId")
		}

		val iterations = ((bytes[8].toInt() and 0xFF) shl 24) or
			((bytes[9].toInt() and 0xFF) shl 16) or
			((bytes[10].toInt() and 0xFF) shl 8) or
			(bytes[11].toInt() and 0xFF)
		if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
			throw IOException("Invalid PBKDF2 iteration count in GSK header: $iterations")
		}

		val prefix = bytes.copyOfRange(0, PREFIX_SIZE)
		val salt = bytes.copyOfRange(12, PREFIX_SIZE)
		val encrypted = bytes.copyOfRange(PREFIX_SIZE, bytes.size)

		val kek = pbkdf2Sha256(password, salt, iterations, 32)
		val plaintext = try {
			aesGcmDecrypt(kek, encrypted, aad = prefix)
		} catch (e: GeneralSecurityException) {
			throw InvalidSecretKeyPasswordException("INVALID_PASSWORD", e)
		} finally {
			kek.fill(0)
		}

		return try {
			DataInputStream(ByteArrayInputStream(plaintext)).use { dis ->
				val identity = Identity.read(dis)
				val label = StringWritable.read(dis).str
				if (label.toByteArray(Charsets.UTF_8).size > MAX_LABEL_BYTES) {
					throw IOException("GSK label exceeds maximum length of $MAX_LABEL_BYTES bytes")
				}
				val createdAt = dis.readLong()
				ImportedSecretKey(identity, label, createdAt)
			}
		} catch (e: EOFException) {
			throw IOException("Malformed GSK payload", e)
		} finally {
			plaintext.fill(0)
		}
	}
}
