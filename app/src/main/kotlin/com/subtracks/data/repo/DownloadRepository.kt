package com.subtracks.data.repo

import android.net.Uri
import com.subtracks.R
import com.subtracks.UiMessage
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.download.ArtworkFetcher
import com.subtracks.data.download.ArtworkStore
import com.subtracks.data.download.DownloadEngine
import com.subtracks.data.download.EngineDownload
import com.subtracks.data.download.EngineRequest
import com.subtracks.data.download.EngineStatus
import com.subtracks.data.download.LegacyDownloadRemover
import com.subtracks.data.download.looksLikeAudio
import com.subtracks.data.model.Artist
import com.subtracks.data.model.ArtistBio
import com.subtracks.data.model.BulkDownloadAction
import com.subtracks.data.model.DownloadError
import com.subtracks.data.model.DownloadList
import com.subtracks.data.model.DownloadStatus
import com.subtracks.data.model.DownloadedSong
import com.subtracks.data.model.ListDownloadStatus
import com.subtracks.data.model.QueueKind
import com.subtracks.data.model.QueueOrigin
import com.subtracks.data.model.SongDownload
import com.subtracks.data.model.artistImageKey
import com.subtracks.data.model.coverArtKey
import com.subtracks.data.repo.QueueResetPoint
import com.subtracks.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap

private fun SongDownload.sameResetRelevantState(other: SongDownload): Boolean =
    sourceId == other.sourceId && songId == other.songId && status == other.status && engineId == other.engineId &&
        total == other.total && error == other.error && downloadedAt == other.downloadedAt

private fun sameResetRelevantEmission(
    previous: Pair<Long?, Map<String, SongDownload>>?,
    sourceId: Long?,
    rows: Map<String, SongDownload>,
): Boolean {
    if (previous == null || previous.first != sourceId || previous.second.size != rows.size) return false
    return previous.second.all { (songId, row) -> rows[songId]?.let { row.sameResetRelevantState(it) } == true }
}

class DownloadRepository(
    private val db: SubtracksDatabase,
    private val sourceRepository: SourceRepository,
    private val engine: DownloadEngine,
    private val downloadsDir: File,
    private val artworkStore: ArtworkStore,
    private val artworkFetcher: ArtworkFetcher,
    private val queueRepository: QueueRepository,
    private val legacyDownloads: LegacyDownloadRemover = LegacyDownloadRemover {},
    private val requestService: () -> Boolean = { true },
    private val networkAllowed: Flow<Boolean> = flowOf(true),
    private val showMessage: (UiMessage) -> Unit = {},
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatcher),
) {
    private val mutex = Mutex()
    private val loaded = CompletableDeferred<Unit>()
    private val ready = CompletableDeferred<Unit>()
    private var pollJob: Job? = null

    @Volatile
    private var started = false

    @Volatile
    private var networkAllowedNow = true

    @Volatile
    private var transfersSuspended = false

    private val statesFlow = MutableStateFlow<Map<String, SongDownload>>(emptyMap())
    private val completedBySource = mutableMapOf<Long, List<Pair<String, Long>>>()
    private val completedRowsBySource = mutableMapOf<Long, Map<String, Long>>()
    private val completedBaselineMutex = Mutex()
    private val pendingResetPoints = mutableMapOf<Long, QueueResetPoint>()
    private val attemptedBios = ConcurrentHashMap.newKeySet<Pair<Long, String>>()
    private val failedArtistImages = ConcurrentHashMap.newKeySet<String>()

    fun start(recoverInterrupted: Boolean = false) {
        if (started) return
        started = true
        transfersSuspended = recoverInterrupted
        downloadsDir.mkdirs()
        File(downloadsDir, NO_MEDIA).createNewFile()
        if (!recoverInterrupted) ready.complete(Unit)
        scope.launch {
            if (recoverInterrupted) {
                while (true) {
                    try {
                        recoverColdStart()
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (failure: Exception) {
                        Log.w("download", "cold-start recovery failed; retrying", failure)
                        delay(POLL_MS)
                    }
                }
            }
            networkAllowedNow =
                try {
                    networkAllowed.first()
                } catch (e: CancellationException) {
                    throw e
                } catch (failure: Exception) {
                    Log.w("download", "network policy unavailable; allowing transfers", failure)
                    true
                }
            ready.complete(Unit)
        }
        scope.launch {
            var resetPoint: QueueResetPoint? = null
            var reconciled: Pair<Long?, Map<String, SongDownload>>? = null
            while (true) {
                try {
                    if (resetPoint == null) resetPoint = queueRepository.captureResetPoint()
                    downloadStates().collect { (sourceId, emittedRows) ->
                        statesFlow.value = emittedRows
                        val unchanged = sameResetRelevantEmission(reconciled, sourceId, emittedRows)
                        val pending =
                            unchanged && sourceId != null &&
                                completedBaselineMutex.withLock { sourceId in pendingResetPoints }
                        if (unchanged && !pending) {
                            loaded.complete(Unit)
                            return@collect
                        }
                        var rows = emittedRows
                        if (sourceId != null) {
                            mutex.withLock {
                                rows = db.downloadDao().downloadsOnce(sourceId).associateBy { it.songId }
                                statesFlow.value = rows
                                val completed = completedDownloads(sourceId)
                                val completedRows = completedDownloadKeys(rows)
                                completedBaselineMutex.withLock {
                                    val previous = completedBySource[sourceId]
                                    val previousRows = completedRowsBySource[sourceId]
                                    val pending = pendingResetPoints[sourceId]
                                    when {
                                        pending != null -> {
                                            if (previous == null || completed != previous) {
                                                queueRepository.resetChangedOrigins(
                                                    setOf(QueueOrigin(QueueKind.Downloaded, sourceId, "")),
                                                    pending,
                                                )
                                            }
                                            pendingResetPoints.remove(sourceId)
                                        }

                                        previous != null && completed != previous && completedRows != previousRows -> {
                                            queueRepository.resetChangedOrigins(
                                                setOf(QueueOrigin(QueueKind.Downloaded, sourceId, "")),
                                                resetPoint!!,
                                            )
                                        }
                                    }
                                    completedBySource[sourceId] = completed
                                    completedRowsBySource[sourceId] = completedRows
                                }
                            }
                        }
                        resetPoint = queueRepository.captureResetPoint()
                        reconciled = sourceId to rows
                        loaded.complete(Unit)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (failure: Exception) {
                    Log.w("download", "state reconciliation failed; retrying", failure)
                    loaded.complete(Unit)
                    delay(POLL_MS)
                }
            }
        }
        scope.launch {
            ready.await()
            while (true) {
                try {
                    sourceRepository.activeSourceId().distinctUntilChanged().collect { reconcile() }
                } catch (e: CancellationException) {
                    throw e
                } catch (failure: Exception) {
                    Log.w("download", "reconciliation failed; retrying", failure)
                    delay(POLL_MS)
                }
            }
        }
        scope.launch {
            ready.await()
            var previous: Boolean? = null
            while (true) {
                try {
                    networkAllowed.distinctUntilChanged().collect { allowed ->
                        networkAllowedNow = allowed
                        if (previous != null && previous != allowed) {
                            if (allowed) reconcile() else requeueActive()
                        }
                        previous = allowed
                    }
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (failure: Exception) {
                    Log.w("download", "network policy observation failed; retrying", failure)
                    previous = null
                    delay(POLL_MS)
                }
            }
        }
        scope.launch {
            ready.await()
            sourceRepository.offline.collect { offline ->
                if (offline) {
                    Log.i("download", "offline: cancelling active downloads")
                    try {
                        cancelActive()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (failure: Exception) {
                        Log.w("download", "cancel on offline failed", failure)
                    }
                }
            }
        }
    }

    fun states(): StateFlow<Map<String, SongDownload>> = statesFlow

    internal suspend fun captureForReset(sourceId: Long) =
        completedBaselineMutex.withLock {
            if (sourceId !in pendingResetPoints) pendingResetPoints[sourceId] = queueRepository.captureResetPoint()
        }

    private suspend fun captureForReset(
        sourceId: Long,
        songIds: Collection<String>,
    ) {
        if (songIds.isEmpty()) return
        val queueVisible =
            songIds.asSequence().chunked(DELETE_CHUNK).any { ids ->
                db.downloadDao().queueVisibleSongIds(sourceId, ids).isNotEmpty()
            }
        if (queueVisible) {
            captureForReset(sourceId)
        } else {
            completedBaselineMutex.withLock {
                if (sourceId !in pendingResetPoints) completedBySource[sourceId] = completedDownloads(sourceId)
            }
        }
    }

    private suspend fun ensureCompletedBaselines(rows: List<SongDownload>) =
        completedBaselineMutex.withLock {
            rows.groupBy { it.sourceId }.forEach { (sourceId, sourceRows) ->
                if (sourceId !in completedBySource && sourceId !in pendingResetPoints) {
                    completedBySource[sourceId] = completedDownloads(sourceId)
                    completedRowsBySource[sourceId] = completedDownloadKeys(sourceRows.associateBy { it.songId })
                }
            }
        }

    private suspend fun completedDownloads(sourceId: Long): List<Pair<String, Long>> =
        db.downloadDao().completedDownloads(sourceId).map { it.songId to it.downloadedAt }

    private fun completedDownloadKeys(rows: Map<String, SongDownload>): Map<String, Long> =
        rows.values
            .filter { it.status == DownloadStatus.Completed }
            .associate { it.songId to it.downloadedAt }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun activeDownloads(): Flow<List<SongDownload>> =
        sourceRepository.activeSourceId().flatMapLatest { sourceId ->
            if (sourceId == null) flowOf(emptyList()) else db.downloadDao().activeDownloads(sourceId)
        }

    suspend fun awaitLoaded() {
        if (started) loaded.await()
    }

    private suspend fun awaitReady() {
        if (started) ready.await()
    }

    suspend fun resume() =
        withContext(dispatcher) {
            awaitReady()
            val sourceId = sourceRepository.activeSourceIdOnce()
            val hasWork =
                db.downloadDao().all().any { row ->
                    row.status.isActive && (row.engineId != null || row.sourceId == sourceId)
                }
            if (hasWork) requestService()
        }

    fun serviceStarted() {
        transfersSuspended = false
    }

    fun serviceStopped() {
        transfersSuspended = true
    }

    fun timeout() {
        transfersSuspended = true
        scope.launch {
            try {
                requeueActive()
            } catch (e: CancellationException) {
                throw e
            } catch (failure: Exception) {
                Log.w("download", "timeout requeue failed", failure)
            }
        }
    }

    private suspend fun recoverColdStart() =
        mutex.withLock {
            val legacyIds = requeueActiveLocked { it < 0 }
            runCatching { legacyDownloads.remove(legacyIds) }
                .onFailure { Log.w("download", "legacy download cancellation failed", it) }
            db.downloadDao().clearEngineIds()
        }

    private suspend fun requeueActive() =
        withContext(dispatcher) {
            awaitReady()
            mutex.withLock { requeueActiveLocked { true } }
        }

    /** Requeues every active row, cancelling the engine ids [ownedByEngine] accepts; returns the rest. */
    private suspend fun requeueActiveLocked(ownedByEngine: (Long) -> Boolean): List<Long> {
        val active = db.downloadDao().all().filter { it.status.isActive }
        val (owned, other) = active.mapNotNull { it.engineId }.partition(ownedByEngine)
        if (owned.isNotEmpty()) engine.cancel(owned)
        active.forEach { row ->
            file(row.sourceId, row.songId).delete()
            db.downloadDao().upsert(row.requeued())
        }
        return other
    }

    private fun SongDownload.requeued(): SongDownload =
        copy(status = DownloadStatus.Queued, engineId = null, bytes = 0, total = 0, error = null)

    fun localFile(songId: String): File? =
        statesFlow.value[songId]
            ?.takeIf { it.status == DownloadStatus.Completed }
            ?.let { localFile(it.sourceId, it.songId) }

    fun localFile(
        sourceId: Long,
        songId: String,
    ): File? = file(sourceId, songId).takeIf { it.exists() }

    fun localUri(songId: String): String? = localFile(songId)?.let { Uri.fromFile(it).toString() }

    suspend fun download(
        sourceId: Long,
        songId: String,
    ) = withContext(dispatcher) {
        awaitReady()
        if (sourceRepository.activeSourceIdOnce() != sourceId) {
            showMessage(UiMessage(R.string.error_download_inactive_source))
            return@withContext
        }
        if (sourceRepository.downloadUri(sourceId, songId) == null) {
            showMessage(UiMessage(R.string.error_download_no_address))
            return@withContext
        }
        val promoted =
            mutex.withLock {
                if (!queueIfAbsentLocked(sourceId, songId)) return@withContext
                if (requestService()) {
                    promote()
                } else {
                    serviceStopped()
                    emptyList()
                }
            }
        fetchArtworkSafely(sourceId, promoted.map { it.songId })
    }

    private suspend fun queueIfAbsentLocked(
        sourceId: Long,
        songId: String,
    ): Boolean {
        if (alreadyDownloadingOrDownloaded(sourceId, songId)) return false
        val existing = db.downloadDao().find(sourceId, songId)
        existing?.engineId?.let { engine.cancel(listOf(it)) }
        dir(sourceId).mkdirs()
        file(sourceId, songId).delete()
        db.downloadDao().upsert(SongDownload(sourceId = sourceId, songId = songId, status = DownloadStatus.Queued))
        Log.i("download", "queued song=$songId (source $sourceId)")
        ensurePolling()
        return true
    }

    private suspend fun promote(): List<SongDownload> {
        if (!networkAllowedNow || transfersSuspended) return emptyList()
        val sourceId = sourceRepository.activeSourceIdOnce() ?: return emptyList()
        val rows = db.downloadDao().all().filter { it.sourceId == sourceId }
        val free = IN_FLIGHT_LIMIT - rows.count { it.status.isActive && it.engineId != null }
        if (free <= 0) return emptyList()
        val promoted = ArrayList<SongDownload>()
        rows
            .filter { it.status == DownloadStatus.Queued && it.engineId == null }
            .take(free)
            .forEach { row ->
                val url = sourceRepository.downloadUri(row.sourceId, row.songId) ?: return@forEach
                val title = db.libraryDao().songOnce(row.sourceId, row.songId)?.title ?: row.songId
                val engineId =
                    try {
                        engine.enqueue(
                            EngineRequest(
                                uri = url,
                                path = enginePath(row.sourceId, row.songId),
                                title = title,
                            ),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Leave it failed rather than waiting, or the next tick would retry it forever.
                        markFailed(row, DownloadError.Stopped)
                        return@forEach
                    }
                db.downloadDao().upsert(row.copy(engineId = engineId))
                promoted += row
            }
        return promoted
    }

    suspend fun remove(
        sourceId: Long,
        songId: String,
    ) = withContext(dispatcher) {
        awaitReady()
        mutex.withLock {
            if (!removeRow(sourceId, songId)) return@withLock
            sweep(db.downloadDao().all())
        }
    }

    suspend fun remove(
        sourceId: Long,
        songIds: Collection<String>,
    ) = withContext(dispatcher) {
        awaitReady()
        val ids = songIds.toHashSet()
        mutex.withLock {
            removeRows(db.downloadDao().all().filter { it.sourceId == sourceId && it.songId in ids })
        }
    }

    suspend fun cancel(
        sourceId: Long,
        songIds: Collection<String>,
    ) = withContext(dispatcher) {
        awaitReady()
        val ids = songIds.toHashSet()
        mutex.withLock {
            removeRows(
                db
                    .downloadDao()
                    .all()
                    .filter { it.sourceId == sourceId && it.songId in ids && it.status.isActive },
            )
        }
    }

    fun status(
        sourceId: Long,
        list: DownloadList,
        refId: String,
    ): Flow<ListDownloadStatus> =
        when (list) {
            DownloadList.Album -> db.downloadDao().albumStatus(sourceId, refId)
            DownloadList.Playlist -> db.downloadDao().playlistStatus(sourceId, refId)
            DownloadList.Artist -> db.downloadDao().artistStatus(sourceId, refId)
        }

    fun statuses(
        sourceId: Long,
        list: DownloadList,
    ): Flow<Map<String, ListDownloadStatus>> =
        when (list) {
            DownloadList.Album -> db.downloadDao().albumStatuses(sourceId)
            DownloadList.Playlist -> db.downloadDao().playlistStatuses(sourceId)
            DownloadList.Artist -> db.downloadDao().artistStatuses(sourceId)
        }.map { rows -> rows.associate { it.id to it.toListStatus() } }

    fun downloadedSongs(sourceId: Long): Flow<List<DownloadedSong>> =
        db
            .downloadDao()
            .downloadedSongs(sourceId)
            .map { rows ->
                rows.map { row ->
                    row.copy(size = if (row.status == DownloadStatus.Completed) file(sourceId, row.songId).length() else row.bytes)
                }
            }.flowOn(dispatcher)

    suspend fun downloadAll(
        sourceId: Long,
        list: DownloadList,
        refId: String,
    ) = withContext(dispatcher) {
        awaitReady()
        if (sourceRepository.activeSourceIdOnce() != sourceId) {
            showMessage(UiMessage(R.string.error_download_inactive_source))
            return@withContext
        }
        val songIds = songIds(sourceId, list, refId)
        if (songIds.isEmpty()) {
            showMessage(UiMessage(R.string.error_download_nothing_left))
            return@withContext
        }
        if (sourceRepository.downloadUri(sourceId, songIds.first()) == null) {
            showMessage(UiMessage(R.string.error_download_no_address))
            return@withContext
        }
        val promoted =
            mutex.withLock {
                songIds.forEach { songId ->
                    try {
                        queueIfAbsentLocked(sourceId, songId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // One song failing to queue must not abandon the rest of the list.
                    }
                }
                if (requestService()) {
                    promote()
                } else {
                    serviceStopped()
                    emptyList()
                }
            }
        fetchArtworkSafely(sourceId, promoted.map { it.songId })
    }

    suspend fun applyAction(
        sourceId: Long,
        list: DownloadList,
        refId: String,
        action: BulkDownloadAction,
    ) = when (action) {
        BulkDownloadAction.Download -> downloadAll(sourceId, list, refId)
        BulkDownloadAction.Cancel -> cancelAll(sourceId, list, refId)
        BulkDownloadAction.Delete -> deleteAll(sourceId, list, refId)
    }

    suspend fun downloadedBytes(
        sourceId: Long,
        list: DownloadList,
        refId: String,
    ): Long =
        withContext(dispatcher) {
            val songIds = songIds(sourceId, list, refId).toHashSet()
            db
                .downloadDao()
                .all()
                .filter { it.sourceId == sourceId && it.songId in songIds && it.status == DownloadStatus.Completed }
                .sumOf { file(it.sourceId, it.songId).length() }
        }

    suspend fun cancelAll(
        sourceId: Long,
        list: DownloadList,
        refId: String,
    ) = withContext(dispatcher) {
        awaitReady()
        mutex.withLock { removeListRows(sourceId, list, refId) { it.status.isActive } }
    }

    suspend fun deleteAll(
        sourceId: Long,
        list: DownloadList,
        refId: String,
    ) = withContext(dispatcher) {
        awaitReady()
        mutex.withLock { removeListRows(sourceId, list, refId) { it.status == DownloadStatus.Completed } }
    }

    private suspend fun removeListRows(
        sourceId: Long,
        list: DownloadList,
        refId: String,
        selecting: (SongDownload) -> Boolean,
    ) = removeRows(rowsFor(sourceId, list, refId).filter(selecting))

    suspend fun cancelActive() =
        withContext(dispatcher) {
            awaitReady()
            mutex.withLock { removeRows(db.downloadDao().all().filter { it.status.isActive }) }
        }

    private suspend fun removeRows(rows: List<SongDownload>) {
        if (rows.isEmpty()) return
        Log.i("download", "removed ${rows.size} download(s)")
        val engineIds = rows.mapNotNull { it.engineId }
        if (engineIds.isNotEmpty()) engine.cancel(engineIds)
        rows.groupBy { it.sourceId }.forEach { (sourceId, group) ->
            captureForReset(sourceId, group.filter { it.status == DownloadStatus.Completed }.map { it.songId })
            group.forEach { file(sourceId, it.songId).delete() }
            group.map { it.songId }.chunked(DELETE_CHUNK).forEach { db.downloadDao().deleteSongs(sourceId, it) }
            if (group.any { it.status == DownloadStatus.Completed }) {
                refreshDownloadedArtistArt(sourceId, group.map { it.songId })
            }
        }
        sweep(db.downloadDao().all())
    }

    suspend fun removeList(
        sourceId: Long,
        list: DownloadList,
        refId: String,
    ) = withContext(dispatcher) {
        awaitReady()
        mutex.withLock { removeListRows(sourceId, list, refId) { true } }
    }

    suspend fun removeSource(sourceId: Long) =
        withContext(dispatcher) {
            awaitReady()
            mutex.withLock {
                val rows = db.downloadDao().all().filter { it.sourceId == sourceId }
                captureForReset(sourceId, rows.filter { it.status == DownloadStatus.Completed }.map { it.songId })
                rows.mapNotNull { it.engineId }.let(engine::cancel)
                db.downloadDao().deleteSource(sourceId)
                db.libraryDao().clearDownloadedArtistArt(sourceId)
                dir(sourceId).deleteRecursively()
            }
        }

    suspend fun reconcile() =
        withContext(dispatcher) {
            awaitReady()
            val promoted =
                mutex.withLock {
                    val rows = db.downloadDao().all()
                    ensureCompletedBaselines(rows)
                    reconcileRows(rows)
                    sweep(rows)
                    ensurePolling()
                    promote()
                }
            warmArtwork(promoted)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun downloadStates(): Flow<Pair<Long?, Map<String, SongDownload>>> =
        sourceRepository
            .activeSourceId()
            .flatMapLatest { sourceId ->
                if (sourceId == null) {
                    flowOf(null to emptyMap())
                } else {
                    db.downloadDao().downloads(sourceId).map { rows -> sourceId to rows.associateBy { it.songId } }
                }
            }

    private suspend fun alreadyDownloadingOrDownloaded(
        sourceId: Long,
        songId: String,
    ): Boolean =
        db
            .downloadDao()
            .find(sourceId, songId)
            ?.status
            ?.let { it != DownloadStatus.Failed } == true

    private suspend fun fetchArtwork(
        sourceId: Long,
        songId: String,
        artistIds: MutableSet<String>,
    ) {
        val song = db.libraryDao().songOnce(sourceId, songId)
        val album = song?.albumId?.let { db.libraryDao().albumOnce(sourceId, it) }
        val songArtist = song?.artistId?.let { db.libraryDao().artistOnce(sourceId, it) }
        val albumArtist = album?.artistId?.let { db.libraryDao().artistOnce(sourceId, it) }
        listOfNotNull(song?.artistId, album?.artistId).forEach(artistIds::add)
        listOfNotNull(songArtist, albumArtist).forEach { storeArtistImage(sourceId, it) }
        val coverArt =
            (
                listOfNotNull(album?.coverArt) +
                    db.downloadDao().playlistCoversForSong(sourceId, songId)
            ).distinct()
        coverArt.forEach { cover ->
            storeArtwork(sourceId, cover, thumbnail = false)
            storeArtwork(sourceId, cover, thumbnail = true)
        }
    }

    private suspend fun storeArtistImage(
        sourceId: Long,
        artist: Artist,
    ) {
        val imageUrl = artist.artistImageUrl
        if (!imageUrl.isNullOrBlank()) {
            val cacheKey = artistImageKey(sourceId, artist.id)
            if (artworkStore.file(sourceId, cacheKey).exists()) return
            val attemptKey = "$sourceId:${artist.id}:$imageUrl"
            if (attemptKey !in failedArtistImages) {
                val bytes =
                    try {
                        artworkFetcher.fetch(imageUrl)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                if (bytes != null && bytes.isNotEmpty()) {
                    artworkStore.write(sourceId, cacheKey, bytes)
                    return
                }
                failedArtistImages += attemptKey
            }
        }
        artist.coverArt?.let {
            storeArtwork(sourceId, it, thumbnail = false)
            storeArtwork(sourceId, it, thumbnail = true)
        }
    }

    private suspend fun fetchArtistBio(
        sourceId: Long,
        artistId: String,
    ) {
        if (db.libraryDao().artistBioOnce(sourceId, artistId) != null) return
        val key = sourceId to artistId
        if (!attemptedBios.add(key)) return
        try {
            val biography = sourceRepository.artistBiography(sourceId, artistId)
            db.libraryDao().upsertArtistBio(
                ArtistBio(sourceId, artistId, normalizeBiography(biography)),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        } finally {
            attemptedBios.remove(key)
        }
    }

    private suspend fun fetchArtistBiosSafely(
        sourceId: Long,
        artistIds: Set<String>,
    ) {
        if (artistIds.isEmpty()) return
        withTimeoutOrNull(BIO_TIMEOUT_MS) {
            artistIds.forEach { fetchArtistBio(sourceId, it) }
        }
    }

    private suspend fun storeArtwork(
        sourceId: Long,
        coverArt: String,
        thumbnail: Boolean,
    ) {
        val cacheKey = coverArtKey(sourceId, coverArt, thumbnail)
        if (artworkStore.file(sourceId, cacheKey).exists()) return
        val url = sourceRepository.networkCoverArt(sourceId, coverArt, thumbnail) ?: return
        val bytes =
            try {
                artworkFetcher.fetch(url)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return
            }
        if (bytes.isEmpty()) return
        artworkStore.write(sourceId, cacheKey, bytes)
    }

    /**
     * The artwork keys every download row still needs, per source. A null entry means the source's
     * rows could not all be resolved against the library, in which case nothing is swept for it:
     * pruning an album or artist would otherwise delete artwork a download still holds.
     */
    private suspend fun artworkToKeep(): Map<Long, Set<String>?> {
        val playlistCovers = db.downloadDao().downloadedPlaylistCovers().groupBy({ it.sourceId }, { it.coverArt })
        return db
            .downloadDao()
            .artwork()
            .groupBy { it.sourceId }
            .mapValues { (sourceId, rows) ->
                if (rows.any { it.hasMissingLibraryRow }) return@mapValues null
                val covers =
                    rows.flatMap { row ->
                        listOfNotNull(row.albumCoverArt, row.artistCoverArt, row.albumArtistCoverArt)
                    } + playlistCovers[sourceId].orEmpty()
                val artistImages = rows.flatMap { row -> listOfNotNull(row.artistId, row.albumArtistId) }
                (
                    covers.flatMap { cover ->
                        listOf(false, true).map { thumbnail -> coverArtKey(sourceId, cover, thumbnail) }
                    } + artistImages.map { artistImageKey(sourceId, it) }
                ).toSet()
            }
    }

    private suspend fun recover(row: SongDownload) {
        when (row.status) {
            DownloadStatus.Completed -> {
                val file = file(row.sourceId, row.songId)
                when {
                    !file.exists() -> reportFailed(row, DownloadError.FileMissing)
                    !file.looksLikeAudio() -> reportFailed(row, DownloadError.ServerError)
                }
            }

            DownloadStatus.Queued -> {
                if (row.engineId != null) db.downloadDao().upsert(row.copy(engineId = null))
            }

            DownloadStatus.Running -> {
                file(row.sourceId, row.songId).delete()
                db.downloadDao().upsert(row.requeued())
            }

            DownloadStatus.Failed -> {
                Unit
            }
        }
    }

    private suspend fun reconcileRows(rows: List<SongDownload>) {
        rows.forEach { row ->
            try {
                val state = row.engineId?.let(engine::download)
                if (state == null) recover(row) else apply(row, state)
            } catch (e: CancellationException) {
                throw e
            } catch (failure: Exception) {
                Log.w("download", "reconcile failed for ${row.songId}; retrying", failure)
            }
        }
    }

    private suspend fun warmArtwork(promoted: List<SongDownload>) {
        promoted.groupBy { it.sourceId }.forEach { (sourceId, rows) ->
            fetchArtworkSafely(sourceId, rows.map { it.songId })
        }
    }

    private suspend fun removeRow(
        sourceId: Long,
        songId: String,
    ): Boolean {
        val row = db.downloadDao().find(sourceId, songId) ?: return false
        if (row.status == DownloadStatus.Completed) captureForReset(sourceId, listOf(songId))
        row.engineId?.let { engine.cancel(listOf(it)) }
        file(sourceId, songId).delete()
        db.downloadDao().delete(sourceId, songId)
        if (row.status == DownloadStatus.Completed) refreshDownloadedArtistArt(sourceId, listOf(songId))
        return true
    }

    private suspend fun rowsFor(
        sourceId: Long,
        list: DownloadList,
        refId: String,
    ): List<SongDownload> {
        val ids = songIds(sourceId, list, refId).toHashSet()
        if (ids.isEmpty()) return emptyList()
        return db.downloadDao().all().filter { it.sourceId == sourceId && it.songId in ids }
    }

    private suspend fun songIds(
        sourceId: Long,
        list: DownloadList,
        refId: String,
    ): List<String> =
        when (list) {
            DownloadList.Album -> db.queueDao().albumSongIds(sourceId, refId)
            DownloadList.Playlist -> db.queueDao().playlistSongIds(sourceId, refId)
            DownloadList.Artist -> db.queueDao().artistSongIds(sourceId, refId)
        }

    private suspend fun fetchArtworkSafely(
        sourceId: Long,
        songIds: List<String>,
    ) {
        val artistIds = mutableSetOf<String>()
        try {
            withTimeoutOrNull(ART_TIMEOUT_MS) {
                songIds.forEach { songId ->
                    // A cancel between the queue and this pass takes the row away; nothing to warm.
                    if (db.downloadDao().find(sourceId, songId) != null) fetchArtwork(sourceId, songId, artistIds)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Artwork is best effort and must never disturb a download that is already running.
        }
        fetchArtistBiosSafely(sourceId, artistIds)
    }

    private suspend fun apply(
        row: SongDownload,
        state: EngineDownload,
    ) {
        val file = file(row.sourceId, row.songId)
        // The engine reports success for any 200, including the XML error document a Subsonic server
        // returns for a refused track; only the payload itself says whether it is audio.
        val errorPage = state.status == EngineStatus.Completed && !file.looksLikeAudio()
        val status =
            when (state.status) {
                EngineStatus.Pending -> DownloadStatus.Queued
                EngineStatus.Running -> DownloadStatus.Running
                EngineStatus.Completed -> if (errorPage) DownloadStatus.Failed else DownloadStatus.Completed
                EngineStatus.Failed -> DownloadStatus.Failed
            }
        if (status == DownloadStatus.Failed) file.delete()
        val updated =
            row.copy(
                status = status,
                engineId = row.engineId.takeIf { status.isActive },
                bytes = state.bytes,
                total = state.total,
                error =
                    when {
                        state.error != null -> state.error
                        errorPage -> DownloadError.ServerError
                        status == DownloadStatus.Failed -> DownloadError.Failed
                        else -> null
                    },
                downloadedAt =
                    if (status == DownloadStatus.Completed && row.downloadedAt == 0L) {
                        System.currentTimeMillis()
                    } else {
                        row.downloadedAt
                    },
            )
        val completedBefore = row.takeIf { it.status == DownloadStatus.Completed }?.let { it.songId to it.downloadedAt }
        val completedAfter = updated.takeIf { it.status == DownloadStatus.Completed }?.let { it.songId to it.downloadedAt }
        if (completedBefore != completedAfter) captureForReset(row.sourceId, listOf(row.songId))
        if (updated != row) db.downloadDao().upsert(updated)
        if (updated.status != row.status &&
            (updated.status == DownloadStatus.Completed || row.status == DownloadStatus.Completed)
        ) {
            refreshDownloadedArtistArt(row.sourceId, listOf(row.songId))
        }
        if (updated.status != row.status) {
            when (updated.status) {
                DownloadStatus.Completed -> Log.i("download", "completed ${row.songId} (${updated.total} bytes)")
                DownloadStatus.Failed -> Log.w("download", "failed ${row.songId}: ${updated.error}")
                DownloadStatus.Running -> Log.i("download", "started ${row.songId}")
                DownloadStatus.Queued -> Unit
            }
        }
    }

    private suspend fun reportFailed(
        row: SongDownload,
        error: DownloadError,
    ) {
        if (row.status == DownloadStatus.Completed) captureForReset(row.sourceId, listOf(row.songId))
        db.downloadDao().upsert(row.copy(status = DownloadStatus.Failed, engineId = null, error = error))
        if (row.status == DownloadStatus.Completed) {
            refreshDownloadedArtistArt(row.sourceId, listOf(row.songId))
        }
        Log.w("download", "failed ${row.songId}: $error")
    }

    private suspend fun markFailed(
        row: SongDownload,
        error: DownloadError,
    ) {
        if (row.status == DownloadStatus.Completed) captureForReset(row.sourceId, listOf(row.songId))
        row.engineId?.let { engine.cancel(listOf(it)) }
        file(row.sourceId, row.songId).delete()
        db.downloadDao().upsert(row.copy(status = DownloadStatus.Failed, engineId = null, error = error))
        if (row.status == DownloadStatus.Completed) {
            refreshDownloadedArtistArt(row.sourceId, listOf(row.songId))
        }
        Log.w("download", "failed ${row.songId}: $error")
    }

    private suspend fun refreshDownloadedArtistArt(
        sourceId: Long,
        songIds: Collection<String>,
    ) {
        songIds.chunked(500).forEach { songs ->
            val artistIds = db.libraryDao().creditedArtistIdsForSongs(sourceId, songs).distinct()
            artistIds.chunked(500).forEach { db.libraryDao().recomputeDownloadedArtistArt(sourceId, it) }
        }
    }

    private fun ensurePolling() {
        if (pollJob?.isActive == true) return
        pollJob =
            scope.launch {
                while (true) {
                    delay(POLL_MS)
                    val promoted =
                        try {
                            mutex.withLock {
                                // Reconcile every source's in-flight rows, not just the active one: the
                                // engine reports status without a source, and a source switched away
                                // from keeps downloading, so its rows must not freeze as Running.
                                val active = db.downloadDao().all().filter { it.status.isActive }
                                val sourceId = sourceRepository.activeSourceIdOnce()
                                // Tick only while something can move: a row the engine owns, or the
                                // active source's waiting rows, which promote hands over. An inactive
                                // source's waiting rows never move, and ticking for them would keep this
                                // loop and its per-second queries alive for the life of the process.
                                val promotable = networkAllowedNow && !transfersSuspended
                                if (active.none { it.engineId != null || (promotable && it.sourceId == sourceId) }) return@launch
                                reconcileRows(active)
                                promote()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (failure: Exception) {
                            Log.w("download", "reconcile tick failed; retrying", failure)
                            continue
                        }
                    // Fetching artwork here would hold up the next tick, and with it the progress
                    // the queue is mirrored from.
                    scope.launch { warmArtwork(promoted) }
                }
            }
    }

    private suspend fun sweep(rows: List<SongDownload>) {
        val knownSongs = rows.map { it.sourceId to it.songId }.toHashSet()
        val sourcesWithRows = rows.mapTo(HashSet()) { it.sourceId }
        val knownArt = artworkToKeep()
        downloadsDir.listFiles().orEmpty().filter { it.isDirectory }.forEach { sourceDir ->
            val sourceId = sourceDir.name.toLongOrNull() ?: return@forEach
            when {
                sourceId !in sourcesWithRows -> artworkStore.sweep(sourceId, emptySet())
                else -> knownArt[sourceId]?.let { artworkStore.sweep(sourceId, it) }
            }
            sourceDir.listFiles().orEmpty().filter { it.isFile }.forEach { file ->
                if ((sourceId to file.name) !in knownSongs) file.delete()
            }
        }
    }

    private fun dir(sourceId: Long): File = downloadsDir.resolve(sourceId.toString())

    private fun file(
        sourceId: Long,
        songId: String,
    ): File = dir(sourceId).resolve(songId)

    private fun enginePath(
        sourceId: Long,
        songId: String,
    ): String = "$sourceId/$songId"

    private val DownloadStatus.isActive: Boolean
        get() = this == DownloadStatus.Queued || this == DownloadStatus.Running

    private companion object {
        const val NO_MEDIA = ".nomedia"
        const val POLL_MS = 1_000L
        const val IN_FLIGHT_LIMIT = 3
        const val DELETE_CHUNK = 900
        const val ART_TIMEOUT_MS = 60_000L
        const val BIO_TIMEOUT_MS = 30_000L
    }
}
