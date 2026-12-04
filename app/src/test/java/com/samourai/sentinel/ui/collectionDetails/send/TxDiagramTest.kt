package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import org.bitcoinj.core.ECKey
import org.bitcoinj.params.MainNetParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #635: the pre-QR diagram builder. Pure JVM - the builder sees the
 * snapshot's inputs and outputs as plain data, so classification,
 * naming and the fee arithmetic run without Android or a PSBT.
 */
class TxDiagramTest {

    private val params = MainNetParams()
    private val destinationKey = ECKey.fromPrivate(ByteArray(32) { 0x42 })
    private val changeKey = ECKey.fromPrivate(ByteArray(32) { 0x43 })

    private fun addressOf(key: ECKey): String =
        SegwitAddress(key.pubKey, params).bech32AsString

    private fun scriptOf(address: String): ByteArray =
        Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)

    @Test
    fun `payment and change classify by script, labels land on their rows`() {
        val destination = addressOf(destinationKey)
        val change = addressOf(changeKey)
        val diagram = diagramFor(
            inputs = listOf(
                TxDiagramInput(outpoint = "tx-a:0", sats = 10_000L),
                TxDiagramInput(outpoint = "tx-b:1", sats = 5_000L),
            ),
            outputs = listOf(
                TxDiagramOutput(scriptOf(destination), 12_000L),
                TxDiagramOutput(scriptOf(change), 1_700L),
            ),
            destinationAddress = destination,
            params = params,
            coinLabels = mapOf("tx-a:0" to "labelled coin"),
            addressLabels = mapOf(destination to "payee"),
        )
        assertEquals(4, diagram.rows.size)
        val labelled = diagram.rows[0]
        assertEquals(TxDiagramRow.Kind.INPUT, labelled.kind)
        assertEquals("labelled coin", labelled.label)
        assertEquals(1, labelled.ordinal)
        assertEquals(10_000L, labelled.sats)
        val plain = diagram.rows[1]
        assertEquals(TxDiagramRow.Kind.INPUT, plain.kind)
        assertNull(plain.label)
        assertEquals(2, plain.ordinal)
        assertEquals(5_000L, plain.sats)
        val payment = diagram.rows[2]
        assertEquals(TxDiagramRow.Kind.DESTINATION, payment.kind)
        assertEquals("payee", payment.label)
        assertEquals(12_000L, payment.sats)
        val changeRow = diagram.rows[3]
        assertEquals(TxDiagramRow.Kind.CHANGE, changeRow.kind)
        assertEquals(1_700L, changeRow.sats)
        assertEquals(10_000L + 5_000L - 12_000L - 1_700L, diagram.feeSats)
        assertEquals(12_000L, diagram.paymentSats)
        assertFalse(diagram.spendsEntirely)
    }

    @Test
    fun `bip69 change-first order still classifies - first script match is the payment`() {
        val destination = addressOf(destinationKey)
        val change = addressOf(changeKey)
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 20_000L)),
            outputs = listOf(
                TxDiagramOutput(scriptOf(change), 1_700L),
                TxDiagramOutput(scriptOf(destination), 12_000L),
            ),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = mapOf(change to "my change"),
        )
        assertEquals(3, diagram.rows.size)
        assertEquals(TxDiagramRow.Kind.CHANGE, diagram.rows[1].kind)
        assertEquals("my change", diagram.rows[1].label)
        assertEquals(TxDiagramRow.Kind.DESTINATION, diagram.rows[2].kind)
        assertEquals(20_000L - 13_700L, diagram.feeSats)
        assertFalse(diagram.spendsEntirely)
    }

    @Test
    fun `a single output paying the destination spends entirely`() {
        val destination = addressOf(destinationKey)
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 10_000L)),
            outputs = listOf(TxDiagramOutput(scriptOf(destination), 9_900L)),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
        )
        assertEquals(2, diagram.rows.size)
        assertEquals(TxDiagramRow.Kind.INPUT, diagram.rows[0].kind)
        assertEquals(TxDiagramRow.Kind.DESTINATION, diagram.rows[1].kind)
        assertTrue(diagram.spendsEntirely)
        assertEquals(100L, diagram.feeSats)
    }

    @Test
    fun `payment sats land on the diagram - zero when nothing matches`() {
        val destination = addressOf(destinationKey)
        val change = addressOf(changeKey)
        val paying = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 10_000L)),
            outputs = listOf(TxDiagramOutput(scriptOf(destination), 9_900L)),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
        )
        assertEquals(9_900L, paying.paymentSats)
        val unmatched = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 10_000L)),
            outputs = listOf(TxDiagramOutput(scriptOf(change), 10_000L)),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
        )
        assertEquals(0L, unmatched.paymentSats)
        assertFalse(unmatched.spendsEntirely)
    }

    /**
     * #635: the zebra reveal's data - the destination row carries
     * the composer's To string verbatim, a change row carries its
     * script's resolved address, and inputs carry none.
     */
    @Test
    fun `rows carry their raw addresses - destination to string, change resolved`() {
        val destination = addressOf(destinationKey)
        val change = addressOf(changeKey)
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 10_000L)),
            outputs = listOf(
                TxDiagramOutput(scriptOf(destination), 12_000L),
                TxDiagramOutput(scriptOf(change), 1_700L),
            ),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
        )
        assertNull(diagram.rows[0].address)
        assertEquals(destination, diagram.rows[1].address)
        assertEquals(change, diagram.rows[2].address)
        // The label lookup keeps its miss shape: an unlabelled
        // destination still resolves, an unresolvable change stays
        // address-less without breaking the label lookup.
        val labelled = diagramFor(
            inputs = emptyList(),
            outputs = listOf(TxDiagramOutput(scriptOf(destination), 12_000L)),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = mapOf(destination to "payee"),
        )
        assertEquals("payee", labelled.rows[0].label)
        assertEquals(destination, labelled.rows[0].address)
    }

    // --- #729: own-collection identification on the payment row ---

    private fun match(id: String, label: String) =
        OwnOutputMatch(collectionId = id, collectionLabel = label, pubKey = "pub-$id", chain = 0, index = 0)

    @Test
    fun `#729 the payment row carries the matched collection names, change never does`() {
        val destination = addressOf(destinationKey)
        val change = addressOf(changeKey)
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 20_000L)),
            outputs = listOf(
                TxDiagramOutput(scriptOf(change), 1_700L),
                TxDiagramOutput(scriptOf(destination), 12_000L),
            ),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = mapOf(destination to "Rent"),
            // The change script is in the map too (a self-send's change is
            // also ours): only the payment row may take a name from it.
            ownOutputs = mapOf(
                ownScriptKey(scriptOf(destination)) to listOf(match("b", "Savings"), match("c", "Desktop")),
                ownScriptKey(scriptOf(change)) to listOf(match("a", "Spending")),
            ),
        )
        val changeRow = diagram.rows[1]
        assertEquals(TxDiagramRow.Kind.CHANGE, changeRow.kind)
        assertEquals(emptyList<String>(), changeRow.collections)
        val payment = diagram.rows[2]
        assertEquals(TxDiagramRow.Kind.DESTINATION, payment.kind)
        assertEquals(listOf("Savings", "Desktop"), payment.collections)
        // the manual label stays the row's own label, untouched
        assertEquals("Rent", payment.label)
        assertEquals(destination, payment.address)
        assertEquals(emptyList<String>(), diagram.rows[0].collections)
    }

    @Test
    fun `#729 an outside payment carries no collection`() {
        val destination = addressOf(destinationKey)
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 10_000L)),
            outputs = listOf(TxDiagramOutput(scriptOf(destination), 9_900L)),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
            ownOutputs = mapOf(ownScriptKey(scriptOf(addressOf(changeKey))) to listOf(match("a", "Spending"))),
        )
        assertEquals(emptyList<String>(), diagram.rows[1].collections)
    }

    @Test
    fun `#729 collection names drop blanks and repeats, keep order`() {
        assertEquals(
            listOf("Savings", "Desktop"),
            collectionNamesOf(listOf(match("a", " Savings "), match("b", ""), match("c", "Desktop"), match("d", "Savings"))),
        )
        assertEquals(emptyList<String>(), collectionNamesOf(null))
        assertEquals(emptyList<String>(), collectionNamesOf(listOf(match("a", "   "))))
    }

    @Test
    fun `#729 payment row naming follows the four rules`() {
        val both: (String, String) -> String = { label, collections -> "$label ($collections)" }
        // collection only: the collection name instead of Payment
        assertEquals("Savings", paymentRowName(null, listOf("Savings"), both))
        assertEquals("Savings", paymentRowName("   ", listOf("Savings"), both))
        // manual label only: the label instead of Payment
        assertEquals("Rent", paymentRowName("Rent", emptyList(), both))
        // both: Label (Collection)
        assertEquals("Rent (Savings)", paymentRowName("Rent", listOf("Savings"), both))
        // several collections are all named, never one picked silently
        assertEquals("Rent (Savings, Desktop)", paymentRowName(" Rent ", listOf("Savings", "Desktop"), both))
        assertEquals("Savings, Desktop", paymentRowName(null, listOf("Savings", "Desktop"), both))
        // neither: null, the screen says Payment
        assertNull(paymentRowName(null, emptyList(), both))
        assertNull(paymentRowName("", emptyList(), both))
    }
}
