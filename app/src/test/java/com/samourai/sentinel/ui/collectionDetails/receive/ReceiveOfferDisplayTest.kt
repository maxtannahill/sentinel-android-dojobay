package com.samourai.sentinel.ui.collectionDetails.receive

import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiveOfferDisplayTest {
    private val selection = ReceiveOfferSelection("collection", "pub")
    private val offer = VerifiedReceiveOffer(selection.collectionId, selection.pubKey, "offer", 0)

    private fun update(
        resolution: ReceiveOfferResolution,
        paymentChecking: Boolean = false,
    ) = ReceiveOfferUpdate(selection, 7, resolution, paymentChecking)

    @Test
    fun `cold and failed checks expose no copy or share offer`() {
        assertEquals(
            ReceiveOfferDisplay.Checking,
            receiveOfferDisplay(update(
                ReceiveOfferResolution.Waiting(FreshnessState.NOT_SYNCED),
            ), selection),
        )
        assertEquals(
            ReceiveOfferDisplay.Unavailable,
            receiveOfferDisplay(update(ReceiveOfferResolution.Unverified), selection),
        )
    }

    @Test
    fun `inbound payment suspends every artifact with exact checking text`() {
        assertEquals(
            "Payment detected; checking for a fresh address.",
            RECEIVE_PAYMENT_CHECKING,
        )
        assertEquals(
            ReceiveOfferDisplay.PaymentChecking,
            receiveOfferDisplay(update(
                ReceiveOfferResolution.Waiting(FreshnessState.SYNCING),
                paymentChecking = true,
            ), selection),
        )
    }

    @Test
    fun `only the matching ready generation can service an action`() {
        val display = receiveOfferDisplay(
            update(ReceiveOfferResolution.Ready(offer)),
            selection,
        ) as ReceiveOfferDisplay.Ready
        assertEquals(offer, receiveOfferForAction(display, 7))
        assertNull(receiveOfferForAction(display, 8))
    }

    @Test
    fun `another pub's result can never paint or copy this screen`() {
        assertEquals(
            ReceiveOfferDisplay.Unavailable,
            receiveOfferDisplay(
                update(ReceiveOfferResolution.Ready(offer)),
                selection.copy(pubKey = "other"),
            ),
        )
    }
}
