package com.samourai.sentinel.update

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * The checks on the small signed files, in the order of spec section 8.3,
 * with the same error codes as the release tool on the shared vectors.
 * A missing signature file means that signer hasn't signed; an invalid one
 * is skipped. Signers are counted by pinned code, never by signature bytes.
 */
object ReleaseVerifier {

    class Verified(
        val notice: UpdateNotice,
        val message: ReleaseMessage,
        val sums: Map<String, String>,
        val noticeSigners: List<ReleaseSignatures.Result>,
        val messageSigners: List<ReleaseSignatures.Result>,
    )

    fun signatureFileName(prefix: String, signerId: String) = "$prefix.$signerId.txt"

    fun sha256Hex(data: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(data))

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return hex(md.digest())
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    fun checkSignatures(
        files: Map<String, ByteArray>,
        prefix: String,
        document: String,
        signers: ReleaseSignerList,
    ): List<ReleaseSignatures.Result> {
        val valid = LinkedHashMap<String, ReleaseSignatures.Result>()
        for (signer in signers.signers) {
            val data = files[signatureFileName(prefix, signer.id)] ?: continue
            val res = try {
                ReleaseSignatures.verifySignatureFile(data, document, signers, signer.id)
            } catch (e: ReleaseException) {
                continue
            }
            if (!valid.containsKey(res.signer.paymentCode)) valid[res.signer.paymentCode] = res
        }
        if (valid.size < signers.threshold) {
            ReleaseError.THRESHOLD.fail("not enough different pinned signers")
        }
        return valid.values.toList()
    }

    /**
     * [installedVersionCode] is the running app's versionCode; the notice's
     * version must pack to more than it. [highestSeen] and [lastIssued] come
     * from app-private storage. [expectedCert] is the installed app's
     * signing cert (null skips the check, for tools only).
     */
    fun verifySignedFiles(
        files: Map<String, ByteArray>,
        signers: ReleaseSignerList,
        nowEpochSeconds: Long,
        expectedCert: String?,
        lastIssuedEpochSeconds: Long? = null,
        highestSeen: ReleaseVersion? = null,
        installedVersionCode: Long? = null,
        repo: String = Fields.REPO,
    ): Verified {
        val noticeBytes = files[UpdateNotice.FILE_NAME] ?: ReleaseError.MISSING_FILE.fail("notice missing")
        val messageBytes = files[ReleaseMessage.FILE_NAME] ?: ReleaseError.MISSING_FILE.fail("MESSAGE.txt missing")
        val sumsBytes = files[Sha256Sums.FILE_NAME] ?: ReleaseError.MISSING_FILE.fail("SHA256SUMS missing")

        // 1. The notice: format, then 2 different pinned signers.
        val notice = UpdateNotice.parse(noticeBytes)
        val noticeText = String(noticeBytes, Charsets.UTF_8)
        val noticeSigners = checkSignatures(files, UpdateNotice.SIGNATURE_PREFIX, noticeText, signers)
        // 2. The notice fields.
        if (notice.repo != repo) ReleaseError.REPO.fail("unexpected Repo")
        if (notice.channel != "stable") ReleaseError.CHANNEL.fail("unexpected Channel")
        if (notice.issuedEpochSeconds > nowEpochSeconds) ReleaseError.NOT_YET_VALID.fail("Issued is in the future")
        if (nowEpochSeconds >= notice.expiresEpochSeconds) ReleaseError.EXPIRED.fail("the notice has expired")
        if (lastIssuedEpochSeconds != null && notice.issuedEpochSeconds < lastIssuedEpochSeconds) {
            ReleaseError.ISSUED_OLDER.fail("Issued is older than one already accepted")
        }
        if (highestSeen != null && notice.releaseVersion < highestSeen) ReleaseError.VERSION_LOWER.fail("lower than the highest seen")
        if (installedVersionCode != null && notice.releaseVersion.versionCode <= installedVersionCode) {
            ReleaseError.VERSION_NOT_NEWER.fail("not above the installed version")
        }
        // 3. MESSAGE.txt by hash, then its own signatures.
        if (sha256Hex(messageBytes) != notice.messageSha256) ReleaseError.MESSAGE_HASH.fail("MESSAGE.txt hash mismatch")
        val message = ReleaseMessage.parse(messageBytes)
        val messageSigners = checkSignatures(files, ReleaseMessage.SIGNATURE_PREFIX, String(messageBytes, Charsets.UTF_8), signers)
        // 4. Notice and MESSAGE.txt agree.
        if (notice.repo != message.repo || notice.version != message.version ||
            notice.tag != message.tag || notice.commit != message.commit
        ) {
            ReleaseError.CHAIN_MISMATCH.fail("notice and MESSAGE.txt disagree")
        }
        // 5. SHA256SUMS.
        if (sha256Hex(sumsBytes) != message.sumsSha256) ReleaseError.SUMS_HASH.fail("SHA256SUMS hash mismatch")
        val sums = Sha256Sums.parse(sumsBytes)
        val apk = Sha256Sums.apkEntry(sums)
        if (apk != notice.apkFile) ReleaseError.CHAIN_MISMATCH.fail("SHA256SUMS lists another APK")
        if (sums.getValue(apk) != message.apkSha256) ReleaseError.APK_HASH.fail("APK hash mismatch")
        if (Sha256Sums.zipEntry(sums) != Sha256Sums.sourceZipName(message.tag)) ReleaseError.CHAIN_MISMATCH.fail("source zip name")
        // 6. The signing certificate.
        if (expectedCert != null && message.certSha256 != expectedCert) ReleaseError.CERT.fail("unexpected signing cert")
        return Verified(notice, message, sums, noticeSigners, messageSigners)
    }
}

/**
 * Where the app downloads from: the onion compiled into the app, plus a
 * tag and file name that must fit fixed patterns, so a notice can't point
 * the app at another host or path. Stricter than verification: only a
 * lowercase-v stable tag and the published Sentinel_<tag>_production.apk.
 */
object ReleaseUrls {
    const val STABLE_DIR = "/updates/stable/"

    fun isOnionHost(host: String): Boolean {
        if (!host.endsWith(".onion")) return false
        val label = host.substring(0, host.length - ".onion".length)
        return label.length == 56 && label.all { it in 'a'..'z' || it in '2'..'7' }
    }

    fun apkFileName(tag: String) = "Sentinel_" + tag + "_production.apk"

    fun checkRelease(notice: UpdateNotice) {
        val tag = ReleaseTag.parseOrNull(notice.tag) ?: ReleaseError.URL_RULE.fail("tag")
        if (tag.historical || !tag.isStable) ReleaseError.URL_RULE.fail("tag must be v<major>.<minor>.<patch>")
        if (notice.apkFile != apkFileName(notice.tag)) ReleaseError.URL_RULE.fail("unexpected APK file name")
    }

    fun noticePath() = STABLE_DIR + UpdateNotice.FILE_NAME
    fun noticeSignaturePath(id: String) = STABLE_DIR + ReleaseVerifier.signatureFileName(UpdateNotice.SIGNATURE_PREFIX, id)
    fun releasePath(tag: String, file: String) = "/releases/$tag/$file"

    fun url(host: String, path: String): String {
        if (!isOnionHost(host)) ReleaseError.URL_RULE.fail("not an onion host")
        return "http://$host$path"
    }
}
