mod android_bridge;
mod db;
mod library;
mod models;

use crate::db::MusicDb;
use crate::library::{
    build_albums, build_artists, build_folders, filter_songs, prepare_songs, sort_songs,
};
use crate::models::{
    format_duration_ms, Album, Artist, MusicFolder, Playlist, QueueEntry, RepeatMode, Song,
    SortOption,
};
use log::info;
use slint::{
    ComponentHandle, Image, Model, ModelRc, Rgba8Pixel, SharedPixelBuffer, SharedString, VecModel,
};
use std::cell::RefCell;
use std::collections::{HashMap, HashSet, VecDeque};
use std::path::PathBuf;
use std::rc::Rc;
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

slint::include_modules!();

const LIST_ART_PX: i32 = 128;
const BIG_ART_PX: i32 = 600;
const CACHE_CAP: usize = 400;
const QUEUE_CAP: usize = 40;
/// Verzögerter autoritativer EQ-Refresh nach Mutationen: Kotlin schreibt
/// async über den Main-Handler, deshalb erst nach Ablauf dieser Frist
/// zurücklesen (optimistische UI-Werte überbrücken die Lücke).
const EQ_REFRESH_DELAY: Duration = Duration::from_millis(400);

struct ArtJob {
    song_id: i64,
    content_uri: String,
    art_uri: String,
    size: i32,
    big: bool,
}

struct ArtQueue {
    jobs: Mutex<Vec<ArtJob>>,
    cv: Condvar,
}

type ArtResult = (i64, bool, Option<(u32, u32, Vec<u8>)>);

fn spawn_art_workers(queue: Arc<ArtQueue>, tx: Sender<ArtResult>) {
    for _ in 0..2 {
        let queue = Arc::clone(&queue);
        let tx = tx.clone();
        std::thread::spawn(move || loop {
            // LIFO: zuletzt angeforderte (= sichtbare) Cover zuerst
            let job = {
                let mut g = queue.jobs.lock().unwrap();
                while g.is_empty() {
                    g = queue.cv.wait(g).unwrap();
                }
                g.pop().unwrap()
            };
            let r = android_bridge::load_album_art_rgba(&job.content_uri, &job.art_uri, job.size);
            if tx.send((job.song_id, job.big, r)).is_err() {
                break;
            }
        });
    }
}

fn to_buffer(w: u32, h: u32, pixels: &[u8]) -> SharedPixelBuffer<Rgba8Pixel> {
    let mut buf = SharedPixelBuffer::<Rgba8Pixel>::new(w, h);
    buf.make_mut_bytes().copy_from_slice(pixels);
    buf
}

fn patch_rows<F: FnMut(&mut SongItem) -> bool>(m: &VecModel<SongItem>, mut f: F) {
    for i in 0..m.row_count() {
        if let Some(mut r) = m.row_data(i) {
            if f(&mut r) {
                m.set_row_data(i, r);
            }
        }
    }
}

/// Akzent-Paletten (accent, accent-2, accent-3):
/// 0 Violett (Default), 1 Blau, 2 Türkis, 3 Grün, 4 Amber, 5 Pink.
fn accent_palette(idx: i32) -> [(u8, u8, u8); 3] {
    match idx {
        1 => [(59, 130, 246), (96, 165, 250), (147, 197, 253)],
        2 => [(20, 184, 166), (45, 212, 191), (94, 234, 212)],
        3 => [(34, 197, 94), (74, 222, 128), (134, 239, 172)],
        4 => [(245, 158, 11), (251, 191, 36), (253, 230, 138)],
        5 => [(236, 72, 153), (244, 114, 182), (249, 168, 212)],
        _ => [(108, 99, 255), (139, 123, 255), (168, 157, 255)],
    }
}

/// Theme-Global live umfärben — die komplette UI folgt den Token-Bindungen.
fn apply_accent(ui: &AppWindow, idx: i32) {
    let [a, b, c] = accent_palette(idx);
    let theme = ui.global::<Theme>();
    theme.set_accent(slint::Color::from_rgb_u8(a.0, a.1, a.2));
    theme.set_accent_2(slint::Color::from_rgb_u8(b.0, b.1, b.2));
    theme.set_accent_3(slint::Color::from_rgb_u8(c.0, c.1, c.2));
    ui.set_accent_index(idx);
}

struct AppState {
    db: Option<MusicDb>,
    cache_path: Option<PathBuf>,
    all_songs: Vec<Song>,
    song_index: HashMap<i64, usize>,
    visible_songs: Vec<Song>,
    detail_songs: Vec<Song>,
    favorite_songs: Vec<Song>,
    albums: Vec<Album>,
    artists: Vec<Artist>,
    folders: Vec<MusicFolder>,
    playlists: Vec<Playlist>,
    favorite_ids: HashSet<i64>,
    favorite_list: Vec<i64>,

    songs_model: Rc<VecModel<SongItem>>,
    fav_model: Rc<VecModel<SongItem>>,
    detail_model: Rc<VecModel<SongItem>>,
    album_model: Rc<VecModel<AlbumItem>>,
    viz_model: Rc<VecModel<VisualizerBand>>,
    queue_model: Rc<VecModel<QueueItem>>,
    queue_dirty: bool,
    queue_tick: u32,

    art_cache: HashMap<i64, SharedPixelBuffer<Rgba8Pixel>>,
    art_order: VecDeque<i64>,
    art_missing: HashSet<i64>,
    art_pending: HashSet<i64>,
    art_queue: Arc<ArtQueue>,
    art_rx: Receiver<ArtResult>,
    big_requested: i64,

    scan_rx: Option<Receiver<Vec<Song>>>,

    sort: SortOption,
    search_query: String,
    favorites_only: bool,
    detail_mode: i32,
    current_playlist_id: Option<i64>,
    picker_song_id: Option<i64>,

    current_song_id: i64,
    repeat_mode: RepeatMode,
    playback_speed: f32,
    shuffle_enabled: bool,
    toggle_hold_until: Option<Instant>,

    scan_done: bool,
    restore_attempted: bool,

    // Equalizer: dauerhaftes Band-Model, beim UI-Setup EINMAL an die
    // Property gebunden und danach nur noch in-place aktualisiert
    // (set_row_data) — kein ModelRc-Austausch, sonst starten die Slider-
    // Animationen neu. eq_refresh_at = Frist für den verzögerten
    // autoritativen Refresh nach EQ-Mutationen (Kotlin mutiert async via
    // mainHandler.post, ein synchrones Zurücklesen sähe stale Werte).
    eq_bands_model: Rc<VecModel<EqBandItem>>,
    eq_refresh_at: Option<Instant>,

    // Back-Taste: Kotlin zählt nur (dispatchKeyEvent konsumiert den Key),
    // der 60-ms-Poll vergleicht hiermit den Zählerstand.
    back_seq: i32,
}

impl AppState {
    fn new(db: Option<MusicDb>, cache_path: Option<PathBuf>) -> Self {
        let art_queue = Arc::new(ArtQueue {
            jobs: Mutex::new(Vec::new()),
            cv: Condvar::new(),
        });
        let (tx, rx) = channel();
        spawn_art_workers(Arc::clone(&art_queue), tx);
        Self {
            db,
            cache_path,
            all_songs: Vec::new(),
            song_index: HashMap::new(),
            visible_songs: Vec::new(),
            detail_songs: Vec::new(),
            favorite_songs: Vec::new(),
            albums: Vec::new(),
            artists: Vec::new(),
            folders: Vec::new(),
            playlists: Vec::new(),
            favorite_ids: HashSet::new(),
            favorite_list: Vec::new(),
            songs_model: Rc::new(VecModel::default()),
            fav_model: Rc::new(VecModel::default()),
            detail_model: Rc::new(VecModel::default()),
            album_model: Rc::new(VecModel::default()),
            viz_model: Rc::new(VecModel::from(
                (0..24).map(|_| VisualizerBand { level: 0.0 }).collect::<Vec<_>>(),
            )),
            queue_model: Rc::new(VecModel::default()),
            queue_dirty: false,
            queue_tick: 0,
            art_cache: HashMap::new(),
            art_order: VecDeque::new(),
            art_missing: HashSet::new(),
            art_pending: HashSet::new(),
            art_queue,
            art_rx: rx,
            big_requested: -1,
            scan_rx: None,
            sort: SortOption::TitleAsc,
            search_query: String::new(),
            favorites_only: false,
            detail_mode: 0,
            current_playlist_id: None,
            picker_song_id: None,
            current_song_id: -1,
            repeat_mode: RepeatMode::Off,
            playback_speed: 1.0,
            shuffle_enabled: false,
            toggle_hold_until: None,
            scan_done: false,
            restore_attempted: false,
            eq_bands_model: Rc::new(VecModel::default()),
            eq_refresh_at: None,
            back_seq: 0,
        }
    }

    // ---------- Cover (pro Song, asynchron, LRU-begrenzt) ----------

    fn cached_cover(&self, song_id: i64) -> (Image, bool) {
        match self.art_cache.get(&song_id) {
            Some(buf) => (Image::from_rgba8(buf.clone()), true),
            None => (Image::default(), false),
        }
    }

    fn push_job(&mut self, song_id: i64, size: i32, big: bool) {
        let Some(&idx) = self.song_index.get(&song_id) else {
            return;
        };
        let s = &self.all_songs[idx];
        let job = ArtJob {
            song_id,
            content_uri: s.content_uri.clone(),
            art_uri: s.album_art_uri.clone(),
            size,
            big,
        };
        let queue = Arc::clone(&self.art_queue);
        let mut jobs = queue.jobs.lock().unwrap();
        jobs.push(job);
        while jobs.len() > QUEUE_CAP {
            let old = jobs.remove(0);
            if !old.big {
                self.art_pending.remove(&old.song_id);
            }
        }
        drop(jobs);
        queue.cv.notify_one();
    }

    fn request_cover(&mut self, song_id: i64) {
        if self.art_cache.contains_key(&song_id)
            || self.art_missing.contains(&song_id)
            || self.art_pending.contains(&song_id)
        {
            return;
        }
        self.art_pending.insert(song_id);
        self.push_job(song_id, LIST_ART_PX, false);
    }

    fn cache_insert(&mut self, id: i64, buf: SharedPixelBuffer<Rgba8Pixel>) {
        if self.art_cache.insert(id, buf).is_none() {
            self.art_order.push_back(id);
            while self.art_order.len() > CACHE_CAP {
                if let Some(old) = self.art_order.pop_front() {
                    self.art_cache.remove(&old);
                }
            }
        }
    }

    fn apply_cover_results(&mut self, ui: &AppWindow, results: Vec<ArtResult>) {
        let mut fresh: HashMap<i64, SharedPixelBuffer<Rgba8Pixel>> = HashMap::new();
        for (id, big, data) in results {
            if big {
                if id == self.current_song_id {
                    if let Some((w, h, px)) = data {
                        ui.set_current_cover(Image::from_rgba8(to_buffer(w, h, &px)));
                        ui.set_current_has_cover(true);
                    }
                }
                continue;
            }
            self.art_pending.remove(&id);
            match data {
                Some((w, h, px)) => {
                    let buf = to_buffer(w, h, &px);
                    self.cache_insert(id, buf.clone());
                    fresh.insert(id, buf);
                }
                None => {
                    self.art_missing.insert(id);
                }
            }
        }
        if fresh.is_empty() {
            return;
        }
        for m in [&self.songs_model, &self.fav_model, &self.detail_model] {
            patch_rows(m, |r| match fresh.get(&(r.id as i64)) {
                Some(buf) if !r.has_cover => {
                    r.cover = Image::from_rgba8(buf.clone());
                    r.has_cover = true;
                    true
                }
                _ => false,
            });
        }
        for i in 0..self.album_model.row_count() {
            if let Some(mut a) = self.album_model.row_data(i) {
                if !a.has_cover {
                    if let Some(buf) = fresh.get(&(a.cover_song_id as i64)) {
                        a.cover = Image::from_rgba8(buf.clone());
                        a.has_cover = true;
                        self.album_model.set_row_data(i, a);
                    }
                }
            }
        }
    }

    // ---------- Items & Modelle ----------

    fn item(&self, s: &Song) -> SongItem {
        let (cover, has_cover) = self.cached_cover(s.id);
        SongItem {
            id: s.id as i32,
            title: SharedString::from(&s.title),
            artist: SharedString::from(&s.artist),
            album: SharedString::from(&s.album),
            duration_text: SharedString::from(format_duration_ms(s.duration_ms)),
            format_label: SharedString::from(s.format_label()),
            is_favorite: self.favorite_ids.contains(&s.id),
            cover,
            has_cover,
        }
    }

    fn items(&self, songs: &[Song]) -> Vec<SongItem> {
        songs.iter().map(|s| self.item(s)).collect()
    }

    fn reload_db_data(&mut self) {
        if let Some(db) = &self.db {
            self.favorite_list = db.get_favorite_list().unwrap_or_default();
            self.favorite_ids = self.favorite_list.iter().copied().collect();
            self.playlists = db.get_playlists().unwrap_or_default();
        }
    }

    fn song_by_id(&self, id: i64) -> Option<&Song> {
        self.song_index.get(&id).map(|&i| &self.all_songs[i])
    }

    fn refresh_favorites(&mut self, ui: &AppWindow) {
        self.favorite_songs = self
            .favorite_list
            .iter()
            .filter_map(|id| self.song_by_id(*id).cloned())
            .collect();
        self.fav_model.set_vec(self.items(&self.favorite_songs));
        ui.set_favorite_count(self.favorite_songs.len() as i32);
    }

    /// Songliste (Suche / Sortierung / Nur-Favoriten) + Favoriten neu aufbauen.
    fn refresh_song_lists(&mut self, ui: &AppWindow) {
        let only = if self.favorites_only {
            Some(&self.favorite_ids)
        } else {
            None
        };
        let mut filtered = filter_songs(&self.all_songs, &self.search_query, only);
        sort_songs(&mut filtered, self.sort);
        self.visible_songs = filtered;
        self.songs_model.set_vec(self.items(&self.visible_songs));
        self.refresh_favorites(ui);

        ui.set_favorites_only(self.favorites_only);
        // Sort-Label leitet die UI per I18n aus dem Index ab (DE/EN schaltbar)
        ui.set_sort_index(self.sort as i32);
    }

    /// Queue-Snapshot aus dem MediaController ziehen und ins Modell schieben.
    fn refresh_queue(&mut self, _ui: &AppWindow) {
        self.queue_dirty = false;
        let Some(json) = android_bridge::get_queue_json() else { return };
        let Ok(entries) = serde_json::from_str::<Vec<QueueEntry>>(&json) else { return };
        let items: Vec<QueueItem> = entries
            .into_iter()
            .map(|q| QueueItem {
                index: q.index,
                title: SharedString::from(q.title),
                artist: SharedString::from(q.artist),
                is_current: q.is_current,
            })
            .collect();
        self.queue_model.set_vec(items);
    }

    /// Nur die Herz-Markierungen in bestehenden Zeilen aktualisieren (kein Rebuild).
    fn sync_favorite_flags(&self) {
        let favs = &self.favorite_ids;
        for m in [&self.songs_model, &self.detail_model] {
            patch_rows(m, |r| {
                let f = favs.contains(&(r.id as i64));
                if r.is_favorite != f {
                    r.is_favorite = f;
                    true
                } else {
                    false
                }
            });
        }
    }

    fn refresh_playlists(&self, ui: &AppWindow) {
        let items: Vec<PlaylistItem> = self
            .playlists
            .iter()
            .map(|p| PlaylistItem {
                id: p.id as i32,
                name: SharedString::from(&p.name),
                song_count: p.song_ids.len() as i32,
            })
            .collect();
        ui.set_playlists(ModelRc::new(VecModel::from(items)));
    }

    /// Alben / Künstler / Ordner / Playlists (nur nach einem Scan nötig).
    fn rebuild_collections(&mut self, ui: &AppWindow) {
        self.albums = build_albums(&self.all_songs);
        self.artists = build_artists(&self.all_songs);
        self.folders = build_folders(&self.all_songs);

        let album_items: Vec<AlbumItem> = self
            .albums
            .iter()
            .map(|a| {
                let (cover, has_cover) = self.cached_cover(a.cover_song_id);
                AlbumItem {
                    id: a.id as i32,
                    name: SharedString::from(&a.name),
                    artist: SharedString::from(&a.artist),
                    song_count: a.songs.len() as i32,
                    cover_song_id: a.cover_song_id as i32,
                    cover,
                    has_cover,
                }
            })
            .collect();
        self.album_model.set_vec(album_items);

        let artist_items: Vec<ArtistItem> = self
            .artists
            .iter()
            .map(|ar| ArtistItem {
                name: SharedString::from(&ar.name),
                album_count: ar.album_count as i32,
                song_count: ar.songs.len() as i32,
            })
            .collect();
        ui.set_artists(ModelRc::new(VecModel::from(artist_items)));

        let folder_items: Vec<FolderItem> = self
            .folders
            .iter()
            .map(|f| FolderItem {
                path: SharedString::from(&f.path),
                name: SharedString::from(&f.name),
                song_count: f.songs.len() as i32,
            })
            .collect();
        ui.set_folders(ModelRc::new(VecModel::from(folder_items)));

        self.refresh_playlists(ui);
        ui.set_total_song_count(self.all_songs.len() as i32);
    }

    fn set_detail(&mut self, ui: &AppWindow, mode: i32, title: &str, songs: Vec<Song>) {
        self.detail_mode = mode;
        self.detail_model.set_vec(self.items(&songs));
        self.detail_songs = songs;
        ui.set_detail_title(SharedString::from(title));
        ui.set_detail_mode(mode);
    }

    // ---------- Scan ----------

    fn apply_songs(&mut self, ui: &AppWindow, songs: Vec<Song>) {
        self.all_songs = prepare_songs(songs);
        self.song_index = self
            .all_songs
            .iter()
            .enumerate()
            .map(|(i, s)| (s.id, i))
            .collect();
        self.art_missing.clear();
        // Offene Detail-Ansicht würde nach Rescan veraltete Songs zeigen —
        // zurück in die Übersicht statt halbwahrer Listen
        self.detail_mode = 0;
        self.current_playlist_id = None;
        self.detail_songs.clear();
        ui.set_detail_mode(0);

        self.reload_db_data();
        self.rebuild_collections(ui);
        self.refresh_song_lists(ui);

        // Persistierte Queue einmalig wiederherstellen (nach erstem Bibliotheks-Stand,
        // egal ob aus Cache oder Scan; restoreQueueIfEmpty spielt nicht automatisch)
        if !self.restore_attempted {
            self.restore_attempted = true;
            android_bridge::restore_queue(&self.all_songs);
        }
    }

    fn load_cached_library(&mut self, ui: &AppWindow) {
        let Some(path) = &self.cache_path else { return };
        if let Ok(text) = std::fs::read_to_string(path) {
            if let Ok(songs) = serde_json::from_str::<Vec<Song>>(&text) {
                if !songs.is_empty() {
                    self.apply_songs(ui, songs);
                }
            }
        }
    }

    fn start_scan(&mut self, ui: &AppWindow) {
        if self.scan_rx.is_some() {
            return;
        }
        ui.set_is_scanning(true);
        let (tx, rx) = channel();
        self.scan_rx = Some(rx);
        std::thread::spawn(move || {
            let _ = tx.send(android_bridge::scan_media_store_songs());
        });
    }

    fn poll_scan(&mut self, ui: &AppWindow) {
        let Some(rx) = &self.scan_rx else { return };
        if let Ok(songs) = rx.try_recv() {
            self.scan_rx = None;
            self.scan_done = true;
            if let Some(path) = &self.cache_path {
                if let Ok(json) = serde_json::to_string(&songs) {
                    let _ = std::fs::write(path, json);
                }
            }
            self.apply_songs(ui, songs);
            ui.set_is_scanning(false);
        }
    }

    // ---------- Equalizer (IN-PLACE-Refresh statt ModelRc-Austausch) ----------

    /// Autoritativen EQ-Zustand aus Kotlin ziehen und in die UI schreiben.
    /// eq_bands wird bewusst NIE durch ein neues ModelRc ersetzt: Bei
    /// gleicher Zeilenzahl werden die Zeilen per set_row_data in-place
    /// aktualisiert, damit laufende Slider-Animationen weiterlaufen statt
    /// neu zu starten. Nur bei abweichender Zeilenzahl (erstmaliger Aufbau,
    /// anderer EQ) greift der einmalige set_vec-Fallback.
    fn refresh_eq(&self, ui: &AppWindow) {
        let eq = android_bridge::get_equalizer_state();
        ui.set_eq_available(eq.available);
        ui.set_eq_enabled(eq.enabled);
        ui.set_eq_min_mb(eq.min_band_level_mb);
        ui.set_eq_max_mb(eq.max_band_level_mb);
        ui.set_bass_boost_available(eq.bass_boost_available);
        ui.set_bass_boost_strength(eq.bass_boost_strength);
        ui.set_eq_presets(ModelRc::new(VecModel::from(
            eq.presets.iter().map(|p| SharedString::from(p.as_str())).collect::<Vec<_>>(),
        )));
        ui.set_eq_preset_count(eq.presets.len() as i32);
        ui.set_eq_selected_preset(eq.selected_preset_index);
        // Preset-Name nur für einen gültigen Index; -1 = "Eigene"/Custom.
        // Bleibt der Name leer, zeigt der Chip seinen I18n.eq-custom-Fallback
        // — der Label-String lebt ausschließlich in der Slint-I18n-Global.
        let preset_name = if eq.selected_preset_index >= 0 {
            eq.presets
                .get(eq.selected_preset_index as usize)
                .cloned()
                .unwrap_or_default()
        } else {
            String::new()
        };
        ui.set_eq_preset_name(SharedString::from(preset_name));
        let bands: Vec<EqBandItem> = eq
            .bands
            .into_iter()
            .map(|b| {
                let label = if b.center_freq_hz >= 1000 {
                    format!("{} kHz", b.center_freq_hz / 1000)
                } else {
                    format!("{} Hz", b.center_freq_hz)
                };
                EqBandItem {
                    index: b.index,
                    freq_label: SharedString::from(label),
                    level_mb: b.level_mb,
                }
            })
            .collect();
        let model = &self.eq_bands_model;
        if model.row_count() == bands.len() {
            for (i, item) in bands.into_iter().enumerate() {
                model.set_row_data(i, item);
            }
        } else {
            model.set_vec(bands);
        }
    }
}

#[no_mangle]
pub extern "C" fn android_main(app: slint::android::AndroidApp) {
    android_logger::init_once(
        android_logger::Config::default()
            .with_max_level(log::LevelFilter::Info)
            .with_tag("MusicRust"),
    );
    info!("Starting Music (Rust + Slint)");

    if let Err(e) = slint::android::init(app) {
        log::error!("Failed to initialize Slint Android backend: {:?}", e);
        return;
    }

    let ui = AppWindow::new().expect("Failed to create AppWindow");

    let files_dir = android_bridge::get_files_dir();
    let db = files_dir.as_ref().and_then(|dir| {
        // DB-Dateiname bleibt unverändert, damit Favoriten & Playlists erhalten bleiben
        MusicDb::open(&dir.join("klang_offline.db")).ok()
    });
    let cache_path = files_dir.map(|d| d.join("library_cache.json"));

    android_bridge::init_player_connection();

    let state = Rc::new(RefCell::new(AppState::new(db, cache_path)));

    // Back-Zaehler initial uebernehmen: Der Prozess (Media3-Service) ueberlebt
    // die Activity — bei Warm-Relaunch behaelt Kotlin seinen alten Zaehlerstand
    // (echte Back-Druecker der vorherigen Session), waehrend Rust frisch bei 0
    // startet. Ohne Sync wuerde der ERSTE Poll das als frischen Back lesen und
    // die gerade geoeffnete App sofort selbst beenden (finish_activity).
    {
        let mut s = state.borrow_mut();
        s.back_seq = android_bridge::get_back_request_seq();
    }
    {
        let s = state.borrow();
        ui.set_songs(ModelRc::from(s.songs_model.clone()));
        ui.set_favorite_songs(ModelRc::from(s.fav_model.clone()));
        ui.set_detail_songs(ModelRc::from(s.detail_model.clone()));
        ui.set_albums(ModelRc::from(s.album_model.clone()));
        ui.set_visualizer_bands(ModelRc::from(s.viz_model.clone()));
        ui.set_queue_items(ModelRc::from(s.queue_model.clone()));
        // EQ-Bänder hängen von Anfang an am dauerhaften AppState-Model;
        // alle späteren Updates laufen in-place (set_row_data/set_vec),
        // die Property wird nie wieder durch ein neues ModelRc ersetzt.
        ui.set_eq_bands(ModelRc::from(s.eq_bands_model.clone()));
    }

    // Einstellungen aus der DB laden: Akzentfarbe + Sprache. Die Slint-Globals
    // (Theme/I18n) sind von Rust aus schreibbar — die komplette UI färbt sich
    // um bzw. übersetzt, ohne dass ein Element neu gebaut wird.
    {
        let s = state.borrow();
        let accent_idx = s
            .db
            .as_ref()
            .and_then(|db| db.get_setting("accent"))
            .and_then(|v| v.parse::<i32>().ok())
            .unwrap_or(0);
        apply_accent(&ui, accent_idx);
        let language = s
            .db
            .as_ref()
            .and_then(|db| db.get_setting("language"))
            .and_then(|v| v.parse::<i32>().ok())
            .unwrap_or(0);
        ui.global::<I18n>().set_language(language);
    }

    // Settings-Callbacks: Akzent & Sprache live schalten + in der DB persistieren
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_set_accent(move |idx| {
            let Some(ui) = ui_weak.upgrade() else { return };
            apply_accent(&ui, idx);
            if let Ok(s) = st.try_borrow() {
                if let Some(db) = &s.db {
                    let _ = db.set_setting("accent", &idx.to_string());
                }
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_set_language(move |lang| {
            let Some(ui) = ui_weak.upgrade() else { return };
            ui.global::<I18n>().set_language(lang);
            if let Ok(s) = st.try_borrow() {
                if let Some(db) = &s.db {
                    let _ = db.set_setting("language", &lang.to_string());
                }
            }
        });
    }

    // Native Track-Entfernung: URI des aktuellen Songs an Kotlin reichen —
    // der System-Dialog übernimmt die eigentliche Bestätigung.
    {
        let st = Rc::clone(&state);
        ui.on_delete_current_track(move || {
            if let Ok(s) = st.try_borrow() {
                if let Some(song) = s.song_by_id(s.current_song_id) {
                    android_bridge::request_delete_track(&song.content_uri);
                }
            }
        });
    }

    // Queue-Ansicht: Snapshot ziehen bei Öffnung; Mutationen setzen das
    // Dirty-Flag und der Sync-Tick zieht ~250 ms später frisch (die
    // Kotlin-Mutationen laufen async über den Main-Handler).
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_open_queue(move || {
            if let Some(ui) = ui_weak.upgrade() {
                if let Ok(mut s) = st.try_borrow_mut() {
                    s.refresh_queue(&ui);
                }
            }
        });
    }
    {
        let st = Rc::clone(&state);
        ui.on_move_queue_item(move |from, to| {
            android_bridge::move_queue_item(from, to);
            if let Ok(mut s) = st.try_borrow_mut() {
                s.queue_dirty = true;
            }
        });
    }
    {
        let st = Rc::clone(&state);
        ui.on_remove_queue_item(move |index| {
            android_bridge::remove_queue_item(index);
            if let Ok(mut s) = st.try_borrow_mut() {
                s.queue_dirty = true;
            }
        });
    }
    {
        let st = Rc::clone(&state);
        ui.on_jump_to_queue_item(move |index| {
            android_bridge::jump_to_queue_item(index);
            if let Ok(mut s) = st.try_borrow_mut() {
                s.queue_dirty = true;
            }
        });
    }

    let has_perm = android_bridge::has_audio_permission();
    ui.set_has_permission(has_perm);

    if has_perm {
        let mut s = state.borrow_mut();
        s.load_cached_library(&ui);
        s.start_scan(&ui);
    }

    // Permission callbacks
    ui.on_request_permission(|| {
        android_bridge::request_audio_permission();
    });
    ui.on_open_app_settings(|| {
        android_bridge::open_app_settings();
    });

    // Refresh
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_refresh_library(move || {
            if let Some(ui) = ui_weak.upgrade() {
                st.borrow_mut().start_scan(&ui);
            }
        });
    }

    // Cover lazy laden (wird von sichtbaren Zeilen angefordert)
    {
        let st = Rc::clone(&state);
        ui.on_request_cover(move |id| {
            if let Ok(mut s) = st.try_borrow_mut() {
                s.request_cover(id as i64);
            }
        });
    }

    // Search (mit Debounce) & Sort & Favoriten-Filter
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        let timer = Rc::new(slint::Timer::default());
        ui.on_search_changed(move |q| {
            let ui_weak = ui_weak.clone();
            let st = Rc::clone(&st);
            let q = q.to_string();
            timer.start(
                slint::TimerMode::SingleShot,
                Duration::from_millis(150),
                move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        let mut s = st.borrow_mut();
                        s.search_query = q.clone();
                        s.refresh_song_lists(&ui);
                    }
                },
            );
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_cycle_sort(move || {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                let next_idx = (s.sort as i32 + 1) % 4;
                s.sort = SortOption::from_index(next_idx);
                s.refresh_song_lists(&ui);
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_toggle_favorites_only(move || {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                s.favorites_only = !s.favorites_only;
                s.refresh_song_lists(&ui);
            }
        });
    }

    // Tab & Detail Navigation
    {
        let st = Rc::clone(&state);
        ui.on_tab_changed(move |_| {
            let mut s = st.borrow_mut();
            s.detail_mode = 0;
            s.current_playlist_id = None;
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_back_from_detail(move || {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                s.detail_mode = 0;
                s.current_playlist_id = None;
                ui.set_detail_mode(0);
            }
        });
    }

    // Open Album / Artist / Folder / Playlist
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_open_album(move |album_id| {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                if let Some(album) = s.albums.get(album_id as usize).cloned() {
                    s.set_detail(&ui, 1, &album.name, album.songs);
                }
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_open_artist(move |name| {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                if let Some(ar) = s.artists.iter().find(|a| a.name == name.as_str()).cloned() {
                    s.set_detail(&ui, 2, &ar.name, ar.songs);
                }
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_open_folder(move |path| {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                if let Some(f) = s.folders.iter().find(|f| f.path == path.as_str()).cloned() {
                    s.set_detail(&ui, 3, &f.name, f.songs);
                }
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_open_playlist(move |pl_id| {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                if let Some(pl) = s.playlists.iter().find(|p| p.id == pl_id as i64).cloned() {
                    let songs: Vec<Song> = pl
                        .song_ids
                        .iter()
                        .filter_map(|id| s.song_by_id(*id).cloned())
                        .collect();
                    s.current_playlist_id = Some(pl.id);
                    s.set_detail(&ui, 4, &pl.name, songs);
                }
            }
        });
    }

    // Playback callbacks
    {
        let st = Rc::clone(&state);
        ui.on_play_song_from_list(move |song_id, list_kind| {
            let s = st.borrow();
            let list = match list_kind {
                1 => &s.detail_songs,
                2 => &s.favorite_songs,
                _ => &s.visible_songs,
            };
            if let Some(idx) = list.iter().position(|x| x.id == song_id as i64) {
                android_bridge::play_queue(list, idx, 0);
            }
        });
    }
    {
        let st = Rc::clone(&state);
        ui.on_play_all_detail(move || {
            let s = st.borrow();
            if !s.detail_songs.is_empty() {
                android_bridge::play_queue(&s.detail_songs, 0, 0);
            }
        });
    }
    ui.on_toggle_play_pause(|| android_bridge::toggle_play_pause());
    ui.on_play_next(|| android_bridge::play_next());
    ui.on_play_previous(|| android_bridge::play_previous());
    ui.on_seek_to(|pos| android_bridge::seek_to(pos as i64));
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_toggle_shuffle(move || {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                // Ziel-State in Rust führen, nicht die vom Poll überschriebene
                // UI-Property, und kurz gegen Snapshot-Echos sperren
                let next = !s.shuffle_enabled;
                s.shuffle_enabled = next;
                s.toggle_hold_until = Some(Instant::now());
                ui.set_shuffle_enabled(next);
                android_bridge::set_shuffle(next);
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_cycle_repeat(move || {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                s.repeat_mode = s.repeat_mode.next();
                s.toggle_hold_until = Some(Instant::now());
                let mode = s.repeat_mode as i32;
                ui.set_repeat_mode(mode);
                android_bridge::set_repeat_mode(mode);
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_cycle_speed(move || {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                let speeds = [0.75f32, 1.0, 1.25, 1.5, 2.0];
                let idx = speeds
                    .iter()
                    .position(|&sp| (sp - s.playback_speed).abs() < 0.05)
                    .unwrap_or(1);
                let next = speeds[(idx + 1) % speeds.len()];
                s.playback_speed = next;
                s.toggle_hold_until = Some(Instant::now());
                ui.set_playback_speed(next);
                android_bridge::set_playback_speed(next);
            }
        });
    }

    // Favorites & Playlists
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_toggle_favorite(move |song_id| {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                if let Some(db) = &s.db {
                    let _ = db.toggle_favorite(song_id as i64);
                }
                s.reload_db_data();
                if s.favorites_only {
                    s.refresh_song_lists(&ui);
                } else {
                    s.refresh_favorites(&ui);
                }
                s.sync_favorite_flags();
                if s.current_song_id == song_id as i64 {
                    ui.set_current_is_favorite(s.favorite_ids.contains(&s.current_song_id));
                }
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_open_playlist_picker(move |song_id| {
            if let Some(ui) = ui_weak.upgrade() {
                st.borrow_mut().picker_song_id = Some(song_id as i64);
                ui.set_show_playlist_picker(true);
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_create_playlist(move |name| {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                if let Some(db) = &s.db {
                    let _ = db.create_playlist(name.as_str());
                }
                s.reload_db_data();
                s.refresh_playlists(&ui);
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_add_to_playlist(move |pl_id| {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                if let Some(song_id) = s.picker_song_id {
                    if let Some(db) = &s.db {
                        let _ = db.add_song_to_playlist(pl_id as i64, song_id);
                    }
                    s.reload_db_data();
                    s.refresh_playlists(&ui);
                }
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_remove_from_current_playlist(move |song_id| {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                if let Some(pl_id) = s.current_playlist_id {
                    if let Some(db) = &s.db {
                        let _ = db.remove_song_from_playlist(pl_id, song_id as i64);
                    }
                    s.reload_db_data();
                    s.detail_songs.retain(|x| x.id != song_id as i64);
                    let items = s.items(&s.detail_songs);
                    s.detail_model.set_vec(items);
                    s.refresh_playlists(&ui);
                }
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_delete_playlist(move |pl_id| {
            if let Some(ui) = ui_weak.upgrade() {
                let mut s = st.borrow_mut();
                if let Some(db) = &s.db {
                    let _ = db.delete_playlist(pl_id as i64);
                }
                s.reload_db_data();
                s.refresh_playlists(&ui);
            }
        });
    }

    // Sleep Timer — Enforcement im Kotlin-SleepTimerController (PlaybackService):
    // Der Countdown läuft damit weiter, auch wenn die Activity (und damit der
    // Slint-Event-Loop) bereits zerstört ist. Das UI-Label wird aus dem Snapshot gezogen.
    {
        let ui_weak = ui.as_weak();
        ui.on_start_sleep_countdown(move |minutes| {
            if let Some(ui) = ui_weak.upgrade() {
                android_bridge::start_sleep_countdown(minutes);
                ui.set_sleep_timer_active(true);
                ui.set_sleep_timer_label(SharedString::from(format!("{minutes}:00")));
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        ui.on_start_sleep_end_of_track(move || {
            if let Some(ui) = ui_weak.upgrade() {
                android_bridge::start_sleep_end_of_track();
                ui.set_sleep_timer_active(true);
                ui.set_sleep_timer_label(SharedString::from("Track-Ende"));
            }
        });
    }
    {
        let ui_weak = ui.as_weak();
        ui.on_cancel_sleep_timer(move || {
            if let Some(ui) = ui_weak.upgrade() {
                android_bridge::cancel_sleep_timer();
                ui.set_sleep_timer_active(false);
                ui.set_sleep_timer_label(SharedString::from("Aus"));
            }
        });
    }

    // Equalizer: Der Refresh läuft zentral über AppState::refresh_eq —
    // er liest den Kotlin-Zustand und schreibt die Bänder IN-PLACE in das
    // beim UI-Setup gebundene Model (kein ModelRc-Austausch, damit laufende
    // Slider-Animationen nicht neu starten).
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_open_equalizer(move || {
            let Some(ui) = ui_weak.upgrade() else { return };
            if let Ok(s) = st.try_borrow() {
                s.refresh_eq(&ui);
            }
        });
    }
    // EQ-Mutationen laufen in Kotlin async über den Main-Handler. Deshalb
    // wird eq_refresh_at als Healing-Frist gesetzt (vor dem Bridge-Call) —
    // der 250-ms-Sync-Timer zieht danach einmalig autoritativ nach
    // (Schritt 1.5), statt wie früher stale Werte synchron zurückzulesen.
    {
        let st = Rc::clone(&state);
        ui.on_set_eq_enabled(move |en| {
            if let Ok(mut s) = st.try_borrow_mut() {
                s.eq_refresh_at = Some(Instant::now() + EQ_REFRESH_DELAY);
            }
            android_bridge::set_eq_enabled(en);
        });
    }
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        ui.on_set_eq_band(move |idx, mb| {
            android_bridge::set_eq_band(idx, mb);
            let Some(ui) = ui_weak.upgrade() else { return };
            let Ok(mut s) = st.try_borrow_mut() else { return };
            // Optimistisch: Band-Zeile sofort in-place auf den neuen Pegel
            // heben (freq_label der bestehenden Zeile bleibt unverändert) —
            // der Slider springt so nicht auf den alten Kotlin-Wert zurück.
            let row = idx.max(0) as usize;
            if let Some(band) = s.eq_bands_model.row_data(row) {
                s.eq_bands_model.set_row_data(
                    row,
                    EqBandItem {
                        index: band.index,
                        freq_label: band.freq_label,
                        level_mb: mb,
                    },
                );
            }
            // Preset-Chip: Eine manuelle Band-Änderung hebt die Preset-Wahl
            // auf. preset_name leeren — der Chip zeigt darüber seinen
            // I18n.eq-custom-Fallback ("Eigene"/"Custom"), der Label-String
            // lebt nur in der Slint-I18n-Global (keine Duplikation in Rust).
            ui.set_eq_selected_preset(-1);
            ui.set_eq_preset_name(SharedString::from(""));
            s.eq_refresh_at = Some(Instant::now() + EQ_REFRESH_DELAY);
        });
    }
    {
        let st = Rc::clone(&state);
        ui.on_select_eq_preset(move |idx| {
            if let Ok(mut s) = st.try_borrow_mut() {
                s.eq_refresh_at = Some(Instant::now() + EQ_REFRESH_DELAY);
            }
            android_bridge::set_eq_preset(idx);
        });
    }
    {
        let st = Rc::clone(&state);
        ui.on_set_bass_boost(move |strength| {
            if let Ok(mut s) = st.try_borrow_mut() {
                s.eq_refresh_at = Some(Instant::now() + EQ_REFRESH_DELAY);
            }
            android_bridge::set_bass_boost(strength);
        });
    }

    // Hintergrund-Poll: Scan-Ergebnis & geladene Cover (billig: nur try_recv)
    let poll_timer = slint::Timer::default();
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        poll_timer.start(
            slint::TimerMode::Repeated,
            Duration::from_millis(60),
            move || {
                let Some(ui) = ui_weak.upgrade() else { return };
                let Ok(mut s) = st.try_borrow_mut() else { return };
                // Back-Taste: Kotlin konsumiert den Key nur und zählt — hier
                // entscheidet die UI-Kette, was "zurück" gerade bedeutet
                // (oberstes Modal/Detail schließen, unterste Ebene beendet).
                let seq = android_bridge::get_back_request_seq();
                if seq != s.back_seq {
                    s.back_seq = seq;
                    handle_back(&ui, &mut s);
                }
                s.poll_scan(&ui);
                let mut results = Vec::new();
                while results.len() < 12 {
                    match s.art_rx.try_recv() {
                        Ok(r) => results.push(r),
                        Err(_) => break,
                    }
                }
                if !results.is_empty() {
                    s.apply_cover_results(&ui, results);
                }
            },
        );
    }

    // Periodischer 250ms Sync (Wiedergabe, Sleep-Timer, Permission)
    let sync_timer = slint::Timer::default();
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        sync_timer.start(
            slint::TimerMode::Repeated,
            Duration::from_millis(250),
            move || {
                let Some(ui) = ui_weak.upgrade() else { return };
                let Ok(mut s) = st.try_borrow_mut() else { return };

                // 0. Native Delete: vom System-Dialog bestätigte Löschung —
                // toten Queue-Slot entfernen (Media3 rückt automatisch zum
                // nächsten Item) + Bibliothek neu scannen
                if android_bridge::peek_delete_result() {
                    android_bridge::clear_delete_result();
                    android_bridge::remove_current_queue_item();
                    s.start_scan(&ui);
                }

                // 0.5 Queue-View offen: nach Mutation (dirty) oder ~1 s frisch ziehen
                if ui.get_show_queue() {
                    s.queue_tick = s.queue_tick.wrapping_add(1);
                    if s.queue_dirty || s.queue_tick % 4 == 0 {
                        s.refresh_queue(&ui);
                    }
                }

                // 1. Permission nur abfragen, solange sie fehlt
                if !ui.get_has_permission() && android_bridge::has_audio_permission() {
                    ui.set_has_permission(true);
                    s.load_cached_library(&ui);
                    s.start_scan(&ui);
                }

                // 1.5 EQ-Healing: Nach einer EQ-Mutation (Band/Preset/Enable/
                // Bass, siehe Callbacks oben) einmalig autoritativ nachziehen.
                // Kotlin mutiert async über den Main-Handler — eine abgelaufene
                // Frist heißt: der Slate ist eingespielt, refresh_eq liest jetzt
                // gesetzte Werte und schreibt die Bänder in-place ins Model.
                if let Some(at) = s.eq_refresh_at {
                    if at <= Instant::now() {
                        s.eq_refresh_at = None;
                        s.refresh_eq(&ui);
                    }
                }

                // 2. External ACTION_VIEW URI — erst verwerten, wenn die Bibliothek
                //    bereit ist; ohne Treffer NACH Scan-Ende als Einzeldatei spielen
                //    statt die URI still zu verwerfen
                if let Some(uri) = android_bridge::peek_pending_external_audio_uri() {
                    if let Some(idx) = s.all_songs.iter().position(|x| x.content_uri == uri) {
                        android_bridge::play_queue(&s.all_songs, idx, 0);
                        android_bridge::clear_pending_external_audio_uri();
                    } else if s.scan_done {
                        android_bridge::play_external_uri(&uri);
                        android_bridge::clear_pending_external_audio_uri();
                    }
                }

                // 3. Playback snapshot sync
                // (Track-Ende-Pause übernimmt der PlaybackService über consumeEndOfTrackIfActive)
                if let Some(snap) = android_bridge::get_playback_snapshot() {
                    let prev_song_id = s.current_song_id;
                    ui.set_is_playing(snap.is_playing);
                    ui.set_position_ms(snap.position_ms as f32);
                    ui.set_duration_ms(snap.duration_ms.max(1) as f32);
                    // Seek-Bar nur beschreiben, wenn kein Griff aktiv ist
                    if !ui.get_seeking() {
                        ui.set_slider_pos(snap.position_ms as f32);
                    }
                    ui.set_position_text(SharedString::from(format_duration_ms(snap.position_ms)));
                    ui.set_duration_text(SharedString::from(format_duration_ms(snap.duration_ms)));
                    // Echo-Unterdrückung: frisch kommandierte Toggle-Werte nicht vom
                    // (verzögerten) Snapshot zurücküberschreiben, sonst kann ein
                    // Double-Tap den Endzustand invertieren
                    if s.toggle_hold_until
                        .is_none_or(|t| t.elapsed() >= Duration::from_millis(600))
                    {
                        s.shuffle_enabled = snap.shuffle_enabled;
                        s.repeat_mode = RepeatMode::from_i32(snap.repeat_mode);
                        s.playback_speed = snap.playback_speed;
                        ui.set_shuffle_enabled(snap.shuffle_enabled);
                        ui.set_repeat_mode(snap.repeat_mode);
                        ui.set_playback_speed(snap.playback_speed);
                    }

                    // Sleep-Timer-Label autoritativ aus dem Kotlin-Controller
                    // (0 = aus, 1 = Countdown, 2 = Track-Ende)
                    match snap.sleep_timer_mode {
                        1 => {
                            ui.set_sleep_timer_active(true);
                            ui.set_sleep_timer_mode(1);
                            let rem = (snap.sleep_timer_remaining_ms.max(0) / 1000) as u64;
                            let mins = rem / 60;
                            let secs = rem % 60;
                            ui.set_sleep_timer_label(SharedString::from(format!(
                                "{mins}:{secs:02}"
                            )));
                        }
                        2 => {
                            ui.set_sleep_timer_active(true);
                            ui.set_sleep_timer_mode(2);
                        }
                        _ => {
                            ui.set_sleep_timer_active(false);
                            ui.set_sleep_timer_mode(0);
                        }
                    }

                    if snap.current_song_id != prev_song_id {
                        s.current_song_id = snap.current_song_id;
                        ui.set_current_song_id(snap.current_song_id as i32);
                        if let Some(song) = s.song_by_id(snap.current_song_id).cloned() {
                            let (cover, has_cover) = s.cached_cover(song.id);
                            ui.set_has_current_song(true);
                            ui.set_current_title(SharedString::from(&song.title));
                            ui.set_current_artist(SharedString::from(&song.artist));
                            ui.set_current_album(SharedString::from(&song.album));
                            ui.set_current_format(SharedString::from(song.format_label()));
                            ui.set_current_is_favorite(s.favorite_ids.contains(&song.id));
                            // Vorschau aus dem Cache, hochauflösendes Cover wird nachgeladen
                            ui.set_current_cover(cover);
                            ui.set_current_has_cover(has_cover);
                            if s.big_requested != song.id {
                                s.big_requested = song.id;
                                s.push_job(song.id, BIG_ART_PX, true);
                            }
                        }
                    }
                }
            },
        );
    }

    // Visualizer: 33-ms-Timer schiebt die 24 Bandpegel in-place in das
    // VecModel (set_row_data), damit die Slint-seitigen animate-Heights
    // weiterticken statt neu zu starten. JNI wird nur gepullt, wenn das
    // Overlay offen UND Wiedergabe läuft; sonst fallen die Balken sanft
    // gegen 0 (Decay, kein JNI, kein Akkuverbrauch).
    let viz_timer = slint::Timer::default();
    {
        let ui_weak = ui.as_weak();
        let st = Rc::clone(&state);
        viz_timer.start(
            slint::TimerMode::Repeated,
            Duration::from_millis(33),
            move || {
                let Some(ui) = ui_weak.upgrade() else { return };
                let Ok(s) = st.try_borrow() else { return };
                let model = s.viz_model.clone();
                drop(s);
                if ui.get_show_now_playing() && ui.get_is_playing() {
                    if let Some(bands) = android_bridge::get_visualizer_bands() {
                        for (i, lvl) in bands.iter().enumerate() {
                            model.set_row_data(i, VisualizerBand { level: *lvl });
                        }
                    }
                } else {
                    for i in 0..24 {
                        let next = VisualizerBand {
                            level: model.row_data(i).map(|b| b.level * 0.80).unwrap_or(0.0),
                        };
                        model.set_row_data(i, next);
                    }
                }
            },
        );
    }

    let _ = ui.run();
}

/// Back-Taste: oberste Ebene schließen, erst die unterste beendet die App.
/// Vorher beendete KEYCODE_BACK aus einem offenen Modal heraus die GESAMTE
/// Activity — jetzt fährt diese Kette Schicht für Schicht ab.
fn handle_back(ui: &AppWindow, s: &mut AppState) {
    if ui.get_show_delete_confirm() {
        ui.set_show_delete_confirm(false);
    } else if ui.get_show_delete_playlist_confirm() {
        ui.set_show_delete_playlist_confirm(false);
    } else if ui.get_show_playlist_picker() {
        ui.set_show_playlist_picker(false);
        s.picker_song_id = None;
    } else if ui.get_show_queue() {
        ui.set_show_queue(false);
    } else if ui.get_show_equalizer() {
        ui.set_show_equalizer(false);
    } else if ui.get_show_sleep_timer() {
        ui.set_show_sleep_timer(false);
    } else if ui.get_show_settings() {
        ui.set_show_settings(false);
    } else if ui.get_show_now_playing() {
        ui.set_show_now_playing(false);
    } else if s.detail_mode != 0 {
        s.detail_mode = 0;
        s.current_playlist_id = None;
        ui.set_detail_mode(0);
    } else {
        // Nichts offen: App beenden, wie es Android von Back erwartet.
        android_bridge::finish_activity();
    }
}

/// Vorkompiliertes Skia (skia-bindings) referenziert `std::__ndk1::__hash_memory`, das in der
/// libc++ von NDK r29 fehlt (-> UnsatisfiedLinkError beim Laden). Die Funktion wird nur für
/// prozessinterne Hash-Tabellen genutzt, daher genügt ein konsistenter Hash (FNV-1a).
#[no_mangle]
pub unsafe extern "C" fn _ZNSt6__ndk113__hash_memoryEPKvm(ptr: *const u8, len: usize) -> usize {
    let mut h: u64 = 0xcbf29ce484222325;
    if !ptr.is_null() {
        let bytes = std::slice::from_raw_parts(ptr, len);
        for b in bytes {
            h ^= *b as u64;
            h = h.wrapping_mul(0x100000001b3);
        }
    }
    h as usize
}

