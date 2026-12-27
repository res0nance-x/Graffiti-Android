package r3.math

import r3.pke.Password256
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock

/**
 * A multi-threaded, lookahead prefetching implementation of [EncryptedSequence].
 *
 * Precomputes keystream blocks in advance on a shared bounded daemon thread pool using a
 * circular ring buffer, pipelining AES keystream generation concurrently with consumer I/O
 * without leaking per-instance threads.
 */
class PrefetchedEncryptedSequence(
	pass: Password256,
	val prefetchBlocks: Int = DEFAULT_PREFETCH_BLOCKS,
	val numThreads: Int = DEFAULT_NUM_THREADS,
	m: LMatrix? = null
) : EncryptedSequence(pass, m) {

	init {
		require(prefetchBlocks >= 1) { "prefetchBlocks must be at least 1, but was $prefetchBlocks" }
		require(numThreads >= 1) { "numThreads must be at least 1, but was $numThreads" }
	}

	private val aesKey = SecretKeySpec(cipherKey.key, "AES")

	private class Slot {
		val buffer = ByteArray(BLOCKSIZE)
		var blockNum = -1L
		var state = STATE_EMPTY
	}

	private val slots = Array(prefetchBlocks) { Slot() }

	private val lock = ReentrantLock()
	private val hasData = lock.newCondition()

	private var head = 0L
	private var tail = 0L
	private var inFlight = 0
	private var generation = 0L
	private var closed = false
	private var failure: Throwable? = null

	private var activeBlock: ByteArray? = null
	private var activeBlockNum = -1L

	init {
		lock.withLock {
			scheduleLocked()
		}
	}

	private class WorkerState {
		private var lastKeyRef: WeakReference<SecretKeySpec>? = null
		private val cipher: Cipher = Cipher.getInstance("AES/ECB/NoPadding")
		private val blockBuffer = ByteArray(BLOCKSIZE)
		private val blockBb: ByteBuffer = ByteBuffer.wrap(blockBuffer).order(ByteOrder.LITTLE_ENDIAN)
		val outBuffer = ByteArray(BLOCKSIZE)

		fun computeBlock(n: Long, key: SecretKeySpec, nonceHigh: Long, nonceLow: Long): ByteArray {
			if (lastKeyRef?.get() !== key) {
				cipher.init(Cipher.ENCRYPT_MODE, key)
				lastKeyRef = WeakReference(key)
			}
			var counter = n * (BLOCKSIZE / 16)
			for (i in 0 until (BLOCKSIZE / 16)) {
				val offset = i * 16
				blockBb.putLong(offset, nonceHigh xor counter)
				blockBb.putLong(offset + 8, nonceLow xor (counter ushr 32))
				counter++
			}
			cipher.update(blockBuffer, 0, BLOCKSIZE, outBuffer, 0)
			return outBuffer
		}
	}

	private fun scheduleLocked() {
		while (!closed && failure == null && inFlight < numThreads && tail < head + prefetchBlocks) {
			val targetBlock = tail++
			val slotIndex = (targetBlock % prefetchBlocks).toInt()
			val slot = slots[slotIndex]
			val taskGen = generation
			slot.blockNum = targetBlock
			slot.state = STATE_RESERVED
			inFlight++
			try {
				SHARED_EXECUTOR.execute {
					runComputeTask(targetBlock, slotIndex, taskGen)
				}
			} catch (t: Throwable) {
				inFlight--
				slot.blockNum = -1L
				slot.state = STATE_EMPTY
				failure = t
				hasData.signalAll()
				break
			}
		}
	}

	private fun runComputeTask(targetBlock: Long, slotIndex: Int, taskGen: Long) {
		var computed: ByteArray? = null
		var error: Throwable? = null
		try {
			val shouldRun = lock.withLock {
				!closed && failure == null && generation == taskGen &&
					slots[slotIndex].blockNum == targetBlock &&
					slots[slotIndex].state == STATE_RESERVED
			}
			if (shouldRun) {
				val worker = workerLocal.get() ?: WorkerState().also { workerLocal.set(it) }
				computed = worker.computeBlock(targetBlock, aesKey, nonceHigh, nonceLow)
			}
		} catch (t: Throwable) {
			error = t
		}

		lock.withLock {
			inFlight--
			if (error != null && !closed && failure == null) {
				failure = error
				hasData.signalAll()
			} else if (computed != null && !closed && generation == taskGen) {
				val slot = slots[slotIndex]
				if (slot.blockNum == targetBlock && slot.state == STATE_RESERVED) {
					System.arraycopy(computed, 0, slot.buffer, 0, BLOCKSIZE)
					slot.state = STATE_READY
					hasData.signalAll()
				}
			}
			scheduleLocked()
		}
	}

	private fun resetWindowLocked(startBlock: Long) {
		generation++
		for (slot in slots) {
			slot.state = STATE_EMPTY
			slot.blockNum = -1L
		}
		head = startBlock
		tail = startBlock
	}

	override fun getBlock(n: Long): ByteArray {
		val currentActive = activeBlock
		if (n == activeBlockNum && currentActive != null) {
			return currentActive
		}

		val relNum = activeBlockNum
		activeBlockNum = -1L
		activeBlock = null

		val slotIndex = (n % prefetchBlocks).toInt()
		lock.withLock {
			if (relNum != -1L) {
				val relIndex = (relNum % prefetchBlocks).toInt()
				if (slots[relIndex].blockNum == relNum) {
					slots[relIndex].state = STATE_EMPTY
					slots[relIndex].blockNum = -1L
				}
				if (head <= relNum) {
					head = relNum + 1
				}
			}

			if (n < head || n >= head + prefetchBlocks) {
				// Seek / jump detected: reset prefetch window starting at n
				resetWindowLocked(n)
			}

			scheduleLocked()

			while (!closed && failure == null && (slots[slotIndex].blockNum != n || slots[slotIndex].state != STATE_READY)) {
				try {
					hasData.await()
				} catch (e: InterruptedException) {
					throw RuntimeException("Interrupted waiting for encrypted block $n", e)
				}
			}
			failure?.let { throw RuntimeException("PrefetchedEncryptedSequence worker failed", it) }
			if (closed) {
				throw IllegalStateException("PrefetchedEncryptedSequence is closed")
			}

			activeBlockNum = n
			val buf = slots[slotIndex].buffer
			activeBlock = buf
			return buf
		}
	}

	override fun get(pos: Long): Byte {
		val num = pos / BLOCKSIZE
		val block = getBlock(num)
		return block[(pos % BLOCKSIZE).toInt()]
	}

	override fun xor(b: ByteArray, off: Int, len: Int, streamPos: Long) {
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

	override fun close() {
		lock.withLock {
			if (!closed) {
				closed = true
				generation++
				hasData.signalAll()
			}
		}
	}

	companion object {
		const val DEFAULT_PREFETCH_BLOCKS = 32
		const val DEFAULT_NUM_THREADS = 2

		private const val STATE_EMPTY = 0
		private const val STATE_RESERVED = 1
		private const val STATE_READY = 2

		private const val MAX_SHARED_THREADS = 4
		private const val MIN_SHARED_THREADS = 2

		val SHARED_POOL_MAX_THREADS: Int =
			Runtime.getRuntime().availableProcessors().coerceIn(MIN_SHARED_THREADS, MAX_SHARED_THREADS)

		private val nextWorkerId = AtomicInteger(0)
		private val workerLocal = ThreadLocal<WorkerState>()

		private val SHARED_EXECUTOR: ThreadPoolExecutor = ThreadPoolExecutor(
			SHARED_POOL_MAX_THREADS,
			SHARED_POOL_MAX_THREADS,
			30L,
			TimeUnit.SECONDS,
			LinkedBlockingQueue(),
			ThreadFactory { runnable ->
				Thread(runnable, "PrefetchedEncryptedSeq-Worker-${nextWorkerId.getAndIncrement()}").apply {
					isDaemon = true
				}
			}
		).apply {
			allowCoreThreadTimeOut(true)
		}
	}
}
