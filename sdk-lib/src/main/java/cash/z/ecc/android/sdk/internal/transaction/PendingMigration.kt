package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.model.TransactionOverview
import cash.z.ecc.android.sdk.model.TransactionState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Whether one of [transactions], an account's transactions, is a migration [marks] holds that is neither mined nor
 * expired. Re-evaluated when the transactions or the marks change; fails when the marks cannot be read.
 */
internal fun pendingMigrationFlow(
    transactions: Flow<List<TransactionOverview>>,
    marks: MigrationTransactionMarks
): Flow<Boolean> =
    combine(transactions, marks.changes()) { current, _ ->
        val pending =
            current
                .filter { it.minedHeight == null && it.transactionState != TransactionState.Expired }
                .map { it.txId.value }
        pending.isNotEmpty() && marks.hasMigrationTransaction(pending)
    }.distinctUntilChanged()
