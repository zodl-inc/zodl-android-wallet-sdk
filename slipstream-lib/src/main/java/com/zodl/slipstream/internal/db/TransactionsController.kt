package com.zodl.slipstream.internal.db

import cash.z.ecc.android.sdk.internal.TypesafeBackend
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.TransactionOverview
import cash.z.ecc.android.sdk.model.ZcashNetwork
import com.zodl.slipstream.internal.SlipstreamEngine
import com.zodl.slipstream.model.SlipstreamTransactionRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns `allTransactions` (R18) and backs `getTransactions(accountUuid)` (R23).
 *
 * Deliberately deviates from `SDK_ADAPTER_PLAN.md` section 2.1's literal shape - a
 * `MutableStateFlow<List<TransactionOverview>>`, re-set ONLY on [SlipstreamEngine.requeryTicks]
 * and shared hot across every collector. What's actually implemented is a COLD
 * `combine(<sequential reads>, networkHeight)`
 * chain on [Dispatchers.Default]: each collector re-runs its own query on the section 3.2/5.4
 * re-query rule rather than observing one shared re-set value, and re-maps those rows (no SQL)
 * whenever the chain tip moves - full-list replace, never diffed, is still true, just
 * per-collector rather than per-controller. Applies the section 3.1 visibility filter via
 * [VisibleTransactionRows.queryVisibleRows] (the filter itself
 * lives in `host_read.rs`'s `list_transactions_sql`, moved from the Kotlin `VisibleTransactionsQuery`
 * this reader used to build).
 */
internal class TransactionsController(
    private val reader: VisibleTransactionRows,
    private val engine: SlipstreamEngine,
    private val typesafeBackend: TypesafeBackend,
    private val network: ZcashNetwork? = null,
) {
    val allTransactions: Flow<List<TransactionOverview>> = visibleTransactions(accountUuid = null)

    /**
     * R23: same machinery as R18 plus the `account_uuid = ?` filter; the interface has no
     * per-account flow.
     */
    fun forAccount(accountUuid: AccountUuid): Flow<List<TransactionOverview>> = visibleTransactions(accountUuid)

    /**
     * The rows of [forAccount] that have no mined height, by the same re-query rule. For a caller that needs only
     * those: every row carries the raw bytes of its transaction, and each collector holds its own rows, so another
     * collector of [forAccount] costs another copy of the raw bytes of the whole history (MOB-3116).
     */
    fun unminedForAccount(accountUuid: AccountUuid): Flow<List<TransactionOverview>> =
        visibleTransactions(accountUuid, RowScope.UNMINED)

    /**
     * Rows are re-read only on [SlipstreamEngine.requeryTicks] (the section 5.4 rule, which keys on
     * `txSetVersion` and never fires for a bare chain-tip advance), but every row's
     * [cash.z.ecc.android.sdk.model.TransactionState] depends on the chain tip too: a received
     * transaction becomes Confirmed purely because new blocks arrive, with no change to the
     * transaction set. So the last-read rows are re-mapped against the current tip on every
     * [SlipstreamEngine.networkHeight] change - the twin of the legacy
     * `SdkSynchronizer.getTransactions()` combining its rows with `processor.networkHeight` -
     * without re-running the SQL.
     *
     * `networkHeight` is a StateFlow, so it is already distinct-until-changed: an unchanged tip
     * re-published on every 2 s poll tick does not re-map anything.
     *
     * Each collection keeps its own [ScannedHeightCache], so the scanned-height read over JNI
     * happens only when [latestHeight] needs it rather than on every tip change.
     *
     * A scan that records the mined height of a transaction the wallet already stores changes
     * neither count behind `txSetVersion`, so no requery tick follows it. The rows are therefore
     * also re-read when [SlipstreamEngine.fullyScannedHeight] rises past the height of the last
     * read while that read holds an unmined row not yet expired (see [needsReadOnScanAdvance]); a
     * scan advance with every cached row mined or already expired re-reads nothing. Each read
     * keeps the fully scanned height it was taken at, and an unmined row is judged Expired
     * against that height rather than the live
     * tip: the tip runs far ahead of the scan after the engine resumes, and a send mined in a block
     * not scanned yet must stay Pending until the scan reaches it.
     *
     * A read returns new copies of all raw bytes. A collector may still hold the previous list, or drop a new one
     * that equals it, so each read takes over the raw bytes the previous one already had (see [reusingRawOf]).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun visibleTransactions(
        accountUuid: AccountUuid?,
        scope: RowScope = RowScope.ALL
    ): Flow<List<TransactionOverview>> =
        flow {
            val cache = ScannedHeightCache()
            val reads =
                channelFlow {
                    // One read at a time, never cancelled by a later trigger: with reads slower than the scan
                    // updates, cancelling the running read on every advance would starve the first result.
                    // A trigger that arrives meanwhile is kept (conflated) and judged once the read finishes.
                    val wake = Channel<Unit>(Channel.CONFLATED)
                    val requeryPending = AtomicBoolean(false)
                    // The first read happens whatever the engine publishes: lastRead is still empty.
                    wake.trySend(Unit)
                    launch {
                        engine.requeryTicks.collect {
                            requeryPending.set(true)
                            wake.trySend(Unit)
                        }
                    }
                    launch { engine.fullyScannedHeight.collect { wake.trySend(Unit) } }
                    var lastRead: RowsRead? = null
                    while (true) {
                        wake.receive()
                        val force = requeryPending.getAndSet(false)
                        val scannedHeight = engine.fullyScannedHeight.value
                        // A scan advance alone re-reads only when the rows of the newest read still hold an
                        // unmined, not yet expired row (see needsReadOnScanAdvance).
                        if (!force && lastRead != null && !needsReadOnScanAdvance(lastRead, scannedHeight)) continue
                        val rows = reader.queryVisibleRows(isRecovering(), accountUuid, scope)
                        val read = RowsRead(rows.reusingRawOf(lastRead?.rows.orEmpty()), scannedHeight)
                        lastRead = read
                        send(read)
                    }
                }
            emitAll(
                combine(reads, engine.networkHeight) { read, networkHeight ->
                    val latestHeight = latestHeight(networkHeight, cache)
                    read.rows.map { row ->
                        TransactionOverviewCursor.fromRow(row, latestHeight, read.scannedHeight, network = network)
                    }
                }
            )
        }.flowOn(Dispatchers.Default)

    private fun isRecovering(): Boolean = engine.lastSnapshot.value?.isRecovering ?: false

    /**
     * MOB-1664: [SlipstreamEngine.lastSnapshot] is per-engine-instance state that starts back at
     * `null` every time the synchronizer is rebuilt (e.g. an automatic server switch tears down
     * and reconstructs the whole engine via `WalletCoordinator`'s `flatMapLatest`) - unlike the
     * legacy `SdkSynchronizer.getTransactions()`, which always had `backend.getMaxScannedHeight()`
     * as a DB-backed fallback for exactly this gap. That fallback was lost when this path was
     * ported; restoring it here (rather than trying to seed the new engine instance from the old
     * one's last-known height) keeps every account's confirmation math tied to its own DB file,
     * so it can't leak state across a network/account switch and stays reorg-safe (a reorged-out
     * tx's `minedHeight` is cleared in the DB, so `computeTransactionState` still won't report it
     * Confirmed even once `latestHeight` resolves again). See [resolveLatestHeight] for why the
     * scanned height is folded in even when a live tip is known.
     *
     * The scanned height is read from the backend on the first computation of each collection,
     * and after that only when the live snapshot tip is unknown or below the height last resolved
     * for this collection (see [needsScannedHeight]); otherwise the value read last is reused, as
     * a live tip at or above everything resolved so far already covers anything the wallet has
     * scanned.
     */
    private suspend fun latestHeight(
        networkHeight: BlockHeight?,
        cache: ScannedHeightCache
    ): BlockHeight? {
        val snapshotChainTip = engine.lastSnapshot.value?.chainTip
        if (needsScannedHeight(resolveLiveChainTip(snapshotChainTip), cache.lastResolved)) {
            cache.maxScannedHeight = typesafeBackend.getMaxScannedHeight()
        }
        return resolveLatestHeight(
            snapshotChainTip = snapshotChainTip,
            networkHeight = networkHeight,
            maxScannedHeight = cache.maxScannedHeight
        ).also { cache.lastResolved = it }
    }

    /** What one collection of [visibleTransactions] remembers between tip changes. */
    private class ScannedHeightCache {
        var maxScannedHeight: BlockHeight? = null
        var lastResolved: BlockHeight? = null
    }
}

/**
 * One read of the visible rows, with the engine's fully scanned height at the time of the read
 * (`null` when the engine had not reported one yet).
 */
internal class RowsRead(
    val rows: List<SlipstreamTransactionRow>,
    val scannedHeight: BlockHeight?
)

/**
 * These rows with the raw bytes of [previous] in place of equal ones, so that two reads of an unchanged history share
 * one copy of them (MOB-3116).
 */
internal fun List<SlipstreamTransactionRow>.reusingRawOf(
    previous: List<SlipstreamTransactionRow>
): List<SlipstreamTransactionRow> {
    if (previous.isEmpty()) return this
    val known = previous.associate { FirstClassByteArray(it.txId) to it.raw }
    return map { row ->
        val raw = known[FirstClassByteArray(row.txId)]
        if (raw != null && raw.contentEquals(row.raw)) row.copy(raw = raw) else row
    }
}

/**
 * Whether [TransactionsController] must re-read the rows because the engine's fully scanned
 * height moved to [fullyScanned]: only once a read exists, the new height is known and above the
 * height of that read, and the read holds an unmined row that had not expired at that read's
 * height, whose mined height the scan may just have recorded without bumping `txSetVersion`. A
 * row already expired at the last read stays expired, so it does not keep the re-read armed; a
 * wallet with one old expired send would otherwise re-read on every block.
 */
internal fun needsReadOnScanAdvance(
    lastRead: RowsRead?,
    fullyScanned: BlockHeight?
): Boolean =
    lastRead != null &&
        fullyScanned != null &&
        (lastRead.scannedHeight == null || fullyScanned > lastRead.scannedHeight) &&
        lastRead.rows.any { it.minedHeight == null && !it.isExpiredAt(lastRead.scannedHeight) }

/** An unmined row has expired at [scannedHeight] when its expiry height is set and not above it. */
private fun SlipstreamTransactionRow.isExpiredAt(scannedHeight: BlockHeight?): Boolean {
    val expiry = expiryHeight?.takeIf { it != 0L } ?: return false
    return scannedHeight != null && expiry <= scannedHeight.value
}

/**
 * Whether [TransactionsController] must read the wallet DB's max scanned height again: on the
 * first computation of a collection ([lastResolved] `null`), when the live snapshot tip is
 * unknown ([liveChainTip] `null`, see [resolveLiveChainTip]), or when it is below [lastResolved],
 * the height the previous computation settled on (a stale tip, which the scanned height may have
 * to lift). The first computation always reads it: a freshly rebuilt engine can report a known
 * but stale-low tip before it has caught up, and only the scanned height lifts it then.
 */
internal fun needsScannedHeight(
    liveChainTip: BlockHeight?,
    lastResolved: BlockHeight?
): Boolean = lastResolved == null || liveChainTip == null || liveChainTip < lastResolved

/**
 * The confirmation-math height for [TransactionOverviewCursor.fromRow]: the highest of the live
 * snapshot tip (see [resolveLiveChainTip]), the engine's last-published network height, and the
 * wallet DB's max scanned height. The scanned height can never legitimately exceed the chain
 * tip, so taking the max only matters when the tip reading is stale (e.g. a freshly rebuilt
 * engine whose tip has not caught up yet) - in which case it stops a transaction the wallet has
 * already scanned well past from being under-counted back to Pending. `null` only when none of
 * the three is known.
 */
internal fun resolveLatestHeight(
    snapshotChainTip: Long?,
    networkHeight: BlockHeight?,
    maxScannedHeight: BlockHeight?
): BlockHeight? = listOfNotNull(resolveLiveChainTip(snapshotChainTip), networkHeight, maxScannedHeight).maxOrNull()

/**
 * MOB-1664: the live-height half of [TransactionsController.latestHeight]'s decision, pulled out
 * as a pure function so the "is this snapshot's chainTip trustworthy" check is directly testable
 * without a live [SlipstreamEngine]/native handle. Returns `null` for a fresh engine instance
 * (chainTip absent) or a degraded snapshot (chainTip <= 0), signalling the caller to fall back to
 * the DB-backed scanned height instead of treating the raw reading as ground truth.
 */
internal fun resolveLiveChainTip(chainTip: Long?): BlockHeight? = chainTip?.takeIf { it > 0 }?.let(BlockHeight::new)
