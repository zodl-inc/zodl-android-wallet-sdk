package cash.z.ecc.android.sdk

import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.TransactionId
import cash.z.ecc.android.sdk.model.UnifiedSpendingKey
import cash.z.ecc.android.sdk.model.Zatoshi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * In-memory [PqMigrationSdk] used until core supports PQ transparent funds. Deterministic, no chain access.
 *
 * Tweak [initialBalances], [fee], [confirmationDelayMillis] and [failNextSubmitWith] to drive the UI through its
 * states (empty pools, errors, progress). Submitting moves the money out of the fake balances.
 */
@Suppress("MagicNumber")
class FakePqMigrationSdk(
    initialBalances: PqMigrationBalances =
        PqMigrationBalances(
            transparent = Zatoshi(10_000_000L),
            orchard = Zatoshi(310_000_000L),
            sapling = Zatoshi(281_300_000L),
            ironwood = Zatoshi(0L)
        ),
    private val fee: Zatoshi = Zatoshi(20_000L),
    private val pqAddress: String? = FAKE_PQ_ADDRESS,
    private val confirmationDelayMillis: Long = 3_000L,
    private val clock: () -> Long = System::currentTimeMillis
) : PqMigrationSdk {
    private val balances = MutableStateFlow(initialBalances)
    private val pqBalance = MutableStateFlow(Zatoshi(0L))
    private val status = MutableStateFlow<PqMigrationStatus>(PqMigrationStatus.Idle)

    /** When set, the next [submitMigration] fails with this reason (then resets). */
    @Volatile
    var failNextSubmitWith: PqMigrationException? = null

    override suspend fun getPqAddress(): String? = pqAddress

    override fun observeBalances(): Flow<PqMigrationBalances> = balances.asStateFlow()

    override fun observePqBalance(): Flow<Zatoshi> = pqBalance.asStateFlow()

    override suspend fun defaultSelection() =
        PqMigrationSelection(includeTransparent = true, shieldedAmounts = emptyMap())

    override suspend fun proposeMigration(selection: PqMigrationSelection): PqMigrationProposal {
        val current = balances.value
        val from = mutableMapOf<PqSourcePool, Zatoshi>()
        if (selection.includeTransparent && current.transparent.value > 0) {
            from[PqSourcePool.TRANSPARENT] = current.transparent
        }
        selection.shieldedAmounts.forEach { (pool, amount) ->
            if (amount.value > current[pool].value) {
                throw PqMigrationFailure(PqMigrationException.AmountExceedsBalance(pool))
            }
            if (amount.value > 0) from[pool] = amount
        }
        val total = from.values.sumOf { it.value }
        if (total == 0L) throw PqMigrationFailure(PqMigrationException.NothingSelected)
        if (total <= fee.value) throw PqMigrationFailure(PqMigrationException.AmountBelowFee)
        return PqMigrationProposal(
            selection = selection,
            fromPools = from,
            destinationAddress = requireNotNull(pqAddress) { "PQ address is not available" },
            fee = fee,
            amountReceived = Zatoshi(total - fee.value)
        )
    }

    override suspend fun submitMigration(
        proposal: PqMigrationProposal,
        usk: UnifiedSpendingKey
    ): TransactionId {
        failNextSubmitWith?.let {
            failNextSubmitWith = null
            status.value = PqMigrationStatus.Failed(it)
            throw PqMigrationFailure(it)
        }
        val txId = TransactionId(FirstClassByteArray(ByteArray(TX_ID_SIZE) { (it + 1).toByte() }))
        status.value = PqMigrationStatus.Moving(txId, proposal)
        // Simulated confirmation, observable through observeStatus().
        delay(confirmationDelayMillis)
        balances.update { current ->
            fun minus(pool: PqSourcePool) = Zatoshi(current[pool].value - (proposal.fromPools[pool]?.value ?: 0L))
            PqMigrationBalances(
                transparent = minus(PqSourcePool.TRANSPARENT),
                orchard = minus(PqSourcePool.ORCHARD),
                sapling = minus(PqSourcePool.SAPLING),
                ironwood = minus(PqSourcePool.IRONWOOD)
            )
        }
        pqBalance.update { Zatoshi(it.value + proposal.amountReceived.value) }
        status.value = PqMigrationStatus.Completed(txId, proposal, clock())
        return txId
    }

    override fun observeStatus(): Flow<PqMigrationStatus> = status.asStateFlow()

    companion object {
        const val FAKE_PQ_ADDRESS = "t1Qs7nVkRe5xYh2dJq9LmC4uFa8bZpEw4MzPb8HtA"
        private const val TX_ID_SIZE = 32
    }
}
