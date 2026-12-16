package com.subtracks.data.model

import androidx.annotation.StringRes
import androidx.room3.ColumnInfo
import androidx.room3.ColumnTypeConverter
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import com.subtracks.R

enum class DownloadStatus { Queued, Running, Completed, Failed }

enum class DownloadError(
    @param:StringRes val messageRes: Int,
) {
    NoSpace(R.string.error_download_no_space),
    StorageUnavailable(R.string.error_download_storage_unavailable),
    WriteFailed(R.string.error_download_write_failed),
    ServerRefused(R.string.error_download_server_refused),
    TooManyRedirects(R.string.error_download_too_many_redirects),
    ResumeFailed(R.string.error_download_resume_failed),
    Failed(R.string.error_download_failed),
    FileMissing(R.string.error_download_file_missing),
    ServerError(R.string.error_download_server_error),
    NoAddress(R.string.error_download_no_address),
    NothingLeft(R.string.error_download_nothing_left),
    Stopped(R.string.error_download_stopped),
    InactiveSource(R.string.error_download_inactive_source),
}

@Entity(
    tableName = "song_downloads",
    primaryKeys = ["sourceId", "songId"],
    foreignKeys = [
        ForeignKey(
            entity = Source::class,
            parentColumns = ["id"],
            childColumns = ["sourceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("sourceId"), Index("engineId")],
)
data class SongDownload(
    val sourceId: Long,
    val songId: String,
    val status: DownloadStatus,
    val engineId: Long? = null,
    @ColumnInfo(defaultValue = "0") val bytes: Long = 0,
    @ColumnInfo(defaultValue = "0") val total: Long = 0,
    val error: DownloadError? = null,
    @ColumnInfo(defaultValue = "0") val downloadedAt: Long = 0,
    val requestList: DownloadList? = null,
    val requestRefId: String? = null,
) {
    val progress: Float?
        get() = fractionOf(bytes, total)
}

internal fun fractionOf(
    bytes: Long,
    total: Long,
): Float? = total.takeIf { it > 0 }?.let { (bytes.toFloat() / it).coerceIn(0f, 1f) }

enum class DownloadList { Album, Playlist, Artist }

enum class BulkDownloadAction { Download, Cancel, Delete }

data class ListDownloadStatus(
    val total: Long = 0,
    val downloaded: Long = 0,
    val downloading: Long = 0,
) {
    val complete: Boolean get() = total > 0 && downloaded == total
}

data class EntityDownloadStatus(
    val id: String,
    val total: Long = 0,
    val downloaded: Long = 0,
    val downloading: Long = 0,
) {
    fun toListStatus(): ListDownloadStatus = ListDownloadStatus(total, downloaded, downloading)
}

data class DownloadedSong(
    val songId: String,
    val sourceId: Long,
    val title: String,
    val albumId: String?,
    val albumName: String?,
    val artistId: String?,
    val artistName: String?,
    val status: DownloadStatus,
    val size: Long = 0,
    val bytes: Long = 0,
    val total: Long = 0,
    val error: DownloadError? = null,
    val artistSort: String = artistName.orEmpty(),
    val albumSort: String = albumName.orEmpty(),
    val songSort: String = title,
    val track: Long? = null,
    val albumCoverArt: String? = null,
    val artistCoverArt: String? = null,
    val requestList: DownloadList? = null,
    val requestRefId: String? = null,
    val requestName: String? = null,
    val requestCoverArt: String? = null,
) {
    val progress: Float?
        get() = fractionOf(bytes, total)
}

data class DownloadArtwork(
    val sourceId: Long,
    val songRow: String?,
    val albumId: String?,
    val artistId: String?,
    val albumArtistId: String?,
    val albumRow: String?,
    val artistRow: String?,
    val albumCoverArt: String?,
    val artistCoverArt: String?,
    val albumArtistCoverArt: String?,
) {
    val hasMissingLibraryRow: Boolean
        get() = songRow == null || (albumId != null && albumRow == null) || (artistId != null && artistRow == null)
}

data class SourceCoverArt(
    val sourceId: Long,
    val coverArt: String,
)

class DownloadStatusConverter {
    @ColumnTypeConverter
    fun fromDownloadStatus(status: DownloadStatus): String = status.name

    @ColumnTypeConverter
    fun toDownloadStatus(value: String): DownloadStatus = DownloadStatus.entries.firstOrNull { it.name == value } ?: DownloadStatus.Failed
}

class DownloadListConverter {
    @ColumnTypeConverter
    fun fromDownloadList(list: DownloadList?): String? = list?.name

    @ColumnTypeConverter
    fun toDownloadList(value: String?): DownloadList? = DownloadList.entries.firstOrNull { it.name == value }
}

class DownloadErrorConverter {
    @ColumnTypeConverter
    fun fromDownloadError(error: DownloadError): String = error.name

    @ColumnTypeConverter
    fun toDownloadError(value: String): DownloadError =
        DownloadError.entries.firstOrNull { it.name == value }
            ?: LEGACY_DOWNLOAD_ERRORS[value]
            ?: DownloadError.Failed
}

private val LEGACY_DOWNLOAD_ERRORS =
    mapOf(
        "Not enough space to download" to DownloadError.NoSpace,
        "Storage is unavailable" to DownloadError.StorageUnavailable,
        "Could not write the download" to DownloadError.WriteFailed,
        "The server refused to send this track" to DownloadError.ServerRefused,
        "The server redirected too many times" to DownloadError.TooManyRedirects,
        "The download could not be resumed" to DownloadError.ResumeFailed,
        "Download failed" to DownloadError.Failed,
        "The downloaded file is missing" to DownloadError.FileMissing,
        "The server sent an error instead of the track" to DownloadError.ServerError,
        "Can't download: the server address is unavailable" to DownloadError.NoAddress,
        "Nothing left to download from this list" to DownloadError.NothingLeft,
        "The download stopped unexpectedly" to DownloadError.Stopped,
        "Can't download from a source that isn't active" to DownloadError.InactiveSource,
    )
