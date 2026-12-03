package com.subtracks.data.db

import androidx.room3.ColumnTypeConverters
import androidx.room3.Database
import androidx.room3.RoomDatabase
import com.subtracks.data.model.Album
import com.subtracks.data.model.AlbumArtistRef
import com.subtracks.data.model.AlbumSearch
import com.subtracks.data.model.Artist
import com.subtracks.data.model.ArtistBio
import com.subtracks.data.model.ArtistRefsConverter
import com.subtracks.data.model.ArtistSearch
import com.subtracks.data.model.ArtworkSeed
import com.subtracks.data.model.Disc
import com.subtracks.data.model.DownloadErrorConverter
import com.subtracks.data.model.DownloadListConverter
import com.subtracks.data.model.DownloadStatusConverter
import com.subtracks.data.model.PendingAction
import com.subtracks.data.model.PendingActionKindConverter
import com.subtracks.data.model.PendingSyncOrigin
import com.subtracks.data.model.PlaybackCursor
import com.subtracks.data.model.Playlist
import com.subtracks.data.model.PlaylistSearch
import com.subtracks.data.model.PlaylistSong
import com.subtracks.data.model.QueueEntry
import com.subtracks.data.model.QueueKindConverter
import com.subtracks.data.model.Song
import com.subtracks.data.model.SongArtistRef
import com.subtracks.data.model.SongDownload
import com.subtracks.data.model.SongLyrics
import com.subtracks.data.model.SongGenre
import com.subtracks.data.model.SongSearch
import com.subtracks.data.model.Source
import com.subtracks.data.model.StringListConverter
import com.subtracks.data.model.SubsonicSource
import com.subtracks.data.model.UpNextEntry

@Database(
    entities = [
        Source::class,
        SubsonicSource::class,
        Artist::class,
        ArtistBio::class,
        ArtistSearch::class,
        Album::class,
        AlbumSearch::class,
        Disc::class,
        AlbumArtistRef::class,
        Playlist::class,
        PlaylistSearch::class,
        PlaylistSong::class,
        Song::class,
        SongGenre::class,
        SongArtistRef::class,
        SongSearch::class,
        QueueEntry::class,
        UpNextEntry::class,
        PlaybackCursor::class,
        ArtworkSeed::class,
        SongDownload::class,
        SongLyrics::class,
        PendingAction::class,
        PendingSyncOrigin::class,
    ],
    version = 41,
    exportSchema = true,
)
@ColumnTypeConverters(
    QueueKindConverter::class,
    DownloadStatusConverter::class,
    DownloadErrorConverter::class,
    DownloadListConverter::class,
    PendingActionKindConverter::class,
    ArtistRefsConverter::class,
    StringListConverter::class,
)
abstract class SubtracksDatabase : RoomDatabase() {
    abstract fun libraryDao(): LibraryDao

    abstract fun sourcesDao(): SourcesDao

    abstract fun queueDao(): QueueDao

    abstract fun artworkSeedDao(): ArtworkSeedDao

    abstract fun downloadDao(): DownloadDao

    abstract fun pendingActionDao(): PendingActionDao
}
