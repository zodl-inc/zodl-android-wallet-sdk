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
     * Returns the value this proposal draws from [pool], before the fee. [TransactionPool.PQ_TRANSPARENT] is never a
     * source of a PQ migration, but a payment may spend it once core can (see [usesPqTransparentInputs]).
     *
     * It counts whole notes spent, so for a partial move it includes the value that comes back as [changeAmount];
     * the net moved is [totalPaymentAmount].
     *
     * With a proposal built by core (Rust) this returns whole-note values. For a partial shielded move it is larger
     * than the amount the user picked, by the change. A Review screen that must show the picked amount should show
     * the requested amount, or subtract [changeAmount] only when the change returns to the same pool.
     */
    fun amountDrawnFrom(pool: TransactionPool): Zatoshi =
        Zatoshi(
            when (pool) {
                TransactionPool.TRANSPARENT -> inner.valueDrawnFrom(ProposalUnsafe.SourcePool.TRANSPARENT)
                TransactionPool.SAPLING -> inner.valueDrawnFrom(ProposalUnsafe.SourcePool.SAPLING)
                TransactionPool.ORCHARD -> inner.valueDrawnFrom(ProposalUnsafe.SourcePool.ORCHARD)
                TransactionPool.IRONWOOD -> inner.valueDrawnFrom(ProposalUnsafe.SourcePool.IRONWOOD)
                TransactionPool.PQ_TRANSPARENT -> inner.valueDrawnFromPqTransparent()
            }
        )

    /**
     * Returns whether this proposal spends PQ transparent funds, which makes the amount and the PQ transparent address
     * public. The app warns before such a Send, Pay or Swap.
     *
     * RUST-PQ(spend-input): `false` today, see `ProposalUnsafe.valueDrawnFromPqTransparent`.
     */
    fun usesPqTransparentInputs(): Boolean = amountDrawnFrom(TransactionPool.PQ_TRANSPARENT).value > 0L

    /** Returns the value that comes back to the wallet as change, such as the rest of a partial shielded move. */
    fun changeAmount(): Zatoshi = Zatoshi(inner.changeValue())

    fun toPrettyString(): String = "Transaction count: ${transactionCount()}, Total fee required: ${totalFeeRequired()}"
}
