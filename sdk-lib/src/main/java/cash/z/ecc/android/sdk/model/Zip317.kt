package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.sdk.internal.jni.RustZip317

/**
 * The fees of the ZIP 317 fee rule, as librustzcash computes them.
 *
 * ZIP 2009 reduces the marginal fee from 5,000 to 1,000 zatoshi from a fixed height on each network, so a fee
 * depends on the network and on the height at which the transaction is expected to be mined.
 */
object Zip317 {
    /**
     * The ZIP 317 marginal fee: the fee paid per logical action of a transaction that is expected to be mined at
     * [targetHeight] on [network]. For a transaction built now, [targetHeight] is the block after the chain tip.
     *
     * The value comes from `zcash_primitives` through the Rust backend. The first call loads the native library if
     * nothing has yet, on a background dispatcher, and suspends rather than blocking the caller.
     */
    suspend fun marginalFee(
        network: ZcashNetwork,
        targetHeight: BlockHeight
    ): Zatoshi = Zatoshi(RustZip317.marginalFee(network.id, targetHeight.value))

    /**
     * The ZIP 317 minimum fee: the smallest fee of a transaction that is expected to be mined at [targetHeight] on
     * [network]. It is [marginalFee] times the grace actions of the rule.
     */
    suspend fun minimumFee(
        network: ZcashNetwork,
        targetHeight: BlockHeight
    ): Zatoshi = Zatoshi(RustZip317.minimumFee(network.id, targetHeight.value))

    /**
     * The ZIP 317 grace actions: how many logical actions the [minimumFee] covers (2). The same at every height and on
     * every network, so it takes no arguments. The first call loads the native library like [marginalFee].
     */
    suspend fun graceActions(): Int = RustZip317.graceActions()

    /**
     * The ZIP 317 fee of a transaction expected to be mined at [targetHeight] on [network] that spends one coin of a
     * post-quantum (PQ) transparent address with a single-key body, in full, to one transparent address. This is the
     * cheapest way to spend such a coin. A shielded destination or shielded change costs more and is not priced here.
     * For a transaction built now, [targetHeight] is the block after the chain tip.
     *
     * The input size and the fee come from librustzcash, never from a constant in the SDK. The value follows the
     * ZIP 2009 fee reduction like [marginalFee], and the NU8 activation height of [network]: from it, ZIP 317
     * Revision 3 (https://zips.z.cash/zip-0317) counts a post-quantum input byte as one fifth of a legacy input byte,
     * so the coin costs 10 logical actions instead of 53. It fails like [marginalFee]: the first call loads the native
     * library on a background dispatcher, and an unknown network or a height outside the range of block heights
     * throws from the Rust backend.
     */
    suspend fun tpqCoinSpendFee(
        network: ZcashNetwork,
        targetHeight: BlockHeight
    ): Zatoshi = Zatoshi(RustZip317.tpqCoinSpendFee(network.id, targetHeight.value))

    /**
     * The ZIP 317 marginal fee before ZIP 2009: 5,000 zatoshi. Transactions now pay less per logical action on
     * Mainnet and on Testnet, so a caller that uses this value keeps back more than the fee needs.
     */
    @Deprecated(
        message =
            "The marginal fee depends on the network and on the height since ZIP 2009. " +
                "This function returns the higher fee that applied before it.",
        replaceWith = ReplaceWith("marginalFee(network, targetHeight)")
    )
    suspend fun marginalFee(): Zatoshi = marginalFee(ZcashNetwork.Mainnet, ZcashNetwork.Mainnet.saplingActivationHeight)
}
