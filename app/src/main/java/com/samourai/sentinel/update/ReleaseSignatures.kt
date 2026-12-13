package com.samourai.sentinel.update

import org.bitcoinj.core.ECKey
import org.bitcoinj.params.MainNetParams
import org.bouncycastle.util.encoders.Base64

/**
 * Verifies one release signature file (RELEASE-BIP47-SIGNATURE.<id>.txt or
 * UPDATE-NOTICE-BIP47-SIGNATURE.<id>.txt) against the pinned signer list.
 *
 * Separate from DojoBaySignatures on purpose: mainnet only, strict
 * (no CRLF normalising, no trimming), a plain line parser with fixed caps
 * and no regexes. It reuses only ECKey.signedMessageToKey and PaymentCode.
 * The rules match the release tool's signedmsg.py, checked by the shared
 * vectors.
 */
object ReleaseSignatures {
    const val BEGIN_MESSAGE = "-----BEGIN BITCOIN SIGNED MESSAGE-----"
    const val BEGIN_SIGNATURE = "-----BEGIN BITCOIN SIGNATURE-----"
    const val END_SIGNATURE = "-----END BITCOIN SIGNATURE-----"
    const val VERSION_LINE = "Version: Bitcoin-qt (1.0)"
    const val ADDRESS_PREFIX = "Address: "
    val ARMOR_LINES = setOf(BEGIN_MESSAGE, BEGIN_SIGNATURE, END_SIGNATURE)
    const val SIGNATURE_FILE_CAP = 4 * 1024
    private const val BASE58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    class Armor(val signedText: String, val address: String, val signature: ByteArray)

    class ParsedLayout(val layout: ReleaseLayouts.Layout, val innerText: String, val code: String)

    class Result(val signer: ReleaseSigner, val layout: ReleaseLayouts.Layout, val header: Int)

    /** PM8T plus 100 to 120 Base58 characters, checked without a regex. */
    fun looksLikeCode(s: String): Boolean {
        if (!s.startsWith("PM8T")) return false
        val n = s.length - 4
        if (n < 100 || n > 120) return false
        for (i in 4 until s.length) if (BASE58.indexOf(s[i]) < 0) return false
        return true
    }

    private fun isCanonicalBase64Of65(s: String): Boolean {
        // 65 bytes encode to 88 characters ending in one '='.
        if (s.length != 88 || s[87] != '=') return false
        for (i in 0 until 87) if (B64.indexOf(s[i]) < 0) return false
        // The last data character carries 2 bits of padding that must be zero.
        return B64.indexOf(s[86]) and 0x03 == 0
    }

    fun parseArmor(data: ByteArray): Armor {
        if (data.size > SIGNATURE_FILE_CAP) ReleaseError.SIZE.fail("signature file over the cap")
        var text = StrictText.decode(data, "signature file")
        if (text.endsWith("\n")) text = text.substring(0, text.length - 1)
        val lines = StrictText.lines(text)
        if (lines.size < 8 || lines[0] != BEGIN_MESSAGE) ReleaseError.ARMOR.fail("missing signed-message header")
        var sigAt = -1
        for (i in 1 until lines.size) if (lines[i] == BEGIN_SIGNATURE) { sigAt = i; break }
        if (sigAt < 0) ReleaseError.ARMOR.fail("missing signature header")
        val tail = lines.subList(sigAt + 1, lines.size)
        if (tail.size != 5) ReleaseError.ARMOR.fail("signature section must be exactly 5 lines")
        if (tail[0] != VERSION_LINE) ReleaseError.ARMOR.fail("unexpected version line")
        if (!tail[1].startsWith(ADDRESS_PREFIX)) ReleaseError.ARMOR.fail("expected an Address: line")
        if (tail[2] != "" || tail[4] != END_SIGNATURE) ReleaseError.ARMOR.fail("malformed end of signature section")
        val body = lines.subList(1, sigAt)
        for (line in body) if (line in ARMOR_LINES) ReleaseError.ARMOR.fail("armor line inside the signed text")
        val sigLine = tail[3]
        if (!isCanonicalBase64Of65(sigLine)) ReleaseError.SIGNATURE_ENCODING.fail("signature is not 65 bytes of canonical base64")
        val sig = Base64.decode(sigLine)
        if (sig.size != 65) ReleaseError.SIGNATURE_ENCODING.fail("signature is not 65 bytes")
        return Armor(body.joinToString("\n"), tail[1].substring(ADDRESS_PREFIX.length), sig)
    }

    fun parseLayout(signedText: String, document: String?): ParsedLayout {
        val lines = StrictText.lines(signedText)
        val last = lines.last()
        if (last == "") ReleaseError.LAYOUT.fail("trailing newline after the BIP47 line")
        if (!last.startsWith(ReleaseLayouts.BIP47_LINE_PREFIX)) {
            if (lines.size >= 2 && lines[lines.size - 2].trim() == "BIP47:" && looksLikeCode(last)) {
                ReleaseError.LAYOUT.fail("the BIP47 line is split over two lines")
            }
            ReleaseError.LAYOUT.fail("the last line must be the BIP47 line")
        }
        val code = last.substring(ReleaseLayouts.BIP47_LINE_PREFIX.length)
        if (!looksLikeCode(code)) ReleaseError.LAYOUT.fail("the BIP47 line doesn't hold a PM8T payment code")
        val tail = ReleaseLayouts.SEPARATOR + last
        if (lines.size < 3 || lines[lines.size - 2] != "" || !signedText.endsWith(tail)) {
            ReleaseError.LAYOUT.fail("the BIP47 line must follow exactly one blank line")
        }
        val body = signedText.substring(0, signedText.length - tail.length)
        if (body.endsWith("\n")) ReleaseError.LAYOUT.fail("more than one blank line before the BIP47 line")
        val (layout, inner) = ReleaseLayouts.splitPrefix(body)
        if (inner.isEmpty() || inner.startsWith("\n")) ReleaseError.LAYOUT.fail("blank line after the layout prefix")
        if (document != null && inner != document) {
            if (body.endsWith(document) || body.startsWith(document) || inner.endsWith(document)) {
                ReleaseError.LAYOUT.fail("the text is wrapped in an unrecognized prefix or suffix")
            }
            ReleaseError.DOCUMENT_MISMATCH.fail("the signed text isn't the released file")
        }
        return ParsedLayout(layout, inner, code)
    }

    /**
     * Mainnet P2PKH address of the key that made [signature] over [text].
     * Only 65-byte signatures with a compressed-key header (31 to 34).
     */
    fun recoverAddress(text: String, signature: ByteArray): String {
        if (signature.size != 65) ReleaseError.SIGNATURE_ENCODING.fail("signature is not 65 bytes")
        val header = signature[0].toInt() and 0xFF
        if (header !in 31..34) ReleaseError.BAD_HEADER.fail("not a compressed-key header (31-34)")
        return try {
            ECKey.signedMessageToKey(text, Base64.toBase64String(signature))
                .toAddress(MainNetParams.get()).toString()
        } catch (e: Exception) {
            ReleaseError.BAD_SIGNATURE.fail("no public key can be recovered")
        }
    }

    /**
     * Order: armor, layout and text, pinned code, file name, pinned mainnet
     * address, then the signature itself.
     */
    fun verifySignatureFile(
        data: ByteArray,
        document: String,
        signers: ReleaseSignerList,
        expectedSignerId: String? = null,
    ): Result {
        val armor = parseArmor(data)
        val layout = parseLayout(armor.signedText, document)
        val signer = signers.byCode(layout.code) ?: ReleaseError.UNKNOWN_CODE.fail("payment code isn't on the signer list")
        if (expectedSignerId != null && signer.id != expectedSignerId) {
            ReleaseError.SIGNER_MISMATCH.fail("file is named for another signer")
        }
        if (armor.address != signer.notificationAddress) {
            ReleaseError.ADDRESS_MISMATCH.fail("Address isn't the signer's pinned mainnet notification address")
        }
        val recovered = recoverAddress(armor.signedText, armor.signature)
        if (recovered != signer.notificationAddress) ReleaseError.BAD_SIGNATURE.fail("signature doesn't verify")
        return Result(signer, layout.layout, armor.signature[0].toInt() and 0xFF)
    }
}
