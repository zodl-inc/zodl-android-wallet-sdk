package cash.z.ecc.android.sdk.internal.model

/**
 * How a transaction's mined height crosses JNI to `orderTransactionsForStorage`: a block height, or [MEMPOOL] for a
 * transaction in the mempool. JNI contract with `MEMPOOL_HEIGHT` in the Rust layer.
 */
object JniMinedHeight {
    /** The mined height of a transaction in the mempool. */
    const val MEMPOOL = -1L
}
