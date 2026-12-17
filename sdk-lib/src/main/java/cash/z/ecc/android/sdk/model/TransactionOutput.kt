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
     * Our label for transparent-pool PQ coins ("PQ Transparent"). There is no PQ pool in core: a PQ coin is a
     * transparent-pool coin received on a PQ P2SH receiver, so no proposal or output carries this pool.
     */
    PQ_TRANSPARENT
}
