package com.offline.musicplayer.data

import android.content.ContentUris
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.offline.musicplayer.model.Album
import com.offline.musicplayer.model.Artist
import com.offline.musicplayer.model.MusicFolder
import com.offline.musicplayer.model.Playlist
import com.offline.musicplayer.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

class MusicRepository(context: Context) {

    private val appContext = context.applicationContext
    private val db = MusicDatabaseHelper(appContext)

    suspend fun loadLocalSongs(): List<Song> = withContext(Dispatchers.IO) {
        val songs = mutableListOf<Song>()
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }

        val projection = buildList {
            add(MediaStore.Audio.Media._ID)
            add(MediaStore.Audio.Media.TITLE)
            add(MediaStore.Audio.Media.ARTIST)
            add(MediaStore.Audio.Media.ALBUM)
            add(MediaStore.Audio.Media.ALBUM_ID)
            add(MediaStore.Audio.Media.DURATION)
            add(MediaStore.Audio.Media.DISPLAY_NAME)
            add(MediaStore.Audio.Media.MIME_TYPE)
            add(MediaStore.Audio.Media.SIZE)
            add(MediaStore.Audio.Media.DATE_ADDED)
            add(MediaStore.Audio.Media.TRACK)
            add(MediaStore.Audio.Media.IS_MUSIC)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Audio.Media.RELATIVE_PATH)
            } else {
                @Suppress("DEPRECATION")
                add(MediaStore.Audio.Media.DATA)
            }
        }.toTypedArray()

        val albumArtBaseUri = Uri.parse("content://media/external/audio/albumart")
        val sortOrder = "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"

        appContext.contentResolver.query(
            collection,
            projection,
            null,
            null,
            sortOrder
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val albumIdCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val displayNameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val mimeTypeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            val dateAddedCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
            val trackCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
            val isMusicCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.IS_MUSIC)
            val pathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
            } else {
                @Suppress("DEPRECATION")
                cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
            }

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val durationMs = cursor.getLong(durationCol)
                val sizeBytes = cursor.getLong(sizeCol)
                val displayName = cursor.getString(displayNameCol).orEmpty()
                val mimeType = cursor.getString(mimeTypeCol).orEmpty()
                val isMusic = cursor.getInt(isMusicCol) != 0

                val rawFolderPath = if (pathCol >= 0) cursor.getString(pathCol).orEmpty() else ""
                val normalizedPath = normalizeFolderPath(rawFolderPath)
                val folderName = extractFolderName(normalizedPath)

                if (!isIncludedAudioFile(isMusic, durationMs, sizeBytes, displayName, mimeType, normalizedPath)) {
                    continue
                }

                val rawTitle = cursor.getString(titleCol).orEmpty().trim()
                val title = rawTitle.ifBlank {
                    displayName.substringBeforeLast('.').ifBlank { "Unbekannter Titel" }
                }

                val rawArtist = cursor.getString(artistCol).orEmpty().trim()
                val artist = if (rawArtist.isBlank() || rawArtist == "<unknown>") {
                    "Unbekannter Künstler"
                } else {
                    rawArtist
                }

                val rawAlbum = cursor.getString(albumCol).orEmpty().trim()
                val album = if (rawAlbum.isBlank() || rawAlbum == "<unknown>") {
                    "Unbekanntes Album"
                } else {
                    rawAlbum
                }

                val albumId = cursor.getLong(albumIdCol)
                val contentUri = ContentUris.withAppendedId(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    id
                )
                val albumArtUri = ContentUris.withAppendedId(albumArtBaseUri, albumId)

                songs.add(
                    Song(
                        id = id,
                        title = title,
                        artist = artist,
                        album = album,
                        albumId = albumId,
                        durationMs = durationMs,
                        contentUri = contentUri,
                        albumArtUri = albumArtUri,
                        folderName = folderName,
                        folderPath = normalizedPath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = sizeBytes,
                        dateAddedSec = cursor.getLong(dateAddedCol),
                        trackNumber = cursor.getInt(trackCol)
                    )
                )
            }
        }

        songs
    }

    suspend fun triggerMediaScan(): Unit = withContext(Dispatchers.IO) {
        val candidateDirs = listOfNotNull(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        ).filter { it.exists() && it.isDirectory }

        val filesToScan = mutableListOf<String>()
        candidateDirs.forEach { dir ->
            dir.walkTopDown()
                .maxDepth(5)
                .filter { it.isFile && hasSupportedExtension(it.name) }
                .take(500)
                .forEach { filesToScan.add(it.absolutePath) }
        }

        if (filesToScan.isEmpty()) return@withContext

        suspendCancellableCoroutine { cont ->
            var remaining = filesToScan.size
            MediaScannerConnection.scanFile(
                appContext,
                filesToScan.toTypedArray(),
                null
            ) { _, _ ->
                remaining -= 1
                if (remaining <= 0 && cont.isActive) {
                    cont.resume(Unit)
                }
            }
        }
    }

    fun buildAlbums(songs: List<Song>): List<Album> {
        return songs.groupBy { it.albumId to it.album }
            .values
            .map { albumSongs ->
                val sorted = albumSongs.sortedWith(
                    compareBy<Song> { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE }
                        .thenBy { it.title.lowercase() }
                )
                val first = sorted.first()
                Album(
                    id = first.albumId,
                    name = first.album,
                    artist = sorted.map { it.artist }.distinct().let { artists ->
                        if (artists.size == 1) artists.first() else "Verschiedene Künstler"
                    },
                    artworkUri = first.albumArtUri,
                    sampleSongUri = first.contentUri,
                    songs = sorted
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    fun buildArtists(songs: List<Song>): List<Artist> {
        return songs.groupBy { it.artist }
            .map { (artistName, artistSongs) ->
                Artist(
                    name = artistName,
                    albums = buildAlbums(artistSongs),
                    songs = artistSongs.sortedBy { it.title.lowercase() }
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    fun buildFolders(songs: List<Song>): List<MusicFolder> {
        return songs.groupBy { it.folderPath }
            .map { (path, folderSongs) ->
                MusicFolder(
                    path = path,
                    name = folderSongs.first().folderName,
                    songs = folderSongs.sortedBy { it.title.lowercase() }
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    suspend fun getFavoriteIds(): Set<Long> = withContext(Dispatchers.IO) {
        db.getFavoriteIds()
    }

    suspend fun toggleFavorite(songId: Long): Boolean = withContext(Dispatchers.IO) {
        db.toggleFavorite(songId)
    }

    suspend fun getPlaylists(): List<Playlist> = withContext(Dispatchers.IO) {
        db.getPlaylists()
    }

    suspend fun createPlaylist(name: String): Long = withContext(Dispatchers.IO) {
        db.createPlaylist(name)
    }

    suspend fun renamePlaylist(playlistId: Long, newName: String) = withContext(Dispatchers.IO) {
        db.renamePlaylist(playlistId, newName)
    }

    suspend fun deletePlaylist(playlistId: Long) = withContext(Dispatchers.IO) {
        db.deletePlaylist(playlistId)
    }

    suspend fun addSongToPlaylist(playlistId: Long, songId: Long): Boolean = withContext(Dispatchers.IO) {
        db.addSongToPlaylist(playlistId, songId)
    }

    suspend fun removeSongFromPlaylist(playlistId: Long, songId: Long) = withContext(Dispatchers.IO) {
        db.removeSongFromPlaylist(playlistId, songId)
    }

    private fun normalizeFolderPath(rawPath: String): String {
        if (rawPath.isBlank()) return "Interner Speicher"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            rawPath.trimEnd('/', '\\').ifBlank { "Interner Speicher" }
        } else {
            File(rawPath).parent?.trimEnd('/', '\\').orEmpty().ifBlank { "Interner Speicher" }
        }
    }

    private fun extractFolderName(normalizedPath: String): String {
        if (normalizedPath == "Interner Speicher") return normalizedPath
        return normalizedPath.substringAfterLast('/').substringAfterLast('\\')
            .ifBlank { normalizedPath }
    }

    private fun hasSupportedExtension(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in SUPPORTED_EXTENSIONS
    }

    private fun isIncludedAudioFile(
        isMusic: Boolean,
        durationMs: Long,
        sizeBytes: Long,
        displayName: String,
        mimeType: String,
        folderPath: String
    ): Boolean {
        if (sizeBytes <= 0L) return false
        val supportedByExt = hasSupportedExtension(displayName)
        val supportedByMime = mimeType.startsWith("audio/", ignoreCase = true)
        if (!isMusic && !supportedByExt && !supportedByMime) return false

        val lowerPath = folderPath.lowercase()
        val isSystemSoundFolder = lowerPath.contains("ringtones") ||
            lowerPath.contains("notifications") ||
            lowerPath.contains("alarms") ||
            lowerPath.contains("whatsapp audio") ||
            lowerPath.contains("voice notes")

        if (!isMusic && isSystemSoundFolder) return false
        if (durationMs in 1..1999 && !isMusic) return false
        return true
    }

    companion object {
        private val SUPPORTED_EXTENSIONS = setOf(
            "mp3", "flac", "m4a", "wav", "ogg", "opus", "aac", "wma", "alac"
        )
    }
}
