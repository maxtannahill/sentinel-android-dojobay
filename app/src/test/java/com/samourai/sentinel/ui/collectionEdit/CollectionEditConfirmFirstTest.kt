package com.samourai.sentinel.ui.collectionEdit

import android.app.Application
import android.content.Intent
import android.widget.EditText
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * A key added on the collection edit screen reaches the Dojo only once
 * the collection that holds it has been written. Opening the screen,
 * adding a key to the draft and backing out send nothing, and a saved
 * key is registered exactly once.
 *
 * The Dojo is a [MockWebServer] on loopback that counts every request,
 * so a registration, a refresh or any other call that carries the key
 * would show up here. The keys are public test vectors.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CollectionEditConfirmFirstTest {

    private data class Hit(val method: String, val path: String, val body: String)

    private val activities = LiveActivities()
    private val seen = CopyOnWriteArrayList<Hit>()

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var repository: CollectionRepository
    private var savedAdmitted = false

    @Before
    fun setUp() {
        seen.clear()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += Hit(request.method.orEmpty(), request.path.orEmpty(), request.body.readUtf8())
                return MockResponse().setResponseCode(200).setBody("""{"status":"ok"}""")
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        if (GlobalContext.getOrNull() != null) {
            stopKoin()
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val access = AccessFactory.getInstance(app)
        savedAdmitted = access.isSessionAdmitted
        access.admitSession()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.enableTor = false
        prefs.testnet = false
        prefs.authorization = ""
        prefs.refreshToken = ""
        repository = CollectionRepository()
        PubKeyRequests.clear()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { repository }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                }
            )
        }
        prefs.apiEndPoint = server.url("/").toString().trimEnd('/')
        prefs.apiEndPointTor = null
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            server.shutdown()
            if (GlobalContext.getOrNull() != null) {
                stopKoin()
            }
            PubKeyRequests.clear()
            val app = ApplicationProvider.getApplicationContext<Application>()
            val access = AccessFactory.getInstance(app)
            if (savedAdmitted) access.admitSession() else {
                val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
                field.isAccessible = true
                field.setBoolean(null, false)
            }
        }
    }

    @Test
    fun `opening with a new key sends nothing to the Dojo`() {
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(Intent().putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token))
        settle()
        assertEquals(1, editor(activity).pendingImportCount())
        assertEquals(0, editor(activity).importsRequested)
        assertEquals(emptyList<Hit>(), seen.toList())
    }

    @Test
    fun `opening an existing collection with a new key sends nothing to the Dojo`() {
        val id = storedCollection()
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        settle()
        assertEquals(1, editor(activity).pendingImportCount())
        assertEquals(emptyList<Hit>(), seen.toList())
    }

    @Test
    fun `typing a name and waiting still sends nothing`() {
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(Intent().putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token))
        activity.findViewById<EditText>(R.id.collectionEdiText).setText("Fresh wallet")
        settle()
        assertEquals(emptyList<Hit>(), seen.toList())
        assertEquals(0, repository.collectionsSnapshot().size)
    }

    @Test
    fun `save of a new collection registers the key exactly once`() {
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(Intent().putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token))
        activity.findViewById<EditText>(R.id.collectionEdiText).setText("Fresh wallet")
        assertEquals(emptyList<Hit>(), seen.toList())

        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()

        val posts = xpubPosts()
        assertEquals(1, posts.size)
        assertTrue(posts[0].body, posts[0].body.contains("segwit=BIP84"))
        assertTrue(posts[0].body, posts[0].body.contains("type=restore"))
        assertEquals(1, editor(activity).importsRequested)
        assertEquals(0, editor(activity).pendingImportCount())

        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()
        assertEquals(1, xpubPosts().size)
    }

    @Test
    fun `save of an existing collection registers only the added key`() {
        val id = storedCollection()
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        settle()
        assertEquals(emptyList<Hit>(), seen.toList())

        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()

        val posts = xpubPosts()
        assertEquals(1, posts.size)
        assertTrue(posts[0].body, posts[0].body.contains("xpub=" + KEY_ADDED))
        assertEquals(
            listOf("zpub-1", "zpub-2", KEY_ADDED),
            repository.findById(id)!!.pubs.map { it.pubKey }
        )
    }

    @Test
    fun `back after adding a key sends nothing and stores nothing`() {
        val id = storedCollection()
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val controller = controllerFor(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        val activity = controller.get()
        ShadowLooper.idleMainLooper()
        dismissSheets(activity)
        activity.onBackPressed()
        ShadowLooper.idleMainLooper()
        assertTrue(activity.isFinishing)
        controller.pause().stop().destroy()
        settle()

        assertEquals(emptyList<Hit>(), seen.toList())
        assertEquals(listOf("zpub-1", "zpub-2"), repository.findById(id)!!.pubs.map { it.pubKey })
        assertEquals(0, editor(activity).importsRequested)
    }

    @Test
    fun `back out of a new collection sends nothing`() {
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val controller = controllerFor(Intent().putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token))
        val activity = controller.get()
        ShadowLooper.idleMainLooper()
        dismissSheets(activity)
        activity.onBackPressed()
        ShadowLooper.idleMainLooper()
        controller.pause().stop().destroy()
        settle()

        assertEquals(emptyList<Hit>(), seen.toList())
        assertEquals(0, repository.collectionsSnapshot().size)
    }

    @Test
    fun `a key removed before it was stored is never sent`() {
        val id = storedCollection()
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        val vm = editor(activity)
        assertEquals(3, vm.getPubKeys().value!!.size)
        vm.removePubKey(2)
        ShadowLooper.idleMainLooper()
        assertEquals(0, vm.pendingImportCount())

        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()
        assertEquals(emptyList<Hit>(), seen.toList())
    }

    @Test
    fun `the label dialog save that stores the key registers it`() {
        val id = storedCollection()
        val key = newKey(AddressTypes.BIP84)
        val token = PubKeyRequests.put(key)
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        assertEquals(emptyList<Hit>(), seen.toList())

        key.label = "Savings"
        editor(activity).updateKey(2, key)
        awaitRegistrations(activity)
        settle()

        assertEquals(1, xpubPosts().size)
        assertEquals(listOf("zpub-1", "zpub-2", KEY_ADDED), repository.findById(id)!!.pubs.map { it.pubKey })
    }

    @Test
    fun `recreation before save keeps the key queued and sends nothing`() {
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val controller = controllerFor(Intent().putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token))
        ShadowLooper.idleMainLooper()
        PubKeyRequests.putAt(token, newKey(AddressTypes.BIP84))
        val recreated = controller.recreate()
        ShadowLooper.idleMainLooper()
        val again = recreated.get()
        settle()

        assertEquals(1, editor(again).pendingImportCount())
        assertEquals(emptyList<Hit>(), seen.toList())

        again.findViewById<EditText>(R.id.collectionEdiText).setText("Fresh wallet")
        assertTrue(tapSave(again))
        awaitRegistrations(again)
        settle()
        assertEquals(1, xpubPosts().size)
    }

    @Test
    fun `a bip44 key and a loose address keep their registration arguments`() {
        val vm = CollectionEditViewModel()
        val sent = ArrayList<PubKeyModel>()
        vm.importSink = { sent += it }
        val bip44 = PubKeyModel(pubKey = KEY_ADDED, label = "Old", type = AddressTypes.BIP44)
        val address = PubKeyModel(pubKey = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx", label = "Addr", type = AddressTypes.ADDRESS)
        vm.queueImport(bip44)
        vm.queueImport(address)
        vm.setCollection(PubKeyCollection())
        vm.setPubKeys(arrayListOf(bip44, address))
        ShadowLooper.idleMainLooper()
        assertTrue(sent.isEmpty())
        assertTrue(vm.save("Mixed"))
        assertEquals(listOf(bip44, address), sent)
        assertEquals(2, vm.importsRequested)
        assertTrue(vm.save("Mixed"))
        assertEquals(2, sent.size)
    }

    @Test
    fun `a stored key stays queued until a sink is attached`() {
        val vm = CollectionEditViewModel()
        val key = newKey(AddressTypes.BIP84)
        vm.queueImport(key)
        vm.setCollection(PubKeyCollection())
        vm.setPubKeys(arrayListOf(key))
        ShadowLooper.idleMainLooper()
        assertTrue(vm.save("Fresh"))
        assertEquals(1, vm.pendingImportCount())
        val sent = ArrayList<PubKeyModel>()
        vm.importSink = { sent += it }
        assertFalse(sent.isNotEmpty())
        assertTrue(vm.save("Fresh"))
        assertEquals(listOf(key), sent)
        assertEquals(0, vm.pendingImportCount())
    }

    @Test
    fun `importXpub and importAddress outside the editor still send at once`() {
        val api = org.koin.java.KoinJavaComponent.get<ApiService>(ApiService::class.java)
        runBlocking {
            api.importXpub(KEY_ADDED, "bip84").close()
            api.importXpub(KEY_ADDED, "44").close()
            api.importAddress("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx").close()
        }
        val posts = xpubPosts()
        assertEquals(3, posts.size)
        assertTrue(posts[0].body, posts[0].body.contains("segwit=bip84"))
        assertTrue(posts[1].body, posts[1].body.contains("segwit=&") || posts[1].body.contains("segwit=&type"))
        assertFalse(posts[2].body, posts[2].body.contains("segwit"))
    }

    private fun xpubPosts(): List<Hit> =
        seen.filter { it.method == "POST" && it.path.substringBefore("?").endsWith("/xpub") }

    private fun settle() {
        ShadowLooper.idleMainLooper()
        // A refresh or any other call would be launched on the app scope;
        // give it time to reach the server before the count is read.
        Thread.sleep(400)
        ShadowLooper.idleMainLooper()
    }

    private fun awaitRegistrations(activity: CollectionEditActivity) {
        runBlocking { editor(activity).registrationsInFlight().joinAll() }
    }

    private fun newKey(type: AddressTypes) =
        PubKeyModel(pubKey = KEY_ADDED, label = "New", type = type)

    private fun storedCollection(): String {
        val collection = PubKeyCollection(
            collectionLabel = "Cold storage",
            pubs = arrayListOf(
                PubKeyModel(pubKey = "zpub-1", label = "Savings", type = AddressTypes.BIP84),
                PubKeyModel(pubKey = "zpub-2", label = "Travel", type = AddressTypes.BIP84)
            )
        )
        repository.addNew(collection)
        return collection.id
    }

    private fun controllerFor(intent: Intent): ActivityController<CollectionEditActivity> =
        activities.track(Robolectric.buildActivity(CollectionEditActivity::class.java, intent)).setup()

    private fun open(intent: Intent): CollectionEditActivity {
        val activity = controllerFor(intent).get()
        ShadowLooper.idleMainLooper()
        assertFalse(activity.isFinishing)
        return activity
    }

    private fun editor(activity: CollectionEditActivity): CollectionEditViewModel =
        ViewModelProvider(activity)[CollectionEditViewModel::class.java]

    private fun dismissSheets(activity: CollectionEditActivity) {
        val manager = activity.supportFragmentManager
        manager.executePendingTransactions()
        manager.fragments.toList().forEach { fragment ->
            if (fragment is androidx.fragment.app.DialogFragment) {
                fragment.dismissAllowingStateLoss()
            }
        }
        ShadowLooper.idleMainLooper()
    }

    private fun tapSave(activity: CollectionEditActivity): Boolean {
        val item = shadowOf(activity).optionsMenu.findItem(R.id.saveCollectionMenuItem)
        return activity.onOptionsItemSelected(item)
    }

    private companion object {
        // A public test-vector key with no funds.
        const val KEY_ADDED =
            "xpub6CUGRUonZSQ4TWtTMmzXdrXDtypWKiKrhko4egpiMZbpiaQL2jkwSB1icqYh2cfDfVxdx4df189oLKnC5fSwqPfgyP3hooxujYzAu3fDVmz"
    }
}
