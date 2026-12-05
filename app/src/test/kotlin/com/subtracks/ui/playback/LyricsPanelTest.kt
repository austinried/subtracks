package com.subtracks.ui.playback

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.subtracks.data.model.LyricsLine
import com.subtracks.data.model.SongLyrics
import com.subtracks.playback.PlaybackState
import com.subtracks.playback.QueueItem
import com.subtracks.ui.theme.SubtracksTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = RobolectricDeviceQualifiers.PixelXL)
class LyricsPanelTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val state =
        PlaybackState(
            item =
                QueueItem(
                    id = "s-lyrics",
                    title = "Del pantano",
                    artist = "Los Bombardos",
                    album = "Discografía de 1994",
                    coverArtId = null,
                ),
            isPlaying = true,
            durationMs = 200_000,
            hasNext = true,
        )

    private val syncedLyrics =
        SongLyrics(
            sourceId = 1,
            songId = "s-lyrics",
            synced = true,
            lang = "xxx",
            offsetMs = 0,
            text = "[0:00.00]Primera\n[0:02.00]Segunda\n[0:04.00]Tercera",
        )

    private val unsyncedLyrics =
        SongLyrics(
            sourceId = 1,
            songId = "s-lyrics",
            synced = false,
            lang = null,
            offsetMs = 0,
            text = "Primera\nSegunda\nTercera",
        )

    private var sought = -1L

    private fun render(
        lyrics: SongLyrics? = syncedLyrics,
        showLyrics: Boolean = true,
        positionMs: Long = 1_000,
    ) {
        composeRule.setContent {
            SubtracksTheme {
                NowPlayingScreen(
                    state = state,
                    positionMs = positionMs,
                    title = "Discografía de 1994",
                    coverArt = null,
                    artwork = null,
                    onBack = {},
                    onQueue = {},
                    onPlayPause = {},
                    onNext = {},
                    onPrevious = {},
                    onSeek = { sought = it },
                    lyrics = lyrics,
                    showLyrics = showLyrics,
                    onToggleLyrics = {},
                )
            }
        }
    }

    @Test
    fun theToggleOnlyAppearsWhenLyricsExist() {
        render(lyrics = null, showLyrics = false)

        composeRule.onNodeWithTag(NOW_PLAYING_LYRICS_TOGGLE_TAG).assertDoesNotExist()
    }

    @Test
    fun thePanelReplacesTheCoverWhenShown() {
        render(lyrics = syncedLyrics, showLyrics = true)

        composeRule.onNodeWithTag(NOW_PLAYING_LYRICS_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(NOW_PLAYING_COVER_TAG).assertDoesNotExist()
    }

    @Test
    fun theCoverStaysWhenLyricsAreHidden() {
        render(lyrics = syncedLyrics, showLyrics = false)

        composeRule.onNodeWithTag(NOW_PLAYING_COVER_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(NOW_PLAYING_LYRICS_TAG).assertDoesNotExist()
    }

    @Test
    fun theActiveSyncedLineFollowsThePosition() {
        render(lyrics = syncedLyrics, showLyrics = true, positionMs = 2_500)

        composeRule.onNodeWithTag(NOW_PLAYING_LYRICS_ACTIVE_TAG).assertTextEquals("Segunda")
    }

    @Test
    fun unsyncedLyricsHighlightNothing() {
        render(lyrics = unsyncedLyrics, showLyrics = true, positionMs = 2_500)

        composeRule.onNodeWithTag(NOW_PLAYING_LYRICS_ACTIVE_TAG).assertDoesNotExist()
    }

    @Test
    fun tappingAFutureSyncedLineSeeksToItsStart() {
        render(lyrics = syncedLyrics, showLyrics = true, positionMs = 0)
        sought = -1L

        composeRule
            .onNodeWithTag(NOW_PLAYING_LYRICS_TAG)
            .performScrollToNode(hasText("Tercera", substring = true))
        composeRule.onNodeWithText("Tercera", substring = true).performClick()
        composeRule.waitForIdle()

        assertEquals("tapping a synced line should seek to its start", 4_000L, sought)
        assertTrue(sought in 0..state.durationMs)
    }

    @Test
    fun tappingASyncedLineSeeksToItsOffsetStart() {
        render(lyrics = syncedLyrics.copy(offsetMs = 1_000), showLyrics = true, positionMs = 0)
        sought = -1L

        composeRule.onNodeWithText("Segunda", substring = true).performClick()
        composeRule.waitForIdle()

        assertEquals("a positive offset brings the line sooner", 1_000L, sought)
    }

    @Test
    fun tappingTheFirstLineNeverSeeksBeforeTheStart() {
        render(lyrics = syncedLyrics.copy(offsetMs = 1_000), showLyrics = true, positionMs = 0)
        sought = -1L

        composeRule.onNodeWithText("Primera", substring = true).performClick()
        composeRule.waitForIdle()

        assertEquals(0L, sought)
    }
}
