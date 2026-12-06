# Music – Offline-Musikplayer (com.offline.musicplayer)

Ein schlanker, offline-fähiger Musikplayer für Android. Die App findet und spielt deine lokalen Audiodateien ab – ohne Streaming, ohne Konto, ohne Cloud.

Die Benutzeroberfläche ist komplett in **Slint / Rust** umgesetzt (über NativeActivity), die Wiedergabe läuft über eine schlanke Kotlin-Service-Schicht mit **Media3 ExoPlayer**.

> Projektname in Gradle: `KlangOffline` – Anzeigename auf dem Gerät: `Music`.

## Funktionen

**Bibliothek:**
- Songs, Alben, Künstler, Ordner, Playlists und Favoriten
- Suche über Titel, Alben und Künstler
- Filter: Alle / Favoriten
- Sortierung: Titel A–Z, Künstler A–Z, Neueste zuerst, Längste zuerst
- Cover-Anzeige mit Hintergrund-Lader (zuletzt sichtbare Cover zuerst)
- Format-Kennzeichnung (z. B. MP3, FLAC, M4A, WAV, OGG, OPUS)

**Wiedergabe:**
- Hintergrund-Wiedergabe über Media3-Session und Foreground-Service
- Mini-Player und Vollbild-Player
- Warteschlange (Queue), Shuffle, Repeat (Aus / Alle / Einer)
- Abspielgeschwindigkeit einstellbar
- Visualisierung über AudioProcessor-Tee
- Datei-Öffnung aus anderen Apps (`audio/*` via `VIEW`-Intent)

**Playlists & Favoriten:**
- Playlists erstellen, umbenennen, erweitern und löschen
- Song zu Playlist hinzufügen (Auswahl-Dialog)
- Favoriten per Herz-Button, eigene Favoriten-Ansicht
- Alle abspielen aus jeder Liste

**Klang & Schlaf:**
- Equalizer mit Geräte-Presets und eigenen Einstellungen
- Bass-Boost (wenn vom Gerät unterstützt), Einstellungen bleiben gespeichert
- Einschlaf-Timer: Countdown in Minuten mit sanftem Ausblenden oder Track-Ende

**Darstellung & Sprache:**
- Dunkles Theme mit 6 Akzentfarben (Violett, Blau, Türkis, Grün, Amber, Pink)
- Sprache zur Laufzeit umschaltbar: Deutsch / Englisch
- Berechtigungs-Ansicht mit Weiterleitung in die System-Einstellungen

**Verwalten:**
- Tracks nativ vom Gerät löschen (ab Android 10 über System-Dialog)
- Lokale Datenbank `klang_offline.db` für Playlists, Favoriten und Einstellungen

## Erste Schritte

1. Installiere die selbst gebaute APK auf einem Android-Gerät (siehe Build-Anleitung).
2. Erteile die Audio-Leseberechtigung, damit die Musikbibliothek eingelesen werden kann.
3. Wähle Songs, Alben oder Ordner aus und starte die Wiedergabe.
4. Nutze die Wiedergabe-Benachrichtigung zur Steuerung im Hintergrund.

Der Player verwaltet lokale Audiodateien; er bietet kein Streaming-Abonnement. Die tatsächlich abspielbaren Formate und verfügbaren Audioeffekte hängen von Android und dem Gerät ab.

## Voraussetzungen

- Android Studio (aktuell) mit SDK-Plattform **Android 35** oder das AUR-Paket `android-sdk`
- JDK **17**
- Android NDK **r29** (im Skript: `29.0.14206865`)
- Rust-Toolchain mit `cargo-ndk` für die native Bibliothek
- Ein Gerät oder Emulator ab **Android 8.0 (API 26)**

Unter Arch/CachyOS:

```bash
sudo pacman -S --needed jdk17-openjdk android-tools
cargo install cargo-ndk
```

`android-tools` liefert `adb`; das Android SDK kommt über Android Studio oder
das AUR-Paket `android-sdk`.

Geprüfter Stand in diesem Repo:

- `compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`
- Android Gradle Plugin `8.7.3`, Kotlin `2.0.21`
- Media3 `1.6.1` (exoplayer, session, common)
- Rust-Crate `klang_offline_rust` als `cdylib` → `libklang_offline_rust.so`

## Bauen und installieren

**1. Native Bibliothek bauen:**

Unter Windows liegt ein Skript bereit:

```powershell
.\build-rust.ps1
# nur arm64:
.\build-rust.ps1 -Abi arm64-v8a
```

Das Skript baut mit `cargo ndk --release` und legt die `.so`-Dateien unter `app/src/main/jniLibs/<abi>/` ab.

Unter Linux / macOS baut `./build-android.sh` die native Bibliothek und die APK:

```bash
./build-android.sh
# nur arm64:
ABIS=arm64-v8a ./build-android.sh
# Release-APK:
./build-android.sh release
```

**2. App bauen:**

```bash
./gradlew assembleDebug
# direkt aufs verbundene Gerät:
./gradlew installDebug
```

Release:

```bash
./gradlew assembleRelease
```

## Projektstruktur

```
 music-app/
 ├─ app/src/main/
 │  ├─ AndroidManifest.xml
 │  ├─ java/com/offline/musicplayer/
 │  │  ├─ MainActivity.kt
 │  │  ├─ AndroidBridge.kt        # JNI-Brücke Rust <-> Kotlin
 │  │  ├─ data/                  # MusicRepository, MusicDatabaseHelper
 │  │  ├─ model/                 # MusicModels (Songs, Playlists, Timer, EQ)
 │  │  └─ player/                # PlaybackService, PlayerConnection,
 │  │                            # PlaybackStateStore, SleepTimerController,
 │  │                            # AudioEffectsController, VisualizerTeeProcessor
 │  ├─ res/                      # Strings, Drawables, Launcher-Icons, Theme
 │  └─ jniLibs/ (generiert)      # libklang_offline_rust.so pro ABI
 ├─ rust/
 │  ├─ ui/app.slint               # komplette UI (Theme, I18n, Listen, Player)
 │  └─ src/
 │     ├─ lib.rs                  # AppState, Modelle, Poll-Loop, Cover-Worker
 │     ├─ android_bridge.rs       # JNI-Aufrufe, Cover-Lader
 │     ├─ db.rs                   # SQLite-Zugriff (klang_offline.db)
 │     ├─ library.rs              # Alben, Künstler, Ordner, Filter, Sortierung
 │     └─ models.rs               # Song, Playlist, Queue, EQ-State
 ├─ build-rust.ps1
 ├─ build-android.sh
 └─ gradle.properties
```

## Architektur in Kürze

Stell dir die App wie zwei Hälften vor:

1. **Oben – was du siehst (Rust + Slint):**
   Listen, Suche, Player-UI, Equalizer, Timer, Einstellungen. Der Zustand liegt in `AppState` in `rust/src/lib.rs` und wird per 60-ms-Poll mit Kotlin synchronisiert.

2. **Unten – was spielt (Kotlin + Media3):**
   `MainActivity → AndroidBridge → MusicRepository / MusicDatabaseHelper` lädt die Mediendaten. `PlayerConnection → PlaybackService (ExoPlayer)` spielt ab, dazu `SleepTimerController`, `PlaybackStateStore` und `AudioEffectsController`.

Wichtige Details für Mitwirkende (nicht löschen / nicht umbenennen):

- JNI-Signaturen immer mit `Landroid/content/Context;`, echte Activity nur über `attachActivity`/`detachActivity` halten.
- NDK-Hash-Shim in `rust/src/lib.rs` (`__hash_memory…`) ist Pflicht für NDK r29.
- Im `VisualizerTeeProcessor` den Identity-Check `out !== inputBuffer` behalten.
- Datenbankname `klang_offline.db` aus Kompatibilität nicht ändern.
- Nach Back-Button-Änderungen immer auch Warm-Relaunch testen (Prozess überlebt Activity wegen Media3-Service).

## Berechtigungen

- `READ_MEDIA_AUDIO` (ab Android 13) bzw. `READ_EXTERNAL_STORAGE` (bis Android 12) – finden lokaler Musik
- `POST_NOTIFICATIONS` – Wiedergabe-Benachrichtigung
- `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_MEDIA_PLAYBACK` – Musik im Hintergrund
- `WAKE_LOCK` – Weiterspielen bei ausgeschaltetem Display
- `WRITE_EXTERNAL_STORAGE (maxSdk 28)` – nur alter Löschpfad, ab Android 10 System-Löschdialog

## Technik-Stack

- UI: Slint (siehe `rust/Cargo.toml`), Backend `backend-android-activity-06`, Renderer `femtovg`
- Rust: `jni 0.21`, `android-activity 0.6 (native-activity)`, `ndk-context`, `rusqlite (bundled)`, `serde / serde_json`, `log + android_logger`
- Android: `core-ktx`, `kotlinx-coroutines-android`, `guava/listenablefuture` (nur das kleine Modul), Media3-Session/ExoPlayer
- Bewusst **kein** Compose, **kein** Coil, **kein** Voll-Guava in `app/build.gradle.kts` – das hält die APK schlank.

## Fehlerbehebung

| Problem | Was du prüfen kannst |
| --- | --- |
| Bibliothek leer | Audio-Leseberechtigung und Verfügbarkeit der lokalen Dateien |
| APK startet nicht | Native Bibliothek für die Geräte-ABI unter `app/src/main/jniLibs/` |
| Wiedergabe stoppt im Hintergrund | Foreground-Service, Benachrichtigungsfreigabe und gerätespezifische Energiesparregeln |
| Equalizer nicht verfügbar | Unterstützung der Audioeffekte durch Gerät und Audioausgabe |

Dateilöschungen wirken auf die lokalen Audiodateien, nicht nur auf die Bibliotheksansicht. Teste diese Funktion zunächst mit einer Kopie.

## Mitwirken

1. Issue oder Idee kurz beschreiben.
2. Erst nach grünem Build + Test auf echtem Gerät committen.
3. Doku und Kommentare auf Deutsch, Code-Bezeichner auf Englisch.
4. Bei UI-Änderungen in `app.slint` auch Deutsch- und Englisch-Strings in `I18n` pflegen.

Weitere technische Regeln: [AGENTS.md](AGENTS.md).

## Lizenz

Eine separate Lizenzdatei liegt derzeit nicht im Repository.

