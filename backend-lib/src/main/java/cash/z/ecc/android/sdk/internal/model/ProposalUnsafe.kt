package cash.z.ecc.android.sdk.internal.model

import cash.z.wallet.sdk.internal.ffi.ProposalOuterClass.ChangeValue
import cash.z.wallet.sdk.internal.ffi.ProposalOuterClass.FeeRule
import cash.z.wallet.sdk.internal.ffi.ProposalOuterClass.Proposal
import cash.z.wallet.sdk.internal.ffi.ProposalOuterClass.ProposalStep
import cash.z.wallet.sdk.internal.ffi.ProposalOuterClass.ProposedInput
import cash.z.wallet.sdk.internal.ffi.ProposalOuterClass.ReceivedOutput
import cash.z.wallet.sdk.internal.ffi.ProposalOuterClass.TransactionBalance
import cash.z.wallet.sdk.internal.ffi.ProposalOuterClass.ValuePool
import com.google.protobuf.ByteString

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

        /**
         * Builds a one-step proposal by hand, without the Rust backend.
         *
         * RUST-PQ(synthetic-proposal): exists only so the mocked PQ migration can hand out a [ProposalUnsafe] before
         * core can build PQ proposals. Delete it once `proposePqMigration` is backed by Rust, which returns the real
         * proposal.
         *
         * @param inputs value drawn from each source pool, before the fee
         * @param transactionRequest the ZIP 321 request the step pays
         * @param change value coming back to the wallet in [changePool]
         */
        @Suppress("LongParameterList")
        fun synthetic(
            inputs: Map<SourcePool, Long>,
            transactionRequest: String,
            fee: Long,
            change: Long = 0L,
            changePool: SourcePool = SourcePool.IRONWOOD
        ): ProposalUnsafe {
            val step =
                ProposalStep
                    .newBuilder()
                    .setTransactionRequest(transactionRequest)
                    .addAllInputs(
                        inputs.entries.filter { it.value > 0L }.mapIndexed { index, (pool, value) ->
                            ProposedInput
                                .newBuilder()
                                .setReceivedOutput(
                                    ReceivedOutput
                                        .newBuilder()
                                        .setTxid(ByteString.copyFrom(ByteArray(TXID_LENGTH) { (index + 1).toByte() }))
                                        .setValuePool(pool.proto)
                                        .setIndex(index)
                                        .setValue(value)
                                ).build()
                        }
                    ).setBalance(
                        TransactionBalance
                            .newBuilder()
                            .setFeeRequired(fee)
                            .addAllProposedChange(
                                if (change > 0L) {
                                    listOf(
                                        ChangeValue
                                            .newBuilder()
                                            .setValue(change)
                                            .setValuePool(changePool.proto)
                                            .build()
                                    )
                                } else {
                                    emptyList()
                                }
                            )
                    ).build()
            return ProposalUnsafe(
                Proposal
                    .newBuilder()
                    .setProtoVersion(1)
                    .setFeeRule(FeeRule.Zip317)
                    .addSteps(step)
                    .build()
            )
        }

        private const val TXID_LENGTH = 32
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
     * RUST-PQ(spend-input): always 0 today, because `proposal.proto` has no PQ value pool. Core must add
     * `ValuePool::PqTransparent` and mark the PQ inputs of a proposal with it; then this sums the `receivedOutput`
     * values of those inputs, like [valueDrawnFrom] does for the other pools. This is the one place that decides
     * whether a Send, Pay or Swap warns that it uses PQ transparent funds.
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
