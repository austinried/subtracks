package com.subtracks.ui.downloads

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.subtracks.data.media.readAudioEncoding
import com.subtracks.data.model.AudioEncoding
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.model.DownloadList
import com.subtracks.data.model.DownloadStatus
import com.subtracks.data.model.DownloadedSong
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.LibraryRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.playback.PlaybackController
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class DownloadTree(
    val artists: List<DownloadArtistNode> = emptyList(),
    val unfinished: List<DownloadedSong> = emptyList(),
    val requests: List<DownloadRequestNode> = emptyList(),
) {
    val songs: Int get() = artists.sumOf { it.albums.sumOf { album -> album.songs.size } }
    val bytes: Long get() = artists.sumOf { it.bytes }
    val empty: Boolean get() = songs == 0 && unfinished.isEmpty() && requests.isEmpty()
}

data class DownloadArtistNode(
    val id: String,
    val name: String,
    val bytes: Long,
    val albums: List<DownloadAlbumNode>,
    val sortName: String = name,
    val coverArt: String? = null,
)

data class DownloadAlbumNode(
    val id: String,
    val name: String,
    val bytes: Long,
    val songs: List<DownloadedSong>,
    val sortName: String = name,
    val coverArt: String? = null,
)

/** An album, artist or playlist the user chose to download, while any of its songs are still queued or running. */
data class DownloadRequestNode(
    val list: DownloadList,
    val refId: String,
    val name: String,
    val coverArt: String?,
    val total: Int,
    val done: Int,
    val active: List<DownloadedSong>,
) {
    val current: DownloadedSong get() = active.firstOrNull { it.status == DownloadStatus.Running } ?: active.first()
    val progress: Float get() = (done + active.sumOf { (it.progress ?: 0f).toDouble() }.toFloat()) / total
}

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadsViewModel(
    private val libraryRepository: LibraryRepository,
    private val downloadRepository: DownloadRepository,
    private val playbackController: PlaybackController,
    private val sourceRepository: SourceRepository,
    private val unknownArtist: String,
    private val unknownAlbum: String,
) : ViewModel() {
    private val sourceId = libraryRepository.activeSourceId.filterNotNull()

    val tree: StateFlow<DownloadTree> =
        sourceId
            .flatMapLatest { downloadRepository.downloadedSongs(it) }
            .map { buildTree(it, unknownArtist, unknownAlbum) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DownloadTree())

    fun deleteAll() {
        viewModelScope.launch {
            downloadRepository.removeCompleted(sourceId.first())
            playbackController.refreshMediaItems()
        }
    }

    fun delete(
        list: DownloadList,
        refId: String,
    ) {
        viewModelScope.launch {
            downloadRepository.removeList(sourceId.first(), list, refId)
            playbackController.refreshMediaItems()
        }
    }

    fun deleteSongs(songIds: List<String>) {
        viewModelScope.launch {
            val source = sourceId.first()
            downloadRepository.remove(source, songIds)
            playbackController.refreshMediaItems()
        }
    }

    fun cancelSongs(songIds: List<String>) {
        viewModelScope.launch {
            downloadRepository.cancel(sourceId.first(), songIds)
        }
    }

    fun retrySongs(songIds: List<String>) {
        viewModelScope.launch {
            val source = sourceId.first()
            songIds.forEach { downloadRepository.download(source, it) }
        }
    }

    fun coverArt(coverArt: String?): CoverArtRef? = sourceRepository.coverArt(coverArt, thumbnail = true)

    suspend fun encoding(song: DownloadedSong): AudioEncoding? =
        downloadRepository.localFile(song.sourceId, song.songId)?.let { readAudioEncoding(it) }
}

internal fun buildTree(
    songs: List<DownloadedSong>,
    unknownArtist: String,
    unknownAlbum: String,
): DownloadTree {
    val completed = songs.filter { it.status == DownloadStatus.Completed }
    return DownloadTree(
        artists =
            completed
                .groupBy { it.artistId.orEmpty() to it.artistName.orEmpty() }
                .map { (artistKey, artistSongs) ->
                    DownloadArtistNode(
                        id = artistKey.first,
                        name = artistKey.second.ifBlank { unknownArtist },
                        bytes = artistSongs.sumOf { it.size },
                        sortName = artistSongs.first().artistSort.ifBlank { artistKey.second },
                        coverArt = artistSongs.firstNotNullOfOrNull { it.artistCoverArt },
                        albums =
                            artistSongs
                                .groupBy { it.albumId.orEmpty() to it.albumName.orEmpty() }
                                .map { (albumKey, albumSongs) ->
                                    DownloadAlbumNode(
                                        id = albumKey.first,
                                        name = albumKey.second.ifBlank { unknownAlbum },
                                        bytes = albumSongs.sumOf { it.size },
                                        sortName = albumSongs.first().albumSort.ifBlank { albumKey.second },
                                        coverArt = albumSongs.firstNotNullOfOrNull { it.albumCoverArt },
                                        songs = albumSongs,
                                    )
                                }.sortedBy { it.sortName.lowercase() },
                    )
                }.sortedBy { it.sortName.lowercase() },
        unfinished = songs.filter { it.status != DownloadStatus.Completed && !(it.inProgress && it.requestKey != null) },
        requests =
            songs
                .groupBy { it.requestKey }
                .mapNotNull { (key, requested) ->
                    val active = requested.filter { it.inProgress }
                    if (key == null || active.isEmpty()) return@mapNotNull null
                    val current = active.first()
                    DownloadRequestNode(
                        list = key.first,
                        refId = key.second,
                        name =
                            requested.firstNotNullOfOrNull { it.requestName }
                                ?: when (key.first) {
                                    DownloadList.Album -> current.albumName ?: unknownAlbum
                                    DownloadList.Artist -> current.artistName ?: unknownArtist
                                    DownloadList.Playlist -> current.title
                                },
                        coverArt = requested.firstNotNullOfOrNull { it.requestCoverArt },
                        total = requested.size,
                        done = requested.count { it.status == DownloadStatus.Completed },
                        active = active,
                    )
                },
    )
}

private val DownloadedSong.requestKey: Pair<DownloadList, String>?
    get() = requestList?.let { list -> requestRefId?.let { list to it } }

private val DownloadedSong.inProgress: Boolean
    get() = status == DownloadStatus.Queued || status == DownloadStatus.Running
