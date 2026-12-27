package r3.graffiti

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import r3.content.Content
import r3.math.EncryptedSequence
import r3.math.PrefetchedEncryptedSequence
import r3.pack.Pack
import r3.pke.Encrypt
import r3.pke.EncryptSource
import r3.pke.Password256
import r3.source.Sink
import r3.source.Source
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

class EncryptSequenceLeakTest {
	private fun activeWorkerThreads(): List<Thread> {
		return Thread.getAllStackTraces().keys.filter { it.name.startsWith("PrefetchedEncryptedSeq-Worker-") && it.isAlive }
	}

	private fun bytesSource(bytes: ByteArray): Source = object : Source {
		override fun createInputStream(): InputStream = ByteArrayInputStream(bytes)
		override val length: Long get() = bytes.size.toLong()
	}

	private fun bytesSink(out: ByteArrayOutputStream): Sink = object : Sink {
		override fun createOutputStream(): OutputStream = object : OutputStream() {
			override fun write(b: Int) = out.write(b)
			override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
		}
	}

	@Test
	fun byteArrayEncryptAndDecryptDoNotSpawnPrefetchWorkers() {
		val pass = Password256.createPassword()
		val payload = ByteArray(20_000) { (it * 31).toByte() }
		val baseline = activeWorkerThreads().size

		repeat(5) {
			val encrypted = Encrypt.encrypt(pass, payload)
			val decrypted = Encrypt.decrypt(pass, encrypted)
			assertArrayEquals(payload, decrypted)
		}

		assertEquals(
			"ByteArray encrypt/decrypt should not spawn PrefetchedEncryptedSeq workers",
			baseline,
			activeWorkerThreads().size
		)
	}

	@Test
	fun streamEncryptDecryptAndEncryptSourceStayWithinBoundedPool() {
		val pass = Password256.createPassword()
		val payload = ByteArray(64_000) { (it * 17 + 3).toByte() }

		repeat(10) {
			val encryptedBuf = ByteArrayOutputStream()
			Encrypt.encrypt(pass, bytesSource(payload), bytesSink(encryptedBuf))
			val encryptedBytes = encryptedBuf.toByteArray()

			val decryptedBuf = ByteArrayOutputStream()
			Encrypt.decrypt(pass, bytesSource(encryptedBytes), bytesSink(decryptedBuf))
			assertArrayEquals(payload, decryptedBuf.toByteArray())

			val streamedDecrypted = EncryptSource(pass, bytesSource(encryptedBytes)).createInputStream().use {
				it.readBytes()
			}
			assertArrayEquals(payload, streamedDecrypted)
		}

		val count = activeWorkerThreads().size
		assertTrue(
			"Expected at most ${PrefetchedEncryptedSequence.SHARED_POOL_MAX_THREADS} shared workers, found $count",
			count <= PrefetchedEncryptedSequence.SHARED_POOL_MAX_THREADS
		)
	}

	@Test
	fun unclosedPrefetchedSequencesDoNotGrowThreads() {
		val pass = Password256.createPassword()
		val reference = EncryptedSequence(pass).getBlock(0).copyOf()
		val held = ArrayList<PrefetchedEncryptedSequence>()

		repeat(40) {
			val seq = PrefetchedEncryptedSequence(pass)
			assertArrayEquals(reference, seq.getBlock(0))
			held.add(seq)
		}

		val count = activeWorkerThreads().size
		assertTrue(
			"Expected at most ${PrefetchedEncryptedSequence.SHARED_POOL_MAX_THREADS} shared workers even with 40 unclosed instances, found $count",
			count <= PrefetchedEncryptedSequence.SHARED_POOL_MAX_THREADS
		)

		held.forEach { it.close() }
	}

	@Test
	fun prefetchedMatchesSingleThreadedAcrossSeeks() {
		val pass = Password256.createPassword()
		val positions = listOf(0L, 1L, 40L, 5L, 100L, 3L, 0L, 39L, 41L)

		EncryptedSequence(pass).use { single ->
			PrefetchedEncryptedSequence(pass, prefetchBlocks = 8, numThreads = 2).use { prefetched ->
				for (block in positions) {
					val expected = single.getBlock(block).copyOf()
					val actual = prefetched.getBlock(block)
					assertArrayEquals("Mismatch at block $block", expected, actual)
				}
			}
		}
	}

	@Test(expected = IllegalStateException::class)
	fun closedPrefetchedSequenceThrowsOnNewBlock() {
		val pass = Password256.createPassword()
		val seq = PrefetchedEncryptedSequence(pass)
		seq.getBlock(0)
		seq.close()
		seq.getBlock(100)
	}

	@Test
	fun encryptSourceClosesRawStreamOnClose() {
		var rawClosed = false
		val source = object : Source {
			override fun createInputStream(): InputStream = object : ByteArrayInputStream(ByteArray(0)) {
				override fun close() {
					rawClosed = true
					super.close()
				}
			}

			override val length: Long get() = 0L
		}
		val pass = Password256.createPassword()
		EncryptSource(pass, source).createInputStream().use {
			assertEquals(-1, it.read())
		}
		assertTrue(rawClosed)
	}

	@Test
	fun packHolderClosesPreviousPackOnReplaceAndNull() {
		class CloseCountingPack : Pack, AutoCloseable {
			var closeCount = 0
			override fun iterator(): Iterator<Content> = emptyList<Content>().iterator()
			override fun close() {
				closeCount++
			}
		}

		val first = CloseCountingPack()
		val second = CloseCountingPack()

		PackHolder.currentPack = null
		PackHolder.currentPack = first
		assertEquals(0, first.closeCount)

		// Reassigning the same instance must not close it.
		PackHolder.currentPack = first
		assertEquals(0, first.closeCount)

		// Replacing closes the previous pack.
		PackHolder.currentPack = second
		assertEquals(1, first.closeCount)
		assertEquals(0, second.closeCount)

		// Setting null closes the active pack.
		PackHolder.currentPack = null
		assertEquals(1, second.closeCount)
		assertFalse(first === second)
	}
}
