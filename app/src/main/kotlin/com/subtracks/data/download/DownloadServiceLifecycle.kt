package com.subtracks.data.download

import com.subtracks.data.model.SongDownload
import com.subtracks.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** What [DownloadServiceLifecycle] needs from the download queue. */
interface DownloadServiceHost {
    /** Called only by the service: transfers may run between this and [serviceStopped]. */
    fun serviceStarted()

    /** Called only by the service: no transfer may start until the next [serviceStarted]. */
    fun serviceStopped()

    /** Cancels in-flight transfers and returns their rows to the queue. */
    fun requeueActiveTransfers()

    suspend fun reconcile()

    /** Rows that keep the service alive; each collection starts with a fresh read. */
    fun activeDownloads(): Flow<List<SongDownload>>
}

/**
 * The download service's start and stop rules, apart from Android's `Service` so they can be
 * driven in tests. The service owns whether transfers may run: it reports [started] from every
 * `onStartCommand` and [destroyed] from `onDestroy`, and nothing else changes that state.
 */
class DownloadServiceLifecycle(
    private val scope: CoroutineScope,
    private val host: DownloadServiceHost,
    private val stop: (startId: Int) -> Boolean,
    private val show: (List<SongDownload>) -> Unit,
) {
    private val starts = MutableStateFlow<Int?>(null)
    private var collector: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    fun started(startId: Int) {
        host.serviceStarted()
        starts.value = startId
        if (collector?.isActive == true) return
        collector =
            scope.launch {
                retrying("service reconciliation") { host.reconcile() }
                retrying("service observation") {
                    starts
                        .filterNotNull()
                        .flatMapLatest { id -> host.activeDownloads().map { rows -> id to rows } }
                        .collect { (id, rows) ->
                            if (rows.isNotEmpty()) {
                                show(rows)
                            } else if (stop(id)) {
                                host.serviceStopped()
                                collector?.cancel()
                            }
                        }
                }
            }
    }

    fun timedOut() {
        collector?.cancel()
        host.serviceStopped()
        host.requeueActiveTransfers()
    }

    fun destroyed() {
        host.serviceStopped()
        collector?.cancel()
    }

    private suspend fun retrying(
        what: String,
        block: suspend () -> Unit,
    ) {
        while (true) {
            try {
                block()
                return
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                Log.w("download", "$what failed; retrying", failure)
                delay(RETRY_MS)
            }
        }
    }

    private companion object {
        const val RETRY_MS = 1_000L
    }
}
