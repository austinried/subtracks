package com.subtracks.data.download

import com.subtracks.data.model.DownloadError
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

class FakeDownloadEngine : DownloadEngine {
    private val downloads = ConcurrentHashMap<Long, EngineDownload>()
    private val nextId = AtomicLong(-1L)

    val requests = CopyOnWriteArrayList<Pair<Long, EngineRequest>>()
    val cancelled = CopyOnWriteArrayList<Long>()

    @Volatile var cancelCalls = 0

    @Volatile var enqueueDelayMs = 0L

    @Volatile var failEnqueueFor: String? = null

    @Volatile var failCancelOnEmpty = false

    @Volatile var beforeDownload: ((Long) -> Unit)? = null

    override fun enqueue(request: EngineRequest): Long {
        if (enqueueDelayMs > 0) Thread.sleep(enqueueDelayMs)
        val failing = failEnqueueFor
        if (failing != null && request.path.endsWith(failing)) throw IllegalStateException("enqueue failed")
        val id = nextId.getAndDecrement()
        downloads[id] = EngineDownload(EngineStatus.Pending)
        requests += id to request
        return id
    }

    override fun download(id: Long): EngineDownload? {
        beforeDownload?.invoke(id)
        return downloads[id]
    }

    override fun cancel(ids: List<Long>) {
        if (ids.isEmpty() && failCancelOnEmpty) throw IllegalArgumentException("no ids")
        cancelCalls++
        cancelled += ids
    }

    fun running(
        id: Long,
        bytes: Long,
        total: Long,
    ) {
        downloads[id] = EngineDownload(EngineStatus.Running, bytes, total)
    }

    fun complete(
        id: Long,
        total: Long,
    ) {
        downloads[id] = EngineDownload(EngineStatus.Completed, total, total)
    }

    fun fail(id: Long) {
        downloads[id] = EngineDownload(EngineStatus.Failed, error = DownloadError.Failed)
    }

    fun forget(id: Long) {
        downloads.remove(id)
    }
}
