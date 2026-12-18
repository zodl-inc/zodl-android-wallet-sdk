package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.sdk.internal.model.DbTransactionOverview
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [TransactionOverview.tpqReceived] on the legacy synchronizer, read from `v_transactions.pq_received` by
 * `AllTransactionView` and mapped with [DbTransactionOverview.tpqReceivedOrNull].
 */
class TransactionOverviewTPQReceivedTest {
    @Test
    fun move_to_the_accounts_own_tpq_receiver_reports_the_tpq_value_received() {
        val overview = overviewWithTPQReceivedColumn(MOVED)

        assertEquals(Zatoshi(MOVED), overview.tpqReceived)
    }

    @Test
    fun ordinary_transaction_reports_no_tpq_value_received() {
        assertNull(overviewWithTPQReceivedColumn(0).tpqReceived)
    }

    @Test
    fun database_without_the_column_reports_no_tpq_value_received() {
        assertNull(overviewWithTPQReceivedColumn(null).tpqReceived)
    }

    private fun overviewWithTPQReceivedColumn(tpqReceived: Long?) =
        TransactionOverview.new(
            DbTransactionOverview(
                rawId = FirstClassByteArray(ByteArray(32) { 1 }),
                minedHeight = BlockHeight.new(MINED),
                expiryHeight = null,
                index = 0,
                raw = null,
                isSentTransaction = true,
                netValue = Zatoshi(FEE),
                totalSpent = Zatoshi(MOVED + FEE),
                totalReceived = Zatoshi(MOVED),
                feePaid = Zatoshi(FEE),
                isChange = false,
                receivedNoteCount = 0,
                sentNoteCount = 0,
                memoCount = 0,
                blockTimeEpochSeconds = 1_700_000_000,
                isShielding = false,
                isExpiredUnmined = false,
                spentNoteCount = 1,
                poolCrossingValue = null,
                isTrusted = true,
                zip318Kind = Zip318Kind.NOT_CLASSIFIED,
                tpqReceived = DbTransactionOverview.tpqReceivedOrNull(tpqReceived)
            ),
            latestBlockHeight = BlockHeight.new(MINED + 10)
        )

    companion object {
        private const val MINED = 4_800_000L
        private const val MOVED = 50_000L
        private const val FEE = 10_000L
    }
}
