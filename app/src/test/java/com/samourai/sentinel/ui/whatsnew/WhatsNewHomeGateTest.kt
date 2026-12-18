package com.samourai.sentinel.ui.whatsnew

import android.app.Application
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.MotionEvent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.BuildConfig
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.EntryActivity
import com.samourai.sentinel.ui.MigrationActivity
import com.samourai.sentinel.ui.TasksEntryActivity
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.home.HomeActivity
import com.samourai.sentinel.ui.tasks.TasksActivity
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import java.util.concurrent.Executor

/**
 * #772: the notes go through Home's own resume gate. A locked session,
 * the lock screen, migration, and the Tasks disguise never build the
 * dialog, and copying the address does not open a browser.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WhatsNewHomeGateTest {

    private val activities = LiveActivities()
    private lateinit var prefs: PrefsUtil
    private lateinit var access: AccessFactory
    private lateinit var db: SentinelRoomDb
    private var savedAdmitted = false
    private var clock = 1_000L
    private var homeController: ActivityController<HomeActivity>? = null
    private lateinit var notesCatalog: WhatsNewCatalog

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        access = AccessFactory.getInstance(app)
        savedAdmitted = access.isSessionAdmitted
        AccessFactory.resetProcessStateForTest()
        setAdmitted(false)
        AccessFactory.setClockForTest { clock }
        access.updatePin()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.hideAsTasks = false
        prefs.enableTor = false
        prefs.firstRun = false
        prefs.notificationPromptDone = true
        prefs.apiEndPoint = "http://example.onion"
        prefs.apiEndPointTor = "http://example.onion"
        prefs.lastSynced = System.currentTimeMillis()
        clearSeen(app)
        val direct = Executor { it.run() }
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(direct)
            .setTransactionExecutor(direct)
            .build()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { db }
                    single { db.txDao() }
                    single { db.utxoDao() }
                    single { db.utxoLabelDao() }
                    single { db.labelEntryDao() }
                    single { db.txEntropyDao() }
                    single { LabelRepository() }
                    single { FeeRepository() }
                    single { ExchangeRateRepository() }
                    single { TransactionsRepository() }
                },
            )
        }
        notesCatalog = WhatsNewCatalog.parse(
            """
            {"versions":[{"version":"${BuildConfig.VERSION_NAME}","entries":[
              "Send can pay more than one destination.",
              "The review names where a payment goes.",
              "A used address offers a fresh one."
            ]}]}
            """.trimIndent(),
        )
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            AccessFactory.resetProcessStateForTest()
            AccessFactory.setClockForTest(null)
            if (this::db.isInitialized) db.close()
            if (GlobalContext.getOrNull() != null) stopKoin()
            setAdmitted(savedAdmitted)
            if (this::prefs.isInitialized) {
                prefs.pinHash = ""
                prefs.pinKeyMaterial = ""
                prefs.pinEnabled = false
                prefs.apiEndPoint = null
                prefs.apiEndPointTor = null
            }
        }
    }

    @Test
    fun `an unlocked home shows the notes and copying them opens no browser`() {
        val home = launchHome(admitted = true)
        val dialog = home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG) as WhatsNewDialog?
        assertNotNull(dialog)
        dialog!!.requireDialog().findViewById<android.view.View>(com.samourai.sentinel.R.id.whats_new_copy)
            .performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val clip = home.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        assertEquals(true, clip.primaryClip?.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        assertNull(shadowOf(home).nextStartedActivity)
        assertNoViewIntent(home)
    }

    @Test
    fun `a locked session never shows the notes`() {
        prefs.pinHash = "stored-pin"
        setAdmitted(false)
        val bounced = activities.track(Robolectric.buildActivity(HomeActivity::class.java)).create().get()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(bounced.isFinishing)
        assertNull(bounced.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertEquals(EntryActivity::class.java.name, shadowOf(bounced).nextStartedActivity?.component?.className)

        setAdmitted(true)
        access.updatePin()
        val controller = activities.track(Robolectric.buildActivity(HomeActivity::class.java))
        val home = controller.create().get()
        clock += AccessFactory.TIMEOUT_DELAY + 1
        controller.start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertEquals(EntryActivity::class.java.name, shadowOf(home).nextStartedActivity?.component?.className)
        assertNull(WhatsNewStore(home).seenVersion())
    }

    @Test
    fun `pausing or locking closes the notes without counting as a dismissal`() {
        val home = launchHome(admitted = true)
        assertNotNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))

        homeController!!.pause()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertNull(WhatsNewStore(home).seenVersion())

        homeController!!.resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))

        prefs.pinHash = "stored-pin"
        clock += AccessFactory.TIMEOUT_DELAY + 1
        home.onUserInteraction()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertNull(WhatsNewStore(home).seenVersion())
        assertEquals(
            EntryActivity::class.java.name,
            shadowOf(home).nextStartedActivity?.component?.className,
        )
    }

    @Test
    fun `rotation keeps the popup open`() {
        val home = launchHome(admitted = true)
        assertNotNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        val recreated = homeController!!.recreate()
        homeController = recreated
        shadowOf(Looper.getMainLooper()).idle()
        val restored = recreated.get()
        assertNotNull(restored.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertNull(WhatsNewStore(restored).seenVersion())
    }

    @Test
    fun `unlocking back to home offers the notes again`() {
        val home = launchHome(admitted = true)
        assertNotNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        prefs.pinHash = "stored-pin"
        clock += AccessFactory.TIMEOUT_DELAY + 1
        home.onUserInteraction()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertNull(WhatsNewStore(home).seenVersion())

        access.updatePin()
        // A real unlock opens payload access before this screen resumes.
        access.payloadSession.resume()
        homeController!!.resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
    }

    @Test
    fun `a touch on the popup uses the same idle clock as the activity`() {
        prefs.pinHash = "stored-pin"
        val home = launchHome(admitted = true)
        val dialog = home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG) as WhatsNewDialog
        clock += AccessFactory.TIMEOUT_DELAY - 1_000
        dispatchDown(dialog)
        clock += AccessFactory.TIMEOUT_DELAY - 1_000
        assertTrue("a touch inside the window must refresh the idle clock", !access.isTimedOut)

        clock += 2_000
        dispatchDown(dialog)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertEquals(
            EntryActivity::class.java.name,
            shadowOf(home).nextStartedActivity?.component?.className,
        )
    }

    @Test
    fun `the lock screen, migration, and the tasks disguise do not build the dialog`() {
        prefs.pinHash = "stored-pin"
        listOf(
            EntryActivity::class.java,
            TasksEntryActivity::class.java,
            MigrationActivity::class.java,
            TasksActivity::class.java,
        ).forEach { kind ->
            val activity = activities.track(Robolectric.buildActivity(kind)).setup().get()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(activity.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        }
    }

    private fun launchHome(admitted: Boolean): HomeActivity {
        setAdmitted(admitted)
        if (admitted) access.updatePin()
        val controller = activities.track(Robolectric.buildActivity(HomeActivity::class.java))
        homeController = controller
        val activity = controller.create().get()
        activity.whatsNewCatalog = { notesCatalog }
        activity.whatsNewInstallKind = { InstallKind.UPGRADE }
        if (admitted) controller.start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }

    private fun dispatchDown(dialog: WhatsNewDialog) {
        val down = MotionEvent.obtain(clock, clock, MotionEvent.ACTION_DOWN, 24f, 24f, 0)
        dialog.requireDialog().window!!.decorView.dispatchTouchEvent(down)
        down.recycle()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun assertNoViewIntent(home: HomeActivity) {
        val started = shadowOf(home).nextStartedActivity
        if (started != null) {
            assertTrue(started.action != Intent.ACTION_VIEW)
        }
    }

    private fun clearSeen(context: Context) {
        context.getSharedPreferences(WhatsNewStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun setAdmitted(value: Boolean) {
        val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
        field.isAccessible = true
        field.setBoolean(null, value)
    }
}
