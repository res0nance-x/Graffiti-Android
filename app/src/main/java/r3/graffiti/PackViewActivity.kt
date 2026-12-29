package r3.graffiti

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.ContextMenu
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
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
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import r3.org.json.JSONObject
import r3.pack.BinaryPack
import r3.pack.EncryptedPack
import r3.pack.MhtmlPack
import r3.pack.Pack
import r3.pack.ZipPack
import r3.source.FileSource
import r3.source.Source
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import kotlin.time.Duration.Companion.milliseconds

class PackViewActivity : ComponentActivity() {
	companion object {
		private const val PACK_MEDIA_BRIDGE_NAME = "__GraffitiPackMedia"
	}

	private inner class PackMediaBridge {
		@JavascriptInterface
		fun setMediaPlaying(playing: Boolean) {
			runOnUiThread {
				if (::webView.isInitialized) {
					webView.setKeepAliveInBackground(playing)
				}
			}
		}
	}

	private var intentUri: Uri? = null
	private var intentFilePath: String? = null
	private lateinit var rootLayout: FrameLayout
	private lateinit var loadingLayout: LinearLayout
	private lateinit var errorLayout: LinearLayout
	private lateinit var errorTextView: TextView
	private lateinit var webView: BackgroundMediaWebView
	private var customView: View? = null
	private var customViewCallback: WebChromeClient.CustomViewCallback? = null
	private var customViewContainer: BackgroundMediaFrameLayout? = null
	private var lastBlockedToastMs: Long = 0L
	private val isDarkMode = isGraffitiDarkTheme()
	private var pendingDownloadUrl: String? = null
	private val fileSaverLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
		val sourceUrl = pendingDownloadUrl
		pendingDownloadUrl = null
		if (uri != null && sourceUrl != null) {
			downloadFileToUri(sourceUrl, uri)
		}
	}
	override fun onCreate(savedInstanceState: Bundle?) {
		enableEdgeToEdge()
		super.onCreate(savedInstanceState)

		PackHolder.onServiceStopped = {
			runOnUiThread {
				if (!isFinishing && !isDestroyed) {
					finish()
				}
			}
		}

		handleIntent(intent)
		setupViews()
		setupBackNavigation()
		initiatePackLoad()
	}

	override fun onPause() {
		super.onPause()
		if (::webView.isInitialized) {
			if (customView != null && webView.keepAliveInBackground) {
				webView.evaluateJavascript(BackgroundMediaWebView.CAPTURE_AND_RESUME_AFTER_FULLSCREEN_JS, null)
				val cb = customViewCallback
				customViewCallback = null
				cb?.onCustomViewHidden()
			}
			webView.evaluateJavascript(
				"if (typeof onHostPause === 'function') onHostPause();",
				null
			)
		}
	}

	override fun onNewIntent(intent: Intent) {
		super.onNewIntent(intent)
		setIntent(intent)
		if (intent.getBooleanExtra(PackMediaPlaybackService.EXTRA_RESUME_ONLY, false) &&
			::webView.isInitialized &&
			webView.visibility == View.VISIBLE
		) {
			return
		}
		handleIntent(intent)
		initiatePackLoad()
	}

	private fun handleIntent(intent: Intent?) {
		if (intent == null) return
		val path = intent.getStringExtra("packPath")
		if (!path.isNullOrEmpty()) {
			intentFilePath = path
			intentUri = null
			return
		}

		if (intent.action == Intent.ACTION_VIEW || intent.data != null) {
			val uri = intent.data
			if (uri != null) {
				if (uri.scheme == "file") {
					intentFilePath = uri.path
					intentUri = null
				} else {
					intentUri = uri
					intentFilePath = null
				}
			}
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
			val spinner = ProgressBar(this@PackViewActivity).apply {
				isIndeterminate = true
			}
			val textView = TextView(this@PackViewActivity).apply {
				text = "Opening Pack..."
				setTextColor(Color.WHITE)
				textSize = 16f
				setPadding(0, 32, 0, 0)
			}

			addView(spinner)
			addView(textView)
		}
		rootLayout.addView(loadingLayout)

		errorLayout = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER
			visibility = View.GONE
			layoutParams = FrameLayout.LayoutParams(
				FrameLayout.LayoutParams.MATCH_PARENT,
				FrameLayout.LayoutParams.MATCH_PARENT
			)

			errorTextView = TextView(this@PackViewActivity).apply {
				setTextColor(Color.RED)
				textSize = 16f
				gravity = Gravity.CENTER
				setPadding(32, 0, 32, 32)
			}
			val closeButton = Button(this@PackViewActivity).apply {
				text = "Close"
				setOnClickListener {
					stopPlaybackService()
					finish()
				}
			}

			addView(errorTextView)
			addView(closeButton)
		}
		rootLayout.addView(errorLayout)

		webView = BackgroundMediaWebView(this).apply {
			layoutParams = FrameLayout.LayoutParams(
				FrameLayout.LayoutParams.MATCH_PARENT,
				FrameLayout.LayoutParams.MATCH_PARENT
			)
			setBackgroundColor(Color.BLACK)
			visibility = View.GONE
			settings.apply {
				javaScriptEnabled = true
				javaScriptCanOpenWindowsAutomatically = false
				allowFileAccess = false
				domStorageEnabled = true
				mediaPlaybackRequiresUserGesture = false
				// Zooming support
				setSupportZoom(true)
				builtInZoomControls = true
				displayZoomControls = false
				// Desktop view & overview mode
				useWideViewPort = true
				loadWithOverviewMode = true
				// Dark mode
				isAlgorithmicDarkeningAllowed = isDarkMode
			}
			addJavascriptInterface(PackMediaBridge(), PACK_MEDIA_BRIDGE_NAME)

			webViewClient = object : WebViewClient() {
				override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
					super.onPageStarted(view, url, favicon)
					(view as? BackgroundMediaWebView)?.setKeepAliveInBackground(false)
				}

				override fun onPageFinished(view: WebView?, url: String?) {
					super.onPageFinished(view, url)
					if (!PackUrlPolicy.isPackViewerUrl(
							url,
							PackHolder.listeningPort,
							PackMediaPlaybackService.PACK_VIEWER_PATH
						)
					) {
						applyPageEnhancements()
					}
					view?.evaluateJavascript(
						BackgroundMediaWebView.buildMediaTrackerJs(PACK_MEDIA_BRIDGE_NAME),
						null
					)
				}

				override fun shouldInterceptRequest(
					view: WebView?,
					request: WebResourceRequest?
				): WebResourceResponse? {
					val url = request?.url?.toString()
					if (PackUrlPolicy.isInternalPackUrl(url, PackHolder.listeningPort)) {
						return null
					}
					return WebResourceResponse(
						"text/plain",
						"UTF-8",
						403,
						"External access blocked",
						mapOf("Cache-Control" to "no-store"),
						ByteArrayInputStream(ByteArray(0))
					)
				}

				override fun shouldOverrideUrlLoading(
					view: WebView?,
					request: WebResourceRequest?
				): Boolean {
					val url = request?.url?.toString() ?: return true
					if (PackUrlPolicy.isInternalPackUrl(url, PackHolder.listeningPort)) {
						return false
					}
					if (request.hasGesture()) {
						if (isPackExternalLinksEnabled()) {
							openExternalLink(url)
						} else {
							showExternalLinkBlockedToast()
						}
					}
					return true
				}
			}

			webChromeClient = object : WebChromeClient() {
				override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
					if (customView != null || view == null) {
						callback?.onCustomViewHidden()
						return
					}
					customView = view
					customViewCallback = callback
					customViewContainer = BackgroundMediaFrameLayout(this@PackViewActivity) {
						::webView.isInitialized && webView.keepAliveInBackground
					}.apply {
						setBackgroundColor(Color.BLACK)
						addView(
							view, FrameLayout.LayoutParams(
								FrameLayout.LayoutParams.MATCH_PARENT,
								FrameLayout.LayoutParams.MATCH_PARENT
							)
						)
					}
					rootLayout.addView(customViewContainer)
					webView.visibility = View.GONE
				}

				override fun onHideCustomView() {
					if (customView == null) return
					customViewContainer?.let { rootLayout.removeView(it) }
					customViewContainer = null
					customView = null
					val cb = customViewCallback
					customViewCallback = null
					cb?.onCustomViewHidden()
					webView.visibility = View.VISIBLE
				}
			}
			setDownloadListener { downloadUrl, _, contentDisposition, mimetype, _ ->
				if (!PackUrlPolicy.isInternalPackUrl(downloadUrl, PackHolder.listeningPort)) {
					Toast.makeText(
						this@PackViewActivity,
						"Download blocked: external or unsupported URL",
						Toast.LENGTH_SHORT
					).show()
					return@setDownloadListener
				}
				val fileName = extractFilename(contentDisposition)
					?: URLUtil.guessFileName(downloadUrl, contentDisposition, mimetype)
				pendingDownloadUrl = downloadUrl
				fileSaverLauncher.launch(fileName)
			}
		}
		rootLayout.addView(webView)
		registerForContextMenu(webView)

		setContentView(rootLayout)
	}

	private fun setupBackNavigation() {
		onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
			override fun handleOnBackPressed() {
				if (customView != null) {
					customViewCallback?.onCustomViewHidden()
				} else if (webView.canGoBack()) {
					webView.goBack()
				} else {
					stopPlaybackService()
					finish()
				}
			}
		})
	}

	override fun onCreateContextMenu(menu: ContextMenu, v: View, menuInfo: ContextMenu.ContextMenuInfo?) {
		super.onCreateContextMenu(menu, v, menuInfo)
		if (v == webView) {
			val result = webView.hitTestResult
			val extra = result.extra ?: return
			val isInternal = PackUrlPolicy.isInternalPackUrl(extra, PackHolder.listeningPort)
			when (result.type) {
				WebView.HitTestResult.IMAGE_TYPE,
				WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
					menu.setHeaderTitle(extra.substringAfterLast('/'))
					if (isInternal) {
						menu.add(0, 1, 0, "View Image").setOnMenuItemClickListener {
							webView.loadUrl(extra)
							true
						}
					} else {
						menu.add(0, 3, 0, "Copy Image URL").setOnMenuItemClickListener {
							copyUrlToClipboard(extra)
							true
						}
						if (isPackExternalLinksEnabled() && PackUrlPolicy.isOpenableExternalUrl(extra)) {
							menu.add(0, 4, 0, "Open in Browser").setOnMenuItemClickListener {
								openExternalLink(extra)
								true
							}
						}
					}
				}

				WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
					menu.setHeaderTitle(extra.substringAfterLast('/'))
					if (isInternal) {
						menu.add(0, 2, 0, "Open Link").setOnMenuItemClickListener {
							webView.loadUrl(extra)
							true
						}
					} else {
						menu.add(0, 3, 0, "Copy Link").setOnMenuItemClickListener {
							copyUrlToClipboard(extra)
							true
						}
						if (isPackExternalLinksEnabled() && PackUrlPolicy.isOpenableExternalUrl(extra)) {
							menu.add(0, 4, 0, "Open in Browser").setOnMenuItemClickListener {
								openExternalLink(extra)
								true
							}
						}
					}
				}
			}
		}
	}

	private fun initiatePackLoad() {
		if (intentUri != null || intentFilePath != null) {
			val fileName = getFileName(intentUri, intentFilePath)
			if (fileName.endsWith(".epack", ignoreCase = true)) {
				showPasswordPrompt(null)
			} else {
				processPackLoad(null)
			}
		} else {
			waitForExistingPackServer()
		}
	}

	private fun waitForExistingPackServer() {
		loadingLayout.visibility = View.VISIBLE
		errorLayout.visibility = View.GONE
		lifecycleScope.launch {
			var port = PackHolder.listeningPort
			var attempts = 0
			while (port == 0 && attempts < 50) {
				delay(100.milliseconds)
				port = PackHolder.listeningPort
				attempts++
			}
			if (port != 0) {
				loadingLayout.visibility = View.GONE
				webView.visibility = View.VISIBLE
				val key = PackMediaPlaybackService.getOrRotateStartupKey()
				val viewerUrl = if (key != null) {
					"http://localhost:$port/$key"
				} else {
					"http://localhost:$port${PackMediaPlaybackService.PACK_VIEWER_PATH}"
				}
				val currentUrl = webView.url
				if (currentUrl.isNullOrEmpty() || currentUrl == "about:blank" || !PackUrlPolicy.isInternalPackUrl(currentUrl, port)) {
					webView.loadUrl(viewerUrl)
				}
			} else {
				loadingLayout.visibility = View.GONE
				errorLayout.visibility = View.VISIBLE
				errorTextView.text = "Error: Pack playback service not responding"
			}
		}
	}

	private fun showPasswordPrompt(previousError: String?) {
		val input = EditText(this).apply {
			inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
			hint = "Password"
			setPadding(48, 24, 48, 24)
		}
		val container = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(32, 16, 32, 0)
			if (previousError != null) {
				val errView = TextView(this@PackViewActivity).apply {
					text = previousError
					setTextColor(Color.RED)
					setPadding(48, 8, 48, 16)
				}
				addView(errView)
			}
			addView(input)
		}

		AlertDialog.Builder(this)
			.setTitle("Enter Password")
			.setView(container)
			.setPositiveButton("OK") { _, _ ->
				val password = input.text.toString()
				processPackLoad(password)
			}
			.setNegativeButton("Cancel") { _, _ ->
				if (PackHolder.listeningPort == 0) {
					finish()
				}
			}
			.setOnCancelListener {
				if (PackHolder.listeningPort == 0) {
					finish()
				}
			}
			.show()
	}

	private fun processPackLoad(password: String?) {
		loadingLayout.visibility = View.VISIBLE
		errorLayout.visibility = View.GONE

		lifecycleScope.launch {
			try {
				loadPackSource(intentUri, intentFilePath, password)
				var listeningPort = PackHolder.listeningPort
				var attempts = 0
				while (listeningPort == 0 && attempts < 50) {
					delay(100.milliseconds)
					listeningPort = PackHolder.listeningPort
					attempts++
				}
				if (listeningPort != 0) {
					loadingLayout.visibility = View.GONE
					errorLayout.visibility = View.GONE
					val key = PackMediaPlaybackService.getOrRotateStartupKey()
					val viewerUrl = if (key != null) {
						"http://localhost:$listeningPort/$key"
					} else {
						"http://localhost:$listeningPort${PackMediaPlaybackService.PACK_VIEWER_PATH}"
					}
					webView.apply {
						visibility = View.VISIBLE
						loadUrl(viewerUrl)
					}
				} else {
					loadingLayout.visibility = View.GONE
					errorLayout.visibility = View.VISIBLE
					errorTextView.text = "Error: Pack playback service not responding"
				}
			} catch (e: Exception) {
				val msg = e.message ?: "Failed to load pack"
				loadingLayout.visibility = View.GONE
				if (msg == "PASSWORD_REQUIRED" || msg == "INVALID_PASSWORD") {
					val errDesc = if (msg == "INVALID_PASSWORD") "Invalid password. Please try again." else null
					showPasswordPrompt(errDesc)
				} else {
					errorLayout.visibility = View.VISIBLE
					errorTextView.text = "Error: $msg"
				}
			}
		}
	}

	private suspend fun loadPackSource(uri: Uri?, filePath: String?, passwordStr: String?) {
		val pack = withContext(Dispatchers.IO) {
			val source: Source = when {
				filePath != null -> FileSource(File(filePath))
				uri != null -> UriSource(contentResolver, uri)
				else -> throw IllegalArgumentException("No file source provided")
			}
			val fileName = getFileName(uri, filePath)
			val isEncrypted = fileName.endsWith(".epack", ignoreCase = true) || !passwordStr.isNullOrEmpty()

			if (isEncrypted && passwordStr.isNullOrEmpty()) {
				throw IllegalArgumentException("PASSWORD_REQUIRED")
			}
			val loadedPack: Pack = if (isEncrypted) {
				EncryptedPack.open(source, passwordStr!!)
			} else if (fileName.endsWith(".mhtml", ignoreCase = true) || fileName.endsWith(".mht", ignoreCase = true)) {
				MhtmlPack(source)
			} else if (fileName.endsWith(".zip", ignoreCase = true) || fileName.endsWith(".cbz", ignoreCase = true)) {
				ZipPack(source)
			} else {
				BinaryPack(source)
			}

			loadedPack
		}

		PackHolder.currentPack = pack
		PackHolder.currentPackName = getFileName(uri, filePath)
		val serviceIntent = Intent(this, PackMediaPlaybackService::class.java)
		ContextCompat.startForegroundService(this, serviceIntent)
	}

	private fun stopPlaybackService() {
		val intent = Intent(this, PackMediaPlaybackService::class.java).apply {
			action = PackMediaPlaybackService.ACTION_STOP
		}
		startService(intent)
	}

	private fun getFileName(uri: Uri?, filePath: String?): String {
		if (filePath != null) {
			return File(filePath).name
		}
		if (uri != null) {
			if (uri.scheme == "content") {
				try {
					contentResolver.query(uri, null, null, null, null)?.use { cursor ->
						if (cursor.moveToFirst()) {
							val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
							if (idx != -1) {
								val name = cursor.getString(idx)
								if (!name.isNullOrEmpty()) return name
							}
						}
					}
				} catch (_: Exception) {
				}
			}
			val path = uri.path
			if (path != null) {
				val idx = path.lastIndexOf('/')
				if (idx != -1) return path.substring(idx + 1)
				return path
			}
		}
		return "pack"
	}

	override fun onDestroy() {
		PackHolder.onServiceStopped = null
		if (isFinishing) {
			stopPlaybackService()
		}
		super.onDestroy()
		if (::webView.isInitialized) {
			webView.apply {
				setKeepAliveInBackground(false)
				stopLoading()
				loadUrl("about:blank")
				onPause()
				removeAllViews()
				destroy()
			}
		}
	}

	private fun applyPageEnhancements() {
		val viewportJs = """
			(function() {
				if (document.querySelector('meta[name="graffiti-pack-viewer"]')) return;
				const head = document.head;
				if (head && !document.querySelector('meta[name="viewport" i]')) {
					const meta = document.createElement('meta');
					meta.name = 'viewport';
					meta.content = 'width=device-width, initial-scale=1.0, minimum-scale=0.5, maximum-scale=5.0, user-scalable=yes';
					head.appendChild(meta);
				}
			})();
		""".trimIndent()
		webView.evaluateJavascript(viewportJs, null)
		applyDarkModeCss()
	}

	private fun applyDarkModeCss() {
		if (isDarkMode) {
			val js = """
			(function() {
				if (document.querySelector('meta[name="graffiti-pack-viewer"]')) return;
				let el = document.getElementById('graffiti-dark-style');
				if (!el) {
					el = document.createElement('style');
					el.id = 'graffiti-dark-style';
					el.textContent = `
						@media (prefers-color-scheme: light), (prefers-color-scheme: no-preference) {
							html, body {
								background-color: #121212 !important;
								color: #e0e0e0 !important;
							}
							div, p, span, h1, h2, h3, h4, h5, h6, li, td, th {
								color: inherit;
							}
							a {
								color: #8ab4f8 !important;
							}
						}
					`;
					document.head.appendChild(el);
				}
			})();
			""".trimIndent()
			webView.evaluateJavascript(js, null)
		}
	}

	private fun showExternalLinkBlockedToast() {
		val now = System.currentTimeMillis()
		if (now - lastBlockedToastMs >= 2000L) {
			lastBlockedToastMs = now
			Toast.makeText(
				this,
				"External links in packs are disabled (enable in Settings)",
				Toast.LENGTH_SHORT
			).show()
		}
	}

	private fun openExternalLink(url: String) {
		if (!PackUrlPolicy.isOpenableExternalUrl(url)) {
			Toast.makeText(this, "Unsupported external link", Toast.LENGTH_SHORT).show()
			return
		}
		try {
			val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
				addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
			}
			startActivity(intent)
		} catch (e: Exception) {
			Toast.makeText(this, "Failed to open link: ${e.message}", Toast.LENGTH_SHORT).show()
		}
	}

	private fun copyUrlToClipboard(url: String) {
		val clipboard = getSystemService(ClipboardManager::class.java)
		clipboard?.setPrimaryClip(ClipData.newPlainText("Link", url))
		Toast.makeText(this, "Link copied", Toast.LENGTH_SHORT).show()
	}

	private fun extractFilename(contentDisposition: String?): String? {
		if (contentDisposition == null) return null
		val rfcMatch = """filename\*\s*=\s*UTF-8''([^;\s]+)""".toRegex(RegexOption.IGNORE_CASE).find(contentDisposition)
		if (rfcMatch != null) {
			val raw = rfcMatch.groupValues[1]
			return try {
				URLDecoder.decode(raw, "UTF-8")
			} catch (_: Exception) {
				raw
			}
		}
		val quotedMatch = """filename\s*=\s*"([^"]+)"""".toRegex(RegexOption.IGNORE_CASE).find(contentDisposition)
		if (quotedMatch != null) {
			val raw = quotedMatch.groupValues[1]
			return try {
				URLDecoder.decode(raw, "UTF-8")
			} catch (_: Exception) {
				raw
			}
		}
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

	private fun downloadFileToUri(url: String, destination: Uri) {
		if (!PackUrlPolicy.isInternalPackUrl(url, PackHolder.listeningPort)) {
			Toast.makeText(this, "Download blocked: external or unsupported URL", Toast.LENGTH_SHORT).show()
			return
		}
		lifecycleScope.launch(Dispatchers.IO) {
			try {
				val connection = URL(url).openConnection() as HttpURLConnection
				connection.connectTimeout = 5000
				connection.readTimeout = 30000
				try {
					val cookies = CookieManager.getInstance().getCookie(url)
					if (!cookies.isNullOrEmpty()) {
						connection.setRequestProperty("Cookie", cookies)
					}
				} catch (_: Exception) {
				}
				connection.connect()

				if (connection.responseCode == HttpURLConnection.HTTP_OK) {
					contentResolver.openOutputStream(destination)?.use { output ->
						connection.inputStream.use { input ->
							input.copyTo(output, r3.io.DEFAULT_COPY_BUFFER_SIZE)
						}
					} ?: throw Exception("Cannot open destination stream")
					withContext(Dispatchers.Main) {
						Toast.makeText(this@PackViewActivity, "File saved successfully", Toast.LENGTH_SHORT).show()
					}
				} else {
					throw Exception("Server returned code ${connection.responseCode}")
				}
			} catch (e: Exception) {
				withContext(Dispatchers.Main) {
					Toast.makeText(this@PackViewActivity, "Failed to save file: ${e.message}", Toast.LENGTH_LONG).show()
				}
			}
		}
	}

	private fun loadGraffitiSetting(key: String): String {
		try {
			val graffitiDir = File(filesDir, "graffiti")
			val settingsFile = File(graffitiDir, "settings.json")
			if (settingsFile.exists()) {
				val json = JSONObject(settingsFile.readText())
				return json.optString(key, "")
			}
		} catch (_: Exception) {
		}
		return ""
	}

	private fun isPackExternalLinksEnabled(): Boolean {
		return loadGraffitiSetting("graffiti:pack-allow-external-links").equals("true", ignoreCase = true)
	}

	private fun loadGraffitiThemeSetting(): String {
		return loadGraffitiSetting("graffiti:theme").ifEmpty { "dark-sage" }
	}

	private fun isGraffitiDarkTheme(): Boolean {
		val theme = loadGraffitiThemeSetting().lowercase()
		if (theme.startsWith("light")) {
			return false
		}
		if (theme.startsWith("dark")) {
			return true
		}
		return false
	}
}
