package com.offline.musicplayer

import android.app.NativeActivity
import android.content.Intent
import android.os.Bundle

class MainActivity : NativeActivity() {

    companion object {
        init {
            System.loadLibrary("klang_offline_rust")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleIncomingIntent(intent)
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            intent.data?.let { uri ->
                AndroidBridge.pendingExternalAudioUri = uri.toString()
            }
        }
    }
}
