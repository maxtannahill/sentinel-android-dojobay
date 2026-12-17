package com.samourai.sentinel.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import com.samourai.sentinel.update.SigningBlockFixtures.S
import java.io.File

/** Builds APK Signing Blocks byte for byte, in the layout apksigner writes. */
object SigningBlockFixtures {
    val MAGIC = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)
    val CERT_A = "throwaway certificate A".toByteArray()
    val CERT_B = "throwaway certificate B".toByteArray()

    fun u32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    fun u64(v: Long) = ByteArray(8) { (v shr (8 * it)).toByte() }
    fun u16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
    fun lp(b: ByteArray) = u32(b.size) + b
    fun seq(items: List<ByteArray>) = items.fold(ByteArray(0)) { acc, it -> acc + lp(it) }

    class S(val cert: ByteArray, val attrs: List<Int> = emptyList(), val extraCerts: List<ByteArray> = emptyList())

    fun schemeBlock(v3: Boolean, signers: List<S>): ByteArray = lp(seq(signers.map { s ->
        val digests = seq(listOf(u32(0x0103) + lp(ByteArray(32))))
        val certs = seq(listOf(s.cert) + s.extraCerts)
        val attrs = seq(s.attrs.map { u32(it) + ByteArray(4) })
        val signedData = lp(digests) + lp(certs) + (if (v3) u32(24) + u32(Int.MAX_VALUE) else ByteArray(0)) + lp(attrs)
        lp(signedData) + lp(seq(listOf(u32(0x0103) + lp(ByteArray(16))))) + lp(ByteArray(16))
    }))

    fun pair(id: Int, value: ByteArray) = u64(4L + value.size) + u32(id) + value

    fun block(pairs: List<ByteArray>): ByteArray {
        val body = pairs.fold(ByteArray(0)) { acc, it -> acc + it }
        val size = body.size + 24L
        return u64(size) + body + u64(size) + MAGIC
    }

    fun blocks(v2: List<S>? = null, v3: List<S>? = null, v31: List<S>? = null): ByteArray = block(listOfNotNull(
        v2?.let { pair(ApkSigningBlock.V2_BLOCK_ID, schemeBlock(false, it)) },
        v3?.let { pair(ApkSigningBlock.V3_BLOCK_ID, schemeBlock(true, it)) },
        v31?.let { pair(ApkSigningBlock.V31_BLOCK_ID, schemeBlock(true, it)) },
    ))

    /** A zip with no entries: some leading bytes, the signing block, an empty central directory, the EOCD. */
    fun apk(signingBlock: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("PK\u0003\u0004 local entries stand-in".toByteArray())
        out.write(signingBlock)
        val cdOffset = out.size()
        out.write(byteArrayOf(0x50, 0x4B, 0x05, 0x06) + u16(0) + u16(0) + u16(0) + u16(0) + u32(0) + u32(cdOffset) + u16(0))
        return out.toByteArray()
    }

    fun single(cert: ByteArray = CERT_A) = blocks(v2 = listOf(S(cert)), v3 = listOf(S(cert)))

    fun signersOf(cert: String) = ApkSigningBlock.Signers(mapOf(
        "v2" to listOf(ApkSigningBlock.Signer(cert, emptyList())),
        "v3" to listOf(ApkSigningBlock.Signer(cert, emptyList())),
    ))
}

class ApkSigningBlockTest {
    private val f = SigningBlockFixtures
    private val a = PackageSigning.certSha256(f.CERT_A)
    private val b = PackageSigning.certSha256(f.CERT_B)
    private fun code(block: () -> Unit) = ReleaseVectorsTest.outcome(block)
    private fun file(bytes: ByteArray) = File.createTempFile("signing", ".apk").apply { writeBytes(bytes); deleteOnExit() }
    private fun rotation(block: ByteArray) = ApkSigningBlock.parse(block).rotation

    @Test fun oneSignerEverywhereIsNotRotated() {
        val s = ApkSigningBlock.read(file(f.apk(f.single())))
        assertEquals(setOf("v2", "v3"), s.byScheme.keys)
        assertEquals(setOf(a), s.certDigests)
        assertNull(s.rotation)
        assertNull(rotation(f.blocks(v2 = listOf(S(f.CERT_A)))))
        assertNull(rotation(f.blocks(v3 = listOf(S(f.CERT_A)))))
        assertNull(rotation(f.blocks(v2 = listOf(S(f.CERT_A)), v3 = listOf(S(f.CERT_A)), v31 = listOf(S(f.CERT_A)))))
        // v3 may list a signer per SDK range; the same cert in each is fine.
        assertNull(rotation(f.blocks(v2 = listOf(S(f.CERT_A)), v3 = listOf(S(f.CERT_A), S(f.CERT_A)))))
        // Only a signer's own (first) cert is compared, and unknown attributes are ignored.
        assertNull(rotation(f.blocks(v3 = listOf(S(f.CERT_A, attrs = listOf(0x12345678), extraCerts = listOf(f.CERT_B))))))
    }

    @Test fun anySignerDifferenceIsRotation() {
        // apksigner's default rotation: the old signer in v2 and v3, the new one in v3.1.
        assertTrue(rotation(f.blocks(v2 = listOf(S(f.CERT_A)), v3 = listOf(S(f.CERT_A)), v31 = listOf(S(f.CERT_B))))!!.contains("differ"))
        assertTrue(rotation(f.blocks(v2 = listOf(S(f.CERT_A)), v3 = listOf(S(f.CERT_B))))!!.contains("differ"))
        assertTrue(rotation(f.blocks(v2 = listOf(S(f.CERT_A)), v3 = listOf(S(f.CERT_A), S(f.CERT_B))))!!.contains("differ"))
        assertEquals(setOf(a, b), ApkSigningBlock.parse(f.blocks(v2 = listOf(S(f.CERT_A)), v31 = listOf(S(f.CERT_B)), v3 = listOf(S(f.CERT_A)))).certDigests)
    }

    @Test fun rotationAttributesAreRotationEvenWithOneCert() {
        val por = ApkSigningBlock.PROOF_OF_ROTATION_ATTR_ID
        val minSdk = ApkSigningBlock.ROTATION_MIN_SDK_VERSION_ATTR_ID
        assertEquals("the APK's v3 signer carries a proof-of-rotation lineage",
            rotation(f.blocks(v2 = listOf(S(f.CERT_A)), v3 = listOf(S(f.CERT_A, listOf(por))))))
        assertEquals("the APK's v3.1 signer carries a rotation minimum SDK version",
            rotation(f.blocks(v3 = listOf(S(f.CERT_A)), v31 = listOf(S(f.CERT_A, listOf(minSdk))))))
        // v2 has no such attributes; an ID there means nothing.
        assertNull(rotation(f.blocks(v2 = listOf(S(f.CERT_A, listOf(por))))))
    }

    @Test fun malformedBlocksAreApkFormat() {
        assertEquals("apk-format", code { ApkSigningBlock.read(file("not an apk".toByteArray())) })
        assertEquals("apk-format", code { ApkSigningBlock.read(file(ByteArray(0))) })
        val noBlock = f.apk(ByteArray(0))
        assertEquals("apk-format", code { ApkSigningBlock.read(file(noBlock)) })
        val good = f.single()
        val badMagic = good.copyOf().also { it[it.size - 1] = 'x'.code.toByte() }
        assertEquals("apk-format", code { ApkSigningBlock.read(file(f.apk(badMagic))) })
        val sizeMismatch = good.copyOf().also { it[0] = (it[0] + 1).toByte() }
        assertEquals("apk-format", code { ApkSigningBlock.parse(sizeMismatch) })
        // Only v3.1, or neither v2 nor v3.
        assertEquals("apk-format", code { ApkSigningBlock.parse(f.blocks(v31 = listOf(S(f.CERT_A)))) })
        assertEquals("apk-format", code { ApkSigningBlock.parse(f.block(listOf(f.pair(0x42726577, ByteArray(8))))) })
        // A repeated block ID is refused, as the release tool does.
        val v2 = f.pair(ApkSigningBlock.V2_BLOCK_ID, f.schemeBlock(false, listOf(S(f.CERT_A))))
        assertEquals("apk-format", code { ApkSigningBlock.parse(f.block(listOf(v2, v2))) })
        // More than one v2 signer, a signer with no cert, an empty block.
        assertEquals("apk-format", code { ApkSigningBlock.parse(f.blocks(v2 = listOf(S(f.CERT_A), S(f.CERT_A)))) })
        assertEquals("apk-format", code { ApkSigningBlock.parse(f.blocks(v3 = listOf())) })
        // Every length prefix that runs past its parent.
        val parsed = f.blocks(v2 = listOf(S(f.CERT_A)), v3 = listOf(S(f.CERT_A, listOf(ApkSigningBlock.PROOF_OF_ROTATION_ATTR_ID))))
        var refused = 0
        for (i in 8 until parsed.size - 24) {
            val broken = parsed.copyOf().also { it[i] = 0xFF.toByte() }
            val got = code { ApkSigningBlock.parse(broken) }
            assertTrue(got, got == "apk-format" || got == "valid")
            if (got == "apk-format") refused++
        }
        assertTrue(refused > 0)
    }
}
