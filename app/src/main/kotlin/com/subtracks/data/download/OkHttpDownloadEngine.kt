package com.subtracks.data.download

import android.content.Context
import android.os.PowerManager
import android.os.StatFs
import com.subtracks.data.model.DownloadError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class OkHttpDownloadEngine(
    http: OkHttpClient,
    private val downloadsDir: File,
    context: Context?,
    private val networkAllowed: StateFlow<Boolean> = MutableStateFlow(true),
    private val availableBytes: (File) -> Long = { StatFs(it.absolutePath).availableBytes },
    private val retryDelayMs: (Int) -> Long = ::retryDelay,
) : DownloadEngine {
    private val http =
        http
            .newBuilder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    private val dispatcher =
        Executors
            .newFixedThreadPool(MAX_PARALLEL) { runnable ->
                Thread(runnable, THREAD_NAME).apply { isDaemon = true }
            }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val transfers = ConcurrentHashMap<Long, Transfer>()
    private val nextId = AtomicLong(-1)
    private val wakeLock =
        context
            ?.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)

    private val networkClosures = AtomicLong()

    init {
        scope.launch(Dispatchers.Default) {
            networkAllowed.collect { allowed ->
                if (!allowed) {
                    networkClosures.incrementAndGet()
                    transfers.values.forEach { it.call?.cancel() }
                }
            }
        }
    }

    override fun enqueue(request: EngineRequest): Long {
        val id = nextId.getAndDecrement()
        val transfer = Transfer(id, request)
        transfers[id] = transfer
        scope.launch { run(transfer) }
        return id
    }

    override fun download(id: Long): EngineDownload? = transfers[id]?.snapshot()

    override fun cancel(ids: List<Long>) {
        ids.forEach { id ->
            val transfer = transfers.remove(id) ?: return@forEach
            transfer.cancelled.set(true)
            transfer.call?.cancel()
            synchronized(transfer) { transfer.file().delete() }
        }
    }

    fun close() {
        cancel(transfers.keys.toList())
        scope.cancel()
        dispatcher.close()
    }

    /**
     * Runs [transfer] to a terminal state. While the network is disallowed the transfer waits as
     * Pending with its request intact, so it resumes from zero whichever source is active by then;
     * those waits do not count as retries and do not hold the wake lock. A failure is a wait rather
     * than a retry when the network closed during the attempt or its backoff, since the socket error
     * can arrive before the connectivity callback does.
     */
    private suspend fun run(transfer: Transfer) {
        var attempt = 0
        while (true) {
            if (transfer.cancelled.get()) return
            networkAllowed.first { it }
            if (transfer.cancelled.get()) return
            val closures = networkClosures.get()
            runCatching { wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS) }
            try {
                perform(transfer)
                return
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: IOException) {
                if (transfer.cancelled.get()) return
                val mapped = failure as? TransferFailure ?: TransferFailure(failure.toDownloadError(), retryable = true)
                if (!mapped.retryable) {
                    fail(transfer, mapped.error)
                    return
                }
                transfer.reset()
                if (networkClosures.get() == closures) delay(retryDelayMs(attempt + 1))
                if (networkClosures.get() != closures) continue
                if (++attempt > MAX_RETRIES) {
                    fail(transfer, mapped.error)
                    return
                }
            } catch (_: Exception) {
                if (!transfer.cancelled.get()) fail(transfer, DownloadError.Failed)
                return
            } finally {
                transfer.call = null
                runCatching { wakeLock?.release() }
            }
        }
    }

    private fun perform(transfer: Transfer) {
        val request = Request.Builder().url(transfer.request.uri).build()
        val call = http.newCall(request)
        transfer.call = call
        if (transfer.cancelled.get()) return
        if (!networkAllowed.value) call.cancel()
        call.execute().use { response ->
            if (!response.isSuccessful) {
                throw TransferFailure(response.toDownloadError(), response.code == 408 || response.code == 429 || response.code >= 500)
            }
            val body = response.body
            val file = transfer.file()
            val parent = file.parentFile ?: downloadsDir
            val total = body.contentLength()
            transfer.total.set(total.coerceAtLeast(0))
            val output =
                synchronized(transfer) {
                    if (transfer.cancelled.get()) return
                    parent.mkdirs()
                    if (!parent.isDirectory) throw TransferFailure(DownloadError.StorageUnavailable)
                    if (total > 0 && availableBytes(parent) < total) {
                        throw TransferFailure(DownloadError.NoSpace)
                    }
                    FileOutputStream(file, false)
                }
            transfer.status = EngineStatus.Running
            var written = 0L
            output.use { stream ->
                val buffer = ByteArray(BUFFER_BYTES)
                body.byteStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        try {
                            stream.write(buffer, 0, read)
                        } catch (failure: IOException) {
                            throw TransferFailure(
                                if (availableBytes(parent) == 0L) {
                                    DownloadError.NoSpace
                                } else {
                                    DownloadError.WriteFailed
                                },
                            )
                        }
                        written += read
                        transfer.bytes.set(written)
                    }
                }
            }
            if (written == 0L) throw TransferFailure(DownloadError.ServerError)
            if (transfer.total.get() == 0L) transfer.total.set(written)
            if (!transfer.cancelled.get()) transfer.status = EngineStatus.Completed
        }
    }

    private fun fail(
        transfer: Transfer,
        error: DownloadError,
    ) {
        if (transfers[transfer.id] !== transfer || transfer.cancelled.get()) return
        transfer.error = error
        transfer.status = EngineStatus.Failed
    }

    private fun Transfer.file(): File = downloadsDir.resolve(request.path)

    private fun Transfer.snapshot(): EngineDownload =
        EngineDownload(
            status = status,
            bytes = bytes.get(),
            total = total.get(),
            error = error,
        )

    private class Transfer(
        val id: Long,
        val request: EngineRequest,
    ) {
        @Volatile
        var status = EngineStatus.Pending

        @Volatile
        var error: DownloadError? = null

        @Volatile
        var call: Call? = null

        val bytes = AtomicLong()
        val total = AtomicLong()
        val cancelled = AtomicBoolean()

        fun reset() {
            status = EngineStatus.Pending
            bytes.set(0)
            total.set(0)
        }
    }

    private class TransferFailure(
        val error: DownloadError,
        val retryable: Boolean = false,
    ) : IOException()

    private companion object {
        const val MAX_PARALLEL = 3
        const val MAX_RETRIES = 2
        const val CONNECT_TIMEOUT_SECONDS = 10L
        const val READ_TIMEOUT_SECONDS = 60L
        const val BUFFER_BYTES = 64 * 1024
        const val WAKE_LOCK_TIMEOUT_MS = 6L * 60 * 60 * 1000
        const val WAKE_LOCK_TAG = "subtracks:downloads"
        const val THREAD_NAME = "subtracks-download"
    }
}

private fun retryDelay(attempt: Int): Long = if (attempt == 1) 1_000L else 5_000L

private fun IOException.toDownloadError(): DownloadError =
    if (this is ConnectException) DownloadError.ServerRefused else DownloadError.Failed

private fun okhttp3.Response.toDownloadError(): DownloadError =
    if (code == 401 || code == 403 ||
        code == 404
    ) {
        DownloadError.ServerRefused
    } else {
        DownloadError.ServerError
    }
