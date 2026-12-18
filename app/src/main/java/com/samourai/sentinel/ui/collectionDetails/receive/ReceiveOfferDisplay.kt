package com.samourai.sentinel.ui.collectionDetails.receive

internal const val RECEIVE_CHECKING =
    "Checking that the next receive address is unused."
internal const val RECEIVE_PAYMENT_CHECKING =
    "Payment detected; checking for a fresh address."
internal const val RECEIVE_UNAVAILABLE =
    "No verified receive address is available."

/** Only Ready can paint, copy or share, and only at this generation. */
internal sealed interface ReceiveOfferDisplay {
    data object Checking : ReceiveOfferDisplay
    data object PaymentChecking : ReceiveOfferDisplay
    data object Unavailable : ReceiveOfferDisplay
    data class Ready(
        val generation: Int,
        val offer: VerifiedReceiveOffer,
    ) : ReceiveOfferDisplay
}

internal fun receiveOfferDisplay(
    update: ReceiveOfferUpdate?,
    selected: ReceiveOfferSelection?,
): ReceiveOfferDisplay {
    if (update == null || update.selection != selected) {
        return ReceiveOfferDisplay.Unavailable
    }
    return when (val resolution = update.resolution) {
        is ReceiveOfferResolution.Ready -> ReceiveOfferDisplay.Ready(
            update.generation,
            resolution.offer,
        )
        is ReceiveOfferResolution.Waiting ->
            if (update.paymentChecking) {
                ReceiveOfferDisplay.PaymentChecking
            } else {
                ReceiveOfferDisplay.Checking
            }
        else -> ReceiveOfferDisplay.Unavailable
    }
}

/** A dialog action must revalidate its captured generation before use. */
internal fun receiveOfferForAction(
    display: ReceiveOfferDisplay.Ready?,
    generation: Int,
): VerifiedReceiveOffer? = display?.offer?.takeIf {
    display.generation == generation
}
