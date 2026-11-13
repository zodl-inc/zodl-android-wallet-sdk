package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.sdk.internal.jni.RustZip317

/**
 * Constants of the ZIP 317 fee rule, as defined by librustzcash.
 *
 * Each value comes from `zcash_primitives` through the Rust backend. The first call of each loads the native library
 * if nothing has yet, on a background dispatcher, and suspends rather than blocking the caller; the value is then
 * cached, and later calls return it without crossing the JNI boundary.
 */
object Zip317 {
    @Volatile
    private var cachedMarginalFee: Zatoshi? = null

    @Volatile
    private var cachedMinimumFee: Zatoshi? = null

    @Volatile
    private var cachedGraceActions: Int? = null

    /**
     * The ZIP 317 marginal fee: the fee paid per logical action of a transaction (5,000 zatoshi).
     */
    suspend fun marginalFee(): Zatoshi =
        cachedMarginalFee ?: Zatoshi(RustZip317.marginalFee()).also { cachedMarginalFee = it }

    /**
     * The ZIP 317 minimum fee: what a transaction of at most [graceActions] logical actions pays, the marginal fee
     * times the grace actions (10,000 zatoshi). No transaction pays less, so a balance that does not exceed it cannot
     * pay a recipient anything.
     */
    suspend fun minimumFee(): Zatoshi =
        cachedMinimumFee ?: Zatoshi(RustZip317.minimumFee()).also { cachedMinimumFee = it }

    /**
     * The ZIP 317 grace actions: how many logical actions the [minimumFee] covers (2).
     */
    suspend fun graceActions(): Int = cachedGraceActions ?: RustZip317.graceActions().also { cachedGraceActions = it }
}
