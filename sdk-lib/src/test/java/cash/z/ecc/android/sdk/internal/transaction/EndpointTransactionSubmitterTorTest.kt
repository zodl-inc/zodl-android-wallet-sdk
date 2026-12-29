package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.util.WalletClientFactory
import co.electriccoin.lightwallet.client.CombinedWalletClient
import co.electriccoin.lightwallet.client.ServiceMode
import co.electriccoin.lightwallet.client.model.BlockHeightUnsafe
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import co.electriccoin.lightwallet.client.model.Response
import co.electriccoin.lightwallet.client.model.SendResponseUnsafe
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EndpointTransactionSubmitterTorTest {
    private val endpoint = LightWalletEndpoint("localhost", 9067, false)
    private val transaction =
        CreatedTransaction(
            txId = FirstClassByteArray(byteArrayOf(0x01)),
            raw = FirstClassByteArray(byteArrayOf(0x02)),
            expiryHeight = BlockHeight(1000)
        )
    private val torMode = ServiceMode.Group("submit-01")
    private val regularFactory = mock(WalletClientFactory::class.java)
    private val torFactory = mock(WalletClientFactory::class.java)
    private val client = mock(CombinedWalletClient::class.java)

    @Test
    fun a_transaction_requiring_tor_is_sent_in_tor_mode_with_global_tor_off() =
        runBlocking {
            stubClient(torFactory, torMode)

            val result = submitter(requiresTor = true).submit(transaction, endpoint)

            assertIs<TransactionSubmitResult.Success>(result)
            verify(client).getLatestBlockHeight(torMode)
            verify(client).submitTransaction(transaction.raw.byteArray, torMode)
            verifyNoInteractions(regularFactory)
        }

    @Test
    fun a_refused_transaction_requiring_tor_is_verified_in_tor_mode_with_global_tor_off() =
        runBlocking {
            stubClient(torFactory, torMode)
            `when`(client.submitTransaction(transaction.raw.byteArray, torMode))
                .thenReturn(Response.Success(SendResponseUnsafe(-25, "refused")))
            `when`(client.fetchTransaction(transaction.txId.byteArray, torMode))
                .thenReturn(Response.Failure.OverTor(cause = IOException("verification failed")))

            val result = submitter(requiresTor = true).submit(transaction, endpoint)

            assertIs<TransactionSubmitResult.Failure>(result)
            verify(client).getLatestBlockHeight(torMode)
            verify(client).submitTransaction(transaction.raw.byteArray, torMode)
            verify(client).fetchTransaction(transaction.txId.byteArray, torMode)
            // The submission's group is released once it is done.
            verify(client).closeGroup(torMode)
            verify(client).dispose()
            verifyNoMoreInteractions(client)
            verifyNoInteractions(regularFactory)
        }

    @Test
    fun a_tor_failure_is_reported_and_nothing_is_sent_directly() =
        runBlocking {
            `when`(torFactory.create(endpoint)).thenReturn(client)
            `when`(client.getLatestBlockHeight(torMode))
                .thenReturn(Response.Failure.OverTor(cause = IOException("bootstrap failed")))

            val result = submitter(requiresTor = true).submit(transaction, endpoint)

            assertTrue(assertIs<TransactionSubmitResult.Failure>(result).isTorFailure)
            verify(client).getLatestBlockHeight(torMode)
            verify(client).closeGroup(torMode)
            verify(client).dispose()
            verifyNoMoreInteractions(client)
            verifyNoInteractions(regularFactory)
        }

    @Test
    fun a_transaction_requiring_tor_is_not_sent_without_a_tor_factory() =
        runBlocking {
            val result = submitter(requiresTor = true, torClientFactory = null).submit(transaction, endpoint)

            assertTrue(assertIs<TransactionSubmitResult.Failure>(result).isTorFailure)
            verifyNoInteractions(regularFactory)
        }

    @Test
    fun nothing_is_sent_when_the_requirement_cannot_be_read() {
        val submitter =
            EndpointTransactionSubmitter(
                walletClientFactory = regularFactory,
                torWalletClientFactory = torFactory,
                sdkFlags = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false),
                network = ZcashNetwork.Testnet,
                requiresTor = { throw IllegalStateException("unreadable") },
                submitDeadline = { null },
                walletTip = { null }
            )

        assertFailsWith<IllegalStateException> {
            runBlocking { submitter.submit(transaction, endpoint) }
        }
        verifyNoInteractions(regularFactory, torFactory)
    }

    @Test
    fun an_ordinary_transaction_keeps_the_global_routing() =
        runBlocking {
            stubClient(regularFactory, ServiceMode.Direct)

            val result = submitter(requiresTor = false).submit(transaction, endpoint)

            assertIs<TransactionSubmitResult.Success>(result)
            verify(client).submitTransaction(transaction.raw.byteArray, ServiceMode.Direct)
            verifyNoInteractions(torFactory)
        }

    private suspend fun stubClient(
        factory: WalletClientFactory,
        serviceMode: ServiceMode
    ) {
        `when`(factory.create(endpoint)).thenReturn(client)
        `when`(client.getLatestBlockHeight(serviceMode)).thenReturn(Response.Success(BlockHeightUnsafe(100)))
        `when`(client.submitTransaction(transaction.raw.byteArray, serviceMode))
            .thenReturn(Response.Success(SendResponseUnsafe(0, "")))
    }

    private fun submitter(
        requiresTor: Boolean,
        torClientFactory: WalletClientFactory? = torFactory
    ) = EndpointTransactionSubmitter(
        walletClientFactory = regularFactory,
        torWalletClientFactory = torClientFactory,
        sdkFlags = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false),
        network = ZcashNetwork.Testnet,
        requiresTor = { requiresTor },
        submitDeadline = { null },
        walletTip = { null }
    )
}
