package com.subtracks.ui.playback

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.TEST_TIMEOUT_MS
import com.subtracks.awaitUntil
import com.subtracks.cancelAndJoinBlocking
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.db.createTestDatabase
import com.subtracks.data.download.ArtworkStore
import com.subtracks.data.download.FakeDownloadEngine
import com.subtracks.data.model.AlbumSongItem
import com.subtracks.data.model.DownloadStatus
import com.subtracks.data.model.QueueKind
import com.subtracks.data.model.QueueOrigin
import com.subtracks.data.model.Song
import com.subtracks.data.model.SongDownload
import com.subtracks.data.model.Source
import com.subtracks.data.prefs.fakeUserPreferences
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.repo.replace
import com.subtracks.data.repo.setShuffle
import com.subtracks.playback.FakePlayerConnection
import com.subtracks.playback.FakePlayerHandle
import com.subtracks.playback.PlaybackController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class QueueViewModelTest {
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    private lateinit var db: SubtracksDatabase
    private lateinit var sources: SourceRepository
    private lateinit var queues: QueueRepository
    private lateinit var downloads: DownloadRepository
    private lateinit var downloadsDir: File
    private lateinit var controller: PlaybackController
    private lateinit var viewModel: QueueViewModel
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = createTestDatabase()
        sources =
            SourceRepository(db, OkHttpClient(), fakeUserPreferences(), ArtworkStore(File(context.cacheDir, "art")), scope = repoScope)
        queues = QueueRepository(db)
        val artwork = ArtworkStore(File(context.cacheDir, "art"))
        downloadsDir = File(context.cacheDir, "downloads-${System.nanoTime()}")
        downloads =
            DownloadRepository(
                db,
                sources,
                FakeDownloadEngine(),
                downloadsDir,
                artworkStore = artwork,
                artworkFetcher = { ByteArray(0) },
                queueRepository = queues,
                scope = repoScope,
            ).also { it.start() }
        controller =
            PlaybackController(
                sources,
                queues,
                FakePlayerConnection(FakePlayerHandle()),
                downloads,
                fakeUserPreferences(),
                scope = controllerScope,
            )
        viewModel = QueueViewModel(queues, controller, sources, downloads)
    }

    @After
    fun tearDown() {
        runBlocking { viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        cancelAndJoinBlocking(controllerScope, repoScope)
        db.close()
        Dispatchers.resetMain()
        dispatcher.close()
    }

    @Test
    fun openingLoadsAWindowAtTheCursorAndExtendingGrowsIt() {
        runBlocking { seedSongs(200) }
        controller.playAlbum(1, "al1", 100)
        await { controller.state.value.position == 100L }

        viewModel.open()
        await { viewModel.ready }

        assertEquals((70L..129L).toList(), rowsSnapshot().map { it.position })
        assertEquals(30, viewModel.initialIndex)

        viewModel.loadNewer()
        await { rowsSnapshot().lastOrNull()?.position == 189L }
        assertEquals((70L..189L).toList(), rowsSnapshot().map { it.position })

        viewModel.loadOlder()
        await { rowsSnapshot().firstOrNull()?.position == 10L }
        assertEquals((10L..189L).toList(), rowsSnapshot().map { it.position })
    }

    @Test
    fun thePlayingHighlightNeedsBothPositionAndSong() {
        val playing = row(5)

        assertTrue(playing.isPlaying(5L, "s5"))
        assertFalse("position lagged while the list reconciled", playing.isPlaying(6L, "s5"))
        assertFalse("duplicate song elsewhere in the queue", playing.isPlaying(5L, "s6"))
        assertFalse(playing.isPlaying(null, "s5"))
    }

    @Test
    fun openingAShuffledQueueStartsAtTheTop() {
        runBlocking { seedSongs(20) }
        runBlocking {
            queues.replace(listOf(queues.albumEntry(1, "al1")))
            queues.setShuffle(12345L)
            queues.setCursor(0)
        }
        controller.connect()
        await { controller.state.value.item != null && controller.state.value.shuffle }

        viewModel.open()
        await { viewModel.ready }

        assertEquals(0, viewModel.initialIndex)
        assertEquals(0L, rowsSnapshot().first().position)
        assertTrue(
            rowsSnapshot().first().isPlaying(
                0L,
                controller.state.value.item
                    ?.id,
            ),
        )
    }

    @Test
    fun removingWhileShuffledIsRejectedWithoutChangingTheRows() {
        runBlocking { seedSongs(20) }
        runBlocking {
            queues.replace(listOf(queues.albumEntry(1, "al1")))
            queues.setShuffle(12345L)
            queues.setCursor(0)
        }
        controller.connect()
        await { controller.state.value.item != null && controller.state.value.shuffle }
        viewModel.open()
        await { viewModel.ready }

        val before = runBlocking { queues.snapshot() }
        val currentPosition = controller.state.value.position!!
        val removePosition = (0 until before.size).first { it != currentPosition }
        val beforeIds = rowsSnapshot().map { it.song.song.id }

        val completion = CompletableDeferred<Boolean>()
        viewModel.remove(removePosition, completion::complete)
        assertFalse(awaitCompletion(completion))

        assertEquals(before.contextSize, runBlocking { queues.snapshot() }.contextSize)
        assertEquals(beforeIds, rowsSnapshot().map { it.song.song.id })
    }

    @Test
    fun openingAtTheEndLoadsAWindowAndExtendsOlder() {
        runBlocking { seedSongs(200) }
        controller.playAlbum(1, "al1", 199)
        await { controller.state.value.position == 199L }

        viewModel.open()
        await { viewModel.ready }

        assertEquals((169L..199L).toList(), rowsSnapshot().map { it.position })
        assertEquals(30, viewModel.initialIndex)

        viewModel.loadOlder()
        await { rowsSnapshot().firstOrNull()?.position == 109L }
        assertEquals((109L..199L).toList(), rowsSnapshot().map { it.position })
    }

    @Test
    fun dropTargetUsesStablePositionsAcrossDirectionChanges() {
        assertEquals(1L, dropTarget(listOf(row(1), row(0), row(2), row(3)), index = 1, from = 0))
        assertEquals(3L, dropTarget(listOf(row(1), row(2), row(3), row(0)), index = 3, from = 0))
        assertEquals(1L, dropTarget(listOf(row(0), row(3), row(1), row(2)), index = 1, from = 3))
    }

    @Test
    fun reopeningReusesRowIdentitySoComposeDoesNotCrossFadeTwoLists() {
        runBlocking { seedSongs(200) }
        controller.playAlbum(1, "al1", 100)
        await { controller.state.value.position == 100L }

        viewModel.open()
        await { viewModel.ready }
        val firstIds = rowsSnapshot().map { it.id }
        val firstGeneration = viewModel.generation

        viewModel.open()
        await { viewModel.generation > firstGeneration }

        assertEquals(firstIds, rowsSnapshot().map { it.id })
    }

    @Test
    fun reorderingMovesTheRowLocally() {
        runBlocking { seedSongs(200) }
        controller.playAlbum(1, "al1", 100)
        await { controller.state.value.position == 100L }

        viewModel.open()
        await { viewModel.ready }

        runOnMain { viewModel.reorder(fromIndex = 0, toIndex = 2) }

        val positions = rowsSnapshot().map { it.position }
        assertEquals(listOf(71L, 72L, 70L), positions.take(3))
    }

    @Test
    fun scrollingNewerEvictsOlderRowsToBoundTheWindow() {
        runBlocking { seedSongs(400) }
        controller.playAlbum(1, "al1", 100)
        await { controller.state.value.position == 100L }

        viewModel.open()
        await { viewModel.ready }
        assertEquals((70L..129L).toList(), rowsSnapshot().map { it.position })

        extendToEnd()

        assertEquals(QUEUE_WINDOW_ROWS, rowsSnapshot().size)
        assertEquals((220L..399L).toList(), rowsSnapshot().map { it.position })
    }

    @Test
    fun scrollingOlderAfterEvictionDropsNewerRows() {
        runBlocking { seedSongs(400) }
        controller.playAlbum(1, "al1", 100)
        await { controller.state.value.position == 100L }

        viewModel.open()
        await { viewModel.ready }
        extendToEnd()

        viewModel.loadOlder()
        awaitWindow(first = 160, last = 339)

        assertEquals(QUEUE_WINDOW_ROWS, rowsSnapshot().size)
    }

    @Test
    fun movingARowAfterEvictionKeepsPositionsContiguous() {
        runBlocking { seedSongs(400) }
        controller.playAlbum(1, "al1", 100)
        await { controller.state.value.position == 100L }

        viewModel.open()
        await { viewModel.ready }
        extendToEnd()

        val movedSongId =
            rowsSnapshot()[10]
                .song.song.id
        val from = rowsSnapshot()[10].position
        val to = rowsSnapshot()[13].position
        runOnMain { viewModel.reorder(10, 13) }
        val completion = CompletableDeferred<Boolean>()
        viewModel.move(from, to, onComplete = completion::complete)
        assertTrue(awaitCompletion(completion))
        await {
            rowsSnapshot().size == QUEUE_WINDOW_ROWS &&
                rowsSnapshot().getOrNull(13)?.position == 233L
        }

        assertEquals(
            movedSongId,
            rowsSnapshot()[13]
                .song.song.id,
        )
        assertEquals((220L..399L).toList(), rowsSnapshot().map { it.position })
    }

    @Test
    fun movingTheTopRowDownRenumbersFromTheWindowStart() {
        runBlocking { seedSongs(400) }
        controller.playAlbum(1, "al1", 100)
        await { controller.state.value.position == 100L }

        viewModel.open()
        await { viewModel.ready }
        extendToEnd()
        assertEquals((220L..399L).toList(), rowsSnapshot().map { it.position })

        val from = rowsSnapshot().first().position
        runOnMain { viewModel.reorder(0, 5) }
        val to = dropTarget(rowsSnapshot(), index = 5, from = from)
        viewModel.move(from, to)
        await {
            rowsSnapshot().firstOrNull()?.position == 220L &&
                rowsSnapshot().lastOrNull()?.position == 399L
        }

        assertEquals((220L..399L).toList(), rowsSnapshot().map { it.position })
    }

    @Test
    fun ignoringASecondMoveWhileTheFirstIsStillCommitting() {
        runBlocking { seedSongs(10) }
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.position == 0L }

        viewModel.open()
        await { viewModel.ready }
        val before = rowsSnapshot().map { it.song.song.id }
        val from = rowsSnapshot().first().position

        runOnMain {
            assertTrue(viewModel.move(from, from + 3))
            assertFalse(viewModel.move(from, from + 1))
        }

        val expected = before.toMutableList().also { it.add(3, it.removeAt(0)) }
        await { rowsSnapshot().map { it.song.song.id } == expected }
        assertEquals(expected, rowsSnapshot().map { it.song.song.id })
    }

    @Test
    fun dropMoveTakesTheDraggedRowsCurrentPosition() {
        val rows =
            listOf(
                row(10).copy(id = 2L),
                row(11).copy(id = 3L),
                row(9).copy(id = 1L),
            )

        val move = rows.dropMoveFor(1L)!!

        assertEquals(9L, move.from)
        assertEquals(11L, move.to)
    }

    @Test
    fun removingATrackUnderTheBlockReloadsRows() {
        runBlocking { seedSongs(10) }
        runBlocking {
            db.libraryDao().upsertSongs(
                listOf(Song(1, "x1", "al2", "ar1", "X", "Other Album", "Artist", 100, 1, 1, null, null)),
            )
        }
        controller.playAlbum(1, "al1", 2)
        await { controller.state.value.position == 2L }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        viewModel.open()
        await { viewModel.ready }

        val completion = CompletableDeferred<Boolean>()
        viewModel.remove(2, completion::complete)
        assertTrue(awaitCompletion(completion))
        await {
            val positions = rowsSnapshot().map { it.position }
            positions.isNotEmpty() && positions == (positions.first()..positions.last()).toList()
        }

        val snapshot = runBlocking { queues.snapshot() }
        val rows = rowsSnapshot()
        val expected =
            runBlocking {
                (rows.first().position..rows.last().position).mapNotNull { queues.itemAt(snapshot, it)?.song?.id }
            }
        assertEquals(expected, rows.map { it.song.song.id })
    }

    @Test
    fun removeAndUndoKeepTheBoundedWindowConsistent() {
        runBlocking { seedSongs(400) }
        controller.playAlbum(1, "al1", 100)
        await { controller.state.value.position == 100L }

        viewModel.open()
        await { viewModel.ready }
        val removedSongId =
            rowsSnapshot()[30]
                .song.song.id

        val completion = CompletableDeferred<Boolean>()
        viewModel.remove(rowsSnapshot()[30].position, completion::complete)
        assertTrue(awaitCompletion(completion))
        await {
            rowsSnapshot().size == 60 &&
                rowsSnapshot().firstOrNull()?.position == 70L &&
                rowsSnapshot()
                    .getOrNull(30)
                    ?.song
                    ?.song
                    ?.id != removedSongId
        }
        assertEquals((70L..129L).toList(), rowsSnapshot().map { it.position })

        viewModel.undo()
        await {
            rowsSnapshot().size == 60 &&
                rowsSnapshot().firstOrNull()?.position == 70L &&
                rowsSnapshot()
                    .getOrNull(30)
                    ?.song
                    ?.song
                    ?.id == removedSongId
        }
        assertContiguous()
    }

    private fun assertContiguous() = assertTrue(isContiguous())

    @Test
    fun staleRowRemovalIsRejectedAfterControllerReconciliation() {
        runBlocking { seedSongs(3) }
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.position == 0L }
        viewModel.open()
        await { viewModel.ready }
        resetAlbumWith("s0", 0)
        assertEquals("s2", rowsSnapshot()[1].song.song.id)

        val completion = CompletableDeferred<Boolean>()
        viewModel.remove(1, completion::complete)
        assertFalse(awaitCompletion(completion))

        assertEquals(listOf("s0", "s1", "s2", "s3"), resolvedQueueIds())
        assertEquals(listOf("s0", "s1", "s2"), rowsSnapshot().map { it.song.song.id })
    }

    @Test
    fun removalWaitingForReconciliationKeepsTheCapturedRow() {
        runBlocking { seedSongs(3) }
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.position == 0L }
        viewModel.open()
        await { viewModel.ready }
        resetAlbumWith("s0", 0)
        val selected = rowsSnapshot()[1]
        assertEquals("s2", selected.song.song.id)

        val completion = CompletableDeferred<Boolean>()
        runOnMain {
            viewModel.reconcile()
            viewModel.remove(selected.position, completion::complete)
        }
        assertFalse(awaitCompletion(completion))

        assertEquals(listOf("s0", "s1", "s2", "s3"), resolvedQueueIds())
        assertEquals(listOf("s0", "s1", "s2"), rowsSnapshot().map { it.song.song.id })
    }

    @Test
    fun rejectedSparseTailMoveRestoresTheVisibleOrder() {
        openReconciledSparseOfflineQueue()
        val canonical = resolvedQueueIds()
        val before = rowsSnapshot()
        val dragged = before[1]

        val completion = CompletableDeferred<Boolean>()
        runOnMain {
            viewModel.reorder(1, 2)
            val move = viewModel.rows.dropMoveFor(dragged.id)!!
            assertTrue(viewModel.move(move.from, move.to, move.resetVersion, completion::complete))
        }
        assertFalse(awaitCompletion(completion))

        assertEquals(canonical, resolvedQueueIds())
        assertEquals(before.map { it.id }, rowsSnapshot().map { it.id })
        assertEquals(before.map { it.position }, rowsSnapshot().map { it.position })
    }

    @Test
    fun windowLoadingWaitsForRejectedMoveRollback() {
        openReconciledSparseOfflineQueue()
        markDownloaded(1, "s0")
        val canonical = resolvedQueueIds()
        val before = rowsSnapshot()
        val dragged = before[1]
        val paused = pauseQueueMutation()
        val completion = CompletableDeferred<Boolean>()
        try {
            runOnMainSuspending {
                viewModel.reorder(1, 2)
                val move = viewModel.rows.dropMoveFor(dragged.id)!!
                assertTrue(viewModel.move(move.from, move.to, move.resetVersion, completion::complete))
                yield()
                viewModel.loadOlder()
                yield()
            }
        } finally {
            resumeQueueMutation(paused)
        }

        assertFalse(awaitCompletion(completion))
        assertEquals(canonical, resolvedQueueIds())
        assertEquals(listOf("s0", "s1", "s801", "s901"), rowsSnapshot().map { it.song.song.id })
        assertEquals(listOf(0L, 1L, 800L, 900L), rowsSnapshot().map { it.position })
    }

    @Test
    fun rejectedSparseTailRemovalRestoresTheVisibleOrder() {
        openReconciledSparseOfflineQueue()
        val canonical = resolvedQueueIds()
        val before = rowsSnapshot()

        val completion = CompletableDeferred<Boolean>()
        viewModel.remove(before[1].position, completion::complete)
        assertFalse(awaitCompletion(completion))

        assertEquals(canonical, resolvedQueueIds())
        assertEquals(before.map { it.id }, rowsSnapshot().map { it.id })
        assertEquals(before.map { it.position }, rowsSnapshot().map { it.position })
    }

    @Test
    fun reconciliationRemovesADeletedHeadRowFromSparseOfflineRows() {
        openSparseOfflineQueue()
        val point = runBlocking { queues.captureResetPoint() }
        runBlocking {
            db.libraryDao().deleteSongs(1, listOf("s1"))
            queues.resetChangedOrigins(setOf(QueueOrigin(QueueKind.Album, 1, "al1")), point)
        }

        viewModel.reconcile()

        await { rowsSnapshot().map { it.song.song.id } == listOf("s801", "s901") }
        assertEquals(listOf(800L, 900L), rowsSnapshot().map { it.position })
    }

    @Test
    fun staleRowMoveIsRejectedAfterControllerReconciliation() {
        runBlocking { seedSongs(3) }
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.position == 0L }
        viewModel.open()
        await { viewModel.ready }
        resetAlbumWith("s0", 0)
        assertEquals("s2", rowsSnapshot()[1].song.song.id)

        val completion = CompletableDeferred<Boolean>()
        assertTrue(viewModel.move(1, 2, onComplete = completion::complete))
        assertFalse(awaitCompletion(completion))

        assertEquals(listOf("s0", "s1", "s2", "s3"), resolvedQueueIds())
    }

    @Test
    fun moveWaitingForQueuedResetDoesNotReportTheResetAsApplied() {
        runBlocking { seedSongs(3) }
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.position == 0L }
        viewModel.open()
        await { viewModel.ready }
        val point = prepareAlbumReset("s0", 0)
        val paused = pauseQueueMutation()
        val reset =
            repoScope.launch(start = CoroutineStart.UNDISPATCHED) {
                queues.resetChangedOrigins(setOf(QueueOrigin(QueueKind.Album, 1, "al1")), point)
            }
        val completion = CompletableDeferred<Boolean>()
        try {
            runOnMainSuspending {
                viewModel.reorder(1, 2)
                assertTrue(viewModel.move(1, 2, onComplete = completion::complete))
                yield()
            }
        } finally {
            resumeQueueMutation(paused)
        }

        assertFalse(awaitCompletion(completion))
        runBlocking { withTimeout(TEST_TIMEOUT_MS) { reset.join() } }
        assertEquals(listOf("s0", "s1", "s2", "s3"), resolvedQueueIds())
    }

    @Test
    fun removalWaitingForQueuedResetDoesNotReportTheResetAsApplied() {
        runBlocking { seedSongs(3) }
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.position == 0L }
        viewModel.open()
        await { viewModel.ready }
        val point = prepareAlbumReset("s0", 0)
        val paused = pauseQueueMutation()
        val reset =
            repoScope.launch(start = CoroutineStart.UNDISPATCHED) {
                queues.resetChangedOrigins(setOf(QueueOrigin(QueueKind.Album, 1, "al1")), point)
            }
        val completion = CompletableDeferred<Boolean>()
        try {
            runOnMainSuspending {
                viewModel.remove(2, completion::complete)
                yield()
            }
        } finally {
            resumeQueueMutation(paused)
        }

        assertFalse(awaitCompletion(completion))
        runBlocking { withTimeout(TEST_TIMEOUT_MS) { reset.join() } }
        assertEquals(listOf("s0", "s1", "s2", "s3"), resolvedQueueIds())
    }

    @Test
    fun rejectedTwoCallbackSparseTailDragRestoresTheDragBaseline() {
        openReconciledSparseOfflineQueue(includeFarTail = true)
        val canonical = resolvedQueueIds()
        val before = rowsSnapshot()
        val dragged = before[1]
        val completion = CompletableDeferred<Boolean>()
        runOnMain {
            viewModel.reorder(1, 2)
            viewModel.reorder(2, 3)
            val move = viewModel.rows.dropMoveFor(dragged.id)!!
            assertTrue(viewModel.move(move.from, move.to, move.resetVersion, completion::complete))
        }

        assertFalse(awaitCompletion(completion))
        assertEquals(canonical, resolvedQueueIds())
        assertEquals(before.map { it.id }, rowsSnapshot().map { it.id })
        assertEquals(before.map { it.position }, rowsSnapshot().map { it.position })
    }

    @Test
    fun rejectedMixedGenerationCrossingRestoresTheWholeDrag() {
        runOnMain {
            viewModel.rows += row(0)
            viewModel.rows += row(1)
            viewModel.rows += row(2)
        }
        val before = rowsSnapshot()
        val dragged = before[0]
        val completion = CompletableDeferred<Boolean>()
        runOnMain {
            viewModel.reorder(0, 1)
            viewModel.rows[2] = viewModel.rows[2].copy(resetVersion = 1)
            viewModel.reorder(1, 2)
            val move = viewModel.rows.dropMoveFor(dragged.id)!!
            assertFalse(viewModel.move(move.from, move.to, move.resetVersion, completion::complete))
        }

        assertFalse(awaitCompletion(completion))
        assertEquals(before.map { it.id }, rowsSnapshot().map { it.id })
        assertEquals(before.map { it.position }, rowsSnapshot().map { it.position })
    }

    @Test
    fun secondOptimisticDragRejectedWhileMovePendingRollsBack() {
        openSparseOfflineQueue()
        val before = rowsSnapshot()
        val visibleIds = before.map { it.song.song.id }.toSet()
        val expectedFirst = before.toMutableList().also { it.add(1, it.removeAt(0)) }.map { it.song.song.id }
        val expectedSecond =
            before
                .toMutableList()
                .also { it.add(1, it.removeAt(0)) }
                .also { it.add(1, it.removeAt(2)) }
                .map { it.song.song.id }
        val paused = pauseQueueMutation()
        val firstCompletion = CompletableDeferred<Boolean>()
        val secondCompletion = CompletableDeferred<Boolean>()
        try {
            runOnMainSuspending {
                viewModel.reorder(0, 1)
                val firstMove = viewModel.rows.dropMoveFor(before[0].id)!!
                assertTrue(viewModel.move(firstMove.from, firstMove.to, firstMove.resetVersion, firstCompletion::complete))
                yield()
                viewModel.reorder(2, 1)
                assertEquals(expectedSecond, viewModel.rows.map { it.song.song.id })
                val secondMove = viewModel.rows.dropMoveFor(before[2].id)!!
                assertFalse(viewModel.move(secondMove.from, secondMove.to, secondMove.resetVersion, secondCompletion::complete))
            }
        } finally {
            resumeQueueMutation(paused)
        }

        assertTrue(awaitCompletion(firstCompletion))
        assertFalse(awaitCompletion(secondCompletion))
        assertEquals(expectedFirst, rowsSnapshot().map { it.song.song.id })
        assertEquals(expectedFirst, resolvedQueueIds().filter { it in visibleIds })
    }

    @Test
    fun removalAfterInterleavedReorderRemovesTheCapturedRow() {
        openSparseOfflineQueue()
        val before = rowsSnapshot()
        val paused = pauseQueueMutation()
        val completion = CompletableDeferred<Boolean>()
        try {
            runOnMainSuspending {
                viewModel.remove(before[2].position, completion::complete)
                yield()
                viewModel.reorder(0, 2)
            }
            assertEquals(listOf("s801", "s901", "s1"), rowsSnapshot().map { it.song.song.id })
        } finally {
            resumeQueueMutation(paused)
        }

        assertTrue(awaitCompletion(completion))
        assertEquals(listOf("s1", "s801"), rowsSnapshot().map { it.song.song.id })
        assertEquals(listOf("s1", "s801"), resolvedQueueIds().filter { it in setOf("s1", "s801", "s901") })
    }

    @Test
    fun removalQueuedBehindMoveDoesNotUseItsOldPosition() {
        runBlocking { seedSongs(3) }
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.position == 0L }
        viewModel.open()
        await { viewModel.ready }
        val before = rowsSnapshot()
        val paused = pauseQueueMutation()
        val moveCompletion = CompletableDeferred<Boolean>()
        val removalCompletion = CompletableDeferred<Boolean>()
        try {
            runOnMainSuspending {
                assertTrue(
                    viewModel.move(
                        before[0].position,
                        before[2].position,
                        before[0].resetVersion,
                        moveCompletion::complete,
                    ),
                )
                yield()
                assertEquals(
                    "s2",
                    viewModel.rows[1]
                        .song.song.id,
                )
                viewModel.remove(before[1].position, removalCompletion::complete)
                yield()
            }
        } finally {
            resumeQueueMutation(paused)
        }

        assertTrue(awaitCompletion(moveCompletion))
        assertFalse(awaitCompletion(removalCompletion))
        assertEquals(listOf("s2", "s3", "s1"), resolvedQueueIds())
        assertEquals(listOf("s2", "s3", "s1"), rowsSnapshot().map { it.song.song.id })
        assertEquals(listOf(0L, 1L, 2L), rowsSnapshot().map { it.position })
    }

    @Test
    fun moveQueuedBehindRemovalRejectsItsInvalidatedPositions() {
        runBlocking { seedSongs(4) }
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.position == 0L }
        viewModel.open()
        await { viewModel.ready }
        val before = rowsSnapshot()
        val paused = pauseQueueMutation()
        val removalCompletion = CompletableDeferred<Boolean>()
        val moveCompletion = CompletableDeferred<Boolean>()
        try {
            runOnMainSuspending {
                viewModel.remove(before[0].position, removalCompletion::complete)
                yield()
                assertTrue(
                    viewModel.move(
                        before[1].position,
                        before[2].position,
                        before[1].resetVersion,
                        moveCompletion::complete,
                    ),
                )
                yield()
            }
        } finally {
            resumeQueueMutation(paused)
        }

        assertTrue(awaitCompletion(removalCompletion))
        assertFalse(awaitCompletion(moveCompletion))
        assertEquals(listOf("s2", "s3", "s4"), resolvedQueueIds())
        assertEquals(listOf("s2", "s3", "s4"), rowsSnapshot().map { it.song.song.id })
        assertEquals(listOf(0L, 1L, 2L), rowsSnapshot().map { it.position })
    }

    @Test
    fun moveRejectsRowsFromDifferentResetGenerations() {
        runOnMain {
            viewModel.rows += row(0).copy(resetVersion = 0)
            viewModel.rows += row(1).copy(resetVersion = 1)
        }

        viewModel.reorder(0, 1)
        val completion = CompletableDeferred<Boolean>()
        assertFalse(viewModel.move(0, 1, onComplete = completion::complete))
        assertFalse(awaitCompletion(completion))
        assertEquals(listOf(0L, 1L), rowsSnapshot().map { it.position })
    }

    @Test
    fun sparseOfflineDropUsesTheAdjacentRowsGeneration() {
        runOnMain {
            viewModel.rows += row(1)
            viewModel.rows += row(3)
            viewModel.rows += row(5)
        }
        val draggedId = rowsSnapshot()[0].id
        runOnMain {
            viewModel.reorder(0, 1)
            viewModel.rows[2] = viewModel.rows[2].copy(resetVersion = 1)
        }
        val move = rowsSnapshot().dropMoveFor(draggedId)!!

        assertEquals(4L, move.to)
        assertEquals(1L, move.resetVersion)
        val completion = CompletableDeferred<Boolean>()
        assertFalse(viewModel.move(move.from, move.to, move.resetVersion, completion::complete))
        assertFalse(awaitCompletion(completion))
        assertEquals(listOf(1L, 3L, 5L), rowsSnapshot().map { it.position })
    }

    @Test
    fun staleRowPlayIsRejectedAfterControllerReconciliation() {
        runBlocking { seedSongs(3) }
        controller.playAlbum(1, "al1", 2)
        await { controller.state.value.position == 2L }
        viewModel.open()
        await { viewModel.ready }
        resetAlbumWith("s0", 0)
        assertEquals("s2", rowsSnapshot()[1].song.song.id)
        assertEquals(3L, controller.state.value.position)

        viewModel.play(1)
        Thread.sleep(200)

        assertEquals(
            "s3",
            controller.state.value.item
                ?.id,
        )
        assertEquals(3L, controller.state.value.position)
    }

    private fun openSparseOfflineQueue(includeFarTail: Boolean = false) {
        runBlocking { seedSongs(if (includeFarTail) 1001 else 901) }
        markDownloaded(1, "s1")
        markDownloaded(1, "s801")
        markDownloaded(1, "s901")
        if (includeFarTail) markDownloaded(1, "s1001")
        setOffline()
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        viewModel.open()
        await { viewModel.ready }
        viewModel.loadNewer()
        val expected = if (includeFarTail) listOf(0L, 800L, 900L, 1000L) else listOf(0L, 800L, 900L)
        await { rowsSnapshot().map { it.position } == expected }
    }

    private fun openReconciledSparseOfflineQueue(includeFarTail: Boolean = false) {
        openSparseOfflineQueue(includeFarTail)
        resetAlbumWith("s0", 0)
        viewModel.reconcile()
        await { rowsSnapshot().firstOrNull()?.resetVersion == 1L }
        val expected = if (includeFarTail) listOf(1L, 800L, 900L, 1000L) else listOf(1L, 800L, 900L)
        assertEquals(expected, rowsSnapshot().map { it.position })
    }

    private fun resetAlbumWith(
        songId: String,
        track: Long,
    ) {
        val layout = controller.state.value.layout
        val point = prepareAlbumReset(songId, track)
        runBlocking { queues.resetChangedOrigins(setOf(QueueOrigin(QueueKind.Album, 1, "al1")), point) }
        await { controller.state.value.layout > layout }
    }

    private fun prepareAlbumReset(
        songId: String,
        track: Long,
    ) = runBlocking {
        val point = queues.captureResetPoint()
        db.libraryDao().upsertSongs(
            listOf(
                Song(
                    sourceId = 1,
                    id = songId,
                    albumId = "al1",
                    artistId = "ar1",
                    title = "Song $songId",
                    album = "Album",
                    artist = "Artist",
                    duration = 100,
                    track = track,
                    disc = 1,
                    starred = null,
                    genre = null,
                ),
            ),
        )
        point
    }

    private fun resolvedQueueIds(): List<String> =
        runBlocking {
            val snapshot = queues.snapshot()
            queues.range(snapshot, 0, snapshot.size - 1).map { it.item.song.id }
        }

    private fun isContiguous(): Boolean {
        val positions = rowsSnapshot().map { it.position }
        return positions.isNotEmpty() && positions == (positions.first()..positions.last()).toList()
    }

    private fun awaitWindow(
        first: Long,
        last: Long,
    ) = await {
        rowsSnapshot().size == (last - first + 1).toInt() &&
            rowsSnapshot().firstOrNull()?.position == first &&
            rowsSnapshot().lastOrNull()?.position == last
    }

    private fun extendTo(
        position: Long,
        first: Long,
    ) {
        viewModel.loadNewer()
        awaitWindow(first = first, last = position)
    }

    private fun extendToEnd() {
        extendTo(189, first = 70)
        extendTo(249, first = 70)
        extendTo(309, first = 130)
        extendTo(369, first = 190)
        extendTo(399, first = 220)
    }

    @Test
    fun offlineHidesRowsThatAreNotDownloaded() {
        runBlocking { seedSongs(6) }
        markDownloaded(1, "s2")
        markDownloaded(1, "s4")
        setOffline()
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        viewModel.open()
        await { viewModel.ready }

        assertEquals(listOf("s2", "s4"), rowsSnapshot().map { it.song.song.id })
    }

    private fun markDownloaded(
        sourceId: Long,
        songId: String,
    ) {
        val file = File(downloadsDir, "$sourceId/$songId")
        awaitUntil("marking $songId downloaded") {
            runBlocking {
                db.downloadDao().upsert(SongDownload(sourceId, songId, DownloadStatus.Completed))
                file.parentFile?.mkdirs()
                file.writeBytes(byteArrayOf(1))
                downloads.reconcile()
                db.downloadDao().find(sourceId, songId)?.status == DownloadStatus.Completed && file.exists()
            }
        }
        await { downloads.localUri(songId) != null }
    }

    private fun setOffline() {
        runBlocking {
            sources.setOfflineMode(true)
            withTimeout(TEST_TIMEOUT_MS) { sources.offline.first { it } }
        }
    }

    private fun row(position: Int) =
        QueueRow(
            position.toLong(),
            position.toLong(),
            AlbumSongItem(
                song =
                    Song(
                        sourceId = 1,
                        id = "s$position",
                        albumId = "al1",
                        artistId = "ar1",
                        title = "Song $position",
                        album = "Album",
                        artist = "Artist",
                        duration = 100,
                        track = 1,
                        disc = 1,
                        starred = null,
                        genre = null,
                    ),
                coverArt = null,
            ),
        )

    private suspend fun seedSongs(count: Int) {
        db.sourcesDao().upsertSource(
            Source(id = 1, name = "test", address = "http://localhost", isActive = true, createdAt = 0),
        )
        db.libraryDao().upsertSongs(
            (1..count).map { track ->
                Song(
                    sourceId = 1,
                    id = "s$track",
                    albumId = "al1",
                    artistId = "ar1",
                    title = "Song $track",
                    album = "Album",
                    artist = "Artist",
                    duration = 100,
                    track = track.toLong(),
                    disc = 1,
                    starred = null,
                    genre = null,
                )
            },
        )
    }

    private fun pauseQueueMutation(): Pair<CountDownLatch, Job> {
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val locker =
            repoScope.launch {
                queues.withMutationLock {
                    locked.countDown()
                    release.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            }
        assertTrue(locked.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS))
        return release to locker
    }

    private fun resumeQueueMutation(paused: Pair<CountDownLatch, Job>) {
        paused.first.countDown()
        runBlocking { withTimeout(TEST_TIMEOUT_MS) { paused.second.join() } }
    }

    // `rows` is a snapshot list mutated on the main dispatcher, so read it there rather than from
    // the test thread (otherwise iterating it races the view model and throws or reads torn state).
    private fun rowsSnapshot(): List<QueueRow> = runBlocking { withContext(dispatcher) { viewModel.rows.toList() } }

    private fun runOnMain(block: () -> Unit) = runBlocking { withContext(dispatcher) { block() } }

    private fun runOnMainSuspending(block: suspend () -> Unit) = runBlocking { withContext(dispatcher) { block() } }

    private fun awaitCompletion(completion: CompletableDeferred<Boolean>): Boolean =
        runBlocking { withTimeout(TEST_TIMEOUT_MS) { completion.await() } }

    private fun await(predicate: () -> Boolean) = awaitUntil("waiting for the expected state", predicate)
}
