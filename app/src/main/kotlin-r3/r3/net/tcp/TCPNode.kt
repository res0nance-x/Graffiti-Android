package r3.net.tcp

import r3.io.*
import r3.source.Source
import r3.thread.pthread
import r3.util.srnd
import java.io.*
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicInteger

open class TCPNode protected constructor(
	private val socket: Socket?,
	val blockHandler: BlockHandler,
	open val remoteAddress: InetSocketAddress,
	open val remotePort: Int = remoteAddress.port
) : Closeable {
	constructor(
		socket: Socket,
		blockHandler: BlockHandler = SimpleBlockHandler()
	) : this(
		socket,
		blockHandler,
		socket.remoteSocketAddress as InetSocketAddress,
		(socket.remoteSocketAddress as InetSocketAddress).port
	)

	constructor(
		socket: Socket,
		contentHandler: (TCPNode, ByteArray, ByteArray?) -> Unit
	) : this(socket, SimpleBlockHandler(contentHandler = contentHandler))

	constructor(
		socket: Socket,
		tempDir: File,
		contentHandler: (TCPNode, ByteArray, File?) -> Unit
	) : this(socket, TCPBlockHandler(tempDir, contentHandler = contentHandler))

	private class OutboundEntry(val block: TCPBlock, val isHandshake: Boolean = false)

	private val outDeque = LinkedBlockingDeque<OutboundEntry>(100)
	private val dis = socket?.let { DataInputStream(BufferedInputStream(it.getInputStream(), DEFAULT_COPY_BUFFER_SIZE)) }
	private val dos = socket?.let { DataOutputStream(BufferedOutputStream(it.getOutputStream(), DEFAULT_COPY_BUFFER_SIZE)) }

	protected val txLock = Any()
	private val pendingHandshakeBlocks = AtomicInteger(0)

	@Volatile
	var txCipher: TransportCipher? = null

	@Volatile
	var rxCipher: TransportCipher? = null

	@Volatile
	protected var closeRequested = false

	/** Timestamp when this TCPNode was created. */
	val connectedAtMs: Long = System.currentTimeMillis()

	/** Updated on every received block — used by the application-level ping scheduler. */
	@Volatile
	var lastActivityMs: Long = connectedAtMs
		protected set

	@Volatile
	var lastWriteMs: Long = connectedAtMs
		protected set

	/**
	 * Optional interceptor invoked on readThread when a bridge-reserved block (id <= -2L) arrives.
	 * Bypasses [blockHandler] completely so bridged blocks never create temporary stream files.
	 */
	@Volatile
	var bridgeBlockInterceptor: ((node: TCPNode, block: TCPBlock) -> Unit)? = null

	private val activeSendStreams = AtomicInteger(0)

	val activeSendStreamsCount: Int
		get() = activeSendStreams.get()

	val activeReceiveStreams: Int
		get() = blockHandler.activeStreamsCount(this)

	fun isSending(): Boolean = activeSendStreams.get() > 0

	fun isReceiving(): Boolean = blockHandler.activeStreamsCount(this) > 0

	fun isTransferring(): Boolean = isSending() || isReceiving()

	@Volatile
	var onTransferStateChanged: ((isTransferring: Boolean) -> Unit)? = null

	internal fun notifyTransferState() {
		val transferring = isTransferring()
		try {
			onTransferStateChanged?.invoke(transferring)
		} catch (_: Exception) {}
	}

	/**
	 * Called exactly once when this node closes (remote disconnect, timeout, or explicit close).
	 * Cleared immediately before invocation so it can never fire twice.
	 */
	@Volatile
	var onClose: (() -> Unit)? = null

	init {
		if (socket != null && dis != null && dos != null) {
			try {
				socket.tcpNoDelay = true
				socket.keepAlive = true
			} catch (e: Exception) {
				log("TCPNode: Failed to set socket options: $e")
			}

			pthread {
				try {
					while (!Thread.currentThread().isInterrupted) {
						val rawBlock = TCPBlock.read(dis)
						val cipher = rxCipher
						val block = if (cipher != null) {
							TCPBlock(
								rawBlock.id,
								cipher.decrypt(rawBlock.id, rawBlock.last, rawBlock.data),
								rawBlock.last
							)
						} else {
							rawBlock
						}
						lastActivityMs = System.currentTimeMillis()
						if (block.id <= -2L) {
							bridgeBlockInterceptor?.invoke(this, block)
						} else {
							blockHandler.handle(this, block)
						}
					}
				} catch (e: Throwable) {
					if (!e.isNormalSocketClose(socket)) {
						log("TCPNode readThread: $e for $this")
					}
				} finally {
					this.close()
				}
			}
			pthread {
				try {
					var batchStartTime = System.nanoTime()
					var batchBytes = 0L
					while (!Thread.currentThread().isInterrupted) {
						val entry = outDeque.take()
						val block = entry.block
						// ID can not be -1 normally, so use it as a signal to close
						if (block.id == -1L) {
							dos.flush()
							break
						}
						block.write(dos)
						lastWriteMs = System.currentTimeMillis()
						if (entry.isHandshake) {
							dos.flush()
							pendingHandshakeBlocks.decrementAndGet()
						}
						batchBytes += block.data.size
						if (outDeque.isEmpty() || block.last || batchBytes >= 4 * 1024 * 1024) {
							dos.flush()
							val elapsedMs = (System.nanoTime() - batchStartTime) / 1_000_000
							// Adaptive percentage delay: pause for 15% of transmission time of this 4MB batch.
							// Provides a clean 10-25ms airtime breather for Wi-Fi ACKs and MLO link rebalancing, tracking at ~87% of peak channel speed.
							if (batchBytes >= 1024 * 1024 && elapsedMs > 5) {
								val pauseMs = (elapsedMs * 0.15).toLong().coerceIn(5, 50)
								try {
									Thread.sleep(pauseMs)
								} catch (_: InterruptedException) {
									break
								}
							}
							batchStartTime = System.nanoTime()
							batchBytes = 0L
						}
					}
				} catch (e: Throwable) {
					if (!e.isNormalSocketClose(socket)) {
						log("TCPNode writeThread: $e for $this")
					}
				} finally {
					this.close()
				}
			}
		}
	}

	fun send(header: ByteArray) {
		if (closeRequested) return
		val id = srnd.nextLong() and 0x7fffffffffffffff
		send(TCPBlock(id, header, true))
	}

	fun sendPriority(header: ByteArray) {
		if (closeRequested) return
		val id = srnd.nextLong() and 0x7fffffffffffffff
		sendPriority(TCPBlock(id, header, true))
	}

	fun send(header: ByteArray, file: File) {
		if (closeRequested) return
		FileInputStream(file).buffered(DEFAULT_COPY_BUFFER_SIZE).use {
			send(header, it)
		}
	}

	fun send(header: ByteArray, arr: ByteArray) {
		if (closeRequested) return
		ByteArrayInputStream(arr).use {
			send(header, it)
		}
	}

	fun send(header: ByteArray, writable: Writable) {
		if (closeRequested) return
		send(header, writable.serialize())
	}

	fun send(header: ByteArray, source: Source) {
		if (closeRequested) return
		source.createInputStream().buffered(DEFAULT_COPY_BUFFER_SIZE).use {
			send(header, it)
		}
	}

	fun send(header: ByteArray, istream: InputStream) {
		if (closeRequested) return
		activeSendStreams.incrementAndGet()
		notifyTransferState()
		try {
			val id = srnd.nextLong() and 0x7fffffffffffffff
			val block = TCPBlock(id, header, false)
			send(block)
			val arr = ByteArray(TCPBlock.MAXBLOCKSIZE)
			var read: Int
			var last = false
			while (!last) {
				if (isClosed()) break
				read = istream.readMaxBytes(arr)
				last = read < arr.size
				send(TCPBlock(id, arr.copyOf(read), last))
			}
		} finally {
			activeSendStreams.decrementAndGet()
			notifyTransferState()
		}
	}

	open fun sendPlaintext(header: ByteArray) {
		if (isClosed()) return
		val id = srnd.nextLong() and 0x7fffffffffffffff
		val entry = OutboundEntry(TCPBlock(id, header, true), isHandshake = true)
		synchronized(txLock) {
			if (isClosed()) return
			pendingHandshakeBlocks.incrementAndGet()
			if (!outDeque.offer(entry)) {
				pendingHandshakeBlocks.decrementAndGet()
				log("TCPNode: Failed to enqueue handshake block on $this")
				close()
			}
		}
	}

	open fun sendHandshakeResponseAndEnableTx(header: ByteArray, sendCipher: TransportCipher) {
		if (isClosed()) return
		val id = srnd.nextLong() and 0x7fffffffffffffff
		val entry = OutboundEntry(TCPBlock(id, header, true), isHandshake = true)
		synchronized(txLock) {
			if (isClosed()) return
			pendingHandshakeBlocks.incrementAndGet()
			if (!outDeque.offer(entry)) {
				pendingHandshakeBlocks.decrementAndGet()
				log("TCPNode: Failed to enqueue handshake response on $this")
				close()
				return
			}
			txCipher = sendCipher
		}
	}

	private fun enqueueBlock(block: TCPBlock, priority: Boolean, timeoutMs: Long? = null): Boolean {
		if (isClosed()) return false
		var preparedEntry: OutboundEntry? = null
		synchronized(txLock) {
			if (isClosed()) return false
			val cipher = txCipher
			val wireBlock = if (cipher != null) {
				TCPBlock(block.id, cipher.encrypt(block.id, block.last, block.data), block.last)
			} else {
				block
			}
			val entry = OutboundEntry(wireBlock, isHandshake = false)
			val usePriority = priority && pendingHandshakeBlocks.get() == 0
			val offered = if (usePriority) outDeque.offerFirst(entry) else outDeque.offer(entry)
			if (offered) return true
			preparedEntry = entry
		}
		val entry = preparedEntry!!
		val deadline = timeoutMs?.let { System.currentTimeMillis() + it }
		while (!isClosed()) {
			val wait = if (deadline != null) {
				(deadline - System.currentTimeMillis()).coerceIn(1L, 200L)
			} else 200L
			val usePriority = priority && pendingHandshakeBlocks.get() == 0
			val offered = if (usePriority) {
				outDeque.offerFirst(entry, wait, java.util.concurrent.TimeUnit.MILLISECONDS)
			} else {
				outDeque.offer(entry, wait, java.util.concurrent.TimeUnit.MILLISECONDS)
			}
			if (offered) return true
			if (deadline != null && System.currentTimeMillis() >= deadline) return false
			if (deadline == null && System.currentTimeMillis() - lastWriteMs > 30_000L) {
				log("TCPNode: ${if (priority) "Priority write" else "Write"} queue stalled for >30s on $this, closing connection")
				close()
				return false
			}
		}
		return false
	}

	open fun send(block: TCPBlock) {
		enqueueBlock(block, priority = false)
	}

	open fun sendPriority(block: TCPBlock) {
		enqueueBlock(block, priority = true)
	}

	/**
	 * Bounded-wait offer used by a Bridge when forwarding blocks from one peer to another.
	 * Prevents a slow/stalled recipient from blocking the sender's read thread indefinitely.
	 */
	fun offerBridgeBlock(block: TCPBlock, priority: Boolean, timeoutMs: Long = 5_000L): Boolean {
		return enqueueBlock(block, priority = priority, timeoutMs = timeoutMs)
	}

	open fun forceClose() {
		blockHandler.onNodeClosed(this)
		if (socket != null && dos != null && dis != null) {
			closeAll(dos, dis, socket)
		}
	}

	override fun close() {
		if (closeRequested) return
		closeRequested = true
		val cb = onClose
		onClose = null
		try { cb?.invoke() } catch (_: Exception) { }
		outDeque.clear()
		outDeque.offer(OutboundEntry(TCPBlock(-1, ByteArray(0), true)))
		forceClose()
	}

	open fun isClosed(): Boolean {
		val s = socket ?: return closeRequested
		return closeRequested || s.isClosed || !s.isConnected || s.isInputShutdown || s.isOutputShutdown
	}

	override fun toString(): String {
		return "Node ${remoteAddress.address.hostAddress}:$remotePort"
	}
}
