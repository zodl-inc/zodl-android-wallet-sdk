package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.exception.PcztException
import cash.z.ecc.android.sdk.internal.SaplingParamFetcher
import cash.z.ecc.android.sdk.internal.SaplingParamTool
import cash.z.ecc.android.sdk.internal.SaplingParamToolProperties
import cash.z.ecc.android.sdk.internal.SaplingParameters
import cash.z.ecc.android.sdk.internal.TypesafeBackend
import cash.z.ecc.android.sdk.internal.repository.DerivedDataRepository
import cash.z.ecc.android.sdk.internal.storage.preference.api.PreferenceProvider
import cash.z.ecc.android.sdk.internal.storage.preference.keys.EncryptedPreferenceKeys
import cash.z.ecc.android.sdk.internal.storage.preference.model.entry.PreferenceKey
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.Proposal
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The route [TransactionEncoderImpl.addProofsToPczt] takes to fetch missing Sapling parameters. The marks, fetcher
 * and parameter tool are real; both Tor providers fail before a request is made, so nothing is ever downloaded.
 * The global provider stands for the ordinary route.
 */
class TransactionEncoderImplPcztTorTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val preferences = FakePreferenceProvider()
    private val backend = mock(TypesafeBackend::class.java)
    private var requiredTorAttempts = 0
    private var globalAttempts = 0

    @Test
    fun aPcztThatRequiresTorFetchesTheParametersOverTorOnlyAndProvesNothingWhenTorFails() =
        runBlocking {
            createPczt(requireTor = true)

            assertProvingFails(encoder())

            assertTrue(requiredTorAttempts > 0)
            assertEquals(0, globalAttempts)
        }

    @Test
    fun aPcztThatDoesNotRequireTorTakesTheOrdinaryRoute() =
        runBlocking {
            createPczt(requireTor = false)

            assertProvingFails(encoder())

            assertEquals(0, requiredTorAttempts)
            assertTrue(globalAttempts > 0)
        }

    @Test
    fun withoutATorProviderAPcztThatRequiresTorDownloadsNothing() =
        runBlocking {
            createPczt(requireTor = true)

            assertProvingFails(encoder(requiredTorAvailable = false))

            assertEquals(0, globalAttempts)
        }

    @Test
    fun unreadableMarksFetchNothing() =
        runBlocking {
            createPczt(requireTor = true)
            preferences.putString(EncryptedPreferenceKeys.PENDING_SUBMIT_TOR_TRANSACTIONS.key, "version=2\nx=1")

            assertProvingFails(encoder())

            assertEquals(0, requiredTorAttempts)
            assertEquals(0, globalAttempts)
        }

    /** A PCZT of a migration proposal, marked by one instance of the marks, as before a restart. */
    private suspend fun createPczt(requireTor: Boolean) {
        val proposal = Proposal.fromByteArray(byteArrayOf(0x10, 0x03))
        marks().markProposal(proposal, requireTor)
        marks().markPcztOf(proposal, PCZT)
    }

    private suspend fun assertProvingFails(encoder: TransactionEncoderImpl) {
        assertFailsWith<PcztException.AddProofsToPcztException> { encoder.addProofsToPczt(PCZT) }
        assertEquals(0, mockingDetails(backend).invocations.size)
    }

    /** With marks of its own over the same preferences: nothing is carried over in memory. */
    private fun encoder(requiredTorAvailable: Boolean = true) =
        TransactionEncoderImpl(
            backend = backend,
            saplingParamFetcher =
                SaplingParamFetcher(
                    saplingParamTool =
                        SaplingParamTool(
                            SaplingParamToolProperties(
                                listOf(
                                    SaplingParameters(
                                        folder.root,
                                        SaplingParamTool.SPEND_PARAM_FILE_NAME,
                                        1L,
                                        "unused"
                                    )
                                ),
                                folder.root,
                                folder.root
                            )
                        ),
                    backend = backend,
                    torHttpClientProvider = failingProvider { globalAttempts++ },
                    requiredTorHttpClientProvider =
                        failingProvider { requiredTorAttempts++ }.takeIf { requiredTorAvailable }
                ),
            repository = mock(DerivedDataRepository::class.java),
            pcztRequiresTor = marks()::pcztRequiresTor
        )

    private fun marks() = MigrationTransactionMarks(preferences, "1_pczt", pcztTransactionId = { TXID.byteArray })

    private fun failingProvider(onAttempt: () -> Unit): suspend () -> HttpClient =
        {
            onAttempt()
            throw IOException("Tor unavailable")
        }

    private class FakePreferenceProvider : PreferenceProvider {
        private val values = mutableMapOf<String, String?>()

        override suspend fun hasKey(key: PreferenceKey) = values.containsKey(key.key)

        override suspend fun putString(
            key: PreferenceKey,
            value: String?
        ) {
            values[key.key] = value
        }

        override suspend fun getString(key: PreferenceKey) = values[key.key]

        override fun observe(key: PreferenceKey): Flow<Unit> = emptyFlow()

        override suspend fun clearPreferences(): Boolean {
            values.clear()
            return true
        }
    }

    private companion object {
        val PCZT = Pczt(byteArrayOf(1))
        val TXID = FirstClassByteArray(ByteArray(32) { it.toByte() })
    }
}
