package com.subtracks.ui.playback

import androidx.annotation.StringRes
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Lyrics
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOn
import androidx.compose.material.icons.rounded.RepeatOneOn
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.ShuffleOn
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.LocalPlatformContext
import com.subtracks.R
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.model.QueueKind
import com.subtracks.data.model.Song
import com.subtracks.data.model.SongLyrics
import com.subtracks.data.prefs.UserPreferences
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.LibraryRepository
import com.subtracks.data.source.StarType
import com.subtracks.playback.PlaybackController
import com.subtracks.playback.PlaybackState
import com.subtracks.playback.QueueItem
import com.subtracks.playback.RepeatMode
import com.subtracks.ui.components.ArtistChooserSheet
import com.subtracks.ui.components.ContextMenuHost
import com.subtracks.ui.components.CoverArt
import com.subtracks.ui.components.ItemActions
import com.subtracks.ui.components.MenuTarget
import com.subtracks.ui.components.artistSubtitle
import com.subtracks.ui.components.prefetchArtworkRatio
import com.subtracks.ui.theme.ArtworkColors
import com.subtracks.ui.theme.ArtworkSeedCache
import com.subtracks.ui.theme.ArtworkTheme
import com.subtracks.ui.theme.HeroGradient
import com.subtracks.ui.theme.rememberArtworkColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

const val NOW_PLAYING_COVER_TAG = "now-playing-cover"
const val NOW_PLAYING_PREVIOUS_TAG = "now-playing-previous"
const val NOW_PLAYING_NEXT_TAG = "now-playing-next"
const val NOW_PLAYING_LYRICS_TOGGLE_TAG = "now-playing-lyrics-toggle"

private const val SWIPE_THRESHOLD_FRACTION = 0.25f
private const val SWIPE_FLING_VELOCITY = 1000f
private const val SWIPE_SETTLE_MS = 180
private const val SWIPE_EDGE_RESISTANCE = 0.3f
private const val HAND_BACK_TIMEOUT_MS = 750L

// The strip is unclipped, so this spacing is what keeps the neighbours off-screen, and it has to
// clear the content inset plus a tile's shadow. It doubles as the gap between tiles while dragging.
private val TILE_GAP = 40.dp

data class NowPlayingArt(
    val id: String?,
    val ref: CoverArtRef?,
    val thumbnailRef: CoverArtRef?,
    val name: String,
)

private data class AdjacentArt(
    val previous: NowPlayingArt? = null,
    val next: NowPlayingArt? = null,
)

internal enum class SwipeAction { CommitNext, CommitPrevious, Next, Previous, None }

internal fun swipeAction(
    offsetX: Float,
    velocity: Float,
    width: Float,
    canGoNext: Boolean,
    canGoPrevious: Boolean,
): SwipeAction {
    if (width <= 0f) return SwipeAction.None
    val threshold = width * SWIPE_THRESHOLD_FRACTION
    val pastNext = offsetX <= -threshold
    val pastPrevious = offsetX >= threshold
    val wantsNext = pastNext || velocity <= -SWIPE_FLING_VELOCITY
    val wantsPrevious = pastPrevious || velocity >= SWIPE_FLING_VELOCITY
    return when {
        pastNext && canGoNext -> SwipeAction.CommitNext
        pastPrevious && canGoPrevious -> SwipeAction.CommitPrevious
        pastNext -> SwipeAction.Next
        pastPrevious -> SwipeAction.Previous
        wantsNext && canGoNext -> SwipeAction.CommitNext
        wantsPrevious && canGoPrevious -> SwipeAction.CommitPrevious
        wantsNext -> SwipeAction.Next
        wantsPrevious -> SwipeAction.Previous
        else -> SwipeAction.None
    }
}

internal fun rotateStrip(
    base: List<NowPlayingArt?>,
    direction: Int,
): List<NowPlayingArt?> =
    if (direction > 0) {
        listOf(base.getOrNull(1), base.getOrNull(2), null)
    } else {
        listOf(null, base.getOrNull(0), base.getOrNull(1))
    }

internal fun handBackReady(
    frozen: List<NowPlayingArt?>,
    itemId: String?,
    previousArt: NowPlayingArt?,
    nextArt: NowPlayingArt?,
): Boolean {
    val centre = frozen.getOrNull(1)?.id ?: return false
    if (centre != itemId) return false
    return when {
        frozen.getOrNull(2) == null -> previousArt?.id == frozen.getOrNull(0)?.id
        frozen.getOrNull(0) == null -> nextArt?.id == frozen.getOrNull(2)?.id
        else -> true
    }
}

@Composable
fun NowPlayingRoute(
    onBack: () -> Unit,
    onQueue: () -> Unit,
    onViewAlbum: (String) -> Unit,
    onViewArtist: (String) -> Unit,
    modifier: Modifier = Modifier,
    contextMenuHost: ContextMenuHost? = null,
    setStar: (StarType, String, Boolean) -> Unit,
    controller: PlaybackController = koinInject(),
    libraryRepository: LibraryRepository = koinInject(),
    downloadRepository: DownloadRepository = koinInject(),
    userPreferences: UserPreferences = koinInject(),
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val keepScreenOn by remember { userPreferences.keepScreenOn() }.collectAsStateWithLifecycle(initialValue = false)
    val positionMs by controller.positionMs.collectAsStateWithLifecycle()
    val sourceId = state.context?.sourceId
    val songId = state.item?.id
    val downloads by downloadRepository.states().collectAsStateWithLifecycle()
    val download = songId?.let { downloads[it] }
    val scope = rememberCoroutineScope()
    var showArtistChooser by remember { mutableStateOf(false) }
    LaunchedEffect(songId) { showArtistChooser = false }
    val song by
        produceState<Song?>(null, sourceId, songId) {
            if (sourceId != null && songId != null) {
                libraryRepository.song(sourceId, songId).collect { value = it }
            }
        }
    val songLyrics by
        produceState<SongLyrics?>(null, sourceId, songId) {
            if (sourceId != null && songId != null) {
                libraryRepository.songLyrics(sourceId, songId).collect { value = it }
            }
        }
    var showLyrics by remember { mutableStateOf(false) }
    LaunchedEffect(songId) { showLyrics = false }
    LaunchedEffect(songId, song?.id, sourceId) {
        val current = song ?: return@LaunchedEffect
        val activeSourceId = sourceId ?: return@LaunchedEffect
        libraryRepository.refreshSongLyrics(activeSourceId, current.id, current.artist, current.title)
    }
    val context = LocalPlatformContext.current
    val actions =
        ItemActions(
            download = { track -> scope.launch { downloadRepository.download(track.sourceId, track.id) } },
            cancelDownload = { track -> scope.launch { downloadRepository.remove(track.sourceId, track.id) } },
            deleteDownload = { track ->
                scope.launch {
                    downloadRepository.remove(track.sourceId, track.id)
                    controller.refreshMediaItems()
                }
            },
            setStar = setStar,
            viewAlbum = onViewAlbum,
            viewArtist = onViewArtist,
        )
    val art = controller.coverArt(state.item)
    val thumbnail = controller.coverArt(state.item, thumbnail = true)
    val queueContext = state.context
    val fallbackTitle = state.item?.album?.takeIf { it.isNotBlank() } ?: stringResource(R.string.navigation_tabs_library)
    val sourceTitle = remember(queueContext) { mutableStateOf(fallbackTitle) }
    LaunchedEffect(queueContext) {
        sourceTitle.value = controller.sourceTitle(queueContext)?.takeIf { it.isNotBlank() } ?: fallbackTitle
    }

    fun artFor(item: QueueItem) =
        NowPlayingArt(
            id = item.id,
            ref = controller.coverArt(item),
            thumbnailRef = controller.coverArt(item, thumbnail = true),
            name = item.title,
        )
    var adjacent by remember { mutableStateOf(AdjacentArt()) }
    LaunchedEffect(state.item?.id, state.layout, state.repeat) {
        if (state.item == null) {
            adjacent = AdjacentArt()
            return@LaunchedEffect
        }
        val previous = controller.previousItem()?.let { artFor(it) }
        val next = controller.upcomingItem()?.let { artFor(it) }
        adjacent = AdjacentArt(previous, next)
        val thumbnails = listOfNotNull(previous?.thumbnailRef, next?.thumbnailRef)
        withContext(Dispatchers.IO) { thumbnails.forEach { prefetchArtworkRatio(context, it) } }
        next?.thumbnailRef?.let { ArtworkSeedCache.prefetch(context, it) }
    }
    NowPlayingScreen(
        state = state,
        positionMs = positionMs,
        title = sourceTitle.value,
        coverArt = art,
        thumbnailRef = thumbnail,
        previousArt = adjacent.previous,
        nextArt = adjacent.next,
        onSkipPrevious = controller::previousTrack,
        artwork = rememberArtworkColors(thumbnail ?: art, fallbackName = state.item?.title),
        onBack = onBack,
        onQueue = onQueue,
        onPlayPause = controller::togglePlayPause,
        onNext = controller::next,
        onPrevious = controller::previous,
        onShuffle = controller::toggleShuffle,
        onRepeat = controller::cycleRepeat,
        onMore = { song?.let { contextMenuHost?.show(MenuTarget.Song(it, thumbnail, download), actions) } },
        onAlbumClick = song?.albumId?.let { id -> { onViewAlbum(id) } },
        onArtistClick =
            song
                ?.takeIf { it.artistRefs.isNotEmpty() }
                ?.let {
                    {
                        val artists = it.artistRefs
                        if (artists.size == 1) onViewArtist(artists.first().id) else showArtistChooser = true
                    }
                },
        starred = song?.starred != null,
        onToggleStar = song?.let { s -> { setStar(StarType.Song, s.id, s.starred == null) } },
        onSeek = controller::seekTo,
        lyrics = songLyrics,
        showLyrics = showLyrics,
        onToggleLyrics = { showLyrics = !showLyrics },
        keepScreenOn = keepScreenOn,
        modifier = modifier,
    )

    if (showArtistChooser) {
        ArtistChooserSheet(
            artists = song?.artistRefs.orEmpty(),
            onArtistClick = { artist ->
                showArtistChooser = false
                onViewArtist(artist.id)
            },
            onDismiss = { showArtistChooser = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NowPlayingScreen(
    state: PlaybackState,
    positionMs: Long,
    title: String,
    coverArt: CoverArtRef?,
    artwork: ArtworkColors?,
    onBack: () -> Unit,
    onQueue: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    modifier: Modifier = Modifier,
    keepScreenOn: Boolean = false,
    onSkipPrevious: () -> Unit = onPrevious,
    onShuffle: () -> Unit = {},
    onRepeat: () -> Unit = {},
    onMore: () -> Unit = {},
    onAlbumClick: (() -> Unit)? = null,
    onArtistClick: (() -> Unit)? = null,
    starred: Boolean = false,
    onToggleStar: (() -> Unit)? = null,
    onSeek: (Long) -> Unit,
    lyrics: SongLyrics? = null,
    showLyrics: Boolean = false,
    onToggleLyrics: () -> Unit = {},
    thumbnailRef: CoverArtRef? = null,
    previousArt: NowPlayingArt? = null,
    nextArt: NowPlayingArt? = null,
) {
    val playButtonSize = 90.dp
    val playCircleDiameter = playButtonSize * 20f / 24f
    val titleStyle =
        MaterialTheme.typography.headlineSmall.copy(
            platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
        )
    val subtitleStyle =
        MaterialTheme.typography.bodyMedium.copy(
            platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
        )
    val currentArt =
        NowPlayingArt(
            id = state.item?.id,
            ref = coverArt,
            thumbnailRef = thumbnailRef,
            name = state.item?.title.orEmpty(),
        )
    val liveStrip = listOf(previousArt, currentArt, nextArt)
    var frozenStrip by remember { mutableStateOf<List<NowPlayingArt?>?>(null) }
    var dragging by remember { mutableStateOf(false) }
    var swipeOffsetX by remember { mutableFloatStateOf(0f) }
    var coverWidthPx by remember { mutableFloatStateOf(0f) }
    var settleJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val strip = frozenStrip ?: liveStrip
    val canGoNext = strip.getOrNull(2) != null
    val canGoPrevious = strip.getOrNull(0) != null
    val stridePx = coverWidthPx + with(LocalDensity.current) { TILE_GAP.toPx() }

    fun animateSwipe(target: Float) {
        settleJob?.cancel()
        settleJob =
            scope.launch {
                animate(swipeOffsetX, target, animationSpec = tween(SWIPE_SETTLE_MS)) { value, _ -> swipeOffsetX = value }
            }
    }

    fun commitSwipe(direction: Int) {
        frozenStrip = rotateStrip(strip, direction)
        swipeOffsetX += direction * stridePx
        if (direction > 0) onNext() else onSkipPrevious()
        animateSwipe(0f)
    }

    // The rotated strip keeps the slide continuous while the controller catches up. It only hands
    // back once the live props agree with the frozen slots, so a stale neighbour can never flash
    // during the slide; the timeout covers an action that does not move (an offline skip).
    LaunchedEffect(state.item?.id, frozenStrip, dragging, previousArt, nextArt) {
        val pending = frozenStrip ?: return@LaunchedEffect
        if (dragging) return@LaunchedEffect
        if (handBackReady(pending, state.item?.id, previousArt, nextArt)) {
            frozenStrip = null
        } else {
            delay(HAND_BACK_TIMEOUT_MS)
            frozenStrip = null
        }
    }
    val kindLabel = stringResource(state.context?.kind?.label() ?: R.string.context_kind_library)

    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
        ArtworkTheme(artwork) {
            Box(
                modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .then(if (keepScreenOn) Modifier.keepScreenOn() else Modifier),
            ) {
                HeroGradient(
                    colors = artwork,
                    scrollPx = { 0f },
                    modifier = Modifier.fillMaxSize(),
                )
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = Color.Transparent,
                    topBar = {
                        TopAppBar(
                            title = {
                                Column {
                                    Text(
                                        text = stringResource(R.string.now_playing_header, kindLabel).uppercase(),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = 1.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                    Text(
                                        text = title,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            },
                            navigationIcon = {
                                IconButton(onClick = onBack) {
                                    Icon(
                                        Icons.AutoMirrored.Rounded.ArrowBack,
                                        contentDescription = stringResource(R.string.navigation_back),
                                    )
                                }
                            },
                            actions = {
                                if (lyrics != null) {
                                    IconButton(
                                        onClick = onToggleLyrics,
                                        modifier = Modifier.testTag(NOW_PLAYING_LYRICS_TOGGLE_TAG),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Lyrics,
                                            contentDescription = stringResource(R.string.controls_lyrics),
                                            tint =
                                                if (showLyrics) {
                                                    MaterialTheme.colorScheme.onBackground
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                            modifier = Modifier.size(30.dp),
                                        )
                                    }
                                }
                            },
                            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                        )
                    },
                ) { padding ->
                    Column(
                        modifier =
                            Modifier
                                .padding(padding)
                                .fillMaxSize()
                                .padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        // Deliberately unclipped: a tile that fills the width would lose its drop
                        // shadow. TILE_GAP keeps the neighbours off-screen instead.
                        Box(
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .padding(top = 2.dp)
                                    .onSizeChanged { coverWidthPx = it.width.toFloat() },
                        ) {
                            if (showLyrics && lyrics != null) {
                                LyricsPanel(
                                    lyrics = lyrics,
                                    positionMs = positionMs,
                                    onSeek = onSeek,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                Box(
                                    modifier =
                                        Modifier
                                            .fillMaxSize()
                                            .draggable(
                                                orientation = Orientation.Horizontal,
                                                state =
                                                    rememberDraggableState { delta ->
                                                        val resisted =
                                                            when {
                                                                delta > 0 && !canGoPrevious -> delta * SWIPE_EDGE_RESISTANCE
                                                                delta < 0 && !canGoNext -> delta * SWIPE_EDGE_RESISTANCE
                                                                else -> delta
                                                            }
                                                        swipeOffsetX = (swipeOffsetX + resisted).coerceIn(-stridePx, stridePx)
                                                    },
                                                onDragStarted = {
                                                    dragging = true
                                                    settleJob?.cancel()
                                                },
                                                onDragStopped = { velocity ->
                                                    dragging = false
                                                    when (swipeAction(swipeOffsetX, velocity, coverWidthPx, canGoNext, canGoPrevious)) {
                                                        SwipeAction.CommitNext -> {
                                                            commitSwipe(1)
                                                        }

                                                        SwipeAction.CommitPrevious -> {
                                                            commitSwipe(-1)
                                                        }

                                                        SwipeAction.Next -> {
                                                            frozenStrip = null
                                                            onNext()
                                                            animateSwipe(0f)
                                                        }

                                                        SwipeAction.Previous -> {
                                                            frozenStrip = null
                                                            onSkipPrevious()
                                                            animateSwipe(0f)
                                                        }

                                                        SwipeAction.None -> {
                                                            animateSwipe(0f)
                                                        }
                                                    }
                                                },
                                            ).clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = null,
                                                enabled = lyrics != null || onAlbumClick != null,
                                                onClickLabel =
                                                    stringResource(
                                                        if (lyrics != null) R.string.controls_lyrics else R.string.open_album,
                                                    ),
                                            ) {
                                                if (lyrics != null) onToggleLyrics() else onAlbumClick?.invoke()
                                            }.testTag(NOW_PLAYING_COVER_TAG),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    strip.forEachIndexed { index, slot ->
                                        if (slot != null && (index == 1 || coverWidthPx > 0f)) {
                                            CoverArt(
                                                ref = slot.ref,
                                                name = slot.name,
                                                thumbnailRef = slot.thumbnailRef,
                                                showPlaceholder = slot.ref == null,
                                                square = false,
                                                elevation = 3.dp,
                                                modifier =
                                                    Modifier
                                                        .fillMaxSize()
                                                        .graphicsLayer {
                                                            translationX = (index - 1) * stridePx + swipeOffsetX
                                                        }.then(
                                                            when (index) {
                                                                0 -> Modifier.testTag(NOW_PLAYING_PREVIOUS_TAG)
                                                                2 -> Modifier.testTag(NOW_PLAYING_NEXT_TAG)
                                                                else -> Modifier
                                                            },
                                                        ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        val density = LocalDensity.current
                        val titleHeight =
                            with(density) {
                                MaterialTheme.typography.headlineSmall.lineHeight
                                    .toDp()
                            }
                        val subtitleHeight =
                            with(density) {
                                MaterialTheme.typography.bodyMedium.lineHeight
                                    .toDp()
                            }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(top = 12.dp)
                                    .height(titleHeight + 6.dp + subtitleHeight),
                        ) {
                            Column(
                                horizontalAlignment = Alignment.Start,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier =
                                    Modifier
                                        .weight(1f)
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                            enabled = onArtistClick != null,
                                            onClickLabel = stringResource(R.string.open_artist),
                                        ) { onArtistClick?.invoke() },
                            ) {
                                Box(Modifier.height(titleHeight), contentAlignment = Alignment.CenterStart) {
                                    Text(
                                        text = state.item?.title.orEmpty(),
                                        style = titleStyle,
                                        maxLines = 1,
                                        modifier = Modifier.basicMarquee(),
                                    )
                                }
                                Box(Modifier.height(subtitleHeight), contentAlignment = Alignment.CenterStart) {
                                    Text(
                                        text =
                                            state.item
                                                ?.let { artistSubtitle(it.artist, it.artists) }
                                                .orEmpty(),
                                        style = subtitleStyle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        modifier = Modifier.basicMarquee(),
                                    )
                                }
                            }
                            IconButton(onClick = { onToggleStar?.invoke() }, enabled = onToggleStar != null) {
                                Icon(
                                    imageVector = if (starred) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                                    contentDescription = stringResource(if (starred) R.string.actions_unstar else R.string.actions_star),
                                    tint =
                                        if (starred) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    modifier = Modifier.size(32.dp),
                                )
                            }
                        }
                        var sliderDragging by remember { mutableStateOf(false) }
                        var dragPosition by remember { mutableFloatStateOf(0f) }
                        Slider(
                            value = if (sliderDragging) dragPosition else positionMs.toFloat(),
                            onValueChange = {
                                sliderDragging = true
                                dragPosition = it
                            },
                            onValueChangeFinished = {
                                onSeek(dragPosition.toLong())
                                sliderDragging = false
                            },
                            valueRange = 0f..state.durationMs.toFloat().coerceAtLeast(1f),
                            enabled = state.durationMs > 0,
                            modifier = Modifier.padding(top = 20.dp),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(formatTime(positionMs), style = MaterialTheme.typography.bodySmall)
                            Text(formatTime(state.durationMs), style = MaterialTheme.typography.bodySmall)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = onRepeat, modifier = Modifier.size(48.dp)) {
                                Icon(
                                    imageVector =
                                        when (state.repeat) {
                                            RepeatMode.Off -> Icons.Rounded.Repeat
                                            RepeatMode.All -> Icons.Rounded.RepeatOn
                                            RepeatMode.One -> Icons.Rounded.RepeatOneOn
                                        },
                                    contentDescription =
                                        stringResource(
                                            when (state.repeat) {
                                                RepeatMode.Off -> R.string.repeat_off
                                                RepeatMode.All -> R.string.repeat_all
                                                RepeatMode.One -> R.string.repeat_one
                                            },
                                        ),
                                    tint =
                                        if (state.repeat == RepeatMode.Off) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            MaterialTheme.colorScheme.onBackground
                                        },
                                    modifier = Modifier.size(30.dp),
                                )
                            }
                            IconButton(onClick = onPrevious, modifier = Modifier.size(72.dp)) {
                                Icon(
                                    imageVector = Icons.Rounded.SkipPrevious,
                                    contentDescription = stringResource(R.string.controls_previous),
                                    modifier = Modifier.size(60.dp),
                                )
                            }
                            IconButton(onClick = onPlayPause, modifier = Modifier.size(playButtonSize)) {
                                if (state.isBuffering && state.isPlaying) {
                                    Box(
                                        modifier =
                                            Modifier
                                                .size(playCircleDiameter)
                                                .background(MaterialTheme.colorScheme.onBackground, CircleShape),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        CircularProgressIndicator(
                                            color = MaterialTheme.colorScheme.background,
                                            strokeWidth = 4.dp,
                                            modifier = Modifier.size(playCircleDiameter * 0.65f),
                                        )
                                    }
                                } else {
                                    Icon(
                                        imageVector = if (state.isPlaying) Icons.Rounded.PauseCircle else Icons.Rounded.PlayCircle,
                                        contentDescription =
                                            if (state.isPlaying) {
                                                stringResource(
                                                    R.string.controls_pause,
                                                )
                                            } else {
                                                stringResource(R.string.controls_play)
                                            },
                                        modifier = Modifier.size(playButtonSize),
                                    )
                                }
                            }
                            IconButton(onClick = onNext, modifier = Modifier.size(72.dp)) {
                                Icon(
                                    imageVector = Icons.Rounded.SkipNext,
                                    contentDescription = stringResource(R.string.controls_next),
                                    modifier = Modifier.size(60.dp),
                                )
                            }
                            IconButton(onClick = onShuffle, modifier = Modifier.size(48.dp)) {
                                Icon(
                                    imageVector = if (state.shuffle) Icons.Rounded.ShuffleOn else Icons.Rounded.Shuffle,
                                    contentDescription = stringResource(R.string.controls_shuffle),
                                    tint =
                                        if (state.shuffle) {
                                            MaterialTheme.colorScheme.onBackground
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    modifier = Modifier.size(30.dp),
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 56.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            IconButton(onClick = onQueue, modifier = Modifier.size(40.dp)) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.QueueMusic,
                                    contentDescription = stringResource(R.string.controls_queue),
                                    modifier = Modifier.size(30.dp),
                                )
                            }
                            IconButton(onClick = onMore, modifier = Modifier.size(40.dp)) {
                                Icon(
                                    imageVector = Icons.Rounded.MoreHoriz,
                                    contentDescription = stringResource(R.string.controls_more),
                                    modifier = Modifier.size(30.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@StringRes
private fun QueueKind.label(): Int =
    when (this) {
        QueueKind.Album -> R.string.context_kind_album
        QueueKind.Playlist -> R.string.context_kind_playlist
        QueueKind.Song -> R.string.context_kind_song
        QueueKind.Artist -> R.string.context_kind_artist
        QueueKind.Genre -> R.string.context_kind_genre
        QueueKind.Downloaded -> R.string.context_kind_downloads
        QueueKind.Starred -> R.string.context_kind_starred
    }

private fun formatTime(milliseconds: Long): String {
    val totalSeconds = (milliseconds / 1000).coerceAtLeast(0)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}
