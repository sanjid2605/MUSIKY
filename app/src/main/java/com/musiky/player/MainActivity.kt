package com.musiky.player

import android.content.ComponentName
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
    private var destroyed = false
    private val cacheDirAudio by lazy { File(cacheDir, "musiky-native-audio").apply { mkdirs() } }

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

    private fun mediaItem(o: JSONObject): MediaItem? {
        val source = o.optString("source")
        val uri = if (source.startsWith("musiky-local:")) {
            val file = localFile(source.removePrefix("musiky-local:"))
            if (!file.isFile) return null
            Uri.fromFile(file)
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
        if (::webView.isInitialized) webView.evaluateJavascript("window.musikyRefreshNative && window.musikyRefreshNative()", null)
    }

    override fun onDestroy() {
        destroyed = true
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
