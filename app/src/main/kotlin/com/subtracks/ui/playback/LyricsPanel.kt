package com.subtracks.ui.playback

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.subtracks.data.model.LyricsCodec
import com.subtracks.data.model.SongLyrics

const val NOW_PLAYING_LYRICS_TAG = "now-playing-lyrics"
const val NOW_PLAYING_LYRICS_ACTIVE_TAG = "now-playing-lyrics-active"

@Composable
fun LyricsPanel(
    lyrics: SongLyrics,
    positionMs: Long,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val decoded = remember(lyrics.text, lyrics.synced, lyrics.offsetMs) { LyricsCodec.decode(lyrics) }
    val listState = rememberLazyListState()
    val activeIndex =
        if (decoded?.synced == true) LyricsCodec.activeLine(decoded.lines, decoded.offsetMs, positionMs) else -1
    LaunchedEffect(activeIndex) {
        if (activeIndex >= 0) listState.animateScrollToItem(activeIndex)
    }

    LazyColumn(
        state = listState,
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier =
            modifier
                .fillMaxSize()
                .testTag(NOW_PLAYING_LYRICS_TAG),
    ) {
        itemsIndexed(decoded?.lines.orEmpty()) { index, line ->
            val startMs = line.startMs?.let { (it - (decoded?.offsetMs ?: 0)).coerceAtLeast(0L) }
            val isActive = index == activeIndex
            Text(
                text = line.text,
                style =
                    if (isActive) {
                        MaterialTheme.typography.titleLarge
                    } else {
                        MaterialTheme.typography.titleMedium
                    },
                fontWeight = if (isActive) FontWeight.SemiBold else null,
                color =
                    when {
                        isActive -> MaterialTheme.colorScheme.onBackground
                        decoded?.synced == true && index < activeIndex -> MaterialTheme.colorScheme.outline
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                textAlign = TextAlign.Center,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp)
                        .then(
                            if (startMs != null) Modifier.clickable { onSeek(startMs) } else Modifier,
                        ).then(
                            if (isActive) Modifier.testTag(NOW_PLAYING_LYRICS_ACTIVE_TAG) else Modifier,
                        ),
            )
        }
    }
}
