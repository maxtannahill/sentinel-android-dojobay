package com.samourai.sentinel.ui.dojo.gapprobe

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.api.dojoSeenQuery
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.bitcoinj.params.TestNet3Params
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.java.KoinJavaComponent
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress

/**
 * Gap probe against a local mock Dojo: the request shape (GET /seen,
 * `addresses` only, never `pubkey`, `active` or `new`), reply parsing,
 * and how Dojo errors map to results.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GapProbeDojoTest {

    private lateinit var server: MockWebServer
    private lateinit var api: ApiService
    private val vpub = "vpub5Y6cjg78GGuNLsaPhmYsiw4gYX3HoQiRBiSwDaBXKUafCt9bNwWQiitDk5VZ5BVxYnQdwoTyXSs2JHRPAgjAvtbBrf8ZhDYe2jWAqvZVnsc"
    private val usedAddress = "tb1qd7spv5q28348xl4myc8zmh983w5jx32cjhkn97" // 0/1

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        DojoUtility.skipAsyncPayloadRead = true
        val prefs = PrefsUtil(app)
        prefs.enableTor = false
        prefs.testnet = true
        prefs.authorization = ""
        prefs.refreshToken = ""
        // Point both endpoints at the mock. SentinelState may still
        // think Tor is required from an earlier test's PrefsUtil, and
        // getAPIUrl then uses apiEndPointTor.
        val base = server.url("/").toString().trimEnd('/')
        prefs.apiEndPointTor = base
        prefs.apiEndPoint = base
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { SentinelCollectionStore() }
                    single { CollectionRepository() }
                    single { DojoUtility() }
                    single { ApiService() }
                },
            )
        }
        api = KoinJavaComponent.get(ApiService::class.java)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        DojoUtility.skipAsyncPayloadRead = false
        server.shutdown()
        stopKoin()
    }

    /** Answers every /seen with each asked address, true only for [used]. */
    private fun seenDispatcher(used: Set<String>) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val asked = request.requestUrl?.queryParameter("addresses").orEmpty().split("|")
            val body = asked.joinToString(",", "{", "}") { "\"$it\":${it in used}" }
            return MockResponse().setResponseCode(200).setBody(body)
        }
    }

    private fun probe(lookahead: Int, chunk: Int) = GapProbeRun(
        listOf(probeWindow(CHAIN_RECEIVE, 0, lookahead), probeWindow(CHAIN_CHANGE, 0, lookahead)),
        HdAddressDeriver(TestNet3Params.get(), vpub, AddressTypes.BIP84),
        DojoSeenSource { api.getSeen(it) },
        chunk,
    )

    private fun recorded(): List<RecordedRequest> = (0 until server.requestCount).map { server.takeRequest() }

    @Test
    fun `probe sends only GET seen with addresses and never pubkey`() = runBlocking {
        server.dispatcher = seenDispatcher(setOf(usedAddress))
        val result = probe(lookahead = 20, chunk = 7).run()

        assertEquals(GapProbeStatus.COMPLETE, result.status)
        assertEquals(1, result.receive.highestUsedIndex)
        assertEquals(listOf(usedAddress), result.used.map { it.address })

        val requests = recorded()
        // 20 per chain in chunks of 7 -> 3 + 3 requests.
        assertEquals(6, requests.size)
        for (r in requests) {
            assertEquals("GET", r.method)
            assertEquals("/seen", r.requestUrl!!.encodedPath)
            val names = r.requestUrl!!.queryParameterNames - "at"
            assertEquals(setOf("addresses"), names)
            val line = r.requestLine.lowercase()
            assertFalse(line, line.contains("pubkey"))
            assertFalse(line, line.contains("active="))
            assertFalse(line, line.contains("new="))
            assertEquals(0L, r.bodySize)
        }
    }

    @Test
    fun `a full chunk of bech32 addresses stays under the default request line limit`() {
        val d = HdAddressDeriver(TestNet3Params.get(), vpub, AddressTypes.BIP84)
        val chunk = (1000 until 1000 + GapProbeConfig.CHUNK_SIZE).map { d.address(0, it) }
        val url = "http://h${dojoSeenQuery(chunk)}".toHttpUrl()
        val target = url.encodedPath + "?" + url.encodedQuery
        // nginx default: 8 KB request line. Leave over 1 KB for the
        // method, the access token and the protocol.
        assertTrue("request target is ${target.length} bytes", target.length < 7 * 1024)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `seen query refuses anything that is not a plain address`() {
        dojoSeenQuery(listOf("tb1qabc&pubkey=02ab"))
    }

    @Test
    fun `seen reply parsing`() {
        val parsed = parseSeenReply("""{"tb1qa":true,"2Mb":false}""")
        assertEquals(mapOf("tb1qa" to AddressActivity(true), "2Mb" to AddressActivity(false)), parsed)
        assertTrue(parseSeenReply("{}").isEmpty())
    }

    @Test(expected = GapProbeBadReply::class)
    fun `seen reply with a non-boolean is refused`() {
        parseSeenReply("""{"tb1qa":"yes"}""")
    }

    @Test(expected = GapProbeBadReply::class)
    fun `seen reply that is not an object is refused`() {
        parseSeenReply("""["tb1qa"]""")
    }

    @Test
    fun `Dojo without seen endpoint is unsupported`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("Not found"))
        val result = probe(lookahead = 5, chunk = 5).run()
        assertEquals(GapProbeStatus.UNSUPPORTED, result.status)
        assertEquals(GapProbeUnsupported.Reason.NO_SEEN_ENDPOINT, (result.error as GapProbeUnsupported).reason)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `bitcoind-only Dojo is unsupported`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"status":"error","error":"Cannot use bitcoind as an importer"}""")
        )
        val result = probe(lookahead = 5, chunk = 5).run()
        assertEquals(GapProbeStatus.UNSUPPORTED, result.status)
        assertEquals(GapProbeUnsupported.Reason.NO_INDEXER, (result.error as GapProbeUnsupported).reason)
    }

    @Test
    fun `server error mid-way gives a partial result`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"$usedAddress":true}"""))
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"status":"error","error":"x"}"""))
        val result = probe(lookahead = 5, chunk = 5).run()
        assertEquals(GapProbeStatus.FAILED, result.status)
        assertEquals(500, (result.error as GapProbeHttpError).code)
        assertEquals(5, result.asked)
        assertEquals(4, result.receive.unknown)
        assertEquals(1, result.receive.highestUsedIndex)
        assertTrue(result.isPartial)
    }
}
