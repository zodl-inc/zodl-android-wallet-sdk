package com.zodl.slipstream.internal.spend

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.internal.Backend
import cash.z.ecc.android.sdk.internal.jni.SeedSpendException
import cash.z.ecc.android.sdk.internal.model.ProposalUnsafe
import cash.z.ecc.android.sdk.internal.transaction.MigrationTransactionMarks
import cash.z.ecc.android.sdk.internal.transaction.SubmitDeadlines
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.OvkPolicy
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.util.WalletClientFactory
import co.electriccoin.lightwallet.client.CombinedWalletClient
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import com.zodl.slipstream.internal.SlipstreamEngine
import com.zodl.slipstream.internal.db.SlipstreamTransactionReader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import java.io.File
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Regression coverage for the [SlipstreamBroadcaster.createProposedTransactions] wipe of its transient
 * seed copy (MOB-1689 for the spending key it took before) - mirrors [SlipstreamSpendServiceOrderingTest]'s
 * wipe assertion, which is the identical fix in the sibling send path. Conventions follow that test: plain
 * Mockito with exact-argument stubs (no matcher library is a project dependency), JUnit4 and `runBlocking`.
 * Mockito compares array arguments by content when the call is made, so an exact-argument stub matches the
 * broadcaster's own copy of the seed; that copy is wiped afterwards, so the tests read it from the call itself.
 *
 * [SlipstreamBroadcaster] does not take the same injected `readRawTransaction` seam
 * [SlipstreamSpendService] does for its whole flow, so [SubmitPlanStore] and [SlipstreamTransactionReader]
 * are mocked directly instead. `ensureSaplingParams` is injectable here too (added alongside this
 * test, same reasoning as the sibling class: tests must never trigger a real sapling-params download).
 */
class SlipstreamBroadcasterTest {
    @Test
    fun createProposedTransactionsPassesTheAccountAndWipesTheTransientSeedCopy() =
        runBlocking {
            val fixture = Fixture()
            var passedSeed: ByteArray? = null
            `when`(fixture.backendCreation())
                .thenAnswer { invocation ->
                    passedSeed = invocation.getArgument<ByteArray>(2)
                    listOf(TX_ID)
                }
            `when`(fixture.transactionReader.readCreatedTransaction(FirstClassByteArray(TX_ID)))
                .thenReturn(fixture.created)

            val results =
                fixture.broadcaster.createProposedTransactions(fixture.proposal, fixture.account, fixture.seed)

            assertEquals(listOf(fixture.created), results)
            assertContentEquals(
                ByteArray(fixture.seedBytes.size),
                assertNotNull(passedSeed),
                "the transient seed copy must be wiped after use"
            )
            assertContentEquals(fixture.seedBytes, fixture.seed.byteArray, "the caller's seed is left as it was")
        }

    @Test
    fun createProposedTransactionsWipesTheTransientSeedCopyEvenWhenTheBackendThrows() =
        runBlocking {
            val fixture = Fixture()
            val failure = RuntimeException("the backend blew up")
            var passedSeed: ByteArray? = null
            `when`(fixture.backendCreation())
                .thenAnswer { invocation ->
                    passedSeed = invocation.getArgument<ByteArray>(2)
                    throw failure
                }

            val thrown =
                assertFailsWith<RuntimeException> {
                    fixture.broadcaster.createProposedTransactions(fixture.proposal, fixture.account, fixture.seed)
                }

            assertSame(failure, thrown)
            assertContentEquals(
                ByteArray(fixture.seedBytes.size),
                assertNotNull(passedSeed),
                "the transient seed copy must be wiped even when the backend throws"
            )
        }

    @Test
    fun createProposedTransactionsMapsASeedMismatchToTheTypedException() =
        runBlocking {
            val fixture = Fixture()
            val mismatch = SeedSpendException(SeedSpendException.SEED_MISMATCH, "another seed")
            `when`(fixture.backendCreation()).thenThrow(mismatch)

            val thrown =
                assertFailsWith<TransactionEncoderException.SeedMismatchException> {
                    fixture.broadcaster.createProposedTransactions(fixture.proposal, fixture.account, fixture.seed)
                }

            assertSame(mismatch, thrown.cause)
        }

    @Test
    fun anOrchardOnlyProposalNeverFetchesTheSaplingParameters() =
        runBlocking<Unit> {
            val fixture = Fixture()
            fixture.createsTheTransactionDiscardingTheOvk()

            fixture.broadcaster.createProposedTransactions(
                fixture.proposal,
                fixture.account,
                fixture.seed,
                OvkPolicy.Discard
            )

            assertEquals(0, fixture.saplingParamFetches)
        }

    @Test
    fun aSaplingProposalFetchesTheSaplingParametersOnceBeforeCreating() =
        runBlocking<Unit> {
            val fixture = Fixture(requiresSapling = true)
            `when`(fixture.backendCreation())
                .thenAnswer {
                    assertEquals(1, fixture.saplingParamFetches, "the parameters must be in place before creating")
                    listOf(TX_ID)
                }
            `when`(fixture.transactionReader.readCreatedTransaction(FirstClassByteArray(TX_ID)))
                .thenReturn(fixture.created)

            fixture.broadcaster.createProposedTransactions(fixture.proposal, fixture.account, fixture.seed)

            assertEquals(1, fixture.saplingParamFetches)
        }

    @Test
    fun aFailedSaplingParameterFetchFailsTheCreationBeforeTheBackendCreatesAnything() =
        runBlocking<Unit> {
            val failure = IOException("download.z.cash unreachable")
            val fixture = Fixture(requiresSapling = true, saplingParamFailure = failure)

            val thrown =
                assertFailsWith<IOException> {
                    fixture.broadcaster.createProposedTransactions(fixture.proposal, fixture.account, fixture.seed)
                }

            assertSame(failure, thrown)
            assertEquals(0, fixture.creationsDiscardingTheOvk().size)
            assertEquals(
                emptyList(),
                mockingDetails(fixture.planStore)
                    .invocations
                    .map { it.method.name }
                    .filterNot { it == "getMigrationMarks" || it == "getSubmitDeadlines" }
            )
        }

    @Test
    fun aDiscardedOutgoingViewingKeyReachesTheBackend() =
        runBlocking<Unit> {
            val fixture = Fixture()
            fixture.createsTheTransactionDiscardingTheOvk()

            val results =
                fixture.broadcaster.createProposedTransactions(
                    fixture.proposal,
                    fixture.account,
                    fixture.seed,
                    OvkPolicy.Discard
                )

            assertEquals(listOf(fixture.created), results)
            assertEquals(listOf(true), fixture.creationsDiscardingTheOvk())
        }

    @Test
    fun aTransactionIsInFlightWhileItIsSubmittedAndNotAfterTheSubmitThrew() =
        runBlocking {
            val failure = RuntimeException("no route to the server")
            val fixture = SubmitFixture()
            var wasInFlight = false
            `when`(fixture.clients.create(ENDPOINT)).thenAnswer {
                wasInFlight = fixture.isInFlight()
                throw failure
            }

            val thrown =
                assertFailsWith<RuntimeException> { fixture.broadcaster.submit(fixture.transaction, ENDPOINT) }

            assertSame(failure, thrown)
            assertTrue(wasInFlight)
            assertFalse(fixture.isInFlight())
            assertEquals(CLOCK, fixture.planStore.submissionState(fixture.transaction.txId).lastEndedAt)
        }

    @Test
    fun aCancelledSubmitIsNoLongerInFlight() =
        runBlocking {
            val submitting = CompletableDeferred<Unit>()
            val fixture =
                SubmitFixture(
                    walletTip = {
                        submitting.complete(Unit)
                        awaitCancellation()
                    }
                )
            `when`(fixture.clients.create(ENDPOINT)).thenReturn(mock(CombinedWalletClient::class.java))

            val submit = launch(Dispatchers.Default) { fixture.broadcaster.submit(fixture.transaction, ENDPOINT) }
            withTimeout(TIMEOUT_MS) { submitting.await() }
            assertTrue(fixture.isInFlight())
            withTimeout(TIMEOUT_MS) { submit.cancelAndJoin() }

            assertFalse(fixture.isInFlight())
        }

    /** A broadcaster over a real [SubmitPlanStore], for its `submit`. */
    private class SubmitFixture(
        walletTip: suspend () -> Long? = { null }
    ) {
        val clients: WalletClientFactory = mock(WalletClientFactory::class.java)
        val planStore = SubmitPlanStore(SubmitPlanStoreRejectionTest.InMemoryPreferences(), now = { CLOCK })
        val transaction = CreatedTransaction(FirstClassByteArray(TX_ID), FirstClassByteArray(RAW), expiryHeight = null)
        val broadcaster =
            SlipstreamBroadcaster(
                backend = mock(Backend::class.java),
                walletClientFactory = clients,
                sdkFlags = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false),
                network = ZcashNetwork.Mainnet,
                walletTip = walletTip,
                engine = mock(SlipstreamEngine::class.java),
                planStore = planStore,
                saplingParamsDir = File("unused"),
                transactionReader = mock(SlipstreamTransactionReader::class.java),
                ensureSaplingParams = {}
            )

        fun isInFlight() = planStore.submissionState(transaction.txId).isInFlight
    }

    /**
     * Shared mocks/fixtures for the tests above, wired the same way
     * [SlipstreamSpendServiceOrderingTest] wires its own.
     */
    private class Fixture(
        requiresSapling: Boolean = false,
        private val saplingParamFailure: Exception? = null
    ) {
        var saplingParamFetches = 0

        val created =
            CreatedTransaction(
                txId = FirstClassByteArray(TX_ID),
                raw = FirstClassByteArray(RAW),
                expiryHeight = null
            )

        val backend: Backend = mock(Backend::class.java)
        val engine: SlipstreamEngine = mock(SlipstreamEngine::class.java)
        val planStore: SubmitPlanStore =
            mock(SubmitPlanStore::class.java).also {
                `when`(it.migrationMarks).thenReturn(MigrationTransactionMarks(null, ""))
                `when`(it.submitDeadlines).thenReturn(SubmitDeadlines(null, ""))
            }
        val transactionReader: SlipstreamTransactionReader = mock(SlipstreamTransactionReader::class.java)

        val proposalUnsafe: ProposalUnsafe =
            mock(ProposalUnsafe::class.java).also {
                `when`(it.totalFeeRequired()).thenReturn(FEE)
                `when`(it.toByteArray()).thenReturn(byteArrayOf(1))
            }
        val proposal: Proposal = Proposal.fromUnsafe(proposalUnsafe)

        init {
            runBlocking {
                `when`(backend.proposalRequiresSaplingProofs(proposalUnsafe)).thenReturn(requiresSapling)
            }
        }

        val account: Account = AccountFixture.new()
        val accountUuid: ByteArray = account.accountUuid.value
        val seedBytes: ByteArray = byteArrayOf(5, 6, 7, 8)
        val seed = FirstClassByteArray(seedBytes.copyOf())

        val broadcaster: SlipstreamBroadcaster =
            SlipstreamBroadcaster(
                backend = backend,
                walletClientFactory = mock(WalletClientFactory::class.java),
                sdkFlags = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false),
                network = ZcashNetwork.Mainnet,
                walletTip = { null },
                engine = engine,
                planStore = planStore,
                saplingParamsDir = File("unused"),
                transactionReader = transactionReader,
                ensureSaplingParams = {
                    saplingParamFetches++
                    saplingParamFailure?.let { throw it }
                }
            )

        /** The backend creates [created] for [proposal] with the outgoing viewing key discarded. */
        fun createsTheTransactionDiscardingTheOvk() =
            runBlocking<Unit> {
                `when`(backend.createProposedTransactions(proposalUnsafe, accountUuid, seedBytes, true))
                    .thenReturn(listOf(TX_ID))
                `when`(transactionReader.readCreatedTransaction(FirstClassByteArray(TX_ID))).thenReturn(created)
            }

        /** The backend's creation of [proposal]'s transactions for [account] with [seed], to stub. */
        suspend fun backendCreation(): List<ByteArray> =
            backend.createProposedTransactions(proposalUnsafe, accountUuid, seedBytes)

        /** The `discardOvk` argument of each call the backend received to create transactions, in order. */
        fun creationsDiscardingTheOvk(): List<Any?> =
            mockingDetails(backend)
                .invocations
                .filter { it.method.name == "createProposedTransactions" }
                .map { it.arguments[3] }
    }

    private companion object {
        const val FEE = 1_000L
        val TX_ID = byteArrayOf(1, 2, 3)
        val RAW = byteArrayOf(9, 9, 9)
        val ENDPOINT = LightWalletEndpoint("a.z.cash", 443, true)
        const val CLOCK = 42L
        const val TIMEOUT_MS = 5_000L
    }
}
