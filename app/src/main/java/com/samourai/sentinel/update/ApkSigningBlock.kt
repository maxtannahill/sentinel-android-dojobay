package com.samourai.sentinel.update

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Reads the downloaded APK's signing block: the v2, v3 and v3.1 blocks and
 * every signer in each, the same way the release tool does
 * (tools/sentinel-release, apk.py). It doesn't check any signature; the
 * APK's sha256 is already pinned by the signed MESSAGE.txt, and Android
 * checks the signatures at install. It runs on every API level, so the
 * rotation rule doesn't depend on what PackageManager reports below API 28.
 *
 * Key rotation is unsupported (ADR 0002). An APK counts as rotated when its
 * v2, v3 and v3.1 blocks don't all name one and the same signer
 * certificate (every signer in every block is compared), or when a v3 or
 * v3.1 signer carries a proof-of-rotation lineage or a rotation minimum SDK
 * attribute.
 */
object ApkSigningBlock {
    const val V2_BLOCK_ID = 0x7109871A
    const val V3_BLOCK_ID = 0xF05368C0.toInt()
    const val V31_BLOCK_ID = 0x1B93AD61
    const val PROOF_OF_ROTATION_ATTR_ID = 0x3BA06F8C
    const val ROTATION_MIN_SDK_VERSION_ATTR_ID = 0x559F8B02

    /** Well above any real signing block, so a corrupt size can't make us read the whole APK. */
    const val MAX_BLOCK_BYTES = 8L * 1024 * 1024

    private val MAGIC = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)
    private val EOCD_SIG = byteArrayOf(0x50, 0x4B, 0x05, 0x06)
    private const val EOCD_MAX_SEARCH = 65_557

    private val SCHEMES = listOf("v2" to V2_BLOCK_ID, "v3" to V3_BLOCK_ID, "v3.1" to V31_BLOCK_ID)
    private val ROTATION_ATTRS = mapOf(
        PROOF_OF_ROTATION_ATTR_ID to "a proof-of-rotation lineage",
        ROTATION_MIN_SDK_VERSION_ATTR_ID to "a rotation minimum SDK version",
    )

    class Signer(val certSha256: String, val rotationAttrs: List<String>)

    class Signers(
        /** Scheme ("v2", "v3", "v3.1") to its signers in block order, for the blocks present. */
        val byScheme: Map<String, List<Signer>>,
    ) {
        /** Every signer certificate digest in every block, distinct. */
        val certDigests: Set<String> get() = byScheme.values.flatten().map { it.certSha256 }.toSet()

        /** Why the APK counts as rotated, or null. */
        val rotation: String?
            get() {
                if (certDigests.size > 1) return "the APK's signer certificates differ across its signature blocks"
                for ((scheme, found) in byScheme) {
                    for (s in found) if (s.rotationAttrs.isNotEmpty()) return "the APK's $scheme signer carries ${s.rotationAttrs[0]}"
                }
                return null
            }
    }

    private fun fail(message: String): Nothing = ReleaseError.APK_FORMAT.fail(message)

    fun read(apk: File): Signers = try {
        RandomAccessFile(apk, "r").use { read(it) }
    } catch (e: IOException) {
        fail("can't read the APK")
    }

    private fun read(f: RandomAccessFile): Signers {
        val length = f.length()
        val tailLen = minOf(length, EOCD_MAX_SEARCH.toLong()).toInt()
        val tail = ByteArray(tailLen)
        f.seek(length - tailLen)
        f.readFully(tail)
        val eocd = lastIndexOf(tail, EOCD_SIG)
        if (eocd < 0 || eocd + 20 > tailLen) fail("not a zip file")
        val cdOffset = u32At(tail, eocd + 16)
        if (cdOffset < 32 || cdOffset > length) fail("no APK Signing Block (v2/v3 signature required)")
        val footer = ByteArray(24)
        f.seek(cdOffset - 24)
        f.readFully(footer)
        if (!footer.copyOfRange(8, 24).contentEquals(MAGIC)) fail("no APK Signing Block (v2/v3 signature required)")
        val size = u64At(footer, 0)
        if (size < 24 || size > MAX_BLOCK_BYTES || size + 8 > cdOffset) fail("corrupt APK Signing Block")
        val block = ByteArray((size + 8).toInt())
        f.seek(cdOffset - size - 8)
        f.readFully(block)
        return parse(block)
    }

    /** The whole APK Signing Block, from its leading size field to the magic. */
    fun parse(block: ByteArray): Signers {
        val c = Cursor(block, 0, block.size)
        if (block.size < 32 || c.u64() != block.size - 8L) fail("corrupt APK Signing Block")
        val pairs = HashMap<Int, Cursor>()
        val end = block.size - 24
        while (c.pos < end) {
            val pairLen = c.u64()
            if (pairLen < 4 || pairLen > end - c.pos) fail("corrupt APK Signing Block")
            val value = c.take(pairLen.toInt())
            val id = value.u32()
            // Android uses the first pair with an ID; refuse a repeat rather than read it differently.
            if (pairs.containsKey(id)) fail("APK Signing Block repeats a block ID")
            pairs[id] = value
        }
        if (c.pos != end) fail("corrupt APK Signing Block")
        val found = LinkedHashMap<String, List<Signer>>()
        for ((scheme, id) in SCHEMES) pairs[id]?.let { found[scheme] = signers(it, scheme) }
        if ("v2" !in found && "v3" !in found) fail("APK has no v2 or v3 signature")
        return Signers(found)
    }

    private fun signers(block: Cursor, scheme: String): List<Signer> {
        val list = block.lp().seq()
        if (list.isEmpty()) fail("APK $scheme block has no signer")
        if (scheme == "v2" && list.size != 1) fail("APK must have exactly one signer")
        return list.map { raw ->
            val signedData = raw.lp()
            signedData.lp() // digests
            val certs = signedData.lp().seq()
            if (certs.isEmpty()) fail("APK signer has no certificate")
            val attrs = ArrayList<String>()
            if (scheme != "v2" && signedData.remaining > 0) {
                signedData.u32() // minSdkVersion
                signedData.u32() // maxSdkVersion
                for (attr in signedData.lp().seq()) {
                    ROTATION_ATTRS[attr.u32()]?.let { attrs += it }
                }
            }
            Signer(PackageSigning.certSha256(certs[0].bytes()), attrs)
        }
    }

    /** Little-endian reads over a window of [data]; any read past [end] is a format error. */
    private class Cursor(val data: ByteArray, var pos: Int, val end: Int) {
        val remaining get() = end - pos

        private fun need(n: Int) {
            if (n < 0 || n > remaining) fail("corrupt APK Signing Block")
        }

        fun u32(): Int {
            need(4)
            var v = 0
            for (i in 3 downTo 0) v = (v shl 8) or (data[pos + i].toInt() and 0xFF)
            pos += 4
            return v
        }

        fun u64(): Long {
            need(8)
            var v = 0L
            for (i in 7 downTo 0) v = (v shl 8) or (data[pos + i].toLong() and 0xFF)
            pos += 8
            if (v < 0) fail("corrupt APK Signing Block")
            return v
        }

        fun take(n: Int): Cursor {
            need(n)
            return Cursor(data, pos, pos + n).also { pos += n }
        }

        /** A uint32 length-prefixed slice. */
        fun lp(): Cursor {
            val n = u32().toLong() and 0xFFFFFFFFL
            if (n > remaining) fail("corrupt APK Signing Block")
            return take(n.toInt())
        }

        fun seq(): List<Cursor> {
            val out = ArrayList<Cursor>()
            while (remaining > 0) out += lp()
            return out
        }

        fun bytes(): ByteArray = data.copyOfRange(pos, end)
    }

    private fun lastIndexOf(a: ByteArray, pat: ByteArray): Int {
        var i = a.size - pat.size
        while (i >= 0) {
            var j = 0
            while (j < pat.size && a[i + j] == pat[j]) j++
            if (j == pat.size) return i
            i--
        }
        return -1
    }

    private fun u32At(a: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 3 downTo 0) v = (v shl 8) or (a[off + i].toLong() and 0xFF)
        return v
    }

    private fun u64At(a: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (a[off + i].toLong() and 0xFF)
        return v
    }
}
