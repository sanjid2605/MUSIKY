package com.musiky.player

import android.Manifest
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import android.app.AlertDialog
import android.content.ComponentName
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

@androidx.annotation.OptIn(UnstableApi::class)
class MainActivity : ComponentActivity() {
    private lateinit var webView: WebView
    private lateinit var controllerFuture: ListenableFuture<MediaController>
    private var controller: MediaController? = null
    private val handler = Handler(Looper.getMainLooper())
    private val pending = mutableListOf<(MediaController) -> Unit>()
    private var activeToken = ""
    @Volatile private var snapshot = """{"ready":false}"""
    private var backPending = false
    @Volatile private var destroyed = false
    private val artworkExecutor = Executors.newSingleThreadExecutor()
    private val cacheDirAudio by lazy { File(cacheDir, "musiky-native-audio").apply { mkdirs() } }

    private val audioPermission get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
    private val audioRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanAudio() else sendImport(JSONArray(), "Permission not granted. You can still select files manually.")
        offerUpdatePermission()
    }
    private val notificationRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val pickAudio = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode != RESULT_OK || data == null) return@registerForActivityResult
        val uris = mutableListOf<Uri>()
        data.data?.let { uris.add(it) }
        data.clipData?.let { clip -> for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri) }
        Thread {
            val tracks = JSONArray()
            uris.distinct().forEach { uri ->
                runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    documentTrack(uri, "")?.let { tracks.put(it) } }
            }
            sendImport(tracks, if (tracks.length() == 0) "No accessible audio selected" else "")
        }.start()
    }
    private val pickFolder = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode != RESULT_OK || uri == null) return@registerForActivityResult
        Thread {
            val tracks = JSONArray()
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val root = DocumentsContract.getTreeDocumentId(uri)
                fun walk(id: String, folder: String, depth: Int) {
                    if (depth > 25) return
                    val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, id)
                    contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
                        while (c.moveToNext()) {
                            val child = c.getString(0)
                            val name = c.getString(1) ?: ""
                            val mime = c.getString(2) ?: ""
                            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) walk(child, listOf(folder, name).filter { it.isNotBlank() }.joinToString(" / "), depth + 1)
                            else if (mime.startsWith("audio/") || isAudioName(name)) documentTrack(DocumentsContract.buildDocumentUriUsingTree(uri, child), folder)?.let { tracks.put(it) }
                        }
                    }
                }
                walk(root, root.substringAfterLast('/').substringAfterLast(':'), 0)
            }
            sendImport(tracks, if (tracks.length() == 0) "No accessible audio in this folder" else "")
        }.start()
    }
    private fun offerUpdatePermission() {
        val p = getSharedPreferences("app_updates", MODE_PRIVATE)
        if (p.getBoolean("permission_offered", false)) return
        p.edit().putBoolean("permission_offered", true).apply()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            if (::webView.isInitialized) webView.evaluateJavascript("window.musikyNotificationIntro && window.musikyNotificationIntro()", null)
        }
    }
    private fun isAudioName(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("mp3","m4a","aac","wav","ogg","opus","flac","weba","webm","amr","wma")
    private fun documentTrack(uri: Uri, folder: String): JSONObject? {
        if (uri.scheme != "content") return null
        var name = ""
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) ?: "" }
        if (!(contentResolver.getType(uri)?.startsWith("audio/") == true || isAudioName(name))) return null
        val title = name.substringBeforeLast('.').ifBlank { "Audio" }
        return JSONObject().put("id", "l_native_" + uri.toString()).put("title", title).put("artist", "")
            .put("nativeUri", uri.toString()).put("folderPath", folder).put("dateAdded", System.currentTimeMillis())
    }
    private fun scanAudio() {
        Thread {
            val tracks = JSONArray()
            runCatching {
                val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                val columns = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.ALBUM)
                contentResolver.query(collection, columns, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val uri = ContentUris.withAppendedId(collection, c.getLong(0))
                        tracks.put(JSONObject().put("id", "l_native_" + uri.toString()).put("title", c.getString(1) ?: "Audio")
                            .put("artist", (c.getString(2) ?: "").takeUnless { it == "<unknown>" } ?: "")
                            .put("nativeUri", uri.toString()).put("folderPath", c.getString(3)?.substringBeforeLast('/')?.substringAfterLast('/') ?: "")
                            .put("album", c.getString(4) ?: "").put("dateAdded", System.currentTimeMillis()))
                    }
                }
            }
            sendImport(tracks, if (tracks.length() == 0) "No audio found" else "")
        }.start()
    }
    private fun sendImport(tracks: JSONArray, message: String) {
        handler.post {
            if (destroyed) return@post
            for (start in 0 until tracks.length() step 100) {
                val batch = JSONArray()
                for (i in start until minOf(start + 100, tracks.length())) batch.put(tracks.getJSONObject(i))
                webView.evaluateJavascript("window.musikyImport && window.musikyImport(" + batch.toString() + ",false)", null)
            }
            webView.evaluateJavascript("window.musikyImport && window.musikyImport([],true," + JSONObject.quote(message) + ")", null)
        }
    }
    private fun checkUpdates(manual: Boolean) {
        Thread {
            val release = AppUpdates.check(applicationContext, manual)
            if (release != null) AppUpdates.notify(applicationContext, release)
            handler.post {
                if (destroyed || isFinishing) return@post
                if (release != null) {
                    val p = getSharedPreferences("app_updates", MODE_PRIVATE)
                    if (manual || p.getLong("prompted", 0) != release.code) {
                        p.edit().putLong("prompted", release.code).apply()
                        AlertDialog.Builder(this).setTitle("MUSIKY update available").setMessage(release.name)
                            .setNegativeButton("Later", null).setPositiveButton("Update now") { _, _ ->
                                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.url))) }
                            }.show()
                    }
                } else if (manual) android.widget.Toast.makeText(this, "No newer release found (check your connection if offline)", android.widget.Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
        controllerFuture.addListener({
            if (!destroyed) {
                try {
                    val c = controllerFuture.get()
                    controller = c
                    activeToken = PlaybackService.queueToken
                    c.addListener(object : Player.Listener {
                        override fun onEvents(player: Player, events: Player.Events) = refreshSnapshot()
                    })
                    val commands = pending.toList()
                    pending.clear()
                    commands.forEach { runCatching { it(c) } }
                    refreshSnapshot()
                } catch (_: Exception) {
                    snapshot = """{"ready":false,"connectionError":true}"""
                }
            }
        }, mainExecutorCompat())

        webView = WebView(this)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.settings.allowFileAccess = true
        webView.settings.allowContentAccess = false
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.isForMainFrame && request.url.toString() != ASSET_URL
        }
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(PlaybackBridge(), "MusikyNative")
        setContentView(webView)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (backPending) return
                backPending = true
                webView.evaluateJavascript(
                    "(typeof window.musikyBack === 'function' && window.musikyBack())"
                ) { result ->
                    backPending = false
                    if (result != "true" && !destroyed) moveTaskToBack(true)
                }
            }
        })
        webView.loadUrl(ASSET_URL)
        AppUpdates.schedule(this)
    }

    private fun mainExecutorCompat() = java.util.concurrent.Executor { handler.post(it) }

    private fun withController(action: (MediaController) -> Unit) {
        handler.post {
            if (destroyed) return@post
            val c = controller
            if (c == null) pending.add(action)
            else {
                runCatching { action(c) }
                refreshSnapshot()
            }
        }
    }

    private fun refreshSnapshot() {
        val c = controller ?: return
        val items = JSONArray()
        for (i in 0 until c.mediaItemCount) items.put(c.getMediaItemAt(i).mediaId)
        val next = c.nextMediaItemIndex
        val duration = c.duration
        snapshot = JSONObject()
            .put("ready", true)
            .put("token", activeToken)
            .put("id", c.currentMediaItem?.mediaId ?: "")
            .put("items", items)
            .put("nextId", if (next in 0 until c.mediaItemCount) c.getMediaItemAt(next).mediaId else "")
            .put("position", c.currentPosition.coerceAtLeast(0L))
            .put("duration", if (duration == C.TIME_UNSET) 0L else duration.coerceAtLeast(0L))
            .put("paused", !c.playWhenReady || c.playerError != null || c.playbackState == Player.STATE_ENDED)
            .put("shuffle", c.shuffleModeEnabled)
            .put("repeat", c.repeatMode == Player.REPEAT_MODE_ONE)
            .put("speed", c.playbackParameters.speed.toDouble())
            .put("error", c.playerError?.errorCodeName ?: "")
            .toString()
    }

    private fun localFile(key: String, partial: Boolean = false): File {
        require(KEY_PATTERN.matches(key))
        return File(cacheDirAudio, key + if (partial) ".part" else ".audio")
    }

    private fun allowedAudioUri(candidate: Uri): Boolean {
        if (candidate.scheme != "content") return false
        // Only audio MediaStore entries or documents explicitly granted by the user.
        val media = candidate.authority == "media" && candidate.pathSegments.contains("audio") &&
            checkSelfPermission(audioPermission) == PackageManager.PERMISSION_GRANTED
        val granted = contentResolver.persistedUriPermissions.any { p ->
            p.isReadPermission && (p.uri == candidate || (DocumentsContract.isTreeUri(p.uri) &&
                p.uri.authority == candidate.authority && runCatching {
                    DocumentsContract.getTreeDocumentId(p.uri) == DocumentsContract.getTreeDocumentId(candidate)
                }.getOrDefault(false)))
        }
        return media || granted
    }
    private fun embeddedArtwork(uri: Uri): String {
        if (!allowedAudioUri(uri)) return ""
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            val bytes = retriever.embeddedPicture ?: return ""
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return ""
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 512) sample *= 2
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return ""
            try {
                val buffer = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 82, buffer)
                "data:image/jpeg;base64," + Base64.encodeToString(buffer.toByteArray(), Base64.NO_WRAP)
            } finally { bitmap.recycle() }
        } catch (_: Exception) { "" } finally { runCatching { retriever.release() } }
    }

    private fun mediaItem(o: JSONObject): MediaItem? {
        val source = o.optString("source")
        val uri = if (source.startsWith("musiky-local:")) {
            val file = localFile(source.removePrefix("musiky-local:"))
            if (!file.isFile) return null
            Uri.fromFile(file)
        } else if (source.startsWith("content://")) {
            val candidate = Uri.parse(source)
            if (!allowedAudioUri(candidate)) return null
            candidate
        } else {
            Uri.parse(source).takeIf { it.scheme == "https" && !it.host.isNullOrBlank() } ?: return null
        }
        val metadata = MediaMetadata.Builder().setTitle(o.optString("title")).setArtist(o.optString("artist"))
        val art = Uri.parse(o.optString("art"))
        if (art.scheme == "https") metadata.setArtworkUri(art)
        return MediaItem.Builder()
            .setMediaId(o.getString("id"))
            .setUri(uri)
            .setMediaMetadata(metadata.build())
            .build()
    }

    private fun parseItems(json: String): List<MediaItem> {
        val array = JSONArray(json)
        return (0 until array.length()).mapNotNull { i -> mediaItem(array.getJSONObject(i)) }
            .distinctBy { it.mediaId }
    }

    inner class PlaybackBridge {
        @JavascriptInterface fun offerNotifications() { handler.post { if (!destroyed) offerUpdatePermission() } }
        @JavascriptInterface fun requestArtwork(id: String, source: String) {
            if (destroyed || id.length > 4096 || source.length > 4096 || id != "l_native_" + source) return
            runCatching {
                artworkExecutor.execute {
                    val art = runCatching { embeddedArtwork(Uri.parse(source)) }.getOrDefault("")
                    handler.post {
                        if (!destroyed) webView.evaluateJavascript("window.musikyArtwork && window.musikyArtwork(" + JSONObject.quote(id) + "," + JSONObject.quote(art) + ")", null)
                    }
                }
            }
        }
        @JavascriptInterface fun scanLibrary() { handler.post {
            if (checkSelfPermission(audioPermission) == PackageManager.PERMISSION_GRANTED) { scanAudio(); offerUpdatePermission() }
            else audioRequest.launch(audioPermission)
        } }
        @JavascriptInterface fun importAudio() { handler.post {
            pickAudio.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "audio/*"; putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            })
        } }
        @JavascriptInterface fun importFolder() { handler.post {
            pickFolder.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
        } }
        @JavascriptInterface fun transitionSettings(): String {
            val p = getSharedPreferences("playback_transitions", MODE_PRIVATE)
            return JSONObject().put("gapless", p.getBoolean("gapless", true))
                .put("crossfade", p.getInt("crossfade", 0).coerceIn(0, 12)).toString()
        }
        @JavascriptInterface fun setTransition(kind: String, value: Int) = withController { c ->
            if (kind != "gapless" && kind != "crossfade") return@withController
            val request = c.sendCustomCommand(PlaybackService.TRANSITIONS_COMMAND, Bundle().apply {
                putString("kind", kind); putInt("value", value)
            })
            request.addListener({
                if (!destroyed) {
                    val ok = runCatching { request.get().resultCode == androidx.media3.session.SessionResult.RESULT_SUCCESS }.getOrDefault(false)
                    webView.evaluateJavascript("window.musikyTransitionResult && window.musikyTransitionResult(" + JSONObject.quote(kind) + "," + ok + ")", null)
                }
            }, mainExecutorCompat())
        }
        @JavascriptInterface fun effects(): String = PlaybackService.effectsState
        @JavascriptInterface fun setEffect(kind: String, band: Int, value: Int) = withController { c ->
            c.sendCustomCommand(PlaybackService.EFFECTS_COMMAND, Bundle().apply {
                putString("kind", kind); putInt("band", band); putInt("value", value)
            })
        }
        @JavascriptInterface fun checkUpdate() { handler.post { checkUpdates(true) } }
        @JavascriptInterface fun enableUpdateNotifications() { handler.post {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                notificationRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
            else startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
        } }

        // Offline tracks stay in IndexedDB; transfer only an app-private playable copy in small chunks.
        @JavascriptInterface fun stageStart(): String = runCatching {
            UUID.randomUUID().toString().also { localFile(it, true).createNewFile() }
        }.getOrDefault("")

        @JavascriptInterface fun stageChunk(key: String, chunk: String): Boolean = runCatching {
            require(chunk.length <= 400_000)
            val f = localFile(key, true)
            require(f.isFile)
            f.appendBytes(Base64.decode(chunk, Base64.DEFAULT))
            true
        }.getOrDefault(false)

        @JavascriptInterface fun stageFinish(key: String): Boolean = runCatching {
            val f = localFile(key, true)
            f.length() > 0L && f.renameTo(localFile(key))
        }.getOrDefault(false)

        @JavascriptInterface fun stageAbort(key: String) { runCatching { localFile(key, true).delete() } }

        @JavascriptInterface fun hasLocal(key: String): Boolean = runCatching { localFile(key).isFile }.getOrDefault(false)

        @JavascriptInterface fun state(): String {
            handler.post { if (!destroyed) refreshSnapshot() }
            return snapshot
        }

        @JavascriptInterface fun takePlayEvents(): String = JSONArray(PlaybackService.drainPlayEvents()).toString()

        @JavascriptInterface fun begin(token: String, json: String, selectedId: String, speed: Double, shuffle: Boolean, repeat: Boolean) {
            val items = runCatching { parseItems(json) }.getOrNull() ?: return
            val index = items.indexOfFirst { it.mediaId == selectedId }
            if (index < 0) return
            withController { c ->
                activeToken = token
                PlaybackService.queueToken = token
                c.setMediaItems(items, index, 0L)
                c.shuffleModeEnabled = shuffle
                c.repeatMode = if (repeat) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_ALL
                c.setPlaybackSpeed(speed.toFloat().coerceIn(0.1f, 2f))
                c.prepare()
                c.play()
            }
        }

        // Add newly available local/related tracks and mirror a drag reorder without restarting the song.
        @JavascriptInterface fun syncQueue(token: String, json: String) {
            val desired = runCatching { parseItems(json) }.getOrNull() ?: return
            withController { c ->
                if (token != activeToken) return@withController
                val order = (0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId }.toMutableList()
                val missing = desired.filterNot { it.mediaId in order }
                if (missing.isNotEmpty()) {
                    c.addMediaItems(missing)
                    order.addAll(missing.map { it.mediaId })
                }
                desired.forEachIndexed { target, item ->
                    val from = order.indexOf(item.mediaId)
                    if (from >= 0 && from != target) {
                        c.moveMediaItem(from, target)
                        order.add(target, order.removeAt(from))
                    }
                }
            }
        }

        // Remove only the app's offline copy. The original device audio is never deleted.
        @JavascriptInterface fun removeDownload(id: String, key: String) = withController { c ->
            if (c.currentMediaItem?.mediaId == id) c.pause()
            for (i in c.mediaItemCount - 1 downTo 0) {
                if (c.getMediaItemAt(i).mediaId == id) c.removeMediaItem(i)
            }
            if (key.isNotBlank()) runCatching { localFile(key).delete() }
        }

        @JavascriptInterface fun select(id: String) = withController { c ->
            val index = (0 until c.mediaItemCount).firstOrNull { c.getMediaItemAt(it).mediaId == id }
            if (index != null) {
                c.seekToDefaultPosition(index)
                if (c.playbackState == Player.STATE_IDLE) c.prepare()
                c.play()
            }
        }
        @JavascriptInterface fun play() = withController { c ->
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            if (c.playbackState == Player.STATE_ENDED) c.seekToDefaultPosition()
            c.play()
        }
        @JavascriptInterface fun pause() = withController { it.pause() }
        @JavascriptInterface fun seek(ms: Double) = withController { it.seekTo(ms.toLong().coerceAtLeast(0L)) }
        @JavascriptInterface fun next() = withController { it.seekToNextMediaItem() }
        @JavascriptInterface fun previous() = withController { c ->
            if (c.currentPosition > 3000L || !c.hasPreviousMediaItem()) c.seekTo(0L) else c.seekToPreviousMediaItem()
        }
        @JavascriptInterface fun speed(value: Double) = withController { it.setPlaybackSpeed(value.toFloat().coerceIn(0.1f, 2f)) }
        @JavascriptInterface fun shuffle(on: Boolean) = withController { it.shuffleModeEnabled = on }
        @JavascriptInterface fun repeat(on: Boolean) = withController { it.repeatMode = if (on) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_ALL }
        @JavascriptInterface fun sleepTimer(ms: Double) = withController { c ->
            c.sendCustomCommand(PlaybackService.SLEEP_COMMAND, Bundle().apply { putLong("delay", ms.toLong()) })
        }
    }

    override fun onResume() {
        super.onResume()
        checkUpdates(false)
        if (::webView.isInitialized) webView.evaluateJavascript("window.musikyRefreshNative && window.musikyRefreshNative()", null)
    }

    override fun onDestroy() {
        destroyed = true
        artworkExecutor.shutdownNow()
        pending.clear()
        handler.removeCallbacksAndMessages(null)
        if (::controllerFuture.isInitialized) MediaController.releaseFuture(controllerFuture)
        controller = null
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("MusikyNative")
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val ASSET_URL = "file:///android_asset/index.html"
        private val KEY_PATTERN = Regex("[0-9a-f-]{36}")
    }
}
