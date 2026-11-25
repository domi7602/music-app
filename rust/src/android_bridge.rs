use crate::models::{DeleteResult, EqualizerState, PlaybackSnapshot, Song};
use jni::objects::{JByteArray, JClass, JFloatArray, JObject, JString, JValue};
use jni::{JNIEnv, JavaVM};
use log::error;
use std::path::PathBuf;

fn with_env<F, R>(f: F) -> Option<R>
where
    F: FnOnce(&mut JNIEnv, &JObject) -> jni::errors::Result<R>,
{
    let ctx = ndk_context::android_context();
    let vm = unsafe { JavaVM::from_raw(ctx.vm().cast()) }.ok()?;
    // AttachGuard statt attach_current_thread_permanently: nutzt für bereits angehängte
    // Threads GetEnv und ruft bei Thread-Exit (Scan-Threads, Cover-Worker) sauber DetachCurrentThread auf.
    let mut env = vm.attach_current_thread().ok()?;
    let activity = unsafe { JObject::from_raw(ctx.context().cast()) };

    // Important: Do NOT drop `activity` as a local ref if it's the global ref from ndk_context.
    // `JObject::from_raw` doesn't own a local ref, so we wrap it in `ManuallyDrop` or pass `&activity`.
    let activity_ref = std::mem::ManuallyDrop::new(activity);

    // Lokale JNI-Referenzen in einem Frame halten: Diese Threads kehren nie in einen
    // Java-Frame zurück, ohne Frame würde jede Local-Ref bis zum Process-Ende leaken
    // (Local-Ref-Table-Overflow / dauerhaft gepinnte Bitmap-Byte-Arrays). Der Frame
    // wird nach dem Call gepoppt und gibt alle lokalen Referenzen frei.
    let result = env.with_local_frame(16, |env| f(env, &activity_ref));
    if let Err(err) = &result {
        error!("JNI call error: {:?}", err);
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_describe();
            let _ = env.exception_clear();
        }
    }
    result.ok()
}

fn find_bridge_class<'a>(
    env: &mut JNIEnv<'a>,
    context: &JObject,
) -> jni::errors::Result<JClass<'a>> {
    // Native threads attached to JVM use the bootstrap classloader unless we use the app's ClassLoader.
    let class_loader = env
        .call_method(context, "getClassLoader", "()Ljava/lang/ClassLoader;", &[])?
        .l()?;
    let class_name = env.new_string("com.offline.musicplayer.AndroidBridge")?;
    let cls_obj = env
        .call_method(
            &class_loader,
            "loadClass",
            "(Ljava/lang/String;)Ljava/lang/Class;",
            &[JValue::Object(&class_name)],
        )?
        .l()?;
    Ok(JClass::from(cls_obj))
}

fn jstring_to_rust(env: &mut JNIEnv, obj: JObject) -> jni::errors::Result<String> {
    if obj.is_null() {
        return Ok(String::new());
    }
    let jstr = JString::from(obj);
    let rstr: String = env.get_string(&jstr)?.into();
    Ok(rstr)
}

pub fn get_files_dir() -> Option<PathBuf> {
    with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let res = env
            .call_static_method(
                cls,
                "getFilesDir",
                "(Landroid/content/Context;)Ljava/lang/String;",
                &[JValue::Object(ctx)],
            )?
            .l()?;
        let path = jstring_to_rust(env, res)?;
        Ok(PathBuf::from(path))
    })
}

pub fn has_audio_permission() -> bool {
    with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let res = env
            .call_static_method(
                cls,
                "hasAudioPermission",
                "(Landroid/content/Context;)Z",
                &[JValue::Object(ctx)],
            )?
            .z()?;
        Ok(res)
    })
    .unwrap_or(false)
}

pub fn request_audio_permission() {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(
            cls,
            "requestAudioPermission",
            "(Landroid/content/Context;)V",
            &[JValue::Object(ctx)],
        )?;
        Ok(())
    });
}

pub fn open_app_settings() {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(
            cls,
            "openAppSettings",
            "(Landroid/content/Context;)V",
            &[JValue::Object(ctx)],
        )?;
        Ok(())
    });
}

pub fn scan_media_store_songs() -> Vec<Song> {
    let json_str = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let res = env
            .call_static_method(
                cls,
                "scanMediaStoreSongs",
                "(Landroid/content/Context;)Ljava/lang/String;",
                &[JValue::Object(ctx)],
            )?
            .l()?;
        jstring_to_rust(env, res)
    })
    .unwrap_or_else(|| "[]".to_string());

    serde_json::from_str(&json_str).unwrap_or_else(|e| {
        error!("Failed to parse songs JSON: {:?}", e);
        Vec::new()
    })
}

pub fn load_album_art_rgba(
    song_uri: &str,
    art_uri: &str,
    max_size: i32,
) -> Option<(u32, u32, Vec<u8>)> {
    if song_uri.is_empty() && art_uri.is_empty() {
        return None;
    }
    with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let jsong = env.new_string(song_uri)?;
        let jart = env.new_string(art_uri)?;
        let res = env
            .call_static_method(
                cls,
                "loadAlbumArtRgba",
                "(Landroid/content/Context;Ljava/lang/String;Ljava/lang/String;I)[B",
                &[
                    JValue::Object(ctx),
                    JValue::Object(&jsong),
                    JValue::Object(&jart),
                    JValue::Int(max_size),
                ],
            )?
            .l()?;
        if res.is_null() {
            return Ok(None);
        }
        let arr = JByteArray::from(res);
        let bytes = env.convert_byte_array(arr)?;
        if bytes.len() < 8 {
            return Ok(None);
        }
        let w = u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]);
        let h = u32::from_le_bytes([bytes[4], bytes[5], bytes[6], bytes[7]]);
        let pixels = bytes[8..].to_vec();
        if w == 0 || h == 0 || pixels.len() != (w as usize) * (h as usize) * 4 {
            return Ok(None);
        }
        Ok(Some((w, h, pixels)))
    })
    .flatten()
}

pub fn init_player_connection() {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(
            cls,
            "initPlayerConnection",
            "(Landroid/content/Context;)V",
            &[JValue::Object(ctx)],
        )?;
        Ok(())
    });
}

pub fn play_queue(songs: &[Song], start_index: usize, start_pos_ms: i64) {
    let json = match serde_json::to_string(songs) {
        Ok(j) => j,
        Err(_) => return,
    };
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let jjson = env.new_string(&json)?;
        env.call_static_method(
            cls,
            "playQueueJson",
            "(Landroid/content/Context;Ljava/lang/String;IJ)V",
            &[
                JValue::Object(ctx),
                JValue::Object(&jjson),
                JValue::Int(start_index as i32),
                JValue::Long(start_pos_ms),
            ],
        )?;
        Ok(())
    });
}

pub fn toggle_play_pause() {
    call_void_bridge("togglePlayPause");
}

pub fn play_next() {
    call_void_bridge("playNext");
}

pub fn play_previous() {
    call_void_bridge("playPrevious");
}

pub fn seek_to(pos_ms: i64) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(cls, "seekTo", "(J)V", &[JValue::Long(pos_ms)])?;
        Ok(())
    });
}

pub fn set_shuffle(enabled: bool) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(
            cls,
            "setShuffle",
            "(Z)V",
            &[JValue::Bool(if enabled { 1 } else { 0 })],
        )?;
        Ok(())
    });
}

pub fn set_repeat_mode(mode: i32) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(cls, "setRepeatMode", "(I)V", &[JValue::Int(mode)])?;
        Ok(())
    });
}

pub fn set_playback_speed(speed: f32) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(cls, "setPlaybackSpeed", "(F)V", &[JValue::Float(speed)])?;
        Ok(())
    });
}

// Sleep-Timer: Enforcement im Kotlin-SleepTimerController (läuft im PlaybackService),
// damit der Countdown das Schließen der Activity überlebt.
pub fn start_sleep_countdown(minutes: i32) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(cls, "startSleepCountdown", "(I)V", &[JValue::Int(minutes)])?;
        Ok(())
    });
}

pub fn start_sleep_end_of_track() {
    call_void_bridge("startSleepEndOfTrack");
}

pub fn cancel_sleep_timer() {
    call_void_bridge("cancelSleepTimer");
}

pub fn get_playback_snapshot() -> Option<PlaybackSnapshot> {
    let json_str = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let res = env
            .call_static_method(cls, "getPlaybackSnapshotJson", "()Ljava/lang/String;", &[])?
            .l()?;
        jstring_to_rust(env, res)
    })?;
    if json_str.is_empty() {
        return None;
    }
    serde_json::from_str(&json_str).ok()
}

pub fn get_equalizer_state() -> EqualizerState {
    let json_str = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let res = env
            .call_static_method(cls, "getEqualizerStateJson", "()Ljava/lang/String;", &[])?
            .l()?;
        jstring_to_rust(env, res)
    })
    .unwrap_or_default();
    if json_str.is_empty() {
        return EqualizerState::default();
    }
    serde_json::from_str(&json_str).unwrap_or_default()
}

pub fn set_eq_enabled(enabled: bool) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(
            cls,
            "setEqEnabled",
            "(Z)V",
            &[JValue::Bool(if enabled { 1 } else { 0 })],
        )?;
        Ok(())
    });
}

pub fn set_eq_band(index: i32, level_mb: i32) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(
            cls,
            "setEqBand",
            "(II)V",
            &[JValue::Int(index), JValue::Int(level_mb)],
        )?;
        Ok(())
    });
}

pub fn remove_queue_items_by_song_id(song_id: i64) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(
            cls,
            "removeQueueItemsBySongId",
            "(J)V",
            &[JValue::Long(song_id)],
        )?;
        Ok(())
    });
}

/// Queue-Snapshot als JSON (liest NUR auf dem Main-Thread).
pub fn get_queue_json() -> Option<String> {
    with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let res = env
            .call_static_method(cls, "getQueueJson", "()Ljava/lang/String;", &[])?
            .l()?;
        let json = jstring_to_rust(env, res)?;
        Ok(json)
    })
}

pub fn move_queue_item(from: i32, to: i32) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(
            cls,
            "moveQueueItem",
            "(II)V",
            &[JValue::Int(from), JValue::Int(to)],
        )?;
        Ok(())
    });
}

pub fn remove_queue_item(index: i32) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(cls, "removeQueueItem", "(I)V", &[JValue::Int(index)])?;
        Ok(())
    });
}

pub fn jump_to_queue_item(index: i32) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(cls, "jumpToQueue", "(I)V", &[JValue::Int(index)])?;
        Ok(())
    });
}

pub fn set_eq_preset(index: i32) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(cls, "setEqPreset", "(I)V", &[JValue::Int(index)])?;
        Ok(())
    });
}

pub fn set_bass_boost(strength: i32) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(cls, "setBassBoost", "(I)V", &[JValue::Int(strength)])?;
        Ok(())
    });
}

// Persistierte Queue nach App-Neustart wiederherstellen (einmalig, kein Auto-Play)
pub fn restore_queue(songs: &[Song]) {
    let json = match serde_json::to_string(songs) {
        Ok(j) => j,
        Err(_) => return,
    };
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let jjson = env.new_string(&json)?;
        env.call_static_method(
            cls,
            "restoreQueue",
            "(Ljava/lang/String;)V",
            &[JValue::Object(&jjson)],
        )?;
        Ok(())
    });
}

// Externe ACTION_VIEW-URI nur LESEN (nicht konsumieren): Rust kann so warten, bis
// die Bibliothek geladen ist, statt die URI still zu verwerfen.
pub fn peek_pending_external_audio_uri() -> Option<String> {
    with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let res = env
            .call_static_method(
                cls,
                "peekPendingExternalAudioUri",
                "()Ljava/lang/String;",
                &[],
            )?
            .l()?;
        if res.is_null() {
            return Ok(None);
        }
        let s = jstring_to_rust(env, res)?;
        if s.is_empty() {
            Ok(None)
        } else {
            Ok(Some(s))
        }
    })
    .flatten()
}

pub fn clear_pending_external_audio_uri() {
    call_void_bridge("clearPendingExternalAudioUri");
}

// Fallback für URIs ohne Bibliotheks-Treffer (Dateimanager/Mail/Drive-Dateien)
pub fn play_external_uri(uri: &str) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let juri = env.new_string(uri)?;
        env.call_static_method(
            cls,
            "playExternalUri",
            "(Ljava/lang/String;)V",
            &[JValue::Object(&juri)],
        )?;
        Ok(())
    });
}

fn call_void_bridge(method: &str) {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(cls, method, "()V", &[])?;
        Ok(())
    });
}

/// 24 Bandpegel (0..1) aus dem Visualizer-Tee im PlaybackService.
/// Wird vom 33-ms-Timer gepullt, solange das Overlay offen ist und Musik läuft.
pub fn get_visualizer_bands() -> Option<[f32; 24]> {
    with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let res = env
            .call_static_method(cls, "getVisualizerBands", "()[F", &[])?
            .l()?;
        if res.is_null() {
            return Ok([0f32; 24]);
        }
        let arr = JFloatArray::from(res);
        let mut bands = [0f32; 24];
        env.get_float_array_region(arr, 0, &mut bands)?;
        Ok(bands)
    })
}

/// True ab Android 11 (API 30+), wo MediaStore.createDeleteRequest selbst
/// den System-Bestätigungsdialog anzeigt (spart doppeltes Nachfragen).
pub fn has_system_delete_dialog() -> bool {
    with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let res = env
            .call_static_method(cls, "hasSystemDeleteDialog", "()Z", &[])?
            .z()?;
        Ok(res)
    })
    .unwrap_or(false)
}

/// Native Track-Löschung anfordern. requestId und songId bleiben bei allen
/// Android-Pfaden erhalten; Kotlin serialisiert überlappende Activity-Requests.
/// Der App-Context kann keinen System-Dialog starten, deshalb nutzt die Bridge
/// intern die von MainActivity registrierte Activity.
pub fn request_delete_track(uri: &str, request_id: i64, song_id: i64) -> bool {
    with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let juri = env.new_string(uri)?;
        env.call_static_method(
            cls,
            "requestDeleteTrack",
            "(Landroid/content/Context;Ljava/lang/String;JJ)V",
            &[
                JValue::Object(ctx),
                JValue::Object(&juri),
                JValue::Long(request_id),
                JValue::Long(song_id),
            ],
        )?;
        Ok(())
    })
    .is_some()
}

/// Entfernt genau ein korreliertes Ergebnis. Leerer String bedeutet: noch keines da.
pub fn take_delete_result() -> Option<DeleteResult> {
    let json_str = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let res = env
            .call_static_method(cls, "takeDeleteResultJson", "()Ljava/lang/String;", &[])?
            .l()?;
        jstring_to_rust(env, res)
    })?;
    if json_str.is_empty() {
        return None;
    }
    serde_json::from_str(&json_str).ok()
}

/// Back-Taste: MainActivity.dispatchKeyEvent konsumiert KEYCODE_BACK nur und
/// zählt in Kotlin — der 60-ms-Poll zieht hier den Zähler und schaltet die
/// Modal-Kette (UI-Hoheit bleibt in Slint/Rust, nicht im Java-Layer).
pub fn get_back_request_seq() -> i32 {
    with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        let res = env
            .call_static_method(cls, "getBackRequestSeq", "()I", &[])?
            .i()?;
        Ok(res)
    })
    .unwrap_or(0)
}

/// App beenden (Back auf der untersten Slint-Ebene). Context-Signatur ist
/// typsicher mit Application; finish läuft über die registrierte Activity.
pub fn finish_activity() {
    let _ = with_env(|env, ctx| {
        let cls = find_bridge_class(env, ctx)?;
        env.call_static_method(
            cls,
            "finishActivity",
            "(Landroid/content/Context;)V",
            &[JValue::Object(ctx)],
        )?;
        Ok(())
    });
}
