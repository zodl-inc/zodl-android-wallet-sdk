package cash.z.ecc.android.sdk.internal.model

import cash.z.wallet.sdk.internal.ffi.ProposalOuterClass.FeeRule
import cash.z.wallet.sdk.internal.ffi.ProposalOuterClass.Proposal
import cash.z.wallet.sdk.internal.ffi.ProposalOuterClass.ProposedInput
import cash.z.wallet.sdk.internal.ffi.ProposalOuterClass.ReceivedOutput
import cash.z.wallet.sdk.internal.ffi.ProposalOuterClass.ValuePool

/**
 * A transaction proposal created by the Rust backend in response to a Kotlin request.
 *
 * @param inner the parsed Proposal protobuf received across the FFI.
 */
class ProposalUnsafe(
    private val inner: Proposal
) {
    /** The value pools a proposal can draw from or send change to. */
    enum class SourcePool(
        internal val proto: ValuePool
    ) {
        TRANSPARENT(ValuePool.Transparent),
        SAPLING(ValuePool.Sapling),
        ORCHARD(ValuePool.Orchard),
        IRONWOOD(ValuePool.Ironwood)
    }

    init {
        require(inner.feeRule != FeeRule.FeeRuleNotSpecified) {
            "Fee rule must be specified"
        }
    }

    companion object {
        /**
         * Parses a Proposal protobuf received across the FFI.
         *
         * @throws com.google.protobuf.InvalidProtocolBufferException
         */
        @Throws(com.google.protobuf.InvalidProtocolBufferException::class)
        fun parse(encoded: ByteArray): ProposalUnsafe {
            val inner = Proposal.parseFrom(encoded)
            return ProposalUnsafe(inner)
        }
    }

    /**
     * Serializes this proposal for passing back across the FFI.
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
    fun transactionCount(): Int = inner.stepsCount

    /**
     * Returns the total fee required by this proposal for its transactions.
     */
    fun totalFeeRequired(): Long = inner.stepsList.fold(0) { acc, step -> acc + step.balance.feeRequired }

    /**
     * Returns the sum of this proposal's payments to recipients: what its steps spend from the wallet's own
     * notes, minus [totalFeeRequired] and minus the change that comes back to the wallet. Ephemeral outputs are
     * not counted as change, as a later step spends them; inputs that refer to an earlier step's outputs are not
     * counted as spent, as their value was already counted where it left the wallet's notes.
     *
     * The result is not clamped: a negative value means the proposal is corrupt, which the type-safe wrapper
     * rejects.
     */
    fun totalPaymentAmount(): Long {
        val inputs = inner.stepsList.flatMap { it.inputsList }
        val spent = inputs.filter { it.hasReceivedOutput() }.sumOf { it.receivedOutput.value }
        val changes = inner.stepsList.flatMap { it.balance.proposedChangeList }
        val change = changes.filter { !it.isEphemeral }.sumOf { it.value }
        return spent - totalFeeRequired() - change
    }

    /**
     * Returns whether any step of this proposal directly spends an Orchard note — i.e. an input
     * whose [ProposedInput] carries a [ReceivedOutput] with [ValuePool.Orchard], not a
     * back-reference to a prior step's own output ([PriorStepOutput]/[PriorStepChange]). Used to
     * warn the user before an ordinary (non-migration) send that would spend Orchard funds, since
     * Orchard's current shielded-pool composition can leak the transaction amount on-chain in a
     * way Sapling-only spends don't (see the app's Orchard Privacy Warning). A multi-step proposal
     * whose only Orchard involvement is via a prior-step back-reference is not detected here — that
     * shape doesn't arise from this wallet's own ordinary send construction.
     */
    fun usesOrchardInputs(): Boolean =
        inner.stepsList.any { step ->
            step.inputsList.any { input ->
                input.hasReceivedOutput() && input.receivedOutput.valuePool == ValuePool.Orchard
            }
        }

    /**
     * Returns the value this proposal's steps draw directly from the wallet's own notes in [pool], before the fee.
     * Inputs that refer to an earlier step's outputs are not counted, as their value was already counted where it left
     * the wallet's notes.
     */
    fun valueDrawnFrom(pool: SourcePool): Long =
        inner.stepsList
            .flatMap { it.inputsList }
            .filter { it.hasReceivedOutput() && it.receivedOutput.valuePool == pool.proto }
            .sumOf { it.receivedOutput.value }

    /**
     * Returns the value this proposal draws from the wallet's PQ transparent funds, before the fee.
     *
     * Always 0: core has no PQ pool, so `proposal.proto` has no PQ value pool and the SDK cannot mark a PQ input. PQ
     * coins are transparent-pool coins (PQ P2SH receivers). The payment proposal of a seed account takes transparent
     * inputs only from PQ receivers (`quantum_safe::pq_spend::spend_policy`), so an app reads the transparent draw of
     * a payment proposal, [valueDrawnFrom] with [SourcePool.TRANSPARENT], as its PQ draw.
     */
    @Suppress("FunctionOnlyReturningConstant")
    fun valueDrawnFromPqTransparent(): Long = 0L

    /** Returns the value that comes back to the wallet as change, ephemeral outputs excluded. */
    fun changeValue(): Long =
        inner.stepsList
            .flatMap { it.balance.proposedChangeList }
            .filter { !it.isEphemeral }
            .sumOf { it.value }
}
