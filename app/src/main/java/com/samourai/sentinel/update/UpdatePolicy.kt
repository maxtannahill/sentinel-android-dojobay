package com.samourai.sentinel.update

import com.samourai.sentinel.helpers.JsonSource
import com.samourai.sentinel.helpers.SafeJson
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * The signed changelog of a verified notice, kept so a later "What's new"
 * screen (#772) can show it once after the update. Only text that passed
 * the 2-of-3 signature check gets here.
 */
data class ReleaseChangelog(
    val version: String,
    val tag: String,
    val versionCode: Long,
    val issued: String,
    val securityFix: Boolean,
    val items: List<String>,
) {
    fun toJson(): String = JSONObject()
        .put("version", version).put("tag", tag).put("versionCode", versionCode)
        .put("issued", issued).put("securityFix", securityFix)
        .put("items", JSONArray().apply { items.forEach { put(it) } }).toString()

    companion object {
        /** Items without the "- " marker; the notice parser already enforced the format. */
        fun from(notice: UpdateNotice) = ReleaseChangelog(
            notice.version, notice.tag, notice.releaseVersion.versionCode, notice.issued,
            notice.securityFix, notice.changelog.map { it.substring(2) },
        )

        fun fromJsonOrNull(json: String?): ReleaseChangelog? = try {
            if (json == null) null else {
                val o = SafeJson.parseObject(json, JsonSource.LOCAL)
                val arr = o.getJSONArray("items")
                ReleaseChangelog(
                    o.getString("version"), o.getString("tag"), o.getLong("versionCode"),
                    o.getString("issued"), o.getBoolean("securityFix"),
                    (0 until arr.length()).map { arr.getString(it) },
                )
            }
        } catch (e: Exception) {
            null
        }
    }
}

/** App-private updater state. Never the wallet store. */
interface UpdateStateStore {
    var highestSeen: String?
    var lastIssuedEpochSeconds: Long?
    var nextAutoCheckAtMs: Long?
    var autoChecks: Boolean
    var pendingChangelog: String?
    var whatsNewShownFor: Long?
    /** The verified notice and MESSAGE.txt of the update on offer, for the update screen and download. */
    var availableNotice: String?
    var availableMessage: String?
    var lastCheckedAtMs: Long?
    var lastOutcome: String?
    /** Set just before an install is committed; the new version cleans up on start. */
    var pendingInstallVersionCode: Long?
}

/** Raises the anti-replay values only, never lowers them. */
object UpdateStateRules {
    fun recordAccepted(store: UpdateStateStore, notice: UpdateNotice) {
        val v = notice.releaseVersion
        val seen = store.highestSeen?.let { ReleaseVersion.parseOrNull(it) }
        if (seen == null || v > seen) store.highestSeen = v.toString()
        val issued = notice.issuedEpochSeconds
        val last = store.lastIssuedEpochSeconds
        if (last == null || issued > last) store.lastIssuedEpochSeconds = issued
        store.pendingChangelog = ReleaseChangelog.from(notice).toJson()
    }

    /**
     * After an update: the changelog of the version now installed, once.
     * Null if there is none, it's for another version, or it was shown.
     */
    fun takeWhatsNew(store: UpdateStateStore, installedVersionCode: Long): ReleaseChangelog? {
        val c = ReleaseChangelog.fromJsonOrNull(store.pendingChangelog) ?: return null
        if (c.versionCode != installedVersionCode || store.whatsNewShownFor == installedVersionCode) return null
        store.whatsNewShownFor = installedVersionCode
        store.pendingChangelog = null
        return c
    }
}

/** When the updater runs at all (spec 8.12). */
enum class UpdaterAvailability { AVAILABLE, BETA, DEBUG, OTHER_CERT }

object UpdaterGate {
    const val PRODUCTION_PACKAGE = "com.samourai.sentinel"
    const val PRODUCTION_CERT_SHA256 = "79655c78081589e256d098f737d32b54788bff1ad1d8f66b131a6a5316d21894"

    fun availability(packageName: String, debuggable: Boolean, installedCerts: List<String>): UpdaterAvailability = when {
        packageName != PRODUCTION_PACKAGE -> UpdaterAvailability.BETA
        debuggable -> UpdaterAvailability.DEBUG
        PRODUCTION_CERT_SHA256 !in installedCerts -> UpdaterAvailability.OTHER_CERT
        else -> UpdaterAvailability.AVAILABLE
    }

    /**
     * Automatic checks: on by default, only while Sentinel is open, Tor is
     * ready, the process wasn't started by the Tasks icon (Hide as Tasks
     * holding Tor back), and the random gap has passed.
     */
    fun mayAutoCheck(
        availability: UpdaterAvailability,
        autoChecks: Boolean,
        appInForeground: Boolean,
        torReady: Boolean,
        hiddenStartupDeferred: Boolean,
        nowMs: Long,
        nextAutoCheckAtMs: Long?,
    ): Boolean = availability == UpdaterAvailability.AVAILABLE && autoChecks && appInForeground &&
        torReady && !hiddenStartupDeferred && (nextAutoCheckAtMs == null || nowMs >= nextAutoCheckAtMs)

    enum class Manual { CHECK_NOW, EXPLAIN_TOR_OFF, BLOCKED_HIDDEN, UNAVAILABLE }

    /** Check now: Tor off goes to the explanation screen (Start Tor and check). */
    fun manual(availability: UpdaterAvailability, torReady: Boolean, hiddenStartupDeferred: Boolean): Manual = when {
        availability != UpdaterAvailability.AVAILABLE -> Manual.UNAVAILABLE
        hiddenStartupDeferred -> Manual.BLOCKED_HIDDEN
        torReady -> Manual.CHECK_NOW
        else -> Manual.EXPLAIN_TOR_OFF
    }

    /** The update screen warns that Android's install screens show the Sentinel name and icon. */
    fun showHideAsTasksWarning(hideAsTasks: Boolean) = hideAsTasks
}

object CheckSchedule {
    const val MIN_GAP_MS = 24L * 3600_000L
    const val MAX_GAP_MS = 72L * 3600_000L
    const val MIN_DELAY_MS = 60_000L
    const val MAX_DELAY_MS = 10L * 60_000L

    fun nextGapMs(random: Random = Random.Default) = random.nextLong(MIN_GAP_MS, MAX_GAP_MS + 1)
    fun delayAfterTorReadyMs(random: Random = Random.Default) = random.nextLong(MIN_DELAY_MS, MAX_DELAY_MS + 1)
}

/** What the downloaded archive says about itself (read by ArchiveInspector). */
data class ArchiveInfo(
    val packageName: String,
    val versionCode: Long,
    /** Current signers' cert SHA-256s (v3 signer on API 28+, v1/v2 below). */
    val signers: List<String>,
    /** Proof-of-rotation history, oldest first, including the current cert. Empty below API 28. */
    val lineage: List<String>,
)

/** Post-download checks (spec 8.7 and ADR 0002, 13 Dec decision 2). */
object ApkChecks {
    fun checkBytes(size: Long, sha256: String, notice: UpdateNotice, message: ReleaseMessage) {
        if (size != notice.apkBytes) ReleaseError.APK_SIZE.fail("APK size mismatch")
        if (sha256 != message.apkSha256) ReleaseError.APK_HASH.fail("APK hash mismatch")
    }

    /**
     * The archive's single current signer must be the cert MESSAGE.txt names,
     * and the installed app's cert must be that signer or in its lineage.
     * Android stays the final gatekeeper.
     */
    fun checkArchive(info: ArchiveInfo?, message: ReleaseMessage, installedCert: String, packageName: String) {
        if (info == null) ReleaseError.APK_FORMAT.fail("not a readable APK")
        if (info.packageName != packageName) ReleaseError.APK_PACKAGE.fail("unexpected package")
        if (info.versionCode != ReleaseVersion.parse(message.version).versionCode) ReleaseError.APK_VERSION_CODE.fail("unexpected versionCode")
        if (info.signers.size != 1) ReleaseError.CERT.fail("the APK must have exactly one signer")
        val current = info.signers[0]
        if (current != message.certSha256) ReleaseError.CERT.fail("APK signer isn't the cert MESSAGE.txt names")
        if (installedCert != current && installedCert !in info.lineage) ReleaseError.CERT.fail("APK isn't signed by the installed app's key or its lineage")
    }
}
