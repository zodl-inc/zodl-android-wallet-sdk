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

        internal const val NEGATIVE_PAYMENT_AMOUNT_MESSAGE =
            "The proposal spends less than its fee and change: it is corrupt"
    }

    // Check for type errors eagerly, to ensure that the caller won't encounter these errors later.
    private fun check() {
        totalFeeRequired()
        // Checked here, with a fixed message, rather than left to the `Zatoshi` range check, so a corrupt proposal
        // fails the same way whichever accessor would have reached it first.
        require(inner.totalPaymentAmount() >= 0) { NEGATIVE_PAYMENT_AMOUNT_MESSAGE }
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
     * Returns what this proposal's steps spend from the wallet's own notes, minus [totalFeeRequired] and minus the
     * change that comes back to the wallet. ZIP 320 ephemeral outputs are not change, as a later step of the same
     * proposal spends them; inputs that refer to an earlier step's outputs are not counted as spent. For the
     * proposals the SDK creates, this is what the proposal pays to its recipients.
     *
     * A proposal for which this would be negative is corrupt, and [fromUnsafe] and [fromByteArray] reject it with
     * [IllegalArgumentException]. See [ProposalUnsafe.totalPaymentAmount].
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
     * [TransactionPool.TPQ] always returns zero: librustzcash's proposal has no post-quantum pool, so a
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
                TransactionPool.TPQ -> 0L
            }
        )

    /** Returns the value that comes back to the wallet as change, such as the rest of a partial shielded move. */
    fun changeAmount(): Zatoshi = Zatoshi(inner.changeValue())

    fun toPrettyString(): String = "Transaction count: ${transactionCount()}, Total fee required: ${totalFeeRequired()}"
}
