package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.Broadcaster
import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.internal.model.EncodedTransaction
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.MemoContent
import cash.z.ecc.android.sdk.model.OvkPolicy
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.RecipientAddress
import cash.z.ecc.android.sdk.model.SubmitRejection
import cash.z.ecc.android.sdk.model.TransactionId
import cash.z.ecc.android.sdk.model.TransactionSizeBound
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

@Suppress("LargeClass")
class SdkBroadcasterTest {
    @Test
    fun create_proposed_transactions_does_not_submit() =
        runBlocking {
            val encodedTransaction = encodedTransaction(1)
            val txManager = FakeOutboundTransactionManager(proposedTransactions = listOf(encodedTransaction))
            val submitter = FakeTransactionSubmitter()
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val broadcaster = SdkBroadcaster(txManager, submitter, pendingSubmitPlanStore)

            val result = broadcaster.createProposedTransactions(fakeProposal(), fakeAccount(), fakeSeed())

            assertEquals(listOf(encodedTransaction.toCreatedTransactionForTest()), result)
            assertEquals(1, txManager.proposedTransactionCreateCount)
            assertTrue(submitter.submissions.isEmpty())
            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.AwaitingPlan,
                pendingSubmitPlanStore.getSubmitPlan(encodedTransaction.txId)
            )
        }

    @Test
    fun created_transactions_inherit_the_tor_requirement_of_their_proposal() =
        runBlocking {
            val encodedTransaction = encodedTransaction(1)
            val txManager = FakeOutboundTransactionManager(proposedTransactions = listOf(encodedTransaction))
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val broadcaster = SdkBroadcaster(txManager, FakeTransactionSubmitter(), pendingSubmitPlanStore)
            pendingSubmitPlanStore.migrationMarks.markProposal(fakeProposal(), requireTor = true)

            broadcaster.createProposedTransactions(fakeProposal(), fakeAccount(), fakeSeed())

            assertTrue(pendingSubmitPlanStore.migrationMarks.requiresTor(encodedTransaction.txId))
        }

    @Test
    fun create_proposed_transactions_forwards_the_ovk_policy() =
        runBlocking {
            val txManager = FakeOutboundTransactionManager(proposedTransactions = listOf(encodedTransaction(2)))
            val broadcaster = SdkBroadcaster(txManager, FakeTransactionSubmitter(), PendingSubmitPlanStore())

            broadcaster.createProposedTransactions(fakeProposal(), fakeAccount(), fakeSeed())
            broadcaster.createProposedTransactions(fakeProposal(), fakeAccount(), fakeSeed(), OvkPolicy.Discard)
            broadcaster
                .createAndSubmitProposedTransactions(
                    proposal = fakeProposal(),
                    account = fakeAccount(),
                    seed = fakeSeed(),
                    endpoint = LightWalletEndpoint("localhost", 9067, false),
                    ovkPolicy = OvkPolicy.Discard
                ).toList()

            assertEquals(listOf(OvkPolicy.Sender, OvkPolicy.Discard, OvkPolicy.Discard), txManager.ovkPolicies)
        }

    @Test
    fun create_and_submit_forwards_the_size_bound() =
        runBlocking {
            val txManager = FakeOutboundTransactionManager(proposedTransactions = listOf(encodedTransaction(2)))
            val broadcaster = SdkBroadcaster(txManager, FakeTransactionSubmitter(), PendingSubmitPlanStore())
            val bound = TransactionSizeBound(maxShieldedActions = 75)

            broadcaster.createProposedTransactions(fakeProposal(), fakeAccount(), fakeSeed())
            broadcaster.createProposedTransactions(fakeProposal(), fakeAccount(), fakeSeed(), sizeBound = bound)
            broadcaster
                .createAndSubmitProposedTransactions(
                    proposal = fakeProposal(),
                    account = fakeAccount(),
                    seed = fakeSeed(),
                    endpoint = LightWalletEndpoint("localhost", 9067, false),
                    sizeBound = bound
                ).toList()

            assertEquals(listOf(TransactionSizeBound.CONSENSUS, bound, bound), txManager.sizeBounds)
        }

    @Test
    fun a_submission_its_endpoint_refuses_for_good_is_rejected() =
        runBlocking {
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val submitter =
                FakeTransactionSubmitter(resultFactory = {
                    TransactionSubmitResult.Failure(it.txId, false, -26, "16: bad-txns-vout-negative")
                })
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val broadcaster = SdkBroadcaster(FakeOutboundTransactionManager(), submitter, pendingSubmitPlanStore)
            val transaction = encodedTransaction(2).toCreatedTransactionForTest()

            broadcaster.submit(transaction, endpoint)

            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.Rejected(-26, "16: bad-txns-vout-negative"),
                pendingSubmitPlanStore.getSubmitPlan(transaction.txId)
            )
        }

    /**
     * Apps submit one created transaction to every endpoint concurrently, through [SdkBroadcaster.submit], and stop
     * waiting at a deadline. One endpoint's explicit refusal must not reject a transaction another endpoint, still
     * submitting, may accept: it stays pending, and the late acceptance wins.
     */
    @Test
    fun a_refusal_then_a_late_acceptance_after_the_deadline_ends_accepted_and_resubmission_continues() =
        runBlocking<Unit> {
            val acceptLate = CompletableDeferred<Unit>()
            val (broadcaster, store, transaction) =
                multiEndpointBroadcaster(
                    mapOf(
                        REFUSING to { tx -> tooLarge(tx) },
                        LATE to { tx ->
                            acceptLate.await()
                            TransactionSubmitResult.Success(tx.txId)
                        }
                    )
                )
            val late = launch(start = CoroutineStart.UNDISPATCHED) { broadcaster.submit(transaction, LATE) }

            assertEquals(tooLarge(transaction), broadcaster.submit(transaction, REFUSING))
            // The app's deadline passes with the late endpoint still submitting.
            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(store.getSubmitPlan(transaction.txId))
            assertEquals(emptyMap(), store.rejectedTransactions.first())

            acceptLate.complete(Unit)
            late.join()

            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.Ready(TransactionSubmitPlan(listOf(REFUSING, LATE))),
                store.getSubmitPlan(transaction.txId)
            )
            assertEquals(emptyMap(), store.rejectedTransactions.first())
        }

    @Test
    fun a_refusal_while_another_endpoint_never_answers_stays_pending() =
        runBlocking<Unit> {
            val never = CompletableDeferred<TransactionSubmitResult>()
            val (broadcaster, store, transaction) =
                multiEndpointBroadcaster(mapOf(REFUSING to { tx -> tooLarge(tx) }, LATE to { never.await() }))
            val late = launch(start = CoroutineStart.UNDISPATCHED) { broadcaster.submit(transaction, LATE) }

            broadcaster.submit(transaction, REFUSING)
            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(store.getSubmitPlan(transaction.txId))

            // The deadline cancels the late submission, whose request may already have been sent.
            late.cancelAndJoin()

            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.Ready(TransactionSubmitPlan(listOf(REFUSING, LATE))),
                store.getSubmitPlan(transaction.txId)
            )
            assertEquals(emptyMap(), store.rejectedTransactions.first())
        }

    @Test
    fun a_refusal_then_a_transient_failure_stays_pending() =
        runBlocking<Unit> {
            val answerLate = CompletableDeferred<Unit>()
            val (broadcaster, store, transaction) =
                multiEndpointBroadcaster(
                    mapOf(
                        REFUSING to { tx -> tooLarge(tx) },
                        LATE to { tx ->
                            answerLate.await()
                            mempoolFull(tx)
                        }
                    )
                )
            val late = launch(start = CoroutineStart.UNDISPATCHED) { broadcaster.submit(transaction, LATE) }
            broadcaster.submit(transaction, REFUSING)
            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(store.getSubmitPlan(transaction.txId))

            answerLate.complete(Unit)
            late.join()

            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(store.getSubmitPlan(transaction.txId))
            assertEquals(emptyMap(), store.rejectedTransactions.first())
        }

    @Test
    fun a_transient_failure_then_a_refusal_stays_pending() =
        runBlocking<Unit> {
            val refuseLate = CompletableDeferred<Unit>()
            val (broadcaster, store, transaction) =
                multiEndpointBroadcaster(
                    mapOf(
                        TRANSIENT to { tx -> mempoolFull(tx) },
                        LATE to { tx ->
                            refuseLate.await()
                            tooLarge(tx)
                        }
                    )
                )
            val late = launch(start = CoroutineStart.UNDISPATCHED) { broadcaster.submit(transaction, LATE) }
            broadcaster.submit(transaction, TRANSIENT)
            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(store.getSubmitPlan(transaction.txId))

            refuseLate.complete(Unit)
            late.join()

            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(store.getSubmitPlan(transaction.txId))
            assertEquals(emptyMap(), store.rejectedTransactions.first())
        }

    @Test
    fun only_transient_failures_stay_pending() =
        runBlocking<Unit> {
            val (broadcaster, store, transaction) =
                multiEndpointBroadcaster(
                    mapOf(
                        TRANSIENT to { tx -> mempoolFull(tx) },
                        LATE to { tx -> TransactionSubmitResult.Failure(tx.txId, true, 14, "unavailable") }
                    )
                )

            listOf(TRANSIENT, LATE)
                .map { endpoint -> async { broadcaster.submit(transaction, endpoint) } }
                .forEach { it.await() }

            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(store.getSubmitPlan(transaction.txId))
            assertEquals(emptyMap(), store.rejectedTransactions.first())
        }

    @Test
    fun a_migration_refused_while_another_endpoint_never_answers_is_resubmitted_as_before() =
        runBlocking<Unit> {
            val never = CompletableDeferred<TransactionSubmitResult>()
            val (broadcaster, store, transaction) =
                multiEndpointBroadcaster(
                    mapOf(REFUSING to { tx -> tooLarge(tx) }, LATE to { never.await() }),
                    isMigration = true
                )
            val late = launch(start = CoroutineStart.UNDISPATCHED) { broadcaster.submit(transaction, LATE) }
            broadcaster.submit(transaction, REFUSING)
            late.cancelAndJoin()
            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(store.getSubmitPlan(transaction.txId))

            // Every endpoint has now refused it for good: a migration is still resubmitted until it expires.
            never.complete(tooLarge(transaction))
            broadcaster.submit(transaction, LATE)
            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(store.getSubmitPlan(transaction.txId))
            assertEquals(emptyMap(), store.rejectedTransactions.first())
        }

    @Test
    fun submit_returns_the_sdks_verdict_not_the_endpoints_raw_refusal() =
        runBlocking<Unit> {
            val accept = CompletableDeferred<Unit>()
            val (broadcaster, store, transaction) =
                multiEndpointBroadcaster(
                    mapOf(
                        REFUSING to { tx -> tooLarge(tx) },
                        LATE to { tx ->
                            accept.await()
                            TransactionSubmitResult.Success(tx.txId)
                        }
                    )
                )
            val late = async(start = CoroutineStart.UNDISPATCHED) { broadcaster.submit(transaction, LATE) }

            // Refused for good while another endpoint has not answered: pending, so no rejection.
            val refused = broadcaster.submit(transaction, REFUSING)
            assertIs<TransactionSubmitResult.Failure>(refused)
            assertNull(refused.rejection)

            accept.complete(Unit)
            assertIs<TransactionSubmitResult.Success>(late.await())

            // Another endpoint accepted it: a later refusal is returned as the acceptance it is.
            assertIs<TransactionSubmitResult.Success>(broadcaster.submit(transaction, REFUSING))
            assertEquals(emptyMap(), store.rejectedTransactions.first())
        }

    @Test
    fun submit_carries_the_rejection_the_sdk_recorded() =
        runBlocking<Unit> {
            val (broadcaster, store, transaction) = multiEndpointBroadcaster(mapOf(REFUSING to { tx -> tooLarge(tx) }))

            val refused = broadcaster.submit(transaction, REFUSING)

            assertIs<TransactionSubmitResult.Failure>(refused)
            assertEquals(SubmitRejection.TOO_LARGE, refused.rejection)
            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Rejected>(store.getSubmitPlan(transaction.txId))
        }

    @Test
    fun a_transport_failure_is_returned_without_a_rejection() =
        runBlocking<Unit> {
            val (broadcaster, _, transaction) =
                multiEndpointBroadcaster(
                    mapOf(LATE to { tx -> TransactionSubmitResult.Failure(tx.txId, true, 4, "DEADLINE_EXCEEDED") })
                )

            val result = broadcaster.submit(transaction, LATE)

            assertIs<TransactionSubmitResult.Failure>(result)
            assertNull(result.rejection)
        }

    private suspend fun multiEndpointBroadcaster(
        answers: Map<LightWalletEndpoint, suspend (CreatedTransaction) -> TransactionSubmitResult>,
        isMigration: Boolean = false
    ): Triple<SdkBroadcaster, PendingSubmitPlanStore, CreatedTransaction> {
        val store = PendingSubmitPlanStore()
        val submitter =
            object : TransactionSubmitter {
                override suspend fun submit(
                    transaction: CreatedTransaction,
                    endpoint: LightWalletEndpoint
                ) = answers.getValue(endpoint)(transaction)
            }
        val txManager = FakeOutboundTransactionManager(proposedTransactions = listOf(encodedTransaction(3)))
        val broadcaster = SdkBroadcaster(txManager, submitter, store)
        val proposal = fakeProposal().also { `when`(it.toByteArray()).thenReturn(byteArrayOf(7)) }
        if (isMigration) store.migrationMarks.markProposal(proposal)
        val transaction = broadcaster.createProposedTransactions(proposal, fakeAccount(), fakeSeed()).single()
        return Triple(broadcaster, store, transaction)
    }

    @Test
    fun a_migration_created_through_the_broadcaster_is_never_rejected() =
        runBlocking<Unit> {
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val submitter =
                FakeTransactionSubmitter(resultFactory = {
                    TransactionSubmitResult.Failure(it.txId, false, -26, "16: bad-txns-no-source-of-funds")
                })
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val txManager = FakeOutboundTransactionManager(proposedTransactions = listOf(encodedTransaction(4)))
            val broadcaster = SdkBroadcaster(txManager, submitter, pendingSubmitPlanStore)
            val migration = fakeProposal().also { `when`(it.toByteArray()).thenReturn(byteArrayOf(4)) }
            pendingSubmitPlanStore.migrationMarks.markProposal(migration)
            // Creating the migration's PCZT marked its transaction by id (see MigrationTransactionMarks.markPcztOf).
            pendingSubmitPlanStore.migrationMarks.markTransactions(listOf(encodedTransaction(99).txId))
            val sweep = broadcaster.createProposedTransactions(migration, fakeAccount(), fakeSeed()).single()
            val signedSweep =
                broadcaster
                    .createTransactionFromPczt(
                        Pczt(byteArrayOf(1)),
                        Pczt(byteArrayOf(2))
                    ).single()

            broadcaster.submit(sweep, endpoint)
            broadcaster.submit(signedSweep, endpoint)

            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(pendingSubmitPlanStore.getSubmitPlan(sweep.txId))
            assertIs<PendingSubmitPlanStore.StoredSubmitPlan.Ready>(
                pendingSubmitPlanStore.getSubmitPlan(signedSweep.txId)
            )
            assertEquals(emptySet(), pendingSubmitPlanStore.rejectedTransactionIds.first())
        }

    @Test
    fun create_proposed_transactions_registers_pending_plan_before_resubmission_reads_store() =
        runBlocking {
            val encodedTransaction = encodedTransaction(9)
            val createStarted = CompletableDeferred<Unit>()
            val allowCreateToFinish = CompletableDeferred<Unit>()
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val txManager =
                FakeOutboundTransactionManager(
                    proposedTransactions = listOf(encodedTransaction),
                    beforeReturningProposedTransactions = {
                        createStarted.complete(Unit)
                        allowCreateToFinish.await()
                    }
                )
            val broadcaster = SdkBroadcaster(txManager, FakeTransactionSubmitter(), pendingSubmitPlanStore)
            val createJob =
                async(start = CoroutineStart.UNDISPATCHED) {
                    broadcaster.createProposedTransactions(fakeProposal(), fakeAccount(), fakeSeed())
                }

            createStarted.await()

            val retainCompleted = CompletableDeferred<Unit>()
            val retainJob =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    pendingSubmitPlanStore.loadTransactionsAndRetainSubmitPlans(
                        loadTransactions = { listOf(encodedTransaction.txId) },
                        transactionId = { it }
                    )
                    retainCompleted.complete(Unit)
                }

            assertFalse(retainCompleted.isCompleted)

            allowCreateToFinish.complete(Unit)

            assertEquals(listOf(encodedTransaction.toCreatedTransactionForTest()), createJob.await())
            retainCompleted.await()
            retainJob.join()
            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.AwaitingPlan,
                pendingSubmitPlanStore.getSubmitPlan(encodedTransaction.txId)
            )
        }

    @Test
    fun submit_targets_requested_endpoint() =
        runBlocking {
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val submitter = FakeTransactionSubmitter()
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val broadcaster = SdkBroadcaster(FakeOutboundTransactionManager(), submitter, pendingSubmitPlanStore)
            val transaction = encodedTransaction(2).toCreatedTransactionForTest()

            val result = broadcaster.submit(transaction, endpoint)

            assertEquals(TransactionSubmitResult.Success(transaction.txId), result)
            assertEquals(listOf(Submission(transaction, endpoint)), submitter.submissions)
            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.Ready(TransactionSubmitPlan(listOf(endpoint))),
                pendingSubmitPlanStore.getSubmitPlan(transaction.txId)
            )
        }

    @Test
    fun create_transaction_from_pczt_does_not_submit() =
        runBlocking {
            val encodedTransaction = encodedTransaction(3)
            val txManager = FakeOutboundTransactionManager(pcztTransaction = encodedTransaction)
            val submitter = FakeTransactionSubmitter()
            val broadcaster = SdkBroadcaster(txManager, submitter, PendingSubmitPlanStore())

            val result = broadcaster.createTransactionFromPczt(Pczt(byteArrayOf(1)), Pczt(byteArrayOf(2)))

            assertEquals(listOf(encodedTransaction.toCreatedTransactionForTest()), result)
            assertEquals(1, txManager.pcztCreateCount)
            assertTrue(submitter.submissions.isEmpty())
        }

    @Test
    fun legacy_proposed_transactions_submit_once_to_current_endpoint() =
        runBlocking {
            val endpoint = LightWalletEndpoint("current.z.cash", 443, true)
            val transaction = encodedTransaction(4).toCreatedTransactionForTest()
            val broadcaster = FakeBroadcaster(createdTransactions = listOf(transaction))

            val result =
                broadcaster
                    .createAndSubmitProposedTransactions(fakeProposal(), fakeAccount(), fakeSeed(), endpoint)
                    .toList()

            assertEquals(listOf(TransactionSubmitResult.Success(transaction.txId)), result)
            assertEquals(1, broadcaster.proposedTransactionCreateCount)
            assertEquals(listOf(Submission(transaction, endpoint)), broadcaster.submissions)
        }

    @Test
    fun sdk_legacy_proposed_transactions_register_submit_plan_with_endpoint() =
        runBlocking {
            val endpoint = LightWalletEndpoint("current.z.cash", 443, true)
            val encodedTransaction = encodedTransaction(8)
            val txManager = FakeOutboundTransactionManager(proposedTransactions = listOf(encodedTransaction))
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val broadcaster = SdkBroadcaster(txManager, FakeTransactionSubmitter(), pendingSubmitPlanStore)

            val result =
                broadcaster
                    .createAndSubmitProposedTransactions(fakeProposal(), fakeAccount(), fakeSeed(), endpoint)
                    .toList()

            assertEquals(listOf(TransactionSubmitResult.Success(encodedTransaction.txId)), result)
            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.Ready(TransactionSubmitPlan(listOf(endpoint))),
                pendingSubmitPlanStore.getSubmitPlan(encodedTransaction.txId)
            )
        }

    @Test
    fun sdk_legacy_pczt_transactions_register_submit_plan_with_endpoint() =
        runBlocking {
            val endpoint = LightWalletEndpoint("current.z.cash", 443, true)
            val encodedTransaction = encodedTransaction(10)
            val txManager = FakeOutboundTransactionManager(pcztTransaction = encodedTransaction)
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val broadcaster = SdkBroadcaster(txManager, FakeTransactionSubmitter(), pendingSubmitPlanStore)

            val result =
                broadcaster
                    .createAndSubmitTransactionFromPczt(
                        Pczt(byteArrayOf(1)),
                        Pczt(byteArrayOf(2)),
                        endpoint
                    ).toList()

            assertEquals(listOf(TransactionSubmitResult.Success(encodedTransaction.txId)), result)
            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.Ready(TransactionSubmitPlan(listOf(endpoint))),
                pendingSubmitPlanStore.getSubmitPlan(encodedTransaction.txId)
            )
        }

    @Test
    fun sdk_legacy_proposed_transactions_block_retain_while_create_in_progress() =
        runBlocking {
            val endpoint = LightWalletEndpoint("current.z.cash", 443, true)
            val encodedTransaction = encodedTransaction(11)
            val createStarted = CompletableDeferred<Unit>()
            val allowCreateToFinish = CompletableDeferred<Unit>()
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val txManager =
                FakeOutboundTransactionManager(
                    proposedTransactions = listOf(encodedTransaction),
                    beforeReturningProposedTransactions = {
                        createStarted.complete(Unit)
                        allowCreateToFinish.await()
                    }
                )
            val broadcaster = SdkBroadcaster(txManager, FakeTransactionSubmitter(), pendingSubmitPlanStore)

            val createJob =
                async(start = CoroutineStart.UNDISPATCHED) {
                    broadcaster
                        .createAndSubmitProposedTransactions(fakeProposal(), fakeAccount(), fakeSeed(), endpoint)
                        .toList()
                }

            createStarted.await()

            val retainCompleted = CompletableDeferred<Unit>()
            val retainJob =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    pendingSubmitPlanStore.loadTransactionsAndRetainSubmitPlans(
                        loadTransactions = { listOf(encodedTransaction.txId) },
                        transactionId = { it }
                    )
                    retainCompleted.complete(Unit)
                }

            assertFalse(retainCompleted.isCompleted)

            allowCreateToFinish.complete(Unit)

            createJob.await()
            retainCompleted.await()
            retainJob.join()
        }

    @Test
    fun sdk_legacy_proposed_transactions_stay_awaiting_plan_while_submit_in_progress() =
        runBlocking {
            val endpoint = LightWalletEndpoint("current.z.cash", 443, true)
            val encodedTransaction = encodedTransaction(12)
            val submitStarted = CompletableDeferred<Unit>()
            val allowSubmitToFinish = CompletableDeferred<Unit>()
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val txManager = FakeOutboundTransactionManager(proposedTransactions = listOf(encodedTransaction))
            val submitter =
                FakeTransactionSubmitter(
                    beforeReturning = {
                        submitStarted.complete(Unit)
                        allowSubmitToFinish.await()
                    }
                )
            val broadcaster = SdkBroadcaster(txManager, submitter, pendingSubmitPlanStore)

            val submitJob =
                async(start = CoroutineStart.UNDISPATCHED) {
                    broadcaster
                        .createAndSubmitProposedTransactions(fakeProposal(), fakeAccount(), fakeSeed(), endpoint)
                        .toList()
                }

            submitStarted.await()

            // While submit is in flight, plan must still be AwaitingPlan so the sync loop's
            // resubmitUnminedTransactions step skips it instead of racing the in-flight broadcast.
            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.AwaitingPlan,
                pendingSubmitPlanStore.getSubmitPlan(encodedTransaction.txId)
            )

            allowSubmitToFinish.complete(Unit)
            submitJob.await()

            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.Ready(TransactionSubmitPlan(listOf(endpoint))),
                pendingSubmitPlanStore.getSubmitPlan(encodedTransaction.txId)
            )
        }

    @Test
    fun broadcaster_submit_stays_awaiting_plan_while_submit_in_progress() =
        runBlocking {
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val encodedTransaction = encodedTransaction(13)
            val submitStarted = CompletableDeferred<Unit>()
            val allowSubmitToFinish = CompletableDeferred<Unit>()
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val submitter =
                FakeTransactionSubmitter(
                    beforeReturning = {
                        submitStarted.complete(Unit)
                        allowSubmitToFinish.await()
                    }
                )
            val broadcaster = SdkBroadcaster(FakeOutboundTransactionManager(), submitter, pendingSubmitPlanStore)
            val transaction = encodedTransaction.toCreatedTransactionForTest()

            // The public Broadcaster.submit expects createProposedTransactions has already
            // registered the txid as AwaitingPlan. Simulate that here.
            pendingSubmitPlanStore.createAndMarkAwaitingSubmitPlan { listOf(transaction) }

            val submitJob =
                async(start = CoroutineStart.UNDISPATCHED) {
                    broadcaster.submit(transaction, endpoint)
                }

            submitStarted.await()

            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.AwaitingPlan,
                pendingSubmitPlanStore.getSubmitPlan(transaction.txId)
            )

            allowSubmitToFinish.complete(Unit)
            submitJob.await()

            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.Ready(TransactionSubmitPlan(listOf(endpoint))),
                pendingSubmitPlanStore.getSubmitPlan(transaction.txId)
            )
        }

    @Test
    fun broadcaster_submit_records_endpoint_even_if_cancelled_mid_submit() =
        runBlocking {
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val encodedTransaction = encodedTransaction(14)
            val submitStarted = CompletableDeferred<Unit>()
            val neverFinish = CompletableDeferred<Unit>()
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val submitter =
                FakeTransactionSubmitter(
                    beforeReturning = {
                        submitStarted.complete(Unit)
                        neverFinish.await()
                    }
                )
            val broadcaster = SdkBroadcaster(FakeOutboundTransactionManager(), submitter, pendingSubmitPlanStore)
            val transaction = encodedTransaction.toCreatedTransactionForTest()
            pendingSubmitPlanStore.createAndMarkAwaitingSubmitPlan { listOf(transaction) }

            val submitJob =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    broadcaster.submit(transaction, endpoint)
                }

            submitStarted.await()
            submitJob.cancelAndJoin()

            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.Ready(TransactionSubmitPlan(listOf(endpoint))),
                pendingSubmitPlanStore.getSubmitPlan(transaction.txId)
            )
        }

    @Test
    fun broadcaster_submit_records_endpoint_even_if_submit_throws_non_cancellation() =
        runBlocking {
            val endpoint = LightWalletEndpoint("submit.z.cash", 443, true)
            val transaction = encodedTransaction(15).toCreatedTransactionForTest()
            val pendingSubmitPlanStore = PendingSubmitPlanStore()
            val boom = IOException("simulated network failure")
            val submitter = FakeTransactionSubmitter(beforeReturning = { throw boom })
            val broadcaster = SdkBroadcaster(FakeOutboundTransactionManager(), submitter, pendingSubmitPlanStore)
            pendingSubmitPlanStore.createAndMarkAwaitingSubmitPlan { listOf(transaction) }

            val thrown =
                runCatching { broadcaster.submit(transaction, endpoint) }.exceptionOrNull()

            assertEquals(boom, thrown)
            // The endpoint must be recorded so the resubmit loop retries through SubmitPlanExecutor.
            // Leaving the plan at AwaitingPlan would strand the tx — the resubmit loop skips
            // AwaitingPlan entries on the assumption they were never submitted from this session.
            assertEquals(
                PendingSubmitPlanStore.StoredSubmitPlan.Ready(TransactionSubmitPlan(listOf(endpoint))),
                pendingSubmitPlanStore.getSubmitPlan(transaction.txId)
            )
        }

    @Test
    fun legacy_proposed_transactions_stop_submitting_after_first_failure() =
        runBlocking {
            val endpoint = LightWalletEndpoint("current.z.cash", 443, true)
            val firstTransaction = encodedTransaction(5).toCreatedTransactionForTest()
            val secondTransaction = encodedTransaction(6).toCreatedTransactionForTest()
            val firstFailure =
                TransactionSubmitResult.Failure(
                    txId = firstTransaction.txId,
                    grpcError = false,
                    code = -1,
                    description = "rejected"
                )
            val broadcaster =
                FakeBroadcaster(
                    createdTransactions = listOf(firstTransaction, secondTransaction),
                    submitResults = listOf(firstFailure)
                )

            val result =
                broadcaster
                    .createAndSubmitProposedTransactions(fakeProposal(), fakeAccount(), fakeSeed(), endpoint)
                    .toList()

            assertEquals(
                listOf(firstFailure, TransactionSubmitResult.NotAttempted(secondTransaction.txId)),
                result
            )
            assertEquals(listOf(Submission(firstTransaction, endpoint)), broadcaster.submissions)
        }

    @Test
    fun legacy_pczt_submits_once_to_current_endpoint() =
        runBlocking {
            val endpoint = LightWalletEndpoint("current.z.cash", 443, true)
            val transaction = encodedTransaction(7).toCreatedTransactionForTest()
            val broadcaster = FakeBroadcaster(pcztTransactions = listOf(transaction))

            val result =
                broadcaster
                    .createAndSubmitTransactionFromPczt(Pczt(byteArrayOf(1)), Pczt(byteArrayOf(2)), endpoint)
                    .toList()

            assertEquals(listOf(TransactionSubmitResult.Success(transaction.txId)), result)
            assertEquals(1, broadcaster.pcztCreateCount)
            assertEquals(listOf(Submission(transaction, endpoint)), broadcaster.submissions)
        }

    private class FakeOutboundTransactionManager(
        private val proposedTransactions: List<EncodedTransaction> = emptyList(),
        private val pcztTransaction: EncodedTransaction = encodedTransaction(99),
        private val beforeReturningProposedTransactions: suspend () -> Unit = {}
    ) : OutboundTransactionManager {
        var proposedTransactionCreateCount = 0
        var pcztCreateCount = 0
        val ovkPolicies = mutableListOf<OvkPolicy>()
        val sizeBounds = mutableListOf<TransactionSizeBound>()

        override suspend fun proposeTransferFromUri(
            account: Account,
            uri: String,
            sizeBound: TransactionSizeBound
        ): Proposal = error("Unused")

        override suspend fun proposeTransfer(
            account: Account,
            recipient: String,
            amount: Zatoshi,
            memo: String,
            sizeBound: TransactionSizeBound
        ): Proposal = error("Unused")

        override suspend fun proposeShielding(
            account: Account,
            shieldingThreshold: Zatoshi,
            memo: String,
            transparentReceiver: String?
        ): Proposal? = error("Unused")

        override suspend fun proposeOrchardToIronwoodMigration(account: Account): Proposal = error("Unused")

        override suspend fun proposeSendMax(
            account: Account,
            recipient: RecipientAddress,
            memo: MemoContent?,
            sizeBound: TransactionSizeBound
        ): Proposal = error("Unused")

        override suspend fun createProposedTransactions(
            proposal: Proposal,
            account: Account,
            seed: FirstClassByteArray,
            ovkPolicy: OvkPolicy,
            sizeBound: TransactionSizeBound
        ): List<EncodedTransaction> {
            proposedTransactionCreateCount += 1
            ovkPolicies += ovkPolicy
            sizeBounds += sizeBound
            beforeReturningProposedTransactions()
            return proposedTransactions
        }

        override suspend fun submit(encodedTransaction: EncodedTransaction): TransactionSubmitResult = error("Unused")

        override suspend fun createPcztFromProposal(
            accountUuid: AccountUuid,
            proposal: Proposal,
            sizeBound: TransactionSizeBound
        ): Pczt = error("Unused")

        override suspend fun redactPcztForSigner(pczt: Pczt): Pczt = error("Unused")

        override suspend fun pcztRequiresSaplingProofs(pczt: Pczt): Boolean = error("Unused")

        override suspend fun addProofsToPczt(pczt: Pczt): Pczt = error("Unused")

        override suspend fun extractAndStoreTxFromPczt(
            pcztWithProofs: Pczt,
            pcztWithSignatures: Pczt
        ): EncodedTransaction {
            pcztCreateCount += 1
            return pcztTransaction
        }

        override suspend fun isValidShieldedAddress(address: String): Boolean = error("Unused")

        override suspend fun isValidTransparentAddress(address: String): Boolean = error("Unused")

        override suspend fun isValidUnifiedAddress(address: String): Boolean = error("Unused")

        override suspend fun isValidTexAddress(address: String): Boolean = error("Unused")
    }

    private class FakeTransactionSubmitter(
        private val resultFactory: (CreatedTransaction) -> TransactionSubmitResult = {
            TransactionSubmitResult.Success(it.txId)
        },
        private val beforeReturning: suspend () -> Unit = {}
    ) : TransactionSubmitter {
        val submissions = mutableListOf<Submission>()

        override suspend fun submit(
            transaction: CreatedTransaction,
            endpoint: LightWalletEndpoint
        ): TransactionSubmitResult {
            submissions += Submission(transaction, endpoint)
            beforeReturning()
            return resultFactory(transaction)
        }
    }

    private class FakeBroadcaster(
        private val createdTransactions: List<CreatedTransaction> = emptyList(),
        private val pcztTransactions: List<CreatedTransaction> = emptyList(),
        private val submitResults: List<TransactionSubmitResult> = emptyList()
    ) : Broadcaster {
        var proposedTransactionCreateCount = 0
        var pcztCreateCount = 0
        val submissions = mutableListOf<Submission>()

        override suspend fun createProposedTransactions(
            proposal: Proposal,
            account: Account,
            seed: FirstClassByteArray,
            ovkPolicy: OvkPolicy,
            sizeBound: TransactionSizeBound,
            submitDeadline: Instant?
        ): List<CreatedTransaction> {
            proposedTransactionCreateCount += 1
            return createdTransactions
        }

        override suspend fun createTransactionFromPczt(
            pcztWithProofs: Pczt,
            pcztWithSignatures: Pczt,
            submitDeadline: Instant?
        ): List<CreatedTransaction> {
            pcztCreateCount += 1
            return pcztTransactions
        }

        override suspend fun submit(
            transaction: CreatedTransaction,
            endpoint: LightWalletEndpoint
        ): TransactionSubmitResult {
            submissions += Submission(transaction, endpoint)
            return submitResults.getOrNull(submissions.lastIndex) ?: TransactionSubmitResult.Success(transaction.txId)
        }
    }

    private data class Submission(
        val transaction: CreatedTransaction,
        val endpoint: LightWalletEndpoint
    )

    companion object {
        private fun encodedTransaction(index: Int) =
            EncodedTransaction(
                txId = FirstClassByteArray(byteArrayOf(index.toByte())),
                raw = FirstClassByteArray(byteArrayOf(index.toByte(), index.toByte())),
                expiryHeight = BlockHeight.new(index.toLong())
            )

        private fun EncodedTransaction.toCreatedTransactionForTest() =
            CreatedTransaction(
                txId = txId,
                raw = raw,
                expiryHeight = expiryHeight
            )

        private val REFUSING = LightWalletEndpoint("a.z.cash", 443, true)
        private val LATE = LightWalletEndpoint("b.z.cash", 443, true)
        private val TRANSIENT = LightWalletEndpoint("c.z.cash", 443, true)

        private const val TOO_LARGE_TEXT = "exceeding the configured mempool maximum"
        private const val SEED_SIZE = 32

        private fun tooLarge(transaction: CreatedTransaction) =
            TransactionSubmitResult.Failure(transaction.txId, false, -25, TOO_LARGE_TEXT)

        private fun mempoolFull(transaction: CreatedTransaction) =
            TransactionSubmitResult.Failure(transaction.txId, false, -26, "mempool full")

        private fun fakeProposal(): Proposal =
            mock(Proposal::class.java).also { `when`(it.toByteArray()).thenReturn(byteArrayOf(0)) }

        private fun fakeAccount(): Account = AccountFixture.new()

        private fun fakeSeed(): FirstClassByteArray = FirstClassByteArray(ByteArray(SEED_SIZE))
    }
}
