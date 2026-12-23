package com.zodl.slipstream.internal.spend

import cash.z.ecc.android.sdk.internal.Backend
import cash.z.ecc.android.sdk.internal.model.ProposalUnsafe
import cash.z.ecc.android.sdk.internal.storage.preference.api.PreferenceProvider
import cash.z.ecc.android.sdk.internal.storage.preference.keys.EncryptedPreferenceKeys
import cash.z.ecc.android.sdk.internal.storage.preference.model.entry.PreferenceKey
import cash.z.ecc.android.sdk.internal.transaction.MigrationTransactionMarks
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.ZcashNetwork
import co.electriccoin.lightwallet.client.CombinedWalletClient
import com.zodl.slipstream.internal.SlipstreamEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The route [SlipstreamSpendService.addProofsToPczt] takes to fetch the Sapling parameters. */
class SlipstreamSpendServicePcztTorTest {
    private val preferences = FakePreferenceProvider()
    private val backend = mock(Backend::class.java)
    private var torDownloads = 0
    private var ordinaryDownloads = 0

    @Test
    fun aPcztThatRequiresTorFetchesTheParametersOverTor() =
        runBlocking {
            createPczt(requireTor = true)
            `when`(backend.addProofsToPczt(PCZT.toByteArray())).thenReturn(PROVEN)

            val proven = service(overTor = { torDownloads++ }).addProofsToPczt(PCZT)

            assertContentEquals(PROVEN, proven.toByteArray())
            assertEquals(1, torDownloads)
            assertEquals(0, ordinaryDownloads)
        }

    @Test
    fun aPcztThatDoesNotRequireTorTakesTheOrdinaryRoute() =
        runBlocking {
            createPczt(requireTor = false)
            `when`(backend.addProofsToPczt(PCZT.toByteArray())).thenReturn(PROVEN)

            service(overTor = { torDownloads++ }).addProofsToPczt(PCZT)

            assertEquals(0, torDownloads)
            assertEquals(1, ordinaryDownloads)
        }

    @Test
    fun whenTorFailsNothingIsDownloadedDirectlyOrProven() =
        runBlocking<Unit> {
            createPczt(requireTor = true)

            assertFailsWith<IOException> {
                service(overTor = { throw IOException("Tor unavailable") }).addProofsToPczt(PCZT)
            }

            assertNothingDownloadedOrProven()
        }

    @Test
    fun unreadableMarksDownloadAndProveNothing() =
        runBlocking<Unit> {
            createPczt(requireTor = true)
            preferences.putString(EncryptedPreferenceKeys.PENDING_SUBMIT_TOR_TRANSACTIONS.key, "version=2\nx=1")

            assertFailsWith<IllegalStateException> {
                service(overTor = { torDownloads++ }).addProofsToPczt(PCZT)
            }

            assertNothingDownloadedOrProven()
        }

    private fun assertNothingDownloadedOrProven() {
        assertEquals(0, torDownloads)
        assertEquals(0, ordinaryDownloads)
        assertEquals(0, mockingDetails(backend).invocations.size)
    }

    /** A PCZT of a migration proposal, marked by one instance of the marks, as before a restart. */
    private suspend fun createPczt(requireTor: Boolean) {
        val proposalUnsafe = mock(ProposalUnsafe::class.java)
        `when`(proposalUnsafe.totalFeeRequired()).thenReturn(1_000L)
        `when`(proposalUnsafe.toByteArray()).thenReturn(byteArrayOf(4, 2))
        val proposal = Proposal.fromUnsafe(proposalUnsafe)
        marks().markProposal(proposal, requireTor)
        marks().markPcztOf(proposal, PCZT)
    }

    /** With marks of its own over the same preferences: nothing is carried over in memory. */
    private fun service(overTor: suspend () -> Unit) =
        SlipstreamSpendService(
            backend = backend,
            walletClient = mock(CombinedWalletClient::class.java),
            engine = mock(SlipstreamEngine::class.java),
            sdkFlags = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false),
            network = ZcashNetwork.Mainnet,
            walletTip = { null },
            ensureSaplingParams = { ordinaryDownloads++ },
            readRawTransaction = { FirstClassByteArray(byteArrayOf()) },
            migrationMarks = marks(),
            ensureSaplingParamsOverTor = overTor
        )

    private fun marks() = MigrationTransactionMarks(preferences, "1_pczt", pcztTransactionId = { TXID })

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
        val PROVEN = byteArrayOf(2)
        val TXID = ByteArray(32) { it.toByte() }
    }
}
