package com.offline.musicplayer.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.offline.musicplayer.model.Playlist

class MusicDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_FAVORITES (
                song_id INTEGER PRIMARY KEY,
                added_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE $TABLE_PLAYLISTS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE $TABLE_PLAYLIST_SONGS (
                playlist_id INTEGER NOT NULL,
                song_id INTEGER NOT NULL,
                position INTEGER NOT NULL,
                PRIMARY KEY (playlist_id, song_id),
                FOREIGN KEY (playlist_id) REFERENCES $TABLE_PLAYLISTS(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Initial schema version 1
    }

    fun getFavoriteIds(): Set<Long> {
        val result = linkedSetOf<Long>()
        readableDatabase.rawQuery(
            "SELECT song_id FROM $TABLE_FAVORITES ORDER BY added_at DESC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(cursor.getLong(0))
            }
        }
        return result
    }

    fun toggleFavorite(songId: Long): Boolean {
        val db = writableDatabase
        val exists = db.rawQuery(
            "SELECT 1 FROM $TABLE_FAVORITES WHERE song_id = ?",
            arrayOf(songId.toString())
        ).use { it.moveToFirst() }

        return if (exists) {
            db.delete(TABLE_FAVORITES, "song_id = ?", arrayOf(songId.toString()))
            false
        } else {
            val values = ContentValues().apply {
                put("song_id", songId)
                put("added_at", System.currentTimeMillis())
            }
            db.insert(TABLE_FAVORITES, null, values)
            true
        }
    }

    fun getPlaylists(): List<Playlist> {
        val playlists = mutableListOf<Playlist>()
        val db = readableDatabase
        db.rawQuery(
            "SELECT id, name, created_at FROM $TABLE_PLAYLISTS ORDER BY created_at DESC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val name = cursor.getString(1)
                val createdAt = cursor.getLong(2)
                val songIds = getPlaylistSongIds(db, id)
                playlists.add(Playlist(id = id, name = name, songIds = songIds, createdAt = createdAt))
            }
        }
        return playlists
    }

    private fun getPlaylistSongIds(db: SQLiteDatabase, playlistId: Long): List<Long> {
        val ids = mutableListOf<Long>()
        db.rawQuery(
            "SELECT song_id FROM $TABLE_PLAYLIST_SONGS WHERE playlist_id = ? ORDER BY position ASC",
            arrayOf(playlistId.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                ids.add(cursor.getLong(0))
            }
        }
        return ids
    }

    fun createPlaylist(name: String): Long {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return -1L
        val values = ContentValues().apply {
            put("name", trimmed)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert(TABLE_PLAYLISTS, null, values)
    }

    fun renamePlaylist(playlistId: Long, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        val values = ContentValues().apply {
            put("name", trimmed)
        }
        writableDatabase.update(TABLE_PLAYLISTS, values, "id = ?", arrayOf(playlistId.toString()))
    }

    fun deletePlaylist(playlistId: Long) {
        writableDatabase.delete(TABLE_PLAYLISTS, "id = ?", arrayOf(playlistId.toString()))
    }

    fun addSongToPlaylist(playlistId: Long, songId: Long): Boolean {
        val db = writableDatabase
        val exists = db.rawQuery(
            "SELECT 1 FROM $TABLE_PLAYLIST_SONGS WHERE playlist_id = ? AND song_id = ?",
            arrayOf(playlistId.toString(), songId.toString())
        ).use { it.moveToFirst() }
        if (exists) return false

        val nextPos = db.rawQuery(
            "SELECT COALESCE(MAX(position), -1) + 1 FROM $TABLE_PLAYLIST_SONGS WHERE playlist_id = ?",
            arrayOf(playlistId.toString())
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }

        val values = ContentValues().apply {
            put("playlist_id", playlistId)
            put("song_id", songId)
            put("position", nextPos)
        }
        return db.insert(TABLE_PLAYLIST_SONGS, null, values) != -1L
    }

    fun removeSongFromPlaylist(playlistId: Long, songId: Long) {
        writableDatabase.delete(
            TABLE_PLAYLIST_SONGS,
            "playlist_id = ? AND song_id = ?",
            arrayOf(playlistId.toString(), songId.toString())
        )
    }

    companion object {
        private const val DATABASE_NAME = "klang_offline.db"
        private const val DATABASE_VERSION = 1

        private const val TABLE_FAVORITES = "favorites"
        private const val TABLE_PLAYLISTS = "playlists"
        private const val TABLE_PLAYLIST_SONGS = "playlist_songs"
    }
}
