package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.sdk.internal.model.ProposalUnsafe

/**
 * A transaction proposal created by the Rust backend in response to a Kotlin request.
 *
 * @param inner the type-unsafe Proposal protobuf received across the FFI.
 */
@Suppress("TooManyFunctions")
class Proposal(
    private val inner: ProposalUnsafe
) {
    companion object {
        /**
         * @throws IllegalArgumentException if the proposal is invalid.
         */
        @Throws(IllegalArgumentException::class)
        fun fromUnsafe(proposal: ProposalUnsafe) =
            Proposal(proposal).also {
                it.check()
            }

        /**
         * @throws IllegalArgumentException if the given [ByteArray] data could not be parsed and mapped to the new
         * type-safe Proposal class.
         */
        @Throws(IllegalArgumentException::class)
        fun fromByteArray(array: ByteArray) = fromUnsafe(ProposalUnsafe.parse(array))
    }

    // Check for type errors eagerly, to ensure that the caller won't encounter these errors later.
    private fun check() {
        totalFeeRequired()
        totalPaymentAmount()
    }

    /**
     * Exposes the type-unsafe proposal variant for passing across the FFI.
     */
    fun toUnsafe(): ProposalUnsafe = inner

    /**
     * Serializes this proposal type-safe data to [ByteArray] for storing purposes.
     */
    fun toByteArray(): ByteArray = inner.toByteArray()

    /**
     * Returns the number of transactions that this proposal will create.
     *
     * This is equal to the number of `TransactionSubmitResult`s that will be returned
     * from `Synchronizer.createProposedTransactions`.
     *
     * Proposals always create at least one transaction.
     */
    fun transactionCount(): Int = inner.transactionCount()

    /**
     * Returns the total fee required by this proposal for its transactions.
     */
    fun totalFeeRequired(): Zatoshi = Zatoshi(inner.totalFeeRequired())

    /**
     * Returns the sum of this proposal's payments to recipients, excluding fee and change.
     *
     * A proposal whose payments would be negative is corrupt, and [fromUnsafe] and [fromByteArray] reject it. See
     * [ProposalUnsafe.totalPaymentAmount].
     */
    fun totalPaymentAmount(): Zatoshi = Zatoshi(inner.totalPaymentAmount())

    /**
     * Returns whether this proposal directly spends any Orchard note. See
     * [ProposalUnsafe.usesOrchardInputs] for exactly what's (and isn't) detected.
     */
    fun usesOrchardInputs(): Boolean = inner.usesOrchardInputs()

    /**
     * Returns the value this proposal draws from [pool], before the fee.
     *
     * [TransactionPool.PQ_TRANSPARENT] always returns zero: librustzcash's proposal has no post-quantum pool, so a
     * post-quantum coin a proposal spends is counted under [TransactionPool.TRANSPARENT]. A payment proposal of an
     * account derived from the seed takes transparent inputs only from the account's post-quantum receivers, so its
     * [TransactionPool.TRANSPARENT] draw is its post-quantum draw; for a shielding proposal or a Quantum Safe move the
     * transparent draw is legacy (P2PKH and P2SH) coins.
     *
     * It counts whole notes spent, so for a partial move it is larger than the amount picked by the change
     * ([changeAmount], an aggregate over all pools). When exactly one pool is drawn partially, the amount picked from
     * that pool is `amountDrawnFrom(pool) - changeAmount()`. The net moved overall is [totalPaymentAmount].
     */
    fun amountDrawnFrom(pool: TransactionPool): Zatoshi =
        Zatoshi(
            when (pool) {
                TransactionPool.TRANSPARENT -> inner.valueDrawnFrom(ProposalUnsafe.SourcePool.TRANSPARENT)
                TransactionPool.SAPLING -> inner.valueDrawnFrom(ProposalUnsafe.SourcePool.SAPLING)
                TransactionPool.ORCHARD -> inner.valueDrawnFrom(ProposalUnsafe.SourcePool.ORCHARD)
                TransactionPool.IRONWOOD -> inner.valueDrawnFrom(ProposalUnsafe.SourcePool.IRONWOOD)
                TransactionPool.PQ_TRANSPARENT -> 0L
            }
        )

    /**
     * Always `false`, whatever the proposal spends: librustzcash's proposal does not tell a post-quantum coin apart
     * from a legacy transparent one, so this cannot answer whether the proposal spends post-quantum funds (see
     * [amountDrawnFrom]).
     */
    @Deprecated(
        "Always false: a proposal does not tell post-quantum coins apart from legacy transparent ones. For a payment " +
            "proposal of an account derived from the seed, amountDrawnFrom(TransactionPool.TRANSPARENT) is its " +
            "post-quantum draw."
    )
    fun usesPqTransparentInputs(): Boolean = amountDrawnFrom(TransactionPool.PQ_TRANSPARENT).value > 0L

    /** Returns the value that comes back to the wallet as change, such as the rest of a partial shielded move. */
    fun changeAmount(): Zatoshi = Zatoshi(inner.changeValue())

    fun toPrettyString(): String = "Transaction count: ${transactionCount()}, Total fee required: ${totalFeeRequired()}"
}
