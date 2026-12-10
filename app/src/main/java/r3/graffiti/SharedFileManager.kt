package r3.graffiti

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.provider.OpenableColumns
import android.text.InputType
import android.util.Log
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import r3.pke.GraffitiSecretKey
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.resume

data class SharedItem(
	val uri: Uri? = null,
	val name: String = "shared_file",
	val mimeType: String = "*/*",
	val size: Long = 0L,
	val text: String? = null
)

object SharedFileManager {
	private const val TAG = "SharedFileManager"
	private const val EXTRA_INTENT_PROCESSED = "r3.graffiti.INTENT_PROCESSED"
	private val pendingItems = mutableListOf<SharedItem>()

	@Synchronized
	fun handleIntent(context: Context, intent: Intent?): Boolean {
		if (intent == null) return false
		if (intent.getBooleanExtra(EXTRA_INTENT_PROCESSED, false)) {
			Log.d(TAG, "Ignoring intent that was already processed: action=${intent.action}")
			return false
		}
		val action = intent.action ?: return false
		// Ignore standard MAIN launcher intents
		if (Intent.ACTION_MAIN == action) return false
		val type = intent.type ?: "*/*"
		val newItems = mutableListOf<SharedItem>()

		if (Intent.ACTION_VIEW == action) {
			val uri = intent.data
			if (uri != null) {
				newItems.add(createSharedItemFromUri(context, uri, type))
			}
		} else if (Intent.ACTION_SEND == action || Intent.ACTION_SEND_MULTIPLE == action) {
			if (type.startsWith("text/", ignoreCase = true)) {
				// Text / Link share: extract text only, ignoring any preview thumbnail in ClipData
				val sharedText = extractSharedText(intent)
				if (!sharedText.isNullOrBlank()) {
					newItems.add(SharedItem(text = sharedText))
				}
			} else {
				// File / Media share (image/*, video/*, audio/*, application/*, etc.):
				// Extract file streams and ignore any accompanying text / captions / attached URLs
				val fileUris = extractFileUris(intent)
				if (fileUris.isNotEmpty()) {
					for (u in fileUris) {
						newItems.add(createSharedItemFromUri(context, u, type))
					}
				} else {
					// Fallback if no file stream was found (e.g. unstated or wildcard */* type without EXTRA_STREAM)
					val sharedText = extractSharedText(intent)
					if (!sharedText.isNullOrBlank()) {
						newItems.add(SharedItem(text = sharedText))
					}
				}
			}
		}

		if (newItems.isNotEmpty()) {
			Log.d(TAG, "Processing and consuming share intent: action=$action, itemsCount=${newItems.size}")
			try {
				intent.putExtra(EXTRA_INTENT_PROCESSED, true)
				intent.action = null
				intent.removeExtra(Intent.EXTRA_TEXT)
				intent.removeExtra(Intent.EXTRA_STREAM)
				intent.clipData = null
			} catch (e: Exception) {
				Log.w(TAG, "Failed to clear intent extras: ${e.message}")
			}
			pendingItems.addAll(newItems)
			sendPendingSharedItems(context)
			return true
		}
		return false
	}

	private fun extractSharedText(intent: Intent): String? {
		// 1. Check EXTRA_TEXT
		val extraText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim()
		if (!extraText.isNullOrBlank()) {
			return extraText
		}
		// 2. Check ClipData items (text or web URIs)
		val clip = intent.clipData
		if (clip != null && clip.itemCount > 0) {
			val clipTexts = mutableListOf<String>()
			for (i in 0 until clip.itemCount) {
				val item = clip.getItemAt(i)
				val t = item.text?.toString()?.trim()
				if (!t.isNullOrBlank()) {
					clipTexts.add(t)
				} else {
					val u = item.uri
					if (u != null && (u.scheme.equals("http", ignoreCase = true) || u.scheme.equals(
							"https",
							ignoreCase = true
						))
					) {
						clipTexts.add(u.toString())
					}
				}
			}
			if (clipTexts.isNotEmpty()) {
				return clipTexts.joinToString("\n")
			}
		}
		// 3. Check Intent data (web URL)
		val dataUri = intent.data
		if (dataUri != null && (dataUri.scheme.equals("http", ignoreCase = true) || dataUri.scheme.equals(
				"https",
				ignoreCase = true
			))
		) {
			return dataUri.toString().trim()
		}

		return null
	}

	private fun extractFileUris(intent: Intent): List<Uri> {
		val uris = mutableListOf<Uri>()
		fun isFileUri(uri: Uri?): Boolean {
			if (uri == null) return false
			val scheme = uri.scheme?.lowercase() ?: return false
			return scheme != "http" && scheme != "https"
		}
		// 1. Single EXTRA_STREAM
		val singleUri = try {
			intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
		} catch (_: Exception) {
			null
		}
		if (isFileUri(singleUri)) {
			uris.add(singleUri!!)
		}
		// 2. Multiple EXTRA_STREAM
		val arrayUris = try {
			intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
		} catch (_: Exception) {
			null
		}
		if (!arrayUris.isNullOrEmpty()) {
			for (u in arrayUris) {
				if (isFileUri(u) && !uris.contains(u)) {
					uris.add(u)
				}
			}
		}
		// 3. ClipData URIs (if no EXTRA_STREAM found)
		if (uris.isEmpty()) {
			val clip = intent.clipData
			if (clip != null && clip.itemCount > 0) {
				for (i in 0 until clip.itemCount) {
					val u = clip.getItemAt(i).uri
					if (isFileUri(u) && !uris.contains(u)) {
						uris.add(u)
					}
				}
			}
		}

		return uris
	}

	private fun createSharedItemFromUri(context: Context, uri: Uri, fallbackType: String): SharedItem {
		val cr = context.contentResolver
		var name = "shared_file"
		var size = 0L
		val mimeType = cr.getType(uri) ?: fallbackType

		try {
			cr.query(uri, null, null, null, null)?.use { cursor ->
				if (cursor.moveToFirst()) {
					val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
					if (nameIndex != -1) {
						val displayName = cursor.getString(nameIndex)
						if (!displayName.isNullOrBlank()) name = displayName
					}
					val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
					if (sizeIndex != -1) {
						size = cursor.getLong(sizeIndex)
					}
				}
			}
		} catch (_: Exception) {
			// fallback if query fails
		}

		return SharedItem(
			uri = uri,
			name = name,
			mimeType = mimeType,
			size = size
		)
	}

	private fun sendPendingSharedItems(context: Context) {
		val items = synchronized(this) {
			val list = ArrayList(pendingItems)
			pendingItems.clear()
			list
		}
		if (items.isEmpty()) return
		val appContext = context.applicationContext
		CoroutineScope(Dispatchers.IO).launch {
			var port = GraffitiService.port
			var token = GraffitiService.authToken
			var retries = 0
			while ((port == 0 || token == null) && retries < 50) {
				delay(100)
				port = GraffitiService.port
				token = GraffitiService.authToken
				retries++
			}

			if (port == 0 || token == null) {
				withContext(Dispatchers.Main) {
					Toast.makeText(appContext, "Failed to send: Node service not ready", Toast.LENGTH_SHORT).show()
				}
				return@launch
			}
			val fileItems = items.filter { it.uri != null }
			val textItems = items.filter { !it.text.isNullOrBlank() }

			val (gskItems, nonGskFiles) = fileItems.partition { isGskSharedItem(appContext, it) }
			val (pmsgItems, otherFileItems) = nonGskFiles.partition { it.name.endsWith(".pmsg", ignoreCase = true) }

			for (gsk in gskItems) {
				try {
					importSharedGskApi(context, appContext, port, token, gsk)
				} catch (e: Exception) {
					withContext(Dispatchers.Main) {
						Toast.makeText(appContext, "Failed to import ${gsk.name}: ${e.message}", Toast.LENGTH_LONG).show()
					}
				}
			}

			for (pmsg in pmsgItems) {
				try {
					importSharedPmsgApi(appContext, port, token, pmsg)
				} catch (e: Exception) {
					withContext(Dispatchers.Main) {
						Toast.makeText(appContext, "Failed to import ${pmsg.name}: ${e.message}", Toast.LENGTH_LONG).show()
					}
				}
			}

			if (otherFileItems.size == 1) {
				try {
					sendSharedFileApi(appContext, port, token, otherFileItems[0])
				} catch (e: Exception) {
					withContext(Dispatchers.Main) {
						Toast.makeText(appContext, "Failed to send ${otherFileItems[0].name}: ${e.message}", Toast.LENGTH_LONG)
							.show()
					}
				}
			} else if (otherFileItems.size > 1) {
				try {
					sendSharedPackApi(appContext, port, token, otherFileItems)
				} catch (e: Exception) {
					withContext(Dispatchers.Main) {
						Toast.makeText(appContext, "Failed to send pack: ${e.message}", Toast.LENGTH_LONG).show()
					}
				}
			}

			for (item in textItems) {
				try {
					sendSharedTextApi(appContext, port, token, item.text!!)
				} catch (e: Exception) {
					withContext(Dispatchers.Main) {
						Toast.makeText(appContext, "Failed to send text: ${e.message}", Toast.LENGTH_LONG).show()
					}
				}
			}
		}
	}

	private suspend fun sendSharedPackApi(context: Context, port: Int, token: String, items: List<SharedItem>) {
		val firstBase = items.first().name.substringBeforeLast('.').ifBlank { "shared" }
		val packName = "${firstBase}_pack.pack"
		val encodedPackName = URLEncoder.encode(packName, "UTF-8")
		// 1. Begin pack staging session
		val beginUrl = URL("http://localhost:$port/api/pack/create/begin?name=$encodedPackName")
		val beginConn = beginUrl.openConnection() as HttpURLConnection
		beginConn.requestMethod = "PUT"
		beginConn.setRequestProperty("X-Auth-Token", token)
		val beginCode = beginConn.responseCode
		val beginText = if (beginCode in 200..299) {
			beginConn.inputStream.bufferedReader().readText()
		} else {
			beginConn.errorStream?.bufferedReader()?.readText() ?: ""
		}
		if (beginCode !in 200..299) {
			throw Exception("HTTP $beginCode: $beginText")
		}
		val beginJson = JSONObject(beginText)
		if (!beginJson.optBoolean("ok", false)) {
			val err = beginJson.optString("error", "Failed to start pack creation")
			throw Exception(err)
		}
		val sessionId = beginJson.getString("sessionId")

		try {
			// 2. Upload each file with collision-free relative names
			val usedNames = mutableSetOf<String>()
			for (item in items) {
				val rawName = item.name.ifBlank { "file" }
				var uniqueName = rawName
				var counter = 1
				val dotIdx = rawName.lastIndexOf('.')
				val base = if (dotIdx > 0) rawName.substring(0, dotIdx) else rawName
				val ext = if (dotIdx > 0) rawName.substring(dotIdx) else ""
				while (usedNames.contains(uniqueName)) {
					uniqueName = "$base ($counter)$ext"
					counter++
				}
				usedNames.add(uniqueName)
				val encodedPath = URLEncoder.encode(uniqueName, "UTF-8")
				val fileUrl = URL("http://localhost:$port/api/pack/create/file?sessionId=$sessionId&filePath=$encodedPath")
				val fileConn = fileUrl.openConnection() as HttpURLConnection
				fileConn.requestMethod = "PUT"
				fileConn.setRequestProperty("X-Auth-Token", token)
				fileConn.doOutput = true

				if (item.size > 0) {
					fileConn.setRequestProperty("Content-Length", item.size.toString())
					fileConn.setFixedLengthStreamingMode(item.size)
				}
				fileConn.setRequestProperty("Content-Type", "application/octet-stream")

				context.contentResolver.openInputStream(item.uri!!)?.use { input ->
					fileConn.outputStream.use { output ->
						input.copyTo(output, r3.io.DEFAULT_COPY_BUFFER_SIZE)
					}
				} ?: throw Exception("Cannot open stream for ${item.name}")
				val fileCode = fileConn.responseCode
				val fileText = if (fileCode in 200..299) {
					fileConn.inputStream.bufferedReader().readText()
				} else {
					fileConn.errorStream?.bufferedReader()?.readText() ?: ""
				}
				if (fileCode !in 200..299) {
					throw Exception("HTTP $fileCode: $fileText")
				}
				val fileJson = JSONObject(fileText)
				if (!fileJson.optBoolean("ok", false)) {
					val err = fileJson.optString("error", "Failed to stage file $uniqueName")
					throw Exception(err)
				}
			}
			// 3. Finish pack creation and send message
			val finishUrl = URL("http://localhost:$port/api/pack/create/finish?sessionId=$sessionId")
			val finishConn = finishUrl.openConnection() as HttpURLConnection
			finishConn.requestMethod = "POST"
			finishConn.setRequestProperty("X-Auth-Token", token)
			val finishCode = finishConn.responseCode
			val finishText = if (finishCode in 200..299) {
				finishConn.inputStream.bufferedReader().readText()
			} else {
				finishConn.errorStream?.bufferedReader()?.readText() ?: ""
			}
			if (finishCode !in 200..299) {
				throw Exception("HTTP $finishCode: $finishText")
			}
			val finishJson = JSONObject(finishText)
			if (!finishJson.optBoolean("ok", false)) {
				val err = finishJson.optString("error", "Failed to compile pack archive")
				throw Exception(err)
			}

			withContext(Dispatchers.Main) {
				Toast.makeText(context, "Sent pack $packName (${items.size} files)", Toast.LENGTH_SHORT).show()
			}
		} catch (e: Exception) {
			// Cancel pack staging on failure
			try {
				val cancelUrl = URL("http://localhost:$port/api/pack/create/cancel?sessionId=$sessionId")
				val cancelConn = cancelUrl.openConnection() as HttpURLConnection
				cancelConn.requestMethod = "POST"
				cancelConn.setRequestProperty("X-Auth-Token", token)
				cancelConn.responseCode
			} catch (_: Exception) {
			}
			throw e
		}
	}

	private suspend fun sendSharedFileApi(context: Context, port: Int, token: String, item: SharedItem) {
		val encodedFileName = URLEncoder.encode(item.name, "UTF-8")
		val urlStr = "http://localhost:$port/api/message/send/file?file=$encodedFileName"
		val url = URL(urlStr)
		val conn = url.openConnection() as HttpURLConnection
		conn.requestMethod = "PUT"
		conn.setRequestProperty("X-Auth-Token", token)
		conn.doOutput = true

		if (item.size > 0) {
			conn.setRequestProperty("Content-Length", item.size.toString())
			conn.setFixedLengthStreamingMode(item.size)
		}
		conn.setRequestProperty("Content-Type", item.mimeType)

		context.contentResolver.openInputStream(item.uri!!)?.use { input ->
			conn.outputStream.use { output ->
				input.copyTo(output, r3.io.DEFAULT_COPY_BUFFER_SIZE)
			}
		} ?: throw Exception("Cannot open file stream")
		val responseCode = conn.responseCode
		val responseText = if (responseCode in 200..299) {
			conn.inputStream.bufferedReader().readText()
		} else {
			conn.errorStream?.bufferedReader()?.readText() ?: ""
		}
		if (responseCode !in 200..299) {
			throw Exception("HTTP $responseCode: $responseText")
		}
		val json = JSONObject(responseText)
		if (json.optBoolean("ok", false)) {
			withContext(Dispatchers.Main) {
				Toast.makeText(context, "Sent ${item.name}", Toast.LENGTH_SHORT).show()
			}
		} else {
			val errorMsg = json.optString("error", "Unknown error")
			withContext(Dispatchers.Main) {
				Toast.makeText(context, "Failed to send ${item.name}: $errorMsg", Toast.LENGTH_LONG).show()
			}
		}
	}

	private suspend fun sendSharedTextApi(context: Context, port: Int, token: String, text: String) {
		val urlStr = "http://localhost:$port/api/message/send/text"
		val url = URL(urlStr)
		val conn = url.openConnection() as HttpURLConnection
		conn.requestMethod = "PUT"
		conn.setRequestProperty("X-Auth-Token", token)
		conn.doOutput = true
		conn.setRequestProperty("Content-Type", "text/plain; charset=UTF-8")
		val bytes = text.toByteArray(Charsets.UTF_8)
		conn.setRequestProperty("Content-Length", bytes.size.toString())
		conn.setFixedLengthStreamingMode(bytes.size.toLong())

		conn.outputStream.use { it.write(bytes) }
		val responseCode = conn.responseCode
		val responseText = if (responseCode in 200..299) {
			conn.inputStream.bufferedReader().readText()
		} else {
			conn.errorStream?.bufferedReader()?.readText() ?: ""
		}
		if (responseCode !in 200..299) {
			throw Exception("HTTP $responseCode: $responseText")
		}
		val json = JSONObject(responseText)
		if (json.optBoolean("ok", false)) {
			withContext(Dispatchers.Main) {
				Toast.makeText(context, "Text message sent", Toast.LENGTH_SHORT).show()
			}
		} else {
			val errorMsg = json.optString("error", "Unknown error")
			withContext(Dispatchers.Main) {
				Toast.makeText(context, "Failed to send text: $errorMsg", Toast.LENGTH_LONG).show()
			}
		}
	}

	private suspend fun importSharedPmsgApi(context: Context, port: Int, token: String, item: SharedItem) {
		val urlStr = "http://localhost:$port/api/messages/import"
		val url = URL(urlStr)
		val conn = url.openConnection() as HttpURLConnection
		conn.requestMethod = "POST"
		conn.setRequestProperty("X-Auth-Token", token)
		conn.doOutput = true

		if (item.size > 0) {
			conn.setRequestProperty("Content-Length", item.size.toString())
			conn.setFixedLengthStreamingMode(item.size)
		}
		conn.setRequestProperty("Content-Type", "application/octet-stream")

		context.contentResolver.openInputStream(item.uri!!)?.use { input ->
			conn.outputStream.use { output ->
				input.copyTo(output, r3.io.DEFAULT_COPY_BUFFER_SIZE)
			}
		} ?: throw Exception("Cannot open file stream")

		val responseCode = conn.responseCode
		val responseText = if (responseCode in 200..299) {
			conn.inputStream.bufferedReader().readText()
		} else {
			conn.errorStream?.bufferedReader()?.readText() ?: ""
		}
		if (responseCode !in 200..299) {
			throw Exception("HTTP $responseCode: $responseText")
		}
		val json = JSONObject(responseText)
		if (json.optBoolean("ok", false)) {
			val imported = json.optInt("imported", 0)
			val skipped = json.optInt("skipped", 0)
			val peers = json.optInt("peers", 0)
			withContext(Dispatchers.Main) {
				Toast.makeText(
					context,
					"Imported $imported message(s)" + if (skipped > 0) " ($skipped already existed)" else "",
					Toast.LENGTH_SHORT
				).show()
			}
		} else {
			val errorMsg = json.optString("error", "Unknown error")
			withContext(Dispatchers.Main) {
				Toast.makeText(context, "Failed to import ${item.name}: $errorMsg", Toast.LENGTH_LONG).show()
			}
		}
	}

	private fun isGskSharedItem(context: Context, item: SharedItem): Boolean {
		if (item.name.endsWith(".gsk", ignoreCase = true)) return true
		val uri = item.uri ?: return false
		return try {
			context.contentResolver.openInputStream(uri)?.use { input ->
				val head = ByteArray(4)
				var total = 0
				while (total < 4) {
					val r = input.read(head, total, 4 - total)
					if (r < 0) break
					total += r
				}
				total == 4 && GraffitiSecretKey.isSecretKey(head)
			} ?: false
		} catch (_: Exception) {
			false
		}
	}

	private suspend fun importSharedGskApi(
		uiContext: Context,
		appContext: Context,
		port: Int,
		token: String,
		item: SharedItem
	) {
		val activity = uiContext as? Activity
		if (activity == null || activity.isFinishing || activity.isDestroyed) {
			withContext(Dispatchers.Main) {
				Toast.makeText(appContext, "Open Graffiti to enter the password for ${item.name}", Toast.LENGTH_LONG).show()
			}
			return
		}
		val gskBytes = appContext.contentResolver.openInputStream(item.uri!!)?.use {
			it.readNBytes(GraffitiSecretKey.MAX_GSK_SIZE + 1)
		} ?: throw Exception("Cannot open .gsk stream")

		var errorPrompt: String? = null
		while (true) {
			val promptResult = promptGskPassword(activity, item.name, errorPrompt) ?: return
			val (password, persistent) = promptResult
			if (password.isEmpty()) {
				errorPrompt = "Passphrase is required."
				continue
			}
			val url = URL("http://localhost:$port/api/identity/import")
			val conn = url.openConnection() as HttpURLConnection
			conn.requestMethod = "POST"
			conn.setRequestProperty("X-Auth-Token", token)
			conn.setRequestProperty("X-Gsk-Password", password)
			conn.setRequestProperty("X-Gsk-Persistent", persistent.toString())
			conn.setRequestProperty("Content-Type", "application/octet-stream")
			conn.doOutput = true
			conn.setFixedLengthStreamingMode(gskBytes.size)
			conn.outputStream.use { it.write(gskBytes) }

			val responseCode = conn.responseCode
			val responseText = if (responseCode in 200..299) {
				conn.inputStream.bufferedReader().readText()
			} else {
				conn.errorStream?.bufferedReader()?.readText() ?: ""
			}
			if (responseCode !in 200..299) {
				throw Exception("HTTP $responseCode: $responseText")
			}
			val json = JSONObject(responseText)
			if (json.optBoolean("ok", false)) {
				val name = json.optString("name", "identity")
				val label = json.optString("label", "")
				val labelSuffix = if (label.isNotEmpty()) " ($label)" else ""
				withContext(Dispatchers.Main) {
					Toast.makeText(appContext, "Imported identity $name$labelSuffix", Toast.LENGTH_SHORT).show()
				}
				return
			}
			val err = json.optString("error", "Unknown error")
			if (err == "INVALID_PASSWORD" || err == "PASSWORD_REQUIRED") {
				errorPrompt = "Invalid passphrase. Please try again."
			} else {
				throw Exception(err)
			}
		}
	}

	private suspend fun promptGskPassword(
		activity: Activity,
		fileName: String,
		errorMsg: String?
	): Pair<String, Boolean>? = withContext(Dispatchers.Main) {
		if (activity.isFinishing || activity.isDestroyed) return@withContext null
		suspendCancellableCoroutine { cont ->
			val input = EditText(activity).apply {
				inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
				hint = "Passphrase"
				setPadding(48, 24, 48, 24)
			}
			val persistBox = CheckBox(activity).apply {
				text = "Save on device (Persistent)"
				isChecked = true
			}
			val container = LinearLayout(activity).apply {
				orientation = LinearLayout.VERTICAL
				setPadding(32, 16, 32, 0)
				if (errorMsg != null) {
					addView(TextView(activity).apply {
						text = errorMsg
						setTextColor(Color.RED)
						setPadding(48, 8, 48, 16)
					})
				}
				addView(input)
				addView(persistBox)
			}
			val dialog = AlertDialog.Builder(activity)
				.setTitle("Import $fileName")
				.setView(container)
				.setPositiveButton("Import") { _, _ ->
					if (cont.isActive) cont.resume(Pair(input.text.toString(), persistBox.isChecked))
				}
				.setNegativeButton("Cancel") { _, _ ->
					if (cont.isActive) cont.resume(null)
				}
				.setOnCancelListener {
					if (cont.isActive) cont.resume(null)
				}
				.create()
			cont.invokeOnCancellation { dialog.dismiss() }
			dialog.show()
		}
	}
}
