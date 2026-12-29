package cash.z.ecc.android.sdk.block.processor

import cash.z.ecc.android.sdk.exception.LightWalletException
import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.internal.SaplingParamFetcher
import cash.z.ecc.android.sdk.internal.TypesafeBackend
import cash.z.ecc.android.sdk.internal.block.CompactBlockDownloader
import cash.z.ecc.android.sdk.internal.model.DbTransactionOverview
import cash.z.ecc.android.sdk.internal.model.EncodedTransaction
import cash.z.ecc.android.sdk.internal.repository.DerivedDataRepository
import cash.z.ecc.android.sdk.internal.transaction.OutboundTransactionManager
import cash.z.ecc.android.sdk.internal.transaction.PendingSubmitPlanStore
import cash.z.ecc.android.sdk.internal.transaction.SubmitDeadlines
import cash.z.ecc.android.sdk.internal.transaction.SubmitPlanExecutor
import cash.z.ecc.android.sdk.internal.transaction.TransactionSubmitPlan
import cash.z.ecc.android.sdk.internal.transaction.TransactionSubmitter
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.model.Zip318Kind
import co.electriccoin.lightwallet.client.ServiceMode
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import kotlin.reflect.full.callSuspend
import kotlin.reflect.full.declaredMemberFunctions
import kotlin.reflect.jvm.isAccessible
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class CompactBlockProcessorTest {
    @Test
    fun should_refresh_preparation_test() {
        assertTrue {
            CompactBlockProcessor.shouldRefreshPreparation(
                lastPreparationTime = CompactBlockProcessor.SYNCHRONIZATION_RESTART_TIMEOUT,
                currentTimeMillis = CompactBlockProcessor.SYNCHRONIZATION_RESTART_TIMEOUT * 2,
                limitTime = CompactBlockProcessor.SYNCHRONIZATION_RESTART_TIMEOUT
            )
        }
    }

    @Test
    fun should_not_refresh_preparation_test() {
        assertFalse {
            CompactBlockProcessor.shouldRefreshPreparation(
                lastPreparationTime = CompactBlockProcessor.SYNCHRONIZATION_RESTART_TIMEOUT,
                currentTimeMillis = CompactBlockProcessor.SYNCHRONIZATION_RESTART_TIMEOUT,
                limitTime = CompactBlockProcessor.SYNCHRONIZATION_RESTART_TIMEOUT
            )
        }
    }

    @Test
    fun continuity_errors_rewind_immediately_until_the_rewind_reaches_the_maximum_reorg_depth() {
        assertEquals(
            CompactBlockProcessor.MAX_REORG_SIZE,
            CompactBlockProcessor.REWIND_DISTANCE * CompactBlockProcessor.MAX_IMMEDIATE_CONTINUITY_REWINDS
        )
        repeat(CompactBlockProcessor.MAX_IMMEDIATE_CONTINUITY_REWINDS) { rewindsSoFar ->
            assertFalse(CompactBlockProcessor.shouldNapBeforeContinuityRewind(rewindsSoFar))
        }
    }

    @Test
    fun continuity_errors_past_the_maximum_reorg_depth_nap_before_each_rewind() {
        assertTrue(
            CompactBlockProcessor.shouldNapBeforeContinuityRewind(
                CompactBlockProcessor.MAX_IMMEDIATE_CONTINUITY_REWINDS
            )
        )
        assertTrue(
            CompactBlockProcessor.shouldNapBeforeContinuityRewind(
                CompactBlockProcessor.MAX_IMMEDIATE_CONTINUITY_REWINDS + 1
            )
        )
    }

    @Test
    fun resubmission_skips_broadcaster_transactions_until_submit_plan_is_registered() {
        runBlocking {
            val pendingPlanTransaction = transactionOverview(1)
            val resubmittableTransaction = transactionOverview(2)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            val resubmittableEncodedTransaction = encodedTransaction(resubmittableTransaction.rawId)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val processor =
                processor(
                    repository = repository,
                    txManager = txManager,
                    pendingSubmitPlanStore = pendingSubmitPlanStore
                )

            pendingSubmitPlanStore.createAndMarkAwaitingSubmitPlan {
                listOf(
                    CreatedTransaction(
                        txId = pendingPlanTransaction.rawId,
                        raw = FirstClassByteArray(byteArrayOf(0x01)),
                        expiryHeight = pendingPlanTransaction.expiryHeight
                    )
                )
            }
            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(
                listOf(pendingPlanTransaction, resubmittableTransaction)
            )
            `when`(repository.findEncodedTransactionByTxId(resubmittableTransaction.rawId)).thenReturn(
                resubmittableEncodedTransaction
            )
            `when`(txManager.submit(resubmittableEncodedTransaction)).thenReturn(
                TransactionSubmitResult.Success(resubmittableTransaction.rawId)
            )

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            verify(repository, never()).findEncodedTransactionByTxId(pendingPlanTransaction.rawId)
            verify(txManager).submit(resubmittableEncodedTransaction)
        }
    }

    @Test
    fun resubmission_uses_registered_submit_plan() {
        runBlocking {
            val transaction = transactionOverview(1)
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            val encodedTransaction = encodedTransaction(transaction.rawId)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val submitter = FakeTransactionSubmitter()
            val processor =
                processor(
                    repository = repository,
                    txManager = txManager,
                    pendingSubmitPlanStore = pendingSubmitPlanStore,
                    submitter = submitter
                )

            pendingSubmitPlanStore.storeSubmitPlan(
                CreatedTransaction(
                    txId = transaction.rawId,
                    raw = FirstClassByteArray(byteArrayOf(0x01)),
                    expiryHeight = transaction.expiryHeight
                ),
                TransactionSubmitPlan(listOf(endpoint))
            )
            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(listOf(transaction))
            `when`(repository.findEncodedTransactionByTxId(transaction.rawId)).thenReturn(encodedTransaction)

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            verify(txManager, never()).submit(encodedTransaction)
            assertTrue(submitter.submissions.contains(Submission(encodedTransaction.txId, endpoint)))
        }
    }

    @Test
    fun resubmission_without_a_plan_skips_a_transaction_requiring_tor_when_tor_is_off() {
        runBlocking {
            val transaction = transactionOverview(1)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val submitter = FakeTransactionSubmitter()
            val processor = processor(repository, txManager, pendingSubmitPlanStore, submitter)
            val proposal = mock(Proposal::class.java)
            `when`(proposal.toByteArray()).thenReturn(byteArrayOf(0x07))
            pendingSubmitPlanStore.migrationMarks.markProposal(proposal, requireTor = true)
            pendingSubmitPlanStore.migrationMarks.markTransactionsOf(proposal, listOf(transaction.rawId))
            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(listOf(transaction))
            `when`(repository.findEncodedTransactionByTxId(transaction.rawId))
                .thenReturn(encodedTransaction(transaction.rawId))

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            verifyNoInteractions(txManager)
            assertTrue(submitter.submissions.isEmpty())
        }
    }

    @Test
    fun resubmission_skips_a_transaction_every_endpoint_rejected() {
        runBlocking {
            val transaction = transactionOverview(1)
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val submitter = FakeTransactionSubmitter()
            val processor = processor(repository, txManager, pendingSubmitPlanStore, submitter)
            val created = CreatedTransaction(transaction.rawId, FirstClassByteArray(byteArrayOf(0x01)), null)

            pendingSubmitPlanStore.addSubmitEndpoint(created, endpoint, tooLarge(transaction.rawId))
            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(listOf(transaction))
            `when`(repository.findEncodedTransactionByTxId(transaction.rawId))
                .thenReturn(encodedTransaction(transaction.rawId))

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            assertTrue(submitter.submissions.isEmpty())
            verify(txManager, never()).submit(encodedTransaction(transaction.rawId))
        }
    }

    /**
     * Characterization: migration transactions keep main's resubmission (every pass until expiry), even when every
     * endpoint refuses them for good.
     */
    @Test
    fun a_unanimously_rejected_migration_tx_is_still_resubmitted_next_pass() {
        runBlocking {
            val transaction = transactionOverview(1)
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val repository = mock(DerivedDataRepository::class.java)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val submitter = FakeTransactionSubmitter { tooLarge(it.txId) }
            val processor =
                processor(repository, mock(OutboundTransactionManager::class.java), pendingSubmitPlanStore, submitter)
            val created = CreatedTransaction(transaction.rawId, FirstClassByteArray(byteArrayOf(0x01)), null)

            pendingSubmitPlanStore.createAndMarkAwaitingSubmitPlan(isMigration = true) { listOf(created) }
            pendingSubmitPlanStore.addSubmitEndpoint(created, endpoint, tooLarge(transaction.rawId))
            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(listOf(transaction))
            `when`(repository.findEncodedTransactionByTxId(transaction.rawId))
                .thenReturn(encodedTransaction(transaction.rawId))

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))
            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            assertEquals(2, submitter.submissions.size)
            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(
                pendingSubmitPlanStore.getSubmitPlan(transaction.rawId)
            )
            assertEquals(emptySet(), pendingSubmitPlanStore.rejectedTransactionIds.first())
        }
    }

    @Test
    fun a_resubmission_every_endpoint_rejects_is_not_retried_again() {
        runBlocking {
            val transaction = transactionOverview(1)
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val repository = mock(DerivedDataRepository::class.java)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val submitter = FakeTransactionSubmitter { tooLarge(it.txId) }
            val processor =
                processor(repository, mock(OutboundTransactionManager::class.java), pendingSubmitPlanStore, submitter)

            pendingSubmitPlanStore.storeSubmitPlan(
                CreatedTransaction(transaction.rawId, FirstClassByteArray(byteArrayOf(0x01)), null),
                TransactionSubmitPlan(listOf(endpoint))
            )
            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(listOf(transaction))
            `when`(repository.findEncodedTransactionByTxId(transaction.rawId))
                .thenReturn(encodedTransaction(transaction.rawId))

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))
            val attempts = submitter.submissions.size
            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            assertTrue(attempts > 0)
            assertEquals(attempts, submitter.submissions.size)
            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Rejected>(
                pendingSubmitPlanStore.getSubmitPlan(transaction.rawId)
            )
        }
    }

    @Test
    fun resubmission_does_not_prune_plan_created_after_candidate_list_lookup() {
        runBlocking {
            val createdTransaction = transactionOverview(1)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val processor =
                processor(
                    repository = repository,
                    txManager = txManager,
                    pendingSubmitPlanStore = pendingSubmitPlanStore
                )
            val createCompleted = CompletableDeferred<Unit>()
            val testScope = this
            lateinit var createJob: Job

            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenAnswer {
                createJob =
                    testScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        pendingSubmitPlanStore.createAndMarkAwaitingSubmitPlan {
                            listOf(
                                CreatedTransaction(
                                    txId = createdTransaction.rawId,
                                    raw = FirstClassByteArray(byteArrayOf(0x01)),
                                    expiryHeight = createdTransaction.expiryHeight
                                )
                            )
                        }
                        createCompleted.complete(Unit)
                    }

                assertFalse(createCompleted.isCompleted)
                emptyList<DbTransactionOverview>()
            }

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))
            createJob.join()

            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.AwaitingPlan,
                pendingSubmitPlanStore.getSubmitPlan(createdTransaction.rawId)
            )
        }
    }

    @Test
    fun resubmission_pruning_keeps_view_invisible_unexpired_wallet_store_transaction() {
        runBlocking {
            val transaction = transactionOverview(1)
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val processor =
                processor(
                    repository = repository,
                    txManager = txManager,
                    pendingSubmitPlanStore = pendingSubmitPlanStore
                )

            pendingSubmitPlanStore.storeSubmitPlan(
                CreatedTransaction(
                    txId = transaction.rawId,
                    raw = FirstClassByteArray(byteArrayOf(0x01)),
                    expiryHeight = transaction.expiryHeight
                ),
                TransactionSubmitPlan(listOf(endpoint))
            )
            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(emptyList())
            `when`(repository.findEncodedTransactionByTxId(transaction.rawId)).thenReturn(
                encodedTransaction(transaction.rawId, expiryHeight = BlockHeight(1000))
            )

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.Ready(TransactionSubmitPlan(listOf(endpoint))),
                pendingSubmitPlanStore.getSubmitPlan(transaction.rawId)
            )
            verifyNoInteractions(txManager)
        }
    }

    @Test
    fun resubmission_pruning_removes_view_invisible_expired_wallet_store_transaction() {
        runBlocking {
            val transaction = transactionOverview(1)
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val processor =
                processor(
                    repository = repository,
                    txManager = txManager,
                    pendingSubmitPlanStore = pendingSubmitPlanStore
                )

            pendingSubmitPlanStore.storeSubmitPlan(
                CreatedTransaction(
                    txId = transaction.rawId,
                    raw = FirstClassByteArray(byteArrayOf(0x01)),
                    expiryHeight = transaction.expiryHeight
                ),
                TransactionSubmitPlan(listOf(endpoint))
            )
            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(emptyList())
            `when`(repository.findEncodedTransactionByTxId(transaction.rawId)).thenReturn(
                encodedTransaction(transaction.rawId, expiryHeight = BlockHeight(50))
            )

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            assertNull(pendingSubmitPlanStore.getSubmitPlan(transaction.rawId))
        }
    }

    /** With no plan, with a plan no endpoint accepted, and with one an endpoint accepted. */
    @Test
    fun resubmission_never_sends_a_transaction_past_its_submit_deadline_and_keeps_its_deadline() {
        runBlocking {
            val (awaiting, planned, accepted) = listOf(1, 2, 3).map(::transactionOverview)
            val ordinary = transactionOverview(4)
            val transactions = listOf(awaiting, planned, accepted, ordinary)
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            var clock = DEADLINE - 1.hours
            val store = PendingSubmitPlanStore(submitDeadlines = SubmitDeadlines(null, "") { clock })
            val submitter = FakeTransactionSubmitter()
            val processor = processor(repository, txManager, store, submitter)
            store.createAndMarkAwaitingSubmitPlan(submitDeadline = DEADLINE) {
                listOf(awaiting, planned, accepted).map { created(it) }
            }
            store.addSubmitEndpoint(created(planned), endpoint, null)
            store.addSubmitEndpoint(created(accepted), endpoint, TransactionSubmitResult.Success(accepted.rawId))
            store.addSubmitEndpoint(created(ordinary), endpoint, null)
            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(transactions)
            transactions.forEach {
                `when`(repository.findEncodedTransactionByTxId(it.rawId)).thenReturn(encodedTransaction(it.rawId))
            }

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))
            assertEquals(listOf(planned, accepted, ordinary).map { it.rawId }, submitter.submissions.map { it.txId })
            submitter.submissions.clear()
            clock = DEADLINE - 5.minutes
            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            assertEquals(listOf(ordinary.rawId), submitter.submissions.map { it.txId })
            verifyNoInteractions(txManager)
            assertTrue(transactions.dropLast(1).all { store.submitDeadlines.deadlineOf(it.rawId) != null })
        }
    }

    @Test
    fun a_resubmission_that_reaches_its_submit_deadline_is_not_an_error() {
        runBlocking {
            val transaction = transactionOverview(1)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            val processor = processor(repository, txManager, PendingSubmitPlanStore())
            val encoded = encodedTransaction(transaction.rawId)
            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(listOf(transaction))
            `when`(repository.findEncodedTransactionByTxId(transaction.rawId)).thenReturn(encoded)
            `when`(txManager.submit(encoded)).thenReturn(
                TransactionSubmitResult.Failure(
                    transaction.rawId,
                    false,
                    TransactionSubmitResult.Failure.CODE_SUBMIT_DEADLINE_PASSED,
                    "too late"
                )
            )

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            verify(txManager).submit(encoded)
        }
    }

    @Test
    fun resubmission_pruning_keeps_plan_when_wallet_store_read_fails() {
        runBlocking {
            val transaction = transactionOverview(1)
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val processor =
                processor(
                    repository = repository,
                    txManager = txManager,
                    pendingSubmitPlanStore = pendingSubmitPlanStore
                )

            pendingSubmitPlanStore.storeSubmitPlan(
                CreatedTransaction(
                    txId = transaction.rawId,
                    raw = FirstClassByteArray(byteArrayOf(0x01)),
                    expiryHeight = transaction.expiryHeight
                ),
                TransactionSubmitPlan(listOf(endpoint))
            )
            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(emptyList())
            `when`(repository.findEncodedTransactionByTxId(transaction.rawId)).thenThrow(
                RuntimeException("wallet store unavailable")
            )

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.Ready(TransactionSubmitPlan(listOf(endpoint))),
                pendingSubmitPlanStore.getSubmitPlan(transaction.rawId)
            )
        }
    }

    @Test
    fun resubmission_pruning_removes_plan_for_transaction_absent_from_wallet_store() {
        runBlocking {
            val transaction = transactionOverview(1)
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val processor =
                processor(
                    repository = repository,
                    txManager = txManager,
                    pendingSubmitPlanStore = pendingSubmitPlanStore
                )

            pendingSubmitPlanStore.storeSubmitPlan(
                CreatedTransaction(
                    txId = transaction.rawId,
                    raw = FirstClassByteArray(byteArrayOf(0x01)),
                    expiryHeight = transaction.expiryHeight
                ),
                TransactionSubmitPlan(listOf(endpoint))
            )
            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(emptyList())
            `when`(repository.findEncodedTransactionByTxId(transaction.rawId)).thenReturn(null)

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            assertNull(pendingSubmitPlanStore.getSubmitPlan(transaction.rawId))
        }
    }

    @Test
    fun resubmission_pruning_keeps_plan_when_expiry_is_disabled() {
        runBlocking {
            val transaction = transactionOverview(1)
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val processor =
                processor(
                    repository = repository,
                    txManager = txManager,
                    pendingSubmitPlanStore = pendingSubmitPlanStore
                )

            pendingSubmitPlanStore.storeSubmitPlan(
                CreatedTransaction(
                    txId = transaction.rawId,
                    raw = FirstClassByteArray(byteArrayOf(0x01)),
                    expiryHeight = transaction.expiryHeight
                ),
                TransactionSubmitPlan(listOf(endpoint))
            )
            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(emptyList())
            `when`(repository.findEncodedTransactionByTxId(transaction.rawId)).thenReturn(
                encodedTransaction(transaction.rawId, expiryHeight = null)
            )

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.Ready(TransactionSubmitPlan(listOf(endpoint))),
                pendingSubmitPlanStore.getSubmitPlan(transaction.rawId)
            )
        }
    }

    @Test
    fun resubmission_skips_transaction_whose_bytes_cannot_be_read() {
        runBlocking {
            val unreadableTransaction = transactionOverview(1)
            val resubmittableTransaction = transactionOverview(2)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            val resubmittableEncodedTransaction = encodedTransaction(resubmittableTransaction.rawId)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val processor =
                processor(
                    repository = repository,
                    txManager = txManager,
                    pendingSubmitPlanStore = pendingSubmitPlanStore
                )

            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(
                listOf(unreadableTransaction, resubmittableTransaction)
            )
            `when`(repository.findEncodedTransactionByTxId(unreadableTransaction.rawId)).thenReturn(null)
            `when`(repository.findEncodedTransactionByTxId(resubmittableTransaction.rawId)).thenReturn(
                resubmittableEncodedTransaction
            )
            `when`(txManager.submit(resubmittableEncodedTransaction)).thenReturn(
                TransactionSubmitResult.Success(resubmittableTransaction.rawId)
            )

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            verify(txManager).submit(resubmittableEncodedTransaction)
        }
    }

    @Test
    fun resubmission_skips_transaction_when_wallet_store_read_throws() {
        runBlocking {
            val unreadableTransaction = transactionOverview(1)
            val resubmittableTransaction = transactionOverview(2)
            val repository = mock(DerivedDataRepository::class.java)
            val txManager = mock(OutboundTransactionManager::class.java)
            val resubmittableEncodedTransaction = encodedTransaction(resubmittableTransaction.rawId)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val processor =
                processor(
                    repository = repository,
                    txManager = txManager,
                    pendingSubmitPlanStore = pendingSubmitPlanStore
                )

            `when`(repository.findUnminedTransactionsWithinExpiry(BlockHeight(100))).thenReturn(
                listOf(unreadableTransaction, resubmittableTransaction)
            )
            `when`(repository.findEncodedTransactionByTxId(unreadableTransaction.rawId)).thenThrow(
                RuntimeException("wallet store unavailable")
            )
            `when`(repository.findEncodedTransactionByTxId(resubmittableTransaction.rawId)).thenReturn(
                resubmittableEncodedTransaction
            )
            `when`(txManager.submit(resubmittableEncodedTransaction)).thenReturn(
                TransactionSubmitResult.Success(resubmittableTransaction.rawId)
            )

            processor.resubmitUnminedTransactionsForTest(BlockHeight(100))

            verify(txManager).submit(resubmittableEncodedTransaction)
        }
    }

    /**
     * A card wallet tolerates failing to reach the server while it verifies its setup: it reports itself
     * disconnected and lets the processor keep retrying, instead of raising a critical error at once.
     */
    @Test
    fun a_tolerated_setup_disconnection_reports_disconnected_instead_of_failing() {
        runBlocking {
            val processor = processorThatCannotReachTheServer()
            processor.isSetupDisconnectionTolerated = true

            processor.verifySetup()

            assertEquals(CompactBlockProcessor.State.Disconnected, processor.state.value)
        }
    }

    /** Without the tolerance, the same failure still escapes [CompactBlockProcessor.verifySetup] as before. */
    @Test
    fun an_untolerated_setup_disconnection_still_fails_the_setup() {
        runBlocking {
            val processor = processorThatCannotReachTheServer()

            assertFails { processor.verifySetup() }
            assertEquals(CompactBlockProcessor.State.Initializing, processor.state.value)
        }
    }

    private suspend fun processorThatCannotReachTheServer(): CompactBlockProcessor {
        val backend = mock(TypesafeBackend::class.java)
        `when`(backend.network).thenReturn(ZcashNetwork.Testnet)
        `when`(backend.getAccounts()).thenReturn(listOf(AccountFixture.new()))
        val downloader = mock(CompactBlockDownloader::class.java)
        `when`(downloader.getServerInfo(ServiceMode.Direct)).thenThrow(
            LightWalletException.GetServerInfoException(code = -1, description = "unavailable", cause = Exception())
        )
        return CompactBlockProcessor(
            backend = backend,
            downloader = downloader,
            minimumHeight = ZcashNetwork.Testnet.saplingActivationHeight,
            repository = mock(DerivedDataRepository::class.java),
            txManager = mock(OutboundTransactionManager::class.java),
            sdkFlags = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false),
            saplingParamFetcher = mock(SaplingParamFetcher::class.java),
            pendingSubmitPlanStore = PendingSubmitPlanStore(),
            submitPlanExecutor = SubmitPlanExecutor(FakeTransactionSubmitter())
        )
    }

    private suspend fun CompactBlockProcessor.resubmitUnminedTransactionsForTest(blockHeight: BlockHeight) {
        val function =
            CompactBlockProcessor::class
                .declaredMemberFunctions
                .single { it.name == "resubmitUnminedTransactions" }

        function.isAccessible = true
        function.callSuspend(this, blockHeight)
    }

    private fun processor(
        repository: DerivedDataRepository,
        txManager: OutboundTransactionManager,
        pendingSubmitPlanStore: PendingSubmitPlanStore,
        submitter: TransactionSubmitter = FakeTransactionSubmitter()
    ): CompactBlockProcessor {
        val backend = mock(TypesafeBackend::class.java)
        `when`(backend.network).thenReturn(ZcashNetwork.Testnet)

        return CompactBlockProcessor(
            backend = backend,
            downloader = mock(CompactBlockDownloader::class.java),
            minimumHeight = ZcashNetwork.Testnet.saplingActivationHeight,
            repository = repository,
            txManager = txManager,
            sdkFlags = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false),
            saplingParamFetcher = mock(SaplingParamFetcher::class.java),
            pendingSubmitPlanStore = pendingSubmitPlanStore,
            submitPlanExecutor = SubmitPlanExecutor(submitter, pendingSubmitPlanStore)
        )
    }

    private class FakeTransactionSubmitter(
        private val result: (CreatedTransaction) -> TransactionSubmitResult = {
            TransactionSubmitResult.Success(it.txId)
        }
    ) : TransactionSubmitter {
        val submissions = mutableListOf<Submission>()

        override suspend fun submit(
            transaction: CreatedTransaction,
            endpoint: LightWalletEndpoint
        ): TransactionSubmitResult {
            submissions += Submission(transaction.txId, endpoint)
            return result(transaction)
        }
    }

    private data class Submission(
        val txId: FirstClassByteArray,
        val endpoint: LightWalletEndpoint
    )

    companion object {
        private val DEADLINE = Instant.parse("2026-12-28T10:00:00Z")

        private fun created(transaction: DbTransactionOverview) =
            CreatedTransaction(transaction.rawId, FirstClassByteArray(byteArrayOf(0x01)), transaction.expiryHeight)

        private fun tooLarge(txId: FirstClassByteArray) =
            TransactionSubmitResult.Failure(
                txId = txId,
                grpcError = false,
                code = -25,
                description = "exceeding the configured mempool maximum"
            )

        private fun transactionOverview(index: Int) =
            DbTransactionOverview(
                rawId = FirstClassByteArray(byteArrayOf(index.toByte())),
                minedHeight = null,
                expiryHeight = BlockHeight(1000),
                index = null,
                raw = FirstClassByteArray(byteArrayOf(index.toByte(), index.toByte())),
                isSentTransaction = true,
                netValue = Zatoshi(0),
                totalSpent = Zatoshi(0),
                totalReceived = Zatoshi(0),
                feePaid = null,
                isChange = false,
                receivedNoteCount = 0,
                sentNoteCount = 1,
                memoCount = 0,
                blockTimeEpochSeconds = null,
                isShielding = false,
                isExpiredUnmined = false,
                spentNoteCount = 1,
                poolCrossingValue = null,
                isTrusted = false,
                zip318Kind = Zip318Kind.NOT_CLASSIFIED
            )

        private fun encodedTransaction(
            txId: FirstClassByteArray,
            expiryHeight: BlockHeight? = BlockHeight(1000)
        ) = EncodedTransaction(
            txId = txId,
            raw = FirstClassByteArray(byteArrayOf(0x01, 0x02)),
            expiryHeight = expiryHeight
        )
    }
}
