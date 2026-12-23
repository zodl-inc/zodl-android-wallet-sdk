package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.internal.SaplingParamFetcher
import cash.z.ecc.android.sdk.internal.SaplingParamTool
import cash.z.ecc.android.sdk.internal.SaplingParamToolProperties
import cash.z.ecc.android.sdk.internal.SaplingParameters
import cash.z.ecc.android.sdk.internal.TypesafeBackend
import cash.z.ecc.android.sdk.internal.repository.DerivedDataRepository
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.Proposal
import io.ktor.client.HttpClient
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * A failed Sapling parameter download stops [TransactionEncoderImpl.createProposedTransactions] before anything is
 * created. The fetcher and the parameter tool are real; both Tor providers fail before a request is made.
 */
class TransactionEncoderImplSaplingDownloadFailureTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun aFailedTorDownloadOfTheSaplingParametersCreatesNothing() =
        runBlocking {
            var requiredTorAttempts = 0
            var globalTorAttempts = 0
            val proposal = mock(Proposal::class.java)
            val backend = mock(TypesafeBackend::class.java)
            `when`(backend.proposalRequiresSaplingProofs(proposal)).thenReturn(true)
            val repository = mock(DerivedDataRepository::class.java)
            val missingParams =
                SaplingParameters(folder.root, SaplingParamTool.SPEND_PARAM_FILE_NAME, 1L, "unused")
            val fetcher =
                SaplingParamFetcher(
                    saplingParamTool =
                        SaplingParamTool(
                            SaplingParamToolProperties(listOf(missingParams), folder.root, folder.root)
                        ),
                    backend = backend,
                    // Set too, so that losing the Tor requirement cannot turn into a direct download here.
                    torHttpClientProvider =
                        failingProvider { globalTorAttempts++ },
                    requiredTorHttpClientProvider =
                        failingProvider { requiredTorAttempts++ }
                )
            val encoder =
                TransactionEncoderImpl(
                    backend = backend,
                    saplingParamFetcher = fetcher,
                    repository = repository,
                    requiresTor = { true }
                )

            val failure =
                assertFailsWith<TransactionEncoderException.TransactionNotCreatedException> {
                    encoder.createProposedTransactions(
                        proposal,
                        AccountFixture.new(),
                        FirstClassByteArray(ByteArray(SEED_SIZE))
                    )
                }

            assertIs<TransactionEncoderException.FetchParamsException>(failure.rootCause)
            assertEquals(true, requiredTorAttempts > 0)
            assertEquals(0, globalTorAttempts)
            assertEquals(
                listOf("proposalRequiresSaplingProofs"),
                mockingDetails(backend).invocations.map { it.method.name }
            )
            assertEquals(0, mockingDetails(repository).invocations.size)
            assertEquals(
                emptyList(),
                folder.root
                    .list()
                    .orEmpty()
                    .toList()
            )
        }

    private fun failingProvider(onAttempt: () -> Unit): suspend () -> HttpClient =
        {
            onAttempt()
            throw IOException("Tor unavailable")
        }

    private companion object {
        const val SEED_SIZE = 32
    }
}
