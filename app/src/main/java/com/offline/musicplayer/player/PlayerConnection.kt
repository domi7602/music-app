package com.offline.musicplayer.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.offline.musicplayer.model.RepeatModeOption
import com.offline.musicplayer.model.Song
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class QueueSnapshotItem(
    val index: Int,
    val mediaId: String,
    val title: String,
    val artist: String,
    val isCurrent: Boolean
)

data class PlaybackUiState(
    val currentMediaId: String? = null,
    val currentUri: String? = null,
    val currentTitle: String? = null,
    val currentArtist: String? = null,
    val currentAlbum: String? = null,
    val queueMediaIds: List<String> = emptyList(),
    val queueItems: List<QueueSnapshotItem> = emptyList(),
    val currentQueueIndex: Int = -1,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatModeOption = RepeatModeOption.OFF,
    val playbackSpeed: Float = 1.0f
)

class PlayerConnection(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var progressJob: Job? = null
    private val pendingActions = ArrayDeque<(MediaController) -> Unit>()
    private var hasExplicitPlayback = false
    private var hasAttemptedRestore = false

    private val _state = MutableStateFlow(
        PlaybackUiState(playbackSpeed = PlaybackStateStore.loadSpeed(appContext))
    )
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            syncFromPlayer(player)
            PlaybackStateStore.persistFromPlayer(appContext, player)
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            controller?.let(::syncFromPlayer)
        }
    }

    fun connect() {
        if (controllerFuture != null) return
        val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
        val future = MediaController.Builder(appContext, token).buildAsync()
        controllerFuture = future
        future.addListener(
            {
                runCatching {
                    val mediaController = future.get()
                    controller = mediaController
                    mediaController.addListener(playerListener)
                    while (pendingActions.isNotEmpty()) {
                        pendingActions.removeFirst().invoke(mediaController)
                    }
                    syncFromPlayer(mediaController)
                    startProgressPolling()
                }.onFailure { err ->
                    android.util.Log.e(
                        "PlayerConnection", "MediaController-Aufbau fehlgeschlagen", err
                    )
                    // Retry bei nächstem connect() erlauben, sonst wäre die App nach
                    // einem einzigen transienten Fehler dauerhaft ohne Steuerung
                    controllerFuture = null
                }
            },
            ContextCompat.getMainExecutor(appContext)
        )
    }

    fun disconnect() {
        controller?.let { PlaybackStateStore.persistFromPlayer(appContext, it) }
        progressJob?.cancel()
        progressJob = null
        pendingActions.clear()
        controller?.removeListener(playerListener)
        controller = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        // Scope NICHT canceln: ein späteres connect() launched den Progress-Poll
        // sonst auf einem bereits toten Scope (latent, heute ohne disconnect-Aufrufer)
    }

    private fun withController(action: (MediaController) -> Unit) {
        val current = controller
        if (current != null) {
            action(current)
        } else {
            pendingActions.add(action)
            connect()
        }
    }

    fun markExternalPlaybackPending() {
        hasExplicitPlayback = true
    }

    fun playSongs(
        songs: List<Song>,
        startIndex: Int = 0,
        shuffle: Boolean? = null,
        startPosMs: Long = 0L
    ) {
        if (songs.isEmpty()) return
        hasExplicitPlayback = true

        withController { player ->
            val safeIndex = startIndex.coerceIn(0, songs.lastIndex)
            val mediaItems = songs.map { it.toMediaItem() }
            // shuffle == null erhält den aktuell vom Nutzer gewählten Shuffle-Modus.
            if (shuffle != null) {
                player.shuffleModeEnabled = shuffle
            }
            val chosenIndex = if (shuffle == true && startIndex == 0) {
                songs.indices.random()
            } else {
                safeIndex
            }
            player.setMediaItems(mediaItems, chosenIndex, startPosMs.coerceAtLeast(0L))
            player.prepare()
            player.play()
            syncFromPlayer(player)
            PlaybackStateStore.persistFromPlayer(appContext, player)
        }
    }

    fun playExternalUri(
        uri: Uri,
        title: String,
        artist: String = "Lokale Datei",
        album: String = "Einzeldatei"
    ) {
        hasExplicitPlayback = true
        withController { player ->
            val item = MediaItem.Builder()
                .setMediaId("external:$uri")
                .setUri(uri)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(title)
                        .setArtist(artist)
                        .setAlbumTitle(album)
                        .build()
                )
                .build()
            player.shuffleModeEnabled = false
            player.setMediaItem(item)
            player.prepare()
            player.play()
            syncFromPlayer(player)
        }
    }

    fun restoreQueueIfEmpty(allSongs: List<Song>) {
        if (hasExplicitPlayback || hasAttemptedRestore || allSongs.isEmpty()) return
        hasAttemptedRestore = true

        val saved = PlaybackStateStore.loadState(appContext) ?: return
        val byId = allSongs.associateBy { it.id }
        val restoredSongs = ArrayList<Song>(saved.queueSongIds.size)
        var restoredIndex = 0
        saved.queueSongIds.forEachIndexed { idx, songId ->
            val song = byId[songId] ?: return@forEachIndexed
            // Positionsbasiertes Mapping statt indexOfFirst(): korrekt auch bei doppelten Songs.
            if (idx == saved.currentIndex) {
                restoredIndex = restoredSongs.size
            }
            restoredSongs.add(song)
        }
        if (restoredSongs.isEmpty()) return

        val action: (MediaController) -> Unit = { player ->
            if (player.mediaItemCount == 0 && !hasExplicitPlayback) {
                player.shuffleModeEnabled = saved.shuffleEnabled
                player.repeatMode = PlaybackStateStore.playerRepeatFromOption(saved.repeatMode)
                player.setPlaybackSpeed(saved.playbackSpeed)
                player.setMediaItems(
                    restoredSongs.map { it.toMediaItem() },
                    restoredIndex,
                    saved.positionMs
                )
                player.prepare()
                syncFromPlayer(player)
            }
        }

        val current = controller
        if (current != null) {
            action(current)
        } else if (pendingActions.isEmpty()) {
            pendingActions.add(action)
            connect()
        }
    }

    fun togglePlayPause() {
        val player = controller ?: return
        if (player.isPlaying) {
            player.pause()
        } else {
            if (player.playbackState == Player.STATE_ENDED) {
                player.seekTo(0L)
            }
            // Aus STATE_IDLE ist play() allein ein No-Op (z. B. nach einem
            // Player-Fehler). prepare() haelt den Player wieder an der Queue,
            // danach spielt play() tatsaechlich.
            if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) {
                player.prepare()
            }
            player.play()
        }
        PlaybackStateStore.persistFromPlayer(appContext, player)
    }

    fun next() {
        val player = controller ?: return
        if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem()
        } else if (player.mediaItemCount > 0) {
            player.seekTo(0, 0L)
        }
        if (!player.isPlaying) player.play()
    }

    /** Alle Queue-Slots mit genau dieser Media-ID entfernen (rückwärts, um Indizes stabil zu halten).
     *  Verhindert, dass bei einem Track-Wechsel während des Delete-Dialogs der falsche Track fliegt. */
    fun removeQueueItemsByMediaId(mediaId: String) {
        withController { player ->
            var removed = false
            for (idx in player.mediaItemCount - 1 downTo 0) {
                if (player.getMediaItemAt(idx).mediaId == mediaId) {
                    player.removeMediaItems(idx, idx + 1)
                    removed = true
                }
            }
            if (removed) {
                syncFromPlayer(player)
                PlaybackStateStore.persistFromPlayer(
                    appContext,
                    player,
                    clearQueueWhenEmpty = player.mediaItemCount == 0
                )
            }
        }
    }

    /** Aktuelles Queue-Item entfernen (Fallback-Kompatibilität). */
    fun removeCurrentQueueItem() {
        val player = controller ?: return
        val idx = player.currentMediaItemIndex
        if (idx >= 0 && idx < player.mediaItemCount) {
            player.removeMediaItems(idx, idx + 1)
            syncFromPlayer(player)
            PlaybackStateStore.persistFromPlayer(
                appContext,
                player,
                clearQueueWhenEmpty = player.mediaItemCount == 0
            )
        }
    }

    /** Threadsicherer Queue-Snapshot aus dem StateFlow (kein Main-Thread-Blockieren nötig). */
    fun queueItemsJson(): String {
        val items = _state.value.queueItems
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("index", item.index)
                    .put("title", item.title)
                    .put("artist", item.artist)
                    .put("isCurrent", item.isCurrent)
            )
        }
        return arr.toString()
    }

    fun moveQueueItem(from: Int, to: Int) {
        val player = controller ?: return
        if (from in 0 until player.mediaItemCount &&
            to in 0 until player.mediaItemCount &&
            from != to
        ) {
            player.moveMediaItem(from, to)
        }
    }

    fun removeQueueItemAt(index: Int) {
        val player = controller ?: return
        if (index in 0 until player.mediaItemCount) {
            player.removeMediaItems(index, index + 1)
            syncFromPlayer(player)
            PlaybackStateStore.persistFromPlayer(
                appContext,
                player,
                clearQueueWhenEmpty = player.mediaItemCount == 0
            )
        }
    }

    fun jumpToQueueItem(index: Int) {
        val player = controller ?: return
        if (index in 0 until player.mediaItemCount) {
            player.seekTo(index, 0L)
            if (!player.isPlaying) player.play()
        }
    }

    fun previous() {
        val player = controller ?: return
        if (player.currentPosition > 3000L || !player.hasPreviousMediaItem()) {
            player.seekTo(0L)
        } else {
            player.seekToPreviousMediaItem()
        }
    }

    fun seekTo(positionMs: Long) {
        val player = controller ?: return
        player.seekTo(positionMs.coerceAtLeast(0L))
        _state.value = _state.value.copy(positionMs = player.currentPosition.coerceAtLeast(0L))
        PlaybackStateStore.persistFromPlayer(appContext, player)
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        PlaybackStateStore.saveSpeed(appContext, clamped)
        _state.value = _state.value.copy(playbackSpeed = clamped)
        withController { player ->
            player.setPlaybackSpeed(clamped)
            syncFromPlayer(player)
        }
    }

    fun toggleShuffle() {
        withController { player ->
            player.shuffleModeEnabled = !player.shuffleModeEnabled
            syncFromPlayer(player)
            PlaybackStateStore.persistFromPlayer(appContext, player)
        }
    }

    fun setShuffleEnabled(enabled: Boolean) {
        _state.value = _state.value.copy(shuffleEnabled = enabled)
        withController { player ->
            if (player.shuffleModeEnabled != enabled) {
                player.shuffleModeEnabled = enabled
            }
            syncFromPlayer(player)
            PlaybackStateStore.persistFromPlayer(appContext, player)
        }
    }

    fun cycleRepeatMode() {
        withController { player ->
            player.repeatMode = when (player.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            syncFromPlayer(player)
            PlaybackStateStore.persistFromPlayer(appContext, player)
        }
    }

    fun setRepeatMode(mode: RepeatModeOption) {
        _state.value = _state.value.copy(repeatMode = mode)
        withController { player ->
            val target = PlaybackStateStore.playerRepeatFromOption(mode)
            if (player.repeatMode != target) {
                player.repeatMode = target
            }
            syncFromPlayer(player)
            PlaybackStateStore.persistFromPlayer(appContext, player)
        }
    }

    fun playQueueIndex(index: Int) {
        val player = controller ?: return
        if (index !in 0 until player.mediaItemCount) return
        player.seekTo(index, 0L)
        player.play()
    }

    fun addToQueueNext(song: Song) {
        hasExplicitPlayback = true
        withController { player ->
            val item = song.toMediaItem()
            if (player.mediaItemCount == 0) {
                player.setMediaItem(item)
                player.prepare()
                player.play()
            } else {
                val insertIndex = (player.currentMediaItemIndex + 1).coerceAtMost(player.mediaItemCount)
                player.addMediaItem(insertIndex, item)
            }
            syncFromPlayer(player)
            PlaybackStateStore.persistFromPlayer(appContext, player)
        }
    }

    fun addToQueueEnd(song: Song) {
        hasExplicitPlayback = true
        withController { player ->
            val item = song.toMediaItem()
            if (player.mediaItemCount == 0) {
                player.setMediaItem(item)
                player.prepare()
                player.play()
            } else {
                player.addMediaItem(item)
            }
            syncFromPlayer(player)
            PlaybackStateStore.persistFromPlayer(appContext, player)
        }
    }

    fun removeFromQueue(index: Int) {
        val player = controller ?: return
        if (index !in 0 until player.mediaItemCount) return
        player.removeMediaItem(index)
        syncFromPlayer(player)
        PlaybackStateStore.persistFromPlayer(
            appContext,
            player,
            clearQueueWhenEmpty = player.mediaItemCount == 0
        )
    }

    private fun startProgressPolling() {
        progressJob?.cancel()
        progressJob = scope.launch {
            var ticks = 0
            while (true) {
                val player = controller
                if (player != null) {
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    val dur = player.duration.takeIf { it > 0L } ?: _state.value.durationMs
                    if (pos != _state.value.positionMs || dur != _state.value.durationMs) {
                        _state.value = _state.value.copy(positionMs = pos, durationMs = dur)
                    }
                    if (player.isPlaying) {
                        ticks += 1
                        if (ticks >= 12) {
                            ticks = 0
                            PlaybackStateStore.persistFromPlayer(appContext, player)
                        }
                    }
                }
                delay(if (controller?.isPlaying == true) 250L else 600L)
            }
        }
    }

    private fun syncFromPlayer(player: Player) {
        val count = player.mediaItemCount
        val currentIdx = player.currentMediaItemIndex
        val queueIds = ArrayList<String>(count)
        val queueItems = ArrayList<QueueSnapshotItem>(count)
        for (idx in 0 until count) {
            val mi = player.getMediaItemAt(idx)
            queueIds.add(mi.mediaId)
            queueItems.add(
                QueueSnapshotItem(
                    index = idx,
                    mediaId = mi.mediaId,
                    title = mi.mediaMetadata.title?.toString() ?: mi.mediaId,
                    artist = mi.mediaMetadata.artist?.toString() ?: "",
                    isCurrent = idx == currentIdx
                )
            )
        }
        val currentItem = player.currentMediaItem

        _state.value = PlaybackUiState(
            currentMediaId = currentItem?.mediaId,
            currentUri = currentItem?.localConfiguration?.uri?.toString(),
            currentTitle = currentItem?.mediaMetadata?.title?.toString(),
            currentArtist = currentItem?.mediaMetadata?.artist?.toString(),
            currentAlbum = currentItem?.mediaMetadata?.albumTitle?.toString(),
            queueMediaIds = queueIds,
            queueItems = queueItems,
            currentQueueIndex = if (count > 0) currentIdx else -1,
            isPlaying = player.isPlaying,
            positionMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = player.duration.takeIf { it > 0L } ?: 0L,
            shuffleEnabled = player.shuffleModeEnabled,
            repeatMode = PlaybackStateStore.repeatOptionFromPlayer(player.repeatMode),
            playbackSpeed = player.playbackParameters.speed.coerceIn(0.5f, 2.0f)
        )
    }

    private fun Song.toMediaItem(): MediaItem {
        return MediaItem.Builder()
            .setMediaId(id.toString())
            .setUri(contentUri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(artist)
                    .setAlbumTitle(album)
                    .setArtworkUri(albumArtUri)
                    .build()
            )
            .build()
    }
}
