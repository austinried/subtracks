package com.subtracks.ui.downloads

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.subtracks.R
import com.subtracks.data.model.AudioEncoding
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.model.DownloadList
import com.subtracks.data.model.DownloadStatus
import com.subtracks.data.model.DownloadedSong
import com.subtracks.ui.components.CoverArt
import com.subtracks.ui.components.DeleteDownloadsDialog
import com.subtracks.ui.components.DismissOnRequest
import com.subtracks.ui.components.EmptyState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.koin.compose.viewmodel.koinViewModel

sealed interface DownloadDeleteTarget {
    data object All : DownloadDeleteTarget

    data class Node(
        val list: DownloadList,
        val refId: String,
        val name: String,
        val bytes: Long,
    ) : DownloadDeleteTarget

    data class Songs(
        val songIds: List<String>,
    ) : DownloadDeleteTarget
}

@Composable
fun DownloadsRoute(
    onBack: () -> Unit,
    dismissals: Flow<Unit> = emptyFlow(),
    viewModel: DownloadsViewModel = koinViewModel(),
) {
    val tree by viewModel.tree.collectAsStateWithLifecycle()
    var pending by remember { mutableStateOf<DownloadDeleteTarget?>(null) }
    DismissOnRequest(dismissals) { pending = null }
    DownloadsScreen(
        tree = tree,
        coverArt = viewModel::coverArt,
        loadEncoding = viewModel::encoding,
        onBack = onBack,
        onDelete = { target ->
            when (target) {
                is DownloadDeleteTarget.Songs -> viewModel.deleteSongs(target.songIds)
                is DownloadDeleteTarget.All -> viewModel.deleteAll()
                is DownloadDeleteTarget.Node -> pending = target
            }
        },
        onCancel = viewModel::cancelSongs,
        onRetry = viewModel::retrySongs,
    )
    when (val dialog = pending) {
        is DownloadDeleteTarget.Node -> {
            DeleteDownloadsDialog(
                name = dialog.name,
                bytes = dialog.bytes,
                onConfirm = { viewModel.delete(dialog.list, dialog.refId) },
                onDismiss = { pending = null },
            )
        }

        else -> {
            Unit
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(
    tree: DownloadTree,
    coverArt: (String?) -> CoverArtRef?,
    loadEncoding: suspend (DownloadedSong) -> AudioEncoding?,
    onBack: () -> Unit,
    onDelete: (DownloadDeleteTarget) -> Unit,
    onCancel: (List<String>) -> Unit,
    onRetry: (List<String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(emptySet<String>()) }
    var confirm by remember { mutableStateOf<BulkConfirm?>(null) }
    confirm?.let { dialog ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(dialog.title)) },
            text = { Text(dialog.message) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    dialog.onConfirm()
                }) { Text(stringResource(dialog.confirmLabel)) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(dialog.dismissLabel)) } },
        )
    }
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.downloads_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.navigation_back))
                    }
                },
            )
        },
    ) { padding ->
        if (tree.empty) {
            EmptyState(stringResource(R.string.downloads_empty), Modifier.padding(padding))
            return@Scaffold
        }
        val active = tree.unfinished.filter { it.status != DownloadStatus.Failed }
        val failed = tree.unfinished.filter { it.status == DownloadStatus.Failed }

        fun LazyListScope.unfinishedItems(songs: List<DownloadedSong>) {
            items(songs, key = { "unfinished:${it.songId}" }) { song ->
                UnfinishedRow(
                    song = song,
                    coverArt = coverArt,
                    onDelete = { onDelete(DownloadDeleteTarget.Songs(listOf(song.songId))) },
                    onCancel = { onCancel(listOf(song.songId)) },
                    onRetry = { onRetry(listOf(song.songId)) },
                )
            }
        }
        LazyColumn(
            modifier = Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            if (active.isNotEmpty() || tree.requests.isNotEmpty()) {
                item(key = "header:active") {
                    SectionHeader(title = stringResource(R.string.downloads_section_active)) {
                        val ids = tree.requests.flatMap { request -> request.active.map { it.songId } } + active.map { it.songId }
                        val message = pluralStringResource(R.plurals.downloads_cancel_all_message, ids.size, ids.size)
                        TextButton(onClick = {
                            confirm =
                                BulkConfirm(
                                    R.string.downloads_cancel_all_title,
                                    message,
                                    R.string.cancel_all,
                                    R.string.keep_downloading,
                                ) { onCancel(ids) }
                        }) { Text(stringResource(R.string.cancel_all)) }
                    }
                }
                items(tree.requests, key = { "request:${it.list}:${it.refId}" }) { request ->
                    RequestRow(request = request, coverArt = coverArt, onCancel = { onCancel(request.active.map { it.songId }) })
                }
                unfinishedItems(active)
            }
            if (failed.isNotEmpty()) {
                item(key = "header:failed") {
                    SectionHeader(title = stringResource(R.string.downloads_section_failed)) {
                        val ids = failed.map { it.songId }
                        val retryMessage = pluralStringResource(R.plurals.downloads_retry_all_message, ids.size, ids.size)
                        val deleteMessage = pluralStringResource(R.plurals.downloads_delete_failed_message, ids.size, ids.size)
                        TextButton(onClick = {
                            confirm = BulkConfirm(R.string.downloads_retry_all_title, retryMessage, R.string.retry_all) { onRetry(ids) }
                        }) { Text(stringResource(R.string.retry_all)) }
                        TextButton(onClick = {
                            confirm =
                                BulkConfirm(R.string.downloads_delete_failed_title, deleteMessage, R.string.delete_all) {
                                    onDelete(DownloadDeleteTarget.Songs(ids))
                                }
                        }) { Text(stringResource(R.string.delete_all)) }
                    }
                }
                unfinishedItems(failed)
            }
            if (tree.songs > 0) {
                item(key = "header:downloaded") {
                    SectionHeader(
                        title = stringResource(R.string.downloads_section_downloaded),
                        subtitle = pluralStringResource(R.plurals.downloads_songs_size, tree.songs, tree.songs, size(tree.bytes)),
                    ) {
                        val message =
                            stringResource(
                                R.string.resources_song_list_delete_all_content,
                                pluralStringResource(R.plurals.downloads_downloaded_songs, tree.songs, tree.songs),
                                size(tree.bytes),
                            )
                        TextButton(onClick = {
                            confirm =
                                BulkConfirm(R.string.resources_song_list_delete_all_title, message, R.string.delete_all) {
                                    onDelete(DownloadDeleteTarget.All)
                                }
                        }) { Text(stringResource(R.string.delete_all)) }
                    }
                }
            }
            tree.artists.forEach { artist ->
                val artistKey = "artist:${artist.id}:${artist.name}"
                item(key = artistKey) {
                    NodeRow(
                        name = artist.name,
                        subtitle =
                            pluralStringResource(
                                R.plurals.downloads_albums_size,
                                artist.albums.size,
                                artist.albums.size,
                                size(artist.bytes),
                            ),
                        art = {
                            CoverArt(
                                ref = coverArt(artist.coverArt),
                                name = artist.name,
                                modifier = Modifier.size(ART_SIZE).clip(CircleShape),
                            )
                        },
                        expanded = artistKey in expanded,
                        indent = 0.dp,
                        onToggle = { expanded = expanded.toggle(artistKey) },
                        onDelete = {
                            onDelete(
                                if (artist.id.isBlank()) {
                                    DownloadDeleteTarget.Songs(artist.albums.flatMap { album -> album.songs.map { it.songId } })
                                } else {
                                    DownloadDeleteTarget.Node(DownloadList.Artist, artist.id, artist.name, artist.bytes)
                                },
                            )
                        },
                    )
                }
                if (artistKey in expanded) {
                    artist.albums.forEach { album ->
                        val albumKey = "album:$artistKey:${album.id}:${album.name}"
                        item(key = albumKey) {
                            NodeRow(
                                name = album.name,
                                subtitle =
                                    pluralStringResource(
                                        R.plurals.downloads_songs_size,
                                        album.songs.size,
                                        album.songs.size,
                                        size(album.bytes),
                                    ),
                                art = {
                                    CoverArt(
                                        ref = coverArt(album.coverArt),
                                        name = album.name,
                                        modifier = Modifier.size(ART_SIZE).clip(RoundedCornerShape(8.dp)),
                                    )
                                },
                                expanded = albumKey in expanded,
                                indent = NESTED_INDENT,
                                onToggle = { expanded = expanded.toggle(albumKey) },
                                onDelete = {
                                    onDelete(
                                        if (album.id.isBlank()) {
                                            DownloadDeleteTarget.Songs(album.songs.map { it.songId })
                                        } else {
                                            DownloadDeleteTarget.Node(DownloadList.Album, album.id, album.name, album.bytes)
                                        },
                                    )
                                },
                            )
                        }
                        if (albumKey in expanded) {
                            items(album.songs, key = { "$albumKey:${it.songId}" }) { song ->
                                SongRow(
                                    song = song,
                                    loadEncoding = loadEncoding,
                                    onDelete = { onDelete(DownloadDeleteTarget.Songs(listOf(song.songId))) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private val ART_SIZE = 48.dp
private val NESTED_INDENT = 24.dp

private class BulkConfirm(
    @param:StringRes val title: Int,
    val message: String,
    @param:StringRes val confirmLabel: Int,
    @param:StringRes val dismissLabel: Int = R.string.actions_cancel,
    val onConfirm: () -> Unit,
)

@Composable
private fun SectionHeader(
    title: String,
    subtitle: String? = null,
    action: @Composable () -> Unit = {},
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 16.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        action()
    }
}

@Composable
private fun NodeRow(
    name: String,
    subtitle: String,
    art: @Composable () -> Unit,
    expanded: Boolean,
    indent: Dp,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingContent = {
            Box {
                art()
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.align(Alignment.BottomEnd).offset(x = 4.dp, y = 4.dp).size(20.dp),
                ) {
                    Icon(
                        if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.padding(2.dp),
                    )
                }
            }
        },
        trailingContent = {
            IconButton(onClick = onDelete) {
                Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.download_delete_all_of, name))
            }
        },
        modifier =
            Modifier
                .clickable(
                    onClickLabel = if (expanded) stringResource(R.string.collapse) else stringResource(R.string.expand),
                    onClick = onToggle,
                ).padding(start = indent),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun RequestRow(
    request: DownloadRequestNode,
    coverArt: (String?) -> CoverArtRef?,
    onCancel: () -> Unit,
) {
    val current = request.current
    ListItem(
        headlineContent = { Text(request.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Column {
                Text(
                    stringResource(
                        if (current.status ==
                            DownloadStatus.Running
                        ) {
                            R.string.downloads_request_current
                        } else {
                            R.string.downloads_request_waiting
                        },
                        current.title,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    pluralStringResource(R.plurals.downloads_request_count, request.total, request.done, request.total),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                LinearProgressIndicator(progress = { request.progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            }
        },
        leadingContent = {
            CoverArt(
                ref = coverArt(request.coverArt),
                name = request.name,
                modifier = Modifier.size(ART_SIZE).clip(if (request.list == DownloadList.Artist) CircleShape else RoundedCornerShape(8.dp)),
            )
        },
        trailingContent = {
            IconButton(onClick = onCancel) {
                Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.download_cancel_of, request.name))
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun UnfinishedRow(
    song: DownloadedSong,
    coverArt: (String?) -> CoverArtRef?,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
) {
    val running = song.status == DownloadStatus.Running
    ListItem(
        headlineContent = { Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Column {
                Text(
                    listOfNotNull(song.artistName, song.albumName).joinToString(" · "),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    songSubtitle(song, null),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = if (song.status == DownloadStatus.Failed) MaterialTheme.colorScheme.error else Color.Unspecified,
                )
                if (running) {
                    val progress = song.progress
                    val barModifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                    if (progress == null) {
                        LinearProgressIndicator(modifier = barModifier)
                    } else {
                        LinearProgressIndicator(progress = { progress }, modifier = barModifier)
                    }
                }
            }
        },
        leadingContent = {
            CoverArt(
                ref = coverArt(song.albumCoverArt),
                name = song.albumName ?: song.title,
                modifier = Modifier.size(ART_SIZE).clip(RoundedCornerShape(8.dp)),
            )
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (song.status == DownloadStatus.Failed) {
                    IconButton(onClick = onRetry) {
                        Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.retry_download))
                    }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.download_delete_of, song.title))
                    }
                } else {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.download_cancel_of, song.title))
                    }
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun SongRow(
    song: DownloadedSong,
    loadEncoding: suspend (DownloadedSong) -> AudioEncoding?,
    onDelete: () -> Unit,
) {
    var encoding by remember(song.songId) { mutableStateOf<AudioEncoding?>(null) }
    LaunchedEffect(song.songId) { encoding = loadEncoding(song) }
    ListItem(
        headlineContent = { Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(songSubtitle(song, encoding), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingContent = {
            Box(Modifier.width(ART_SIZE), contentAlignment = Alignment.Center) {
                Text(
                    song.track?.toString().orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        trailingContent = {
            IconButton(onClick = onDelete) {
                Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.download_delete_of, song.title))
            }
        },
        modifier = Modifier.padding(start = NESTED_INDENT),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun songSubtitle(
    song: DownloadedSong,
    encoding: AudioEncoding?,
): String {
    val size = size(song.size)
    val bitrate = encoding?.bitrate?.takeIf { it > 0 }
    val bitrateText = if (bitrate != null) stringResource(R.string.bitrate_value, bitrate / 1000) else null
    return when (song.status) {
        DownloadStatus.Completed -> {
            listOfNotNull(
                encoding?.format,
                bitrateText,
                size,
            ).joinToString(" · ")
        }

        DownloadStatus.Queued -> {
            stringResource(R.string.download_status_summary, stringResource(R.string.status_queued), size)
        }

        DownloadStatus.Running -> {
            stringResource(R.string.download_status_summary, stringResource(R.string.status_downloading), size)
        }

        DownloadStatus.Failed -> {
            stringResource(
                R.string.download_status_summary,
                stringResource(song.error?.messageRes ?: R.string.error_download_failed),
                size,
            )
        }
    }
}

@Composable
private fun size(bytes: Long): String = Formatter.formatFileSize(LocalContext.current, bytes)

private fun Set<String>.toggle(key: String): Set<String> = if (key in this) this - key else this + key
