package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.exception.TransactionEncoderException.TransactionNotFoundException
import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.internal.SaplingParamFetcher
import cash.z.ecc.android.sdk.internal.TypesafeBackend
import cash.z.ecc.android.sdk.internal.model.EncodedTransaction
import cash.z.ecc.android.sdk.internal.repository.DerivedDataRepository
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.OvkPolicy
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.Proposal
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * Pins how [TransactionEncoderImpl.createProposedTransactions] drives the backend: the Sapling
 * parameters are fetched only for a proposal that needs them, and the requested OVK policy
 * reaches the backend unchanged. Also pins what a failure to read back a stored transaction becomes, here and in
 * [TransactionEncoderImpl.extractAndStoreTxFromPczt].
 */
class TransactionEncoderImplCreateTest {
    private val proposal: Proposal = mock(Proposal::class.java)
    private val account = AccountFixture.new()
    private val seed = FirstClassByteArray(ByteArray(SEED_SIZE))

    private fun SaplingParamFetcher.forceDownloadCount() =
        mockingDetails(this).invocations.count { it.method.name == "forceDownload" }

    private fun TypesafeBackend.createCalls() =
        mockingDetails(this).invocations.filter { it.method.name == "createProposedTransactions" }

    @Test
    fun skipsTheSaplingParametersForAProposalWithoutSapling() =
        runBlocking {
            val backend = mock(TypesafeBackend::class.java)
            `when`(backend.proposalRequiresSaplingProofs(proposal)).thenReturn(false)
            `when`(backend.createProposedTransactions(proposal, account, seed)).thenReturn(emptyList())
            val fetcher = mock(SaplingParamFetcher::class.java)

            encoder(backend, fetcher).createProposedTransactions(proposal, account, seed)

            assertEquals(0, fetcher.forceDownloadCount())
            assertEquals(1, backend.createCalls().size)
        }

    @Test
    fun fetchesTheSaplingParametersForASaplingProposal() =
        runBlocking {
            val backend = mock(TypesafeBackend::class.java)
            `when`(backend.proposalRequiresSaplingProofs(proposal)).thenReturn(true)
            `when`(backend.createProposedTransactions(proposal, account, seed)).thenReturn(emptyList())
            val fetcher = mock(SaplingParamFetcher::class.java)

            encoder(backend, fetcher).createProposedTransactions(proposal, account, seed)

            assertEquals(1, fetcher.forceDownloadCount())
        }

    @Test
    fun requiresTorForTheSaplingParametersOnlyWhenTheProposalDoes() =
        runBlocking {
            listOf(false, true).forEach { isTorRequired ->
                val backend = mock(TypesafeBackend::class.java)
                `when`(backend.proposalRequiresSaplingProofs(proposal)).thenReturn(true)
                `when`(backend.createProposedTransactions(proposal, account, seed)).thenReturn(emptyList())
                val fetcher = mock(SaplingParamFetcher::class.java)

                encoder(backend, fetcher) { isTorRequired }.createProposedTransactions(proposal, account, seed)

                val download = mockingDetails(fetcher).invocations.single { it.method.name == "forceDownload" }
                assertEquals(isTorRequired, download.arguments[0])
            }
        }

    @Test
    fun forwardsTheOvkPolicy() =
        runBlocking {
            OvkPolicy.entries.forEach { policy ->
                val backend = mock(TypesafeBackend::class.java)
                `when`(backend.proposalRequiresSaplingProofs(proposal)).thenReturn(false)
                `when`(backend.createProposedTransactions(proposal, account, seed, policy)).thenReturn(emptyList())

                encoder(backend, mock(SaplingParamFetcher::class.java))
                    .createProposedTransactions(proposal, account, seed, policy)

                val call = backend.createCalls().single()
                assertEquals(policy, call.arguments[3])
            }
        }

    @Test
    fun aStoredTransactionThatCannotBeReadBackIsNotFoundWithTheCause() =
        runBlocking {
            val failure = IllegalStateException("database is locked")

            creationsReadingBack { throw failure }.forEach { create ->
                assertSame(failure, assertFailsWith<TransactionNotFoundException> { create() }.cause)
            }
            creationsReadingBack { null }.forEach { create ->
                assertNull(assertFailsWith<TransactionNotFoundException> { create() }.cause)
            }
        }

    @Test
    fun aCancelledReadBackStaysACancellation() =
        runBlocking {
            creationsReadingBack { throw CancellationException("cancelled") }.forEach { create ->
                assertFailsWith<CancellationException> { create() }
            }
        }

    @Test
    fun aStoredTransactionThatCannotBeReadBackIsBlockedAtItsSubmitDeadline() =
        runBlocking {
            creationsReadingBack { error("database is locked") }.forEach { create ->
                var clock = DEADLINE - 1.hours
                val store = PendingSubmitPlanStore(submitDeadlines = SubmitDeadlines(null, "") { clock })
                assertFailsWith<TransactionNotFoundException> {
                    store.createAndMarkAwaitingSubmitPlan(submitDeadline = DEADLINE) {
                        create()
                        emptyList()
                    }
                }

                assertNull(store.getSubmitPlan(TX_ID))
                clock = DEADLINE
                assertTrue(store.isPastSubmitLimit(TX_ID))
            }
        }

    /** Both functions that store [TX_ID] and then read it back, with [readBack] as the answer of the repository. */
    private suspend fun creationsReadingBack(readBack: () -> EncodedTransaction?): List<suspend () -> Unit> {
        val pcztWithProofs = Pczt(byteArrayOf(1))
        val pcztWithSignatures = Pczt(byteArrayOf(2))
        val backend = mock(TypesafeBackend::class.java)
        `when`(backend.proposalRequiresSaplingProofs(proposal)).thenReturn(false)
        `when`(backend.createProposedTransactions(proposal, account, seed)).thenReturn(listOf(TX_ID))
        `when`(backend.extractAndStoreTxFromPczt(pcztWithProofs, pcztWithSignatures)).thenReturn(TX_ID)
        val repository = mock(DerivedDataRepository::class.java)
        `when`(repository.findEncodedTransactionByTxId(TX_ID)).thenAnswer { readBack() }
        val encoder = encoder(backend, mock(SaplingParamFetcher::class.java), repository)
        return listOf(
            { encoder.createProposedTransactions(proposal, account, seed) },
            { encoder.extractAndStoreTxFromPczt(pcztWithProofs, pcztWithSignatures) }
        )
    }

    private fun encoder(
        backend: TypesafeBackend,
        fetcher: SaplingParamFetcher,
        repository: DerivedDataRepository = mock(DerivedDataRepository::class.java),
        requiresTor: suspend (Proposal) -> Boolean = { false }
    ): TransactionEncoderImpl =
        TransactionEncoderImpl(
            backend = backend,
            saplingParamFetcher = fetcher,
            repository = repository,
            requiresTor = requiresTor
        )

    private companion object {
        const val SEED_SIZE = 32
        val TX_ID = FirstClassByteArray(byteArrayOf(1, 2, 3))
        val DEADLINE = Instant.parse("2026-12-28T10:00:00Z")
    }
}
