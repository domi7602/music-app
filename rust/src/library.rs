use crate::models::{Album, Artist, MusicFolder, Song, SortOption};
use std::collections::{BTreeMap, HashMap, HashSet};

/// Normalisiert Namen für den Vergleich: Whitespace vereinheitlichen, Kleinschreibung.
pub fn norm(s: &str) -> String {
    s.split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase()
}

/// Kollations-Schlüssel für sortierbare Namen: Umlaute falten (DIN 5007-1-artig),
/// damit „Über" unter U statt hinter Z landet — Byte-Vergleich sortiert falsch.
fn collation_key(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.to_lowercase().chars() {
        match ch {
            'ä' => out.push_str("ae"),
            'ö' => out.push_str("oe"),
            'ü' => out.push_str("ue"),
            'ß' => out.push_str("ss"),
            _ => out.push(ch),
        }
    }
    out
}

/// Entfernt doppelte Songs (gleiche MediaStore-ID) und berechnet den Such-Schlüssel.
pub fn prepare_songs(songs: Vec<Song>) -> Vec<Song> {
    let mut seen: HashSet<i64> = HashSet::with_capacity(songs.len());
    let mut out = Vec::with_capacity(songs.len());
    for mut s in songs {
        if !seen.insert(s.id) {
            continue;
        }
        s.search_key = format!(
            "{}\n{}\n{}\n{}",
            norm(&s.title),
            norm(&s.artist),
            norm(&s.album),
            norm(&s.folder_name)
        );
        out.push(s);
    }
    out
}

pub fn sort_songs(songs: &mut [Song], sort: SortOption) {
    match sort {
        SortOption::TitleAsc => songs.sort_by_cached_key(|s| collation_key(&s.title)),
        SortOption::ArtistAsc => {
            songs.sort_by_cached_key(|s| (collation_key(&s.artist), collation_key(&s.title)))
        }
        SortOption::DateAddedDesc => songs.sort_by_key(|s| std::cmp::Reverse(s.date_added_sec)),
        SortOption::DurationDesc => songs.sort_by_key(|s| std::cmp::Reverse(s.duration_ms)),
    }
}

pub fn filter_songs(songs: &[Song], query: &str, only: Option<&HashSet<i64>>) -> Vec<Song> {
    let q = norm(query);
    songs
        .iter()
        .filter(|s| only.is_none_or(|f| f.contains(&s.id)))
        .filter(|s| q.is_empty() || s.search_key.contains(&q))
        .cloned()
        .collect()
}

fn track_key(s: &Song) -> (i32, i32, String) {
    // Android kodiert Disc/Track als 1001, 2003, ...
    let (disc, track) = if s.track_number >= 1000 {
        (s.track_number / 1000, s.track_number % 1000)
    } else {
        (0, s.track_number)
    };
    (
        disc,
        if track > 0 { track } else { i32::MAX },
        collation_key(&s.title),
    )
}

/// Alben nach (Albumname, Künstler) zusammenfassen. Mehrere MediaStore-Album-IDs
/// desselben Albums werden vereint; Sampler (gleiche album_id, verschiedene Künstler)
/// werden zu „Verschiedene Künstler“.
pub fn build_albums(songs: &[Song]) -> Vec<Album> {
    // Pass 1: nach Albumname gruppieren
    let mut by_name: BTreeMap<String, Vec<&Song>> = BTreeMap::new();
    for s in songs {
        by_name.entry(norm(&s.album)).or_default().push(s);
    }

    let mut groups: Vec<Vec<&Song>> = Vec::new();
    for (_, list) in by_name {
        // Untergruppen je Künstler
        let mut by_artist: BTreeMap<String, Vec<&Song>> = BTreeMap::new();
        for s in list {
            by_artist.entry(norm(&s.artist)).or_default().push(s);
        }
        let mut subs: Vec<Vec<&Song>> = by_artist.into_values().collect();
        // Untergruppen mit gemeinsamer album_id (!= 0) vereinen (Sampler)
        loop {
            let mut merged = false;
            'outer: for i in 0..subs.len() {
                for j in (i + 1)..subs.len() {
                    let ids_i: HashSet<i64> = subs[i]
                        .iter()
                        .map(|s| s.album_id)
                        .filter(|id| *id != 0)
                        .collect();
                    if subs[j].iter().any(|s| ids_i.contains(&s.album_id)) {
                        let other = subs.remove(j);
                        subs[i].extend(other);
                        merged = true;
                        break 'outer;
                    }
                }
            }
            if !merged {
                break;
            }
        }
        groups.extend(subs);
    }

    let mut albums: Vec<Album> = groups
        .into_iter()
        .map(|mut list| {
            list.sort_by_cached_key(|s| track_key(s));
            let artists: HashSet<String> = list.iter().map(|s| norm(&s.artist)).collect();
            let artist = if artists.len() == 1 {
                list[0].artist.trim().to_string()
            } else {
                "Verschiedene Künstler".to_string()
            };
            Album {
                id: 0,
                name: list[0].album.trim().to_string(),
                artist,
                cover_song_id: list[0].id,
                songs: list.into_iter().cloned().collect(),
            }
        })
        .collect();
    albums.sort_by_cached_key(|a| collation_key(&a.name));
    for (i, a) in albums.iter_mut().enumerate() {
        a.id = i as i64;
    }
    albums
}

pub fn build_artists(songs: &[Song]) -> Vec<Artist> {
    let mut map: BTreeMap<String, Vec<Song>> = BTreeMap::new();
    for s in songs {
        map.entry(norm(&s.artist)).or_default().push(s.clone());
    }
    let mut artists: Vec<Artist> = map
        .into_values()
        .map(|mut list| {
            // häufigste Schreibweise als Anzeigename
            let mut counts: HashMap<&str, usize> = HashMap::new();
            for s in &list {
                *counts.entry(s.artist.trim()).or_default() += 1;
            }
            let name = counts
                .into_iter()
                .max_by(|a, b| a.1.cmp(&b.1).then_with(|| b.0.cmp(a.0)))
                .map(|(n, _)| n.to_string())
                .unwrap_or_default();
            let albums: HashSet<String> = list.iter().map(|s| norm(&s.album)).collect();
            list.sort_by_cached_key(|s| collation_key(&s.title));
            Artist {
                name,
                album_count: albums.len(),
                songs: list,
            }
        })
        .collect();
    artists.sort_by_cached_key(|a| collation_key(&a.name));
    artists
}

pub fn build_folders(songs: &[Song]) -> Vec<MusicFolder> {
    let mut map: HashMap<String, Vec<Song>> = HashMap::new();
    for s in songs {
        map.entry(s.folder_path.clone()).or_default().push(s.clone());
    }
    let mut folders: Vec<MusicFolder> = map
        .into_iter()
        .map(|(path, mut list)| {
            list.sort_by_cached_key(|s| collation_key(&s.title));
            let name = list[0].folder_name.clone();
            MusicFolder {
                path,
                name,
                songs: list,
            }
        })
        .collect();
    folders.sort_by_cached_key(|f| collation_key(&f.name));
    folders
}
