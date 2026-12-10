package cash.z.ecc.android.sdk

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.AccountBalance
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.PqDraw
import cash.z.ecc.android.sdk.model.PqTransparentBalance
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.TransactionState
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.UnifiedSpendingKey
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class PqMockSynchronizerTest {
    private val uuid = AccountUuid.new(ByteArray(16) { it.toByte() })
    private val account = Account(uuid, null, null, null, null, null, null)

    private fun wallet(value: Long) = WalletBalance(Zatoshi(value), Zatoshi(0), Zatoshi(0))

    private val balance =
        AccountBalance(
            sapling = wallet(0),
            orchard = wallet(300_000_000),
            ironwood = wallet(10_000_000),
            unshielded = Zatoshi(50_000_000)
        )

    private val innerBalances = MutableStateFlow<Map<AccountUuid, AccountBalance>?>(mapOf(uuid to balance))

    private val inner =
        mock(Synchronizer::class.java).also {
            `when`(it.walletBalances).thenReturn(innerBalances)
            `when`(it.allTransactions).thenReturn(flowOf(emptyList()))
        }

    private val usk = mock(UnifiedSpendingKey::class.java)

    @Test
    fun the_address_is_fixed_and_not_null() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope)
            assertEquals(PqMockSynchronizer.MOCK_PQ_ADDRESS, mock.getPqTransparentAddress(account))
        }

    @Test
    fun a_proposal_reports_what_it_draws_from_each_pool_and_the_fee() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope)

            val proposal =
                mock.proposePqMigration(
                    account,
                    mapOf(
                        TransactionPool.TRANSPARENT to PqDraw.All,
                        TransactionPool.ORCHARD to PqDraw.Amount(Zatoshi(120_000_000)),
                        TransactionPool.IRONWOOD to PqDraw.All
                    )
                )

            assertEquals(Zatoshi(50_000_000), proposal.amountDrawnFrom(TransactionPool.TRANSPARENT))
            assertEquals(Zatoshi(120_000_000), proposal.amountDrawnFrom(TransactionPool.ORCHARD))
            assertEquals(Zatoshi(10_000_000), proposal.amountDrawnFrom(TransactionPool.IRONWOOD))
            assertEquals(PqMockSynchronizer.MOCK_FEE, proposal.totalFeeRequired())
        }

    @Test
    fun submitting_moves_the_funds_to_pending_and_then_to_spendable() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, confirmationDelayMillis = 1_000L)
            runCurrent()
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            val received = Zatoshi(50_000_000 - PqMockSynchronizer.MOCK_FEE.value)

            val results = mock.createProposedTransactions(proposal, usk)
            assertIs<TransactionSubmitResult.Success>(results.first())
            runCurrent()

            val during = mock.walletBalances.value!!.getValue(uuid)
            assertEquals(Zatoshi(0), during.unshielded)
            assertEquals(PqTransparentBalance(spendable = Zatoshi(0), pending = received), during.pqTransparent)
            assertEquals(
                TransactionState.Pending,
                mock.allTransactions
                    .first()
                    .single()
                    .transactionState
            )
            assertEquals(
                received,
                mock.allTransactions
                    .first()
                    .single()
                    .pqTransparentReceived
            )

            advanceTimeBy(1_001L)
            runCurrent()

            val after = mock.walletBalances.value!!.getValue(uuid)
            assertEquals(PqTransparentBalance(spendable = received, pending = Zatoshi(0)), after.pqTransparent)
            assertEquals(
                TransactionState.Confirmed,
                mock.allTransactions
                    .first()
                    .single()
                    .transactionState
            )
        }

    @Test
    fun a_failed_submit_changes_no_balance() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope)
            mock.failNextSubmit = true
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))

            assertIs<TransactionSubmitResult.Failure>(mock.createProposedTransactions(proposal, usk).first())

            assertEquals(
                Zatoshi(50_000_000),
                mock.walletBalances.value!!
                    .getValue(uuid)
                    .unshielded
            )
            assertNull(mock.allTransactions.first().firstOrNull())
        }

    @Test
    fun a_move_that_does_not_cover_the_fee_is_rejected() =
        runTest {
            innerBalances.value = mapOf(uuid to balance.copy(unshielded = Zatoshi(10_000)))
            val mock = PqMockSynchronizer(inner, backgroundScope)

            assertFailsWith<TransactionEncoderException.PqMigrationAmountBelowFeeException> {
                mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            }
        }
}
