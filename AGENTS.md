# App-Regeln — `music_app/` (Music · `com.offline.musicplayer`)

Übergeordnete Workspace-Regeln stehen in `../AGENTS.md` (mitlesen bei Architektur- oder Git-Fragen). Für tiefe Slint/JNI/On-Device-Muster existiert der Hermes-Skill `android-rust-slint`.

## Bevorzugte Hermes-Tools (`android-dev`-Plugin)
- **Build & Install:** `android_build(app="music_app", abis=["arm64-v8a"], install=true)` — prüft echte Cargo-Exit-Codes, `.so`-Frische und APK-Größensprünge (für Vollbuild `abis="all"`).
- **Rust-Lint:** `android_clippy(app="music_app")` — setzt automatisch SDK/NDK-Env und hebt `dead_code`-Warnungen separat hervor.
- **Gerät / ADB:** `android_device(action="status|wake|launch_cold|launch_warm|logcat_crashes|media_session|pull_app_file|apk_inspect", app="music_app")`.
- **UI-Verifikation:** `android_screen_probe(action="capture|tap_and_capture|color_census|strip_sample|diff")` — geräteseitiges Mid-Frame-Timing, exakte Maße & MIUI-AOD-Prüfung.

## Architektur-Invarianten
- **UI ist komplett Slint `1.19.0` / Rust** (`rust/ui/app.slint` via NativeActivity); kein Legacy-Kotlin-UI, kein Compose/Coil/Voll-Guava in `app/build.gradle.kts`.
- **Kotlin-Live-Pfad:** `MainActivity` → `AndroidBridge` → `data/` (`MusicRepository` → `MusicDatabaseHelper`), `model/`, `player/` (`PlayerConnection` → `PlaybackService` → `SleepTimerController` / `PlaybackStateStore`, `AudioEffectsController`).
- **NDK-r29-Hash-Shim** (`_ZNSt6__ndk113__hash_memory…` in `rust/src/lib.rs`) niemals entfernen.
- **JNI-Context:** Bridge-Signaturen immer `(Landroid/content/Context;)V` (nicht `Activity`); echte Activity über `attachActivity`/`detachActivity` halten.
- **Back-Button & Warm-Relaunch:** Prozess überlebt Activity (Media3-Service) → `back_seq` beim `AppState`-Aufbau mit `get_back_request_seq()` synchronisieren und nach Back-Änderungen immer auch **Warm-Relaunch** testen.
- **Media3 AudioProcessor-Tee:** Identity-Check `out !== inputBuffer` beibehalten (sonst `IllegalArgumentException` beim Buffer-Recycling).
- **Datenbank-Name:** `klang_offline.db` aus Kompatibilitätsgründen unverändert lassen; keine parallelen Rust/Kotlin-Doppelimplementierungen.

## Sprache & Git
- Chat, Doku, Kommentare: Deutsch. Code-Bezeichner/Klassen: Englisch.
- Erst nach grünem Build + On-Device-Verifikation committen.
