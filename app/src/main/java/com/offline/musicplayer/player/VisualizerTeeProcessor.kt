package com.offline.musicplayer.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Geteilter Zustand zwischen AudioProcessor (Playback-Thread) und Rust-Poll (JNI-Getter).
 * 24 Bandpegel im Bereich 0..1, ~30 Hz Aktualisierung.
 */
object VisualizerData {
    const val BANDS = 24

    private val levels = FloatArray(BANDS)

    @Synchronized
    fun push(newLevels: FloatArray) {
        if (newLevels.size == BANDS) {
            System.arraycopy(newLevels, 0, levels, 0, BANDS)
        }
    }

    @Synchronized
    fun snapshot(): FloatArray = levels.copyOf()
}

/**
 * Passthrough-AudioProcessor: PCM läuft unverändert durch die Pipeline,
 * nebenbei wird ein 24-Band-Spektrum (~40 Hz bis 16 kHz) berechnet und in
 * [VisualizerData] abgelegt. Läuft im Playback-Thread — die Analyse ist
 * eine 2048-Punkt-FFT mit ~30 Hz Dekimation (~20k Butterfly-Ops, trivial).
 */
@OptIn(UnstableApi::class)
class VisualizerTeeProcessor : BaseAudioProcessor() {

    companion object {
        private const val N = 2048
        private const val MIN_HZ = 40f
        private const val MAX_HZ = 16000f
        private const val FLOOR_DB = -60f
        private const val CEIL_DB = -5f
    }

    private var sampleRate = 0
    private var channels = 0
    private var enabled = false

    // Mono-Samplering
    private val ring = FloatArray(N)
    private var head = 0
    private var filled = 0
    private var samplesSinceAnalysis = 0

    // FFT-Arbeitsbuffer (wiederverwendet, keine Allokation pro Frame)
    private val re = FloatArray(N)
    private val im = FloatArray(N)
    private val hann = FloatArray(N).also {
        for (i in 0 until N) {
            // Hann-Fenster 0.5*(1-cos(2*pi*i/(N-1)))
            it[i] = (0.5f * (1.0f - kotlin.math.cos(2.0 * Math.PI * i / (N - 1)))).toFloat()
        }
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        // Reiner Passthrough — Ausgabeformat = Eingabeformat.
        enabled = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT
        sampleRate = inputAudioFormat.sampleRate
        channels = inputAudioFormat.channelCount
        android.util.Log.d("VizTee", "onConfigure: enabled=$enabled sr=$sampleRate ch=$channels")
        resetWindow()
        return inputAudioFormat
    }

    override fun onFlush() {
        resetWindow()
    }

    override fun onReset() {
        resetWindow()
    }

    private fun resetWindow() {
        head = 0
        filled = 0
        samplesSinceAnalysis = 0
        VisualizerData.push(FloatArray(VisualizerData.BANDS))
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (!loggedFirstInput) {
            loggedFirstInput = true
            android.util.Log.d("VizTee", "queueInput first: enabled=$enabled bytes=$remaining")
        }
        if (enabled && channels > 0) {
            analyze(inputBuffer.duplicate())
        }
        val out = replaceOutputBuffer(remaining)
        if (out !== inputBuffer) {
            out.put(inputBuffer)
            out.flip()
        } else {
            // Zero-Copy-Rückgabe: Media3 reicht den eigenen Output-Buffer als
            // nächsten Input zurück — put(auf sich selbst) wirft
            // IllegalArgumentException ("The source buffer is this buffer").
            // Die Daten stehen bereits ab Position 0, Limits stimmen; nur den
            // Input als konsumiert markieren (Pipeline-Kontrakt).
            inputBuffer.position(inputBuffer.limit())
        }
    }

    private var loggedFirstInput = false

    /** Liest den Buffer (ohne die Originalposition zu verändern) und sammelt Mono-Samples. */
    private fun analyze(probe: ByteBuffer) {
        probe.order(ByteOrder.LITTLE_ENDIAN)
        val shorts = probe.asShortBuffer()
        val frameCount = shorts.remaining() / channels
        for (f in 0 until frameCount) {
            var mono = 0f
            for (c in 0 until channels) {
                mono += shorts.get() / 32768f
            }
            mono /= channels
            ring[head] = mono
            head = (head + 1) % N
            if (filled < N) filled++
        }
        samplesSinceAnalysis += frameCount
        // ~30 Hz Dekimation
        if (filled >= N && sampleRate > 0 && samplesSinceAnalysis >= sampleRate / 30) {
            samplesSinceAnalysis = 0
            computeBands()
        }
    }

    private fun computeBands() {
        // Fenster anwenden (Ring -> lineare Buffer)
        for (i in 0 until N) {
            val s = ring[(head + i) % N]
            re[i] = s * hann[i]
            im[i] = 0f
        }
        fft(re, im)

        val nyquist = sampleRate / 2f
        val effectiveMaxHz = min(MAX_HZ, nyquist * 0.95f)
        if (nyquist <= 0f || effectiveMaxHz <= MIN_HZ) {
            VisualizerData.push(FloatArray(VisualizerData.BANDS))
            return
        }
        val ratio = (effectiveMaxHz / MIN_HZ).pow(1f / VisualizerData.BANDS)
        val out = FloatArray(VisualizerData.BANDS)
        val halfN = N / 2
        var edgeHz = MIN_HZ
        for (k in 0 until VisualizerData.BANDS) {
            val nextHz = edgeHz * ratio
            val loBin = (edgeHz / nyquist * halfN).toInt().coerceIn(1, halfN - 1)
            val hiBin = (nextHz / nyquist * halfN).toInt().coerceIn(loBin + 1, halfN)
            var mag = 0f
            for (b in loBin until hiBin) {
                mag += sqrt(re[b] * re[b] + im[b] * im[b])
            }
            mag /= (hiBin - loBin) * (N / 2f) // ~0..1 pro Bin (Fenster-Gain vernachlässigt)
            val db = 20f * log10(mag + 1e-9f)
            val norm = (db - FLOOR_DB) / (CEIL_DB - FLOOR_DB)
            out[k] = if (norm.isFinite()) norm.coerceIn(0f, 1f) else 0f
            edgeHz = nextHz
        }
        VisualizerData.push(out)
        if (System.nanoTime() - lastBandLog > 1_000_000_000L) {
            lastBandLog = System.nanoTime()
            android.util.Log.d("VizTee", "bands: ${out.take(4).map { "%.2f".format(it) }} max=${"%.2f".format(out.max())} sr=$sampleRate")
        }
    }

    private var lastBandLog = 0L

    /** In-Place Radix-2 FFT (N = Zweierpotenz). */
    private fun fft(re: FloatArray, im: FloatArray) {
        // Bit-Reversal
        var j = 0
        for (i in 1 until N) {
            var bit = N shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        // Butterfly-Phasen vorab (kleinster Speicherbedarf, keinerlei Allokation)
        var len = 2
        while (len <= N) {
            val ang = -2.0 * Math.PI / len
            val half = len / 2
            for (base in 0 until N step len) {
                var wr = 1.0
                var wi = 0.0
                val stepRe = kotlin.math.cos(ang)
                val stepIm = kotlin.math.sin(ang)
                for (k in 0 until half) {
                    val ur = re[base + k]
                    val ui = im[base + k]
                    val vr = (re[base + k + half] * wr - im[base + k + half] * wi).toFloat()
                    val vi = (re[base + k + half] * wi + im[base + k + half] * wr).toFloat()
                    re[base + k] = ur + vr
                    im[base + k] = ui + vi
                    re[base + k + half] = ur - vr
                    im[base + k + half] = ui - vi
                    val nwr = wr * stepRe - wi * stepIm
                    wi = wr * stepIm + wi * stepRe
                    wr = nwr
                }
            }
            len = len shl 1
        }
    }
}
