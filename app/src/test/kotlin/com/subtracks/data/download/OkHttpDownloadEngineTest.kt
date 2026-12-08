package com.subtracks.data.download

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.awaitUntil
import com.subtracks.data.model.DownloadError
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class OkHttpDownloadEngineTest {
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var server: MockWebServer
    private lateinit var engine: OkHttpDownloadEngine

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        root = File(context.cacheDir, "engine-${System.nanoTime()}")
        server = MockWebServer()
        server.start()
        engine = engine()
    }

    @After
    fun tearDown() {
        engine.close()
        server.shutdown()
        root.deleteRecursively()
    }

    @Test
    fun aCompletedTransferWritesItsPayloadUnderTheRequestedPath() {
        server.enqueue(MockResponse().setBody("audio"))

        val id = enqueue("1/s1")

        await { engine.download(id)?.status == EngineStatus.Completed }
        assertTrue(id < 0)
        assertEquals("audio", root.resolve("1/s1").readText())
        assertEquals(5L, engine.download(id)?.bytes)
        assertEquals(5L, engine.download(id)?.total)
    }

    @Test
    fun cancellingMidTransferRemovesThePartialFile() {
        val release = CountDownLatch(1)
        val socket = ServerSocket(0)
        val responder =
            thread(isDaemon = true) {
                socket.accept().use { connection ->
                    val reader = connection.getInputStream().bufferedReader()
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    connection.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\nConnection: close\r\n\r\nabc".toByteArray())
                        flush()
                    }
                    release.await(5, TimeUnit.SECONDS)
                }
            }
        try {
            val id = engine.enqueue(EngineRequest("http://127.0.0.1:${socket.localPort}/track", "1/s1", "Song"))
            await { (engine.download(id)?.bytes ?: 0) == 3L }
            assertTrue(root.resolve("1/s1").exists())

            engine.cancel(listOf(id))

            assertNull(engine.download(id))
            assertFalse(root.resolve("1/s1").exists())
        } finally {
            release.countDown()
            socket.close()
            responder.join(5_000)
        }
        assertFalse(root.resolve("1/s1").exists())
    }

    @Test
    fun aRefusedResponseFailsWithoutWritingAFile() {
        server.enqueue(MockResponse().setResponseCode(401))

        val id = enqueue("1/s1")

        await { engine.download(id)?.status == EngineStatus.Failed }
        assertEquals(DownloadError.ServerRefused, engine.download(id)?.error)
        assertFalse(root.resolve("1/s1").exists())
    }

    @Test
    fun aTransientFailureIsRetriedFromZero() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(MockResponse().setBody("audio"))

        val id = enqueue("1/s1")

        await { engine.download(id)?.status == EngineStatus.Completed }
        assertEquals(2, server.requestCount)
        assertEquals("audio", root.resolve("1/s1").readText())
    }

    @Test
    fun aServerErrorIsRetriedBeforeItFails() {
        val requests = AtomicInteger()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.incrementAndGet()
                    return MockResponse().setResponseCode(500)
                }
            }

        val id = enqueue("1/s1")

        await { engine.download(id)?.status == EngineStatus.Failed }
        assertEquals(3, requests.get())
        assertEquals(DownloadError.ServerError, engine.download(id)?.error)
    }

    @Test
    fun anEmptyPayloadFails() {
        server.enqueue(MockResponse().setBody(""))

        val id = enqueue("1/s1")

        await { engine.download(id)?.status == EngineStatus.Failed }
        assertEquals(DownloadError.ServerError, engine.download(id)?.error)
    }

    @Test
    fun aKnownPayloadThatDoesNotFitFailsWithNoSpace() {
        server.enqueue(MockResponse().setBody("audio"))
        engine.close()
        engine = engine(availableBytes = { 0 })

        val id = enqueue("1/s1")

        await { engine.download(id)?.status == EngineStatus.Failed }
        assertEquals(DownloadError.NoSpace, engine.download(id)?.error)
        assertFalse(root.resolve("1/s1").exists())
    }

    @Test
    fun anUnexpectedFailureIsNotRetried() {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody("audio")
            }
        engine.close()
        engine = engine(availableBytes = { throw IllegalStateException("statfs") })

        val id = enqueue("1/s1")

        await { engine.download(id)?.status == EngineStatus.Failed }
        Thread.sleep(200)
        assertEquals(1, server.requestCount)
        assertEquals(DownloadError.Failed, engine.download(id)?.error)
    }

    @Test
    fun aSlowTransferOutlastsTheBaseClientCallTimeout() {
        server.enqueue(MockResponse().setBody("audio-bytes").throttleBody(3, 300, TimeUnit.MILLISECONDS))
        engine.close()
        engine = engine(http = OkHttpClient.Builder().callTimeout(300, TimeUnit.MILLISECONDS).build())

        val id = enqueue("1/s1")

        await { engine.download(id)?.status.let { it == EngineStatus.Completed || it == EngineStatus.Failed } }
        assertEquals(EngineStatus.Completed, engine.download(id)?.status)
        assertEquals("audio-bytes", root.resolve("1/s1").readText())
    }

    @Test
    fun aTransferMakesNoAttemptUntilTheNetworkIsAllowed() {
        server.enqueue(MockResponse().setBody("audio"))
        val allowed = MutableStateFlow(false)
        val attempts = AtomicInteger()
        engine.close()
        engine =
            engine(
                http =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { chain ->
                            attempts.incrementAndGet()
                            chain.proceed(chain.request())
                        }.build(),
                networkAllowed = allowed,
            )

        val id = enqueue("1/s1")
        Thread.sleep(300)

        assertEquals(0, attempts.get())
        assertEquals(EngineStatus.Pending, engine.download(id)?.status)
        allowed.value = true
        await { engine.download(id)?.status == EngineStatus.Completed }
        assertEquals(1, attempts.get())
    }

    @Test
    fun networkLossesPauseATransferWithoutUsingItsRetries() {
        repeat(PAUSES) { server.enqueue(MockResponse().setBody("audio-bytes").throttleBody(2, 200, TimeUnit.MILLISECONDS)) }
        server.enqueue(MockResponse().setBody("audio-bytes"))
        val allowed = MutableStateFlow(true)
        engine.close()
        engine = engine(networkAllowed = allowed)

        val id = enqueue("1/s1")
        repeat(PAUSES) {
            await { (engine.download(id)?.bytes ?: 0) > 0 }
            allowed.value = false
            await { engine.download(id)?.status == EngineStatus.Pending }
            assertNull(engine.download(id)?.error)
            allowed.value = true
        }

        await { engine.download(id)?.status.let { it == EngineStatus.Completed || it == EngineStatus.Failed } }
        assertEquals(EngineStatus.Completed, engine.download(id)?.status)
        assertEquals(PAUSES + 1, server.requestCount)
        assertEquals("audio-bytes", root.resolve("1/s1").readText())
    }

    @Test
    fun aDisallowedNetworkPausesEveryRunningTransferAtOnce() {
        repeat(MAX_PARALLEL) { server.enqueue(MockResponse().setBody("audio-bytes").throttleBody(1, 500, TimeUnit.MILLISECONDS)) }
        val allowed = MutableStateFlow(true)
        engine.close()
        engine = engine(networkAllowed = allowed)

        val ids = (1..MAX_PARALLEL).map { enqueue("1/s$it") }
        await { ids.all { (engine.download(it)?.bytes ?: 0) > 0 } }
        allowed.value = false
        Thread.sleep(1_000)

        assertEquals(List(MAX_PARALLEL) { EngineStatus.Pending }, ids.map { engine.download(it)?.status })
    }

    @Test
    fun aSocketErrorThatBeatsTheConnectivityCallbackIsAWaitNotARetry() {
        val allowed = MutableStateFlow(true)
        val blips = AtomicInteger()
        server.enqueue(MockResponse().setBody("audio"))
        engine.close()
        engine =
            engine(
                http =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { chain ->
                            if (blips.getAndIncrement() < PAUSES) {
                                thread(isDaemon = true) {
                                    Thread.sleep(50)
                                    allowed.value = false
                                    Thread.sleep(300)
                                    allowed.value = true
                                }
                                throw IOException("connection reset")
                            }
                            chain.proceed(chain.request())
                        }.build(),
                networkAllowed = allowed,
                retryDelayMs = { 200 },
            )

        val id = enqueue("1/s1")

        await { engine.download(id)?.status.let { it == EngineStatus.Completed || it == EngineStatus.Failed } }
        assertEquals(EngineStatus.Completed, engine.download(id)?.status)
        assertEquals(PAUSES + 1, blips.get())
    }

    @Test
    fun concurrentTransfersIntoANewDirectoryAllSucceed() {
        val arrived = CyclicBarrier(MAX_PARALLEL)
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody("audio")
            }
        engine.close()
        engine =
            engine(
                http =
                    OkHttpClient
                        .Builder()
                        .addNetworkInterceptor { chain ->
                            val response = chain.proceed(chain.request())
                            arrived.await(5, TimeUnit.SECONDS)
                            response
                        }.build(),
            )

        val ids = (1..MAX_PARALLEL).map { enqueue("7/s$it") }

        await { ids.all { engine.download(it)?.status.let { s -> s == EngineStatus.Completed || s == EngineStatus.Failed } } }
        assertEquals(List(MAX_PARALLEL) { EngineStatus.Completed }, ids.map { engine.download(it)?.status })
    }

    @Test
    fun aMissingDirectoryIsCreatedBeforeFreeSpaceIsChecked() {
        server.enqueue(MockResponse().setBody("audio"))
        engine.close()
        engine =
            engine(availableBytes = { dir ->
                require(dir.exists())
                Long.MAX_VALUE
            })

        val id = enqueue("9/s1")

        await { engine.download(id)?.status.let { it == EngineStatus.Completed || it == EngineStatus.Failed } }
        assertEquals(EngineStatus.Completed, engine.download(id)?.status)
    }

    private companion object {
        const val PAUSES = 3
        const val MAX_PARALLEL = 3
    }

    private fun engine(
        availableBytes: (File) -> Long = { Long.MAX_VALUE },
        http: OkHttpClient = OkHttpClient(),
        networkAllowed: MutableStateFlow<Boolean> = MutableStateFlow(true),
        retryDelayMs: (Int) -> Long = { 0 },
    ): OkHttpDownloadEngine =
        OkHttpDownloadEngine(
            http,
            root,
            context,
            networkAllowed = networkAllowed,
            availableBytes = availableBytes,
            retryDelayMs = retryDelayMs,
        )

    private fun enqueue(path: String): Long = engine.enqueue(EngineRequest(server.url("/track").toString(), path, "Song"))

    private fun await(predicate: () -> Boolean) = awaitUntil("waiting for the transfer", predicate)
}
