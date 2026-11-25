package com.offline.musicplayer.player

import android.content.Context
import androidx.media3.common.Player
import com.offline.musicplayer.model.RepeatModeOption

data class SavedPlaybackState(
    val queueSongIds: List<Long>,
    val currentIndex: Int,
    val positionMs: Long,
    val shuffleEnabled: Boolean,
    val repeatMode: RepeatModeOption,
    val playbackSpeed: Float
)

object PlaybackStateStore {

    private const val PREFS_NAME = "klang_playback_state"
    private const val KEY_QUEUE_IDS = "queue_ids"
    private const val KEY_CURRENT_INDEX = "current_index"
    private const val KEY_POSITION_MS = "position_ms"
    private const val KEY_SHUFFLE = "shuffle_enabled"
    private const val KEY_REPEAT = "repeat_mode"
    private const val KEY_SPEED = "playback_speed"

    fun repeatOptionFromPlayer(playerRepeatMode: Int): RepeatModeOption {
        return when (playerRepeatMode) {
            Player.REPEAT_MODE_ALL -> RepeatModeOption.ALL
            Player.REPEAT_MODE_ONE -> RepeatModeOption.ONE
            else -> RepeatModeOption.OFF
        }
    }

    fun playerRepeatFromOption(option: RepeatModeOption): Int {
        return when (option) {
            RepeatModeOption.ALL -> Player.REPEAT_MODE_ALL
            RepeatModeOption.ONE -> Player.REPEAT_MODE_ONE
            RepeatModeOption.OFF -> Player.REPEAT_MODE_OFF
        }
    }

    fun persistFromPlayer(
        context: Context,
        player: Player,
        clearQueueWhenEmpty: Boolean = false
    ) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (player.mediaItemCount == 0) {
            // Initialer Service-State und onDestroy vor Restore dürfen die gespeicherte
            // Queue nicht löschen. Nur das bewusste Entfernen des letzten Items setzt true.
            if (clearQueueWhenEmpty) {
                prefs.edit()
                    .remove(KEY_QUEUE_IDS)
                    .remove(KEY_CURRENT_INDEX)
                    .remove(KEY_POSITION_MS)
                    .putBoolean(KEY_SHUFFLE, player.shuffleModeEnabled)
                    .putInt(KEY_REPEAT, repeatOptionFromPlayer(player.repeatMode).ordinal)
                    .putFloat(KEY_SPEED, player.playbackParameters.speed.coerceIn(0.5f, 2.0f))
                    .apply()
            }
            return
        }

        val rawIndex = player.currentMediaItemIndex
        if (rawIndex !in 0 until player.mediaItemCount) return
        val ids = ArrayList<Long>(player.mediaItemCount)
        var validIndex = 0
        for (idx in 0 until player.mediaItemCount) {
            val id = player.getMediaItemAt(idx).mediaId.toLongOrNull() ?: continue
            // Positionsbasiertes Mapping statt indexOf(): funktioniert auch bei Duplikaten in der Queue.
            if (idx == rawIndex) {
                validIndex = ids.size
            }
            ids.add(id)
        }
        if (ids.isEmpty()) return

        prefs.edit()
            .putString(KEY_QUEUE_IDS, ids.joinToString(","))
            .putInt(KEY_CURRENT_INDEX, validIndex.coerceIn(0, ids.lastIndex))
            .putLong(KEY_POSITION_MS, player.currentPosition.coerceAtLeast(0L))
            .putBoolean(KEY_SHUFFLE, player.shuffleModeEnabled)
            .putInt(KEY_REPEAT, repeatOptionFromPlayer(player.repeatMode).ordinal)
            .putFloat(KEY_SPEED, player.playbackParameters.speed.coerceIn(0.5f, 2.0f))
            .apply()
    }

    fun saveSpeed(context: Context, speed: Float) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_SPEED, speed.coerceIn(0.5f, 2.0f))
            .apply()
    }

    fun loadSpeed(context: Context): Float {
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_SPEED, 1.0f)
            .coerceIn(0.5f, 2.0f)
    }

    fun loadState(context: Context): SavedPlaybackState? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawIds = prefs.getString(KEY_QUEUE_IDS, null).orEmpty()
        if (rawIds.isBlank()) return null

        val ids = rawIds.split(',').mapNotNull { it.trim().toLongOrNull() }
        if (ids.isEmpty()) return null

        val index = prefs.getInt(KEY_CURRENT_INDEX, 0).coerceIn(0, ids.lastIndex)
        val positionMs = prefs.getLong(KEY_POSITION_MS, 0L).coerceAtLeast(0L)
        val shuffle = prefs.getBoolean(KEY_SHUFFLE, false)
        val repeatOrdinal = prefs.getInt(KEY_REPEAT, RepeatModeOption.OFF.ordinal)
        val repeatMode = RepeatModeOption.entries.getOrElse(repeatOrdinal) { RepeatModeOption.OFF }
        val speed = prefs.getFloat(KEY_SPEED, 1.0f).coerceIn(0.5f, 2.0f)

        return SavedPlaybackState(
            queueSongIds = ids,
            currentIndex = index,
            positionMs = positionMs,
            shuffleEnabled = shuffle,
            repeatMode = repeatMode,
            playbackSpeed = speed
        )
    }
}
