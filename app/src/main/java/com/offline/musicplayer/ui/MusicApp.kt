package com.offline.musicplayer.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.offline.musicplayer.model.Playlist
import com.offline.musicplayer.model.SleepTimerMode
import com.offline.musicplayer.model.Song
import com.offline.musicplayer.ui.components.CreatePlaylistDialog
import com.offline.musicplayer.ui.components.MiniPlayer
import com.offline.musicplayer.ui.components.PlaylistPickerDialog
import com.offline.musicplayer.ui.components.RenamePlaylistDialog
import com.offline.musicplayer.ui.components.SongInfoDialog
import com.offline.musicplayer.ui.screens.AlbumsScreen
import com.offline.musicplayer.ui.screens.ArtistsScreen
import com.offline.musicplayer.ui.screens.DetailSongsScreen
import com.offline.musicplayer.ui.screens.EqualizerSheet
import com.offline.musicplayer.ui.screens.FoldersScreen
import com.offline.musicplayer.ui.screens.NowPlayingScreen
import com.offline.musicplayer.ui.screens.PlaybackSpeedSheet
import com.offline.musicplayer.ui.screens.PlaylistsScreen
import com.offline.musicplayer.ui.screens.QueueSheet
import com.offline.musicplayer.ui.screens.SearchResultsView
import com.offline.musicplayer.ui.screens.SleepTimerSheet
import com.offline.musicplayer.ui.screens.SongsScreen
import com.offline.musicplayer.ui.viewmodel.DetailDestination
import com.offline.musicplayer.ui.viewmodel.LibraryTab
import com.offline.musicplayer.ui.viewmodel.MusicViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MusicApp(
    viewModel: MusicViewModel,
    onRequestPermission: () -> Unit,
    onOpenAppSettings: () -> Unit
) {
    val hasPermission by viewModel.hasAudioPermission.collectAsStateWithLifecycle()
    val isScanning by viewModel.isScanning.collectAsStateWithLifecycle()
    val songs by viewModel.songs.collectAsStateWithLifecycle()
    val albums by viewModel.albums.collectAsStateWithLifecycle()
    val artists by viewModel.artists.collectAsStateWithLifecycle()
    val folders by viewModel.folders.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()
    val favoriteIds by viewModel.favoriteIds.collectAsStateWithLifecycle()
    val favoriteSongs by viewModel.favoriteSongs.collectAsStateWithLifecycle()
    val sortOption by viewModel.sortOption.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val isSearchActive by viewModel.isSearchActive.collectAsStateWithLifecycle()
    val selectedTab by viewModel.selectedTab.collectAsStateWithLifecycle()
    val detailDestination by viewModel.detailDestination.collectAsStateWithLifecycle()
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()
    val currentSong by viewModel.currentSong.collectAsStateWithLifecycle()
    val queueSongs by viewModel.queueSongs.collectAsStateWithLifecycle()
    val equalizerState by viewModel.equalizerState.collectAsStateWithLifecycle()
    val sleepTimerState by viewModel.sleepTimerState.collectAsStateWithLifecycle()

    var showFullPlayer by remember { mutableStateOf(false) }
    var showEqualizerSheet by remember { mutableStateOf(false) }
    var showSleepTimerSheet by remember { mutableStateOf(false) }
    var showSpeedSheet by remember { mutableStateOf(false) }
    var showQueueSheet by remember { mutableStateOf(false) }
    var showCreatePlaylistDialog by remember { mutableStateOf(false) }
    var pendingSongForNewPlaylist by remember { mutableStateOf<Song?>(null) }
    var songForPlaylistPicker by remember { mutableStateOf<Song?>(null) }
    var playlistToRename by remember { mutableStateOf<Playlist?>(null) }
    var songForInfo by remember { mutableStateOf<Song?>(null) }

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(Unit) {
        viewModel.statusMessages.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    if (!hasPermission) {
        PermissionScreen(
            onRequestPermission = onRequestPermission,
            onOpenSettings = onOpenAppSettings
        )
        return
    }

    BackHandler(enabled = !showFullPlayer && (detailDestination != null || isSearchActive)) {
        when {
            isSearchActive -> viewModel.setSearchActive(false)
            detailDestination != null -> viewModel.closeDetail()
        }
    }

    val songsById = remember(songs) { songs.associateBy { it.id } }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                if (isSearchActive) {
                    TopAppBar(
                        navigationIcon = {
                            IconButton(onClick = { viewModel.setSearchActive(false) }) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                    contentDescription = "Suche schließen"
                                )
                            }
                        },
                        title = {
                            Box(modifier = Modifier.fillMaxWidth()) {
                                if (searchQuery.isEmpty()) {
                                    Text(
                                        text = "Musik durchsuchen…",
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                BasicTextField(
                                    value = searchQuery,
                                    onValueChange = viewModel::updateSearchQuery,
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                                        color = MaterialTheme.colorScheme.onSurface
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        },
                        actions = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { viewModel.updateSearchQuery("") }) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Eingabe löschen"
                                    )
                                }
                            }
                        }
                    )
                } else {
                    val topBarTitle = when (val dest = detailDestination) {
                        is DetailDestination.AlbumDetail -> dest.albumName
                        is DetailDestination.ArtistDetail -> dest.artistName
                        is DetailDestination.FolderDetail -> dest.folderName
                        is DetailDestination.PlaylistDetail ->
                            playlists.firstOrNull { it.id == dest.playlistId }?.name ?: "Playlist"
                        DetailDestination.FavoritesDetail -> "Favoriten"
                        null -> "KlangOffline"
                    }

                    TopAppBar(
                        navigationIcon = {
                            if (detailDestination != null) {
                                IconButton(onClick = { viewModel.closeDetail() }) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                        contentDescription = "Zurück"
                                    )
                                }
                            }
                        },
                        title = {
                            Text(
                                text = topBarTitle,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        actions = {
                            IconButton(onClick = { viewModel.setSearchActive(true) }) {
                                Icon(
                                    imageVector = Icons.Rounded.Search,
                                    contentDescription = "Suchen"
                                )
                            }
                            IconButton(onClick = { showEqualizerSheet = true }) {
                                Icon(
                                    imageVector = Icons.Rounded.Equalizer,
                                    contentDescription = "Equalizer",
                                    tint = if (equalizerState.enabled) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                            IconButton(onClick = { showSleepTimerSheet = true }) {
                                Icon(
                                    imageVector = Icons.Rounded.Bedtime,
                                    contentDescription = "Sleep-Timer",
                                    tint = if (sleepTimerState.mode != SleepTimerMode.OFF) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                            if (detailDestination == null) {
                                IconButton(
                                    onClick = { viewModel.refreshLibrary(triggerMediaScan = true) },
                                    enabled = !isScanning
                                ) {
                                    if (isScanning) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(20.dp),
                                            strokeWidth = 2.dp
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Rounded.Refresh,
                                            contentDescription = "Bibliothek scannen"
                                        )
                                    }
                                }
                            }
                        }
                    )
                }
            },
            bottomBar = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    val activeSong = currentSong
                    AnimatedVisibility(visible = activeSong != null) {
                        if (activeSong != null) {
                            MiniPlayer(
                                song = activeSong,
                                isPlaying = playbackState.isPlaying,
                                positionMs = playbackState.positionMs,
                                durationMs = playbackState.durationMs.takeIf { it > 0L }
                                    ?: activeSong.durationMs,
                                onOpenFullPlayer = { showFullPlayer = true },
                                onTogglePlayPause = viewModel::togglePlayPause,
                                onNext = viewModel::nextTrack,
                                modifier = if (detailDestination != null || isSearchActive) {
                                    Modifier.navigationBarsPadding()
                                } else {
                                    Modifier
                                }
                            )
                        }
                    }

                    if (detailDestination == null && !isSearchActive) {
                        NavigationBar {
                            LibraryTab.entries.forEach { tab ->
                                val icon = when (tab) {
                                    LibraryTab.SONGS -> Icons.Rounded.MusicNote
                                    LibraryTab.ALBUMS -> Icons.Rounded.Album
                                    LibraryTab.ARTISTS -> Icons.Rounded.Person
                                    LibraryTab.FOLDERS -> Icons.Rounded.Folder
                                    LibraryTab.PLAYLISTS -> Icons.AutoMirrored.Rounded.QueueMusic
                                }
                                NavigationBarItem(
                                    selected = selectedTab == tab,
                                    onClick = { viewModel.selectTab(tab) },
                                    icon = { Icon(icon, contentDescription = tab.label) },
                                    label = {
                                        Text(
                                            text = tab.label,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                when {
                    isSearchActive -> {
                        SearchResultsView(
                            query = searchQuery,
                            songs = songs,
                            albums = albums,
                            artists = artists,
                            folders = folders,
                            currentSongId = currentSong?.id,
                            isPlaying = playbackState.isPlaying,
                            favoriteIds = favoriteIds,
                            onPlaySong = { list, idx -> viewModel.playSongs(list, idx) },
                            onAlbumClick = { album ->
                                viewModel.setSearchActive(false)
                                viewModel.openDetail(DetailDestination.AlbumDetail(album.id, album.name))
                            },
                            onArtistClick = { artist ->
                                viewModel.setSearchActive(false)
                                viewModel.openDetail(DetailDestination.ArtistDetail(artist.name))
                            },
                            onFolderClick = { folder ->
                                viewModel.setSearchActive(false)
                                viewModel.openDetail(DetailDestination.FolderDetail(folder.path, folder.name))
                            },
                            onToggleFavorite = viewModel::toggleFavorite,
                            onPlayNext = viewModel::addToQueueNext,
                            onAddToQueue = viewModel::addToQueueEnd,
                            onAddToPlaylist = { songForPlaylistPicker = it },
                            onShowInfo = { songForInfo = it }
                        )
                    }

                    detailDestination != null -> {
                        when (val dest = detailDestination) {
                            is DetailDestination.AlbumDetail -> {
                                val album = albums.firstOrNull {
                                    it.id == dest.albumId && it.name == dest.albumName
                                }
                                val detailSongs = album?.songs.orEmpty()
                                DetailSongsScreen(
                                    title = dest.albumName,
                                    subtitle = album?.artist ?: "Album",
                                    artworkUri = album?.artworkUri ?: Uri.EMPTY,
                                    sampleSongUri = album?.sampleSongUri ?: Uri.EMPTY,
                                    placeholderIcon = Icons.Rounded.Album,
                                    songs = detailSongs,
                                    currentSongId = currentSong?.id,
                                    isPlaying = playbackState.isPlaying,
                                    favoriteIds = favoriteIds,
                                    onPlayAll = { viewModel.playSongs(detailSongs, 0, shuffle = false) },
                                    onShuffleAll = { viewModel.playSongs(detailSongs, 0, shuffle = true) },
                                    onPlaySong = { list, idx -> viewModel.playSongs(list, idx) },
                                    onToggleFavorite = viewModel::toggleFavorite,
                                    onPlayNext = viewModel::addToQueueNext,
                                    onAddToQueue = viewModel::addToQueueEnd,
                                    onAddToPlaylist = { songForPlaylistPicker = it },
                                    onShowInfo = { songForInfo = it }
                                )
                            }

                            is DetailDestination.ArtistDetail -> {
                                val artist = artists.firstOrNull { it.name == dest.artistName }
                                val detailSongs = artist?.songs.orEmpty()
                                val firstSong = detailSongs.firstOrNull()
                                DetailSongsScreen(
                                    title = dest.artistName,
                                    subtitle = "${artist?.albums?.size ?: 0} Alben",
                                    artworkUri = firstSong?.albumArtUri ?: Uri.EMPTY,
                                    sampleSongUri = firstSong?.contentUri ?: Uri.EMPTY,
                                    placeholderIcon = Icons.Rounded.Person,
                                    songs = detailSongs,
                                    currentSongId = currentSong?.id,
                                    isPlaying = playbackState.isPlaying,
                                    favoriteIds = favoriteIds,
                                    onPlayAll = { viewModel.playSongs(detailSongs, 0, shuffle = false) },
                                    onShuffleAll = { viewModel.playSongs(detailSongs, 0, shuffle = true) },
                                    onPlaySong = { list, idx -> viewModel.playSongs(list, idx) },
                                    onToggleFavorite = viewModel::toggleFavorite,
                                    onPlayNext = viewModel::addToQueueNext,
                                    onAddToQueue = viewModel::addToQueueEnd,
                                    onAddToPlaylist = { songForPlaylistPicker = it },
                                    onShowInfo = { songForInfo = it }
                                )
                            }

                            is DetailDestination.FolderDetail -> {
                                val folder = folders.firstOrNull { it.path == dest.folderPath }
                                val detailSongs = folder?.songs.orEmpty()
                                val firstSong = detailSongs.firstOrNull()
                                DetailSongsScreen(
                                    title = dest.folderName,
                                    subtitle = dest.folderPath,
                                    artworkUri = firstSong?.albumArtUri ?: Uri.EMPTY,
                                    sampleSongUri = firstSong?.contentUri ?: Uri.EMPTY,
                                    placeholderIcon = Icons.Rounded.Folder,
                                    songs = detailSongs,
                                    currentSongId = currentSong?.id,
                                    isPlaying = playbackState.isPlaying,
                                    favoriteIds = favoriteIds,
                                    onPlayAll = { viewModel.playSongs(detailSongs, 0, shuffle = false) },
                                    onShuffleAll = { viewModel.playSongs(detailSongs, 0, shuffle = true) },
                                    onPlaySong = { list, idx -> viewModel.playSongs(list, idx) },
                                    onToggleFavorite = viewModel::toggleFavorite,
                                    onPlayNext = viewModel::addToQueueNext,
                                    onAddToQueue = viewModel::addToQueueEnd,
                                    onAddToPlaylist = { songForPlaylistPicker = it },
                                    onShowInfo = { songForInfo = it }
                                )
                            }

                            is DetailDestination.PlaylistDetail -> {
                                val playlist = playlists.firstOrNull { it.id == dest.playlistId }
                                val detailSongs = playlist?.songIds?.mapNotNull { songsById[it] }.orEmpty()
                                val firstSong = detailSongs.firstOrNull()
                                DetailSongsScreen(
                                    title = playlist?.name ?: "Playlist",
                                    subtitle = "Eigene Playlist",
                                    artworkUri = firstSong?.albumArtUri ?: Uri.EMPTY,
                                    sampleSongUri = firstSong?.contentUri ?: Uri.EMPTY,
                                    placeholderIcon = Icons.AutoMirrored.Rounded.QueueMusic,
                                    songs = detailSongs,
                                    currentSongId = currentSong?.id,
                                    isPlaying = playbackState.isPlaying,
                                    favoriteIds = favoriteIds,
                                    onPlayAll = { viewModel.playSongs(detailSongs, 0, shuffle = false) },
                                    onShuffleAll = { viewModel.playSongs(detailSongs, 0, shuffle = true) },
                                    onPlaySong = { list, idx -> viewModel.playSongs(list, idx) },
                                    onToggleFavorite = viewModel::toggleFavorite,
                                    onPlayNext = viewModel::addToQueueNext,
                                    onAddToQueue = viewModel::addToQueueEnd,
                                    onAddToPlaylist = { songForPlaylistPicker = it },
                                    onShowInfo = { songForInfo = it },
                                    onRemoveFromPlaylist = { song ->
                                        if (playlist != null) {
                                            viewModel.removeSongFromPlaylist(playlist.id, song)
                                        }
                                    }
                                )
                            }

                            DetailDestination.FavoritesDetail -> {
                                val firstSong = favoriteSongs.firstOrNull()
                                DetailSongsScreen(
                                    title = "Favoriten",
                                    subtitle = "Gespeicherte Lieblingssongs",
                                    artworkUri = firstSong?.albumArtUri ?: Uri.EMPTY,
                                    sampleSongUri = firstSong?.contentUri ?: Uri.EMPTY,
                                    placeholderIcon = Icons.Rounded.Favorite,
                                    songs = favoriteSongs,
                                    currentSongId = currentSong?.id,
                                    isPlaying = playbackState.isPlaying,
                                    favoriteIds = favoriteIds,
                                    onPlayAll = { viewModel.playSongs(favoriteSongs, 0, shuffle = false) },
                                    onShuffleAll = { viewModel.playSongs(favoriteSongs, 0, shuffle = true) },
                                    onPlaySong = { list, idx -> viewModel.playSongs(list, idx) },
                                    onToggleFavorite = viewModel::toggleFavorite,
                                    onPlayNext = viewModel::addToQueueNext,
                                    onAddToQueue = viewModel::addToQueueEnd,
                                    onAddToPlaylist = { songForPlaylistPicker = it },
                                    onShowInfo = { songForInfo = it }
                                )
                            }

                            null -> Unit
                        }
                    }

                    else -> {
                        when (selectedTab) {
                            LibraryTab.SONGS -> {
                                SongsScreen(
                                    songs = songs,
                                    sortOption = sortOption,
                                    currentSongId = currentSong?.id,
                                    isPlaying = playbackState.isPlaying,
                                    favoriteIds = favoriteIds,
                                    onSortChange = viewModel::setSortOption,
                                    onShuffleAll = { viewModel.playSongs(songs, 0, shuffle = true) },
                                    onRescan = { viewModel.refreshLibrary(triggerMediaScan = true) },
                                    onPlaySong = { list, idx -> viewModel.playSongs(list, idx) },
                                    onToggleFavorite = viewModel::toggleFavorite,
                                    onPlayNext = viewModel::addToQueueNext,
                                    onAddToQueue = viewModel::addToQueueEnd,
                                    onAddToPlaylist = { songForPlaylistPicker = it },
                                    onShowInfo = { songForInfo = it }
                                )
                            }

                            LibraryTab.ALBUMS -> {
                                AlbumsScreen(
                                    albums = albums,
                                    onAlbumClick = { album ->
                                        viewModel.openDetail(
                                            DetailDestination.AlbumDetail(album.id, album.name)
                                        )
                                    },
                                    onRescan = { viewModel.refreshLibrary(triggerMediaScan = true) }
                                )
                            }

                            LibraryTab.ARTISTS -> {
                                ArtistsScreen(
                                    artists = artists,
                                    onArtistClick = { artist ->
                                        viewModel.openDetail(
                                            DetailDestination.ArtistDetail(artist.name)
                                        )
                                    },
                                    onRescan = { viewModel.refreshLibrary(triggerMediaScan = true) }
                                )
                            }

                            LibraryTab.FOLDERS -> {
                                FoldersScreen(
                                    folders = folders,
                                    onFolderClick = { folder ->
                                        viewModel.openDetail(
                                            DetailDestination.FolderDetail(folder.path, folder.name)
                                        )
                                    },
                                    onRescan = { viewModel.refreshLibrary(triggerMediaScan = true) }
                                )
                            }

                            LibraryTab.PLAYLISTS -> {
                                PlaylistsScreen(
                                    playlists = playlists,
                                    favoriteCount = favoriteSongs.size,
                                    allSongsById = songsById,
                                    onOpenFavorites = {
                                        viewModel.openDetail(DetailDestination.FavoritesDetail)
                                    },
                                    onOpenPlaylist = { playlist ->
                                        viewModel.openDetail(DetailDestination.PlaylistDetail(playlist.id))
                                    },
                                    onPlayPlaylist = { list -> viewModel.playSongs(list, 0) },
                                    onCreatePlaylist = {
                                        pendingSongForNewPlaylist = null
                                        showCreatePlaylistDialog = true
                                    },
                                    onRenamePlaylist = { playlistToRename = it },
                                    onDeletePlaylist = { viewModel.deletePlaylist(it.id) }
                                )
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = showFullPlayer && currentSong != null,
            enter = slideInVertically(initialOffsetY = { it }),
            exit = slideOutVertically(targetOffsetY = { it })
        ) {
            val song = currentSong
            if (song != null) {
                NowPlayingScreen(
                    song = song,
                    playbackState = playbackState,
                    isFavorite = song.id in favoriteIds,
                    equalizerState = equalizerState,
                    sleepTimerState = sleepTimerState,
                    queueSize = queueSongs.size,
                    onCollapse = { showFullPlayer = false },
                    onTogglePlayPause = viewModel::togglePlayPause,
                    onNext = viewModel::nextTrack,
                    onPrevious = viewModel::previousTrack,
                    onSeekTo = viewModel::seekTo,
                    onToggleShuffle = viewModel::toggleShuffle,
                    onCycleRepeat = viewModel::cycleRepeatMode,
                    onToggleFavorite = { viewModel.toggleFavorite(song) },
                    onOpenEqualizer = { showEqualizerSheet = true },
                    onOpenSleepTimer = { showSleepTimerSheet = true },
                    onOpenSpeed = { showSpeedSheet = true },
                    onAddToPlaylist = { songForPlaylistPicker = song },
                    onOpenQueue = { showQueueSheet = true }
                )
            }
        }

        if (showEqualizerSheet) {
            EqualizerSheet(
                state = equalizerState,
                onDismiss = { showEqualizerSheet = false },
                onToggleEnabled = viewModel::setEqualizerEnabled,
                onSelectPreset = viewModel::selectEqualizerPreset,
                onBandLevelChange = viewModel::setEqualizerBandLevel,
                onBassBoostChange = viewModel::setBassBoost,
                onReset = viewModel::resetEqualizer
            )
        }

        if (showSleepTimerSheet) {
            SleepTimerSheet(
                state = sleepTimerState,
                onDismiss = { showSleepTimerSheet = false },
                onStartMinutes = viewModel::startSleepTimerMinutes,
                onStartEndOfTrack = viewModel::startSleepTimerEndOfTrack,
                onCancel = viewModel::cancelSleepTimer
            )
        }

        if (showSpeedSheet) {
            PlaybackSpeedSheet(
                currentSpeed = playbackState.playbackSpeed,
                onDismiss = { showSpeedSheet = false },
                onSelectSpeed = viewModel::setPlaybackSpeed
            )
        }

        if (showQueueSheet) {
            QueueSheet(
                queueSongs = queueSongs,
                currentIndex = playbackState.currentQueueIndex,
                onDismiss = { showQueueSheet = false },
                onPlayIndex = viewModel::playQueueIndex,
                onRemoveIndex = viewModel::removeFromQueue
            )
        }

        val pickerSong = songForPlaylistPicker
        if (pickerSong != null) {
            PlaylistPickerDialog(
                song = pickerSong,
                playlists = playlists,
                onDismiss = { songForPlaylistPicker = null },
                onSelectPlaylist = { playlist ->
                    viewModel.addSongToPlaylist(playlist.id, playlist.name, pickerSong)
                    songForPlaylistPicker = null
                },
                onCreateNewPlaylist = {
                    pendingSongForNewPlaylist = pickerSong
                    songForPlaylistPicker = null
                    showCreatePlaylistDialog = true
                }
            )
        }

        if (showCreatePlaylistDialog) {
            CreatePlaylistDialog(
                onDismiss = {
                    showCreatePlaylistDialog = false
                    pendingSongForNewPlaylist = null
                },
                onCreate = { name ->
                    viewModel.createPlaylist(name, pendingSongForNewPlaylist)
                    showCreatePlaylistDialog = false
                    pendingSongForNewPlaylist = null
                }
            )
        }

        val renameTarget = playlistToRename
        if (renameTarget != null) {
            RenamePlaylistDialog(
                initialName = renameTarget.name,
                onDismiss = { playlistToRename = null },
                onRename = { newName ->
                    viewModel.renamePlaylist(renameTarget.id, newName)
                    playlistToRename = null
                }
            )
        }

        val infoSong = songForInfo
        if (infoSong != null) {
            SongInfoDialog(
                song = infoSong,
                onDismiss = { songForInfo = null }
            )
        }
    }
}

@Composable
private fun PermissionScreen(
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = Icons.Rounded.LibraryMusic,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(72.dp)
            )
            Spacer(modifier = Modifier.height(20.dp))
            Text(
                text = "Lokale Musik-Bibliothek",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "KlangOffline spielt deine Musik komplett lokal und ohne Internet ab. Erlaube den Zugriff auf Audiodateien, damit deine Songs, Alben und Ordner angezeigt werden.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(24.dp))
            Button(
                onClick = onRequestPermission,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Audio-Zugriff erlauben")
            }
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = onOpenSettings,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("App-Einstellungen öffnen")
            }
        }
    }
}
