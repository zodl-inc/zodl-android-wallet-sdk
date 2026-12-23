package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.internal.jni.MigrationRustBackend
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.TransactionOverview
import cash.z.ecc.android.sdk.model.TransactionState
import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlin.time.Duration.Companion.seconds

/**
 * Whether an account has a migration [marks] holds that is neither mined nor expired: one of [transactions], the
 * account's transactions, or one of [engineTransactionIds], the account's unmined and unexpired transactions of the
 * migration engine ([engineMigrationTransactionIds]). A scheduled migration's transaction is stored in neither the
 * transactions nor their history between its broadcast and the wallet seeing it, so only the engine knows it then.
 *
 * Re-evaluated when the transactions or the marks change, and on every [rechecks] emission, which catches the changes
 * only the engine sees (a recorded broadcast result, an expiry), and a mark recorded through another preference
 * provider instance, which [MigrationTransactionMarks.changes] doesn't announce. While this wallet has no marked
 * transaction the answer is false and the engine is not asked. Fails when the marks or the engine cannot be read.
 */
internal fun pendingMigrationFlow(
    transactions: Flow<List<TransactionOverview>>,
    marks: MigrationTransactionMarks,
    rechecks: Flow<Unit> = periodicRechecks(),
    engineTransactionIds: suspend () -> List<FirstClassByteArray>
): Flow<Boolean> =
    combine(transactions, marks.changes(), rechecks) { current, _, _ ->
        val listed =
            current
                .filter { it.minedHeight == null && it.transactionState != TransactionState.Expired }
                .map { it.txId.value }
        marks.hasAnyMigrationTransaction() && (marks.hasAnyOf(listed) || marks.hasAnyOf(engineTransactionIds()))
    }.distinctUntilChanged()

/**
 * The ids of [account]'s migration engine transactions that may be on the network and are neither mined nor expired.
 * Some were proven but never sent: only the marked ones count.
 */
internal suspend fun engineMigrationTransactionIds(
    dbDataPath: String,
    network: ZcashNetwork,
    account: AccountUuid
): List<FirstClassByteArray> =
    MigrationRustBackend
        .new()
        .unminedSendableTxIds(dbDataPath, network.id, account.value)
        .map(::FirstClassByteArray)

private suspend fun MigrationTransactionMarks.hasAnyOf(txIds: List<FirstClassByteArray>) =
    txIds.isNotEmpty() && hasMigrationTransaction(txIds)

private fun periodicRechecks() =
    flow {
        while (true) {
            emit(Unit)
            delay(RECHECK_INTERVAL)
        }
    }

private val RECHECK_INTERVAL = 30.seconds
