package r3.http

import org.nanohttpd.protocols.http.IHTTPSession
import org.nanohttpd.protocols.http.NanoHTTPD
import org.nanohttpd.protocols.http.response.Response
import org.nanohttpd.protocols.http.response.Response.newFixedLengthResponse
import org.nanohttpd.protocols.http.response.Status
import org.nanohttpd.protocols.websocket.NanoWSD
import org.nanohttpd.protocols.websocket.NanoWSD.WebSocketFrame
import r3.content.BinaryContent
import r3.content.Content
import r3.content.FileContent
import r3.content.JsonContent
import r3.io.*
import r3.org.json.JSONArray
import r3.org.json.JSONObject
import r3.source.readString
import r3.util.srnd
import java.io.File
import java.io.IOException
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Filter
import java.util.logging.Logger
import kotlin.concurrent.thread

interface WebSocketClient {
	val id: String
	val path: String
	val header: JSONObject
	val isOpen: Boolean
	fun sendAsync(message: String): Boolean
	fun closeSession(reason: String = "")
}

interface WebSocketListener {
	fun accepts(path: String): Boolean
	fun onOpen(client: WebSocketClient) {}
	fun onMessage(client: WebSocketClient, text: String) {}
	fun onClose(client: WebSocketClient) {}
}

fun interface ContentHandler {
	fun handle(header: JSONObject, content: Content?): Content?
	fun onResponse(header: JSONObject, response: Response) {}
}

fun toHeader(request: IHTTPSession): JSONObject {
	val json = JSONObject()
	val param = JSONObject()
	for ((key, value) in request.parameters) {
		val v = when (value.size) {
			0 -> ""
			1 -> value[0]
			else -> {
				val arr = JSONArray()
				for (x in value) {
					arr.put(x)
				}
				arr
			}
		}
		json.put(key, v)
		param.put(key, v)
	}
	if (!param.isEmpty) {
		json.put("param", param)
	}
	// Headers override parameters of the same name
	for ((key, value) in request.headers) {
		json.put(key, value)
	}
	for (cookieName in request.cookies) {
		json.put(cookieName, request.cookies.read(cookieName))
	}
	// core keys override parameters and headers
	json.put("path", java.net.URLDecoder.decode(request.uri, "UTF-8"))
	json.put("rawPath", request.uri)
	json.put("remote-ip", request.remoteInetSocketAddress.let { "${it.address}:${it.port}" })
	json.put("method", request.method.toString())
	return json
}

fun extractFilename(contentDisposition: String?): String? {
	if (contentDisposition == null) return null
	// Regex to match filename="value" or filename=value (case-insensitive)
	val regex = """filename\s*=\s*"?([^"\s;]+)"?""".toRegex(RegexOption.IGNORE_CASE)
	val matchResult = regex.find(contentDisposition)

	return matchResult?.groups?.get(1)?.value
}

fun getRandomName(): String {
	val arr = srnd.getByteArray(16)
	return arr.toHexString()
}

class ContentWebSocketHandler(
	handshake: IHTTPSession,
	val webSocketList: MutableList<NanoWSD.WebSocket>,
	val handlers: List<ContentHandler>,
	val handshakeHeader: JSONObject = toHeader(handshake),
	private val listener: WebSocketListener? = null
) : NanoWSD.WebSocket(handshake) {
	private val sendQueue = LinkedBlockingDeque<String>(1024)
	private val closedNotified = AtomicBoolean(false)
	@Volatile
	private var active = false
	@Volatile
	private var sendThread: Thread? = null

	val client: WebSocketClient = object : WebSocketClient {
		override val id: String = UUID.randomUUID().toString()
		override val path: String = handshakeHeader.optString("path", "")
		override val header: JSONObject = handshakeHeader
		override val isOpen: Boolean
			get() = this@ContentWebSocketHandler.isOpen

		override fun sendAsync(message: String): Boolean = enqueueSend(message)

		override fun closeSession(reason: String) {
			try {
				this@ContentWebSocketHandler.close(WebSocketFrame.CloseCode.NormalClosure, reason, false)
			} catch (_: Exception) {
			}
		}
	}

	fun enqueueSend(message: String): Boolean {
		if (!isOpen) return false
		if (sendQueue.offer(message)) return true
		log("WebSocket: outbound queue full, closing slow client ${client.id}")
		try {
			close(WebSocketFrame.CloseCode.InternalServerError, "Client cannot keep up", false)
		} catch (_: Exception) {
		}
		return false
	}

	private fun startSendLoop() {
		active = true
		sendThread = thread(isDaemon = true, name = "WebSocket-Sender-${client.id.take(8)}") {
			try {
				while (active && isOpen) {
					val msg = sendQueue.take()
					send(msg)
				}
			} catch (_: InterruptedException) {
			} catch (_: IOException) {
			} catch (e: Exception) {
				log("WebSocket: send loop error - $e")
			}
		}
	}

	private fun cleanupOnce() {
		active = false
		sendThread?.interrupt()
		if (closedNotified.compareAndSet(false, true)) {
			if (listener != null) {
				try {
					listener.onClose(client)
				} catch (e: Exception) {
					log("WebSocket: listener onClose error - $e")
				}
			} else {
				webSocketList.remove(this)
			}
		}
	}

	override fun onOpen() {
		startSendLoop()
		if (listener != null) {
			try {
				listener.onOpen(client)
			} catch (e: Exception) {
				log("WebSocket: listener onOpen error - $e")
				client.closeSession("Internal listener error")
			}
		} else {
			webSocketList.add(this)
		}
	}

	override fun onClose(
		code: WebSocketFrame.CloseCode,
		reason: String?,
		initiatedByRemote: Boolean
	) {
		cleanupOnce()
	}

	override fun onException(exception: IOException?) {
		log("WebSocket exception $exception")
		cleanupOnce()
	}

	override fun onMessage(frame: WebSocketFrame) {
		try {
			if (!frame.isFin) {
				log("WebSocket: We don't handle partial messages")
				return
			}
			// Content is always expected to be JSON
			if (frame.opCode == WebSocketFrame.OpCode.Binary) {
				log("WebSocket: We don't handle binary content")
				return
			}
			val text = frame.textPayload
			if (listener != null) {
				listener.onMessage(client, text)
				return
			}
			val header = toHeader(this.handshakeRequest)
			header.put("type", "websocket")
			val content = JsonContent(text)
			for (h in handlers) {
				val r = h.handle(header, content)
				if (r != null) {
					if (r.ext == "json") {
						enqueueSend(r.readString())
						return
					} else {
						log("WebSocket: We only handle JSON content")
					}
				}
			}
		} catch (e: Exception) {
			log("WebSocket: onMessage error - $e")
		}
	}

	override fun onPong(pong: WebSocketFrame) {}
}

class WebServer(
	host: String?,
	port: Int,
	val tmpFileDir: File
) : NanoWSD(host, port) {
	private val SIZE_THRESHOLD = 32768
	val handlers = ArrayList<ContentHandler>()
	val webSocketList: MutableList<WebSocket> = Collections.synchronizedList(mutableListOf<WebSocket>())
	val webSocketListeners = CopyOnWriteArrayList<WebSocketListener>()

	fun sendToAllWebSockets(message: String) {
		val snapshot = synchronized(webSocketList) { webSocketList.toList() }
		for (socket in snapshot) {
			if (socket.isOpen) {
				if (socket is ContentWebSocketHandler) {
					socket.enqueueSend(message)
				} else {
					try {
						socket.send(message)
					} catch (e: IOException) {
						log("Failed to send message to WebSocket: $e")
					}
				}
			} else {
				log("WebSocket is closed, removing from list")
				webSocketList.remove(socket)
			}
		}
	}

	override fun openWebSocket(handshake: IHTTPSession): WebSocket {
		val header = toHeader(handshake)
		for (h in handlers) {
			h.handle(header, null)
		}
		val path = header.optString("path", "")
		val listener = webSocketListeners.firstOrNull { it.accepts(path) }
		return ContentWebSocketHandler(handshake, webSocketList, handlers, header, listener)
	}

	companion object {
		init {
			Logger.getLogger(NanoHTTPD::class.java.name).filter = Filter {
				it.message != "Could not send response to the client"
			}
		}
	}

	override fun serve(session: IHTTPSession): Response {
		val header = toHeader(session)
		val response = try {
			super.serve(session)
		} catch (e: HttpException) {
			val res = newFixedLengthResponse(e.status, "text/plain", e.message)
			for ((k, v) in e.headers) {
				res.addHeader(k, v)
			}
			res
		}
		for (h in handlers) {
			try {
				h.onResponse(header, response)
			} catch (e: Exception) {
				log("Error in handler onResponse", e)
			}
		}
		return response
	}

	override fun serveHttp(session: IHTTPSession): Response {
		val contentLength = session.headers["content-length"]?.toLong() ?: 0L
		val contentType = session.headers["content-type"] ?: ".bin"
		val ext = MimeMap.getExtensionForMimeType(contentType)
		val name = getRandomName() + "." + ext
		val content = if (contentLength > 0) {
			val istream = DoNotCloseInputStream(
				BoundedInputStream(
					session.inputStream,
					contentLength
				)
			)
			if (contentLength < SIZE_THRESHOLD) {
				val arr = istream.readAllBytes()
				BinaryContent(arr, session.uri, ext)
			} else {
				val tmpFile = File(tmpFileDir, name)
				tmpFile.createOutputStream().buffered(DEFAULT_COPY_BUFFER_SIZE).use {
					istream.copyTo(it, DEFAULT_COPY_BUFFER_SIZE)
				}
				FileContent(tmpFile)
			}
		} else {
			null
		}
		val header = toHeader(session)
		try {
			for (h in handlers) {
				val responseContent = try {
					h.handle(header, content)
				} catch (e: HttpException) {
					throw e
				} catch (e: Exception) {
					log("handler exception - $e")
					null
				}
				if (responseContent != null) {
					return rangeRequestResponse(session, responseContent)
				}
			}
		} catch (e: HttpException) {
			throw e
		} catch (e: Exception) {
			log("Exception processing request: ${session.uri} - $e")
		} finally {
			if (content is FileContent) {
				content.delete()
			}
		}
		return newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "Not Found")
	}
}