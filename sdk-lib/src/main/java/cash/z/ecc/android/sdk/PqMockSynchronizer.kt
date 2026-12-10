package cash.z.ecc.android.sdk

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.model.ProposalUnsafe
import cash.z.ecc.android.sdk.internal.validatePqSources
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.AccountBalance
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.OvkPolicy
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.PqDraw
import cash.z.ecc.android.sdk.model.PqTransparentBalance
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.TransactionId
import cash.z.ecc.android.sdk.model.TransactionOverview
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.TransactionSizeBound
import cash.z.ecc.android.sdk.model.TransactionState
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.UnifiedSpendingKey
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.Zip318Kind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * A [Synchronizer] that fakes the post-quantum transparent migration on top of a real one, until core can do it.
 *
 * Everything not related to PQ goes to [inner]. For PQ it answers [getPqTransparentAddress] with a fixed address,
 * builds a synthetic [Proposal] in [proposePqMigration], intercepts [createProposedTransactions] for the proposals it
 * minted, and overlays [walletBalances] and [allTransactions] with the effect of the fake move: the drawn funds leave
 * their pools at once, arrive as `pqTransparent.pending` and become `pqTransparent.spendable` after
 * [confirmationDelayMillis]. Nothing reaches the chain.
 *
 * RUST-PQ(mock): the whole class goes away once `SdkSynchronizer` implements the PQ members on core. Each place that
 * pretends to be core carries its own RUST-PQ marker.
 */
@Suppress("TooManyFunctions")
class PqMockSynchronizer(
    private val inner: Synchronizer,
    private val scope: CoroutineScope,
    private val confirmationDelayMillis: Long = DEFAULT_CONFIRMATION_DELAY_MILLIS,
    private val pqAddress: String? = MOCK_PQ_ADDRESS,
    private val fee: Zatoshi = MOCK_FEE
) : Synchronizer by inner {
    private data class Minted(
        val accountUuid: AccountUuid,
        val drawn: Map<TransactionPool, Zatoshi>,
        val received: Zatoshi,
        val fee: Zatoshi
    )

    private data class Effect(
        val drawn: Map<TransactionPool, Zatoshi> = emptyMap(),
        val pending: Zatoshi = Zatoshi(0),
        val spendable: Zatoshi = Zatoshi(0)
    )

    private data class State(
        val effects: Map<AccountUuid, Effect> = emptyMap(),
        val transactions: List<TransactionOverview> = emptyList()
    )

    private val minted = ConcurrentHashMap<Proposal, Minted>()
    private val state = MutableStateFlow(State())

    /** When `true`, the next submit of a mocked proposal fails (then resets), to drive the failure UI. */
    @Volatile
    var failNextSubmit: Boolean = false

    override val walletBalances: StateFlow<Map<AccountUuid, AccountBalance>?> =
        combine(inner.walletBalances, state) { balances, current -> overlay(balances, current) }
            .stateIn(scope, SharingStarted.Eagerly, overlay(inner.walletBalances.value, state.value))

    override val allTransactions: Flow<List<TransactionOverview>> =
        combine(inner.allTransactions, state) { transactions, current -> current.transactions + transactions }

    /**
     * RUST-PQ(address): core returns the account's real PQ address here (see `SdkSynchronizer`).
     * Expected: a `tu...` unified address with only the PQ P2SH receiver; the mock returns a fixed string.
     */
    override suspend fun getPqTransparentAddress(account: Account): String? = pqAddress

    /**
     * RUST-PQ(proposal): core builds the real proposal here (see `SdkSynchronizer`). Expected: the same shape the
     * synthetic one has, but with real note-level inputs, a ZIP 317 fee that grows with the number of inputs
     * (a PQ input is expensive, about 53 fee actions) and, for a partial shielded move, change back to Ironwood.
     */
    override suspend fun proposePqMigration(
        account: Account,
        sources: Map<TransactionPool, PqDraw>
    ): Proposal {
        val address = pqAddress ?: throw TransactionEncoderException.PqMigrationNotActiveException
        val balance =
            walletBalances.value?.get(account.accountUuid)
                ?: throw TransactionEncoderException.ProposalSyncRequiredException(
                    IllegalStateException("Balances are not known yet")
                )
        val drawn = validatePqSources(sources) { spendableOf(balance, it) }
        val total = drawn.values.sumOf { it.value }
        if (total <= fee.value) throw TransactionEncoderException.PqMigrationAmountBelowFeeException
        val received = Zatoshi(total - fee.value)
        val proposal =
            Proposal.fromUnsafe(
                ProposalUnsafe.synthetic(
                    inputs = drawn.mapNotNull { (pool, value) -> sourceOf(pool)?.let { it to value.value } }.toMap(),
                    transactionRequest = "zcash:$address?amount=${received.value}",
                    fee = fee.value
                )
            )
        minted[proposal] = Minted(account.accountUuid, drawn, received, fee)
        return proposal
    }

    override suspend fun createProposedTransactions(
        proposal: Proposal,
        usk: UnifiedSpendingKey,
        ovkPolicy: OvkPolicy,
        sizeBound: TransactionSizeBound
    ): Flow<TransactionSubmitResult> {
        val move =
            minted.remove(proposal)
                ?: return inner.createProposedTransactions(proposal, usk, ovkPolicy, sizeBound)
        return flow {
            val txId = FirstClassByteArray(ByteArray(TX_ID_SIZE) { (it + 1).toByte() })
            if (failNextSubmit) {
                failNextSubmit = false
                emit(
                    TransactionSubmitResult.Failure(
                        txId = txId,
                        grpcError = false,
                        code = MOCK_FAILURE_CODE,
                        description = "Mocked PQ migration failure"
                    )
                )
            } else {
                begin(move, txId)
                // Before the emit: a collector that stops at the first result cancels everything after it.
                scope.launch {
                    delay(confirmationDelayMillis)
                    confirm(move, txId)
                }
                emit(TransactionSubmitResult.Success(txId))
            }
        }
    }

    override suspend fun createPcztFromProposal(
        accountUuid: AccountUuid,
        proposal: Proposal,
        sizeBound: TransactionSizeBound
    ): Pczt {
        if (minted.containsKey(proposal)) {
            throw UnsupportedOperationException("The PQ mock cannot create a PCZT for a hardware wallet.")
        }
        return inner.createPcztFromProposal(accountUuid, proposal, sizeBound)
    }

    private fun begin(
        move: Minted,
        txId: FirstClassByteArray
    ) = state.update { current ->
        val effect = current.effects[move.accountUuid] ?: Effect()
        current.copy(
            effects =
                current.effects +
                    (
                        move.accountUuid to
                            effect.copy(
                                drawn = merge(effect.drawn, move.drawn),
                                pending = Zatoshi(effect.pending.value + move.received.value)
                            )
                    ),
            transactions = listOf(overview(move, txId, TransactionState.Pending)) + current.transactions
        )
    }

    private fun confirm(
        move: Minted,
        txId: FirstClassByteArray
    ) = state.update { current ->
        val effect = current.effects[move.accountUuid] ?: Effect()
        current.copy(
            effects =
                current.effects +
                    (
                        move.accountUuid to
                            effect.copy(
                                pending = Zatoshi(effect.pending.value - move.received.value),
                                spendable = Zatoshi(effect.spendable.value + move.received.value)
                            )
                    ),
            transactions =
                current.transactions.map {
                    if (it.txId.value == txId) it.copy(transactionState = TransactionState.Confirmed) else it
                }
        )
    }

    private fun overview(
        move: Minted,
        txId: FirstClassByteArray,
        transactionState: TransactionState
    ) = TransactionOverview(
        txId = TransactionId(txId),
        minedHeight = null,
        expiryHeight = null,
        index = null,
        raw = null,
        isSentTransaction = true,
        netValue = move.fee,
        totalSpent = Zatoshi(move.received.value + move.fee.value),
        totalReceived = Zatoshi(0),
        feePaid = move.fee,
        isChange = false,
        receivedNoteCount = 0,
        sentNoteCount = 1,
        memoCount = 0,
        blockTimeEpochSeconds = System.currentTimeMillis() / MILLIS_PER_SECOND,
        transactionState = transactionState,
        isShielding = false,
        spentNoteCount = move.drawn.size,
        poolCrossingValue = null,
        isTrusted = true,
        zip318Kind = Zip318Kind.NOT_CLASSIFIED,
        pqTransparentReceived = move.received
    )

    private fun overlay(
        balances: Map<AccountUuid, AccountBalance>?,
        current: State
    ): Map<AccountUuid, AccountBalance>? =
        balances?.mapValues { (uuid, balance) ->
            val effect = current.effects[uuid] ?: return@mapValues balance

            fun drawn(pool: TransactionPool) = effect.drawn[pool]?.value ?: 0L

            fun WalletBalance.minus(pool: TransactionPool) =
                copy(available = Zatoshi((available.value - drawn(pool)).coerceAtLeast(0L)))
            balance.copy(
                sapling = balance.sapling.minus(TransactionPool.SAPLING),
                orchard = balance.orchard.minus(TransactionPool.ORCHARD),
                ironwood = balance.ironwood.minus(TransactionPool.IRONWOOD),
                unshielded = Zatoshi((balance.unshielded.value - drawn(TransactionPool.TRANSPARENT)).coerceAtLeast(0L)),
                pqTransparent = PqTransparentBalance(effect.spendable, effect.pending)
            )
        }

    private fun merge(
        first: Map<TransactionPool, Zatoshi>,
        second: Map<TransactionPool, Zatoshi>
    ) = (first.keys + second.keys).associateWith {
        Zatoshi((first[it]?.value ?: 0L) + (second[it]?.value ?: 0L))
    }

    private fun spendableOf(
        balance: AccountBalance,
        pool: TransactionPool
    ) = when (pool) {
        TransactionPool.TRANSPARENT -> balance.unshielded
        TransactionPool.SAPLING -> balance.sapling.available
        TransactionPool.ORCHARD -> balance.orchard.available
        TransactionPool.IRONWOOD -> balance.ironwood.available
        TransactionPool.PQ_TRANSPARENT -> Zatoshi(0)
    }

    private fun sourceOf(pool: TransactionPool) =
        when (pool) {
            TransactionPool.TRANSPARENT -> ProposalUnsafe.SourcePool.TRANSPARENT
            TransactionPool.SAPLING -> ProposalUnsafe.SourcePool.SAPLING
            TransactionPool.ORCHARD -> ProposalUnsafe.SourcePool.ORCHARD
            TransactionPool.IRONWOOD -> ProposalUnsafe.SourcePool.IRONWOOD
            TransactionPool.PQ_TRANSPARENT -> null
        }

    companion object {
        const val MOCK_PQ_ADDRESS = "tu1pqmockaddress0000000000000000000000000000000000000000000000000"
        val MOCK_FEE = Zatoshi(20_000L)
        private const val DEFAULT_CONFIRMATION_DELAY_MILLIS = 5_000L
        private const val TX_ID_SIZE = 32
        private const val MILLIS_PER_SECOND = 1_000L
        private const val MOCK_FAILURE_CODE = -1
    }
}
