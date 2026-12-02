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
        effectsState = state.toString()
    }

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.repeatMode = Player.REPEAT_MODE_ALL
        player.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) { attachEffects(audioSessionId) }
            private var pendingHistoryId: String? = null
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                    pendingHistoryId = mediaItem?.mediaId
                }
            }
            override fun onEvents(player: Player, events: Player.Events) {
                val id = pendingHistoryId ?: return
                // Do not count failed preparation, skipped loading or a paused track.
                if (player.isPlaying && player.currentMediaItem?.mediaId == id) {
                    pendingHistoryId = null
                    synchronized(playEvents) { playEvents.addLast(id) }
                }
            }
        })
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
                            .add(SLEEP_COMMAND).add(EFFECTS_COMMAND).build())
                        .build()
                }
                override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
                    if (controller.packageName != packageName) return super.onCustomCommand(session, controller, customCommand, args)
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
                            player.pause()
                            player.seekTo(0L)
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
        handler.removeCallbacksAndMessages(null)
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
        val SLEEP_COMMAND = SessionCommand("com.musiky.player.SLEEP_TIMER", Bundle.EMPTY)
        private val playEvents = java.util.ArrayDeque<String>()
        fun drainPlayEvents(): List<String> = synchronized(playEvents) {
            val events = playEvents.toList()
            playEvents.clear()
            events
        }
    }
}
