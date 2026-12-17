package com.samourai.sentinel.update

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.samourai.sentinel.tor.TorUsers
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.io.File
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class UpdaterPlatformTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val root = ReleaseVectorsTest.root

    @Test fun prefsStoreRoundTripsAndDefaultsToAutoChecksOn() {
        val prefs = app.getSharedPreferences("updater-test", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        val s = PrefsUpdateStateStore(prefs)
        assertTrue(s.autoChecks)
        assertNull(s.highestSeen)
        s.highestSeen = "6.1.0"; s.lastIssuedEpochSeconds = 5L; s.pendingInstallVersionCode = 60100000L
        s.availableNotice = "n"; s.autoChecks = false
        val again = PrefsUpdateStateStore(prefs)
        assertEquals("6.1.0", again.highestSeen)
        assertEquals(5L, again.lastIssuedEpochSeconds)
        assertEquals(60100000L, again.pendingInstallVersionCode)
        assertFalse(again.autoChecks)
        again.availableNotice = null
        assertFalse(prefs.contains("available_notice"))
        assertEquals("sentinel_updater", PrefsUpdateStateStore.FILE)
    }

    @Test fun certDigestsAndSigningFlags() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", PackageSigning.certSha256("abc".toByteArray()))
        @Suppress("DEPRECATION")
        assertEquals(PackageManager.GET_SIGNATURES, PackageSigning.signingFlag(27))
        assertEquals(PackageManager.GET_SIGNING_CERTIFICATES, PackageSigning.signingFlag(28))
        val single = PackageSigning.toArchiveInfo("p", 1, false, listOf("b".toByteArray()), listOf("a".toByteArray(), "b".toByteArray()))
        assertEquals(listOf(PackageSigning.certSha256("b".toByteArray())), single.signers)
        assertEquals(2, single.lineage.size)
        assertFalse(single.multipleSigners)
        val multi = PackageSigning.toArchiveInfo("p", 1, true, listOf("a".toByteArray(), "b".toByteArray()), listOf("a".toByteArray()))
        assertEquals(2, multi.signers.size)
        assertTrue(multi.lineage.isEmpty())
        assertTrue(multi.multipleSigners)
        assertTrue(PackageSigning.toArchiveInfo("p", 1, false, listOf("a".toByteArray(), "b".toByteArray()), emptyList()).multipleSigners)
    }

    @Test fun archiveReaderReturnsNullForNonApk() {
        val f = File.createTempFile("notapk", ".apk").apply { writeText("not an apk"); deleteOnExit() }
        assertNull(PackageSigning.archiveInfo(app.packageManager, f))
    }

    @Test fun installedReaderHandlesMissingPackage() {
        assertNull(PackageSigning.installed(app.packageManager, "com.example.missing"))
    }

    @Test fun statusIntentIsExplicitAndMutable() {
        val i = UpdateInstaller.statusIntent(app)
        assertEquals(UpdateInstaller.ACTION_STATUS, i.action)
        assertEquals(app.packageName, i.getPackage())
        assertEquals(UpdateInstallReceiver::class.java.name, i.component!!.className)
        assertEquals(0, UpdateInstaller.statusFlags(30) and PendingIntent.FLAG_MUTABLE)
        assertTrue(UpdateInstaller.statusFlags(31) and PendingIntent.FLAG_UPDATE_CURRENT != 0)
        assertEquals(Build.VERSION.SDK_INT >= 31, UpdateInstaller.statusFlags(31) and PendingIntent.FLAG_MUTABLE != 0)
        assertEquals(0, UpdateInstaller.statusFlags(34) and PendingIntent.FLAG_IMMUTABLE)
    }

    @Test fun sessionParamsRequireUserAction() {
        val p = UpdateInstaller.sessionParams(app, 10)
        if (Build.VERSION.SDK_INT >= 31) {
            val f = PackageInstaller.SessionParams::class.java.getDeclaredField("requireUserAction").apply { isAccessible = true }
            assertEquals(PackageInstaller.SessionParams.USER_ACTION_REQUIRED, f.getInt(p))
        }
        val src = File(root, "app/src/main/java/com/samourai/sentinel/update").listFiles()!!.joinToString { it.readText() }
        assertFalse(src.contains("USER_ACTION_NOT_REQUIRED"))
    }

    private fun dirWithApk(): File = File(app.noBackupFilesDir, "updates-check").apply {
        mkdirs(); File(this, "Sentinel_v6.1.0_production.apk").writeText("x")
    }

    @Test fun receiverShowsConfirmation() {
        val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL")
        val i = Intent(UpdateInstaller.ACTION_STATUS)
            .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
            .putExtra(Intent.EXTRA_INTENT, confirm)
        val dir = dirWithApk()
        UpdateInstallReceiver.handle(app, i, UpdaterCoreTest.MemStore(), dir)
        val started = shadowOf(app).nextStartedActivity
        assertEquals("android.content.pm.action.CONFIRM_INSTALL", started.action)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test fun receiverDeletesOnCancelOrFailure() {
        for (status in listOf(PackageInstaller.STATUS_FAILURE_ABORTED, PackageInstaller.STATUS_FAILURE, PackageInstaller.STATUS_FAILURE_CONFLICT)) {
            val store = UpdaterCoreTest.MemStore().apply { pendingInstallVersionCode = 60100000L }
            val dir = dirWithApk()
            UpdateInstallReceiver.handle(app, Intent(UpdateInstaller.ACTION_STATUS).putExtra(PackageInstaller.EXTRA_STATUS, status), store, dir)
            assertEquals(0, dir.listFiles()!!.size)
            assertNull(store.pendingInstallVersionCode)
            assertEquals(CheckOutcome.INSTALL_CANCELLED.name, store.lastOutcome)
        }
    }

    @Test fun newVersionCleansUpAfterInstall() {
        val store = UpdaterCoreTest.MemStore().apply { pendingInstallVersionCode = 60100000L }
        val dir = dirWithApk()
        UpdateFiles.onAppStart(dir, store, 60000000L)
        assertEquals(1, dir.listFiles()!!.size)
        UpdateFiles.onAppStart(dir, store, 60100000L)
        assertEquals(0, dir.listFiles()!!.size)
        assertNull(store.pendingInstallVersionCode)
    }

    @Test fun manifests() {
        val main = File(root, "app/src/main/AndroidManifest.xml").readText()
        val prod = File(root, "app/src/production/AndroidManifest.xml").readText()
        assertFalse(main.contains("REQUEST_INSTALL_PACKAGES"))
        assertTrue(prod.contains("android.permission.REQUEST_INSTALL_PACKAGES"))
        val staging = File(root, "app/src/staging/AndroidManifest.xml")
        assertFalse(staging.exists() && staging.readText().contains("REQUEST_INSTALL_PACKAGES"))
        val receiver = main.substringAfter("android:name=\".update.UpdateInstallReceiver\"").substringBefore("/>")
        assertTrue(receiver.contains("android:exported=\"false\""))
    }

    @Test fun torUsersRegistry() {
        TorUsers.clearForTests()
        assertFalse(TorUsers.inUse())
        val a = TorUsers.acquire("a")
        val b = TorUsers.acquire("b")
        TorUsers.release(a); TorUsers.release(a)
        assertTrue(TorUsers.inUse())
        TorUsers.release(b)
        assertFalse(TorUsers.inUse())
        TorUsers.release(null)
        val sheet = File(root, "app/src/main/java/com/samourai/sentinel/ui/dojo/CommunityDojoListBottomSheet.kt").readText()
        assertTrue(sheet.contains("TorUsers.acquire(\"community-dojos\")"))
        assertTrue(sheet.substringAfter("override fun onDestroyView()").substringBefore("}").contains("TorUsers.release(torUse)"))
        val pairing = File(root, "app/src/main/java/com/samourai/sentinel/ui/dojo/DojoConfigureBottomSheet.kt").readText()
        assertTrue(pairing.substringAfter("override fun onViewCreated(").substringBefore("setUpViewPager()").contains("torUse = TorUsers.acquire(\"dojo-pairing\")"))
        assertTrue(pairing.substringAfter("override fun onDestroyView()").substringBefore("}").contains("TorUsers.release(torUse)"))
    }

    @Test fun updaterTorReadsTheRegistryAndRouting() {
        TorUsers.clearForTests()
        val prefs = PrefsUtil(app)
        prefs.enableTor = false
        val tor = AndroidUpdaterTor(prefs)
        assertFalse(tor.routingEnabled())
        assertFalse(tor.otherUsers())
        val hold = TorUsers.acquire("x")
        assertTrue(tor.otherUsers())
        TorUsers.release(hold)
    }

    @Test fun updateUrlGate() {
        fun run(vararg args: String): Pair<Int, String> {
            val p = ProcessBuilder(listOf("python3", File(root, "scripts/check-update-urls.py").absolutePath) + args)
                .directory(root).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            return p.waitFor() to out
        }
        assertEquals(0, run("--self-test").first)
        val (code, out) = run("--sources", File(root, "app/src/main/java/com/samourai/sentinel/update").absolutePath)
        assertEquals(out, 0, code)
    }

    private class Harness(val scope: TestScope) {
        var torReady = true; var hidden = false; var mirror = true
        var avail = UpdaterAvailability.AVAILABLE
        var runs = 0
        val store = UpdaterCoreTest.MemStore()
        val check = AutoUpdateCheck(scope, store, { avail }, { mirror }, { torReady }, { hidden },
            runCheck = { runs++ }, nowMs = { scope.testScheduler.currentTime }, random = Random(1))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun autoCheckRunsAfterTheRandomDelayOnlyWhenAllowed() = runTest {
        val h = Harness(this)
        h.check.onForeground()
        advanceTimeBy(CheckSchedule.MIN_DELAY_MS - 1)
        assertEquals(0, h.runs)
        advanceTimeBy(CheckSchedule.MAX_DELAY_MS)
        assertEquals(1, h.runs)
        val gap = h.store.nextAutoCheckAtMs!! - testScheduler.currentTime
        assertTrue(gap > CheckSchedule.MIN_GAP_MS - CheckSchedule.MAX_DELAY_MS && gap <= CheckSchedule.MAX_GAP_MS)
        h.check.onTorChanged()
        advanceUntilIdle()
        assertEquals(1, h.runs)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun autoCheckBlockedCases() = runTest {
        val setups = listOf<(Harness) -> Unit>(
            { it.hidden = true }, { it.torReady = false }, { it.mirror = false },
            { it.avail = UpdaterAvailability.BETA }, { it.store.autoChecks = false },
        )
        for (setup in setups) {
            val h = Harness(this)
            setup(h)
            h.check.onForeground(); h.check.onTorChanged()
            advanceUntilIdle()
            assertEquals(0, h.runs)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun backgroundOrTorLossCancelsThePendingCheck() = runTest {
        val h = Harness(this)
        h.check.onForeground()
        assertTrue(h.check.pending)
        h.check.onBackground()
        advanceUntilIdle()
        assertEquals(0, h.runs)
        h.check.onForeground()
        h.torReady = false
        h.check.onTorChanged()
        advanceUntilIdle()
        assertEquals(0, h.runs)
        h.torReady = true
        h.check.onTorChanged()
        advanceUntilIdle()
        assertEquals(1, h.runs)
    }
}
