package r3.net.tcp

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Per-connection AES-256-GCM transport frame cipher with monotonic TX sequence numbers
 * and a 1024-entry sliding anti-replay window on RX.
 *
 * Wire format: `[8-byte big-endian sequence number] || [AES-256-GCM ciphertext + 16-byte tag]`
 * GCM nonce:   `[4 zero bytes] || [8-byte sequence number]`
 * GCM AAD:     `[8-byte blockId] || [1-byte last flag]`
 */
class TransportCipher(key: ByteArray) {
	init {
		require(key.size == 32) { "TransportCipher key must be 32 bytes, got ${key.size}" }
	}

	private val aesKey = SecretKeySpec(key.copyOf(), "AES")
	private val txSeq = AtomicLong(0L)

	private val rxLock = Any()
	private var maxSeq = -1L
	private val bitmap = LongArray(WINDOW_WORDS)

	fun encrypt(blockId: Long, last: Boolean, plaintext: ByteArray): ByteArray {
		val seq = txSeq.getAndIncrement()
		if (seq < 0L) {
			throw IllegalStateException("Transport sequence number overflow")
		}
		val nonce = buildNonce(seq)
		val aad = buildAad(blockId, last)
		val cipher = Cipher.getInstance("AES/GCM/NoPadding")
		cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, nonce))
		cipher.updateAAD(aad)
		val ct = cipher.doFinal(plaintext)
		val out = ByteArray(SEQ_BYTES + ct.size)
		ByteBuffer.wrap(out).putLong(0, seq)
		System.arraycopy(ct, 0, out, SEQ_BYTES, ct.size)
		return out
	}

	fun decrypt(blockId: Long, last: Boolean, payload: ByteArray): ByteArray {
		require(payload.size >= OVERHEAD_BYTES) {
			"Encrypted transport block too short: ${payload.size}"
		}
		val seq = ByteBuffer.wrap(payload, 0, SEQ_BYTES).long
		synchronized(rxLock) {
			if (isReplayOrOutOfWindowLocked(seq)) {
				throw SecurityException("Rejected replayed or out-of-window transport block seq=$seq (max=$maxSeq)")
			}
		}

		val nonce = buildNonce(seq)
		val aad = buildAad(blockId, last)
		val cipher = Cipher.getInstance("AES/GCM/NoPadding")
		cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, nonce))
		cipher.updateAAD(aad)
		val plaintext = cipher.doFinal(payload, SEQ_BYTES, payload.size - SEQ_BYTES)

		synchronized(rxLock) {
			if (!markSeenLocked(seq)) {
				throw SecurityException("Rejected concurrent replay transport block seq=$seq")
			}
		}
		return plaintext
	}

	private fun isReplayOrOutOfWindowLocked(seq: Long): Boolean {
		if (seq < 0L) return true
		if (maxSeq < 0L) return false
		if (seq > maxSeq) return false
		val diff = maxSeq - seq
		if (diff >= WINDOW_SIZE) return true
		val slot = (seq % WINDOW_SIZE).toInt()
		val wordIdx = slot ushr 6
		val bitMask = 1L shl (slot and 63)
		return (bitmap[wordIdx] and bitMask) != 0L
	}

	private fun markSeenLocked(seq: Long): Boolean {
		if (isReplayOrOutOfWindowLocked(seq)) return false
		if (maxSeq < 0L) {
			bitmap.fill(0L)
			maxSeq = seq
		} else if (seq > maxSeq) {
			val advance = seq - maxSeq
			if (advance >= WINDOW_SIZE) {
				bitmap.fill(0L)
			} else {
				var s = maxSeq + 1L
				while (s <= seq) {
					val slot = (s % WINDOW_SIZE).toInt()
					bitmap[slot ushr 6] = bitmap[slot ushr 6] and (1L shl (slot and 63)).inv()
					s++
				}
			}
			maxSeq = seq
		}
		val slot = (seq % WINDOW_SIZE).toInt()
		bitmap[slot ushr 6] = bitmap[slot ushr 6] or (1L shl (slot and 63))
		return true
	}

	private fun buildNonce(seq: Long): ByteArray {
		val nonce = ByteArray(12)
		ByteBuffer.wrap(nonce).putLong(4, seq)
		return nonce
	}

	private fun buildAad(blockId: Long, last: Boolean): ByteArray {
		val aad = ByteArray(9)
		ByteBuffer.wrap(aad).putLong(0, blockId)
		aad[8] = if (last) 1 else 0
		return aad
	}

	companion object {
		private const val SEQ_BYTES = 8
		private const val GCM_TAG_BITS = 128
		const val OVERHEAD_BYTES = SEQ_BYTES + 16
		const val WINDOW_SIZE = 1024L
		private const val WINDOW_WORDS = (WINDOW_SIZE / 64).toInt()
	}
}
