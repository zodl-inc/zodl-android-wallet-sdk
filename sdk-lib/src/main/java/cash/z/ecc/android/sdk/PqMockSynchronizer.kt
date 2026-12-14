package cash.z.ecc.android.sdk

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.model.ProposalUnsafe
import cash.z.ecc.android.sdk.internal.nextBlockTargetHeight
import cash.z.ecc.android.sdk.internal.validatePqSources
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.AccountBalance
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.OvkPolicy
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.PqDraw
import cash.z.ecc.android.sdk.model.PqTransparentBalance
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.QuantumSafeConditions
import cash.z.ecc.android.sdk.model.TransactionId
import cash.z.ecc.android.sdk.model.TransactionOverview
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.TransactionSizeBound
import cash.z.ecc.android.sdk.model.TransactionState
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.UnifiedSpendingKey
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.model.Zip317
import cash.z.ecc.android.sdk.model.Zip318Kind
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import kotlinx.coroutines.CancellationException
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
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A [Synchronizer] that fakes the post-quantum transparent migration on top of a real one, until core can do it.
 *
 * Everything not related to PQ goes to [inner]. For PQ it answers [getPqTransparentAddress] with [inner]'s address
 * when there is one and a fixed address otherwise, builds a synthetic [Proposal] in [proposePqMigration] and prices it
 * in [getPqMoveFee], intercepts [createProposedTransactions] for the proposals it minted, and overlays [walletBalances]
 * and [allTransactions] with the effect of the fake move: the drawn funds leave their pools at once, arrive as
 * `pqTransparent.pending` and become `pqTransparent.spendable` after [confirmationDelayMillis]. Nothing reaches the
 * chain.
 *
 * On mainnet, where the move is not supported, the mock fakes nothing: it answers like `SdkSynchronizer` does while
 * the move is not available. [getPqTransparentAddress] returns `null`, [proposePqMigration], [getPqMoveFee] and
 * [provisionPqReceivers] throw [TransactionEncoderException.PqMigrationNotActiveException], and no demo transparent
 * balance is added. Only [getQuantumSafeConditions] keeps its fake `isUpgradeActive`, and it reports the network as
 * not supported.
 *
 * The mock recognises its proposals by object identity, because [Proposal] has no `equals`/`hashCode`: callers must
 * pass back the same instance [proposePqMigration] returned.
 *
 * RUST-PQ(mock): the whole class goes away once `SdkSynchronizer` implements the PQ members on core. Each place that
 * pretends to be core carries its own RUST-PQ marker.
 */
@Suppress("TooManyFunctions", "LongParameterList")
class PqMockSynchronizer(
    /** The real synchronizer this one decorates; callers that need the concrete type unwrap it from here. */
    val inner: Synchronizer,
    private val scope: CoroutineScope,
    private val confirmationDelayMillis: Long = DEFAULT_CONFIRMATION_DELAY_MILLIS,
    /** How long a submit takes, so the app's "Moving" screen is visible. */
    private val submitDelayMillis: Long = DEFAULT_SUBMIT_DELAY_MILLIS,
    private val pqAddress: String? = MOCK_PQ_ADDRESS,
    /**
     * The fee of a fake move expected to be mined at a height on a network. By default it is
     * [Zip317.minimumFee], the floor of the ZIP 317 rule a real move is priced by, at the block after the chain tip,
     * so the fee follows the ZIP 2009 reduction like a real proposal's. The mock does not charge the marginal fee
     * times the move's logical actions: it knows the drawn pools but not how many notes or coins each one spends,
     * and the size of a PQ output comes only from core, so it cannot count those actions. The real move costs at
     * least this much. Tests replace it so that they run without the native library.
     */
    private val moveFee: suspend (ZcashNetwork, BlockHeight) -> Zatoshi = Zip317::minimumFee,
    /**
     * When set, an account whose real transparent balance is below it shows this much instead, so a tester with only
     * shielded funds still sees the Transparent row of Select Funds. The extra amount is as fake as the PQ address,
     * and like it is never shown on mainnet.
     */
    private val demoTransparent: Zatoshi? = null
) : Synchronizer by inner {
    private data class Minted(
        val accountUuid: AccountUuid,
        val drawn: Map<TransactionPool, Zatoshi>,
        val received: Zatoshi,
        val fee: Zatoshi
    )

    /** A move [priceMove] priced: where it goes, what it draws from each pool and its fee. */
    private data class PricedMove(
        val address: String,
        val drawn: Map<TransactionPool, Zatoshi>,
        val fee: Zatoshi
    )

    private data class Effect(
        val drawn: Map<TransactionPool, Zatoshi> = emptyMap(),
        val pending: Zatoshi = Zatoshi(0),
        val spendable: Zatoshi = Zatoshi(0)
    )

    private data class MockTransaction(
        val accountUuid: AccountUuid,
        val overview: TransactionOverview
    )

    private data class State(
        val effects: Map<AccountUuid, Effect> = emptyMap(),
        val transactions: List<MockTransaction> = emptyList()
    )

    /**
     * A proposal this mock minted, built into a transaction that waits to be submitted. [hasFailed] marks one whose
     * submit failed and that is kept only for a retry; a retry in flight is no longer failed.
     */
    private data class Created(
        val proposal: Proposal,
        val move: Minted,
        val hasFailed: Boolean = false
    )

    private val minted = ConcurrentHashMap<Proposal, Minted>()
    private val created = ConcurrentHashMap<FirstClassByteArray, Created>()
    private val txCounter = AtomicInteger()

    /** Bumped by [reset]: a confirmation scheduled before it is dropped, not applied to a clean state. */
    private val generation = AtomicInteger()
    private val state = MutableStateFlow(State())

    private val failNext = MutableStateFlow(false)

    /** When `true`, the next submit of a mocked proposal fails (then resets), to drive the failure UI. */
    var failNextSubmit: Boolean
        get() = failNext.value
        set(value) {
            failNext.value = value
        }

    /** [failNextSubmit] as a flow, so a debug screen can show whether the failure is still armed. */
    val failNextSubmitFlow: StateFlow<Boolean> get() = failNext

    /**
     * Forgets everything the mock faked (moved funds, pending amounts, fake transactions, proposals it handed out and
     * a pending [failNextSubmit]) so the PQ flow can be run again from the start. The wallet itself is untouched.
     */
    fun reset() {
        minted.clear()
        created.clear()
        failNextSubmit = false
        generation.incrementAndGet()
        state.value = State()
    }

    override val walletBalances: StateFlow<Map<AccountUuid, AccountBalance>?> =
        combine(inner.walletBalances, state) { balances, current -> overlay(balances, current) }
            .stateIn(scope, SharingStarted.Eagerly, overlay(inner.walletBalances.value, state.value))

    override val allTransactions: Flow<List<TransactionOverview>> =
        combine(inner.allTransactions, state) { transactions, current ->
            current.transactions.map { it.overview } + transactions
        }

    override suspend fun getTransactions(accountUuid: AccountUuid): Flow<List<TransactionOverview>> =
        combine(inner.getTransactions(accountUuid), state) { transactions, current ->
            current.transactions.filter { it.accountUuid == accountUuid }.map { it.overview } + transactions
        }

    /**
     * RUST-PQ(sign): the app creates and submits through the broadcaster, so the mock has to answer there. A real
     * `SdkSynchronizer` needs nothing here: core signs the PQ inputs and the usual broadcaster path stays as it is.
     */
    override val broadcaster: Broadcaster = MockBroadcaster()

    /**
     * RUST-PQ(address): core returns the account's real PQ address here (see `SdkSynchronizer`).
     * Expected: a `tu...` unified address with only the PQ P2SH receiver. The mock returns [inner]'s address when it
     * has one, and the fixed mock address otherwise. Only the address passes through: proposing and submitting stay
     * faked even then. On mainnet it returns `null`, like `SdkSynchronizer` while the move is not available.
     */
    override suspend fun getPqTransparentAddress(account: Account): String? =
        if (isMainnet()) {
            null
        } else {
            inner.getPqTransparentAddress(account) ?: pqAddress
        }

    /** The move is not supported on mainnet, so there the mock fakes none of it. */
    private fun isMainnet() = inner.network.isMainnet()

    /**
     * RUST-PQ(mock): fakes only [QuantumSafeConditions.isUpgradeActive], which is always `true`.
     * [QuantumSafeConditions.isSeedAccount] is [inner]'s answer, so a hardware-wallet or view-only account is not
     * movable here either, and [QuantumSafeConditions.isNetworkSupported] follows [inner]'s network: on mainnet it is
     * `false`.
     *
     * When [inner] cannot answer (an account its wallet does not know, a wallet it cannot read, a synchronizer that is
     * not ready or that has no conditions at all), the account is reported as not derived from the seed, so the mock
     * never offers the move for an account the wallet did not confirm. Cancellation is not caught.
     */
    override suspend fun getQuantumSafeConditions(account: Account): QuantumSafeConditions =
        QuantumSafeConditions(
            isSeedAccount = isSeedAccount(account),
            isUpgradeActive = true,
            isNetworkSupported = !inner.network.isMainnet()
        )

    @Suppress("TooGenericExceptionCaught")
    private suspend fun isSeedAccount(account: Account): Boolean =
        try {
            inner.getQuantumSafeConditions(account).isSeedAccount
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    /**
     * RUST-PQ(mock), RUST-PQ(provision): succeeds without storing anything, however often it is called; the mock's
     * address needs no receivers. [seed] is not read. On mainnet it throws
     * [TransactionEncoderException.PqMigrationNotActiveException], like `SdkSynchronizer`.
     */
    override suspend fun provisionPqReceivers(
        account: Account,
        seed: FirstClassByteArray
    ) {
        if (isMainnet()) throw TransactionEncoderException.PqMigrationNotActiveException
    }

    /**
     * RUST-PQ(proposal): core builds the real proposal here (see `SdkSynchronizer`). Expected: the same shape the
     * synthetic one has, but with real note-level inputs, a ZIP 317 fee that grows with the number of inputs
     * (a PQ input is expensive, see the `proposal` row of docs/pq-core-dependencies.md) and, for a partial shielded
     * move, change back to Ironwood.
     *
     * The proposal pays the address [getPqTransparentAddress] resolves and charges the fee [priceMove] finds, the
     * same one [getPqMoveFee] answers for these [sources].
     *
     * A new proposal means the account gave up retrying its failed moves, so the transactions of those and their
     * proposals are forgotten: they can no longer be submitted and turn a failed move into a moved one.
     *
     * On mainnet [getPqTransparentAddress] resolves no address, so this throws
     * [TransactionEncoderException.PqMigrationNotActiveException] like `SdkSynchronizer` and mints nothing.
     */
    override suspend fun proposePqMigration(
        account: Account,
        sources: Map<TransactionPool, PqDraw>
    ): Proposal {
        val (address, drawn, fee) = priceMove(account, sources)
        val total = drawn.values.sumOf { it.value }
        if (total <= fee.value) throw TransactionEncoderException.PqMigrationAmountBelowFeeException
        val received = Zatoshi(total - fee.value)
        val proposal =
            Proposal.fromUnsafe(
                ProposalUnsafe.synthetic(
                    inputs = drawn.mapNotNull { (pool, value) -> sourceOf(pool)?.let { it to value.value } }.toMap(),
                    transactionRequest = "zcash:$address?amount=${received.toZecString()}",
                    fee = fee.value
                )
            )
        dropFailed(account.accountUuid)
        minted[proposal] = Minted(account.accountUuid, drawn, received, fee)
        return proposal
    }

    /**
     * RUST-PQ(move-fee): core prices the move for these sources here (see `SdkSynchronizer`). The mock answers the fee
     * [proposePqMigration] charges for the same [sources], from the same [priceMove], so the two cannot drift; unlike
     * it, the mock answers for amounts below the fee too. As [moveFee] explains, the mock's fee does not depend on the
     * sources or amounts, only on the chain tip, while the real fee will.
     *
     * On mainnet it throws [TransactionEncoderException.PqMigrationNotActiveException] like `SdkSynchronizer`.
     */
    override suspend fun getPqMoveFee(
        account: Account,
        sources: Map<TransactionPool, PqDraw>
    ): Zatoshi = priceMove(account, sources).fee

    /**
     * Prices a move of [sources] for [account], for [proposePqMigration] and [getPqMoveFee] alike.
     *
     * The move pays the address [getPqTransparentAddress] resolves. The balance is read fresh from [inner], not from
     * the cached [walletBalances] value, which can lag right after a start or sync. The fee is [moveFee] at
     * [nextBlockTargetHeight] of [inner]'s chain tip. Whether the fee leaves anything to arrive is the caller's
     * question.
     *
     * @throws TransactionEncoderException.PqMigrationNotActiveException when there is no address, as on mainnet
     * @throws TransactionEncoderException.ProposalSyncRequiredException while the balances are not known
     */
    private suspend fun priceMove(
        account: Account,
        sources: Map<TransactionPool, PqDraw>
    ): PricedMove {
        val address =
            getPqTransparentAddress(account) ?: throw TransactionEncoderException.PqMigrationNotActiveException
        val balance =
            overlay(inner.walletBalances.value, state.value)?.get(account.accountUuid)
                ?: throw TransactionEncoderException.ProposalSyncRequiredException(
                    IllegalStateException("Balances are not known yet")
                )
        val drawn = validatePqSources(sources) { spendableOf(balance, it) }
        val fee = moveFee(inner.network, nextBlockTargetHeight(inner.networkHeight.value, inner.network))
        return PricedMove(address, drawn, fee)
    }

    /** Forgets the failed transactions of [accountUuid] and the proposals no other transaction of the mock uses. */
    private fun dropFailed(accountUuid: AccountUuid) {
        val failed = created.filterValues { it.hasFailed && it.move.accountUuid == accountUuid }
        failed.keys.forEach(created::remove)
        failed.values
            .map { it.proposal }
            .filter { proposal -> created.values.none { it.proposal === proposal } }
            .forEach(minted::remove)
    }

    override suspend fun createProposedTransactions(
        proposal: Proposal,
        usk: UnifiedSpendingKey,
        ovkPolicy: OvkPolicy,
        sizeBound: TransactionSizeBound
    ): Flow<TransactionSubmitResult> {
        if (!minted.containsKey(proposal)) {
            return inner.createProposedTransactions(proposal, usk, ovkPolicy, sizeBound)
        }
        return flow { emit(submitMock(createMock(proposal).single())) }
    }

    private fun createMock(proposal: Proposal): List<CreatedTransaction> {
        val move = requireNotNull(minted[proposal]) { "Not a proposal of the PQ mock" }
        val counter = txCounter.incrementAndGet()
        val txId = FirstClassByteArray(ByteArray(TX_ID_SIZE) { index -> mockTxIdByte(counter, index) })
        created[txId] = Created(proposal, move)
        return listOf(CreatedTransaction(txId = txId, raw = FirstClassByteArray(MOCK_RAW), expiryHeight = null))
    }

    /**
     * Submits a transaction from [createMock]. When [failNextSubmit] is armed it fails once and keeps the proposal and
     * the transaction, so a retry works like it does against a real server.
     *
     * A failed submit records the move as [TransactionState.Expired], the state a send the server refused ends in, so
     * the Activity shows it as a failed move; no balance changes. A retry that resubmits the same transaction replaces
     * that row, like a real resubmit of one transaction moves its one row from failed to pending. A retry that creates
     * a new transaction from the proposal gets a new transaction id, and the failed row stays in the history next to
     * it, like a real failed send stays next to the one that replaced it. A new proposal for the account drops what
     * was kept (see [proposePqMigration]).
     */
    private suspend fun submitMock(transaction: CreatedTransaction): TransactionSubmitResult {
        created.computeIfPresent(transaction.txId) { _, retried -> retried.copy(hasFailed = false) }
        delay(submitDelayMillis)
        val pending = requireNotNull(created[transaction.txId]) { "Not a transaction of the PQ mock" }
        if (failNextSubmit) {
            failNextSubmit = false
            created[transaction.txId] = pending.copy(hasFailed = true)
            fail(pending.move, transaction.txId)
            return TransactionSubmitResult.Failure(
                txId = transaction.txId,
                grpcError = false,
                code = MOCK_FAILURE_CODE,
                description = "Mocked PQ migration failure"
            )
        }
        created.remove(transaction.txId)
        minted.remove(pending.proposal)
        begin(pending.move, transaction.txId)
        val scheduledIn = generation.get()
        scope.launch {
            delay(confirmationDelayMillis)
            if (generation.get() == scheduledIn) confirm(pending.move, transaction.txId)
        }
        return TransactionSubmitResult.Success(transaction.txId)
    }

    private inner class MockBroadcaster : Broadcaster {
        override suspend fun createProposedTransactions(
            proposal: Proposal,
            usk: UnifiedSpendingKey,
            ovkPolicy: OvkPolicy,
            sizeBound: TransactionSizeBound
        ): List<CreatedTransaction> =
            if (minted.containsKey(proposal)) {
                createMock(proposal)
            } else {
                inner.broadcaster.createProposedTransactions(proposal, usk, ovkPolicy, sizeBound)
            }

        override suspend fun createTransactionFromPczt(
            pcztWithProofs: Pczt,
            pcztWithSignatures: Pczt
        ): List<CreatedTransaction> = inner.broadcaster.createTransactionFromPczt(pcztWithProofs, pcztWithSignatures)

        override suspend fun submit(
            transaction: CreatedTransaction,
            endpoint: LightWalletEndpoint
        ): TransactionSubmitResult =
            if (created.containsKey(transaction.txId)) {
                submitMock(transaction)
            } else {
                inner.broadcaster.submit(transaction, endpoint)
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
            transactions = current.transactions.record(move, txId, TransactionState.Pending)
        )
    }

    /** Records a submit of [move] the server refused, without touching any balance. */
    private fun fail(
        move: Minted,
        txId: FirstClassByteArray
    ) = state.update { current ->
        current.copy(transactions = current.transactions.record(move, txId, TransactionState.Expired))
    }

    /** Puts the overview of [move] in [transactionState] on top, in place of an earlier row of the same [txId]. */
    private fun List<MockTransaction>.record(
        move: Minted,
        txId: FirstClassByteArray,
        transactionState: TransactionState
    ) = listOf(MockTransaction(move.accountUuid, overview(move, txId, transactionState))) +
        filterNot { it.overview.txId.value == txId }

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
                    if (it.overview.txId.value == txId) {
                        it.copy(overview = it.overview.copy(transactionState = TransactionState.Confirmed))
                    } else {
                        it
                    }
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
        balances?.mapValues { (uuid, real) ->
            val balance = withDemoTransparent(real)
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

    private fun withDemoTransparent(balance: AccountBalance) =
        if (demoTransparent != null && balance.unshielded.value < demoTransparent.value && !isMainnet()) {
            balance.copy(unshielded = demoTransparent)
        } else {
            balance
        }

    private fun merge(
        first: Map<TransactionPool, Zatoshi>,
        second: Map<TransactionPool, Zatoshi>
    ) = (first.keys + second.keys).associateWith {
        Zatoshi((first[it]?.value ?: 0L) + (second[it]?.value ?: 0L))
    }

    private fun mockTxIdByte(
        counter: Int,
        index: Int
    ): Byte = if (index < Int.SIZE_BYTES) (counter shr (index * BITS_PER_BYTE)).toByte() else MOCK_TX_FILL

    private fun Zatoshi.toZecString() = BigDecimal(value).movePointLeft(ZEC_DECIMALS).toPlainString()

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
        private const val DEFAULT_CONFIRMATION_DELAY_MILLIS = 5_000L
        private const val DEFAULT_SUBMIT_DELAY_MILLIS = 2_500L
        private const val TX_ID_SIZE = 32
        private const val MILLIS_PER_SECOND = 1_000L
        private const val ZEC_DECIMALS = 8
        private const val BITS_PER_BYTE = 8
        private const val MOCK_TX_FILL: Byte = 0x7f
        private val MOCK_RAW = "pq-mock".toByteArray()
        private const val MOCK_FAILURE_CODE = -1
    }
}
