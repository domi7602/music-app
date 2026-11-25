package com.offline.musicplayer.player

import android.content.Context
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import com.offline.musicplayer.model.EqBand
import com.offline.musicplayer.model.EqualizerState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object AudioEffectsController {

    private const val PREFS_NAME = "klang_eq_prefs"
    private const val KEY_ENABLED = "eq_enabled"
    private const val KEY_PRESET = "eq_preset"
    private const val KEY_BANDS = "eq_bands"
    private const val KEY_BASS_BOOST = "bass_boost"

    private val lock = Any()
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var currentSessionId: Int = 0

    private val _state = MutableStateFlow(EqualizerState())
    val state: StateFlow<EqualizerState> = _state.asStateFlow()

    fun attachToSession(context: Context, audioSessionId: Int) {
        if (audioSessionId <= 0) return
        val appContext = context.applicationContext
        synchronized(lock) {
            if (currentSessionId == audioSessionId && equalizer != null) {
                return
            }
            releaseInternal()
            currentSessionId = audioSessionId

            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedEnabled = prefs.getBoolean(KEY_ENABLED, false)
            val savedPreset = prefs.getInt(KEY_PRESET, 0)
            val savedBands = parseSavedBands(prefs.getString(KEY_BANDS, null))
            val savedBass = prefs.getInt(KEY_BASS_BOOST, 0).coerceIn(0, 1000)

            val eq = runCatching { Equalizer(0, audioSessionId) }.getOrNull()
            val bb = runCatching { BassBoost(0, audioSessionId) }.getOrNull()

            equalizer = eq
            bassBoost = bb

            if (eq == null) {
                // Auch ein ggf. bereits erstelltes BassBoost wieder freigeben (kein Resource-Leak).
                releaseInternal()
                _state.value = EqualizerState(available = false)
                return
            }

            runCatching {
                val range = eq.bandLevelRange
                val minLevel = range[0]
                val maxLevel = range[1]
                val numBands = eq.numberOfBands.toInt()
                val numPresets = eq.numberOfPresets.toInt()
                val presets = (0 until numPresets).map { idx ->
                    eq.getPresetName(idx.toShort()).orEmpty().ifBlank { "Preset ${idx + 1}" }
                }

                var selectedPreset = -1
                if (savedPreset in 0 until numPresets) {
                    eq.usePreset(savedPreset.toShort())
                    selectedPreset = savedPreset
                } else if (savedBands.size == numBands) {
                    savedBands.forEachIndexed { idx, level ->
                        eq.setBandLevel(idx.toShort(), level.coerceIn(minLevel, maxLevel))
                    }
                    selectedPreset = -1
                } else if (numPresets > 0) {
                    eq.usePreset(0)
                    selectedPreset = 0
                }

                eq.enabled = savedEnabled

                val bassAvailable = bb?.strengthSupported == true
                if (bb != null && bassAvailable) {
                    bb.setStrength(savedBass.toShort())
                    bb.enabled = savedEnabled && savedBass > 0
                }

                publishStateLocked(
                    eq = eq,
                    selectedPreset = selectedPreset,
                    bassAvailable = bassAvailable,
                    bassStrength = savedBass
                )
            }.onFailure {
                releaseInternal()
                _state.value = EqualizerState(available = false)
            }
        }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        synchronized(lock) {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ENABLED, enabled)
                .apply()

            val eq = equalizer ?: return
            runCatching {
                eq.enabled = enabled
                val bb = bassBoost
                if (bb != null && bb.strengthSupported) {
                    bb.enabled = enabled && _state.value.bassBoostStrength > 0
                }
                _state.value = _state.value.copy(enabled = eq.enabled)
            }
        }
    }

    fun selectPreset(context: Context, presetIndex: Int) {
        val appContext = context.applicationContext
        synchronized(lock) {
            val eq = equalizer ?: return
            runCatching {
                if (presetIndex !in 0 until eq.numberOfPresets.toInt()) return
                eq.usePreset(presetIndex.toShort())
                val bands = readBandsLocked(eq)
                saveEqPrefs(
                    appContext,
                    enabled = eq.enabled,
                    presetIndex = presetIndex,
                    bands = bands.map { it.levelMb },
                    bassStrength = _state.value.bassBoostStrength
                )
                publishStateLocked(
                    eq = eq,
                    selectedPreset = presetIndex,
                    bassAvailable = _state.value.bassBoostAvailable,
                    bassStrength = _state.value.bassBoostStrength
                )
            }
        }
    }

    fun setBandLevel(context: Context, bandIndex: Short, levelMb: Short) {
        val appContext = context.applicationContext
        synchronized(lock) {
            val eq = equalizer ?: return
            runCatching {
                val range = eq.bandLevelRange
                val clamped = levelMb.coerceIn(range[0], range[1])
                eq.setBandLevel(bandIndex, clamped)
                val bands = readBandsLocked(eq)
                saveEqPrefs(
                    appContext,
                    enabled = eq.enabled,
                    presetIndex = -1,
                    bands = bands.map { it.levelMb },
                    bassStrength = _state.value.bassBoostStrength
                )
                publishStateLocked(
                    eq = eq,
                    selectedPreset = -1,
                    bassAvailable = _state.value.bassBoostAvailable,
                    bassStrength = _state.value.bassBoostStrength
                )
            }
        }
    }

    fun setBassBoost(context: Context, strength: Int) {
        val appContext = context.applicationContext
        val clamped = strength.coerceIn(0, 1000)
        synchronized(lock) {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_BASS_BOOST, clamped)
                .apply()

            val bb = bassBoost
            if (bb != null && bb.strengthSupported) {
                runCatching {
                    bb.setStrength(clamped.toShort())
                    bb.enabled = _state.value.enabled && clamped > 0
                }
            }
            _state.value = _state.value.copy(bassBoostStrength = clamped)
        }
    }

    fun reset(context: Context) {
        val appContext = context.applicationContext
        synchronized(lock) {
            val eq = equalizer ?: return
            runCatching {
                val numBands = eq.numberOfBands.toInt()
                for (i in 0 until numBands) {
                    eq.setBandLevel(i.toShort(), 0)
                }
                bassBoost?.let { bb ->
                    if (bb.strengthSupported) {
                        bb.setStrength(0)
                        bb.enabled = false
                    }
                }
                val bands = readBandsLocked(eq)
                saveEqPrefs(
                    appContext,
                    enabled = eq.enabled,
                    presetIndex = -1,
                    bands = bands.map { it.levelMb },
                    bassStrength = 0
                )
                publishStateLocked(
                    eq = eq,
                    selectedPreset = -1,
                    bassAvailable = _state.value.bassBoostAvailable,
                    bassStrength = 0
                )
            }
        }
    }

    fun release() {
        synchronized(lock) {
            releaseInternal()
            currentSessionId = 0
            // UI-Zustand zurücksetzen, damit kein veraltetes available=true nach Service-Destroy stehen bleibt.
            _state.value = EqualizerState(available = false)
        }
    }

    private fun releaseInternal() {
        runCatching { equalizer?.release() }
        runCatching { bassBoost?.release() }
        equalizer = null
        bassBoost = null
    }

    private fun readBandsLocked(eq: Equalizer): List<EqBand> {
        val count = eq.numberOfBands.toInt()
        return (0 until count).map { idx ->
            val shortIdx = idx.toShort()
            EqBand(
                index = shortIdx,
                centerFreqHz = eq.getCenterFreq(shortIdx) / 1000,
                levelMb = eq.getBandLevel(shortIdx)
            )
        }
    }

    private fun publishStateLocked(
        eq: Equalizer,
        selectedPreset: Int,
        bassAvailable: Boolean,
        bassStrength: Int
    ) {
        val range = eq.bandLevelRange
        val numPresets = eq.numberOfPresets.toInt()
        val presets = (0 until numPresets).map { idx ->
            eq.getPresetName(idx.toShort()).orEmpty().ifBlank { "Preset ${idx + 1}" }
        }
        _state.value = EqualizerState(
            available = true,
            enabled = eq.enabled,
            minBandLevelMb = range[0],
            maxBandLevelMb = range[1],
            bands = readBandsLocked(eq),
            presets = presets,
            selectedPresetIndex = selectedPreset,
            bassBoostAvailable = bassAvailable,
            bassBoostStrength = bassStrength
        )
    }

    private fun parseSavedBands(raw: String?): List<Short> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',').mapNotNull { it.trim().toShortOrNull() }
    }

    private fun saveEqPrefs(
        context: Context,
        enabled: Boolean,
        presetIndex: Int,
        bands: List<Short>,
        bassStrength: Int
    ) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putInt(KEY_PRESET, presetIndex)
            .putString(KEY_BANDS, bands.joinToString(","))
            .putInt(KEY_BASS_BOOST, bassStrength)
            .apply()
    }
}
