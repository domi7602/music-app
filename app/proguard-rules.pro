# Keep Media3 and audio effect classes intact if ProGuard is enabled
-keep class androidx.media3.** { *; }

# Keep JNI bridge and entry activity invoked from libklang_offline_rust.so
-keep class com.offline.musicplayer.AndroidBridge { *; }
-keep class com.offline.musicplayer.MainActivity { *; }
