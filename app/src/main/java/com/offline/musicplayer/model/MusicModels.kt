package com.offline.musicplayer.model

import android.net.Uri

data class Song(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val durationMs: Long,
    val contentUri: Uri,
    val albumArtUri: Uri,
    val folderName: String,
    val folderPath: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateAddedSec: Long,
    val trackNumber: Int
) {
    val formatLabel: String
        get() {
            val ext = displayName.substringAfterLast('.', "").uppercase()
            if (ext.isNotBlank() && ext.length <= 5) return ext
            return when {
                mimeType.contains("flac", ignoreCase = true) -> "FLAC"
                mimeType.contains("mpeg", ignoreCase = true) -> "MP3"
                mimeType.contains("mp4", ignoreCase = true) || mimeType.contains("aac", ignoreCase = true) -> "M4A"
                mimeType.contains("wav", ignoreCase = true) -> "WAV"
                mimeType.contains("ogg", ignoreCase = true) -> "OGG"
                mimeType.contains("opus", ignoreCase = true) -> "OPUS"
                else -> "AUDIO"
            }
        }
}

data class Album(
    val id: Long,
    val name: String,
    val artist: String,
    val artworkUri: Uri,
    val sampleSongUri: Uri,
    val songs: List<Song>
)

data class Artist(
    val name: String,
    val albums: List<Album>,
    val songs: List<Song>
)

data class MusicFolder(
    val path: String,
    val name: String,
    val songs: List<Song>
)

data class Playlist(
    val id: Long,
    val name: String,
    val songIds: List<Long>,
    val createdAt: Long
)

enum class SortOption(val label: String) {
    TITLE_ASC("Titel A–Z"),
    ARTIST_ASC("Künstler A–Z"),
    DATE_ADDED_DESC("Zuletzt hinzugefügt"),
    DURATION_DESC("Längste zuerst")
}

enum class RepeatModeOption {
    OFF,
    ALL,
    ONE
}

enum class SleepTimerMode {
    OFF,
    COUNTDOWN,
    END_OF_TRACK
}

data class SleepTimerState(
    val mode: SleepTimerMode = SleepTimerMode.OFF,
    val remainingMs: Long = 0L,
    val totalMs: Long = 0L
)

data class EqBand(
    val index: Short,
    val centerFreqHz: Int,
    val levelMb: Short
)

data class EqualizerState(
    val available: Boolean = false,
    val enabled: Boolean = false,
    val minBandLevelMb: Short = -1500,
    val maxBandLevelMb: Short = 1500,
    val bands: List<EqBand> = emptyList(),
    val presets: List<String> = emptyList(),
    val selectedPresetIndex: Int = -1,
    val bassBoostAvailable: Boolean = false,
    val bassBoostStrength: Int = 0
)
