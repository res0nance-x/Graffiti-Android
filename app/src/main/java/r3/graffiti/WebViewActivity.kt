package r3.graffiti

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import kotlin.time.Duration.Companion.milliseconds

class WebViewActivity : ComponentActivity() {
	private var filePathCallback: ValueCallback<Array<Uri>>? = null

	inner class AndroidBridge {
		@JavascriptInterface
		fun download(url: String) {
			download(url, null)
		}

		@JavascriptInterface
		fun download(url: String, filename: String?) {
			runOnUiThread {
				triggerSaveAs(url, filename)
			}
		}

		@JavascriptInterface
		fun downloadBase64(base64: String, filename: String?) {
			runOnUiThread {
				triggerSaveBase64(base64, filename)
			}
		}

		@JavascriptInterface
		fun openUrl(url: String) {
			runOnUiThread {
				val trimmed = url.trim()
				if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
					Toast.makeText(this@WebViewActivity, "Blocked unsupported link scheme", Toast.LENGTH_SHORT).show()
					return@runOnUiThread
				}
				try {
					val intent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
						addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
					}
					startActivity(intent)
				} catch (e: Exception) {
					Toast.makeText(this@WebViewActivity, "Failed to open link: ${e.message}", Toast.LENGTH_SHORT).show()
				}
			}
		}

		@JavascriptInterface
		fun openFile(filePath: String) {
			runOnUiThread {
				try {
					val file = File(filePath).canonicalFile
					val privateGraffitiDir = File(filesDir, "graffiti").canonicalFile
					if (file.toPath().startsWith(privateGraffitiDir.toPath())) {
						Toast.makeText(this@WebViewActivity, "Access denied", Toast.LENGTH_SHORT).show()
						return@runOnUiThread
					}
					if (!file.exists()) {
						Toast.makeText(this@WebViewActivity, "File not found: ${file.name}", Toast.LENGTH_SHORT).show()
						return@runOnUiThread
					}
					val uri = androidx.core.content.FileProvider.getUriForFile(
						this@WebViewActivity,
						"${packageName}.fileprovider",
						file
					)
					val mime = contentResolver.getType(uri) ?: "*/*"
					val intent = Intent(Intent.ACTION_VIEW).apply {
						setDataAndType(uri, mime)
						addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
						addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
					}
					startActivity(Intent.createChooser(intent, "Open with..."))
				} catch (e: Exception) {
					Toast.makeText(this@WebViewActivity, "Failed to open file: ${e.message}", Toast.LENGTH_SHORT).show()
				}
			}
		}

		@JavascriptInterface
		fun stopService() {
			runOnUiThread {
				stopGraffitiService()
			}
		}

		@JavascriptInterface
		fun isBatteryOptimized(): Boolean {
			val powerManager = getSystemService(POWER_SERVICE) as PowerManager
			return !powerManager.isIgnoringBatteryOptimizations(packageName)
		}

		@JavascriptInterface
		fun setMediaPlaying(playing: Boolean) {
			runOnUiThread {
				webView?.setKeepAliveInBackground(playing)
			}
		}

		@JavascriptInterface
		fun openBatterySettings() {
			runOnUiThread {
				val powerManager = getSystemService(POWER_SERVICE) as PowerManager
				val isAlreadyIgnoring = powerManager.isIgnoringBatteryOptimizations(packageName)
				if (!isAlreadyIgnoring) {
					try {
						val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
							data = Uri.fromParts("package", packageName, null)
						}
						startActivity(intent)
						return@runOnUiThread
					} catch (_: Exception) {
					}
				}

				try {
					val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
					startActivity(intent)
				} catch (_: Exception) {
					try {
						val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
							data = Uri.fromParts("package", packageName, null)
						}
						startActivity(intent)
					} catch (e: Exception) {
						Toast.makeText(
							this@WebViewActivity,
							"Unable to open battery settings: ${e.message}",
							Toast.LENGTH_SHORT
						).show()
					}
				}
			}
		}
	}

	private val filePickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
		if (uri != null) {
			filePathCallback?.onReceiveValue(arrayOf(uri))
		} else {
			filePathCallback?.onReceiveValue(null)
		}
		filePathCallback = null
	}
	private val multipleFilePickerLauncher =
		registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
			if (!uris.isNullOrEmpty()) {
				filePathCallback?.onReceiveValue(uris.toTypedArray())
			} else {
				filePathCallback?.onReceiveValue(null)
			}
			filePathCallback = null
		}
	private val permissionLauncher = registerForActivityResult(
		ActivityResultContracts.RequestMultiplePermissions()
	) { _ ->
		// Permissions handled by system, service re-checks
	}
	private var pendingDownloadUrl: String? = null
	private var pendingDownloadBytes: ByteArray? = null
	private val fileSaverLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
		val sourceUrl = pendingDownloadUrl
		val sourceBytes = pendingDownloadBytes
		pendingDownloadUrl = null
		pendingDownloadBytes = null
		if (uri != null) {
			when {
				sourceBytes != null -> writeBytesToUri(sourceBytes, uri)
				sourceUrl != null -> downloadFileToUri(sourceUrl, uri)
			}
		}
	}
	private var customView: View? = null
	private var customViewContainer: BackgroundMediaFrameLayout? = null
	private var customViewCallback: WebChromeClient.CustomViewCallback? = null
	private var webView: BackgroundMediaWebView? = null
	private var loadedServicePort: Int = 0
	private var isActivityPaused: Boolean = false
	private var isWebViewPaused: Boolean = false
	private lateinit var rootLayout: FrameLayout
	private lateinit var loadingLayout: LinearLayout
	private lateinit var entryLayout: LinearLayout
	override fun onCreate(savedInstanceState: Bundle?) {
		enableEdgeToEdge()
		super.onCreate(savedInstanceState)

		if (savedInstanceState == null) {
			SharedFileManager.handleIntent(this, intent)
		} else {
			Log.d("WebViewActivity", "onCreate with savedInstanceState != null; skipping share intent to prevent duplicate processing")
		}
		consumeActivityIntent()

		requestPermissions()
		startGraffitiService()

		setupViews()
		setupBackNavigation()
		waitForServiceAndLoad()
	}

	override fun onResume() {
		super.onResume()
		isActivityPaused = false
		GraffitiService.onScreenVisibilityChanged(true)
		if (isWebViewPaused) {
			webView?.onResume()
			isWebViewPaused = false
		}
		if (GraffitiService.port == 0 && loadingLayout.visibility != View.VISIBLE) {
			entryLayout.visibility = View.VISIBLE
			webView?.visibility = View.GONE
		} else if (loadedServicePort != 0 && GraffitiService.port != 0 && loadedServicePort != GraffitiService.port) {
			loadGraffitiUrl(GraffitiService.port)
		} else {
			webView?.evaluateJavascript(
				"if (typeof updateBatterySettingsUi === 'function') updateBatterySettingsUi();",
				null
			)
		}
	}

	override fun onWindowFocusChanged(hasFocus: Boolean) {
		super.onWindowFocusChanged(hasFocus)
		if (hasFocus) {
			GraffitiService.onScreenVisibilityChanged(true)
		}
	}

	override fun onPause() {
		super.onPause()
		isActivityPaused = true
		GraffitiService.onScreenVisibilityChanged(false)
		if (webView?.keepAliveInBackground == true) {
			if (customView != null) {
				webView?.evaluateJavascript(BackgroundMediaWebView.CAPTURE_AND_RESUME_AFTER_FULLSCREEN_JS, null)
				val cb = customViewCallback
				customViewCallback = null
				cb?.onCustomViewHidden()
			}
		} else {
			webView?.onPause()
			isWebViewPaused = true
		}
	}

	override fun onNewIntent(intent: Intent) {
		super.onNewIntent(intent)
		setIntent(intent)
		val handled = SharedFileManager.handleIntent(this, intent)
		consumeActivityIntent()
		if (handled && GraffitiService.port == 0) {
			promptStartServiceForShare()
		}
	}

	private fun consumeActivityIntent() {
		try {
			intent?.let {
				it.action = null
				it.data = null
				it.clipData = null
				it.removeExtra(Intent.EXTRA_TEXT)
				it.removeExtra(Intent.EXTRA_STREAM)
			}
			setIntent(Intent(this, WebViewActivity::class.java).apply {
				action = Intent.ACTION_MAIN
				addCategory(Intent.CATEGORY_LAUNCHER)
			})
		} catch (e: Exception) {
			Log.w("WebViewActivity", "Failed to reset activity intent: ${e.message}")
		}
	}

	@SuppressLint("SetJavaScriptEnabled")
	private fun setupViews() {
		rootLayout = FrameLayout(this).apply {
			layoutParams = ViewGroup.LayoutParams(
				ViewGroup.LayoutParams.MATCH_PARENT,
				ViewGroup.LayoutParams.MATCH_PARENT
			)
			setBackgroundColor(Color.BLACK)
		}

		ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
			val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
			view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
			insets
		}

		loadingLayout = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER
			layoutParams = FrameLayout.LayoutParams(
				FrameLayout.LayoutParams.MATCH_PARENT,
				FrameLayout.LayoutParams.MATCH_PARENT
			)
			val spinner = ProgressBar(this@WebViewActivity).apply {
				isIndeterminate = true
			}
			val textView = TextView(this@WebViewActivity).apply {
				text = "Starting Graffiti Node..."
				setTextColor(Color.WHITE)
				textSize = 16f
				setPadding(0, 32, 0, 0)
			}

			addView(spinner)
			addView(textView)
		}
		rootLayout.addView(loadingLayout)

		entryLayout = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER
			layoutParams = FrameLayout.LayoutParams(
				FrameLayout.LayoutParams.MATCH_PARENT,
				FrameLayout.LayoutParams.MATCH_PARENT
			)
			visibility = View.GONE
			setPadding(64, 64, 64, 64)
			val titleView = TextView(this@WebViewActivity).apply {
				text = "Graffiti"
				setTextColor(Color.WHITE)
				textSize = 28f
				gravity = Gravity.CENTER
				typeface = android.graphics.Typeface.DEFAULT_BOLD
			}
			val statusView = TextView(this@WebViewActivity).apply {
				text = "Graffiti Service is stopped"
				setTextColor(Color.LTGRAY)
				textSize = 15f
				gravity = Gravity.CENTER
				setPadding(0, 16, 0, 36)
			}
			val startButton = Button(this@WebViewActivity).apply {
				text = "Start Graffiti Service"
				setBackgroundColor(Color.parseColor("#2196F3"))
				setTextColor(Color.WHITE)
				setPadding(48, 24, 48, 24)
				setOnClickListener {
					startServiceAndLoad()
				}
			}

			addView(titleView)
			addView(statusView)
			addView(startButton)
		}
		rootLayout.addView(entryLayout)
		val wv = BackgroundMediaWebView(this).apply {
			layoutParams = FrameLayout.LayoutParams(
				FrameLayout.LayoutParams.MATCH_PARENT,
				FrameLayout.LayoutParams.MATCH_PARENT
			)
			setBackgroundColor(Color.BLACK)
			visibility = View.GONE
			onBackgroundMediaStopped = {
				if (isActivityPaused && !isWebViewPaused) {
					this@WebViewActivity.webView?.onPause()
					isWebViewPaused = true
				}
			}
			settings.apply {
				javaScriptEnabled = true
				domStorageEnabled = true
				loadWithOverviewMode = true
				useWideViewPort = true
				cacheMode = WebSettings.LOAD_NO_CACHE
				mediaPlaybackRequiresUserGesture = false
			}

			clearCache(true)
			addJavascriptInterface(AndroidBridge(), "Android")
			webViewClient = object : WebViewClient() {
				override fun shouldOverrideUrlLoading(
					view: WebView?,
					request: WebResourceRequest?
				): Boolean {
					val url = request?.url?.toString() ?: return true
					return !PackUrlPolicy.isInternalPackUrl(url, GraffitiService.port)
				}

				override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
					super.onPageStarted(view, url, favicon)
					(view as? BackgroundMediaWebView)?.setKeepAliveInBackground(false)
				}

				override fun onPageFinished(view: WebView?, url: String?) {
					super.onPageFinished(view, url)
					view?.evaluateJavascript(BackgroundMediaWebView.buildMediaTrackerJs("Android"), null)
				}
			}
			webChromeClient = object : WebChromeClient() {
				override fun onShowFileChooser(
					webView: WebView?,
					filePathCallback: ValueCallback<Array<Uri>>?,
					fileChooserParams: FileChooserParams?
				): Boolean {
					this@WebViewActivity.filePathCallback?.onReceiveValue(null)
					this@WebViewActivity.filePathCallback = filePathCallback
					if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
						multipleFilePickerLauncher.launch(arrayOf("*/*"))
					} else {
						filePickerLauncher.launch(arrayOf("*/*"))
					}
					return true
				}

				override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
					if (customView != null || view == null) {
						callback?.onCustomViewHidden()
						return
					}
					customView = view
					customViewCallback = callback
					val container = BackgroundMediaFrameLayout(this@WebViewActivity) {
						this@WebViewActivity.webView?.keepAliveInBackground == true
					}.apply {
						setBackgroundColor(Color.BLACK)
						addView(
							view,
							FrameLayout.LayoutParams(
								FrameLayout.LayoutParams.MATCH_PARENT,
								FrameLayout.LayoutParams.MATCH_PARENT
							)
						)
					}
					customViewContainer = container
					val decorView = window.decorView as FrameLayout
					decorView.addView(
						container,
						FrameLayout.LayoutParams(
							FrameLayout.LayoutParams.MATCH_PARENT,
							FrameLayout.LayoutParams.MATCH_PARENT
						)
					)

					this@WebViewActivity.webView?.visibility = View.GONE

					WindowCompat.getInsetsController(window, window.decorView).apply {
						hide(WindowInsetsCompat.Type.systemBars())
						systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
					}
				}

				override fun onHideCustomView() {
					if (customView == null) return
					val decorView = window.decorView as FrameLayout
					customViewContainer?.let { decorView.removeView(it) }
					customViewContainer = null
					customView = null
					val cb = customViewCallback
					customViewCallback = null
					cb?.onCustomViewHidden()

					this@WebViewActivity.webView?.visibility = View.VISIBLE

					WindowCompat.getInsetsController(window, window.decorView).apply {
						show(WindowInsetsCompat.Type.systemBars())
					}
				}
			}
			setDownloadListener { downloadUrl, _, contentDisposition, mimetype, _ ->
				val fileName = extractFilename(contentDisposition)
					?: URLUtil.guessFileName(downloadUrl, contentDisposition, mimetype)
				triggerSaveAs(downloadUrl, fileName)
			}
		}

		this.webView = wv
		rootLayout.addView(wv)
		setContentView(rootLayout)
	}

	private fun setupBackNavigation() {
		onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
			override fun handleOnBackPressed() {
				val wv = webView
				if (customView != null) {
					customViewCallback?.onCustomViewHidden()
				} else if (wv != null && wv.canGoBack()) {
					wv.goBack()
				} else {
					isEnabled = false
					onBackPressedDispatcher.onBackPressed()
				}
			}
		})
	}

	private fun loadGraffitiUrl(port: Int) {
		val key = GraffitiService.getOrRotateStartupKey()
		val url = if (key != null) {
			"http://localhost:$port/$key"
		} else {
			"http://localhost:$port/"
		}
		loadedServicePort = port
		loadingLayout.visibility = View.GONE
		entryLayout.visibility = View.GONE
		webView?.apply {
			visibility = View.VISIBLE
			loadUrl(url)
		}
	}

	private fun waitForServiceAndLoad() {
		lifecycleScope.launch {
			while (GraffitiService.port == 0) {
				delay(100.milliseconds)
			}
			loadGraffitiUrl(GraffitiService.port)
		}
	}

	private fun startServiceAndLoad() {
		entryLayout.visibility = View.GONE
		loadingLayout.visibility = View.VISIBLE
		webView?.visibility = View.GONE
		startGraffitiService()
		waitForServiceAndLoad()
	}

	private fun stopGraffitiService() {
		val intent = Intent(this, GraffitiService::class.java).apply {
			action = GraffitiService.ACTION_STOP_SERVICE
		}
		startService(intent)
		webView?.setKeepAliveInBackground(false)
		loadedServicePort = 0
		loadingLayout.visibility = View.GONE
		webView?.visibility = View.GONE
		webView?.loadUrl("about:blank")
		entryLayout.visibility = View.VISIBLE
	}

	private fun promptStartServiceForShare() {
		AlertDialog.Builder(this)
			.setTitle("Shared Content Received")
			.setMessage("Graffiti received shared content. Would you like to start the Graffiti service to process it?")
			.setPositiveButton("Start Service") { _, _ ->
				startServiceAndLoad()
			}
			.setNegativeButton("Later", null)
			.show()
	}

	private fun requestPermissions() {
		val permissions = mutableListOf<String>()
		permissions.add(Manifest.permission.NEARBY_WIFI_DEVICES)
		permissions.add(Manifest.permission.POST_NOTIFICATIONS)
		if (Build.VERSION.SDK_INT >= 37) { // Android 17
			permissions.add("android.permission.ACCESS_LOCAL_NETWORK")
		}
		val toRequest = permissions.filter {
			ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
		}

		if (toRequest.isNotEmpty()) {
			permissionLauncher.launch(toRequest.toTypedArray())
		}
	}

	private fun startGraffitiService() {
		val intent = Intent(this, GraffitiService::class.java)
		ContextCompat.startForegroundService(this, intent)
	}

	private fun applyAuthAndCookies(connection: HttpURLConnection, url: String) {
		try {
			val host = URL(url).host
			if (host.equals("localhost", ignoreCase = true) || host == "127.0.0.1" || host == "::1") {
				GraffitiService.authToken?.let { token ->
					connection.setRequestProperty("X-Auth-Token", token)
				}
			}
		} catch (_: Exception) {
		}

		try {
			val cookies = CookieManager.getInstance().getCookie(url)
			if (!cookies.isNullOrEmpty()) {
				connection.setRequestProperty("Cookie", cookies)
			}
		} catch (_: Exception) {
		}
	}

	private fun triggerSaveBase64(base64: String, suggestedFileName: String?) {
		val fileName = suggestedFileName?.substringAfterLast('/')?.substringAfterLast('\\')
			?.takeIf { it.isNotBlank() } ?: "download"
		lifecycleScope.launch(Dispatchers.IO) {
			val bytes = try {
				Base64.decode(base64, Base64.DEFAULT)
			} catch (e: IllegalArgumentException) {
				withContext(Dispatchers.Main) {
					Toast.makeText(this@WebViewActivity, "Invalid download data: ${e.message}", Toast.LENGTH_LONG).show()
				}
				return@launch
			}
			withContext(Dispatchers.Main) {
				pendingDownloadUrl = null
				pendingDownloadBytes = bytes
				fileSaverLauncher.launch(fileName)
			}
		}
	}

	private fun triggerSaveAs(url: String, suggestedFileName: String? = null) {
		if (!url.startsWith("http://") && !url.startsWith("https://")) {
			Toast.makeText(this, "Unsupported protocol: ${url.substringBefore(':')}", Toast.LENGTH_SHORT).show()
			return
		}
		if (!suggestedFileName.isNullOrBlank()) {
			pendingDownloadBytes = null
			pendingDownloadUrl = url
			fileSaverLauncher.launch(suggestedFileName)
			return
		}
		lifecycleScope.launch(Dispatchers.IO) {
			try {
				val connection = URL(url).openConnection() as HttpURLConnection
				connection.requestMethod = "HEAD"
				connection.connectTimeout = 3000
				applyAuthAndCookies(connection, url)
				connection.connect()
				val contentType = connection.contentType ?: "*/*"
				val contentDisposition = connection.getHeaderField("Content-Disposition")
				var fileName = extractFilename(contentDisposition)
				if (fileName == null) {
					fileName = URLUtil.guessFileName(url, contentDisposition, contentType)
				}

				withContext(Dispatchers.Main) {
					pendingDownloadBytes = null
					pendingDownloadUrl = url
					fileSaverLauncher.launch(fileName)
				}
			} catch (e: Exception) {
				withContext(Dispatchers.Main) {
					pendingDownloadBytes = null
					pendingDownloadUrl = url
					fileSaverLauncher.launch(URLUtil.guessFileName(url, null, null))
				}
			}
		}
	}

	private fun extractFilename(contentDisposition: String?): String? {
		if (contentDisposition == null) return null
		// 1. Check RFC 5987 / RFC 6266 filename*=UTF-8''...
		val rfcMatch = """filename\*\s*=\s*UTF-8''([^;\s]+)""".toRegex(RegexOption.IGNORE_CASE).find(contentDisposition)
		if (rfcMatch != null) {
			val raw = rfcMatch.groupValues[1]
			return try {
				URLDecoder.decode(raw, "UTF-8")
			} catch (_: Exception) {
				raw
			}
		}
		// 2. Check quoted filename="..."
		val quotedMatch = """filename\s*=\s*"([^"]+)"""".toRegex(RegexOption.IGNORE_CASE).find(contentDisposition)
		if (quotedMatch != null) {
			val raw = quotedMatch.groupValues[1]
			return try {
				URLDecoder.decode(raw, "UTF-8")
			} catch (_: Exception) {
				raw
			}
		}
		// 3. Check unquoted filename=...
		val tokenMatch = """filename\s*=\s*([^;\s]+)""".toRegex(RegexOption.IGNORE_CASE).find(contentDisposition)
		if (tokenMatch != null) {
			val raw = tokenMatch.groupValues[1].trim('"', '\'')
			return try {
				URLDecoder.decode(raw, "UTF-8")
			} catch (_: Exception) {
				raw
			}
		}
		return null
	}

	private fun writeBytesToUri(bytes: ByteArray, destination: Uri) {
		lifecycleScope.launch(Dispatchers.IO) {
			try {
				contentResolver.openOutputStream(destination)?.use { output ->
					output.write(bytes)
				} ?: throw IOException("Cannot open destination stream")
				withContext(Dispatchers.Main) {
					Toast.makeText(this@WebViewActivity, "File saved successfully", Toast.LENGTH_SHORT).show()
				}
			} catch (e: Exception) {
				withContext(Dispatchers.Main) {
					Toast.makeText(this@WebViewActivity, "Failed to save file: ${e.message}", Toast.LENGTH_LONG).show()
				}
			}
		}
	}

	private fun downloadFileToUri(url: String, destination: Uri) {
		lifecycleScope.launch(Dispatchers.IO) {
			try {
				val connection = URL(url).openConnection() as HttpURLConnection
				connection.connectTimeout = 5000
				applyAuthAndCookies(connection, url)
				connection.connect()

				if (connection.responseCode == HttpURLConnection.HTTP_OK) {
					contentResolver.openOutputStream(destination)?.use { output ->
						connection.inputStream.use { input ->
							input.copyTo(output, r3.io.DEFAULT_COPY_BUFFER_SIZE)
						}
					}
					withContext(Dispatchers.Main) {
						Toast.makeText(this@WebViewActivity, "File saved successfully", Toast.LENGTH_SHORT).show()
					}
				} else {
					throw Exception("Server returned code ${connection.responseCode}")
				}
			} catch (e: Exception) {
				withContext(Dispatchers.Main) {
					Toast.makeText(this@WebViewActivity, "Failed to save file: ${e.message}", Toast.LENGTH_LONG).show()
				}
			}
		}
	}

	override fun onDestroy() {
		super.onDestroy()
		webView?.apply {
			setKeepAliveInBackground(false)
			stopLoading()
			loadUrl("about:blank")
			onPause()
			removeAllViews()
			destroy()
		}
		webView = null
	}
}
