package r3.pke

import r3.content.Content
import r3.content.ContentMeta
import r3.encryption.EncryptedContinuousInputStream
import r3.encryption.EncryptedContinuousOutputStream
import r3.math.EncryptedSequence
import r3.source.Sink
import r3.source.Source
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

object Encrypt {
	fun encrypt(pass: Password256, source: Source, sink: Sink) {
		source.createInputStream().buffered(r3.io.DEFAULT_COPY_BUFFER_SIZE).use { istream ->
			sink.createOutputStream().buffered(r3.io.DEFAULT_COPY_BUFFER_SIZE).use { ostream ->
				EncryptedSequence.createSequence(pass).use { seq ->
					EncryptedContinuousOutputStream(seq, ostream, autoCloseSeq = false).use { out ->
						istream.copyTo(out, r3.io.DEFAULT_COPY_BUFFER_SIZE)
					}
				}
			}
		}
	}

	fun encrypt(pass: Password256, data: ByteArray): ByteArray {
		val baos = ByteArrayOutputStream(data.size)
		EncryptedSequence(pass).use { seq ->
			EncryptedContinuousOutputStream(seq, baos, autoCloseSeq = false).use { out ->
				ByteArrayInputStream(data).use { istream ->
					istream.copyTo(out)
				}
			}
		}
		return baos.toByteArray()
	}

	fun decrypt(pass: Password256, data: ByteArray): ByteArray {
		val baos = ByteArrayOutputStream(data.size)
		EncryptedSequence(pass).use { seq ->
			EncryptedContinuousInputStream(seq, ByteArrayInputStream(data), autoCloseSeq = false).use { istream ->
				baos.use { ostream ->
					istream.copyTo(ostream)
				}
			}
		}
		return baos.toByteArray()
	}

	fun decrypt(pass: Password256, source: Source, sink: Sink) {
		source.createInputStream().buffered(r3.io.DEFAULT_COPY_BUFFER_SIZE).use { istream ->
			sink.createOutputStream().buffered(r3.io.DEFAULT_COPY_BUFFER_SIZE).use { ostream ->
				EncryptedSequence.createSequence(pass).use { seq ->
					EncryptedContinuousInputStream(seq, istream, autoCloseSeq = false).use { eistream ->
						eistream.copyTo(ostream, r3.io.DEFAULT_COPY_BUFFER_SIZE)
					}
				}
			}
		}
	}
}

fun Source.encrypt(pass: Password256, sink: Sink) {
	Encrypt.encrypt(pass, this, sink)
}

fun Source.decrypt(pass: Password256, name: String, type: String, created: Long): Content {
	return EncryptContent(pass, this, name, type, created)
}

fun Source.decrypt(pass: Password256, meta: ContentMeta): Content {
	return EncryptContent(pass, this, meta)
}

open class EncryptSource(val pass: Password256, val source: Source) : Source {
	override fun createInputStream(): InputStream {
		val raw = source.createInputStream()
		return try {
			EncryptedContinuousInputStream(pass, raw)
		} catch (t: Throwable) {
			try {
				raw.close()
			} catch (_: Throwable) {
			}
			throw t
		}
	}

	override val length: Long
		get() = source.length
}

class EncryptContent(
	pass: Password256,
	source: Source,
	override val path: String,
	override val ext: String,
	override val lastModified: Long
) : Content, EncryptSource(pass, source) {
	constructor(pass: Password256, source: Source, meta: ContentMeta) : this(
		pass,
		source,
		meta.name,
		meta.type,
		meta.created
	)
}
