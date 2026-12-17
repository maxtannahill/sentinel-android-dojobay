package com.samourai.sentinel.update

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import com.samourai.sentinel.BuildConfig
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorUsers
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * Automatic checks (spec 8.1): on by default, only while Sentinel is open
 * and Tor is ready, a random 1-10 minutes after Tor is ready, at most once
 * per random 24-72 h gap. Never from a process started by the Tasks icon
 * while Hide as Tasks holds Tor back, never with no mirror configured, and
 * it never starts Tor. No background job and no notification: the result
 * is stored for the update screen.
 */
class AutoUpdateCheck(
    private val scope: CoroutineScope,
    private val store: UpdateStateStore,
    private val availability: () -> UpdaterAvailability,
    private val mirrorConfigured: () -> Boolean,
    private val torReady: () -> Boolean,
    private val hiddenStartupDeferred: () -> Boolean,
    private val runCheck: suspend () -> Unit,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val random: Random = Random.Default,
) {
    private var foreground = false
    private var job: Job? = null

    val pending: Boolean get() = job?.isActive == true

    private fun allowed() = mirrorConfigured() && UpdaterGate.mayAutoCheck(
        availability(), store.autoChecks, foreground, torReady(), hiddenStartupDeferred(), nowMs(), store.nextAutoCheckAtMs,
    )

    fun onForeground() {
        foreground = true
        evaluate()
    }

    fun onBackground() {
        foreground = false
        cancel()
    }

    /** Call on every Tor state change, and when Hide as Tasks lets Tor start. */
    fun onTorChanged() {
        if (!torReady()) cancel() else evaluate()
    }

    private fun cancel() {
        job?.cancel()
        job = null
    }

    private fun evaluate() {
        if (pending || !allowed()) return
        job = scope.launch {
            delay(CheckSchedule.delayAfterTorReadyMs(random))
            if (!allowed()) return@launch
            try {
                runCheck()
            } finally {
                store.nextAutoCheckAtMs = nowMs() + CheckSchedule.nextGapMs(random)
            }
        }
    }
}

/** Sentinel's Tor, for Start Tor and check. Tor Routing is read, never written. */
class AndroidUpdaterTor(private val prefs: PrefsUtil) : UpdaterTor {
    override fun state(): EnumTorState = SentinelTorManager.getTorState().state
    override fun isReady() = SentinelTorManager.isTorReady()
    override fun routingEnabled() = prefs.enableTor == true
    override fun otherUsers() = TorUsers.inUse()
    override fun start() = SentinelTorManager.start()
    override fun stop() = SentinelTorManager.stop()
}

/**
 * Wires the updater into the app: the automatic check and the
 * check/download/install entry points. The screens that call them
 * (Settings -> Updates, the update screen, the Tor-off explanation) are
 * the next change.
 */
object UpdaterWiring {
    private var app: Application? = null
    private var auto: AutoUpdateCheck? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    lateinit var store: UpdateStateStore
        private set
    var availability: UpdaterAvailability = UpdaterAvailability.BETA
        private set
    private var installedCert: String? = null

    /** The Tor isolation token the last check ended on; the download reuses it. Memory only. */
    @Volatile private var checkIsolationToken: String? = null
    private var installedVersionCode: Long = 0

    fun install(application: Application, prefs: PrefsUtil, hiddenStartupDeferred: () -> Boolean) {
        app = application
        store = PrefsUpdateStateStore(application)
        val pm = application.packageManager
        val installed = PackageSigning.installed(pm, application.packageName)
        installedCert = installed?.signers?.singleOrNull()
        installedVersionCode = installed?.versionCode ?: 0
        val certs = (installed?.signers.orEmpty() + installed?.lineage.orEmpty()).distinct()
        availability = UpdaterGate.availability(application.packageName, BuildConfig.DEBUG, certs)
        UpdateFiles.onAppStart(UpdateFiles.dir(application), store, installedVersionCode)
        if (availability != UpdaterAvailability.AVAILABLE) return
        val check = AutoUpdateCheck(
            scope, store,
            availability = { availability },
            mirrorConfigured = { UpdateMirror.configuredHost() != null },
            torReady = { SentinelTorManager.isTorReady() },
            hiddenStartupDeferred = hiddenStartupDeferred,
            runCheck = { checkNow() },
        )
        auto = check
        ProcessLifecycleOwner.get().lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> check.onForeground()
                Lifecycle.Event.ON_STOP -> check.onBackground()
                else -> Unit
            }
        })
        SentinelTorManager.getTorStateLiveData().observeForever { check.onTorChanged() }
    }

    /** One check over the Tor that is already running. */
    suspend fun checkNow(): CheckOutcome {
        val host = UpdateMirror.configuredHost() ?: return CheckOutcome.MIRROR_UNREACHABLE
        val cert = installedCert ?: return CheckOutcome.DIFFERENT_CERT
        if (!SentinelTorManager.isTorReady()) return CheckOutcome.TOR_NOT_CONNECTED
        val source = OnionReleaseSource(host, { SentinelTorManager.getProxy() })
        try {
            return UpdateChecker.check(source, store, installedVersionCode, cert, System.currentTimeMillis()).outcome
        } finally {
            source.isolationToken?.let { checkIsolationToken = it }
        }
    }

    /**
     * Check now with Tor off: Start Tor and check (ADR 0002 option (b)).
     * Tor is started for this check only and stopped afterward if the
     * updater started it and nothing else uses it.
     */
    suspend fun startTorAndCheck(prefs: PrefsUtil, hiddenStartupDeferred: () -> Boolean): CheckOutcome {
        val session = UpdaterTorSession(AndroidUpdaterTor(prefs), hiddenStartupDeferred, { SystemClock.elapsedRealtime() }, { delay(it) })
        return try {
            when (session.acquire()) {
                UpdaterTorSession.Outcome.READY -> checkNow()
                UpdaterTorSession.Outcome.HIDDEN, UpdaterTorSession.Outcome.TOR_FAILED -> CheckOutcome.TOR_NOT_CONNECTED
            }
        } finally {
            session.release()
        }
    }

    /**
     * Download and install the update on offer: re-parse the stored,
     * verified files, download over the download client on the check's Tor
     * isolation token, check the bytes and the archive, then hand it to
     * PackageInstaller.
     */
    suspend fun downloadAndInstall(onProgress: (Long) -> Unit = {}): CheckOutcome {
        val application = app ?: return CheckOutcome.SIGNATURE_FAILED
        val host = UpdateMirror.configuredHost() ?: return CheckOutcome.MIRROR_UNREACHABLE
        val cert = installedCert ?: return CheckOutcome.DIFFERENT_CERT
        val notice = store.availableNotice?.let { UpdateNotice.parse(it.toByteArray(Charsets.UTF_8)) } ?: return CheckOutcome.UP_TO_DATE
        val message = store.availableMessage?.let { ReleaseMessage.parse(it.toByteArray(Charsets.UTF_8)) } ?: return CheckOutcome.UP_TO_DATE
        ReleaseUrls.checkRelease(notice)
        val source = OnionReleaseSource(host, { SentinelTorManager.getProxy() }, isolationToken = checkIsolationToken)
        val client = source.downloadClient() ?: return CheckOutcome.TOR_NOT_CONNECTED
        val target = UpdateFiles.apkFile(application, notice.apkFile)
        val apk = try {
            ApkDownloader(client).download(source.url(ReleaseUrls.releasePath(notice.tag, notice.apkFile)), target, notice.apkBytes, onProgress)
        } catch (e: ReleaseException) {
            return CheckOutcome.DOWNLOAD_MISMATCH
        } catch (e: java.io.IOException) {
            return CheckOutcome.MIRROR_UNREACHABLE
        }
        try {
            ApkChecks.checkBytes(apk.length(), ReleaseVerifier.sha256Hex(apk), notice, message)
            ApkChecks.checkArchive(PackageSigning.archiveInfo(application.packageManager, apk), message, cert, application.packageName)
        } catch (e: ReleaseException) {
            apk.delete()
            return when (e.code) {
                ReleaseError.CERT, ReleaseError.ROTATION_UNSUPPORTED -> CheckOutcome.DIFFERENT_CERT
                else -> CheckOutcome.DOWNLOAD_MISMATCH
            }
        }
        UpdateInstaller.install(application, apk, notice.releaseVersion.versionCode, store)
        return CheckOutcome.UPDATE_AVAILABLE
    }
}
