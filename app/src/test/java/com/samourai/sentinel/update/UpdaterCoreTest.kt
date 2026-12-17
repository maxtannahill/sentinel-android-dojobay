package com.samourai.sentinel.update

import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.TorUsers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.random.Random

class UpdaterCoreTest {
    private fun code(block: () -> Unit) = ReleaseVectorsTest.outcome(block)
    private val vectors = ReleaseVectorsTest.vectors
    private val throwaway = ReleaseVectorsTest.signerList(File(vectors, "signer-list.throwaway.json"))
    private val validDir = File(vectors, "releases/valid-2of3")
    private fun bytes(dir: File, name: String) = File(dir, name).readBytes()
    private val noticeBytes = bytes(validDir, UpdateNotice.FILE_NAME)
    private val notice = UpdateNotice.parse(noticeBytes)
    private val message = ReleaseMessage.parse(bytes(validDir, ReleaseMessage.FILE_NAME))

    // ---- tags and versions ----
    @Test fun tagsLowercaseHistoricalAndCandidates() {
        assertEquals(ReleaseTag(ReleaseVersion(6, 1, 0), false, null), ReleaseTag.parseOrNull("v6.1.0"))
        assertTrue(ReleaseTag.parseOrNull("V6.0.0")!!.historical)
        val rc = ReleaseTag.parseOrNull("v6.1.0-dojobay.3")!!
        assertFalse(rc.isStable)
        assertFalse(ReleaseTag.matchesVersion("v6.1.0-dojobay.3", "6.1.0"))
        assertTrue(ReleaseTag.matchesVersion("v6.1.0", "6.1.0"))
        for (bad in listOf("6.1.0", "v6.1", "v06.1.0", "v6.1.0-dojobay.0", "v6.1.0-rc1", "x6.1.0", "v6.1.0 ", "v201.0.0")) {
            assertNull(bad, ReleaseTag.parseOrNull(bad))
        }
    }

    @Test fun versionOrderAndVersionCode() {
        assertEquals(60100000L, ReleaseVersion.parse("6.1.0").versionCode)
        assertTrue(ReleaseVersion.parse("6.10.0") > ReleaseVersion.parse("6.9.9"))
        assertTrue(ReleaseVersion.parse("7.0.0") > ReleaseVersion.parse("6.99.99"))
        // A stable 6.1.0 isn't newer than an installed 6.1.0-dojobay.3 (60100003).
        val v = notice.copy()
        assertTrue(v.releaseVersion.versionCode <= 60100003L)
    }

    @Test fun rcNoticesAreRefused() {
        val rcText = String(noticeBytes).replace("Tag: v6.1.0", "Tag: v6.1.0-dojobay.1")
        assertEquals("document-format", code { UpdateNotice.parse(rcText.toByteArray()) })
    }

    // ---- notice parsing and caps ----
    @Test fun noticeParsesAndCapsHold() {
        assertEquals("Sentinel_v6.1.0_production.apk", notice.apkFile)
        assertEquals(779L, notice.apkBytes)
        assertFalse(notice.securityFix)
        assertEquals(2, notice.changelog.size)
        assertEquals("size", code { UpdateNotice.parse(ByteArray(16 * 1024 + 1) { 'a'.code.toByte() }) })
        val longLog = String(noticeBytes) + "\n" + (1..19).joinToString("\n") { "- item $it" }
        assertEquals("document-format", code { UpdateNotice.parse(longLog.toByteArray()) })
        val bigItem = String(noticeBytes) + "\n- " + "x".repeat(1500)
        assertEquals("document-format", code { UpdateNotice.parse(bigItem.toByteArray()) })
        assertEquals("document-format", code { UpdateNotice.parse((String(noticeBytes) + "\n").toByteArray()) })
        assertEquals("line-endings", code { UpdateNotice.parse(String(noticeBytes).replace("\n", "\r\n").toByteArray()) })
        assertEquals("encoding", code { UpdateNotice.parse(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + noticeBytes) })
        assertEquals("encoding", code { UpdateNotice.parse(noticeBytes + byteArrayOf(0xC3.toByte())) })
        assertEquals("document-format", code { UpdateNotice.parse(String(noticeBytes).replace("Channel: stable", "Channel: beta").toByteArray()) })
        assertEquals("document-format", code { UpdateNotice.parse(String(noticeBytes).replace("Repo:", "Extra: x\nRepo:").toByteArray()) })
        assertEquals("document-format", code { UpdateNotice.parse(String(noticeBytes).replace("Expires: 2027-07-14T12:00:00Z", "Expires: 2027-07-15T12:00:00Z").toByteArray()) })
        assertEquals("document-format", code { UpdateNotice.parse(String(noticeBytes).replace("Issued: 2027-01-15", "Issued: 2027-02-30").toByteArray()) })
    }

    private fun withChangelog(vararg lines: String) =
        (String(noticeBytes).substringBefore("\nChangelog:") + "\nChangelog:\n" + lines.joinToString("\n")).toByteArray()

    /** The release tool's parser follows these rules too (shared vectors and tools/sentinel-release/apptext.py). */
    @Test fun parsingParityWithTheReleaseTool() {
        val text = String(noticeBytes)
        fun withBytes(v: String) = text.replace("APK bytes: 779", "APK bytes: $v").toByteArray()
        assertEquals(999_999_999_999L, UpdateNotice.parse(withBytes("999999999999")).apkBytes)
        for (bad in listOf("1000000000000", "0779", "+779", "\u0667\u0667\u0669", "\uff17\uff17\uff19", "779\u00a0", "779\u0085", "\u0085779", "\u00b9")) {
            assertEquals(bad, "document-format", code { UpdateNotice.parse(withBytes(bad)) })
        }
        // ASCII digits only in times and versions.
        val arabicIssued = text.replace("Issued: 2027-01-15", "Issued: \u0662\u0660\u0662\u0667-01-15")
        assertEquals("document-format", code { UpdateNotice.parse(arabicIssued.toByteArray()) })
        assertNull(ReleaseVersion.parseOrNull("6.\u0661.0"))
        assertNull(ReleaseVersion.parseOrNull("\uff16.1.0"))
        // The changelog limit counts UTF-16 code units, as String.length does.
        val emoji = "\uD83D\uDE00"
        UpdateNotice.parse(withChangelog("- " + emoji.repeat(749)))
        assertEquals("document-format", code { UpdateNotice.parse(withChangelog("- " + emoji.repeat(750))) })
        UpdateNotice.parse(withChangelog("- " + "\u00e9".repeat(1498)))
        assertEquals("document-format", code { UpdateNotice.parse(withChangelog("- " + "\u00e9".repeat(1499))) })
        // Kotlin's trimEnd() and isBlank(): Unicode spaces count, NEL doesn't (and is refused as a C1 control).
        for (bad in listOf("- text\u00a0", "- text\u2028", "- \u3000", "- text\u202f", "- text\t", "- text ")) {
            assertEquals(bad, "document-format", code { UpdateNotice.parse(withChangelog(bad)) })
        }
        assertFalse('\u0085'.isWhitespace())
        assertTrue("- text\u0085" == "- text\u0085".trimEnd())
    }

    @Test fun changelogRefusesC1AndBidiControls() {
        val refused = (0x80..0x9F) + (0x202A..0x202E) + (0x2066..0x2069) + listOf(0x200E, 0x200F, 0x061C)
        assertEquals(44, refused.size)
        for (cp in refused) {
            val c = cp.toChar()
            for (line in listOf("- Fixes$c", "- ${c}text", "- a $c b")) {
                assertEquals("U+%04X".format(cp), "document-format", code { UpdateNotice.parse(withChangelog("- First", line)) })
            }
        }
        val accepted = listOf("- zero width \u200b and joiner \u200d", "- a\u00a0b and a\u202fb", "- \u2065 and \u206a",
            "- \u061b and \u061d", "- \u05e9\u05dc\u05d5\u05dd", "- \u007e and \u00a1")
        assertEquals(accepted, UpdateNotice.parse(withChangelog(*accepted.toTypedArray())).changelog)
        for (cp in 0..0xFFFF) {
            val c = cp.toChar()
            if (UpdateNotice.isRefusedInChangelog(c)) assertTrue(cp in refused) else assertFalse(cp in refused)
        }
    }

    @Test fun signatureFileCapLimitsTheNotice() {
        // A 4 KiB signature file cap leaves about 3.6 KiB for the notice text.
        val over = ByteArray(ReleaseSignatures.SIGNATURE_FILE_CAP + 1) { 'a'.code.toByte() }
        assertEquals("size", code { ReleaseSignatures.parseArmor(over) })
    }

    @Test fun utcTime() {
        assertEquals(0L, UtcTime.parse("1970-01-01T00:00:00Z"))
        assertEquals(1800014400L, UtcTime.parse("2027-01-15T12:00:00Z"))
        assertEquals(951782400L, UtcTime.parse("2000-02-29T00:00:00Z"))
        assertEquals("document-format", code { UtcTime.parse("1900-02-29T00:00:00Z") })
        assertEquals("document-format", code { UtcTime.parse("2027-01-15 12:00:00Z") })
    }

    @Test fun sumsParsing() {
        val good = bytes(validDir, Sha256Sums.FILE_NAME)
        assertEquals(2, Sha256Sums.parse(good).size)
        val h = "a".repeat(64)
        assertEquals("extra-apk", code { Sha256Sums.parse("$h  A.apk\n$h  B.apk\n$h  sentinel-android-v6.1.0-source.zip\n".toByteArray()) })
        assertEquals("sums-format", code { Sha256Sums.parse("$h  sentinel-android-v6.1.0-source.zip\n$h  A.apk\n".toByteArray()) })
        assertEquals("sums-format", code { Sha256Sums.parse(String(good).trimEnd().toByteArray()) })
    }

    // ---- threshold ----
    private fun files(dir: File) = dir.listFiles()!!.filter { it.name != "case.json" }.associate { it.name to it.readBytes() }

    @Test fun thresholdCountsEachCodeOnce() {
        val f = files(validDir).toMutableMap()
        val text = String(noticeBytes)
        assertEquals(2, ReleaseVerifier.checkSignatures(f, UpdateNotice.SIGNATURE_PREFIX, text, throwaway).size)
        // Alice's file copied under Carol's name: refused as signer-mismatch, still one code.
        f.remove("UPDATE-NOTICE-BIP47-SIGNATURE.bob.txt")
        f["UPDATE-NOTICE-BIP47-SIGNATURE.carol.txt"] = f.getValue("UPDATE-NOTICE-BIP47-SIGNATURE.alice.txt")
        assertEquals("threshold", code { ReleaseVerifier.checkSignatures(f, UpdateNotice.SIGNATURE_PREFIX, text, throwaway) })
        assertEquals("signer-mismatch", code {
            ReleaseSignatures.verifySignatureFile(f.getValue("UPDATE-NOTICE-BIP47-SIGNATURE.carol.txt"), text, throwaway, "carol")
        })
    }

    @Test fun pinnedListIsTwoOfThreeAndMainnet() {
        assertEquals(2, PinnedReleaseSigners.LIST.threshold)
        assertEquals(3, PinnedReleaseSigners.LIST.signers.size)
        PinnedReleaseSigners.LIST.checkPins()
        val bad = ReleaseSignerList(2, PinnedReleaseSigners.LIST.signers.mapIndexed { i, s ->
            if (i == 0) s.copy(notificationAddress = "1K7pxnHg7VFvzGwSA9phYGYuLVLGB59xtz") else s })
        assertEquals("signer-list", code { bad.checkPins() })
        val testnet = ReleaseSignerList(2, PinnedReleaseSigners.LIST.signers.mapIndexed { i, s ->
            if (i == 0) s.copy(notificationAddress = "mt7viQyahpB8rdKE58me6PKLwsw2UHFxhR") else s })
        assertEquals("signer-list", code { testnet.checkPins() })
    }

    // ---- APK checks ----
    private val cert = message.certSha256
    private fun info(
        signers: List<String> = listOf(cert),
        lineage: List<String> = emptyList(),
        pkg: String = "com.samourai.sentinel",
        vc: Long = 60100000L,
        multiple: Boolean = signers.size > 1,
        block: ApkSigningBlock.Signers? = SigningBlockFixtures.signersOf(signers.firstOrNull() ?: cert),
    ) = ArchiveInfo(pkg, vc, signers, lineage, multiple, block)

    @Test fun apkBytesAndHash() {
        val apk = File(vectors, "releases/valid-2of3").listFiles()!!.firstOrNull { it.name.endsWith(".apk") }
        ApkChecks.checkBytes(779L, message.apkSha256, notice, message)
        assertEquals("apk-size", code { ApkChecks.checkBytes(780L, message.apkSha256, notice, message) })
        assertEquals("apk-hash", code { ApkChecks.checkBytes(779L, "0".repeat(64), notice, message) })
        val tmp = File.createTempFile("apk", ".bin").apply { writeBytes("abc".toByteArray()); deleteOnExit() }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", ReleaseVerifier.sha256Hex(tmp))
        if (apk != null) assertEquals(message.apkSha256, ReleaseVerifier.sha256Hex(apk))
    }

    @Test fun archiveSignerAndLineage() {
        val old = "1".repeat(64)
        val pkg = "com.samourai.sentinel"
        ApkChecks.checkArchive(info(), message, cert, pkg)
        ApkChecks.checkArchive(info(lineage = listOf(cert)), message, cert, pkg)
        // Rotated APKs are refused even when the installed key is in the lineage.
        assertEquals("rotation-unsupported", code { ApkChecks.checkArchive(info(lineage = listOf(old, cert)), message, old, pkg) })
        assertEquals("rotation-unsupported", code { ApkChecks.checkArchive(info(lineage = listOf(old, cert)), message, cert, pkg) })
        assertEquals("rotation-unsupported", code { ApkChecks.checkArchive(info(signers = listOf(cert, old)), message, cert, pkg) })
        assertEquals("rotation-unsupported", code { ApkChecks.checkArchive(info(multiple = true), message, cert, pkg) })
        val rotatedBlock = ApkSigningBlock.Signers(mapOf(
            "v2" to listOf(ApkSigningBlock.Signer(old, emptyList())),
            "v3" to listOf(ApkSigningBlock.Signer(old, emptyList())),
            "v3.1" to listOf(ApkSigningBlock.Signer(cert, emptyList())),
        ))
        // API 24 to 27 see only the old key through GET_SIGNATURES; the block still shows the rotation.
        assertEquals("rotation-unsupported", code { ApkChecks.checkArchive(info(signers = listOf(old), block = rotatedBlock), message, old, pkg) })
        assertEquals("rotation-unsupported", code { ApkChecks.checkArchive(info(block = rotatedBlock), message, cert, pkg) })
        val attrBlock = ApkSigningBlock.Signers(mapOf("v3" to listOf(ApkSigningBlock.Signer(cert, listOf("a proof-of-rotation lineage")))))
        assertEquals("rotation-unsupported", code { ApkChecks.checkArchive(info(block = attrBlock), message, cert, pkg) })
        // Not rotated, but the block names another cert than Android reports.
        assertEquals("cert", code { ApkChecks.checkArchive(info(block = SigningBlockFixtures.signersOf(old)), message, cert, pkg) })
        assertEquals("apk-format", code { ApkChecks.checkArchive(info(block = null), message, cert, pkg) })
        assertEquals("cert", code { ApkChecks.checkArchive(info(), message, old, pkg) })
        assertEquals("cert", code { ApkChecks.checkArchive(info(signers = listOf(old)), message, old, pkg) })
        assertEquals("apk-package", code { ApkChecks.checkArchive(info(pkg = "com.samourai.sentinel.staging"), message, cert, "com.samourai.sentinel") })
        assertEquals("apk-version-code", code { ApkChecks.checkArchive(info(vc = 60100001L), message, cert, "com.samourai.sentinel") })
        assertEquals("apk-format", code { ApkChecks.checkArchive(null, message, cert, "com.samourai.sentinel") })
    }

    // ---- URL rule ----
    @Test fun urlsOnlyOnion() {
        val host = "a".repeat(56) + ".onion"
        assertEquals("http://$host/updates/stable/UPDATE-NOTICE.txt", ReleaseUrls.url(host, ReleaseUrls.noticePath()))
        for (bad in listOf("github.com", "api.github.com", "a".repeat(55) + ".onion", "A".repeat(56) + ".onion", "example.onion.evil.com")) {
            assertEquals(bad, "url-rule", code { ReleaseUrls.url(bad, "/x") })
        }
        assertEquals("url-rule", code { ReleaseUrls.checkRelease(notice.copy(apkFile = "Other.apk")) })
    }

    @Test fun updateSourcesHaveNoClearnetOrGithubUrl() {
        val dir = File(ReleaseVectorsTest.root, "app/src/main/java/com/samourai/sentinel/update")
        val src = dir.listFiles()!!.filter { it.name.endsWith(".kt") }.joinToString("\n") { it.readText() }
        assertFalse(src.contains("https://"))
        assertFalse(src.contains("api.github.com"))
        assertFalse(src.contains("github.com/Sentinel-Watch-OSP/sentinel-android/releases"))
        assertEquals(1, Regex("\"http://").findAll(src).count())
    }

    // ---- availability, gating, Hide as Tasks ----
    @Test fun availability() {
        val c = UpdaterGate.PRODUCTION_CERT_SHA256
        assertEquals(UpdaterAvailability.AVAILABLE, UpdaterGate.availability("com.samourai.sentinel", false, listOf(c)))
        assertEquals(UpdaterAvailability.BETA, UpdaterGate.availability("com.samourai.sentinel.staging", false, listOf(c)))
        assertEquals(UpdaterAvailability.DEBUG, UpdaterGate.availability("com.samourai.sentinel", true, listOf(c)))
        assertEquals(UpdaterAvailability.OTHER_CERT, UpdaterGate.availability("com.samourai.sentinel", false, listOf("0".repeat(64))))
    }

    @Test fun autoCheckGateAndHideAsTasks() {
        val a = UpdaterAvailability.AVAILABLE
        assertTrue(UpdaterGate.mayAutoCheck(a, true, true, true, false, 10, null))
        assertFalse(UpdaterGate.mayAutoCheck(a, true, true, true, true, 10, null)) // started from the Tasks icon
        assertFalse(UpdaterGate.mayAutoCheck(a, true, true, false, false, 10, null)) // Tor not ready
        assertFalse(UpdaterGate.mayAutoCheck(a, false, true, true, false, 10, null)) // turned off
        assertFalse(UpdaterGate.mayAutoCheck(a, true, false, true, false, 10, null)) // not open
        assertFalse(UpdaterGate.mayAutoCheck(a, true, true, true, false, 10, 11))
        assertFalse(UpdaterGate.mayAutoCheck(UpdaterAvailability.BETA, true, true, true, false, 10, null))
        assertEquals(UpdaterGate.Manual.BLOCKED_HIDDEN, UpdaterGate.manual(a, true, true))
        assertEquals(UpdaterGate.Manual.EXPLAIN_TOR_OFF, UpdaterGate.manual(a, false, false))
        assertEquals(UpdaterGate.Manual.CHECK_NOW, UpdaterGate.manual(a, true, false))
        assertEquals(UpdaterGate.Manual.UNAVAILABLE, UpdaterGate.manual(UpdaterAvailability.DEBUG, true, false))
        assertTrue(UpdaterGate.showHideAsTasksWarning(true))
        assertFalse(UpdaterGate.showHideAsTasksWarning(false))
    }

    @Test fun scheduleRanges() {
        val r = Random(7)
        repeat(1000) {
            assertTrue(CheckSchedule.nextGapMs(r) in CheckSchedule.MIN_GAP_MS..CheckSchedule.MAX_GAP_MS)
            assertTrue(CheckSchedule.delayAfterTorReadyMs(r) in CheckSchedule.MIN_DELAY_MS..CheckSchedule.MAX_DELAY_MS)
        }
    }

    // ---- state and What's new ----
    internal class MemStore : UpdateStateStore {
        override var highestSeen: String? = null
        override var lastIssuedEpochSeconds: Long? = null
        override var nextAutoCheckAtMs: Long? = null
        override var autoChecks: Boolean = true
        override var pendingChangelog: String? = null
        override var whatsNewShownFor: Long? = null
        override var availableNotice: String? = null
        override var availableMessage: String? = null
        override var lastCheckedAtMs: Long? = null
        override var lastOutcome: String? = null
        override var pendingInstallVersionCode: Long? = null
    }

    @Test fun stateOnlyRisesAndWhatsNewShowsOnce() {
        val s = MemStore()
        UpdateStateRules.recordAccepted(s, notice)
        assertEquals("6.1.0", s.highestSeen)
        assertEquals(notice.issuedEpochSeconds, s.lastIssuedEpochSeconds)
        val older = notice.copy(version = "6.0.5", tag = "v6.0.5", issued = "2027-01-01T00:00:00Z")
        UpdateStateRules.recordAccepted(s, older)
        assertEquals("6.1.0", s.highestSeen)
        assertEquals(notice.issuedEpochSeconds, s.lastIssuedEpochSeconds)
        UpdateStateRules.recordAccepted(s, notice)
        assertNull(UpdateStateRules.takeWhatsNew(s, 60000000L))
        val c = UpdateStateRules.takeWhatsNew(s, 60100000L)!!
        assertEquals("v6.1.0", c.tag)
        assertEquals(listOf("In-app updates over Tor, checked against 2 of 3 release signers", "Test vector release; not a real build"), c.items)
        assertNull(UpdateStateRules.takeWhatsNew(s, 60100000L))
        assertEquals(c, ReleaseChangelog.fromJsonOrNull(c.toJson()))
        assertNull(ReleaseChangelog.fromJsonOrNull("{not json"))
    }

    // ---- Tor lifecycle, option (b) ----
    private class FakeTor(var st: EnumTorState, var routing: Boolean = false) : UpdaterTor {
        var starts = 0; var stops = 0; var others = false; var readyAfterPolls = 0; var polls = 0
        override fun state() = st
        override fun isReady(): Boolean {
            if (st == EnumTorState.STARTING && readyAfterPolls >= 0 && polls >= readyAfterPolls) st = EnumTorState.ON
            return st == EnumTorState.ON
        }
        override fun routingEnabled() = routing
        override fun otherUsers() = others || TorUsers.inUse()
        override fun start() { starts++; st = EnumTorState.STARTING }
        override fun stop() { stops++; st = EnumTorState.OFF }
    }

    @Before fun noTorUsers() = TorUsers.clearForTests()

    private fun session(tor: FakeTor, hidden: Boolean = false): UpdaterTorSession {
        var now = 0L
        return UpdaterTorSession(tor, { hidden }, { now }, { ms -> now += ms; tor.polls++ })
    }

    @Test fun torOffRoutingOffStartsOnceAndStopsAfter() = runBlocking {
        val tor = FakeTor(EnumTorState.OFF).apply { readyAfterPolls = 3 }
        val s = session(tor)
        assertEquals(UpdaterTorSession.Outcome.READY, s.acquire())
        assertEquals(1, tor.starts)
        assertFalse(tor.routing)
        s.release()
        assertEquals(1, tor.stops)
    }

    @Test fun torAlreadyRunningIsLeftRunning() = runBlocking {
        val tor = FakeTor(EnumTorState.ON)
        val s = session(tor)
        assertEquals(UpdaterTorSession.Outcome.READY, s.acquire())
        s.release()
        assertEquals(0, tor.starts); assertEquals(0, tor.stops)
    }

    @Test fun somethingElseStartsUsingTorSoItKeepsRunning() = runBlocking {
        val tor = FakeTor(EnumTorState.OFF)
        val s = session(tor)
        s.acquire()
        tor.others = true
        s.release()
        assertEquals(0, tor.stops)
        val tor2 = FakeTor(EnumTorState.OFF)
        val s2 = session(tor2)
        s2.acquire()
        tor2.routing = true // the user turned Tor Routing on meanwhile
        s2.release()
        assertEquals(0, tor2.stops)
    }

    @Test fun timeoutStillStopsTorTheUpdaterStarted() = runBlocking {
        val tor = FakeTor(EnumTorState.OFF).apply { readyAfterPolls = Int.MAX_VALUE }
        val s = session(tor)
        assertEquals(UpdaterTorSession.Outcome.TOR_FAILED, s.acquire())
        s.release()
        assertEquals(1, tor.stops)
        s.release() // idempotent
        assertEquals(1, tor.stops)
    }

    @Test fun torStoppingDuringStartFails() = runBlocking {
        val tor = object : UpdaterTor {
            var st = EnumTorState.OFF; var n = 0
            override fun state(): EnumTorState { n++; if (n > 3) st = EnumTorState.OFF; return st }
            override fun isReady() = false
            override fun routingEnabled() = false
            override fun otherUsers() = false
            override fun start() { st = EnumTorState.STARTING }
            override fun stop() {}
        }
        var now = 0L
        val s = UpdaterTorSession(tor, { false }, { now }, { now += it })
        assertEquals(UpdaterTorSession.Outcome.TOR_FAILED, s.acquire())
    }

    @Test fun hiddenStartupNeverStartsTor() = runBlocking {
        val tor = FakeTor(EnumTorState.OFF)
        val s = session(tor, hidden = true)
        assertEquals(UpdaterTorSession.Outcome.HIDDEN, s.acquire())
        assertFalse(TorUsers.inUse())
        s.release()
        assertEquals(0, tor.starts); assertEquals(0, tor.stops)
    }

    @Test fun sessionHoldIsReleasedOnSuccessFailureAndCancel() = runBlocking {
        // Success: held while the session runs, gone after release, and its
        // own hold doesn't keep it from stopping the Tor it started.
        val ok = FakeTor(EnumTorState.OFF).apply { readyAfterPolls = 2 }
        val s1 = session(ok)
        assertEquals(UpdaterTorSession.Outcome.READY, s1.acquire())
        assertTrue(s1.holdsTor); assertTrue(TorUsers.inUse())
        s1.release()
        assertFalse(s1.holdsTor); assertFalse(TorUsers.inUse())
        assertEquals(1, ok.stops)
        // Failure: the same.
        val bad = FakeTor(EnumTorState.OFF).apply { readyAfterPolls = Int.MAX_VALUE }
        val s2 = session(bad)
        assertEquals(UpdaterTorSession.Outcome.TOR_FAILED, s2.acquire())
        assertTrue(TorUsers.inUse())
        s2.release()
        s2.release()
        assertFalse(TorUsers.inUse())
        assertEquals(1, bad.stops)
        // Cancel while waiting for Tor, run the way UpdaterWiring runs a session.
        val slow = FakeTor(EnumTorState.OFF).apply { readyAfterPolls = Int.MAX_VALUE }
        val s3 = UpdaterTorSession(slow, { false }, { 0L }, { delay(it) })
        val job = launch {
            try { s3.acquire() } finally { s3.release() }
        }
        while (!s3.holdsTor) yield()
        assertTrue(TorUsers.inUse())
        job.cancelAndJoin()
        assertFalse(s3.holdsTor); assertFalse(TorUsers.inUse())
        assertEquals(1, slow.stops)
    }

    @Test fun aCheckSessionDoesNotStopTorUnderADownloadSession() = runBlocking {
        val tor = FakeTor(EnumTorState.OFF).apply { readyAfterPolls = 1 }
        val check = session(tor)
        assertEquals(UpdaterTorSession.Outcome.READY, check.acquire())
        assertTrue(check.startedByUpdater)
        val download = session(tor)
        assertEquals(UpdaterTorSession.Outcome.READY, download.acquire())
        assertFalse(download.startedByUpdater)
        check.release()
        assertEquals(0, tor.stops)
        assertEquals(EnumTorState.ON, tor.st)
        download.release()
        assertEquals(0, tor.stops)
        assertFalse(TorUsers.inUse())
    }

    @Test fun launcherAliasNamesArePinned() {
        val manifest = File(ReleaseVectorsTest.root, "app/src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:name=\".ui.MainActivity\""))
        assertTrue(manifest.contains("android:name=\".StealthLauncher\""))
    }
}
