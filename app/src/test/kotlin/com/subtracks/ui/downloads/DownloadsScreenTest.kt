package com.subtracks.ui.downloads

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.data.model.DownloadError
import com.subtracks.data.model.DownloadStatus
import com.subtracks.data.model.DownloadedSong
import com.subtracks.ui.theme.SubtracksTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DownloadsScreenTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val active =
        DownloadedSong(
            songId = "s1",
            sourceId = 1,
            title = "Active",
            albumId = "al1",
            albumName = "Album",
            artistId = "ar1",
            artistName = "Artist",
            status = DownloadStatus.Running,
            size = 40,
            bytes = 40,
            total = 100,
        )
    private val done = active.copy(songId = "s2", title = "Done", status = DownloadStatus.Completed)
    private val failed =
        active.copy(
            songId = "s3",
            title = "Failed",
            status = DownloadStatus.Failed,
            error = DownloadError.FileMissing,
        )

    @Test
    fun anUnfinishedSongShowsCancelOutsideTheCompletedTree() {
        var cancelled: List<String>? = null
        render(
            tree = DownloadTree(artists = listOf(artist("ar1", "Artist", listOf(done))), unfinished = listOf(active)),
            onCancel = { cancelled = it },
        )

        composeRule.onAllNodesWithContentDescription("Cancel download", substring = true).assertCountEquals(1)
        composeRule.onAllNodesWithContentDescription("Delete downloads", substring = true).assertCountEquals(1)

        composeRule.onNodeWithContentDescription("Cancel download of Active").performClick()
        assertEquals(listOf("s1"), cancelled)
    }

    @Test
    fun completedSongsStayInTheArtistTree() {
        render(tree = DownloadTree(artists = listOf(artist("ar1", "Artist", listOf(done)))), onCancel = {})

        expandArtistAndAlbum()

        composeRule.onAllNodesWithContentDescription("Delete download of Done").assertCountEquals(1)
        composeRule.onAllNodesWithContentDescription("Cancel download", substring = true).assertCountEquals(0)
    }

    @Test
    fun aFailedSongOffersRetryAndDelete() {
        var retried: List<String>? = null
        render(tree = DownloadTree(unfinished = listOf(failed)), onCancel = {}, onRetry = { retried = it })

        composeRule.onNodeWithContentDescription("Retry download").performClick()
        composeRule.onAllNodesWithContentDescription("Delete download of Failed").assertCountEquals(1)

        assertEquals(listOf("s3"), retried)
    }

    @Test
    fun bulkActionsRunOnlyAfterConfirmation() {
        var cancelled: List<String>? = null
        var retried: List<String>? = null
        var deleted: DownloadDeleteTarget? = null
        val queued = active.copy(songId = "s4", title = "Queued", status = DownloadStatus.Queued)
        val failedToo = failed.copy(songId = "s5", title = "Failed too")
        render(
            tree = DownloadTree(unfinished = listOf(active, queued, failed, failedToo)),
            onCancel = { cancelled = it },
            onRetry = { retried = it },
            onDelete = { deleted = it },
        )

        composeRule.onNodeWithText("Cancel all").performClick()
        composeRule.onNodeWithText("Keep downloading").performClick()
        assertEquals(null, cancelled)

        composeRule.onNodeWithText("Cancel all").performClick()
        confirm("Cancel all")
        composeRule.onNodeWithText("Retry all").performClick()
        assertEquals(null, retried)
        confirm("Retry all")
        composeRule.onAllNodesWithText("Delete all")[0].performClick()
        assertEquals(null, deleted)
        confirm("Delete all")

        assertEquals(listOf("s1", "s4"), cancelled)
        assertEquals(listOf("s3", "s5"), retried)
        assertEquals(DownloadDeleteTarget.Songs(listOf("s3", "s5")), deleted)
    }

    @Test
    fun deletingEveryDownloadedSongNamesHowManyAndTheSpaceFreed() {
        var deleted: DownloadDeleteTarget? = null
        render(
            tree = DownloadTree(artists = listOf(artist("ar1", "Artist", listOf(done, done.copy(songId = "s9"))))),
            onCancel = {},
            onDelete = { deleted = it },
        )

        composeRule.onNodeWithText("Delete all").performClick()
        composeRule.onNodeWithText("Delete downloads").assertExists()
        composeRule.onNode(hasText("2 downloaded songs\n\nDeleting will free", substring = true)).assertExists()
        assertEquals(null, deleted)
        confirm("Delete all")

        assertEquals(DownloadDeleteTarget.All, deleted)
    }

    private fun confirm(label: String) {
        composeRule.onNode(hasText(label) and hasAnyAncestor(isDialog())).performClick()
    }

    private fun artist(
        id: String,
        name: String,
        songs: List<DownloadedSong>,
    ) = DownloadArtistNode(
        id = id,
        name = name,
        bytes = 0,
        albums = listOf(DownloadAlbumNode(id = "al-$id", name = "Album", bytes = 0, songs = songs)),
    )

    private fun render(
        tree: DownloadTree,
        onCancel: (List<String>) -> Unit,
        onRetry: (List<String>) -> Unit = {},
        onDelete: (DownloadDeleteTarget) -> Unit = {},
    ) {
        composeRule.setContent {
            SubtracksTheme {
                DownloadsScreen(
                    tree = tree,
                    coverArt = { null },
                    loadEncoding = { null },
                    onBack = {},
                    onDelete = onDelete,
                    onCancel = onCancel,
                    onRetry = onRetry,
                )
            }
        }
    }

    private fun expandArtistAndAlbum() {
        composeRule.onNodeWithText("Artist").performClick()
        composeRule.onNodeWithText("Album").performClick()
    }
}
