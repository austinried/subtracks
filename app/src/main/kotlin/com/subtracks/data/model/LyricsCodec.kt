package com.subtracks.data.model

object LyricsCodec {
    private val timestamp = Regex("""^\[(\d+):(\d+)(?:[.:](\d+))?\]\s*""")

    fun encode(lyrics: Lyrics): String =
        if (lyrics.synced) {
            lyrics.lines.joinToString("\n") { line ->
                when (val start = line.startMs) {
                    null -> line.text
                    else -> "[${format(start)}]${line.text}"
                }
            }
        } else {
            lyrics.lines.joinToString("\n") { it.text }
        }

    fun decode(item: SongLyrics): Lyrics? {
        val lines =
            item.text
                .split("\n")
                .map { line ->
                    if (item.synced) {
                        val match = timestamp.find(line) ?: return@map LyricsLine(line)
                        LyricsLine(
                            text = line.substring(match.value.length).trim(),
                            startMs =
                                (match.groupValues[1].toLong() * 60_000) +
                                    match.groupValues[2]
                                        .padEnd(2, '0')
                                        .take(2)
                                        .toLong() * 1000 +
                                    match.groupValues[3]
                                        .padEnd(2, '0')
                                        .take(2)
                                        .toLong() * 10,
                        )
                    } else {
                        LyricsLine(line.trim())
                    }
                }
        val nonEmpty = lines.filter { it.text.isNotEmpty() }
        if (nonEmpty.isEmpty()) return null
        return Lyrics(
            synced = item.synced,
            lang = item.lang,
            offsetMs = item.offsetMs,
            lines = nonEmpty,
        )
    }

    fun activeLine(
        lines: List<LyricsLine>,
        offsetMs: Long,
        positionMs: Long,
    ): Int {
        // OpenSubsonic's offset is positive when the lyrics appear sooner.
        val playing = positionMs + offsetMs
        if (lines.isEmpty()) return -1
        var active = -1
        lines.forEachIndexed { index, line ->
            val start = line.startMs ?: return@forEachIndexed
            if (start <= playing) active = index
        }
        return active
    }

    private fun format(ms: Long): String {
        val totalSeconds = (ms / 1000).coerceAtLeast(0)
        val centis = (ms % 1000) / 10
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return "%d:%02d.%02d".format(minutes, seconds, centis)
    }
}
