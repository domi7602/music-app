use serde::{Deserialize, Serialize};

/// Container-Default: Fehlt ein Feld im Kotlin-JSON (org.json entfernt Keys mit
/// Nullwert), greift Default statt den gesamten MediaStore-Scan zu verwerfen.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct Song {
    pub id: i64,
    pub title: String,
    pub artist: String,
    pub album: String,
    #[serde(rename = "albumId")]
    pub album_id: i64,
    #[serde(rename = "durationMs")]
    pub duration_ms: i64,
    #[serde(rename = "contentUri")]
    pub content_uri: String,
    #[serde(rename = "albumArtUri")]
    pub album_art_uri: String,
    #[serde(rename = "folderName")]
    pub folder_name: String,
    #[serde(rename = "folderPath")]
    pub folder_path: String,
    #[serde(rename = "displayName")]
    pub display_name: String,
    #[serde(rename = "mimeType")]
    pub mime_type: String,
    #[serde(rename = "sizeBytes")]
    pub size_bytes: i64,
    #[serde(rename = "dateAddedSec")]
    pub date_added_sec: i64,
    #[serde(rename = "trackNumber")]
    pub track_number: i32,
    #[serde(skip)]
    pub search_key: String,
}

impl Song {
    pub fn format_label(&self) -> String {
        if let Some((_, ext)) = self.display_name.rsplit_once('.') {
            let ext_upper = ext.trim().to_uppercase();
            if !ext_upper.is_empty() && ext_upper.len() <= 5 {
                return ext_upper;
            }
        }
        let mime = self.mime_type.to_lowercase();
        if mime.contains("flac") {
            "FLAC".into()
        } else if mime.contains("mpeg") {
            "MP3".into()
        } else if mime.contains("mp4") || mime.contains("aac") {
            "M4A".into()
        } else if mime.contains("wav") {
            "WAV".into()
        } else if mime.contains("ogg") {
            "OGG".into()
        } else if mime.contains("opus") {
            "OPUS".into()
        } else {
            "AUDIO".into()
        }
    }
}

#[derive(Debug, Clone)]
pub struct Album {
    pub id: i64,
    pub name: String,
    pub artist: String,
    pub cover_song_id: i64,
    pub songs: Vec<Song>,
}

#[derive(Debug, Clone)]
pub struct Artist {
    pub name: String,
    pub album_count: usize,
    pub songs: Vec<Song>,
}

#[derive(Debug, Clone)]
pub struct MusicFolder {
    pub path: String,
    pub name: String,
    pub songs: Vec<Song>,
}

#[derive(Debug, Clone)]
pub struct Playlist {
    pub id: i64,
    pub name: String,
    pub song_ids: Vec<i64>,
    pub created_at: i64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SortOption {
    TitleAsc = 0,
    ArtistAsc = 1,
    DateAddedDesc = 2,
    DurationDesc = 3,
}

impl SortOption {
    pub fn from_index(idx: i32) -> Self {
        match idx {
            1 => Self::ArtistAsc,
            2 => Self::DateAddedDesc,
            3 => Self::DurationDesc,
            _ => Self::TitleAsc,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RepeatMode {
    Off = 0,
    All = 1,
    One = 2,
}

impl RepeatMode {
    pub fn from_i32(v: i32) -> Self {
        match v {
            1 => Self::All,
            2 => Self::One,
            _ => Self::Off,
        }
    }

    pub fn next(self) -> Self {
        match self {
            Self::Off => Self::All,
            Self::All => Self::One,
            Self::One => Self::Off,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct DeleteResult {
    #[serde(rename = "requestId")]
    pub request_id: i64,
    #[serde(rename = "songId")]
    pub song_id: i64,
    pub confirmed: bool,
}

/// Container-Default: Ein einzelne fehlende Snapshot-Felder blockieren den Poll nicht mehr.
/// Die feld-level `default`-Marker der SleepTimer-Felder bleiben redundant erhalten.
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(default)]
pub struct PlaybackSnapshot {
    #[serde(rename = "hasCurrentItem")]
    pub has_current_item: bool,
    #[serde(rename = "isPlaying")]
    pub is_playing: bool,
    #[serde(rename = "currentSongId")]
    pub current_song_id: i64,
    #[serde(rename = "currentTitle")]
    pub current_title: String,
    #[serde(rename = "currentArtist")]
    pub current_artist: String,
    #[serde(rename = "currentAlbum")]
    pub current_album: String,
    #[serde(rename = "positionMs")]
    pub position_ms: i64,
    #[serde(rename = "durationMs")]
    pub duration_ms: i64,
    #[serde(rename = "shuffleEnabled")]
    pub shuffle_enabled: bool,
    #[serde(rename = "repeatMode")]
    pub repeat_mode: i32,
    #[serde(rename = "playbackSpeed")]
    pub playback_speed: f32,
    /// 0 = aus, 1 = Countdown, 2 = Track-Ende (autoritativ: Kotlin-SleepTimerController)
    #[serde(rename = "sleepTimerMode", default)]
    pub sleep_timer_mode: i32,
    #[serde(rename = "sleepTimerRemainingMs", default)]
    pub sleep_timer_remaining_ms: i64,
    #[serde(rename = "eqAvailable", default)]
    pub eq_available: bool,
    #[serde(rename = "eqEnabled", default)]
    pub eq_enabled: bool,
}

/// Ein Queue-Eintrag aus dem MediaController (JSON aus PlayerConnection).
/// Heißt QueueEntry, um nicht mit dem Slint-generierten QueueItem zu kollidieren.
/// Container-Default: Ein lückenhafter Eintrag darf nicht die ganze Queue-Liste kippen.
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(default)]
pub struct QueueEntry {
    pub index: i32,
    pub title: String,
    pub artist: String,
    #[serde(rename = "isCurrent")]
    pub is_current: bool,
}

/// Container-Default: EqBand wird als `bands`-Element innerhalb von EqualizerState
/// gelesen — ein unvollständiges Band darf nicht den gesamten State auf Default werfen.
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(default)]
pub struct EqBand {
    pub index: i32,
    #[serde(rename = "centerFreqHz")]
    pub center_freq_hz: i32,
    #[serde(rename = "levelMb")]
    pub level_mb: i32,
}

/// Container-Default: Default-derive existiert bereits; fehlende Einzelfelder im
/// Kotlin-JSON fallen nun einzeln auf Default zurück statt via unwrap_or_default() alles zu verlieren.
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(default)]
pub struct EqualizerState {
    pub available: bool,
    pub enabled: bool,
    #[serde(rename = "minBandLevelMb")]
    pub min_band_level_mb: i32,
    #[serde(rename = "maxBandLevelMb")]
    pub max_band_level_mb: i32,
    pub bands: Vec<EqBand>,
    pub presets: Vec<String>,
    #[serde(rename = "selectedPresetIndex")]
    pub selected_preset_index: i32,
    #[serde(rename = "bassBoostAvailable")]
    pub bass_boost_available: bool,
    #[serde(rename = "bassBoostStrength")]
    pub bass_boost_strength: i32,
}

pub fn format_duration_ms(ms: i64) -> String {
    let total_secs = (ms.max(0)) / 1000;
    let hours = total_secs / 3600;
    let minutes = (total_secs % 3600) / 60;
    let seconds = total_secs % 60;
    if hours > 0 {
        format!("{hours}:{minutes:02}:{seconds:02}")
    } else {
        format!("{minutes}:{seconds:02}")
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn delete_results_require_matching_request_and_song() {
        let confirmed: DeleteResult =
            serde_json::from_value(json!({"requestId": 41, "songId": 7, "confirmed": true}))
                .unwrap();
        assert_eq!(
            confirmed,
            DeleteResult {
                request_id: 41,
                song_id: 7,
                confirmed: true,
            }
        );

        let cancelled: DeleteResult =
            serde_json::from_value(json!({"requestId": 42, "songId": 8, "confirmed": false}))
                .unwrap();
        assert!(!cancelled.confirmed);

        assert!(serde_json::from_value::<DeleteResult>(json!({
            "requestId": 41,
            "confirmed": true
        }))
        .is_err());
        assert!(serde_json::from_value::<DeleteResult>(json!({
            "requestId": "41",
            "songId": 7,
            "confirmed": true
        }))
        .is_err());
    }
}
