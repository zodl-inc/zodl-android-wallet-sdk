package cash.z.ecc.android.sdk

import cash.z.ecc.android.sdk.model.TransactionId
import cash.z.ecc.android.sdk.model.UnifiedSpendingKey
import cash.z.ecc.android.sdk.model.Zatoshi
import kotlinx.coroutines.flow.Flow

/*
 * Kotlin interface for the one-time migration of funds to a post-quantum (PQ) transparent address.
 *
 * Boundary: the SDK owns everything cryptographic and chain related (PQ address derivation, coin selection,
 * transaction building and signing, broadcast, status tracking). The app owns UI only.
 *
 * STATUS: core (librustzcash) only supports the PQ transparent wire format so far — no PQ address, keys, builder or
 * wallet support. Until it does, [FakePqMigrationSdk] is the only implementation; the interface is intentionally small
 * so the real implementation can replace the fake without touching the app.
 *
 * Funds move in ONE transaction (many inputs, possibly several outputs). The transparent balance, when selected, always
 * moves in full; shielded pools can move a user-chosen amount each.
 */

/** Source pools that can be migrated to the PQ transparent address. */
enum class PqSourcePool(
    val isShielded: Boolean
) {
    TRANSPARENT(isShielded = false),
    ORCHARD(isShielded = true),
    SAPLING(isShielded = true),
    IRONWOOD(isShielded = true)
}

/** Spendable balance of every source pool. A pool with nothing to move reports [Zatoshi] zero. */
data class PqMigrationBalances(
    val transparent: Zatoshi,
    val orchard: Zatoshi,
    val sapling: Zatoshi,
    val ironwood: Zatoshi
) {
    operator fun get(pool: PqSourcePool): Zatoshi =
        when (pool) {
            PqSourcePool.TRANSPARENT -> transparent
            PqSourcePool.ORCHARD -> orchard
            PqSourcePool.SAPLING -> sapling
            PqSourcePool.IRONWOOD -> ironwood
        }

    /** Sum of the shielded pools. */
    val shielded: Zatoshi get() = Zatoshi(orchard.value + sapling.value + ironwood.value)
}

/**
 * What the user wants to move. [shieldedAmounts] holds the requested amount per shielded pool; pools missing from the
 * map move nothing. The transparent balance has no amount: it always moves in full.
 */
data class PqMigrationSelection(
    val includeTransparent: Boolean,
    val shieldedAmounts: Map<PqSourcePool, Zatoshi>
) {
    init {
        require(shieldedAmounts.keys.none { !it.isShielded }) { "Only shielded pools can carry a custom amount" }
    }
}

/** A built (not yet broadcast) migration, exposing everything the Review screen shows. */
data class PqMigrationProposal(
    val selection: PqMigrationSelection,
    /** Amount taken from each source pool (transparent in full, shielded as requested). */
    val fromPools: Map<PqSourcePool, Zatoshi>,
    val destinationAddress: String,
    val fee: Zatoshi,
    /** What lands on the PQ address, i.e. everything moved minus [fee]. */
    val amountReceived: Zatoshi
)

sealed interface PqMigrationException {
    /** Nothing selected, or the selected amount is zero. */
    data object NothingSelected : PqMigrationException

    /** A shielded pool amount is above that pool's spendable balance. */
    data class AmountExceedsBalance(
        val pool: PqSourcePool
    ) : PqMigrationException

    /** Fee would swallow the whole moved amount. */
    data object AmountBelowFee : PqMigrationException

    /** The wallet is not fully synced yet. */
    data object NotSynced : PqMigrationException

    data class Failed(
        val reason: String
    ) : PqMigrationException
}

/** Thrown by [PqMigrationSdk] calls; carries a typed [reason] the app maps to its error bottom sheet. */
class PqMigrationFailure(
    val reason: PqMigrationException,
    cause: Throwable? = null
) : Exception(reason.toString(), cause)

/** Lifecycle of the (single) migration transaction. */
sealed interface PqMigrationStatus {
    /** Nothing in flight. */
    data object Idle : PqMigrationStatus

    /** Broadcast, waiting for confirmation. */
    data class Moving(
        val txId: TransactionId,
        val proposal: PqMigrationProposal
    ) : PqMigrationStatus

    data class Completed(
        val txId: TransactionId,
        val proposal: PqMigrationProposal,
        val completedAtEpochMillis: Long
    ) : PqMigrationStatus

    data class Failed(
        val reason: PqMigrationException
    ) : PqMigrationStatus
}

interface PqMigrationSdk {
    /** The wallet's PQ transparent address, or null while it cannot be derived (e.g. not supported yet). */
    suspend fun getPqAddress(): String?

    /** Live spendable balances of all source pools. */
    fun observeBalances(): Flow<PqMigrationBalances>

    /** Live spendable balance already held at the PQ transparent address (zero until funds were moved there). */
    fun observePqBalance(): Flow<Zatoshi>

    /** The selection the UI starts from: the whole transparent balance, no shielded funds. */
    suspend fun defaultSelection(): PqMigrationSelection

    /**
     * Builds a migration for [selection] without broadcasting.
     *
     * @throws PqMigrationFailure with a typed reason (nothing selected, amount over balance, below fee, not synced).
     */
    suspend fun proposeMigration(selection: PqMigrationSelection): PqMigrationProposal

    /**
     * Signs and broadcasts [proposal]. Returns as soon as the transaction is accepted for broadcast; follow progress
     * through [observeStatus].
     */
    suspend fun submitMigration(
        proposal: PqMigrationProposal,
        usk: UnifiedSpendingKey
    ): TransactionId

    fun observeStatus(): Flow<PqMigrationStatus>
}
