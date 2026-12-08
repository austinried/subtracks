package com.subtracks.data.download

import com.subtracks.data.source.subsonic.TestServer
import com.subtracks.data.source.subsonic.TestServers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.nio.file.Files

@RunWith(Parameterized::class)
class DownloadEngineIntegrationTest(
    private val server: TestServer,
) {
    @Test
    fun downloadsOriginalAudioToDisk() =
        runBlocking {
            val source = TestServers.source(server)
            val song =
                source
                    .songs()
                    .toList()
                    .flatten()
                    .first()
            val root = Files.createTempDirectory("subtracks-download").toFile()
            val engine = OkHttpDownloadEngine(OkHttpClient(), root, context = null, availableBytes = { Long.MAX_VALUE })
            try {
                val id = engine.enqueue(EngineRequest(source.downloadUri(song.id).toString(), "1/${song.id}", song.title))

                withTimeout(60_000) {
                    while (true) {
                        when (engine.download(id)?.status) {
                            EngineStatus.Completed -> break
                            EngineStatus.Failed -> error("$server: download failed: ${engine.download(id)?.error}")
                            else -> delay(50)
                        }
                    }
                }

                val payload = root.resolve("1/${song.id}")
                assertTrue("$server: ${payload.length()} bytes", payload.length() > 1000)
                assertTrue("$server: download was not audio", payload.looksLikeAudio())
            } finally {
                engine.close()
                root.deleteRecursively()
            }
        }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun servers(): List<Array<Any>> = TestServers.all.map { arrayOf<Any>(it) }
    }
}
