package com.offline.musicplayer

import android.Manifest
import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.offline.musicplayer.data.MusicRepository
import com.offline.musicplayer.model.RepeatModeOption
import com.offline.musicplayer.model.Song
import com.offline.musicplayer.player.AudioEffectsController
import com.offline.musicplayer.player.PlayerConnection
import com.offline.musicplayer.player.SleepTimerController
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

object AndroidBridge {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var playerConnection: PlayerConnection? = null

    @Volatile
    var pendingExternalAudioUri: String? = null

    @JvmStatic
    fun getFilesDir(context: Context): String {
        appContext = context.applicationContext
        return context.filesDir.absolutePath
    }

    @JvmStatic
    fun hasAudioPermission(context: Context): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    // Echte Activity-Referenz: der ndk-Context, den Rust über JNI bekommt, ist
    // android.app.Application, NICHT die Activity — JNI-Typchecks gegen
    // (Activity)-Signaturen wuerden den Prozess abwuergen (SIGABRT
    // 'bad arguments'). Deshalb registriert MainActivity sich hier, und alle
    // Activity-benoetigenden Calls nehmen Context (typsicher mit Application)
    // und greifen intern auf currentActivity zu.
    @Volatile
    private var currentActivity: Activity? = null

    fun attachActivity(activity: Activity) {
        val previous = currentActivity
        currentActivity = activity
        if (previous != null && previous !== activity) {
            // Attach-before-detach: der alte Dialog gehört zur alten Activity.
            // Ohne diesen Abschluss bliebe pendingDeleteRequest dauerhaft blockiert.
            finishDeleteRequest(pendingDeleteRequest, false)
            startNextQueuedDelete()
        }
    }

    fun detachActivity(activity: Activity) {
        // Nur die registrierte Instance darf detachen: Bei Recreation (alte
        // Activity stirbt, neue hat sich bereits attachet) wuerde ein blindes
        // Nullen die frische Referenz loeschen. Identitaetspruefung statt Blind-Null.
        if (currentActivity === activity) {
            currentActivity = null
            finishDeleteRequest(pendingDeleteRequest, false)
            startNextQueuedDelete()
        }
    }

    // Back-Taste: MainActivity.dispatchKeyEvent konsumiert KEYCODE_BACK und
    // zaehlt hier nur — die Modal-Kette (Dialog → Overlay → Detail → App
    // beenden) lebt im Rust-Poll, damit die UI-Hoheit bei Slint bleibt.
    @Volatile
    private var backRequestSeq: Int = 0

    @JvmStatic
    fun noteBackPressed() {
        backRequestSeq++
    }

    @JvmStatic
    fun getBackRequestSeq(): Int = backRequestSeq

    /** App beenden (Back auf der untersten Slint-Ebene). */
    @JvmStatic
    fun finishActivity(context: Context) {
        mainHandler.post { currentActivity?.finish() }
    }

    @JvmStatic
    fun requestAudioPermission(context: Context) {
        mainHandler.post {
            val activity = currentActivity ?: return@post
            val perms = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.READ_MEDIA_AUDIO)
                    add(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    add(Manifest.permission.READ_EXTERNAL_STORAGE)
                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                        add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    }
                }
            }.toTypedArray()
            ActivityCompat.requestPermissions(activity, perms, REQ_AUDIO_PERMISSION)
        }
    }

    @JvmStatic
    fun openAppSettings(context: Context) {
        mainHandler.post {
            val activity = currentActivity ?: return@post
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", activity.packageName, null)
            )
            activity.startActivity(intent)
        }
    }

    @JvmStatic
    fun scanMediaStoreSongs(context: Context): String {
        appContext = context.applicationContext
        val repo = MusicRepository(context.applicationContext)
        val songs = runBlocking { repo.loadLocalSongs() }
        val arr = JSONArray()
        for (s in songs) {
            val obj = JSONObject()
            obj.put("id", s.id)
            obj.put("title", s.title)
            obj.put("artist", s.artist)
            obj.put("album", s.album)
            obj.put("albumId", s.albumId)
            obj.put("durationMs", s.durationMs)
            obj.put("contentUri", s.contentUri.toString())
            obj.put("albumArtUri", s.albumArtUri.toString())
            obj.put("folderName", s.folderName)
            obj.put("folderPath", s.folderPath)
            obj.put("displayName", s.displayName)
            obj.put("mimeType", s.mimeType)
            obj.put("sizeBytes", s.sizeBytes)
            obj.put("dateAddedSec", s.dateAddedSec)
            obj.put("trackNumber", s.trackNumber)
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun decodeScaled(bytes: ByteArray, maxSize: Int): Bitmap? {
        val safeMax = maxSize.coerceAtLeast(16)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxDim / (sample * 2) >= safeMax) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /**
     * Lädt das Cover **pro Song**: 1. eingebettetes Bild, 2. System-Thumbnail (Android 10+),
     * 3. Album-Art-URI (alt). Gibt [w:int LE][h:int LE][RGBA...] zurück.
     */
    @JvmStatic
    fun loadAlbumArtRgba(context: Context, songUri: String, artUri: String, maxSize: Int): ByteArray? {
        val safeMax = maxSize.coerceAtLeast(16)
        var bitmap: Bitmap? = null

        if (songUri.isNotBlank()) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, Uri.parse(songUri))
                retriever.embeddedPicture?.let { bitmap = decodeScaled(it, safeMax) }
            } catch (_: Throwable) {
            } finally {
                try { retriever.release() } catch (_: Throwable) {}
            }

            if (bitmap == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    bitmap = context.contentResolver.loadThumbnail(
                        Uri.parse(songUri), android.util.Size(safeMax, safeMax), null
                    )
                } catch (_: Throwable) {
                }
            }
        }

        if (bitmap == null && artUri.isNotBlank()) {
            try {
                context.contentResolver.openInputStream(Uri.parse(artUri))?.use { stream ->
                    bitmap = decodeScaled(stream.readBytes(), safeMax)
                }
            } catch (_: Throwable) {
            }
        }

        var working: Bitmap = bitmap ?: return null
        return try {
            if (working.width > safeMax || working.height > safeMax) {
                val ratio = safeMax.toFloat() / maxOf(working.width, working.height).toFloat()
                val scaled = Bitmap.createScaledBitmap(
                    working,
                    (working.width * ratio).toInt().coerceAtLeast(1),
                    (working.height * ratio).toInt().coerceAtLeast(1),
                    true
                )
                if (scaled !== working) {
                    working.recycle()
                    working = scaled
                }
            }

            if (working.config != Bitmap.Config.ARGB_8888) {
                // Bitmap.copy() kann bei Hardware-Bitmaps oder Speichermangel null liefern.
                val copied = working.copy(Bitmap.Config.ARGB_8888, false)
                working.recycle()
                if (copied == null) return null
                working = copied
            }

            val w = working.width
            val h = working.height
            if (w <= 0 || h <= 0) return null

            val out = ByteBuffer.allocate(8 + w * h * 4)
            out.order(ByteOrder.LITTLE_ENDIAN)
            out.putInt(w)
            out.putInt(h)
            // Direkt ab Byte 8 in den Zielbuffer kopieren (spart eine zweite volle RGBA-Allokation).
            working.copyPixelsToBuffer(out)
            out.array()
        } catch (_: Throwable) {
            null
        } finally {
            if (!working.isRecycled) {
                working.recycle()
            }
        }
    }

    @JvmStatic
    fun initPlayerConnection(context: Context) {
        val app = context.applicationContext
        appContext = app
        mainHandler.post {
            if (playerConnection == null) {
                playerConnection = PlayerConnection(app).apply { connect() }
            }
        }
    }

    private fun parseSongsJson(songsJson: String): ArrayList<Song> {
        // Tolerantes Parsing: getString/getLong/getInt werfen bei fehlenden/
        // null-Feldern eine unbehandelte JSONException ueber den JNI-Pfad
        // (Crash beim Start-Restore). opt*-Varianten mit Defaults; das
        // Verhalten bei intakten Records bleibt unveraendert.
        val arr = JSONArray(songsJson)
        val songs = ArrayList<Song>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            songs.add(
                Song(
                    id = o.optLong("id", 0L),
                    title = o.optString("title", ""),
                    artist = o.optString("artist", ""),
                    album = o.optString("album", ""),
                    albumId = o.optLong("albumId", 0L),
                    durationMs = o.optLong("durationMs", 0L),
                    contentUri = Uri.parse(o.optString("contentUri", "")),
                    albumArtUri = Uri.parse(o.optString("albumArtUri", "")),
                    folderName = o.optString("folderName", ""),
                    folderPath = o.optString("folderPath", ""),
                    displayName = o.optString("displayName", ""),
                    mimeType = o.optString("mimeType", ""),
                    sizeBytes = o.optLong("sizeBytes", 0L),
                    dateAddedSec = o.optLong("dateAddedSec", 0L),
                    trackNumber = o.optInt("trackNumber", 0)
                )
            )
        }
        return songs
    }

    @JvmStatic
    fun playQueueJson(context: Context, songsJson: String, startIndex: Int, startPosMs: Long) {
        val songs = runCatching { parseSongsJson(songsJson) }.getOrDefault(ArrayList())
        mainHandler.post {
            val conn = playerConnection ?: PlayerConnection(context.applicationContext).also {
                it.connect()
                playerConnection = it
            }
            // shuffle = null erhält den aktuellen Shuffle-Modus; startPosMs direkt übergeben,
            // damit die Startposition auch vor abgeschlossenem Controller-Connect greift.
            conn.playSongs(
                songs = songs,
                startIndex = startIndex.coerceIn(0, (songs.size - 1).coerceAtLeast(0)),
                shuffle = null,
                startPosMs = startPosMs.coerceAtLeast(0L)
            )
        }
    }

    /** Persistierte Queue nach App-Neustart wiederherstellen (einmalig, ohne Auto-Play). */
    @JvmStatic
    fun restoreQueue(songsJson: String) {
        // Nur der JSON-Parse ist abgesichert (Rueckfall: leere Liste, dann
        // restoreQueueIfEmpty ein No-Op); der mainHandler.post-Body bleibt
        // unangetastet. Kaputtes JSON crasht so den JNI-Start-Pfad nicht.
        val songs = runCatching { parseSongsJson(songsJson) }.getOrDefault(ArrayList())
        val ctx = appContext ?: return
        mainHandler.post {
            val conn = playerConnection ?: PlayerConnection(ctx).also {
                it.connect()
                playerConnection = it
            }
            conn.restoreQueueIfEmpty(songs)
        }
    }

    @JvmStatic
    fun togglePlayPause() {
        mainHandler.post { playerConnection?.togglePlayPause() }
    }

    @JvmStatic
    fun playNext() {
        mainHandler.post { playerConnection?.next() }
    }

    @JvmStatic
    fun removeCurrentQueueItem() {
        mainHandler.post { playerConnection?.removeCurrentQueueItem() }
    }

    @JvmStatic
    fun removeQueueItemsBySongId(songId: Long) {
        mainHandler.post { playerConnection?.removeQueueItemsByMediaId(songId.toString()) }
    }

    // Queue-Ansicht: lockfreier Snapshot aus dem StateFlow (kein Main-Thread-Blockieren / kein ANR)
    @JvmStatic
    fun getQueueJson(): String {
        return playerConnection?.queueItemsJson() ?: "[]"
    }

    @JvmStatic
    fun moveQueueItem(from: Int, to: Int) {
        mainHandler.post { playerConnection?.moveQueueItem(from, to) }
    }

    @JvmStatic
    fun removeQueueItem(index: Int) {
        mainHandler.post { playerConnection?.removeQueueItemAt(index) }
    }

    @JvmStatic
    fun jumpToQueue(index: Int) {
        mainHandler.post { playerConnection?.jumpToQueueItem(index) }
    }

    @JvmStatic
    fun playPrevious() {
        mainHandler.post { playerConnection?.previous() }
    }

    @JvmStatic
    fun seekTo(posMs: Long) {
        mainHandler.post { playerConnection?.seekTo(posMs) }
    }

    @JvmStatic
    fun setShuffle(enabled: Boolean) {
        mainHandler.post {
            playerConnection?.setShuffleEnabled(enabled)
        }
    }

    @JvmStatic
    fun setRepeatMode(mode: Int) {
        mainHandler.post {
            val target = RepeatModeOption.entries.getOrElse(mode) { RepeatModeOption.OFF }
            playerConnection?.setRepeatMode(target)
        }
    }

    // Sleep-Timer: läuft im PlaybackService (SleepTimerController), überlebt das
    // Schließen der Activity. Enforcement + Fade-out komplett auf Kotlin-Seite.
    @JvmStatic
    fun startSleepCountdown(minutes: Int) {
        mainHandler.post { SleepTimerController.startCountdown(minutes) }
    }

    @JvmStatic
    fun startSleepEndOfTrack() {
        mainHandler.post { SleepTimerController.startEndOfTrack() }
    }

    @JvmStatic
    fun cancelSleepTimer() {
        mainHandler.post { SleepTimerController.cancel() }
    }

    @JvmStatic
    fun setPlaybackSpeed(speed: Float) {
        mainHandler.post { playerConnection?.setPlaybackSpeed(speed) }
    }

    @JvmStatic
    fun getPlaybackSnapshotJson(): String {
        val s = playerConnection?.state?.value ?: return ""
        val obj = JSONObject()
        obj.put("hasCurrentItem", s.currentMediaId != null)
        obj.put("isPlaying", s.isPlaying)
        obj.put("currentSongId", s.currentMediaId?.toLongOrNull() ?: -1L)
        obj.put("currentTitle", s.currentTitle ?: "")
        obj.put("currentArtist", s.currentArtist ?: "")
        obj.put("currentAlbum", s.currentAlbum ?: "")
        obj.put("positionMs", s.positionMs)
        obj.put("durationMs", s.durationMs)
        obj.put("shuffleEnabled", s.shuffleEnabled)
        obj.put("repeatMode", s.repeatMode.ordinal)
        obj.put("playbackSpeed", s.playbackSpeed.toDouble())
        // Sleep-Timer-Zustand (OFF=0, COUNTDOWN=1, END_OF_TRACK=2)
        val timerState = SleepTimerController.state.value
        obj.put("sleepTimerMode", timerState.mode.ordinal)
        obj.put("sleepTimerRemainingMs", timerState.remainingMs)
        // EQ-Status direkt mitliefern, damit der Header-Chip ab App-Start synchron ist
        val eqState = AudioEffectsController.state.value
        obj.put("eqAvailable", eqState.available)
        obj.put("eqEnabled", eqState.enabled)
        return obj.toString()
    }

    @JvmStatic
    fun getEqualizerStateJson(): String {
        val eq = AudioEffectsController.state.value
        val obj = JSONObject()
        obj.put("available", eq.available)
        obj.put("enabled", eq.enabled)
        obj.put("minBandLevelMb", eq.minBandLevelMb.toInt())
        obj.put("maxBandLevelMb", eq.maxBandLevelMb.toInt())
        val bandsArr = JSONArray()
        for (b in eq.bands) {
            val bo = JSONObject()
            bo.put("index", b.index.toInt())
            bo.put("centerFreqHz", b.centerFreqHz)
            bo.put("levelMb", b.levelMb.toInt())
            bandsArr.put(bo)
        }
        obj.put("bands", bandsArr)
        val presetsArr = JSONArray()
        for (p in eq.presets) {
            presetsArr.put(p)
        }
        obj.put("presets", presetsArr)
        obj.put("selectedPresetIndex", eq.selectedPresetIndex)
        obj.put("bassBoostAvailable", eq.bassBoostAvailable)
        obj.put("bassBoostStrength", eq.bassBoostStrength)
        return obj.toString()
    }

    @JvmStatic
    fun setEqEnabled(enabled: Boolean) {
        val ctx = appContext ?: return
        mainHandler.post { AudioEffectsController.setEnabled(ctx, enabled) }
    }

    @JvmStatic
    fun setEqBand(index: Int, levelMb: Int) {
        val ctx = appContext ?: return
        mainHandler.post { AudioEffectsController.setBandLevel(ctx, index.toShort(), levelMb.toShort()) }
    }

    @JvmStatic
    fun setEqPreset(index: Int) {
        val ctx = appContext ?: return
        mainHandler.post { AudioEffectsController.selectPreset(ctx, index) }
    }

    @JvmStatic
    fun setBassBoost(strength: Int) {
        val ctx = appContext ?: return
        mainHandler.post { AudioEffectsController.setBassBoost(ctx, strength) }
    }

    @JvmStatic
    fun peekPendingExternalAudioUri(): String? = pendingExternalAudioUri

    @JvmStatic
    fun clearPendingExternalAudioUri() {
        pendingExternalAudioUri = null
    }

    private fun resolveExternalDisplayName(context: Context, uri: Uri): String {
        if (uri.scheme == "content") {
            runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val name = cursor.getString(0)?.trim()
                        if (!name.isNullOrBlank()) {
                            return name.substringBeforeLast('.').ifBlank { name }
                        }
                    }
                }
            }
        }
        val fallback = uri.lastPathSegment?.substringAfterLast('/')?.trim()
        return if (!fallback.isNullOrBlank()) {
            fallback.substringBeforeLast('.').ifBlank { fallback }
        } else {
            "Externe Datei"
        }
    }

    /** Fremd-URI ohne Bibliotheks-Treffer: als Einzeldatei spielen statt still verwerfen. */
    @JvmStatic
    fun playExternalUri(uri: String) {
        val ctx = appContext ?: return
        val parsed = Uri.parse(uri)
        val name = resolveExternalDisplayName(ctx, parsed)
        mainHandler.post {
            val conn = playerConnection ?: PlayerConnection(ctx).also {
                it.connect()
                playerConnection = it
            }
            conn.playExternalUri(parsed, name)
        }
    }

    // Visualizer: 24 Bandpegel (0..1) aus dem Audio-Tee im PlaybackService.
    // Wird vom Rust-Timer (~30 Hz) gepullt, solange das Overlay offen ist und Musik läuft.
    @JvmStatic
    fun getVisualizerBands(): FloatArray {
        val snap = com.offline.musicplayer.player.VisualizerData.snapshot()
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastVizGetLog > 1000L) {
            lastVizGetLog = now
            android.util.Log.d("VizGet", "bands max=${"%.2f".format(snap.max())}")
        }
        return snap
    }

    private var lastVizGetLog = 0L

    // ---------------------------------------------------------------
    // Native Track-Entfernung
    // ---------------------------------------------------------------

    private class PendingDeleteRequest(
        val requestId: Long,
        val songId: Long,
        val uri: Uri,
        val activity: Activity?
    )

    private class QueuedDeleteRequest(
        val context: Context,
        val uri: String,
        val requestId: Long,
        val songId: Long
    )

    @Volatile
    private var pendingDeleteRequest: PendingDeleteRequest? = null

    private val pendingDeleteResults = ArrayDeque<String>()
    private val queuedDeleteRequests = ArrayDeque<QueuedDeleteRequest>()

    @Volatile
    private var pendingDeleteRetryUri: Uri? = null

    @Volatile
    private var pendingDeleteWritePermissionRequestId: Long? = null

    private fun deleteResultJson(requestId: Long, songId: Long, confirmed: Boolean): String {
        return JSONObject()
            .put("requestId", requestId)
            .put("songId", songId)
            .put("confirmed", confirmed)
            .toString()
    }

    private fun finishDeleteRequest(request: PendingDeleteRequest?, confirmed: Boolean) {
        val result = request ?: return
        synchronized(this) {
            pendingDeleteResults.addLast(deleteResultJson(result.requestId, result.songId, confirmed))
        }
        pendingDeleteRetryUri = null
        pendingDeleteWritePermissionRequestId = null
        pendingDeleteRequest = null
    }

    private fun startNextQueuedDelete() {
        if (pendingDeleteRequest != null) return
        val next = queuedDeleteRequests.removeFirstOrNull() ?: return
        requestDeleteTrack(next.context, next.uri, next.requestId, next.songId)
    }

    private fun requireLegacyWritePermission(activity: Activity, request: PendingDeleteRequest): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }
        pendingDeleteWritePermissionRequestId = request.requestId
        ActivityCompat.requestPermissions(
            activity,
            arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
            REQ_DELETE_WRITE_PERMISSION
        )
        return false
    }

    /** True ab Android 11 (API 30+): dort zeigt MediaStore.createDeleteRequest selbst den Bestätigungsdialog. */
    @JvmStatic
    fun hasSystemDeleteDialog(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    @JvmStatic
    fun requestDeleteTrack(context: Context, uri: String, requestId: Long, songId: Long) {
        mainHandler.post {
            val activity = currentActivity
            if (activity == null) {
                Log.e("MusicBridge", "requestDeleteTrack: keine Activity registriert")
                finishDeleteRequest(
                    PendingDeleteRequest(requestId, songId, Uri.parse(uri), null),
                    false
                )
                startNextQueuedDelete()
                return@post
            }
            val request = PendingDeleteRequest(requestId, songId, Uri.parse(uri), activity)
            // Ein zweiter Request wird erst zugelassen, wenn der vorherige
            // abgeschlossen ist. So bleibt die Activity-Anfrage serialisiert,
            // ohne einen vom Nutzer gewählten Song stillschweigend zu verwerfen.
            if (pendingDeleteRequest != null) {
                queuedDeleteRequests.addLast(QueuedDeleteRequest(context.applicationContext, uri, requestId, songId))
                return@post
            }
            pendingDeleteRequest = request
            if (!requireLegacyWritePermission(activity, request)) {
                return@post
            }
            try {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                        val pending = MediaStore.createDeleteRequest(
                            activity.contentResolver, listOf(request.uri)
                        )
                        activity.startIntentSenderForResult(
                            pending.intentSender, REQ_DELETE_TRACK, null, 0, 0, 0
                        )
                    }
                    Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> {
                        try {
                            val deleted = activity.contentResolver.delete(request.uri, null, null)
                            Log.i("MusicBridge", "API 29 delete rows=$deleted")
                            finishDeleteRequest(request, deleted > 0)
                            startNextQueuedDelete()
                        } catch (rse: RecoverableSecurityException) {
                            pendingDeleteRetryUri = request.uri
                            activity.startIntentSenderForResult(
                                rse.userAction.actionIntent.intentSender,
                                REQ_DELETE_TRACK_Q,
                                null, 0, 0, 0
                            )
                        }
                    }
                    else -> {
                        val deleted = activity.contentResolver.delete(request.uri, null, null)
                        Log.i("MusicBridge", "legacy delete rows=$deleted")
                        finishDeleteRequest(request, deleted > 0)
                        startNextQueuedDelete()
                    }
                }
            } catch (e: Throwable) {
                Log.e("MusicBridge", "requestDeleteTrack failed", e)
                finishDeleteRequest(request, false)
                startNextQueuedDelete()
            }
        }
    }

    /** Von MainActivity.onActivityResult für API 30+ gerufen. */
    fun onDeleteActivityResult(activity: Activity, confirmed: Boolean) {
        val request = pendingDeleteRequest
        if (request?.activity !== activity) return
        finishDeleteRequest(request, confirmed)
        startNextQueuedDelete()
        Log.i("MusicBridge", "delete result: $confirmed")
    }

    /** Von MainActivity.onActivityResult für API 29 (RecoverableSecurityException) gerufen. */
    fun onDeleteQActivityResult(activity: Activity, confirmed: Boolean) {
        val request = pendingDeleteRequest
        if (request?.activity !== activity) return
        val retryUri = pendingDeleteRetryUri
        pendingDeleteRetryUri = null
        if (!confirmed || retryUri == null) {
            finishDeleteRequest(request, false)
            startNextQueuedDelete()
            return
        }
        try {
            val deleted = activity.contentResolver.delete(retryUri, null, null)
            finishDeleteRequest(request, deleted > 0)
            startNextQueuedDelete()
            Log.i("MusicBridge", "API 29 retry delete rows=$deleted")
        } catch (e: Throwable) {
            Log.e("MusicBridge", "API 29 retry delete failed", e)
            finishDeleteRequest(request, false)
            startNextQueuedDelete()
        }
    }

    fun onDeleteWritePermissionResult(activity: Activity, granted: Boolean) {
        val requestId = pendingDeleteWritePermissionRequestId
        pendingDeleteWritePermissionRequestId = null
        val request = pendingDeleteRequest?.takeIf {
            it.requestId == requestId && it.activity === activity
        }
        if (request == null) {
            return
        }
        if (!granted) {
            finishDeleteRequest(request, false)
            startNextQueuedDelete()
            return
        }
        val activity = currentActivity
        if (activity == null) {
            finishDeleteRequest(request, false)
            startNextQueuedDelete()
            return
        }
        try {
            val deleted = activity.contentResolver.delete(request.uri, null, null)
            Log.i("MusicBridge", "legacy delete after permission rows=$deleted")
            finishDeleteRequest(request, deleted > 0)
            startNextQueuedDelete()
        } catch (e: Throwable) {
            Log.e("MusicBridge", "legacy delete after permission failed", e)
            finishDeleteRequest(request, false)
            startNextQueuedDelete()
        }
    }

    /** Entfernt genau ein Ergebnis; abgelehnte und fehlgeschlagene Requests werden ebenfalls abgeholt. */
    @JvmStatic
    fun takeDeleteResultJson(): String {
        synchronized(this) {
            return pendingDeleteResults.removeFirstOrNull().orEmpty()
        }
    }

    const val REQ_AUDIO_PERMISSION = 1001
    const val REQ_DELETE_WRITE_PERMISSION = 4241
    const val REQ_DELETE_TRACK = 4242
    const val REQ_DELETE_TRACK_Q = 4243
}
