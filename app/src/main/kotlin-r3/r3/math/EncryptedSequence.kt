package r3.math

import r3.encryption.createCipherKey
import r3.pke.Password256
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

open class EncryptedSequence(val pass: Password256, val m: LMatrix? = null) : AutoCloseable {
	protected val cipherKey = createCipherKey(pass)
	protected val nonceHigh = ByteBuffer.wrap(cipherKey.iv).order(ByteOrder.LITTLE_ENDIAN).getLong(0)
	protected val nonceLow = ByteBuffer.wrap(cipherKey.iv).order(ByteOrder.LITTLE_ENDIAN).getLong(8)

	// Lazily initialized so subclasses like PrefetchedEncryptedSequence do not allocate unused Cipher/buffers.
	private val cipher by lazy(LazyThreadSafetyMode.NONE) {
		val aesKey = SecretKeySpec(cipherKey.key, "AES")
		// Use AES/ECB/NoPadding to encrypt each 16-byte counter block independently (AES-CTR)
		Cipher.getInstance("AES/ECB/NoPadding").apply {
			init(Cipher.ENCRYPT_MODE, aesKey)
		}
	}

	private val blockBuffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(BLOCKSIZE) }
	private val blockBb by lazy(LazyThreadSafetyMode.NONE) {
		ByteBuffer.wrap(blockBuffer).order(ByteOrder.LITTLE_ENDIAN)
	}
	private var currentBlock: ByteArray? = null
	private var blockNum = -1L

	open fun getBlock(n: Long): ByteArray {
		val existing = currentBlock
		if (n == blockNum && existing != null) {
			return existing
		}
		val out = existing ?: ByteArray(BLOCKSIZE).also { currentBlock = it }
		var counter = n * (BLOCKSIZE / 16)
		for (i in 0 until (BLOCKSIZE / 16)) {
			val offset = i * 16
			blockBb.putLong(offset, nonceHigh xor counter)
			blockBb.putLong(offset + 8, nonceLow xor (counter ushr 32))
			counter++
		}
		blockNum = n
		cipher.update(blockBuffer, 0, BLOCKSIZE, out, 0)
		return out
	}

	open fun get(pos: Long): Byte {
		val num = pos / BLOCKSIZE
		val block = getBlock(num)
		return block[(pos % BLOCKSIZE).toInt()]
	}

	open fun xor(b: ByteArray, off: Int, len: Int, streamPos: Long) {
		var curPos = streamPos
		var curOff = off
		var remaining = len
		while (remaining > 0) {
			val bNum = curPos / BLOCKSIZE
			val bOffset = (curPos % BLOCKSIZE).toInt()
			val block = getBlock(bNum)
			val toProcess = minOf(remaining, BLOCKSIZE - bOffset)
			for (i in 0 until toProcess) {
				b[curOff + i] = (b[curOff + i].toInt() xor block[bOffset + i].toInt()).toByte()
			}
			curPos += toProcess
			curOff += toProcess
			remaining -= toProcess
		}
	}

	override fun close() {}

	companion object {
		const val BLOCKSIZE = 4096
		fun createSequence(pass: Password256): EncryptedSequence {
			return PrefetchedEncryptedSequence(pass)
		}
	}
}