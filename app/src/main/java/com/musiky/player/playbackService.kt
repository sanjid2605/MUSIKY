package com.musiky.player

import android.app.PendingIntent
import android.media.audiofx.Equalizer
import android.media.audiofx.BassBoost
import org.json.JSONObject
import org.json.JSONArray
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.exoplayer.source.ShuffleOrder
import kotlin.math.abs
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var mediaSession: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    private var sleepTask: Runnable? = null
    private lateinit var activePlayer: ExoPlayer
    private var gapTask: Runnable? = null
    private var gapless = true
    private var crossfadeMs = 0L
    private var pendingHistoryId: String? = null
    private var attemptedTrack: String? = null
    private var fade: Fade? = null
    private var tickScheduled = false
    private var shuttingDown = false

    private class Fade(
        val outgoing: ExoPlayer,
        val incoming: ExoPlayer,
        val items: List<MediaItem>,
        val from: Int,
        val to: Int,
        val speed: Float,
        val repeatMode: Int,
        val shuffle: Boolean,
        val originalVolume: Float
    ) {
        var started = false
        var audible = false
        var durationMs = 0L
        var startPosition = 0L
        var startedAt = 0L
        var eq: Equalizer? = null
        var bass: BassBoost? = null
        var listener: Player.Listener? = null
        fun releaseEffects() {
            runCatching { eq?.release() }; runCatching { bass?.release() }
            eq = null; bass = null
        }
    }
    private val ticker = Runnable {
        tickScheduled = false
        if (!shuttingDown) {
            runCatching { transitionTick() }.onFailure { cancelFade() }
            scheduleTick()
        }
    }

    private fun buildPlayer(focus: Boolean) = ExoPlayer.Builder(this)
        .setAudioAttributes(AudioAttributes.DEFAULT, focus)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build()

    private fun configureTransitionMode(p: ExoPlayer) {
        p.setPauseAtEndOfMediaItems(!gapless && crossfadeMs == 0L)
    }

    private fun cancelGap() {
        gapTask?.let(handler::removeCallbacks)
        gapTask = null
    }

    private fun scheduleTick() {
        if (shuttingDown || tickScheduled || !::activePlayer.isInitialized || crossfadeMs == 0L) return
        if (!activePlayer.playWhenReady || activePlayer.playbackState == Player.STATE_IDLE ||
            activePlayer.playbackState == Player.STATE_ENDED) return
        tickScheduled = true
        handler.postDelayed(ticker, if (fade?.started == true) 40L else 150L)
    }

    private fun cancelFade() {
        val f = fade ?: return
        fade = null
        runCatching { f.outgoing.volume = f.originalVolume }
        f.listener?.let { runCatching { f.incoming.removeListener(it) } }
        f.releaseEffects()
        runCatching { f.incoming.release() }
    }

    private fun playlist(p: ExoPlayer) = (0 until p.mediaItemCount).map { p.getMediaItemAt(it) }

    private fun prepareFade(p: ExoPlayer, next: Int): Fade? {
        val items = playlist(p)
        val q = buildPlayer(false)
        val f = Fade(p, q, items, p.currentMediaItemIndex, next, p.playbackParameters.speed,
            p.repeatMode, p.shuffleModeEnabled, p.volume)
        fade = f
        try {
            q.volume = 0f
            q.setMediaItems(items, next, 0L)
            if (p.shuffleModeEnabled) {
                val timeline = p.currentTimeline
                val order = IntArray(items.size)
                var index = timeline.getFirstWindowIndex(true)
                for (i in order.indices) {
                    require(index in items.indices)
                    order[i] = index
                    index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true)
                }
                q.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order, SystemClock.elapsedRealtime()))
            }
            q.shuffleModeEnabled = p.shuffleModeEnabled
            q.repeatMode = p.repeatMode
            q.playbackParameters = p.playbackParameters
            configureTransitionMode(q)
            val l = object : Player.Listener {
                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    if (fade === f) attachIncomingEffects(f, audioSessionId)
                }
            }
            f.listener = l
            q.addListener(l)
            attachIncomingEffects(f, q.audioSessionId)
            q.prepare()
            return f
        } catch (_: Exception) {
            cancelFade()
            return null
        }
    }

    private fun sameTransition(f: Fade, p: ExoPlayer): Boolean =
        p === f.outgoing && p.currentMediaItemIndex == f.from && p.nextMediaItemIndex == f.to &&
            p.shuffleModeEnabled == f.shuffle && p.repeatMode == f.repeatMode &&
            abs(p.playbackParameters.speed - f.speed) < 0.001f &&
            p.mediaItemCount == f.items.size && f.items.indices.all { p.getMediaItemAt(it) == f.items[it] }

    private fun transitionTick() {
        val p = activePlayer
        if (crossfadeMs <= 0 || !p.isPlaying || p.repeatMode == Player.REPEAT_MODE_ONE ||
            p.mediaItemCount < 2 || p.duration == C.TIME_UNSET || p.duration <= 0 ||
            p.nextMediaItemIndex !in 0 until p.mediaItemCount ||
            p.nextMediaItemIndex == p.currentMediaItemIndex) {
            cancelFade()
            return
        }
        val speed = p.playbackParameters.speed.coerceAtLeast(0.1f)
        val remaining = ((p.duration - p.currentPosition).coerceAtLeast(0L) / speed).toLong()
        val id = p.currentMediaItem?.mediaId ?: return
        var candidate = fade
        if (candidate != null && !sameTransition(candidate, p)) {
            cancelFade()
            candidate = null
            attemptedTrack = null
        }
        if (candidate == null) {
            if (remaining > crossfadeMs + 8000L || remaining < 500L || attemptedTrack == id) return
            attemptedTrack = id
            candidate = prepareFade(p, p.nextMediaItemIndex) ?: return
        }
        val f = candidate ?: return
        val q = f.incoming
        if (q.playerError != null || q.currentMediaItemIndex != f.to) { cancelFade(); return }
        if (!f.started) {
            if (remaining > crossfadeMs) return
            if (remaining < 450L) { cancelFade(); return }
            if (q.playbackState != Player.STATE_READY) return
            if (q.duration != C.TIME_UNSET && q.duration / speed <= remaining + 500L) {
                cancelFade(); return
            }
            f.started = true
            f.startedAt = SystemClock.elapsedRealtime()
            q.play()
            return
        }
        if (!q.isPlaying) {
            if (f.audible || remaining < 300L || SystemClock.elapsedRealtime() - f.startedAt > 1500L) cancelFade()
            return
        }
        if (!f.audible) {
            if (remaining < 350L) { cancelFade(); return }
            f.audible = true
            f.startPosition = p.currentPosition
            f.durationMs = remaining.coerceAtLeast(1L)
        }
        val elapsed = ((p.currentPosition - f.startPosition).coerceAtLeast(0L) / speed).toLong()
        val progress = (elapsed.toFloat() / f.durationMs).coerceIn(0f, 1f)
        p.volume = f.originalVolume * (1f - progress)
        q.volume = f.originalVolume * progress
        if (remaining <= 130L || progress >= 0.99f) promoteFade(f)
    }

    private fun promoteFade(f: Fade) {
        if (fade !== f || !f.incoming.isPlaying || !sameTransition(f, activePlayer)) return
        val old = f.outgoing
        val next = f.incoming
        val session = mediaSession ?: return
        fade = null
        f.listener?.let { next.removeListener(it) }
        old.removeListener(activeListener)
        try {
            session.setPlayer(next)
        } catch (_: Exception) {
            old.addListener(activeListener)
            old.volume = f.originalVolume
            f.releaseEffects()
            next.release()
            return
        }
        activePlayer = next
        try {
            old.pause()
            old.setAudioAttributes(AudioAttributes.DEFAULT, false)
            next.volume = f.originalVolume
            next.setAudioAttributes(AudioAttributes.DEFAULT, true)
            f.releaseEffects()
            attachEffects(next.audioSessionId)
            next.addListener(activeListener)
            pendingHistoryId = next.currentMediaItem?.mediaId
            recordStarted(next)
            attemptedTrack = null
        } finally {
            old.release()
        }
    }

    private fun attachIncomingEffects(f: Fade, id: Int) {
        f.releaseEffects()
        if (id <= 0) return
        f.eq = runCatching { Equalizer(0, id) }.getOrNull()
        f.bass = runCatching { BassBoost(0, id) }.getOrNull()
        configureEffects(f.eq, f.bass)
    }

    private fun recordStarted(p: Player) {
        val id = pendingHistoryId ?: return
        if (p.isPlaying && p.currentMediaItem?.mediaId == id) {
            pendingHistoryId = null
            synchronized(playEvents) { playEvents.addLast(id) }
        }
    }

    private val activeListener = object : Player.Listener {
        override fun onAudioSessionIdChanged(audioSessionId: Int) { attachEffects(audioSessionId) }
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            cancelFade()
            attemptedTrack = null
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) pendingHistoryId = mediaItem?.mediaId
        }
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
                cancelFade()
                attemptedTrack = null
                cancelGap()
            }
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) {
                cancelFade()
                attemptedTrack = null
                cancelGap()
                if (!gapless && crossfadeMs == 0L && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM &&
                    (activePlayer.hasNextMediaItem() || activePlayer.repeatMode == Player.REPEAT_MODE_ONE) && activePlayer.playerError == null) {
                    val p = activePlayer
                    gapTask = Runnable {
                        gapTask = null
                        if (!shuttingDown && p === activePlayer && !p.playWhenReady && p.playerError == null) p.play()
                    }.also { handler.postDelayed(it, 350L) }
                }
            } else cancelGap()
        }
        override fun onEvents(player: Player, events: Player.Events) {
            if (player !== activePlayer) return
            if (!player.isPlaying || fade?.let { !sameTransition(it, activePlayer) } == true) cancelFade()
            recordStarted(player)
            scheduleTick()
        }
    }

    private fun updateTransitionSettings(kind: String, value: Int) {
        cancelFade()
        attemptedTrack = null
        val resumeGap = gapTask != null
        cancelGap()
        if (kind == "gapless") gapless = value != 0
        if (kind == "crossfade") crossfadeMs = value.coerceIn(0, 12) * 1000L
        getSharedPreferences("playback_transitions", MODE_PRIVATE).edit()
            .putBoolean("gapless", gapless).putInt("crossfade", (crossfadeMs / 1000L).toInt()).apply()
        configureTransitionMode(activePlayer)
        if (resumeGap) activePlayer.play()
        scheduleTick()
    }

    private var eq: Equalizer? = null
    private var bass: BassBoost? = null
    private fun attachEffects(id: Int) {
        runCatching { eq?.release() }; runCatching { bass?.release() }
        eq = null; bass = null
        if (id <= 0) { effectsState = "{}"; return }
        eq = runCatching { Equalizer(0, id) }.getOrNull()
        bass = runCatching { BassBoost(0, id) }.getOrNull()
        applyEffects()
    }
    private fun applyEffects() {
        effectsState = configureEffects(eq, bass)
        fade?.let { configureEffects(it.eq, it.bass) }
    }

    private fun configureEffects(eq: Equalizer?, bass: BassBoost?): String {
        val p = getSharedPreferences("audio_effects", MODE_PRIVATE)
        val state = JSONObject()
        runCatching { eq?.let { e ->
            val range = e.bandLevelRange
            val bands = JSONArray()
            for (i in 0 until e.numberOfBands.toInt()) {
                val level = p.getInt("band_$i", 0).coerceIn(range[0].toInt(), range[1].toInt())
                e.setBandLevel(i.toShort(), level.toShort())
                bands.put(JSONObject().put("hz", e.getCenterFreq(i.toShort()) / 1000)
                    .put("value", e.getBandLevel(i.toShort()).toInt()))
            }
            e.setEnabled(p.getBoolean("eq", false))
            state.put("eq", e.enabled).put("bands", bands).put("min", range[0].toInt()).put("max", range[1].toInt())
        } }
        runCatching { bass?.let { b ->
            if (b.strengthSupported) b.setStrength(p.getInt("bass", 0).coerceIn(0, 1000).toShort())
            b.setEnabled(p.getInt("bass", 0) > 0)
            state.put("bass", if (b.enabled) b.roundedStrength.toInt() else 0).put("bassAdjustable", b.strengthSupported)
        } }
        return state.toString()
    }

    override fun onCreate() {
        super.onCreate()
        val settings = getSharedPreferences("playback_transitions", MODE_PRIVATE)
        gapless = settings.getBoolean("gapless", true)
        crossfadeMs = settings.getInt("crossfade", 0).coerceIn(0, 12) * 1000L
        val player = buildPlayer(true)
        activePlayer = player
        player.repeatMode = Player.REPEAT_MODE_ALL
        configureTransitionMode(player)
        player.addListener(activeListener)
        attachEffects(player.audioSessionId)
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(openApp)
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                    if (controller.packageName != packageName) return super.onConnect(session, controller)
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                            .add(SLEEP_COMMAND).add(EFFECTS_COMMAND).add(TRANSITIONS_COMMAND).build())
                        .build()
                }
                @Suppress("DEPRECATION")
                override fun onPlayerCommandRequest(session: MediaSession, controller: MediaSession.ControllerInfo, playerCommand: Int): Int {
                    if (playerCommand == Player.COMMAND_PLAY_PAUSE || playerCommand == Player.COMMAND_STOP ||
                        playerCommand == Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM || playerCommand == Player.COMMAND_SEEK_TO_DEFAULT_POSITION ||
                        playerCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM || playerCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM ||
                        playerCommand == Player.COMMAND_SEEK_TO_NEXT || playerCommand == Player.COMMAND_SEEK_TO_PREVIOUS ||
                        playerCommand == Player.COMMAND_SEEK_TO_MEDIA_ITEM) {
                        cancelGap()
                        cancelFade()
                        attemptedTrack = null
                    }
                    return super.onPlayerCommandRequest(session, controller, playerCommand)
                }
                override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
                    if (controller.packageName != packageName) return super.onCustomCommand(session, controller, customCommand, args)
                    if (customCommand.customAction == TRANSITIONS_COMMAND.customAction) {
                        val kind = args.getString("kind")
                        if (kind != "gapless" && kind != "crossfade") return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                        updateTransitionSettings(kind, args.getInt("value"))
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    if (customCommand.customAction == EFFECTS_COMMAND.customAction) {
                        val p = getSharedPreferences("audio_effects", MODE_PRIVATE).edit()
                        when (args.getString("kind")) {
                            "eq" -> p.putBoolean("eq", args.getInt("value") != 0)
                            "band" -> p.putInt("band_" + args.getInt("band"), args.getInt("value"))
                            "bass" -> p.putInt("bass", args.getInt("value").coerceIn(0, 1000))
                        }
                        p.apply()
                        applyEffects()
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    if (customCommand.customAction != SLEEP_COMMAND.customAction) return super.onCustomCommand(session, controller, customCommand, args)
                    sleepTask?.let(handler::removeCallbacks)
                    sleepTask = null
                    val delay = args.getLong("delay")
                    if (delay > 0) {
                        sleepTask = Runnable {
                            cancelGap()
                            cancelFade()
                            activePlayer.pause()
                            activePlayer.seekTo(0L)
                            sleepTask = null
                        }.also { handler.postDelayed(it, delay) }
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            })
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onDestroy() {
        shuttingDown = true
        handler.removeCallbacksAndMessages(null)
        cancelGap()
        cancelFade()
        runCatching { eq?.release() }; runCatching { bass?.release() }; effectsState = "{}"
        mediaSession?.let {
            it.player.release()
            it.release()
        }
        mediaSession = null
        super.onDestroy()
    }

    companion object {
        var queueToken = ""
        @Volatile var effectsState = "{}"
        val EFFECTS_COMMAND = SessionCommand("com.musiky.player.AUDIO_EFFECTS", Bundle.EMPTY)
        val TRANSITIONS_COMMAND = SessionCommand("com.musiky.player.AUDIO_TRANSITIONS", Bundle.EMPTY)
        val SLEEP_COMMAND = SessionCommand("com.musiky.player.SLEEP_TIMER", Bundle.EMPTY)
        private val playEvents = java.util.ArrayDeque<String>()
        fun drainPlayEvents(): List<String> = synchronized(playEvents) {
            val events = playEvents.toList()
            playEvents.clear()
            events
        }
    }
}
