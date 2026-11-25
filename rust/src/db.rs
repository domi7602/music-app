use crate::models::Playlist;
use rusqlite::{params, Connection, Result};
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

pub struct MusicDb {
    conn: Connection,
}

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

impl MusicDb {
    pub fn open(path: &Path) -> Result<Self> {
        let conn = Connection::open(path)?;
        conn.execute_batch("PRAGMA foreign_keys = ON;")?;
        conn.execute_batch(
            "
            CREATE TABLE IF NOT EXISTS favorites (
                song_id INTEGER PRIMARY KEY,
                added_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS playlists (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                created_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS playlist_songs (
                playlist_id INTEGER NOT NULL,
                song_id INTEGER NOT NULL,
                position INTEGER NOT NULL,
                PRIMARY KEY (playlist_id, song_id),
                FOREIGN KEY (playlist_id) REFERENCES playlists(id) ON DELETE CASCADE
            );
            CREATE TABLE IF NOT EXISTS settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );
            ",
        )?;
        Ok(Self { conn })
    }

    /// Einstellung lesen (Akzentfarbe, Sprache, …).
    pub fn get_setting(&self, key: &str) -> Option<String> {
        self.conn
            .query_row("SELECT value FROM settings WHERE key = ?1", [key], |r| {
                r.get::<_, String>(0)
            })
            .ok()
    }

    /// Einstellung schreiben (Upsert).
    pub fn set_setting(&self, key: &str, value: &str) -> Result<()> {
        self.conn.execute(
            "INSERT INTO settings (key, value) VALUES (?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = ?2",
            params![key, value],
        )?;
        Ok(())
    }

    /// Favoriten, zuletzt hinzugefügte zuerst.
    pub fn get_favorite_list(&self) -> Result<Vec<i64>> {
        let mut stmt = self
            .conn
            .prepare("SELECT song_id FROM favorites ORDER BY added_at DESC, rowid DESC")?;
        let rows = stmt.query_map([], |row| row.get::<_, i64>(0))?;
        let mut list = Vec::new();
        for r in rows {
            list.push(r?);
        }
        Ok(list)
    }

    pub fn toggle_favorite(&self, song_id: i64) -> Result<bool> {
        let exists: bool = self.conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM favorites WHERE song_id = ?1)",
            params![song_id],
            |row| row.get(0),
        )?;
        if exists {
            self.conn
                .execute("DELETE FROM favorites WHERE song_id = ?1", params![song_id])?;
            Ok(false)
        } else {
            self.conn.execute(
                "INSERT INTO favorites (song_id, added_at) VALUES (?1, ?2)",
                params![song_id, now_ms()],
            )?;
            Ok(true)
        }
    }

    pub fn get_playlists(&self) -> Result<Vec<Playlist>> {
        let mut stmt = self
            .conn
            .prepare("SELECT id, name, created_at FROM playlists ORDER BY created_at DESC")?;
        let rows = stmt.query_map([], |row| {
            Ok((
                row.get::<_, i64>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, i64>(2)?,
            ))
        })?;

        let mut playlists = Vec::new();
        for row in rows {
            let (id, name, created_at) = row?;
            let song_ids = self.get_playlist_song_ids(id)?;
            playlists.push(Playlist {
                id,
                name,
                song_ids,
                created_at,
            });
        }
        Ok(playlists)
    }

    fn get_playlist_song_ids(&self, playlist_id: i64) -> Result<Vec<i64>> {
        let mut stmt = self.conn.prepare(
            "SELECT song_id FROM playlist_songs WHERE playlist_id = ?1 ORDER BY position ASC",
        )?;
        let rows = stmt.query_map(params![playlist_id], |row| row.get::<_, i64>(0))?;
        let mut ids = Vec::new();
        for r in rows {
            ids.push(r?);
        }
        Ok(ids)
    }

    pub fn create_playlist(&self, name: &str) -> Result<i64> {
        let trimmed = name.trim();
        if trimmed.is_empty() {
            return Ok(-1);
        }
        self.conn.execute(
            "INSERT INTO playlists (name, created_at) VALUES (?1, ?2)",
            params![trimmed, now_ms()],
        )?;
        Ok(self.conn.last_insert_rowid())
    }

    pub fn delete_playlist(&self, playlist_id: i64) -> Result<()> {
        self.conn
            .execute("DELETE FROM playlists WHERE id = ?1", params![playlist_id])?;
        Ok(())
    }

    pub fn add_song_to_playlist(&self, playlist_id: i64, song_id: i64) -> Result<bool> {
        let exists: bool = self.conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM playlist_songs WHERE playlist_id = ?1 AND song_id = ?2)",
            params![playlist_id, song_id],
            |row| row.get(0),
        )?;
        if exists {
            return Ok(false);
        }
        let next_pos: i64 = self.conn.query_row(
            "SELECT COALESCE(MAX(position), -1) + 1 FROM playlist_songs WHERE playlist_id = ?1",
            params![playlist_id],
            |row| row.get(0),
        )?;
        self.conn.execute(
            "INSERT INTO playlist_songs (playlist_id, song_id, position) VALUES (?1, ?2, ?3)",
            params![playlist_id, song_id, next_pos],
        )?;
        Ok(true)
    }

    pub fn remove_song_from_playlist(&self, playlist_id: i64, song_id: i64) -> Result<()> {
        self.conn.execute(
            "DELETE FROM playlist_songs WHERE playlist_id = ?1 AND song_id = ?2",
            params![playlist_id, song_id],
        )?;
        Ok(())
    }

    /// Entfernt einen auf dem Gerät gelöschten Track vollständig aus Favoriten und Playlists.
    /// Beide DELETEs laufen in einer Transaktion; bei Fehlern rollbackt `Transaction::drop`.
    pub fn purge_song(&self, song_id: i64) -> Result<()> {
        let tx = self.conn.unchecked_transaction()?;
        tx.execute("DELETE FROM favorites WHERE song_id = ?1", params![song_id])?;
        tx.execute(
            "DELETE FROM playlist_songs WHERE song_id = ?1",
            params![song_id],
        )?;
        tx.commit()?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_db(path: &Path) -> MusicDb {
        let db = MusicDb::open(path).unwrap();
        db.conn
            .execute_batch(
                "CREATE TRIGGER fail_playlist_purge
                 BEFORE DELETE ON playlist_songs
                 BEGIN SELECT RAISE(ABORT, 'forced purge failure'); END;",
            )
            .unwrap();
        db
    }

    #[test]
    fn purge_song_rolls_back_favorites_when_playlist_delete_fails() {
        let dir = std::env::temp_dir().join(format!(
            "music-purge-rollback-{}-{}",
            std::process::id(),
            now_ms()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("test.db");
        let db = test_db(&path);
        db.conn
            .execute("INSERT INTO favorites VALUES (7, 1)", [])
            .unwrap();
        let playlist_id = db.create_playlist("Test").unwrap();
        assert!(db.add_song_to_playlist(playlist_id, 7).unwrap());

        assert!(db.purge_song(7).is_err());
        assert_eq!(db.get_favorite_list().unwrap(), vec![7]);
        let playlist_count: i64 = db
            .conn
            .query_row("SELECT COUNT(*) FROM playlist_songs", [], |row| row.get(0))
            .unwrap();
        assert_eq!(playlist_count, 1);
        drop(db);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn purge_song_commits_both_reference_deletes() {
        let dir = std::env::temp_dir().join(format!(
            "music-purge-commit-{}-{}",
            std::process::id(),
            now_ms()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("test.db");
        let db = MusicDb::open(&path).unwrap();
        db.conn
            .execute("INSERT INTO favorites VALUES (7, 1)", [])
            .unwrap();
        let playlist_id = db.create_playlist("Test").unwrap();
        assert!(db.add_song_to_playlist(playlist_id, 7).unwrap());

        db.purge_song(7).unwrap();
        assert!(db.get_favorite_list().unwrap().is_empty());
        let playlist_count: i64 = db
            .conn
            .query_row("SELECT COUNT(*) FROM playlist_songs", [], |row| row.get(0))
            .unwrap();
        assert_eq!(playlist_count, 0);
        drop(db);
        std::fs::remove_dir_all(dir).unwrap();
    }
}
