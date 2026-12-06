package r3.math

import r3.encryption.createCipherKey
import r3.pke.Password256
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

open class EncryptedSequence(val pass: Password256, val m: LMatrix? = null) : AutoCloseable {
	private val cipherKey = createCipherKey(pass)
	private val aesKey = SecretKeySpec(cipherKey.key, "AES")
	// Use AES/ECB/NoPadding to encrypt each 16-byte counter block independently (AES-CTR)
	private val cipher = Cipher.getInstance("AES/ECB/NoPadding").apply {
		init(Cipher.ENCRYPT_MODE, aesKey)
	}

	private val nonceHigh = ByteBuffer.wrap(cipherKey.iv).order(ByteOrder.LITTLE_ENDIAN).getLong(0)
	private val nonceLow = ByteBuffer.wrap(cipherKey.iv).order(ByteOrder.LITTLE_ENDIAN).getLong(8)

	private val blockBuffer = ByteArray(BLOCKSIZE)
	private val blockBb = ByteBuffer.wrap(blockBuffer).order(ByteOrder.LITTLE_ENDIAN)
	private var currentBlock = ByteArray(BLOCKSIZE)
	private var blockNum = -1L

	open fun getBlock(n: Long): ByteArray {
		if (n == blockNum) {
			return currentBlock
		}
		var counter = n * (BLOCKSIZE / 16)
		for (i in 0 until (BLOCKSIZE / 16)) {
			val offset = i * 16
			blockBb.putLong(offset, nonceHigh xor counter)
			blockBb.putLong(offset + 8, nonceLow xor (counter ushr 32))
			counter++
		}
		blockNum = n
		cipher.update(blockBuffer, 0, BLOCKSIZE, currentBlock, 0)
		return currentBlock
	}

	open fun get(pos: Long): Byte {
		val num = pos / BLOCKSIZE
		if (num != blockNum) {
			currentBlock = getBlock(num)
		}
		return currentBlock[(pos % BLOCKSIZE).toInt()]
	}

	open fun xor(b: ByteArray, off: Int, len: Int, streamPos: Long) {
		var curPos = streamPos
		var curOff = off
		var remaining = len
		while (remaining > 0) {
			val bNum = curPos / BLOCKSIZE
			val bOffset = (curPos % BLOCKSIZE).toInt()
			if (bNum != blockNum) {
				currentBlock = getBlock(bNum)
			}
			val toProcess = minOf(remaining, BLOCKSIZE - bOffset)
			for (i in 0 until toProcess) {
				b[curOff + i] = (b[curOff + i].toInt() xor currentBlock[bOffset + i].toInt()).toByte()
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