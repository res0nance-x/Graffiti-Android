package r3.pack

import r3.content.Content
import r3.encryption.EncryptedContinuousOutputStream
import r3.encryption.EncryptedSink
import r3.encryption.EncryptedSource
import r3.encryption.aesGcmDecrypt
import r3.encryption.aesGcmEncrypt
import r3.encryption.pbkdf2Sha256
import r3.io.DEFAULT_COPY_BUFFER_SIZE
import r3.io.skipFullBytes
import r3.math.EncryptedSequence
import r3.pke.Password256
import r3.source.FileSink
import r3.source.FileSource
import r3.source.Sink
import r3.source.Source
import r3.util.srnd
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException

/**
 * Thrown when an encrypted pack cannot be unlocked because the password is wrong
 * or the authenticated key-wrap header has been tampered with.
 */
class InvalidPackPasswordException(
	message: String = "INVALID_PASSWORD",
	cause: Throwable? = null
) : IllegalArgumentException(message, cause)

/**
 * Stateless [Source] view over [delegate] starting at byte [offset].
 * Allows seekable/random-access readers such as [BinaryPack] to operate on
 * payloads stored immediately after a fixed file header.
 */
class OffsetSource(
	private val delegate: Source,
	private val offset: Long
) : Source {
	init {
		require(offset >= 0L) { "Offset must be non-negative: $offset" }
	}

	override val length: Long
		get() = (delegate.length - offset).coerceAtLeast(0L)

	override fun createInputStream(): InputStream {
		val stream = delegate.createInputStream()
		return try {
			stream.skipFullBytes(offset)
			stream
		} catch (t: Throwable) {
			try {
				stream.close()
			} catch (_: Throwable) {
			}
			throw t
		}
	}
}

/**
 * Authenticated EPK2 header for `.epack` files.
 *
 * Wire layout (104 bytes total):
 * - [0..3]:   ASCII magic `"EPK2"`
 * - [4..5]:   Format version (`1`, big-endian Short)
 * - [6..7]:   KDF ID (`1` = PBKDF2-HMAC-SHA256, big-endian Short)
 * - [8..11]:  PBKDF2 iteration count (big-endian Int)
 * - [12..43]: 32-byte random per-file salt
 * - [44..55]: 12-byte random AES-GCM nonce
 * - [56..103]: 32-byte wrapped CEK + 16-byte GCM authentication tag (AAD = bytes [0..43])
 */
class EncryptedPackHeader(
	val iterations: Int,
	val salt: ByteArray,
	val contentKey: Password256,
	val headerBytes: ByteArray
) {
	companion object {
		val MAGIC = byteArrayOf('E'.code.toByte(), 'P'.code.toByte(), 'K'.code.toByte(), '2'.code.toByte())
		const val VERSION: Short = 1
		const val KDF_PBKDF2_HMAC_SHA256: Short = 1
		const val DEFAULT_ITERATIONS = 210_000
		const val MIN_ITERATIONS = 100_000
		const val MAX_ITERATIONS = 10_000_000
		const val SALT_SIZE = 32
		const val PREFIX_SIZE = 44 // 4 magic + 2 version + 2 kdfId + 4 iterations + 32 salt
		const val WRAPPED_CEK_SIZE = 60 // 12 nonce + 32 CEK + 16 GCM tag
		const val HEADER_SIZE = PREFIX_SIZE + WRAPPED_CEK_SIZE // 104 bytes

		fun create(password: CharArray, iterations: Int = DEFAULT_ITERATIONS): EncryptedPackHeader {
			if (password.isEmpty()) {
				throw IllegalArgumentException("PASSWORD_REQUIRED")
			}
			require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) {
				"PBKDF2 iterations out of allowed range [$MIN_ITERATIONS, $MAX_ITERATIONS]: $iterations"
			}

			val salt = srnd.getByteArray(SALT_SIZE)
			val contentKey = Password256.createPassword()
			val prefixBaos = ByteArrayOutputStream(PREFIX_SIZE)
			DataOutputStream(prefixBaos).use { dos ->
				dos.write(MAGIC)
				dos.writeShort(VERSION.toInt())
				dos.writeShort(KDF_PBKDF2_HMAC_SHA256.toInt())
				dos.writeInt(iterations)
				dos.write(salt)
			}
			val prefix = prefixBaos.toByteArray()
			check(prefix.size == PREFIX_SIZE) { "Unexpected EPK2 prefix size: ${prefix.size}" }

			val kek = pbkdf2Sha256(password, salt, iterations, 32)
			val wrapped = try {
				aesGcmEncrypt(kek, contentKey.arr, aad = prefix)
			} finally {
				kek.fill(0)
			}
			check(wrapped.size == WRAPPED_CEK_SIZE) { "Unexpected wrapped CEK size: ${wrapped.size}" }

			val headerBytes = ByteArray(HEADER_SIZE)
			System.arraycopy(prefix, 0, headerBytes, 0, PREFIX_SIZE)
			System.arraycopy(wrapped, 0, headerBytes, PREFIX_SIZE, WRAPPED_CEK_SIZE)
			return EncryptedPackHeader(iterations, salt, contentKey, headerBytes)
		}

		fun create(password: String, iterations: Int = DEFAULT_ITERATIONS): EncryptedPackHeader {
			val chars = password.toCharArray()
			return try {
				create(chars, iterations)
			} finally {
				chars.fill('\u0000')
			}
		}

		fun read(source: Source, password: CharArray): EncryptedPackHeader {
			if (password.isEmpty()) {
				throw IllegalArgumentException("PASSWORD_REQUIRED")
			}
			val raw = ByteArray(HEADER_SIZE)
			try {
				source.createInputStream().use { istream ->
					DataInputStream(istream).readFully(raw)
				}
			} catch (e: EOFException) {
				throw IOException("Encrypted pack is truncated or invalid", e)
			}

			for (i in MAGIC.indices) {
				if (raw[i] != MAGIC[i]) {
					throw IOException("Unsupported or invalid encrypted pack format (expected EPK2)")
				}
			}

			val version = (((raw[4].toInt() and 0xFF) shl 8) or (raw[5].toInt() and 0xFF)).toShort()
			if (version != VERSION) {
				throw IOException("Unsupported EPK2 version: $version")
			}

			val kdfId = (((raw[6].toInt() and 0xFF) shl 8) or (raw[7].toInt() and 0xFF)).toShort()
			if (kdfId != KDF_PBKDF2_HMAC_SHA256) {
				throw IOException("Unsupported EPK2 KDF: $kdfId")
			}

			val iterations = ((raw[8].toInt() and 0xFF) shl 24) or
				((raw[9].toInt() and 0xFF) shl 16) or
				((raw[10].toInt() and 0xFF) shl 8) or
				(raw[11].toInt() and 0xFF)
			if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
				throw IOException("Invalid PBKDF2 iteration count in EPK2 header: $iterations")
			}

			val prefix = raw.copyOfRange(0, PREFIX_SIZE)
			val salt = raw.copyOfRange(12, PREFIX_SIZE)
			val wrapped = raw.copyOfRange(PREFIX_SIZE, HEADER_SIZE)

			val kek = pbkdf2Sha256(password, salt, iterations, 32)
			val cekBytes = try {
				aesGcmDecrypt(kek, wrapped, aad = prefix)
			} catch (e: GeneralSecurityException) {
				throw InvalidPackPasswordException("INVALID_PASSWORD", e)
			} finally {
				kek.fill(0)
			}

			if (cekBytes.size != 32) {
				cekBytes.fill(0)
				throw IOException("Invalid wrapped CEK size: ${cekBytes.size}")
			}

			return EncryptedPackHeader(iterations, salt, Password256(cekBytes), raw)
		}

		fun read(source: Source, password: String): EncryptedPackHeader {
			val chars = password.toCharArray()
			return try {
				read(source, chars)
			} finally {
				chars.fill('\u0000')
			}
		}

		fun isEncryptedPack(source: Source): Boolean {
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
	}
}

/**
 * Opened [BinaryPack] backed by an [EncryptedSource] that releases keystream resources on [close].
 */
class EncryptedBinaryPack(
	private val encryptedSource: EncryptedSource
) : BinaryPack(encryptedSource), AutoCloseable {
	override fun close() {
		encryptedSource.close()
	}
}

/**
 * High-level EPK2 encrypted pack API sharing PBKDF2 + AES-256-GCM key wrapping and
 * per-file random content keys across CLI, desktop, and Android callers.
 */
object EncryptedPack {
	fun isEncryptedPack(source: Source): Boolean = EncryptedPackHeader.isEncryptedPack(source)

	fun createWithProgress(
		content: Iterable<Content>,
		password: String,
		sink: Sink,
		bufferSize: Int = DEFAULT_COPY_BUFFER_SIZE,
		iterations: Int = EncryptedPackHeader.DEFAULT_ITERATIONS,
		onProgress: (bytesCopied: Long, totalBytes: Long, currentFile: String) -> Unit = { _, _, _ -> }
	) {
		val header = EncryptedPackHeader.create(password, iterations)
		EncryptedSequence.createSequence(header.contentKey).use { seq ->
			val headerAndEncryptedSink = object : Sink {
				override fun createOutputStream(): OutputStream {
					val raw = sink.createOutputStream()
					try {
						raw.write(header.headerBytes)
					} catch (t: Throwable) {
						try {
							raw.close()
						} catch (_: Throwable) {
						}
						throw t
					}
					return EncryptedContinuousOutputStream(seq, raw, initialPos = 0L, autoCloseSeq = false)
				}
			}
			BinaryPack.createWithProgress(content, headerAndEncryptedSink, bufferSize, onProgress)
		}
	}

	fun create(
		content: Iterable<Content>,
		password: String,
		sink: Sink,
		iterations: Int = EncryptedPackHeader.DEFAULT_ITERATIONS,
		progress: (Int) -> Unit = { _ -> }
	) {
		val items = content as? Collection<Content> ?: content.toList()
		val size = items.size.toDouble()
		var count = 0
		createWithProgress(items, password, sink, DEFAULT_COPY_BUFFER_SIZE, iterations) { bytesCopied, total, _ ->
			if (total > 0) {
				progress(((bytesCopied.toDouble() / total) * 100).toInt().coerceIn(0, 100))
			} else {
				count++
				if (size > 0) {
					progress(((count / size) * 100).toInt().coerceIn(0, 100))
				}
			}
		}
	}

	fun appendWithProgress(
		content: Iterable<Content>,
		password: String,
		targetFile: File,
		bufferSize: Int = DEFAULT_COPY_BUFFER_SIZE,
		onProgress: (bytesCopied: Long, totalBytes: Long, currentFile: String) -> Unit = { _, _, _ -> }
	) {
		if (!targetFile.exists()) {
			throw IOException("Target file does not exist: ${targetFile.path}")
		}
		val fileLen = targetFile.length()
		if (fileLen < EncryptedPackHeader.HEADER_SIZE) {
			throw IOException("Target file is too small to contain an EPK2 header: ${targetFile.path}")
		}
		// Authenticate password & unwrap CEK before opening targetFile for appending.
		val header = EncryptedPackHeader.read(FileSource(targetFile), password)
		val payloadOffset = fileLen - EncryptedPackHeader.HEADER_SIZE
		EncryptedSequence.createSequence(header.contentKey).use { seq ->
			val encryptedSink = EncryptedSink(seq, FileSink(targetFile, append = true), initialPos = payloadOffset)
			BinaryPack.appendWithProgress(content, encryptedSink, bufferSize, onProgress)
		}
	}

	fun append(
		content: Iterable<Content>,
		password: String,
		targetFile: File,
		progress: (Int) -> Unit = { _ -> }
	) {
		val items = content as? Collection<Content> ?: content.toList()
		val size = items.size.toDouble()
		var count = 0
		appendWithProgress(items, password, targetFile, DEFAULT_COPY_BUFFER_SIZE) { bytesCopied, total, _ ->
			if (total > 0) {
				progress(((bytesCopied.toDouble() / total) * 100).toInt().coerceIn(0, 100))
			} else {
				count++
				if (size > 0) {
					progress(((count / size) * 100).toInt().coerceIn(0, 100))
				}
			}
		}
	}

	fun open(source: Source, password: String): EncryptedBinaryPack {
		val header = EncryptedPackHeader.read(source, password)
		val seq = EncryptedSequence.createSequence(header.contentKey)
		val payloadSource = OffsetSource(source, EncryptedPackHeader.HEADER_SIZE.toLong())
		val encryptedSrc = EncryptedSource(seq, payloadSource)
		return try {
			EncryptedBinaryPack(encryptedSrc)
		} catch (t: Throwable) {
			encryptedSrc.close()
			throw t
		}
	}
}
