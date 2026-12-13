package com.samourai.sentinel.update

import com.samourai.wallet.bip47.rpc.PaymentCode
import org.bitcoinj.params.MainNetParams

data class ReleaseSigner(
    val id: String,
    val name: String,
    val paymentCode: String,
    val notificationAddress: String,
)

/** A pinned signer list: who may sign releases, and how many must. */
class ReleaseSignerList(val threshold: Int, val signers: List<ReleaseSigner>) {
    init {
        require(threshold >= 1) { "threshold" }
        require(signers.map { it.id }.toSet().size == signers.size) { "duplicate id" }
        require(signers.map { it.paymentCode }.toSet().size == signers.size) { "duplicate code" }
        require(signers.map { it.notificationAddress }.toSet().size == signers.size) { "duplicate address" }
    }

    fun byCode(code: String): ReleaseSigner? = signers.firstOrNull { it.paymentCode == code }

    /**
     * Derives each code's mainnet notification address and refuses the
     * whole list if one differs from its pin, or isn't a mainnet P2PKH
     * address. The app runs this before any check.
     */
    fun checkPins(derive: (String) -> String = ::mainnetNotificationAddress) {
        for (s in signers) {
            if (!s.notificationAddress.startsWith("1")) {
                ReleaseError.SIGNER_LIST.fail("pinned address is not a mainnet P2PKH address")
            }
            val derived = try {
                derive(s.paymentCode)
            } catch (e: Exception) {
                ReleaseError.SIGNER_LIST.fail("pinned payment code does not decode")
            }
            if (derived != s.notificationAddress) {
                ReleaseError.SIGNER_LIST.fail("pinned address is not the code's mainnet notification address")
            }
        }
    }

    companion object {
        fun mainnetNotificationAddress(code: String): String {
            val pc = PaymentCode(code)
            if (!pc.isValid) throw IllegalArgumentException("invalid payment code")
            return pc.notificationAddress(MainNetParams.get()).addressString
        }
    }
}

/**
 * The release signers this build trusts: a copy of docs/release-signers.md
 * (a unit test compares the two). Changing it follows the signer-list
 * rule in that file. Threshold 2 of 3, compiled in.
 */
object PinnedReleaseSigners {
    const val THRESHOLD = 2

    val LIST = ReleaseSignerList(
        THRESHOLD,
        listOf(
            ReleaseSigner(
                "maxtannahill", "Max Tannahill",
                "PM8TJfHaHuh5xgKoEbrkWaBtytb8qrRNYdmHzxiFcvacD6HpyyxvSV3VLKYsr6UvMxB4jvJP4xxNvCp2pRY3cJPNmLB2L8nYEttaFVszXSBjXNMy8cD9",
                "1HmVAPcz3hyETMnu4UzgJTw1mmrNcJKVB",
            ),
            ReleaseSigner(
                "tetragrammalol", "Tetragrammalol",
                "PM8TJRpdSJGjTNo3BqjLFk6CtXE2fB2D4YQdM3AokZ6dUgTqBSP8mANHZcb77K4wUwo5EKaEQKye7RT6W4m2FUh1ZUwRPtxkNPjtF27JUotwRnJjCHhm",
                "1K7pxnHg7VFvzGwSA9phYGYuLVLGB59xty",
            ),
            ReleaseSigner(
                "wanderingking", "Wandering King",
                "PM8TJef8p1cVFT7E7AksqERV4zXTnkZJCbnKjZxP7bgSUrDqNjDGdTvEwRPbibJKha4y8sZ5apm3g6TyFvwMiZMDGWtE9cT1qKeoRcTbouJFa3SGkitd",
                "1NzvtHvdaTz6ErAuni6EPZeWZ4bRzXUMQm",
            ),
        ),
    )
}
