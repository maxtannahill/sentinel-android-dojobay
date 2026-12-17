package com.samourai.sentinel.update

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/** Signing certs as lower-case SHA-256 hex, read through PackageManager. */
object PackageSigning {
    fun certSha256(der: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }

    /** GET_SIGNING_CERTIFICATES gives SigningInfo from API 28; below that GET_SIGNATURES. */
    @Suppress("DEPRECATION")
    fun signingFlag(sdkInt: Int): Int =
        if (sdkInt >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    /**
     * The archive's facts from already-extracted certs. With more than one
     * signer there is no lineage, and ApkChecks refuses it.
     */
    fun toArchiveInfo(packageName: String, versionCode: Long, multipleSigners: Boolean, current: List<ByteArray>, history: List<ByteArray>) =
        ArchiveInfo(
            packageName, versionCode,
            current.map { certSha256(it) },
            if (multipleSigners) emptyList() else history.map { certSha256(it) },
            multipleSigners || current.size > 1,
        )

    private fun fromPackageInfo(info: PackageInfo): ArchiveInfo {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val si = info.signingInfo
            if (si != null) {
                val multiple = si.hasMultipleSigners()
                val current = si.apkContentsSigners.orEmpty()
                return toArchiveInfo(
                    info.packageName, info.longVersionCode, multiple,
                    current.map { it.toByteArray() },
                    if (multiple) emptyList() else si.signingCertificateHistory.orEmpty().map { it.toByteArray() },
                )
            }
            return toArchiveInfo(info.packageName, info.longVersionCode, false, emptyList(), emptyList())
        }
        @Suppress("DEPRECATION")
        val sigs = info.signatures.orEmpty()
        @Suppress("DEPRECATION")
        val code = info.versionCode.toLong()
        return toArchiveInfo(info.packageName, code, sigs.size > 1, sigs.map { it.toByteArray() }, emptyList())
    }

    /**
     * Reads the downloaded APK: package, versionCode and signers through
     * PackageManager (SigningInfo on API 28+, GET_SIGNATURES on 24 to 27),
     * plus the APK Signing Block's v2, v3 and v3.1 signers on every API
     * level, so rotation is caught on 24 to 27 too. Null if Android can't
     * parse it; a malformed signing block is apk-format.
     */
    fun archiveInfo(pm: PackageManager, apk: File): ArchiveInfo? {
        val flags = signingFlag(Build.VERSION.SDK_INT)
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apk.absolutePath, flags)
        } ?: return null
        return fromPackageInfo(info).copy(signingBlock = ApkSigningBlock.read(apk))
    }

    /** The installed app: its current cert, plus its lineage on API 28+. */
    fun installed(pm: PackageManager, packageName: String): ArchiveInfo? = try {
        val flags = signingFlag(Build.VERSION.SDK_INT)
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, flags)
        }
        fromPackageInfo(info)
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }
}

/** The SharedPreferences store: a file of its own, never the wallet store. */
class PrefsUpdateStateStore(private val prefs: SharedPreferences) : UpdateStateStore {
    constructor(context: Context) : this(context.getSharedPreferences(FILE, Context.MODE_PRIVATE))

    private fun str(k: String) = prefs.getString(k, null)
    private fun long(k: String) = if (prefs.contains(k)) prefs.getLong(k, 0L) else null
    private fun put(k: String, v: String?) = prefs.edit().apply { if (v == null) remove(k) else putString(k, v) }.commit()
    private fun put(k: String, v: Long?) = prefs.edit().apply { if (v == null) remove(k) else putLong(k, v) }.commit()

    override var highestSeen: String? get() = str("highest_seen"); set(v) { put("highest_seen", v) }
    override var lastIssuedEpochSeconds: Long? get() = long("last_issued"); set(v) { put("last_issued", v) }
    override var nextAutoCheckAtMs: Long? get() = long("next_auto_check"); set(v) { put("next_auto_check", v) }
    override var autoChecks: Boolean
        get() = prefs.getBoolean("auto_checks", true)
        set(v) { prefs.edit().putBoolean("auto_checks", v).commit() }
    override var pendingChangelog: String? get() = str("pending_changelog"); set(v) { put("pending_changelog", v) }
    override var whatsNewShownFor: Long? get() = long("whats_new_shown_for"); set(v) { put("whats_new_shown_for", v) }
    override var availableNotice: String? get() = str("available_notice"); set(v) { put("available_notice", v) }
    override var availableMessage: String? get() = str("available_message"); set(v) { put("available_message", v) }
    override var lastCheckedAtMs: Long? get() = long("last_checked"); set(v) { put("last_checked", v) }
    override var lastOutcome: String? get() = str("last_outcome"); set(v) { put("last_outcome", v) }
    override var pendingInstallVersionCode: Long? get() = long("pending_install_vc"); set(v) { put("pending_install_vc", v) }

    companion object {
        const val FILE = "sentinel_updater"
    }
}

/** App-private download directory, and cleanup after an install. */
object UpdateFiles {
    fun dir(context: Context) = File(context.noBackupFilesDir, "updates")

    fun apkFile(context: Context, apkName: String) = File(dir(context), apkName)

    fun deleteAll(dir: File) {
        dir.listFiles()?.forEach { it.delete() }
    }

    /**
     * On each start: a successful install replaced the old process before it
     * could delete the APK (ADR 0002 mismatch 9), so the new version does it.
     */
    fun onAppStart(dir: File, store: UpdateStateStore, installedVersionCode: Long) {
        val pending = store.pendingInstallVersionCode ?: return
        if (installedVersionCode >= pending) {
            deleteAll(dir)
            store.pendingInstallVersionCode = null
            store.availableNotice = null
            store.availableMessage = null
        }
    }
}

/**
 * Installs through a PackageInstaller session. Android's confirmation is
 * always shown: USER_ACTION_REQUIRED on API 31+, and never
 * the not-required mode.
 */
object UpdateInstaller {
    const val ACTION_STATUS = "com.samourai.sentinel.update.INSTALL_STATUS"

    /** The installer adds EXTRA_STATUS and the confirmation intent, so it must be mutable (API 31+). */
    fun statusFlags(sdkInt: Int): Int {
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (sdkInt >= Build.VERSION_CODES.S && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags = flags or PendingIntent.FLAG_MUTABLE
        return flags
    }

    /** Explicit: our own receiver, our own package. */
    fun statusIntent(context: Context): Intent =
        Intent(context, UpdateInstallReceiver::class.java).setAction(ACTION_STATUS).setPackage(context.packageName)

    fun sessionParams(context: Context, size: Long): PackageInstaller.SessionParams {
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        params.setSize(size)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        return params
    }

    /** API 26+ has a per-app "Install unknown apps" toggle; 24-25 use the global setting. */
    fun canRequestInstalls(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.packageManager.canRequestPackageInstalls() else true

    /**
     * Streams a verified APK into a session and commits it. Everything the
     * app needs after the install is already in [store] before commit.
     */
    @SuppressLint("UnspecifiedImmutableFlag")
    fun install(context: Context, apk: File, versionCode: Long, store: UpdateStateStore): Int {
        val installer = context.packageManager.packageInstaller
        store.pendingInstallVersionCode = versionCode
        val sessionId = installer.createSession(sessionParams(context, apk.length()))
        val session = installer.openSession(sessionId)
        try {
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                FileInputStream(apk).use { it.copyTo(out, 64 * 1024) }
                session.fsync(out)
            }
            val pi = PendingIntent.getBroadcast(context, sessionId, statusIntent(context), statusFlags(Build.VERSION.SDK_INT))
            session.commit(pi.intentSender)
            session.close()
        } catch (e: Exception) {
            session.abandon()
            apk.delete()
            throw e
        }
        return sessionId
    }
}

/**
 * Status from the install session. PENDING_USER_ACTION shows Android's
 * confirmation; any end that reaches this (still running) process is a
 * failure or a cancel, so the APK is deleted.
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != UpdateInstaller.ACTION_STATUS) return
        handle(context, intent, PrefsUpdateStateStore(context), UpdateFiles.dir(context))
    }

    companion object {
        fun handle(context: Context, intent: Intent, store: UpdateStateStore, dir: File) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm = confirmationIntent(intent) ?: return
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(confirm)
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    UpdateFiles.deleteAll(dir)
                }
                else -> {
                    UpdateFiles.deleteAll(dir)
                    store.pendingInstallVersionCode = null
                    store.lastOutcome = CheckOutcome.INSTALL_CANCELLED.name
                }
            }
        }

        private fun confirmationIntent(intent: Intent): Intent? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
    }
}
