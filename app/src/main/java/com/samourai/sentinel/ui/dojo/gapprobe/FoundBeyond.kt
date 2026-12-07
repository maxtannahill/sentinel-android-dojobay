package com.samourai.sentinel.ui.dojo.gapprobe

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.WalletResponse
import com.samourai.sentinel.data.Xpub

/**
 * An address the gap probe found used past the Dojo's window. Stored so
 * every refresh reads it again and merges it into its account.
 *
 * Only what the wallet itself knows is kept: the account key it belongs
 * to and its chain and index. Balance, UTXOs and transactions come from
 * the Dojo on each refresh, like the account's own.
 */
data class FoundBeyondAddress(
    val collectionId: String,
    val pubKey: String,
    val chain: Int,
    val index: Int,
    val address: String,
    val foundAt: Long,
)

/** Adds [used] for [pubKey] in [collectionId]. An address already kept is left as it is. */
internal fun mergeFound(
    existing: List<FoundBeyondAddress>,
    collectionId: String,
    pubKey: String,
    used: List<UsedAddress>,
    now: Long,
): List<FoundBeyondAddress> {
    val known = existing.map { key(it.collectionId, it.address) }.toHashSet()
    val added = used
        .filter { known.add(key(collectionId, it.address)) }
        .map { FoundBeyondAddress(collectionId, pubKey, it.chain, it.index, it.address, now) }
    return existing + added
}

/**
 * True when the Dojo now covers [entry]: its next unused index for the
 * entry's chain, as reported for the account key itself, is past the
 * entry's index. Dojo only moves that index past an address it has
 * imported and seen used as part of the account, so from then on the
 * account's own reply carries it.
 */
internal fun dojoCovers(entry: FoundBeyondAddress, receiveNext: Int, changeNext: Int): Boolean =
    entry.index < if (entry.chain == CHAIN_RECEIVE) receiveNext else changeNext

/** Entries of [pub] in [collectionId] the Dojo does not cover yet. */
internal fun liveFor(
    entries: List<FoundBeyondAddress>,
    collectionId: String,
    pub: PubKeyModel,
): List<FoundBeyondAddress> = entries.filter {
    it.collectionId == collectionId && it.pubKey == pub.pubKey &&
        !dojoCovers(it, pub.account_index, pub.change_index)
}

/**
 * Retires entries the Dojo now covers, and entries whose key is no
 * longer in [collection]. Other collections are left alone.
 */
internal fun pruneFound(
    existing: List<FoundBeyondAddress>,
    collection: PubKeyCollection,
): List<FoundBeyondAddress> {
    val pubs = collection.pubs.associateBy { it.pubKey }
    return existing.filter { e ->
        if (e.collectionId != collection.id) return@filter true
        val pub = pubs[e.pubKey] ?: return@filter false
        !dojoCovers(e, pub.account_index, pub.change_index)
    }
}

/** The Dojo-side path a found UTXO gets, the same `M/chain/index` shape Dojo sends for an account's own. */
internal fun foundPath(entry: FoundBeyondAddress) = "M/${entry.chain}/${entry.index}"

/**
 * What the found addresses add to one account in one refresh. [utxos]
 * carry the account key and their own `M/chain/index` path, exactly like
 * the UTXOs Dojo reports for the account, so the UTXO list, coin
 * selection and the PSBT builder treat them the same way.
 */
data class FoundMerge(
    val utxos: List<Utxo>,
    val extraBalanceSats: Long,
    val txs: List<Tx>,
)

/**
 * Builds the [FoundMerge] for [pubKey] from the `/wallet?active=` replies
 * for its [live] found addresses ([found], one per request).
 *
 * Double counting is avoided two ways:
 * - by address: only addresses the Dojo doesn't cover are ever queried
 *   ([liveFor]), and an address answered twice counts once;
 * - by outpoint: a found UTXO whose txid:vout is already in the
 *   account's own reply ([dojo]) is dropped, and its value comes off the
 *   found balance.
 */
internal fun foundMerge(
    pubKey: String,
    live: List<FoundBeyondAddress>,
    dojo: WalletResponse,
    found: List<WalletResponse>,
): FoundMerge {
    val byAddress = live.associateBy { normalizeAddress(it.address) }
    val dojoOutpoints = dojo.unspent_outputs.orEmpty().map { "${it.txHash}:${it.txOutputN}" }.toHashSet()
    val seenOutpoints = HashSet<String>()
    val seenAddresses = HashSet<String>()
    val utxos = ArrayList<Utxo>()
    var balance = 0L
    var duplicateValue = 0L
    val txs = ArrayList<Tx>()

    for (reply in found) {
        for (a in reply.addresses.orEmpty()) {
            val k = a.address?.let(::normalizeAddress) ?: continue
            if (k in byAddress && seenAddresses.add(k)) balance += a.finalBalance ?: 0L
        }
        for (u in reply.unspent_outputs.orEmpty()) {
            val entry = u.addr?.let { byAddress[normalizeAddress(it)] } ?: continue
            val outpoint = "${u.txHash}:${u.txOutputN}"
            if (outpoint in dojoOutpoints) {
                duplicateValue += u.value ?: 0L
                continue
            }
            if (!seenOutpoints.add(outpoint)) continue
            val path = foundPath(entry)
            utxos += u.copy(pubKey = pubKey, path = path).also { it.xpub = Xpub(pubKey, path) }
        }
        val merged = mergeTxs(txs.toList(), reply.txs.orEmpty())
        txs.clear()
        txs.addAll(merged)
    }
    return FoundMerge(utxos, (balance - duplicateValue).coerceAtLeast(0L), txs)
}

/**
 * [extra] merged into [base] by txid. A transaction in both has its net
 * [Tx.result] added up: the two replies cover disjoint address sets, so
 * each result is that set's own share. Base order is kept; new ones are
 * appended.
 */
internal fun mergeTxs(base: List<Tx>, extra: List<Tx>): List<Tx> {
    if (extra.isEmpty()) return base
    val out = ArrayList(base)
    val at = HashMap<String, Int>()
    out.forEachIndexed { i, tx -> at[tx.hash.lowercase()] = i }
    for (tx in extra) {
        val i = at[tx.hash.lowercase()]
        if (i == null) {
            at[tx.hash.lowercase()] = out.size
            out += tx
        } else {
            val a = out[i]
            out[i] = a.copy(result = (a.result ?: 0L) + (tx.result ?: 0L))
        }
    }
    return out
}

/** The gap on one chain of one account, for the Dojo's operator. */
data class ChainGap(
    val chain: Int,
    /** Dojo's next unused index for the chain, from the account's own reply. */
    val dojoNextIndex: Int,
    val highestFoundIndex: Int,
    val foundIndexes: List<Int>,
    /**
     * The smallest gap limit that would let Dojo's scan reach every found
     * index: the largest step between consecutive used indexes, counting
     * from the last one Dojo knows (next - 1).
     */
    val requiredLookahead: Int,
)

/**
 * Dojo's import and tracker scan a chain by looking at the [gap]
 * addresses after the highest used index so far, and stop at a window
 * with nothing used. Reaching index f from the previous used index p
 * needs `f - p <= gap`. So the gap needed is the largest such step.
 */
internal fun requiredLookahead(dojoNextIndex: Int, found: List<Int>): Int {
    var previous = dojoNextIndex - 1
    var needed = 0
    for (f in found.sorted().distinct()) {
        if (f <= previous) continue
        needed = maxOf(needed, f - previous)
        previous = f
    }
    return needed
}

/** One entry per chain with uncovered found addresses, receive first. */
fun chainGaps(pub: PubKeyModel, live: List<FoundBeyondAddress>): List<ChainGap> =
    listOf(CHAIN_RECEIVE, CHAIN_CHANGE).mapNotNull { chain ->
        val next = if (chain == CHAIN_RECEIVE) pub.account_index else pub.change_index
        val indexes = live.filter { it.pubKey == pub.pubKey && it.chain == chain && it.index >= next }
            .map { it.index }.distinct().sorted()
        if (indexes.isEmpty()) null else ChainGap(chain, next, indexes.last(), indexes, requiredLookahead(next, indexes))
    }

/** The look-ahead the menu item asks for: the largest over [gaps]. */
fun neededLookahead(gaps: List<ChainGap>): Int = gaps.maxOfOrNull { it.requiredLookahead } ?: 0

private fun chainName(chain: Int) = if (chain == CHAIN_RECEIVE) "receive" else "change"

/** Short form for the menu item: "Dojo needs a look-ahead of at least N on the receive chain". */
fun gapMenuTitle(gaps: List<ChainGap>): String {
    val worst = gaps.maxByOrNull { it.requiredLookahead } ?: return ""
    val where = if (gaps.size > 1) "on the ${chainName(worst.chain)} chain and more" else "on the ${chainName(worst.chain)} chain"
    return "Dojo needs a look-ahead of at least ${worst.requiredLookahead} $where"
}

/**
 * The text to hand the Dojo's operator: account label and type, the
 * account's public key exactly as Sentinel holds it, then for each
 * chain the Dojo's next index, the highest used index found, the used
 * indexes and the look-ahead needed. One call covers one account, so
 * on the All tab each key stays with its own numbers.
 *
 * This is the copy/share body. It does not include the on-screen
 * warning that the key reveals the account's address history; that
 * stays on the report screen ([gapReportKeyWarning]).
 */
fun gapReportText(pub: PubKeyModel, gaps: List<ChainGap>): String = buildString {
    val type = when (pub.type) {
        AddressTypes.BIP44 -> "BIP44"
        AddressTypes.BIP49 -> "BIP49"
        AddressTypes.BIP84 -> "BIP84"
        else -> "unknown type"
    }
    appendLine("Dojo look-ahead report")
    appendLine("Account: ${pub.label} ($type)")
    appendLine("Account key: ${pub.pubKey}")
    for (g in gaps) {
        appendLine()
        appendLine("${chainName(g.chain).replaceFirstChar { it.uppercase() }} chain (${g.chain}):")
        appendLine("- Dojo's next unused index: ${g.dojoNextIndex} (last used index it tracks: ${g.dojoNextIndex - 1})")
        appendLine("- Highest used index found past it: ${g.highestFoundIndex}")
        appendLine("- Used indexes found: ${g.foundIndexes.joinToString(", ")}")
        appendLine("- Look-ahead (gap limit) needed: at least ${g.requiredLookahead}")
    }
    appendLine()
    appendLine(
        "A rescan of this account with a look-ahead of at least ${neededLookahead(gaps)} " +
            "lets the Dojo find these coins."
    )
}.trimEnd()

/** Shown on the report screen only, not in the copied or shared text. */
const val GAP_REPORT_KEY_WARNING =
    "This report contains the account's public key, which reveals the account's whole address history. Share it only with your Dojo operator."

private fun key(collectionId: String, address: String) = collectionId + "\u0000" + normalizeAddress(address)
