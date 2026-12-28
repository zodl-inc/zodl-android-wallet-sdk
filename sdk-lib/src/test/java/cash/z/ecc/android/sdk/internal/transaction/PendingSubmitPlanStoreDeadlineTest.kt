package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.TransactionSubmitResult.Failure.Companion.CODE_SUBMIT_DEADLINE_PASSED
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

class PendingSubmitPlanStoreDeadlineTest {
    private var clock = DEADLINE - 1.hours
    private val store = PendingSubmitPlanStore(submitDeadlines = SubmitDeadlines(null, "") { clock })

    @Test
    fun created_transactions_get_the_deadline() =
        runBlocking<Unit> {
            store.createAndMarkAwaitingSubmitPlan(submitDeadline = DEADLINE) { listOf(transaction) }
            store.createAndMarkAwaitingSubmitPlan { listOf(ordinary) }

            assertNotNull(store.submitDeadlines.deadlineOf(transaction.txId))
            assertNull(store.submitDeadlines.deadlineOf(ordinary.txId))
            assertFalse(store.isPastSubmitLimit(transaction.txId))
            clock = DEADLINE
            assertTrue(store.isPastSubmitLimit(transaction.txId))
            assertFalse(store.isPastSubmitLimit(ordinary.txId))
        }

    @Test
    fun a_refusal_for_the_deadline_never_makes_a_transaction_rejected() =
        runBlocking<Unit> {
            store.storeSubmitPlan(transaction, TransactionSubmitPlan(listOf(a, b)))

            store.recordSubmitOutcome(transaction.txId, a, deadlineRefusal)
            store.recordSubmitOutcome(transaction.txId, b, invalid)

            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(store.getSubmitPlan(transaction.txId))
            assertEquals(emptyMap(), store.rejectedTransactions.first())
            assertEquals(deadlineRefusal, store.withVerdict(transaction.txId, deadlineRefusal))
        }

    @Test
    fun a_refusal_after_an_acceptance_is_still_a_success() =
        runBlocking<Unit> {
            val success = TransactionSubmitResult.Success(transaction.txId)
            store.addSubmitEndpoint(transaction, a, success)
            store.addSubmitEndpoint(transaction, b, deadlineRefusal)

            assertEquals(success, store.withVerdict(transaction.txId, deadlineRefusal))
        }

    @Test
    fun the_executor_tries_no_further_endpoint_after_a_refusal() =
        runBlocking<Unit> {
            val plan = TransactionSubmitPlan(listOf(a, b))
            store.storeSubmitPlan(transaction, plan)
            val tried = mutableListOf<LightWalletEndpoint>()
            val submitter =
                object : TransactionSubmitter {
                    override suspend fun submit(
                        transaction: CreatedTransaction,
                        endpoint: LightWalletEndpoint
                    ): TransactionSubmitResult {
                        tried += endpoint
                        return deadlineRefusal
                    }
                }

            SubmitPlanExecutor(submitter, store).submit(transaction, plan)

            assertEquals(listOf(a), tried)
            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(store.getSubmitPlan(transaction.txId))
        }

    @Test
    fun an_old_deadline_is_forgotten_with_its_candidate_and_kept_when_the_candidates_cannot_be_read() =
        runBlocking<Unit> {
            store.createAndMarkAwaitingSubmitPlan(submitDeadline = DEADLINE) { listOf(transaction) }
            clock = DEADLINE + 24.hours
            retain { emptyList() }
            assertNotNull(store.submitDeadlines.deadlineOf(transaction.txId))
            clock += 1.milliseconds

            assertFailsWith<IllegalStateException> { retain { error("wallet store unavailable") } }
            assertNotNull(store.submitDeadlines.deadlineOf(transaction.txId))
            retain { listOf(transaction.txId) }
            assertNotNull(store.submitDeadlines.deadlineOf(transaction.txId))
            retain(retainMissing = true) { emptyList() }
            assertNotNull(store.submitDeadlines.deadlineOf(transaction.txId))
            retain { emptyList() }
            assertNull(store.submitDeadlines.deadlineOf(transaction.txId))
        }

    private suspend fun retain(
        retainMissing: Boolean = false,
        candidates: suspend () -> List<FirstClassByteArray>
    ) {
        store.loadTransactionsAndRetainSubmitPlans(
            loadTransactions = candidates,
            transactionId = { it },
            retainMissing = { retainMissing }
        )
    }

    private companion object {
        val DEADLINE = Instant.parse("2026-12-28T10:00:00Z")
        val a = LightWalletEndpoint("a.z.cash", 443, true)
        val b = LightWalletEndpoint("b.z.cash", 443, true)
        val transaction = created(1)
        val ordinary = created(2)
        val invalid = TransactionSubmitResult.Failure(transaction.txId, false, -26, "bad-txns-no-source-of-funds")

        /** Worded like a refusal for good, so that only its code keeps it from being one. */
        val deadlineRefusal = invalid.copy(code = CODE_SUBMIT_DEADLINE_PASSED)

        fun created(index: Byte) =
            CreatedTransaction(
                txId = FirstClassByteArray(byteArrayOf(index)),
                raw = FirstClassByteArray(byteArrayOf(index, index)),
                expiryHeight = null
            )
    }
}
