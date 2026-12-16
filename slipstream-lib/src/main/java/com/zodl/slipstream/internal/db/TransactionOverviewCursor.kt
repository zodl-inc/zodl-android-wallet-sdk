package com.zodl.slipstream.internal.db

import cash.z.ecc.android.sdk.internal.model.ConfirmationsPolicy
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.BlockSpacing
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.TransactionId
import cash.z.ecc.android.sdk.model.TransactionOverview
import cash.z.ecc.android.sdk.model.TransactionState
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.model.Zip318Kind
import com.zodl.slipstream.model.SlipstreamTransactionRow
import kotlin.math.absoluteValue

/**
 * Maps one [SlipstreamTransactionRow] (the `listTransactions` native's output) to the SDK's
 * public [TransactionOverview] - the adapter's twin of the upstream SDK's internal
 * `AllTransactionView.kt` cursor parser + `TransactionOverview.new` factory (both unreachable
 * from this module: the cursor parser is a private val, and `TransactionOverview.new` depends on
 * the internal `DbTransactionOverview` type), built instead over the public 17-field constructor.
 */
internal object TransactionOverviewCursor {
    /**
     * The 75 s pre-NU7 protocol-target block interval; used only as a fallback timestamp estimator below,
     * when no network is given. With a network the height-aware [BlockSpacing] is used instead.
     */
    private const val SECONDS_PER_BLOCK = 75L
    private const val MILLIS_PER_SECOND = 1000L

    /**
     * Pure row mapper - [row] is already-constructed by the native, so this is fully
     * JVM-unit-testable without an `android.database.Cursor` (`SDK_ADAPTER_PLAN.md` law 5).
     * [nowEpochSeconds] is a parameter rather than an internal `System.currentTimeMillis()` read
     * specifically to preserve that purity/determinism for tests.
     *
     * The note counts, pool-crossing value, trust status and PQ value received are projected
     * from `v_transactions` by `host_read.rs`'s `listTransactions`, the same columns the SDK's
     * own `AllTransactionView` reads. Only an explicit `trust_status = 1` is trusted (that
     * view's rule); NULL (never set, or a migration-pending row) and 0 read as untrusted. A
     * `pq_received` of 0 maps to a null [TransactionOverview.pqTransparentReceived].
     *
     * @param latestHeight the engine snapshot's `chainTip` at query time (the adapter's twin of
     *   the upstream SDK folding `processor.networkHeight` into the flow,
     *   `SdkSynchronizer.kt:360-374`); 0 or unknown -> pass `null`.
     * @param scannedHeight the engine's fully scanned height, which alone decides whether an
     *   unmined transaction has expired (see [computeTransactionState]); unknown -> pass `null`.
     * @param network when given, the time estimate for an expired transaction without a block time uses the
     *   height-aware target spacing (25 s from NU7); without it the pre-NU7 75 s is assumed.
     */
    fun fromRow(
        row: SlipstreamTransactionRow,
        latestHeight: BlockHeight?,
        scannedHeight: BlockHeight?,
        nowEpochSeconds: Long = System.currentTimeMillis() / MILLIS_PER_SECOND,
        network: ZcashNetwork? = null
    ): TransactionOverview {
        val minedBlockHeight = row.minedHeight?.let(BlockHeight::new)
        val expiryBlockHeight = row.expiryHeight?.takeIf { it != 0L }?.let(BlockHeight::new)
        val isSent = row.accountBalanceDelta < 0
        val isTrusted = row.trustStatus == 1L

        val transactionState =
            computeTransactionState(
                latestHeight = latestHeight,
                scannedHeight = scannedHeight,
                minedHeight = minedBlockHeight,
                expiryHeight = expiryBlockHeight,
                isExpiredUnmined = row.isExpiredUnmined?.let { it != 0L },
                requiredConfirmations = ConfirmationsPolicy.requiredConfirmations(isSent, isTrusted)
            )

        // MOB-1665: the legacy SdkSynchronizer path backfilled a real historical timestamp for
        // an Expired transaction with no blockTimeEpochSeconds (upstream
        // TransactionOverview.checkAndFillInTime, looking up the block at expiryHeight) - this
        // read path never picked up an equivalent, so an expired transaction with a null block
        // time fell through to the UI's `?: endOfDay` sort fallback (GetActivitiesUseCase.kt) and
        // sorted as if it happened at the end of TODAY, no matter how long ago it actually
        // expired (confirmed live: a ~9-month-old failed transaction surfaced at the top of the
        // activity list). This read path has no equivalent block-time-by-height lookup to port,
        // so estimate instead from the block-height gap to the known chain tip - accurate enough
        // for what this value is actually used for (an approximate "how long ago" ordering key),
        // not a claimed-precise instant.
        val estimatedBlockTime =
            row.blockTime ?: run {
                if (transactionState != TransactionState.Expired || expiryBlockHeight == null || latestHeight == null) {
                    null
                } else {
                    val secondsSinceExpiry =
                        if (network != null) {
                            BlockSpacing.targetSecondsBetween(network, expiryBlockHeight, latestHeight)
                        } else {
                            (latestHeight.value - expiryBlockHeight.value) * SECONDS_PER_BLOCK
                        }
                    (nowEpochSeconds - secondsSinceExpiry).takeIf { it > 0 }
                }
            }

        return TransactionOverview(
            txId = TransactionId.new(row.txId),
            minedHeight = minedBlockHeight,
            expiryHeight = expiryBlockHeight,
            index = row.txIndex,
            raw = row.raw?.let(::FirstClassByteArray),
            isSentTransaction = isSent,
            netValue = Zatoshi(row.accountBalanceDelta.absoluteValue),
            totalSpent = Zatoshi(row.totalSpent),
            totalReceived = Zatoshi(row.totalReceived),
            feePaid = row.feePaid?.let(::Zatoshi),
            isChange = row.hasChange,
            receivedNoteCount = row.receivedNoteCount,
            sentNoteCount = row.sentNoteCount,
            memoCount = row.memoCount,
            blockTimeEpochSeconds = estimatedBlockTime,
            transactionState = transactionState,
            isShielding = row.isShielding,
            spentNoteCount = row.spentNoteCount,
            poolCrossingValue = row.poolCrossingValue?.let(::Zatoshi),
            isTrusted = isTrusted,
            // `zip318_kind` is selected from `v_transactions` by our own `host_read.rs`
            // (backend-lib, not the external slipstream-core crate) — see that file's 2026-08-03
            // doc update.
            zip318Kind = Zip318Kind.new(row.zip318Kind),
            pqTransparentReceived = row.pqReceived.takeIf { it > 0 }?.let(::Zatoshi)
        )
    }
}
