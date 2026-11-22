package com.offline.musicplayer.ui.viewmodel

import android.app.Application
import android.content.ContentUris
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.offline.musicplayer.data.MusicRepository
import com.offline.musicplayer.model.Album
import com.offline.musicplayer.model.Artist
import com.offline.musicplayer.model.EqualizerState
import com.offline.musicplayer.model.MusicFolder
import com.offline.musicplayer.model.Playlist
import com.offline.musicplayer.model.SleepTimerState
import com.offline.musicplayer.model.Song
import com.offline.musicplayer.model.SortOption
import com.offline.musicplayer.player.AudioEffectsController
import com.offline.musicplayer.player.PlaybackUiState
import com.offline.musicplayer.player.PlayerConnection
import com.offline.musicplayer.player.SleepTimerController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class LibraryTab(val label: String) {
    SONGS("Songs"),
    ALBUMS("Alben"),
    ARTISTS("Künstler"),
    FOLDERS("Ordner"),
    PLAYLISTS("Playlists")
}

sealed interface DetailDestination {
    data class AlbumDetail(val albumId: Long, val albumName: String) : DetailDestination
    data class ArtistDetail(val artistName: String) : DetailDestination
    data class FolderDetail(val folderPath: String, val folderName: String) : DetailDestination
    data class PlaylistDetail(val playlistId: Long) : DetailDestination
    data object FavoritesDetail : DetailDestination
}

class MusicViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = MusicRepository(application)
    private val playerConnection = PlayerConnection(application)

    private val _hasAudioPermission = MutableStateFlow(false)
    val hasAudioPermission: StateFlow<Boolean> = _hasAudioPermission.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _rawSongs = MutableStateFlow<List<Song>>(emptyList())
    private val _sortOption = MutableStateFlow(SortOption.TITLE_ASC)
    val sortOption: StateFlow<SortOption> = _sortOption.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _isSearchActive = MutableStateFlow(false)
    val isSearchActive: StateFlow<Boolean> = _isSearchActive.asStateFlow()

    private val _selectedTab = MutableStateFlow(LibraryTab.SONGS)
    val selectedTab: StateFlow<LibraryTab> = _selectedTab.asStateFlow()

    private val _detailDestination = MutableStateFlow<DetailDestination?>(null)
    val detailDestination: StateFlow<DetailDestination?> = _detailDestination.asStateFlow()

    private val _favoriteIds = MutableStateFlow<Set<Long>>(emptySet())
    val favoriteIds: StateFlow<Set<Long>> = _favoriteIds.asStateFlow()

    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()

    private val _statusMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val statusMessages: SharedFlow<String> = _statusMessages.asSharedFlow()

    val playbackState: StateFlow<PlaybackUiState> = playerConnection.state
    val equalizerState: StateFlow<EqualizerState> = AudioEffectsController.state
    val sleepTimerState: StateFlow<SleepTimerState> = SleepTimerController.state

    val songs: StateFlow<List<Song>> = combine(_rawSongs, _sortOption) { list, sort ->
        when (sort) {
            SortOption.TITLE_ASC -> list.sortedBy { it.title.lowercase() }
            SortOption.ARTIST_ASC -> list.sortedWith(
                compareBy<Song> { it.artist.lowercase() }.thenBy { it.title.lowercase() }
            )
            SortOption.DATE_ADDED_DESC -> list.sortedByDescending { it.dateAddedSec }
            SortOption.DURATION_DESC -> list.sortedByDescending { it.durationMs }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val albums: StateFlow<List<Album>> = combine(_rawSongs) { (list) ->
        repository.buildAlbums(list)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val artists: StateFlow<List<Artist>> = combine(_rawSongs) { (list) ->
        repository.buildArtists(list)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val folders: StateFlow<List<MusicFolder>> = combine(_rawSongs) { (list) ->
        repository.buildFolders(list)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val favoriteSongs: StateFlow<List<Song>> = combine(_rawSongs, _favoriteIds) { list, favIds ->
        val byId = list.associateBy { it.id }
        favIds.mapNotNull { byId[it] }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val currentSong: StateFlow<Song?> = combine(_rawSongs, playbackState) { list, state ->
        val mediaId = state.currentMediaId ?: return@combine null
        val idLong = mediaId.toLongOrNull()
        if (idLong != null) {
            list.firstOrNull { it.id == idLong }
        } else {
            val parsedUri = state.currentUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
            val uriId = parsedUri?.let { runCatching { ContentUris.parseId(it) }.getOrNull() }
            val matchedFromLibrary = list.firstOrNull { song ->
                song.contentUri.toString() == state.currentUri ||
                    (uriId != null && uriId > 0L && song.id == uriId)
            }
            matchedFromLibrary ?: Song(
                id = -1L,
                title = state.currentTitle ?: "Lokale Audiodatei",
                artist = state.currentArtist ?: "Lokale Datei",
                album = state.currentAlbum ?: "Einzeldatei",
                albumId = -1L,
                durationMs = state.durationMs,
                contentUri = parsedUri ?: Uri.EMPTY,
                albumArtUri = Uri.EMPTY,
                folderName = "Interner Speicher",
                folderPath = "",
                displayName = state.currentTitle ?: "Audio",
                mimeType = "audio/*",
                sizeBytes = 0L,
                dateAddedSec = 0L,
                trackNumber = 0
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val queueSongs: StateFlow<List<Song>> = combine(_rawSongs, playbackState) { list, state ->
        val byId = list.associateBy { it.id.toString() }
        state.queueMediaIds.mapNotNull { id -> byId[id] }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        playerConnection.connect()
        viewModelScope.launch {
            _favoriteIds.value = repository.getFavoriteIds()
            _playlists.value = repository.getPlaylists()
        }
    }

    override fun onCleared() {
        playerConnection.disconnect()
        super.onCleared()
    }

    fun onPermissionChanged(granted: Boolean) {
        val wasGranted = _hasAudioPermission.value
        _hasAudioPermission.value = granted
        if (granted && (!wasGranted || _rawSongs.value.isEmpty())) {
            refreshLibrary(triggerMediaScan = false)
        }
    }

    fun refreshLibrary(triggerMediaScan: Boolean = true) {
        if (!_hasAudioPermission.value) return
        viewModelScope.launch {
            _isScanning.value = true
            try {
                if (triggerMediaScan) {
                    repository.triggerMediaScan()
                }
                val loaded = repository.loadLocalSongs()
                _rawSongs.value = loaded
                _favoriteIds.value = repository.getFavoriteIds()
                _playlists.value = repository.getPlaylists()
                playerConnection.restoreQueueIfEmpty(loaded)
                if (triggerMediaScan) {
                    _statusMessages.tryEmit("${loaded.size} lokale Titel gefunden")
                }
            } finally {
                _isScanning.value = false
            }
        }
    }

    fun selectTab(tab: LibraryTab) {
        _selectedTab.value = tab
        _detailDestination.value = null
    }

    fun openDetail(destination: DetailDestination) {
        _detailDestination.value = destination
    }

    fun closeDetail() {
        _detailDestination.value = null
    }

    fun setSortOption(option: SortOption) {
        _sortOption.value = option
    }

    fun setSearchActive(active: Boolean) {
        _isSearchActive.value = active
        if (!active) {
            _searchQuery.value = ""
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun playSongs(songList: List<Song>, startIndex: Int = 0, shuffle: Boolean = false) {
        playerConnection.playSongs(songList, startIndex, shuffle)
    }

    fun handleExternalAudioUri(uri: Uri) {
        playerConnection.markExternalPlaybackPending()
        viewModelScope.launch {
            val uriId = runCatching { ContentUris.parseId(uri) }.getOrNull()
            val matched = _rawSongs.value.firstOrNull { song ->
                song.contentUri == uri || (uriId != null && uriId > 0L && song.id == uriId)
            }
            if (matched != null) {
                playerConnection.playSongs(listOf(matched), 0)
                return@launch
            }

            val metadata = withContext(Dispatchers.IO) {
                readExternalMetadata(uri)
            }
            playerConnection.playExternalUri(
                uri = uri,
                title = metadata.first,
                artist = metadata.second,
                album = metadata.third
            )
        }
    }

    private fun readExternalMetadata(uri: Uri): Triple<String, String, String> {
        val app = getApplication<Application>()
        val fileName = runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull() ?: uri.lastPathSegment ?: "Lokale Audiodatei"

        var title: String? = null
        var artist: String? = null
        var album: String? = null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(app, uri)
            title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
        } catch (_: Throwable) {
            // Fall back to display name
        } finally {
            runCatching { retriever.release() }
        }

        val resolvedTitle = title?.takeIf { it.isNotBlank() }
            ?: fileName.substringBeforeLast('.').ifBlank { "Lokale Audiodatei" }
        val resolvedArtist = artist?.takeIf { it.isNotBlank() } ?: "Lokale Datei"
        val resolvedAlbum = album?.takeIf { it.isNotBlank() } ?: "Einzeldatei"
        return Triple(resolvedTitle, resolvedArtist, resolvedAlbum)
    }

    fun togglePlayPause() = playerConnection.togglePlayPause()
    fun nextTrack() = playerConnection.next()
    fun previousTrack() = playerConnection.previous()
    fun seekTo(positionMs: Long) = playerConnection.seekTo(positionMs)
    fun setPlaybackSpeed(speed: Float) = playerConnection.setPlaybackSpeed(speed)
    fun toggleShuffle() = playerConnection.toggleShuffle()
    fun cycleRepeatMode() = playerConnection.cycleRepeatMode()
    fun playQueueIndex(index: Int) = playerConnection.playQueueIndex(index)
    fun removeFromQueue(index: Int) = playerConnection.removeFromQueue(index)

    fun addToQueueNext(song: Song) {
        playerConnection.addToQueueNext(song)
        _statusMessages.tryEmit("„${song.title}“ als Nächstes eingereiht")
    }

    fun addToQueueEnd(song: Song) {
        playerConnection.addToQueueEnd(song)
        _statusMessages.tryEmit("„${song.title}“ zur Warteschlange hinzugefügt")
    }

    fun toggleFavorite(song: Song) {
        if (song.id < 0L) return
        viewModelScope.launch {
            val isNowFav = repository.toggleFavorite(song.id)
            _favoriteIds.value = repository.getFavoriteIds()
            _statusMessages.tryEmit(
                if (isNowFav) "Zu Favoriten hinzugefügt" else "Aus Favoriten entfernt"
            )
        }
    }

    fun createPlaylist(name: String, initialSong: Song? = null) {
        viewModelScope.launch {
            val newId = repository.createPlaylist(name)
            if (newId > 0L) {
                if (initialSong != null && initialSong.id >= 0L) {
                    repository.addSongToPlaylist(newId, initialSong.id)
                    _statusMessages.tryEmit("Playlist „${name.trim()}“ erstellt & Titel hinzugefügt")
                } else {
                    _statusMessages.tryEmit("Playlist „${name.trim()}“ erstellt")
                }
                _playlists.value = repository.getPlaylists()
            }
        }
    }

    fun renamePlaylist(playlistId: Long, newName: String) {
        viewModelScope.launch {
            repository.renamePlaylist(playlistId, newName)
            _playlists.value = repository.getPlaylists()
            _statusMessages.tryEmit("Playlist umbenannt")
        }
    }

    fun deletePlaylist(playlistId: Long) {
        viewModelScope.launch {
            repository.deletePlaylist(playlistId)
            _playlists.value = repository.getPlaylists()
            val detail = _detailDestination.value
            if (detail is DetailDestination.PlaylistDetail && detail.playlistId == playlistId) {
                _detailDestination.value = null
            }
            _statusMessages.tryEmit("Playlist gelöscht")
        }
    }

    fun addSongToPlaylist(playlistId: Long, playlistName: String, song: Song) {
        if (song.id < 0L) return
        viewModelScope.launch {
            val added = repository.addSongToPlaylist(playlistId, song.id)
            _playlists.value = repository.getPlaylists()
            _statusMessages.tryEmit(
                if (added) {
                    "Zu „$playlistName“ hinzugefügt"
                } else {
                    "Titel ist bereits in „$playlistName“"
                }
            )
        }
    }

    fun removeSongFromPlaylist(playlistId: Long, song: Song) {
        viewModelScope.launch {
            repository.removeSongFromPlaylist(playlistId, song.id)
            _playlists.value = repository.getPlaylists()
            _statusMessages.tryEmit("Aus Playlist entfernt")
        }
    }

    fun setEqualizerEnabled(enabled: Boolean) {
        AudioEffectsController.setEnabled(getApplication(), enabled)
    }

    fun selectEqualizerPreset(index: Int) {
        AudioEffectsController.selectPreset(getApplication(), index)
    }

    fun setEqualizerBandLevel(bandIndex: Short, levelMb: Short) {
        AudioEffectsController.setBandLevel(getApplication(), bandIndex, levelMb)
    }

    fun setBassBoost(strength: Int) {
        AudioEffectsController.setBassBoost(getApplication(), strength)
    }

    fun resetEqualizer() {
        AudioEffectsController.reset(getApplication())
    }

    fun startSleepTimerMinutes(minutes: Int) {
        SleepTimerController.startCountdown(minutes)
        _statusMessages.tryEmit("Sleep-Timer auf $minutes Min. gesetzt")
    }

    fun startSleepTimerEndOfTrack() {
        SleepTimerController.startEndOfTrack()
        _statusMessages.tryEmit("Stoppt nach aktuellem Titel")
    }

    fun cancelSleepTimer() {
        SleepTimerController.cancel()
        _statusMessages.tryEmit("Sleep-Timer deaktiviert")
    }
}
