package cash.z.ecc.android.sdk.model

data class TransactionOutput(
    val pool: TransactionPool,
)

enum class TransactionPool {
    TRANSPARENT,
    SAPLING,
    ORCHARD,
    IRONWOOD,

    /**
     * The post-quantum transparent pool ("PQ Transparent"). RUST-PQ(pool): core has no PQ pool type yet; it stores a
     * PQ output as a transparent one carrying a PQ P2SH receiver flag, so the mapping needs a script/flag join.
     */
    PQ_TRANSPARENT
}
