package com.offline.musicplayer

import android.app.NativeActivity
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent

class MainActivity : NativeActivity() {

    companion object {
        init {
            System.loadLibrary("klang_offline_rust")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidBridge.attachActivity(this)
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleIncomingIntent(intent)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == AndroidBridge.REQ_DELETE_TRACK) {
            // Android 11+ (API 30+): System-Bestätigungsdialog für MediaStore.createDeleteRequest
            AndroidBridge.onDeleteActivityResult(this, resultCode == RESULT_OK)
        } else if (requestCode == AndroidBridge.REQ_DELETE_TRACK_Q) {
            // Android 10 (API 29): nach RecoverableSecurityException-Bestätigung erneut löschen
            AndroidBridge.onDeleteQActivityResult(this, resultCode == RESULT_OK)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == AndroidBridge.REQ_DELETE_WRITE_PERMISSION) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            AndroidBridge.onDeleteWritePermissionResult(this, granted)
        }
    }

    override fun onDestroy() {
        // Identitaetsgesteuertes Detach: nur wenn diese Instance noch
        // registriert ist, wird sie ausgetragen (Recreation-Race-Schutz).
        AndroidBridge.detachActivity(this)
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Back NIEMALS direkt die Activity beenden lassen: Erst die UI-Kette
        // (Dialog → Overlay → Detail) schließen, erst die unterste Ebene
        // beendet die App. Kotlin zählt nur und konsumiert den Key; Rust
        // entscheidet im 60-ms-Poll über die Slint-Zustände.
        // Wichtig: Back-Komplett konsumieren (Down UND Up) — der Default-Exit
        // von Android läuft über die UP-Phase.
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                AndroidBridge.noteBackPressed()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            intent.data?.let { uri ->
                AndroidBridge.pendingExternalAudioUri = uri.toString()
            }
        }
    }
}
