package com.subtracks.ui.downloads

import com.subtracks.data.model.DownloadList
import com.subtracks.data.model.DownloadStatus
import com.subtracks.data.model.DownloadedSong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadTreeTest {
    @Test
    fun songsAreGroupedByArtistAndAlbumWithSizesSummed() {
        val tree =
            buildTree(
                listOf(
                    song("s1", "One", "ar1", "Artist", "al1", "First", size = 10),
                    song("s2", "Two", "ar1", "Artist", "al1", "First", size = 20),
                    song("s3", "Three", "ar1", "Artist", "al2", "Second", size = 5),
                    song("s4", "Four", "ar2", "Other", "al3", "Third", size = 1),
                ),
                "Unknown artist",
                "Unknown album",
            )

        assertEquals(listOf("Artist", "Other"), tree.artists.map { it.name })
        val artist = tree.artists.first()
        assertEquals(35L, artist.bytes)
        assertEquals(listOf("First", "Second"), artist.albums.map { it.name })
        assertEquals(30L, artist.albums.first().bytes)
        assertEquals(
            listOf("One", "Two"),
            artist.albums
                .first()
                .songs
                .map { it.title },
        )
        assertEquals(4, tree.songs)
        assertEquals(36L, tree.bytes)
    }

    @Test
    fun songsKeepTheOrderTheRepositoryReturns() {
        val tree =
            buildTree(
                listOf(
                    song("s2", "Two", "ar1", "Artist", "al1", "First", size = 20),
                    song("s1", "One", "ar1", "Artist", "al1", "First", size = 10),
                ),
                "Unknown artist",
                "Unknown album",
            )

        assertEquals(
            listOf("Two", "One"),
            tree.artists
                .single()
                .albums
                .single()
                .songs
                .map { it.title },
        )
    }

    @Test
    fun aSongWithNoArtistOrAlbumIsStillShown() {
        val tree = buildTree(listOf(song("s1", "One", null, null, null, null, size = 3)), "Unknown artist", "Unknown album")

        val artist = tree.artists.single()
        assertEquals("Unknown artist", artist.name)
        assertEquals("", artist.id)
        assertEquals("Unknown album", artist.albums.single().name)
    }

    @Test
    fun unfinishedSongsAreKeptOutOfTheCompletedTree() {
        val running = song("s2", "Two", "ar1", "Artist", "al1", "Album", size = 50).copy(status = DownloadStatus.Running)
        val failed = song("s3", "Three", "ar1", "Artist", "al1", "Album", size = 0).copy(status = DownloadStatus.Failed)

        val tree =
            buildTree(
                listOf(song("s1", "One", "ar1", "Artist", "al1", "Album", size = 100), running, failed),
                "Unknown artist",
                "Unknown album",
            )

        assertEquals(
            listOf("One"),
            tree.artists
                .single()
                .albums
                .single()
                .songs
                .map { it.title },
        )
        assertEquals(listOf("Two", "Three"), tree.unfinished.map { it.title })
        assertEquals(1, tree.songs)
        assertEquals(100L, tree.bytes)
        assertFalse(tree.empty)
    }

    @Test
    fun aTreeWithOnlyUnfinishedSongsIsNotEmpty() {
        val tree =
            buildTree(
                listOf(song("s1", "One", "ar1", "Artist", "al1", "Album", size = 0).copy(status = DownloadStatus.Failed)),
                "Unknown artist",
                "Unknown album",
            )

        assertTrue(tree.artists.isEmpty())
        assertEquals(1, tree.unfinished.size)
        assertFalse(tree.empty)
    }

    @Test
    fun activeSongsOfAChosenListShowAsOneRequestWithOverallProgress() {
        val album = DownloadList.Album to "al1"
        val tree =
            buildTree(
                listOf(
                    song("s1", "One", "ar1", "Artist", "al1", "First", size = 10).requested(album),
                    song("s2", "Two", "ar1", "Artist", "al1", "First", size = 0)
                        .requested(album)
                        .copy(status = DownloadStatus.Running, bytes = 50, total = 100),
                    song("s3", "Three", "ar1", "Artist", "al1", "First", size = 0).requested(album).copy(status = DownloadStatus.Queued),
                    song("s4", "Four", "ar1", "Artist", "al1", "First", size = 0).requested(album).copy(status = DownloadStatus.Failed),
                    song("s5", "Five", "ar2", "Other", "al2", "Second", size = 0).copy(status = DownloadStatus.Queued),
                ),
                "Unknown artist",
                "Unknown album",
            )

        val request = tree.requests.single()
        assertEquals("First", request.name)
        assertEquals(4, request.total)
        assertEquals(1, request.done)
        assertEquals("Two", request.current.title)
        assertEquals(1.5f / 4, request.progress)
        assertEquals(listOf("Four", "Five"), tree.unfinished.map { it.title })
    }

    @Test
    fun aChosenPlaylistThatIsNoLongerInTheLibraryIsNamedAfterItsCurrentSong() {
        val tree =
            buildTree(
                listOf(
                    song("s1", "One", "ar1", "Artist", "al1", "First", size = 0)
                        .copy(requestList = DownloadList.Playlist, requestRefId = "pl-gone", status = DownloadStatus.Running),
                ),
                "Unknown artist",
                "Unknown album",
            )

        assertEquals("One", tree.requests.single().name)
    }

    @Test
    fun aTreeWithOnlyAChosenListInProgressIsNotEmpty() {
        val tree =
            buildTree(
                listOf(
                    song("s1", "One", "ar1", "Artist", "al1", "First", size = 0)
                        .requested(DownloadList.Album to "al1")
                        .copy(status = DownloadStatus.Queued),
                ),
                "Unknown artist",
                "Unknown album",
            )

        assertFalse(tree.empty)
    }

    @Test
    fun aChosenListLeavesDownloadingOnceNothingIsActive() {
        val album = DownloadList.Album to "al1"
        val tree =
            buildTree(
                listOf(
                    song("s1", "One", "ar1", "Artist", "al1", "First", size = 10).requested(album),
                    song("s2", "Two", "ar1", "Artist", "al1", "First", size = 0).requested(album).copy(status = DownloadStatus.Failed),
                ),
                "Unknown artist",
                "Unknown album",
            )

        assertTrue(tree.requests.isEmpty())
        assertEquals(listOf("Two"), tree.unfinished.map { it.title })
    }

    private fun DownloadedSong.requested(request: Pair<DownloadList, String>) =
        copy(requestList = request.first, requestRefId = request.second, requestName = albumName)

    private fun song(
        id: String,
        title: String,
        artistId: String?,
        artistName: String?,
        albumId: String?,
        albumName: String?,
        size: Long,
    ) = DownloadedSong(
        songId = id,
        sourceId = 1,
        title = title,
        albumId = albumId,
        albumName = albumName,
        artistId = artistId,
        artistName = artistName,
        status = DownloadStatus.Completed,
        size = size,
    )
}
