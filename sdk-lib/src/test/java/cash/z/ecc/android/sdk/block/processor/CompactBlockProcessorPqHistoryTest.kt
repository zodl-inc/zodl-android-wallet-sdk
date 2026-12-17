package cash.z.ecc.android.sdk.block.processor

import cash.z.ecc.android.sdk.block.processor.model.SyncingResult
import cash.z.ecc.android.sdk.exception.LightWalletException
import cash.z.ecc.android.sdk.internal.SaplingParamFetcher
import cash.z.ecc.android.sdk.internal.TypesafeBackend
import cash.z.ecc.android.sdk.internal.block.CompactBlockDownloader
import cash.z.ecc.android.sdk.internal.model.OutputStatusFilter
import cash.z.ecc.android.sdk.internal.model.TransactionDataRequest
import cash.z.ecc.android.sdk.internal.model.TransactionStatusFilter
import cash.z.ecc.android.sdk.internal.repository.DerivedDataRepository
import cash.z.ecc.android.sdk.internal.transaction.OutboundTransactionManager
import cash.z.ecc.android.sdk.internal.transaction.PendingSubmitPlanStore
import cash.z.ecc.android.sdk.internal.transaction.SubmitPlanExecutor
import cash.z.ecc.android.sdk.internal.transaction.TransactionSubmitter
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.RawTransaction
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.ZcashNetwork
import co.electriccoin.lightwallet.client.ServiceMode
import co.electriccoin.lightwallet.client.model.BlockHeightUnsafe
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import co.electriccoin.lightwallet.client.model.RawTransactionUnsafe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val PQ_LOOKUP_ADDRESS = "utest1pqonly"

private const val START_HEIGHT = 3_000_000L

private const val END_HEIGHT = 3_000_041L

private const val STORED_TRANSACTION_COUNT = 5L

/**
 * [CompactBlockProcessor.enhanceTransactionDetails] evaluates a post-quantum history request by storing the whole
 * response in the backend's order before it reports the request checked, and never fails the sync because the server
 * cannot answer it.
 */
class CompactBlockProcessorPqHistoryTest {
    private val request =
        TransactionDataRequest.TransactionsInvolvingAddress(
            address = PQ_LOOKUP_ADDRESS,
            startHeight = BlockHeight(START_HEIGHT),
            endHeight = BlockHeight(END_HEIGHT),
            requestAt = null,
            txStatusFilter = TransactionStatusFilter.Mined,
            outputStatusFilter = OutputStatusFilter.All,
            isPostQuantum = true
        )

    private val backend =
        mock(TypesafeBackend::class.java).also {
            `when`(it.network).thenReturn(ZcashNetwork.Testnet)
        }

    private val downloader = mock(CompactBlockDownloader::class.java)

    private val processor =
        CompactBlockProcessor(
            backend = backend,
            downloader = downloader,
            minimumHeight = ZcashNetwork.Testnet.saplingActivationHeight,
            repository = mock(DerivedDataRepository::class.java),
            txManager = mock(OutboundTransactionManager::class.java),
            sdkFlags = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false),
            saplingParamFetcher = mock(SaplingParamFetcher::class.java),
            pendingSubmitPlanStore = PendingSubmitPlanStore(),
            submitPlanExecutor = SubmitPlanExecutor(NoSubmitter)
        )

    @Test
    fun a_server_without_post_quantum_support_does_not_fail_the_sync(): Unit =
        runBlocking {
            `when`(backend.transactionDataRequests()).thenReturn(listOf(request))
            serverAnswers(
                flow {
                    throw LightWalletException.GetTAddressTransactionsException(
                        code = 3,
                        description = "invalid address",
                        cause = IllegalArgumentException("not a t-address")
                    )
                }
            )

            val results = enhance()

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), results)
            verify(backend, never()).notifyPqHistoryChecked(request)
        }

    @Test
    fun a_mainnet_post_quantum_request_never_reaches_the_server_or_the_backend(): Unit =
        runBlocking {
            `when`(backend.network).thenReturn(ZcashNetwork.Mainnet)
            `when`(backend.transactionDataRequests()).thenReturn(listOf(request))

            val results = enhance()

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), results)
            verifyNoInteractions(downloader)
            verify(backend, never()).notifyPqHistoryChecked(request)
            verify(backend, never()).orderForStorage(emptyList())
        }

    @Test
    fun the_response_is_stored_in_the_backend_order_before_the_request_is_reported_checked(): Unit =
        runBlocking {
            val spend = mined(byteArrayOf(2), START_HEIGHT + 1)
            val funding = mined(byteArrayOf(1), START_HEIGHT + 1)
            val stored = listOf(RawTransaction.new(spend), RawTransaction.new(funding))
            `when`(backend.transactionDataRequests()).thenReturn(listOf(request))
            `when`(backend.orderForStorage(stored)).thenReturn(stored.reversed())
            `when`(backend.decryptAndStoreTransaction(funding.data, BlockHeight(START_HEIGHT + 1)))
                .thenReturn(FirstClassByteArray(byteArrayOf(1)))
            `when`(backend.decryptAndStoreTransaction(spend.data, BlockHeight(START_HEIGHT + 1)))
                .thenReturn(FirstClassByteArray(byteArrayOf(2)))
            `when`(backend.notifyPqHistoryChecked(request)).thenReturn(true)
            serverAnswers(flowOf(spend, funding))

            val results = enhance()

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), results)
            val order = inOrder(backend)
            order.verify(backend).decryptAndStoreTransaction(funding.data, BlockHeight(START_HEIGHT + 1))
            order.verify(backend).decryptAndStoreTransaction(spend.data, BlockHeight(START_HEIGHT + 1))
            order.verify(backend).notifyPqHistoryChecked(request)
        }

    @Test
    fun a_failure_to_store_the_response_reports_nothing_checked(): Unit =
        runBlocking {
            val funding = mined(byteArrayOf(1), START_HEIGHT + 1)
            val stored = listOf(RawTransaction.new(funding))
            `when`(backend.transactionDataRequests()).thenReturn(listOf(request))
            `when`(backend.orderForStorage(stored)).thenReturn(stored)
            `when`(backend.decryptAndStoreTransaction(funding.data, BlockHeight(START_HEIGHT + 1)))
                .thenThrow(IllegalStateException("database is locked"))
            serverAnswers(flowOf(funding))

            val results = enhance()

            assertTrue(results.any { it is SyncingResult.EnhanceFailed })
            assertEquals(SyncingResult.EnhanceSuccess, results.last())
            verify(backend, never()).notifyPqHistoryChecked(request)
        }

    @Test
    fun a_recorded_request_is_looked_up_once_per_cycle(): Unit =
        runBlocking {
            `when`(backend.transactionDataRequests()).thenReturn(listOf(request))
            `when`(backend.orderForStorage(emptyList())).thenReturn(emptyList())
            `when`(backend.notifyPqHistoryChecked(request)).thenReturn(true)
            serverAnswers(emptyFlow())

            val results = enhance()

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), results)
            verify(downloader, times(1)).getTAddressTransactions(
                transparentAddress = PQ_LOOKUP_ADDRESS,
                blockHeightRange = BlockHeight(START_HEIGHT)..BlockHeight(END_HEIGHT - 1),
                serviceMode = ServiceMode.Direct
            )
            verify(backend, times(1)).notifyPqHistoryChecked(request)
        }

    private suspend fun serverAnswers(response: Flow<RawTransactionUnsafe>) {
        `when`(
            downloader.getTAddressTransactions(
                transparentAddress = PQ_LOOKUP_ADDRESS,
                blockHeightRange = BlockHeight(START_HEIGHT)..BlockHeight(END_HEIGHT - 1),
                serviceMode = ServiceMode.Direct
            )
        ).thenReturn(response)
    }

    private suspend fun enhance(): List<SyncingResult> {
        val repository = mock(DerivedDataRepository::class.java)
        `when`(repository.getTransactionCount()).thenReturn(STORED_TRANSACTION_COUNT)
        return processor
            .enhanceTransactionDetails(
                range = BlockHeight(START_HEIGHT)..BlockHeight(END_HEIGHT),
                repository = repository,
                backend = backend,
                downloader = downloader,
                sdkFlags = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false)
            ).toList()
    }

    private fun mined(
        data: ByteArray,
        height: Long
    ) = RawTransactionUnsafe.MainChain(data, BlockHeightUnsafe(height))

    private object NoSubmitter : TransactionSubmitter {
        override suspend fun submit(
            transaction: CreatedTransaction,
            endpoint: LightWalletEndpoint
        ): TransactionSubmitResult = TransactionSubmitResult.Success(transaction.txId)
    }
}
