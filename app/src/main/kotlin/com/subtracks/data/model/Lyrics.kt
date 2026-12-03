package com.subtracks.data.model

data class LyricsLine(
    val text: String,
    val startMs: Long? = null,
)

data class Lyrics(
    val synced: Boolean,
    val lang: String?,
    val offsetMs: Long = 0,
    val lines: List<LyricsLine>,
)
