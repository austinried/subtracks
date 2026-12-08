package com.subtracks.data.download

import com.subtracks.data.model.DownloadStatus
import com.subtracks.data.model.SongDownload
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadServiceLifecycleTest {
    private val host = FakeHost()
    private val android = FakeAndroidService()
    private val shown = mutableListOf<List<SongDownload>>()

    @Test
    fun aStartWithWorkLetsTransfersRun() =
        test { lifecycle ->
            host.rows = listOf(row("s1"))

            android.start(lifecycle)

            assertTrue(host.running)
            assertEquals(1, host.reconciles)
            assertEquals(listOf(listOf(row("s1"))), shown)
        }

    @Test
    fun anEmptyQueueStopsTheServiceAndHoldsTransfers() =
        test { lifecycle ->
            host.rows = listOf(row("s1"))
            android.start(lifecycle)

            host.change(emptyList())

            assertTrue(android.stopped)
            assertFalse(host.running)
        }

    @Test
    fun aStopRefusedForAPendingStartIsRetriedByThatStart() =
        test { lifecycle ->
            host.rows = listOf(row("s1"))
            android.start(lifecycle)
            android.requestStart()

            host.change(emptyList())
            assertFalse(android.stopped)
            assertTrue(host.running)

            android.deliverPendingStart(lifecycle)

            assertTrue(android.stopped)
            assertFalse(host.running)
        }

    @Test
    fun aStartReadsTheQueueAfreshInsteadOfReusingAStaleEmptyList() =
        test { lifecycle ->
            host.rows = listOf(row("s1"))
            android.start(lifecycle)
            android.requestStart()
            host.change(emptyList())

            host.rows = listOf(row("s2"))
            android.deliverPendingStart(lifecycle)

            assertFalse(android.stopped)
            assertTrue(host.running)
            assertEquals(listOf(row("s2")), shown.last())
        }

    @Test
    fun aTimeoutHoldsTransfersBeforeRequeueingThem() =
        test { lifecycle ->
            host.rows = listOf(row("s1"))
            android.start(lifecycle)

            lifecycle.timedOut()

            assertEquals(listOf(false), host.runningAtRequeue)
        }

    @Test
    fun nothingIsShownOnceTheServiceIsStopping() =
        test { lifecycle ->
            host.rows = listOf(row("s1"))
            android.start(lifecycle)
            host.change(emptyList())
            val shownAtStop = shown.size

            host.change(listOf(row("s2")))

            assertEquals(shownAtStop, shown.size)
        }

    @Test
    fun nothingIsShownAfterATimeout() =
        test { lifecycle ->
            host.rows = listOf(row("s1"))
            android.start(lifecycle)
            lifecycle.timedOut()
            val shownAtTimeout = shown.size

            host.change(listOf(row("s1"), row("s2")))

            assertEquals(shownAtTimeout, shown.size)
        }

    @Test
    fun destructionHoldsTransfers() =
        test { lifecycle ->
            host.rows = listOf(row("s1"))
            android.start(lifecycle)

            lifecycle.destroyed()

            assertFalse(host.running)
        }

    private fun test(block: suspend TestScope.(DownloadServiceLifecycle) -> Unit) =
        runTest(UnconfinedTestDispatcher()) {
            block(DownloadServiceLifecycle(backgroundScope, host, android::stop) { shown += it })
        }

    private fun row(songId: String) = SongDownload(1, songId, DownloadStatus.Running, engineId = -1)

    /** Mirrors `Service.stopSelfResult`: a stop is refused while a newer start is pending. */
    private class FakeAndroidService {
        private var lastStartId = 0
        var stopped = false

        fun start(lifecycle: DownloadServiceLifecycle) {
            requestStart()
            deliverPendingStart(lifecycle)
        }

        fun requestStart() {
            lastStartId++
        }

        fun deliverPendingStart(lifecycle: DownloadServiceLifecycle) {
            lifecycle.started(lastStartId)
        }

        fun stop(startId: Int): Boolean {
            if (startId != lastStartId) return false
            stopped = true
            return true
        }
    }

    /** Mirrors a Room query flow: a fresh read on collection, and another on each invalidation. */
    private class FakeHost : DownloadServiceHost {
        private val invalidations = MutableSharedFlow<Unit>()
        var rows: List<SongDownload> = emptyList()
        var running = false
        var reconciles = 0
        val runningAtRequeue = mutableListOf<Boolean>()

        suspend fun change(newRows: List<SongDownload>) {
            rows = newRows
            invalidations.emit(Unit)
        }

        override fun serviceStarted() {
            running = true
        }

        override fun serviceStopped() {
            running = false
        }

        override fun requeueActiveTransfers() {
            runningAtRequeue += running
        }

        override suspend fun reconcile() {
            reconciles++
        }

        override fun activeDownloads(): Flow<List<SongDownload>> =
            flow {
                emit(rows)
                invalidations.collect { emit(rows) }
            }
    }
}
