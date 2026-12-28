package com.zodl.slipstream.internal.spend

import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.internal.Backend
import cash.z.ecc.android.sdk.internal.model.ProposalUnsafe
import cash.z.ecc.android.sdk.internal.transaction.MigrationTransactionMarks
import cash.z.ecc.android.sdk.internal.transaction.SubmitDeadlines
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.TransactionSubmitResult.Failure.Companion.CODE_SUBMIT_DEADLINE_PASSED
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.util.WalletClientFactory
import co.electriccoin.lightwallet.client.CombinedWalletClient
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import com.zodl.slipstream.internal.SlipstreamEngine
import com.zodl.slipstream.internal.db.SlipstreamTransactionReader
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** The submit deadline on every path of this engine that sends a stored transaction. */
class SlipstreamSubmitDeadlineTest {
    private var clock = DEADLINE - 1.hours
    private val deadlines = SubmitDeadlines(null, "") { clock }
    private val planStore =
        SubmitPlanStore(
            SubmitPlanStoreRejectionTest.InMemoryPreferences(),
            now = { 0L },
            submitDeadlines = deadlines
        )
    private val client = mock(CombinedWalletClient::class.java)
    private val factory = mock(WalletClientFactory::class.java)
    private val backend = mock(Backend::class.java)
    private val reader = mock(SlipstreamTransactionReader::class.java)
    private val account = AccountFixture.new()
    private val proposalUnsafe =
        mock(ProposalUnsafe::class.java).also {
            `when`(it.totalFeeRequired()).thenReturn(1_000L)
            `when`(it.toByteArray()).thenReturn(byteArrayOf(1))
        }

    @Test
    fun both_creations_store_their_deadline() =
        runBlocking<Unit> {
            backendCreates()
            broadcaster().createProposedTransactions(
                Proposal.fromUnsafe(proposalUnsafe),
                account,
                FirstClassByteArray(SEED.copyOf()),
                submitDeadline = DEADLINE
            )
            assertNotNull(deadlines.deadlineOf(TX_ID))

            deadlines.beginRetentionScan()
            deadlines.retain { false }
            assertNull(deadlines.deadlineOf(TX_ID))
            `when`(backend.extractAndStoreTxFromPczt(byteArrayOf(1), byteArrayOf(2))).thenReturn(TX_ID.byteArray)
            broadcaster().createTransactionFromPczt(Pczt(byteArrayOf(1)), Pczt(byteArrayOf(2)), DEADLINE)
            assertNotNull(deadlines.deadlineOf(TX_ID))
        }

    @Test
    fun a_creation_without_a_deadline_stores_none() =
        runBlocking<Unit> {
            backendCreates()

            broadcaster().createProposedTransactions(
                Proposal.fromUnsafe(proposalUnsafe),
                account,
                FirstClassByteArray(SEED.copyOf())
            )

            assertNull(deadlines.deadlineOf(TX_ID))
        }

    @Test
    fun the_broadcaster_refuses_near_the_deadline_without_a_request() =
        runBlocking<Unit> {
            `when`(factory.create(ENDPOINT)).thenReturn(client)
            storeDeadline()
            clock = DEADLINE - 5.minutes

            assertDeadlineRefusal(broadcaster().submit(TRANSACTION, ENDPOINT))

            assertNoRequest()
        }

    @Test
    fun the_broadcaster_sends_just_before_the_limit() =
        runBlocking<Unit> {
            `when`(factory.create(ENDPOINT)).thenReturn(client)
            storeDeadline()
            clock = DEADLINE - 5.minutes - 1.milliseconds

            runCatching { broadcaster().submit(TRANSACTION, ENDPOINT) }

            assertTrue(requests().isNotEmpty())
        }

    @Test
    fun an_earlier_acceptance_is_still_reported_as_a_success() =
        runBlocking<Unit> {
            `when`(factory.create(ENDPOINT)).thenReturn(client)
            storeDeadline()
            planStore.recordAnswer(TX_ID, OTHER_ENDPOINT, TransactionSubmitResult.Success(TX_ID))
            clock = DEADLINE

            assertEquals(TransactionSubmitResult.Success(TX_ID), broadcaster().submit(TRANSACTION, ENDPOINT))
            assertNoRequest()
        }

    @Test
    fun the_spend_service_refuses_near_the_deadline_without_a_request() =
        runBlocking<Unit> {
            `when`(backend.extractAndStoreTxFromPczt(byteArrayOf(1), byteArrayOf(2))).thenReturn(TX_ID.byteArray)
            storeDeadline()
            clock = DEADLINE - 5.minutes
            val service =
                SlipstreamSpendService(
                    backend = backend,
                    walletClient = client,
                    engine = mock(SlipstreamEngine::class.java),
                    sdkFlags = DIRECT,
                    network = ZcashNetwork.Mainnet,
                    walletTip = { null },
                    ensureSaplingParams = {},
                    readRawTransaction = { RAW },
                    submitDeadlines = deadlines
                )

            val results = service.createTransactionFromPczt(Pczt(byteArrayOf(1)), Pczt(byteArrayOf(2))).toList()

            assertDeadlineRefusal(results.single())
            verifyNoInteractions(client)
        }

    @Test
    fun the_tor_route_refuses_near_the_deadline_without_a_request() =
        runBlocking<Unit> {
            `when`(factory.create(ENDPOINT)).thenReturn(client)
            storeDeadline()
            clock = DEADLINE - 5.minutes
            val marks = MigrationTransactionMarks(null, "").apply { requireTor(listOf(TX_ID)) }
            val routing =
                MigrationTorRouting(
                    marks = marks,
                    torWalletClientFactory = factory,
                    network = ZcashNetwork.Mainnet,
                    walletTip = { null },
                    submittability = { _, _ -> null }
                )

            val deadline = deadlines.deadlineOf(TX_ID)
            val result = routing.submit(ENDPOINT, RAW, TX_ID, deadline) { error("not the Tor route") }

            assertDeadlineRefusal(result)
            assertNoRequest()
        }

    @Test
    fun a_resubmission_hands_over_the_deadline_and_stops_at_a_refusal() =
        runBlocking<Unit> {
            storeDeadline()
            planStore.recordAnswer(TX_ID, ENDPOINT, unanswered)
            planStore.recordAnswer(TX_ID, OTHER_ENDPOINT, unanswered)
            val tried = mutableListOf<LightWalletEndpoint>()

            resubmitToPlanEndpoints(planStore, TX_ID, ENDPOINT) { endpoint, submitDeadline ->
                tried += endpoint
                assertFalse(assertNotNull(submitDeadline).isPastLimit)
                refusal
            }

            assertEquals(listOf(ENDPOINT), tried)
            assertNull(planStore.rejectionFor(TX_ID))
        }

    @Test
    fun a_resubmission_uses_the_deadline_of_a_creation_that_was_interrupted() =
        runBlocking<Unit> {
            assertFailsWith<CancellationException> {
                deadlines.guardingCreation<Unit>(DEADLINE, txIds = { emptyList() }) {
                    throw CancellationException("killed")
                }
            }
            assertFalse(planStore.isPastSubmitLimit(TX_ID))

            resubmitToPlanEndpoints(planStore, TX_ID, ENDPOINT) { _, submitDeadline ->
                assertNotNull(submitDeadline)
                unanswered
            }

            clock = DEADLINE - 5.minutes
            assertTrue(planStore.isPastSubmitLimit(TX_ID), "the plan it has now must not hide its deadline")
        }

    @Test
    fun a_refusal_never_rejects_and_an_ordinary_transaction_has_no_limit() =
        runBlocking<Unit> {
            planStore.recordAnswer(TX_ID, ENDPOINT, refusal)
            planStore.recordAnswer(TX_ID, OTHER_ENDPOINT, invalid)
            clock = DEADLINE

            assertNull(planStore.rejectionFor(TX_ID))
            assertEquals(emptyMap(), planStore.rejectedTransactions.value)
            assertEquals(refusal, planStore.withVerdict(TX_ID, refusal))
            assertFalse(planStore.isPastSubmitLimit(TX_ID))
        }

    @Test
    fun the_housekeeping_forgets_the_deadline_with_the_candidate() =
        runBlocking<Unit> {
            storeDeadline()

            planStore.beginRetentionScan()
            planStore.retainTransactions(setOf(TX_ID))
            assertNotNull(deadlines.deadlineOf(TX_ID))
            planStore.beginRetentionScan()
            planStore.retainTransactions(emptySet())
            assertNull(deadlines.deadlineOf(TX_ID))
        }

    private suspend fun storeDeadline() {
        deadlines.guardingCreation(DEADLINE, txIds = { it }) { listOf(TX_ID) }
    }

    private suspend fun backendCreates() {
        `when`(backend.proposalRequiresSaplingProofs(proposalUnsafe)).thenReturn(false)
        `when`(backend.createProposedTransactions(proposalUnsafe, account.accountUuid.value, SEED))
            .thenReturn(listOf(TX_ID.byteArray))
        `when`(reader.readCreatedTransaction(TX_ID)).thenReturn(TRANSACTION)
    }

    private suspend fun broadcaster(): SlipstreamBroadcaster {
        `when`(reader.readCreatedTransaction(TX_ID)).thenReturn(TRANSACTION)
        return SlipstreamBroadcaster(
            backend = backend,
            walletClientFactory = factory,
            sdkFlags = DIRECT,
            network = ZcashNetwork.Mainnet,
            walletTip = { null },
            engine = mock(SlipstreamEngine::class.java),
            planStore = planStore,
            saplingParamsDir = File("unused"),
            transactionReader = reader,
            ensureSaplingParams = {}
        )
    }

    private fun requests() =
        mockingDetails(client).invocations.map { it.method.name.substringBefore('-') } - LOCAL_CALLS

    private fun assertNoRequest() = assertEquals(emptyList(), requests())

    private fun assertDeadlineRefusal(result: TransactionSubmitResult) {
        assertTrue(result is TransactionSubmitResult.Failure && result.isSubmitDeadlinePassed, "was $result")
    }

    private companion object {
        val DEADLINE = Instant.parse("2026-12-28T10:00:00Z")
        val TX_ID = FirstClassByteArray(byteArrayOf(1, 2, 3))
        val RAW = FirstClassByteArray(byteArrayOf(9, 9, 9))
        val SEED = byteArrayOf(5, 6, 7, 8)
        val TRANSACTION = CreatedTransaction(TX_ID, RAW, expiryHeight = null)
        val ENDPOINT = LightWalletEndpoint("a.z.cash", 443, true)
        val OTHER_ENDPOINT = LightWalletEndpoint("b.z.cash", 443, true)
        val DIRECT = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false)
        val invalid = TransactionSubmitResult.Failure(TX_ID, false, -26, "bad-txns-no-source-of-funds")

        /** Worded like a refusal for good, so that only its code keeps it from being one. */
        val refusal = invalid.copy(code = CODE_SUBMIT_DEADLINE_PASSED)
        val unanswered = TransactionSubmitResult.Failure(TX_ID, true, 4, "DEADLINE_EXCEEDED")

        /** The calls that release a client without a request. */
        val LOCAL_CALLS = setOf("closeGroup", "dispose")
    }
}
