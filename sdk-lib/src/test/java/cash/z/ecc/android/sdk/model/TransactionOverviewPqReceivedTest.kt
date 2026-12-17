package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.sdk.internal.model.DbTransactionOverview
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [TransactionOverview.pqTransparentReceived] on the legacy synchronizer, read from `v_transactions.pq_received` by
 * `AllTransactionView` and mapped with [DbTransactionOverview.pqReceivedOrNull].
 */
class TransactionOverviewPqReceivedTest {
    @Test
    fun move_to_the_accounts_own_pq_receiver_reports_the_pq_value_received() {
        val overview = overviewWithPqReceivedColumn(MOVED)

        assertEquals(Zatoshi(MOVED), overview.pqTransparentReceived)
    }

    @Test
    fun ordinary_transaction_reports_no_pq_value_received() {
        assertNull(overviewWithPqReceivedColumn(0).pqTransparentReceived)
    }

    @Test
    fun database_without_the_column_reports_no_pq_value_received() {
        assertNull(overviewWithPqReceivedColumn(null).pqTransparentReceived)
    }

    private fun overviewWithPqReceivedColumn(pqReceived: Long?) =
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
                pqReceived = DbTransactionOverview.pqReceivedOrNull(pqReceived)
            ),
            latestBlockHeight = BlockHeight.new(MINED + 10)
        )

    companion object {
        private const val MINED = 4_800_000L
        private const val MOVED = 50_000L
        private const val FEE = 10_000L
    }
}
