package com.offline.musicplayer.ui.util

import java.util.Locale

fun formatDuration(durationMs: Long): String {
    if (durationMs <= 0L) return "0:00"
    val totalSeconds = durationMs / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.getDefault(), "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.getDefault(), "%d:%02d", minutes, seconds)
    }
}

fun formatFrequency(freqHz: Int): String {
    return if (freqHz >= 1000) {
        val khz = freqHz / 1000f
        if (khz % 1f == 0f) {
            "${khz.toInt()} kHz"
        } else {
            String.format(Locale.getDefault(), "%.1f kHz", khz)
        }
    } else {
        "$freqHz Hz"
    }
}

fun formatDb(levelMb: Short): String {
    val db = levelMb / 100f
    return String.format(Locale.getDefault(), "%+.1f dB", db)
}

fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return "0 KB"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) {
        String.format(Locale.getDefault(), "%.1f MB", mb)
    } else {
        "${(bytes / 1024L).coerceAtLeast(1L)} KB"
    }
}

fun formatSpeed(speed: Float): String {
    val rounded = (speed * 100f).toInt()
    return if (rounded % 10 == 0) {
        String.format(Locale.US, "%.1fx", speed)
    } else {
        String.format(Locale.US, "%.2fx", speed)
    }
}
