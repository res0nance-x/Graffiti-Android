package r3.graffiti

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import r3.content.BinaryContent
import r3.content.Content
import r3.http.AuthorizationHandler
import r3.http.ContentHandler
import r3.http.HandlerFactory
import r3.http.WebServer
import r3.key.Key128
import r3.org.json.JSONObject
import r3.pack.Pack
import org.nanohttpd.protocols.http.response.Response
import java.io.File
import kotlin.concurrent.thread

object PackHolder {
	@Volatile
	var currentPack: Pack? = null
		set(value) {
			val previous = synchronized(this) {
				val old = field
				field = value
				old
			}
			if (previous !== value && previous is AutoCloseable) {
				try {
					previous.close()
				} catch (_: Exception) {
				}
			}
		}
	var currentPackName: String = "Pack Viewer"

	@Volatile
	var listeningPort: Int = 0

	@Volatile
	var onServiceStopped: (() -> Unit)? = null
}

class PackMediaPlaybackService : Service() {
	private var webServer: WebServer? = null

	companion object {
		private const val CHANNEL_ID = "pack_media_playback_channel"
		private const val NOTIFICATION_ID = 2
		const val ACTION_STOP = "r3.graffiti.ACTION_STOP_PACK_SERVICE"
		const val EXTRA_RESUME_ONLY = "r3.graffiti.EXTRA_RESUME_ONLY"
		const val PACK_VIEWER_PATH = "/__pack_viewer__"
		const val PACK_VIEWER_INFO_PATH = "/__pack_viewer_info__"
		private const val PACK_VIEWER_CSP =
			"default-src 'self' data: blob: 'unsafe-inline' 'unsafe-eval'; img-src 'self' data: blob:; media-src 'self' data: blob:; connect-src 'self'; font-src 'self' data:; object-src 'none'; base-uri 'self';"

		@Volatile
		var startupKey: Key128? = null
			private set

		@Volatile
		private var authHandler: AuthorizationHandler? = null

		fun getOrRotateStartupKey(): Key128? {
			return authHandler?.rotateStartupKey()?.also { startupKey = it } ?: startupKey
		}
	}

	override fun onBind(intent: Intent?): IBinder? = null
	override fun onCreate() {
		super.onCreate()
		createNotificationChannel()
	}

	override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
		val action = intent?.action
		if (action == ACTION_STOP) {
			stopSelf()
			return START_NOT_STICKY
		}
		val pack = PackHolder.currentPack
		if (pack != null) {
			val notification = createNotification()
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
				startForeground(
					NOTIFICATION_ID,
					notification,
					ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
				)
			} else {
				startForeground(NOTIFICATION_ID, notification)
			}
			thread(name = "PackWebServerStart", isDaemon = true) {
				try {
					startWebServer(pack)
				} catch (_: Exception) {
				}
			}
		} else {
			stopSelf()
		}

		return START_STICKY
	}

	override fun onTaskRemoved(rootIntent: Intent?) {
		super.onTaskRemoved(rootIntent)
		stopSelf()
	}

	private fun loadViewerHtmlContent(): BinaryContent? {
		return try {
			val bytes = assets.open("playlist/index.html").use { it.readBytes() }
			BinaryContent(bytes, "index.html", "html")
		} catch (_: Exception) {
			try {
				val bytes = assets.open("index.html").use { it.readBytes() }
				BinaryContent(bytes, "index.html", "html")
			} catch (_: Exception) {
				null
			}
		}
	}

	private fun startWebServer(pack: Pack) {
		try {
			webServer?.stop()
		} catch (_: Exception) {
		}
		val tmpDir = File(cacheDir, "pack_server_tmp")
		if (!tmpDir.exists()) {
			tmpDir.mkdirs()
		}
		val ws = WebServer("localhost", 0, tmpDir)
		val key = Key128.randomKey()
		val auth = AuthorizationHandler(
			initialStartupKey = key,
			cookieName = "graffiti_pack_token",
			redirectTo = PACK_VIEWER_PATH
		)
		authHandler = auth
		startupKey = key
		ws.handlers.add(HandlerFactory.createHostOriginHandler())
		ws.handlers.add(auth)
		ws.handlers.add(HandlerFactory.createLogRouter(errorsOnly = true))
		ws.handlers.add(object : ContentHandler {
			override fun handle(header: JSONObject, content: Content?): Content? {
				val path = header.optString("path", "")
				return when (path) {
					PACK_VIEWER_PATH -> loadViewerHtmlContent()
					PACK_VIEWER_INFO_PATH -> {
						val info = JSONObject().put("name", PackHolder.currentPackName)
						BinaryContent(info.toString().toByteArray(Charsets.UTF_8), "pack_info.json", "json")
					}
					else -> null
				}
			}

			override fun onResponse(header: JSONObject, response: Response) {
				val path = header.optString("path", "")
				val mime = response.mimeType ?: ""
				if (path == PACK_VIEWER_PATH ||
					path == "/" ||
					path.endsWith(".html", ignoreCase = true) ||
					path.endsWith(".htm", ignoreCase = true) ||
					mime.contains("text/html", ignoreCase = true)
				) {
					response.addHeader("Content-Security-Policy", PACK_VIEWER_CSP)
				}
			}
		})
		ws.handlers.add(HandlerFactory.createWelcomeHandler())
		ws.handlers.add(HandlerFactory.createPackHandler(pack, loose = true))
		ws.handlers.add(ContentHandler { header, _ ->
			val path = header.optString("path", "/")
			if (path == "/" || path == "/index.html") {
				loadViewerHtmlContent()
			} else null
		})

		ws.start(0, false)
		webServer = ws
		PackHolder.listeningPort = ws.listeningPort
	}

	private fun createNotificationChannel() {
		val serviceChannel = NotificationChannel(
			CHANNEL_ID,
			"Pack Media Playback Channel",
			NotificationManager.IMPORTANCE_LOW
		)
		val manager = getSystemService(NotificationManager::class.java)
		manager.createNotificationChannel(serviceChannel)
	}

	private fun createNotification(): Notification {
		val stopIntent = Intent(this, PackMediaPlaybackService::class.java).apply {
			action = ACTION_STOP
		}
		val stopPendingIntent = PendingIntent.getService(
			this,
			0,
			stopIntent,
			PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
		)
		val resumeIntent = Intent(this, PackViewActivity::class.java).apply {
			addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
			putExtra(EXTRA_RESUME_ONLY, true)
		}
		val resumePendingIntent = PendingIntent.getActivity(
			this,
			1,
			resumeIntent,
			PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
		)
		val packName = PackHolder.currentPackName

		return NotificationCompat.Builder(this, CHANNEL_ID)
			.setContentTitle("Pack Viewer: $packName")
			.setContentText("Serving pack media content...")
			.setSmallIcon(android.R.drawable.ic_media_play)
			.setContentIntent(resumePendingIntent)
			.setPriority(NotificationCompat.PRIORITY_LOW)
			.setOngoing(true)
			.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPendingIntent)
			.build()
	}

	override fun onDestroy() {
		super.onDestroy()
		try {
			webServer?.stop()
		} catch (_: Exception) {
		}
		webServer = null
		PackHolder.currentPack = null
		PackHolder.listeningPort = 0
		authHandler = null
		startupKey = null
		PackHolder.onServiceStopped?.invoke()
	}
}
