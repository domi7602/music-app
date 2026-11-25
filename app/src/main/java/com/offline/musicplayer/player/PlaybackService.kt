package com.offline.musicplayer.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.offline.musicplayer.MainActivity

class PlaybackService : MediaSessionService(), SleepTimerHost {

    companion object {
        private const val ERROR_BUDGET_WINDOW_MS = 30_000L
    }

    private var mediaSession: MediaSession? = null
    private lateinit var player: ExoPlayer
    private var consecutiveErrors: Int = 0
    private var lastPlaybackErrorAtMs: Long = 0L

    private val playerListener = object : Player.Listener {
        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            AudioEffectsController.attachToSession(this@PlaybackService, audioSessionId)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // Bei REPEAT_MODE_ONE feuert ExoPlayer REASON_REPEAT statt REASON_AUTO;
            // beide markieren ein reguläres Track-Ende für den Sleep-Timer.
            val isNaturalTrackEnd = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
            if (isNaturalTrackEnd && SleepTimerController.consumeEndOfTrackIfActive()) {
                player.pause()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED &&
                SleepTimerController.consumeEndOfTrackIfActive()
            ) {
                player.pause()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            // Fehlende Datei / Codec-Fehler: ExoPlayer fällt sonst stumm in
            // STATE_IDLE. Auto-Skip nur begrenzt ausführen, sonst entsteht bei
            // aktivem Repeat-Modus oder komplett defekter Queue eine Endlosschleife.
            // READY/onIsPlayingChanged setzen das Budget nicht zurück: Ein Codec kann
            // nach jedem Skip erneut READY melden und danach sofort scheitern.
            val now = android.os.SystemClock.elapsedRealtime()
            if (lastPlaybackErrorAtMs != 0L && now - lastPlaybackErrorAtMs >= ERROR_BUDGET_WINDOW_MS) {
                consecutiveErrors = 0
            }
            lastPlaybackErrorAtMs = now
            consecutiveErrors += 1
            val maxSkips = minOf(player.mediaItemCount.coerceAtLeast(1), 10)
            Log.w(
                "PlaybackService",
                "Wiedergabefehler ($consecutiveErrors/$maxSkips) — prüfe Auto-Skip",
                error
            )
            if (consecutiveErrors < maxSkips && player.hasNextMediaItem()) {
                val wasPlaying = player.isPlaying || player.playWhenReady
                player.seekToNextMediaItem()
                player.prepare()
                if (wasPlaying) player.play()
            } else {
                consecutiveErrors = 0
                lastPlaybackErrorAtMs = 0L
                player.pause()
            }
        }
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()

        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()

        // Visualizer-Tee: Passthrough-AudioProcessor in die Sink hängen,
        // PCM läuft unangetastet durch, daneben entsteht das Band-Spektrum.
        val visualizerTee = VisualizerTeeProcessor()
        val audioSink = DefaultAudioSink.Builder(this)
            .setAudioProcessors(arrayOf<AudioProcessor>(visualizerTee))
            .build()
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = audioSink
        }

        player = ExoPlayer.Builder(this, renderersFactory)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()

        val audioManager = getSystemService(AudioManager::class.java)
        val generatedSessionId = audioManager?.generateAudioSessionId() ?: AudioManager.ERROR
        if (generatedSessionId != AudioManager.ERROR && generatedSessionId > 0) {
            player.audioSessionId = generatedSessionId
        }
        player.setPlaybackSpeed(PlaybackStateStore.loadSpeed(this))

        player.addListener(playerListener)
        if (player.audioSessionId != C.AUDIO_SESSION_ID_UNSET && player.audioSessionId > 0) {
            AudioEffectsController.attachToSession(this, player.audioSessionId)
        }

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val sessionActivityPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivityPendingIntent)
            .build()

        SleepTimerController.attachHost(this)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val currentPlayer = mediaSession?.player
        if (currentPlayer == null ||
            !currentPlayer.playWhenReady ||
            currentPlayer.mediaItemCount == 0 ||
            currentPlayer.playbackState == Player.STATE_ENDED
        ) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        SleepTimerController.detachHost(this)
        SleepTimerController.cancel()
        AudioEffectsController.release()
        mediaSession?.run {
            PlaybackStateStore.persistFromPlayer(this@PlaybackService, player)
            player.removeListener(playerListener)
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }

    override fun isPlaying(): Boolean = ::player.isInitialized && player.isPlaying

    override fun setVolume(volume: Float) {
        if (::player.isInitialized) {
            player.volume = volume.coerceIn(0f, 1f)
        }
    }

    override fun pause() {
        if (::player.isInitialized) {
            player.pause()
        }
    }
}
