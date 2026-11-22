package com.offline.musicplayer.player

import android.os.SystemClock
import com.offline.musicplayer.model.SleepTimerMode
import com.offline.musicplayer.model.SleepTimerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

interface SleepTimerHost {
    fun isPlaying(): Boolean
    fun setVolume(volume: Float)
    fun pause()
}

object SleepTimerController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var timerJob: Job? = null
    private var host: SleepTimerHost? = null

    private val _state = MutableStateFlow(SleepTimerState())
    val state: StateFlow<SleepTimerState> = _state.asStateFlow()

    fun attachHost(timerHost: SleepTimerHost) {
        host = timerHost
    }

    fun detachHost(timerHost: SleepTimerHost) {
        if (host === timerHost) {
            host = null
        }
    }

    fun startCountdown(minutes: Int) {
        if (minutes <= 0) {
            cancel()
            return
        }
        timerJob?.cancel()
        host?.setVolume(1.0f)

        val totalMs = minutes * 60_000L
        // elapsedRealtime läuft im Suspend weiter (anders als CLOCK_MONOTONIC) und
        // springt nicht wie die Wanduhr — das richtige Uhrwerk für Sleep-Timer.
        val endTimeMs = SystemClock.elapsedRealtime() + totalMs
        _state.value = SleepTimerState(
            mode = SleepTimerMode.COUNTDOWN,
            remainingMs = totalMs,
            totalMs = totalMs
        )

        timerJob = scope.launch {
            while (true) {
                val remaining = (endTimeMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                _state.value = SleepTimerState(
                    mode = SleepTimerMode.COUNTDOWN,
                    remainingMs = remaining,
                    totalMs = totalMs
                )
                if (remaining <= 0L) break
                delay(500L)
            }

            val currentHost = host
            if (currentHost != null && currentHost.isPlaying()) {
                for (step in 10 downTo 1) {
                    currentHost.setVolume(step / 10f)
                    delay(120L)
                }
                currentHost.pause()
                delay(100L)
                currentHost.setVolume(1.0f)
            }

            _state.value = SleepTimerState()
        }
    }

    fun startEndOfTrack() {
        timerJob?.cancel()
        host?.setVolume(1.0f)
        _state.value = SleepTimerState(
            mode = SleepTimerMode.END_OF_TRACK,
            remainingMs = 0L,
            totalMs = 0L
        )
    }

    fun consumeEndOfTrackIfActive(): Boolean {
        if (_state.value.mode != SleepTimerMode.END_OF_TRACK) return false
        _state.value = SleepTimerState()
        return true
    }

    fun cancel() {
        timerJob?.cancel()
        timerJob = null
        host?.setVolume(1.0f)
        _state.value = SleepTimerState()
    }
}
