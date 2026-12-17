package com.samourai.sentinel.update

import com.samourai.sentinel.ui.dojo.TorIsolatedSocks
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket

class UpdaterNetworkTest {
    private val vectors = ReleaseVectorsTest.vectors
    private val throwaway = ReleaseVectorsTest.signerList(File(vectors, "signer-list.throwaway.json"))
    private val cert = "13c1193afeecc49d3cd146865fc015bae73008013b6b04429528993c59d4bac2"
    private val feb2027 = UtcTime.parse("2027-02-01T00:00:00Z") * 1000
    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() { server.shutdown() }

    /** Serves a vector directory by the mirror layout. */
    private class DirSource(val dir: File, val tag: String, val unreachable: Set<String> = emptySet()) : ReleaseSource {
        val requested = mutableListOf<String>()
        override suspend fun get(path: String, maxBytes: Int): Fetch {
            requested += path
            if (path in unreachable) return Fetch.Unreachable
            val name = path.substringAfterLast('/')
            val expectedDir = if (name.startsWith("UPDATE-NOTICE")) "/updates/stable/" else "/releases/$tag/"
            if (!path.startsWith(expectedDir)) return Fetch.NotFound
            val f = File(dir, name)
            if (!f.exists()) return Fetch.NotFound
            val b = f.readBytes()
            return if (b.size > maxBytes) Fetch.TooLarge else Fetch.Ok(b)
        }
    }

    private fun release(name: String) = File(vectors, "releases/$name")

    @Test fun fetcherGetsOnlyTheFixedPaths() = runBlocking {
        val src = DirSource(release("valid-2of3"), "v6.1.0")
        val files = UpdateFetcher.fetch(src, throwaway)
        assertTrue(src.requested.all { it.startsWith("/updates/stable/") || it.startsWith("/releases/v6.1.0/") })
        assertTrue(files.containsKey(UpdateNotice.FILE_NAME))
        assertTrue(files.containsKey("MESSAGE.txt"))
        assertTrue(files.containsKey("SHA256SUMS"))
    }

    @Test fun unreachableNoticeIsCouldntCheckAndNothingElseIsTried() = runBlocking {
        val src = DirSource(release("valid-2of3"), "v6.1.0", unreachable = setOf(ReleaseUrls.noticePath()))
        try { UpdateFetcher.fetch(src, throwaway); fail() } catch (e: MirrorUnreachableException) {}
        assertEquals(listOf(ReleaseUrls.noticePath()), src.requested)
    }

    @Test fun historicalTagStopsBeforeReleasePaths() = runBlocking {
        val src = DirSource(release("historical-uppercase-tag"), "V6.1.0")
        assertEquals("url-rule", ReleaseVectorsTest.outcome { runBlocking { UpdateFetcher.fetch(src, throwaway) } })
        assertTrue(src.requested.none { it.startsWith("/releases/") })
    }

    @Test fun totalCapIsEnforced() = runBlocking {
        val big = object : ReleaseSource {
            val caps = mutableListOf<Int>()
            override suspend fun get(path: String, maxBytes: Int): Fetch { caps += maxBytes; return Fetch.TooLarge }
        }
        assertEquals("size", ReleaseVectorsTest.outcome { runBlocking { UpdateFetcher.fetch(big, throwaway) } })
        assertEquals(UpdateNotice.CAP, big.caps.single())
        assertEquals(64 * 1024, UpdateFetcher.TOTAL_CAP)
    }

    private suspend fun check(name: String, store: UpdaterCoreTest.MemStore = UpdaterCoreTest.MemStore(), installed: Long = 60000000L, nowMs: Long = feb2027) =
        UpdateChecker.check(DirSource(release(name), "v6.1.0"), store, installed, cert, nowMs, throwaway).outcome

    @Test fun checkerOutcomes() = runBlocking {
        val store = UpdaterCoreTest.MemStore()
        assertEquals(CheckOutcome.UPDATE_AVAILABLE, check("valid-2of3", store))
        assertEquals("6.1.0", store.highestSeen)
        assertTrue(store.availableNotice!!.isNotEmpty())
        assertEquals(feb2027, store.lastCheckedAtMs)
        assertEquals(CheckOutcome.UP_TO_DATE, check("valid-2of3", installed = 60100000L))
        assertEquals(CheckOutcome.COULD_NOT_CONFIRM, check("expired", nowMs = UtcTime.parse("2027-07-14T12:00:00Z") * 1000))
        assertEquals(CheckOutcome.SIGNATURE_FAILED, check("one-signature"))
        assertEquals(CheckOutcome.UNLISTED_SIGNER, check("unlisted-code"))
        assertEquals(CheckOutcome.DIFFERENT_CERT, check("wrong-cert"))
        val unreachable = UpdateChecker.check(DirSource(release("valid-2of3"), "v6.1.0", setOf(ReleaseUrls.noticePath())),
            UpdaterCoreTest.MemStore(), 60000000L, cert, feb2027, throwaway).outcome
        assertEquals(CheckOutcome.MIRROR_UNREACHABLE, unreachable)
    }

    @Test fun failedCheckClearsTheOfferedUpdate() = runBlocking {
        val store = UpdaterCoreTest.MemStore()
        check("valid-2of3", store)
        check("one-signature", store)
        assertNull(store.availableNotice)
        assertEquals(CheckOutcome.SIGNATURE_FAILED.name, store.lastOutcome)
    }

    @Test fun requestsCarryOnlyTheFixedUserAgent() {
        server.enqueue(MockResponse().setBody("hello"))
        val r = OkHttpClient().newCall(UpdateHttp.request(server.url("/updates/stable/UPDATE-NOTICE.txt").toString())).execute()
        assertArrayEquals("hello".toByteArray(), (UpdateHttp.readCapped(r, 100) as Fetch.Ok).bytes)
        val req = server.takeRequest()
        assertEquals("Mozilla/5.0", req.getHeader("User-Agent"))
        assertEquals("/updates/stable/UPDATE-NOTICE.txt", req.path)
        val names = req.headers.names().map { it.lowercase() }.toSet()
        assertEquals(setOf("host", "connection", "accept-encoding", "user-agent"), names)
    }

    @Test fun readCappedStatuses() {
        val c = OkHttpClient.Builder().followRedirects(false).build()
        fun get(resp: MockResponse, cap: Int): Fetch { server.enqueue(resp); return UpdateHttp.readCapped(c.newCall(UpdateHttp.request(server.url("/x").toString())).execute(), cap) }
        assertTrue(get(MockResponse().setResponseCode(404), 10) is Fetch.NotFound)
        assertTrue(get(MockResponse().setResponseCode(500), 10) is Fetch.HttpError)
        assertTrue(get(MockResponse().setResponseCode(302).setHeader("Location", "http://example.com/"), 10) is Fetch.HttpError)
        assertTrue(get(MockResponse().setBody("x".repeat(11)), 10) is Fetch.TooLarge)
        assertTrue(get(MockResponse().setChunkedBody("x".repeat(11), 3), 10) is Fetch.TooLarge)
        assertTrue(get(MockResponse().setBody("x".repeat(10)), 10) is Fetch.Ok)
    }

    @Test fun onionSourceRefusesOtherHostsAndNeverFallsBack() = runBlocking {
        assertEquals("url-rule", ReleaseVectorsTest.outcome { OnionReleaseSource("github.com", { null }) })
        val host = "a".repeat(56) + ".onion"
        assertTrue(OnionReleaseSource(host, { null }).get(ReleaseUrls.noticePath(), 10) is Fetch.Unreachable)
        val closed = ServerSocket(0).let { val p = it.localPort; it.close(); p }
        var clients = 0
        val src = OnionReleaseSource(host, { Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", closed)) },
            { iso -> clients++; UpdateHttp.client(iso) })
        assertTrue(src.get(ReleaseUrls.noticePath(), 100) is Fetch.Unreachable)
        assertEquals(2, clients)
    }

    @Test fun downloadClientHasADeadlineInsteadOfTheCheckLimit() {
        val iso = TorIsolatedSocks(InetSocketAddress("127.0.0.1", 9), "token")
        val check = UpdateHttp.client(iso)
        assertEquals(120_000, check.callTimeoutMillis)
        val dl = UpdateHttp.downloadClient(iso)
        assertEquals(600_000, dl.callTimeoutMillis)
        assertEquals(120_000, dl.readTimeoutMillis)
        assertEquals(120_000, dl.writeTimeoutMillis)
        assertEquals(120_000, dl.connectTimeoutMillis)
        assertFalse(dl.followRedirects)
        assertFalse(dl.followSslRedirects)
        assertFalse(dl.retryOnConnectionFailure)
        assertEquals(Proxy.NO_PROXY, dl.proxy)
        assertTrue(dl.socketFactory === iso.socketFactory)
        assertTrue(dl.dns === iso.dns)
    }

    @Test fun downloadReusesTheCheckIsolationToken() = runBlocking {
        val host = "a".repeat(56) + ".onion"
        val closed = ServerSocket(0).let { val p = it.localPort; it.close(); p }
        val proxy = { Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", closed)) }
        val checkTokens = mutableListOf<String>()
        val check = OnionReleaseSource(host, proxy, { iso -> checkTokens += iso.isolationToken; UpdateHttp.client(iso) })
        assertNull(check.isolationToken)
        assertTrue(check.get(ReleaseUrls.noticePath(), 100) is Fetch.Unreachable)
        // The stalled first attempt is retried on fresh credentials; the check ends on the second token.
        assertEquals(2, checkTokens.toSet().size)
        assertEquals(checkTokens.last(), check.isolationToken)
        val downloadTokens = mutableListOf<String>()
        var checkClients = 0
        val download = OnionReleaseSource(host, proxy, { checkClients++; UpdateHttp.client(it) }, check.isolationToken,
            { iso -> downloadTokens += iso.isolationToken; UpdateHttp.downloadClient(iso) })
        val client = download.downloadClient()!!
        assertEquals(listOf(checkTokens.last()), downloadTokens)
        assertEquals(600_000, client.callTimeoutMillis)
        assertEquals(0, checkClients)
        // Without a check token, a download gets a token of its own; no proxy, no client.
        val fresh = OnionReleaseSource(host, proxy, downloadClientFor = { iso -> downloadTokens += iso.isolationToken; UpdateHttp.downloadClient(iso) })
        fresh.downloadClient()
        assertTrue(downloadTokens.last() != checkTokens.last())
        assertNull(OnionReleaseSource(host, { null }, isolationToken = "t").downloadClient())
    }

    private fun tmp(): File = File.createTempFile("apk", ".part").apply { delete(); deleteOnExit() }

    @Test fun downloadsCompleteFile() = runBlocking {
        server.enqueue(MockResponse().setBody("0123456789"))
        val f = ApkDownloader(OkHttpClient()).download(server.url("/a.apk").toString(), tmp(), 10)
        assertEquals("0123456789", f.readText())
    }

    @Test fun resumesWithRange() = runBlocking {
        val f = tmp().apply { writeText("01234") }
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 5-9/10").setBody("56789"))
        ApkDownloader(OkHttpClient()).download(server.url("/a.apk").toString(), f, 10)
        assertEquals("bytes=5-", server.takeRequest().getHeader("Range"))
        assertEquals("0123456789", f.readText())
    }

    @Test fun interruptedDownloadKeepsThePartialAndTheNextTryResumes() = runBlocking {
        val f = tmp()
        server.enqueue(MockResponse().setBody("01234"))
        val cut = try {
            ApkDownloader(OkHttpClient()).download(server.url("/a.apk").toString(), f, 10)
            null
        } catch (e: java.io.IOException) {
            e
        }
        assertEquals(CheckOutcome.DOWNLOAD_INTERRUPTED, DownloadFailure.outcome(cut!!))
        assertEquals("01234", f.readText())
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 5-9/10").setBody("56789"))
        ApkDownloader(OkHttpClient()).download(server.url("/a.apk").toString(), f, 10)
        server.takeRequest()
        assertEquals("bytes=5-", server.takeRequest().getHeader("Range"))
        assertEquals("0123456789", f.readText())
    }

    @Test fun downloadFailuresHaveTheirOwnOutcomes() {
        assertEquals(CheckOutcome.DOWNLOAD_INTERRUPTED, DownloadFailure.outcome(java.net.SocketTimeoutException("read timed out")))
        assertEquals(CheckOutcome.DOWNLOAD_INTERRUPTED, DownloadFailure.outcome(java.io.InterruptedIOException("timeout")))
        assertEquals(CheckOutcome.DOWNLOAD_INTERRUPTED, DownloadFailure.outcome(java.io.IOException("download incomplete")))
        val tooLarge = try { ReleaseError.APK_SIZE.fail("download is larger than APK bytes") } catch (e: ReleaseException) { e }
        assertEquals(CheckOutcome.DOWNLOAD_MISMATCH, DownloadFailure.outcome(tooLarge))
        try { DownloadFailure.outcome(IllegalStateException("not a download failure")); fail() } catch (e: IllegalStateException) {}
    }

    @Test fun timedOutDownloadIsInterruptedAndKeepsWhatArrived() = runBlocking {
        val f = tmp()
        server.enqueue(MockResponse().setBody("0123456789").throttleBody(5, 3, java.util.concurrent.TimeUnit.SECONDS))
        val client = OkHttpClient.Builder().readTimeout(500, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        val cut = try {
            ApkDownloader(client).download(server.url("/a.apk").toString(), f, 10)
            null
        } catch (e: java.io.IOException) {
            e
        }
        assertEquals(CheckOutcome.DOWNLOAD_INTERRUPTED, DownloadFailure.outcome(cut!!))
        assertTrue(f.exists())
        assertTrue(f.length() in 1L..9L)
    }

    @Test fun restartsWhenServerIgnoresRange() = runBlocking {
        val f = tmp().apply { writeText("XXXXX") }
        server.enqueue(MockResponse().setBody("0123456789"))
        ApkDownloader(OkHttpClient()).download(server.url("/a.apk").toString(), f, 10)
        assertEquals("0123456789", f.readText())
    }

    @Test fun stopsAndDeletesPastApkBytes() = runBlocking {
        val f = tmp()
        server.enqueue(MockResponse().setBody("0123456789AB"))
        assertEquals("apk-size", ReleaseVectorsTest.outcome { runBlocking { ApkDownloader(OkHttpClient()).download(server.url("/a.apk").toString(), f, 10) } })
        assertFalse(f.exists())
    }

    @Test fun rangeNotSatisfiableDeletesThePartial() = runBlocking {
        val f = tmp().apply { writeText("01234") }
        server.enqueue(MockResponse().setResponseCode(416))
        try { ApkDownloader(OkHttpClient()).download(server.url("/a.apk").toString(), f, 10); fail() } catch (e: java.io.IOException) {}
        assertFalse(f.exists())
    }

    @Test fun mirrorHostIsNotConfigured() {
        assertNull(UpdateMirror.configuredHost())
        assertEquals("a".repeat(56) + ".onion", UpdateMirror.configuredHost("a".repeat(56) + ".onion"))
        assertNull(UpdateMirror.configuredHost("example.com"))
    }
}
