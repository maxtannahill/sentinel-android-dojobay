package com.samourai.sentinel.update

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Runs the shared release-signing vectors (test-vectors/release-signing,
 * the same files the release tool's tests read) through the app's verifier.
 */
class ReleaseVectorsTest {
    companion object {
        val root: File = File(System.getProperty("sentinel.rootDir") ?: "..").absoluteFile
        val vectors = File(root, "test-vectors/release-signing")

        fun signers(o: JSONObject): List<ReleaseSigner> {
            val arr = o.getJSONArray("signers")
            return (0 until arr.length()).map {
                val s = arr.getJSONObject(it)
                ReleaseSigner(s.getString("id"), s.getString("name"), s.getString("paymentCode"), s.getString("notificationAddress"))
            }
        }

        fun signerList(file: File): ReleaseSignerList {
            val o = JSONObject(file.readText())
            return ReleaseSignerList(o.getInt("threshold"), signers(o))
        }

        fun outcome(block: () -> Unit): String = try {
            block()
            "valid"
        } catch (e: ReleaseException) {
            e.code.code
        }

        fun readRelease(dir: File, sl: ReleaseSignerList): Map<String, ByteArray> {
            val names = mutableListOf(UpdateNotice.FILE_NAME, ReleaseMessage.FILE_NAME, Sha256Sums.FILE_NAME)
            for (p in listOf(UpdateNotice.SIGNATURE_PREFIX, ReleaseMessage.SIGNATURE_PREFIX)) {
                sl.signers.forEach { names += ReleaseVerifier.signatureFileName(p, it.id) }
            }
            return names.mapNotNull { n -> File(dir, n).takeIf { it.exists() }?.let { n to it.readBytes() } }.toMap()
        }
    }

    @Test fun throwawaySignatureVectors() {
        val data = JSONObject(File(vectors, "signatures.throwaway.json").readText())
        val sl = signerList(File(vectors, data.getString("signerList")))
        val cases = data.getJSONArray("cases")
        val layouts = HashSet<ReleaseLayouts.Layout>()
        assertTrue(cases.length() >= 25)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            var res: ReleaseSignatures.Result? = null
            val got = outcome {
                res = ReleaseSignatures.verifySignatureFile(c.getString("signatureFile").toByteArray(Charsets.UTF_8), c.getString("document"), sl)
            }
            assertEquals(c.getString("id"), c.getString("expect"), got)
            if (c.optBoolean("bitcoinMessageValid")) {
                // A genuine signed message that the release layout rules still refuse (split BIP47 line).
                val armor = ReleaseSignatures.parseArmor(c.getString("signatureFile").toByteArray(Charsets.UTF_8))
                val recovered = ReleaseSignatures.recoverAddress(armor.signedText, armor.signature)
                assertTrue(c.getString("id"), sl.signers.any { it.notificationAddress == recovered })
            }
            res?.let {
                assertEquals(c.getString("id"), c.getString("layout"), it.layout.name.lowercase())
                assertEquals(c.getString("signer"), it.signer.id)
                layouts.add(it.layout)
            }
        }
        assertEquals(ReleaseLayouts.Layout.values().toSet(), layouts)
    }

    /**
     * The real vectors are Ashigaru Mobile and Ashigaru Desktop signatures
     * from one listed signer over a short plain text, with no operational
     * fields (see the vectors' README).
     */
    @Test fun realSignatureVectorsAgainstPinnedList() {
        val cases = JSONObject(File(vectors, "real-signatures.json").readText()).getJSONArray("cases")
        assertTrue(cases.length() >= 2)
        val headers = HashSet<Int>()
        val signedBy = HashSet<String>()
        val layouts = HashSet<String>()
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val raw = c.getString("signatureFile").toByteArray(Charsets.UTF_8)
            var res: ReleaseSignatures.Result? = null
            val got = outcome { res = ReleaseSignatures.verifySignatureFile(raw, c.getString("document"), PinnedReleaseSigners.LIST) }
            assertEquals(c.getString("id"), c.getString("expect"), got)
            val armor = ReleaseSignatures.parseArmor(raw)
            headers.add(armor.signature[0].toInt())
            assertEquals(c.getString("id"), c.getInt("header"), armor.signature[0].toInt())
            res?.let {
                signedBy.add(it.signer.id)
                layouts.add(it.layout.name.lowercase())
                assertEquals(c.getString("signer"), it.signer.id)
                assertEquals(c.getString("layout"), it.layout.name.lowercase())
                assertEquals(ReleaseLayouts.wrap(it.layout, c.getString("document"), it.signer.paymentCode), armor.signedText)
            }
        }
        assertTrue(headers.containsAll(listOf(31, 32)))
        assertEquals(setOf("mobile", "desktop"), layouts)
        assertTrue(signedBy.isNotEmpty())
        assertTrue(PinnedReleaseSigners.LIST.signers.map { it.id }.containsAll(signedBy))
    }

    @Test fun releaseVectorsMatchTheReleaseTool() {
        val dirs = File(vectors, "releases").listFiles()!!.filter { it.isDirectory }.sortedBy { it.name }
        assertTrue(dirs.size >= 20)
        for (d in dirs) {
            val meta = JSONObject(File(d, "case.json").readText())
            val sl = signerList(File(d, meta.getString("signerList")))
            val got = outcome {
                ReleaseVerifier.verifySignedFiles(
                    readRelease(d, sl), sl,
                    nowEpochSeconds = UtcTime.parse(meta.getString("now")),
                    expectedCert = meta.getString("expectedCert"),
                    lastIssuedEpochSeconds = if (meta.has("minIssued")) UtcTime.parse(meta.getString("minIssued")) else null,
                    highestSeen = if (meta.has("minVersion")) ReleaseVersion.parse(meta.getString("minVersion")) else null,
                    installedVersionCode = if (meta.has("installedVersion")) ReleaseVersion.parse(meta.getString("installedVersion")).versionCode else null,
                    repo = meta.getString("repo"),
                )
            }
            assertEquals(d.name, meta.getString("expect"), got)
        }
    }

    @Test fun validReleaseReportsLayoutsAndPassesUrlRule() {
        val d = File(vectors, "releases/valid-2of3")
        val sl = signerList(File(vectors, "signer-list.throwaway.json"))
        val v = ReleaseVerifier.verifySignedFiles(readRelease(d, sl), sl, UtcTime.parse("2027-02-01T00:00:00Z"),
            "13c1193afeecc49d3cd146865fc015bae73008013b6b04429528993c59d4bac2")
        assertEquals(mapOf("alice" to ReleaseLayouts.Layout.MOBILE, "bob" to ReleaseLayouts.Layout.DESKTOP),
            v.noticeSigners.associate { it.signer.id to it.layout })
        ReleaseUrls.checkRelease(v.notice)
        assertEquals("/releases/v6.1.0/Sentinel_v6.1.0_production.apk", ReleaseUrls.releasePath(v.notice.tag, v.notice.apkFile))
    }

    @Test fun historicalUppercaseTagVerifiesButIsNotDownloaded() {
        val d = File(vectors, "releases/historical-uppercase-tag")
        val sl = signerList(File(vectors, "signer-list.throwaway.json"))
        val v = ReleaseVerifier.verifySignedFiles(readRelease(d, sl), sl, UtcTime.parse("2027-02-01T00:00:00Z"), null)
        assertEquals("url-rule", outcome { ReleaseUrls.checkRelease(v.notice) })
    }

    @Test fun pinnedListMatchesDocsReleaseSigners() {
        val md = File(root, "docs/release-signers.md").readText()
        val begin = md.indexOf("<!-- signer-list:begin -->")
        val end = md.indexOf("<!-- signer-list:end -->")
        assertTrue(begin in 0 until end)
        val block = md.substring(begin, end)
        val json = JSONObject(block.substring(block.indexOf('{'), block.lastIndexOf('}') + 1))
        assertEquals("mainnet", json.getString("network"))
        assertEquals(PinnedReleaseSigners.THRESHOLD, json.getInt("threshold"))
        assertEquals(signers(json), PinnedReleaseSigners.LIST.signers)
        PinnedReleaseSigners.LIST.checkPins()
    }
}
