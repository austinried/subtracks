package com.subtracks.data.source.subsonic

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class SubsonicLyricsIntegrationTest(
    private val server: TestServer,
) {
    @Test
    fun lyricsAreEitherAbsentOrWellFormed() =
        runBlocking {
            val source = TestServers.source(server)
            val song =
                source
                    .songs()
                    .toList()
                    .flatten()
                    .first()

            // The reference library carries no lyrics, so an empty result is expected, but the
            // contract (empty lyricsList or structured lines) has to hold on every server.
            val lyrics = source.songLyrics(song.id, song.artist, song.title)
            lyrics?.let { assertTrue("$server returned lyrics with no lines", it.lines.isNotEmpty()) }
        }

    @Test
    fun songLyricsExtensionIsAdvertisedOnTheReferenceServer() {
        val request =
            Request
                .Builder()
                .url(TestServers.client(server).uri("getOpenSubsonicExtensions").toString())
                .build()
        val body = OkHttpClient().newCall(request).execute().use { it.body.string() }

        if (server.name == "lms") {
            assertTrue("$server should advertise the songLyrics extension", body.contains("songLyrics"))
        }
    }
}
