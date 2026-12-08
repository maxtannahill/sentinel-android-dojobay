package com.samourai.sentinel.util

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.helpers.JsonSource
import com.samourai.sentinel.helpers.SafeJson
import com.samourai.wallet.segwit.bech32.Bech32Segwit
import com.samourai.wallet.util.XPUB
import com.sparrowwallet.hummingbird.registry.CryptoCoinInfo
import com.sparrowwallet.hummingbird.registry.CryptoKeypath
import com.sparrowwallet.hummingbird.registry.CryptoOutput
import com.sparrowwallet.hummingbird.registry.ScriptExpression
import com.sparrowwallet.hummingbird.registry.pathcomponent.IndexPathComponent
import com.sparrowwallet.hummingbird.registry.pathcomponent.PairPathComponent
import com.sparrowwallet.hummingbird.registry.pathcomponent.WildcardPathComponent
import java.nio.ByteBuffer
import org.bitcoinj.core.Address
import org.bitcoinj.core.Base58
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.Utils
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.TestNet3Params
import org.bouncycastle.util.encoders.Hex
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * One watch-only account (or loose address) a descriptor payload carries.
 *
 * [pubKey] is the account key with the SLIP-132 version bytes Sentinel
 * stores (tpub/xpub for BIP44, upub/ypub for BIP49, vpub/zpub for
 * BIP84), or the address for [AddressTypes.ADDRESS]. [fingerprint] and
 * [path] come from the key origin and are null when the descriptor has
 * none. [testnet] is null for a raw public key, which has no network of
 * its own. [chains] are the BIP32 chains the descriptor listed: 0 for
 * receive, 1 for change.
 */
internal data class DescriptorAccount(
    val type: AddressTypes,
    val pubKey: String,
    val fingerprint: String?,
    val path: String?,
    val testnet: Boolean?,
    val firstReceive: String?,
    val chains: Set<Int>,
    val notes: List<String>
)

internal sealed class DescriptorImport {
    /** What can be imported, and every descriptor that can't, with its reason. */
    data class Parsed(
        val accounts: List<DescriptorAccount>,
        val skipped: List<String>
    ) : DescriptorImport()

    /** Nothing in the payload is imported, for [reason]. */
    data class Refused(val reason: String) : DescriptorImport()
}

/**
 * #617: BIP380 output descriptors on the add-key door.
 *
 * Text descriptors need a valid checksum. The functions Sentinel can
 * track are wpkh (BIP84), sh(wpkh) (BIP49) and pkh (BIP44) over an
 * account key ranged over both chains (<0;1>), receive (0) or change (1)
 * with a final wildcard, plus a non-taproot
 * addr() or a single public key, which become loose addresses. Taproot,
 * multisig and other scripts are named skips. Private keys anywhere in
 * the payload refuse all of it.
 */
internal object DescriptorImportParser {

    const val MAX_DESCRIPTORS = 64

    const val PRIVATE_KEY_REFUSAL =
        "This payload contains a private key. Sentinel is watch-only, so nothing in it was imported. " +
            "Export the watch-only (public) descriptor from your wallet instead."
    const val MIXED_NETWORK_REFUSAL =
        "This payload mixes mainnet and testnet keys, so nothing in it was imported."
    const val TOO_MANY_REFUSAL =
        "This payload carries more than $MAX_DESCRIPTORS descriptors."

    private val FUNCTION_START = Regex(
        "^(sh|wsh|pk|pkh|wpkh|combo|multi|sortedmulti|multi_a|sortedmulti_a|tr|rawtr|addr|raw|sp|musig)\\("
    )
    private const val B58 = "1-9A-HJ-NP-Za-km-z"
    private val EXTENDED_PRIVATE = Regex("[xtyzuvXTYZUV]prv[$B58]{20,}")
    private val WIF_CANDIDATE = Regex("(?<![$B58])[$B58]{51,52}(?![$B58])")
    private val ORIGIN = Regex("^\\[([0-9a-fA-F]{8})((?:/[0-9]+['hH]?)*)\\]")
    private val COMPRESSED_HEX = Regex("^0[23][0-9a-fA-F]{64}$")
    private val UNCOMPRESSED_HEX = Regex("^04[0-9a-fA-F]{128}$")

    /**
     * The payload's descriptors, or null when [text] is not a descriptor
     * payload at all (a bare key, an address, pairing JSON, anything
     * else), so the existing arms see it unchanged.
     */
    fun parse(text: String, appTestnet: Boolean): DescriptorImport? {
        val candidates = candidates(text.trim()) ?: return null
        if (containsPrivateKey(text)) return DescriptorImport.Refused(PRIVATE_KEY_REFUSAL)
        if (candidates.size > MAX_DESCRIPTORS) return DescriptorImport.Refused(TOO_MANY_REFUSAL)

        val merged = LinkedHashMap<Pair<AddressTypes, String>, Partial>()
        val seenBodies = HashSet<String>()
        val skipped = ArrayList<String>()
        for (candidate in candidates) {
            when (val one = parseOne(candidate, appTestnet)) {
                is One.Skip -> skipped.add(one.reason)
                is One.Item -> {
                    if (!seenBodies.add(one.body)) {
                        skipped.add("${one.label}: duplicate descriptor, already in this payload")
                        continue
                    }
                    val key = one.partial.type to one.partial.pubKey
                    val existing = merged[key]
                    if (existing == null) merged[key] = one.partial
                    else merged[key] = existing.mergeWith(one.partial)
                }
            }
        }
        val accounts = merged.values.map { it.toAccount() }
        val networks = accounts.mapNotNull { it.testnet }.toSet()
        if (networks.size > 1) return DescriptorImport.Refused(MIXED_NETWORK_REFUSAL)
        return DescriptorImport.Parsed(accounts, skipped)
    }

    /** The BIP380 checksum of [body], or null if [body] has a character outside the input charset. */
    fun checksum(body: String): String? {
        var c = 1L
        var cls = 0
        var clsCount = 0
        for (ch in body) {
            val pos = INPUT_CHARSET.indexOf(ch)
            if (pos == -1) return null
            c = polymod(c, pos and 31)
            cls = cls * 3 + (pos shr 5)
            if (++clsCount == 3) {
                c = polymod(c, cls)
                cls = 0
                clsCount = 0
            }
        }
        if (clsCount > 0) c = polymod(c, cls)
        repeat(8) { c = polymod(c, 0) }
        c = c xor 1L
        val out = StringBuilder()
        for (j in 0 until 8) out.append(CHECKSUM_CHARSET[((c ushr (5 * (7 - j))) and 31L).toInt()])
        return out.toString()
    }

    private const val INPUT_CHARSET =
        "0123456789()[],'/*abcdefgh@:$%{}" +
            "IJKLMNOPQRSTUVWXYZ&+-.;<=>?!^_|~" +
            "ijklmnopqrstuvwxyzABCDEFGH`#\"\\ "
    private const val CHECKSUM_CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private val GENERATOR = longArrayOf(0xf5dee51989L, 0xa9fdca3312L, 0x1bab10e32dL, 0x3706b1677aL, 0x644d626ffdL)

    private fun polymod(c: Long, value: Int): Long {
        val c0 = c ushr 35
        var r = ((c and 0x7ffffffffL) shl 5) xor value.toLong()
        for (i in 0 until 5) {
            if ((c0 ushr i) and 1L != 0L) r = r xor GENERATOR[i]
        }
        return r
    }

    /**
     * Descriptor strings out of plain text (Sparrow's paste or .txt
     * export: '#' comment lines skipped, a descriptor wrapped across
     * lines joined) or JSON (Bitcoin Core listdescriptors, or an array of
     * strings or {"desc": ...} objects).
     */
    private fun candidates(text: String): List<String>? {
        if (text.isEmpty()) return null
        if (text.startsWith("{") || text.startsWith("[")) return jsonCandidates(text)
        val out = ArrayList<StringBuilder>()
        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            for (token in line.split(Regex("\\s+"))) {
                if (FUNCTION_START.containsMatchIn(token)) out.add(StringBuilder(token))
                else if (out.isEmpty()) return null
                else out.last().append(token)
            }
        }
        return out.map { it.toString() }.ifEmpty { null }
    }

    private fun jsonCandidates(text: String): List<String>? {
        val array: JSONArray = try {
            if (text.startsWith("{")) {
                val obj = SafeJson.parseObject(text, JsonSource.LOCAL)
                obj.optJSONArray("descriptors") ?: return null
            } else {
                SafeJson.parseArray(text, JsonSource.LOCAL)
            }
        } catch (_: JSONException) {
            return null
        }
        val out = ArrayList<String>()
        for (i in 0 until array.length()) {
            when (val entry = array.opt(i)) {
                is String -> out.add(entry.trim())
                is JSONObject -> entry.optString("desc", "").trim().takeIf { it.isNotEmpty() }?.let { out.add(it) }
            }
        }
        if (out.isEmpty() || out.none { FUNCTION_START.containsMatchIn(it) }) return null
        return out
    }

    private fun containsPrivateKey(text: String): Boolean {
        if (EXTENDED_PRIVATE.containsMatchIn(text)) return true
        return WIF_CANDIDATE.findAll(text).any { isWif(it.value) }
    }

    private fun isWif(token: String): Boolean = try {
        val bytes = Base58.decodeChecked(token)
        (bytes.size == 33 || (bytes.size == 34 && bytes[33] == 0x01.toByte())) &&
            (bytes[0] == 0x80.toByte() || bytes[0] == 0xef.toByte())
    } catch (_: Exception) {
        false
    }

    private sealed class One {
        class Skip(val reason: String) : One()
        class Item(val body: String, val label: String, val partial: Partial) : One()
    }

    private fun parseOne(candidate: String, appTestnet: Boolean): One {
        val hash = candidate.lastIndexOf('#')
        val body = if (hash >= 0) candidate.substring(0, hash) else candidate
        val label = labelOf(body)
        if (hash < 0) return One.Skip("$label: missing checksum (text descriptors need one)")
        val expected = checksum(body)
            ?: return One.Skip("$label: contains a character descriptors don't allow")
        if (candidate.substring(hash + 1) != expected) return One.Skip("$label: checksum does not match")
        return when (val r = parseScript(body, appTestnet)) {
            is ScriptResult.Ok -> One.Item(body, label, r.partial)
            is ScriptResult.No -> One.Skip("$label: ${r.reason}")
        }
    }

    private fun labelOf(body: String): String {
        val names = ArrayList<String>()
        var rest = body
        while (true) {
            val m = FUNCTION_START.find(rest) ?: break
            names.add(m.groupValues[1])
            rest = rest.substring(m.value.length)
        }
        if (names.isEmpty()) return "descriptor"
        val origin = ORIGIN.find(rest)?.value ?: ""
        return names.joinToString("") { "$it(" } + origin + "…" + ")".repeat(names.size)
    }

    private sealed class ScriptResult {
        class Ok(val partial: Partial) : ScriptResult()
        class No(val reason: String) : ScriptResult()
    }

    private fun split(expr: String): Pair<String, String>? {
        val open = expr.indexOf('(')
        if (open <= 0 || !expr.endsWith(")")) return null
        val inner = expr.substring(open + 1, expr.length - 1)
        var depth = 0
        for (ch in inner) {
            if (ch == '(') depth++
            if (ch == ')') depth--
            if (depth < 0) return null
        }
        if (depth != 0) return null
        return expr.substring(0, open) to inner
    }

    private const val TAPROOT_REASON = "taproot is not supported (Dojo can't track BIP86 accounts)"
    private const val INVALID_KEY_REASON = "not a valid public key"
    private const val MULTISIG_REASON = "multisig and script descriptors are not supported"

    private fun parseScript(body: String, appTestnet: Boolean): ScriptResult {
        val (name, inner) = split(body) ?: return ScriptResult.No("malformed descriptor")
        return when (name) {
            "wpkh" -> parseKey(inner, AddressTypes.BIP84, appTestnet)
            "pkh" -> parseKey(inner, AddressTypes.BIP44, appTestnet)
            "sh" -> {
                val (innerName, innerArg) = split(inner) ?: return ScriptResult.No("malformed descriptor")
                when (innerName) {
                    "wpkh" -> parseKey(innerArg, AddressTypes.BIP49, appTestnet)
                    "wsh", "multi", "sortedmulti" -> ScriptResult.No(MULTISIG_REASON)
                    else -> ScriptResult.No("sh($innerName) is not supported")
                }
            }
            "wsh", "multi", "sortedmulti", "multi_a", "sortedmulti_a", "musig" -> ScriptResult.No(MULTISIG_REASON)
            "tr", "rawtr" -> ScriptResult.No(TAPROOT_REASON)
            "addr" -> parseAddress(inner)
            "sp" -> ScriptResult.No("silent payments are not supported")
            else -> ScriptResult.No("$name() is not supported")
        }
    }

    private fun parseKey(arg: String, type: AddressTypes, appTestnet: Boolean): ScriptResult {
        var rest = arg
        var fingerprint: String? = null
        var path: String? = null
        if (rest.startsWith("[")) {
            val m = ORIGIN.find(rest) ?: return ScriptResult.No("malformed key origin")
            fingerprint = m.groupValues[1].lowercase()
            path = m.groupValues[2].removePrefix("/").replace('\'', 'h').replace('H', 'h')
                .takeIf { it.isNotEmpty() }
            rest = rest.substring(m.value.length)
        }
        if (COMPRESSED_HEX.matches(rest)) {
            if (!isPublicKey(Hex.decode(rest))) return ScriptResult.No(INVALID_KEY_REASON)
            val address = scriptAddress(type, Hex.decode(rest), appTestnet)
            return ScriptResult.Ok(
                Partial(AddressTypes.ADDRESS, address, null, null, null, address, emptySet(), emptyList())
            )
        }
        if (UNCOMPRESSED_HEX.matches(rest)) return ScriptResult.No("uncompressed public keys are not supported")
        val slash = rest.indexOf('/')
        val keyText = if (slash >= 0) rest.substring(0, slash) else rest
        val suffix = if (slash >= 0) rest.substring(slash) else ""
        val raw = try {
            Base58.decodeChecked(keyText)
        } catch (_: Exception) {
            return ScriptResult.No("unrecognized key")
        }
        if (raw.size != 78) return ScriptResult.No("unrecognized key")
        val testnet = when (ByteBuffer.wrap(raw).int) {
            XPUB.MAGIC_XPUB, XPUB.MAGIC_YPUB, XPUB.MAGIC_ZPUB -> false
            XPUB.MAGIC_TPUB, XPUB.MAGIC_UPUB, XPUB.MAGIC_VPUB -> true
            else -> return ScriptResult.No("unrecognized key")
        }
        val chains = when {
            suffix == "/<0;1>/*" -> setOf(0, 1)
            suffix == "/0/*" -> setOf(0)
            suffix == "/1/*" -> setOf(1)
            suffix.isEmpty() -> return ScriptResult.No("not ranged; an account needs /<0;1>/*, /0/* or /1/*")
            suffix.contains('h') || suffix.contains('H') || suffix.contains('\'') ->
                return ScriptResult.No("hardened derivation after the key is not supported")
            else -> return ScriptResult.No("non-standard derivation $suffix")
        }
        val xpub = XPUB(keyText)
        xpub.decode()
        return try {
            ScriptResult.Ok(
                account(type, testnet, xpub.depth.toInt(), xpub.fingerprint, xpub.child, xpub.chain, xpub.pubkey,
                    fingerprint, path, chains)
            )
        } catch (_: IllegalArgumentException) {
            ScriptResult.No(INVALID_KEY_REASON)
        }
    }

    private fun parseAddress(arg: String): ScriptResult {
        val address = arg.trim()
        val lower = address.lowercase()
        val hrp = when {
            lower.startsWith("bcrt1") -> "bcrt"
            lower.startsWith("tb1") -> "tb"
            lower.startsWith("bc1") -> "bc"
            else -> null
        }
        if (hrp != null) {
            // Taproot addresses are bech32m, which this decoder doesn't read,
            // so name them before decoding.
            if (lower.startsWith("${hrp}1p")) return ScriptResult.No(TAPROOT_REASON)
            val decoded = try {
                Bech32Segwit.decode(hrp, lower)
            } catch (_: Exception) {
                null
            }
            val version = decoded?.left?.toInt() ?: return ScriptResult.No("not a valid address")
            if (version == 1) return ScriptResult.No(TAPROOT_REASON)
            if (version != 0) return ScriptResult.No("witness version $version addresses are not supported")
            return ScriptResult.Ok(
                Partial(AddressTypes.ADDRESS, address, null, null, hrp != "bc", address, emptySet(), emptyList())
            )
        }
        for ((params, testnet) in listOf(MainNetParams.get() to false, TestNet3Params.get() to true)) {
            try {
                Address.fromBase58(params, address)
                return ScriptResult.Ok(
                    Partial(AddressTypes.ADDRESS, address, null, null, testnet, address, emptySet(), emptyList())
                )
            } catch (_: Exception) {
            }
        }
        return ScriptResult.No("not a valid address")
    }

    /**
     * #617: Sparrow's Show QR. A ur:crypto-output carries one key and its
     * script, but no checksum (CBOR has its own integrity).
     */
    fun fromCryptoOutput(output: CryptoOutput, appTestnet: Boolean): DescriptorImport {
        val hd = output.hdKey
        val ec = output.ecKey
        // A private key is flagged, and its key data also starts with a
        // zero byte (BCR-2020-007); either one refuses the payload.
        if (hd?.isPrivateKey == true || ec?.isPrivateKey == true ||
            hd?.key?.firstOrNull() == 0.toByte()
        ) {
            return DescriptorImport.Refused(PRIVATE_KEY_REFUSAL)
        }
        val exprs = output.scriptExpressions
        val label = exprs.joinToString("") { "${it.expression}(" } + "…" + ")".repeat(exprs.size)
        fun skip(reason: String) = DescriptorImport.Parsed(emptyList(), listOf("$label: $reason"))
        if (ScriptExpression.TAPROOT in exprs) return skip(TAPROOT_REASON)
        if (output.multiKey != null || ScriptExpression.MULTISIG in exprs ||
            ScriptExpression.SORTED_MULTISIG in exprs || ScriptExpression.WITNESS_SCRIPT_HASH in exprs
        ) return skip(MULTISIG_REASON)
        val type = when (exprs) {
            listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH) -> AddressTypes.BIP84
            listOf(ScriptExpression.SCRIPT_HASH, ScriptExpression.WITNESS_PUBLIC_KEY_HASH) -> AddressTypes.BIP49
            listOf(ScriptExpression.PUBLIC_KEY_HASH) -> AddressTypes.BIP44
            else -> return skip("this script is not supported")
        }
        if (hd == null) {
            val data = ec?.data
            if (data == null || data.size != 33 || !isPublicKey(data)) return skip(INVALID_KEY_REASON)
            val address = scriptAddress(type, data, appTestnet)
            return DescriptorImport.Parsed(
                listOf(Partial(AddressTypes.ADDRESS, address, null, null, null, address, emptySet(), emptyList()).toAccount()),
                emptyList()
            )
        }
        if (hd.key == null || hd.key.size != 33 || hd.chainCode == null || hd.chainCode.size != 32) {
            return skip("an account key needs a public key and chain code")
        }
        val testnet = hd.useInfo?.network == CryptoCoinInfo.Network.TESTNET
        val origin: CryptoKeypath? = hd.origin
        var child = 0
        var path: String? = null
        if (origin != null && origin.components.isNotEmpty()) {
            if (origin.components.any { it !is IndexPathComponent }) return skip("non-standard key origin")
            val steps = origin.components.map { it as IndexPathComponent }
            child = ChildNumber(steps.last().index, steps.last().isHardened).i
            path = steps.joinToString("/") { "${it.index}${if (it.isHardened) "h" else ""}" }
        }
        val depth = origin?.depth ?: origin?.components?.size?.takeIf { it > 0 } ?: 1
        val parent = hd.parentFingerprint?.takeIf { it.size == 4 } ?: ByteArray(4)
        val fingerprint = origin?.sourceFingerprint?.takeIf { it.size == 4 }?.let { Hex.toHexString(it).lowercase() }
        val children = hd.children?.components
        val chains: Set<Int> = when {
            children == null || children.isEmpty() -> setOf(0, 1)
            children.size == 2 && children[1] is WildcardPathComponent &&
                !(children[1] as WildcardPathComponent).isHardened -> {
                when (val first = children[0]) {
                    is PairPathComponent ->
                        if (first.external.index == 0 && first.internal.index == 1 &&
                            !first.external.isHardened && !first.internal.isHardened
                        ) setOf(0, 1) else return skip("non-standard derivation")
                    is IndexPathComponent ->
                        if (!first.isHardened && (first.index == 0 || first.index == 1)) setOf(first.index)
                        else return skip("non-standard derivation")
                    else -> return skip("non-standard derivation")
                }
            }
            else -> return skip("non-standard derivation")
        }
        val partial = try {
            account(
                type, testnet, depth, ByteBuffer.wrap(parent).int, child, hd.chainCode, hd.key,
                fingerprint, path, chains
            )
        } catch (_: IllegalArgumentException) {
            return skip(INVALID_KEY_REASON)
        }
        return DescriptorImport.Parsed(listOf(partial.toAccount()), emptyList())
    }

    private fun account(
        type: AddressTypes,
        testnet: Boolean,
        depth: Int,
        parentFingerprint: Int,
        child: Int,
        chainCode: ByteArray,
        pubKey: ByteArray,
        fingerprint: String?,
        path: String?,
        chains: Set<Int>
    ): Partial {
        val version = when (type) {
            AddressTypes.BIP44 -> if (testnet) XPUB.MAGIC_TPUB else XPUB.MAGIC_XPUB
            AddressTypes.BIP49 -> if (testnet) XPUB.MAGIC_UPUB else XPUB.MAGIC_YPUB
            else -> if (testnet) XPUB.MAGIC_VPUB else XPUB.MAGIC_ZPUB
        }
        val key = XPUB.makeXPUB(version, depth.toByte(), parentFingerprint, child, chainCode, pubKey)
        val notes = ArrayList<String>()
        val purpose = path?.substringBefore('/')
        val expected = "${purposeOf(type)}h"
        if (purpose != null && purpose in listOf("44h", "49h", "84h") && purpose != expected) {
            notes.add(
                "The key origin says purpose $purpose, but the script is ${scriptName(type)}. " +
                    "Importing as BIP${purposeOf(type)}, as the script decides."
            )
        }
        return Partial(type, key, fingerprint, path, testnet, firstReceive(type, chainCode, pubKey, testnet), chains, notes)
    }

    private class Partial(
        val type: AddressTypes,
        val pubKey: String,
        val fingerprint: String?,
        val path: String?,
        val testnet: Boolean?,
        val firstReceive: String?,
        val chains: Set<Int>,
        val notes: List<String>
    ) {
        fun mergeWith(other: Partial) = Partial(
            type, pubKey, fingerprint ?: other.fingerprint, path ?: other.path, testnet, firstReceive,
            chains + other.chains, (notes + other.notes).distinct()
        )

        fun toAccount(): DescriptorAccount {
            val all = ArrayList(notes)
            if (type != AddressTypes.ADDRESS && chains == setOf(0)) {
                all.add("Only the receive chain (/0/*) was listed. Dojo tracks the change chain (/1/*) of this account too.")
            }
            if (type != AddressTypes.ADDRESS && chains == setOf(1)) {
                all.add("Only the change chain (/1/*) was listed. Dojo tracks the receive chain (/0/*) of this account too.")
            }
            return DescriptorAccount(type, pubKey, fingerprint, path, testnet, firstReceive, chains, all)
        }
    }

    internal fun purposeOf(type: AddressTypes): Int = when (type) {
        AddressTypes.BIP49 -> 49
        AddressTypes.BIP84 -> 84
        else -> 44
    }

    private fun scriptName(type: AddressTypes): String = when (type) {
        AddressTypes.BIP49 -> "sh(wpkh)"
        AddressTypes.BIP84 -> "wpkh"
        else -> "pkh"
    }

    private fun isPublicKey(bytes: ByteArray): Boolean = try {
        ECKey.fromPublicOnly(bytes)
        true
    } catch (_: IllegalArgumentException) {
        false
    }

    /** The address [type]'s script makes for [pubKey]. */
    internal fun scriptAddress(type: AddressTypes, pubKey: ByteArray, testnet: Boolean): String {
        val params = if (testnet) TestNet3Params.get() else MainNetParams.get()
        val hash160 = Utils.sha256hash160(pubKey)
        return when (type) {
            AddressTypes.BIP44 -> Address(params, hash160).toString()
            AddressTypes.BIP49 ->
                Address.fromP2SHHash(params, Utils.sha256hash160(byteArrayOf(0x00, 0x14) + hash160)).toString()
            else -> Bech32Segwit.encode(if (testnet) "tb" else "bc", 0x00.toByte(), hash160)
        }
    }

    /** The account's first receive address, M/0/0, derived here and nowhere else. */
    internal fun firstReceive(type: AddressTypes, chainCode: ByteArray, pubKey: ByteArray, testnet: Boolean): String {
        val account = HDKeyDerivation.createMasterPubKeyFromBytes(pubKey, chainCode)
        val receive = HDKeyDerivation.deriveChildKey(account, ChildNumber(0, false))
        val first = HDKeyDerivation.deriveChildKey(receive, ChildNumber(0, false))
        return scriptAddress(type, first.pubKey, testnet)
    }
}

/** A short name for [type], as the confirm dialog shows it. */
internal fun descriptorTypeName(type: AddressTypes): String = when (type) {
    AddressTypes.BIP44 -> "BIP44 (legacy, pkh)"
    AddressTypes.BIP49 -> "BIP49 (nested SegWit, sh(wpkh))"
    AddressTypes.BIP84 -> "BIP84 (native SegWit, wpkh)"
    AddressTypes.ADDRESS -> "Address"
}

/** The label a key gets when a descriptor payload is imported as a collection. */
internal fun descriptorKeyLabel(account: DescriptorAccount): String = when (account.type) {
    AddressTypes.ADDRESS -> "Address"
    else -> "Deposit BIP${DescriptorImportParser.purposeOf(account.type)}"
}

/**
 * The confirm dialog's text: for each account its type, fingerprint,
 * path and first receive address, then its notes, then every skip.
 * Nothing in here has been sent anywhere.
 */
internal fun descriptorConfirmMessage(parsed: DescriptorImport.Parsed): String {
    val parts = ArrayList<String>()
    if (parsed.accounts.isEmpty()) {
        parts.add("This payload has nothing Sentinel can import.")
    } else if (parsed.accounts.size > 1) {
        parts.add("This payload carries ${parsed.accounts.size} accounts. They will be added as one collection.")
    }
    parsed.accounts.forEach { account ->
        val lines = ArrayList<String>()
        if (account.type == AddressTypes.ADDRESS) {
            lines.add("Address: ${account.pubKey}")
        } else {
            lines.add("Type: ${descriptorTypeName(account.type)}")
            lines.add(
                "Master fingerprint: " +
                    (account.fingerprint ?: "not included. The field stays empty, and you can enter it from your signer.")
            )
            lines.add("Derivation path: " + (account.path?.let { "m/$it" } ?: "not included"))
            lines.add("First receive address (M/0/0): ${account.firstReceive}")
        }
        account.notes.forEach { lines.add("Note: $it") }
        parts.add(lines.joinToString("\n"))
    }
    if (parsed.skipped.isNotEmpty()) {
        parts.add("Skipped:\n" + parsed.skipped.joinToString("\n") { "- $it" })
    }
    if (parsed.accounts.isNotEmpty()) {
        parts.add(
            "Check the address against your wallet. Nothing is sent to your Dojo until you " +
                (if (parsed.accounts.size == 1) "save the collection." else "tap Import.")
        )
    }
    return parts.joinToString("\n\n")
}
