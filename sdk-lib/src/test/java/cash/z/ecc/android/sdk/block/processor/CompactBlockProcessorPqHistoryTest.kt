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
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.mockito.invocation.InvocationOnMock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val PQ_LOOKUP_ADDRESS = "utest1pqonly"

private const val START_HEIGHT = 3_000_000L

private const val END_HEIGHT = 3_000_041L

private const val STORED_TRANSACTION_COUNT = 5L

/** The span of one history window, as librustzcash caps a request: one default expiry interval plus one block. */
private const val WINDOW = 41L

/** The windows of the receiver's history in the catch-up tests: more than two passes' worth. */
private const val WINDOWS = 1_200L

/** The windows evaluated in one pass; matches the processor's cap. */
private const val WINDOWS_PER_PASS = 500

/** The windows whose range ends below NU8 activation in the pre-NU8 test. */
private const val WINDOWS_BEFORE_NU8 = 30L

/** The windows after NU8 activation in the pre-NU8 test. */
private const val WINDOWS_AFTER_NU8 = 5L

/** The window whose lookup fails in the failure test, counted from zero. */
private const val FAILING_WINDOW = 2L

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
    fun an_old_birthday_reaches_the_tip_within_a_bounded_number_of_passes(): Unit =
        runBlocking {
            val chain = PqHistoryChain(tip = START_HEIGHT + WINDOW * WINDOWS - 1)
            val processor = chain.processor(nu8 = null)

            val passes = mutableListOf<Int>()
            while (chain.pending() && passes.size <= WINDOWS.toInt()) {
                passes += chain.enhance(processor)
            }

            assertEquals(listOf(WINDOWS_PER_PASS, WINDOWS_PER_PASS, (WINDOWS - 2 * WINDOWS_PER_PASS).toInt()), passes)
            assertEquals(WINDOWS.toInt(), chain.serverLookups)
            assertEquals(null, chain.nextRequest())
        }

    @Test
    fun a_pass_evaluates_no_more_windows_than_the_cap(): Unit =
        runBlocking {
            val chain = PqHistoryChain(tip = START_HEIGHT + WINDOW * WINDOWS - 1)

            val checked = chain.enhance(chain.processor(nu8 = null))

            assertEquals(WINDOWS_PER_PASS, checked)
            assertEquals(WINDOWS_PER_PASS, chain.serverLookups)
            assertEquals(BlockHeight(START_HEIGHT + WINDOW * WINDOWS_PER_PASS), chain.nextRequest()?.startHeight)
        }

    @Test
    fun ranges_before_nu8_are_reported_checked_without_asking_the_server(): Unit =
        runBlocking {
            val nu8 = BlockHeight(START_HEIGHT + WINDOW * WINDOWS_BEFORE_NU8)
            val chain = PqHistoryChain(tip = START_HEIGHT + WINDOW * (WINDOWS_BEFORE_NU8 + WINDOWS_AFTER_NU8) - 1)

            val checked = chain.enhance(chain.processor(nu8 = nu8))

            assertEquals((WINDOWS_BEFORE_NU8 + WINDOWS_AFTER_NU8).toInt(), checked)
            assertEquals(WINDOWS_AFTER_NU8.toInt(), chain.serverLookups, "only the windows from NU8 on are looked up")
            assertTrue(chain.lookedUpStarts.all { it >= nu8 }, "no range below NU8 reached the server")
            assertEquals(null, chain.nextRequest())
        }

    @Test
    fun a_failure_mid_loop_stops_the_loop_without_reporting_the_window(): Unit =
        runBlocking {
            val chain =
                PqHistoryChain(
                    tip = START_HEIGHT + WINDOW * WINDOWS - 1,
                    failingStart = BlockHeight(START_HEIGHT + WINDOW * FAILING_WINDOW)
                )

            val results = chain.enhanceResults(chain.processor(nu8 = null))

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), results)
            assertEquals(FAILING_WINDOW.toInt(), chain.notified)
            assertEquals(FAILING_WINDOW.toInt() + 1, chain.serverLookups, "the loop stops at the failing window")
            assertEquals(BlockHeight(START_HEIGHT + WINDOW * FAILING_WINDOW), chain.nextRequest()?.startHeight)
        }

    /**
     * A receiver whose history librustzcash requests one [WINDOW] at a time from [START_HEIGHT] up to [tip], as
     * `history_requests` does: the pending request starts where the recorded history ends, and a reported window
     * advances it. The server finds nothing, and fails the lookup of the window starting at [failingStart].
     */
    private class PqHistoryChain(
        private val tip: Long,
        private val failingStart: BlockHeight? = null
    ) {
        private var historyEnd = START_HEIGHT

        var notified = 0
            private set

        val lookedUpStarts = mutableListOf<BlockHeight>()

        val serverLookups: Int
            get() = lookedUpStarts.size

        private val backend: TypesafeBackend =
            mock(TypesafeBackend::class.java) { invocation ->
                when (invocation.method.name) {
                    "getNetwork" -> ZcashNetwork.Testnet
                    "transactionDataRequests" -> listOfNotNull(nextRequest())
                    "orderForStorage" -> invocation.getArgument<List<RawTransaction>>(0)
                    "notifyPqHistoryChecked" -> notify(invocation)
                    else -> RETURNS_DEFAULTS.answer(invocation)
                }
            }

        private val downloader: CompactBlockDownloader =
            mock(CompactBlockDownloader::class.java) { invocation ->
                if (invocation.method.name == "getTAddressTransactions") {
                    lookUp(invocation)
                } else {
                    RETURNS_DEFAULTS.answer(invocation)
                }
            }

        fun pending(): Boolean = nextRequest() != null

        fun nextRequest(): TransactionDataRequest.TransactionsInvolvingAddress? =
            if (historyEnd > tip) {
                null
            } else {
                TransactionDataRequest.TransactionsInvolvingAddress(
                    address = PQ_LOOKUP_ADDRESS,
                    startHeight = BlockHeight(historyEnd),
                    endHeight = BlockHeight(minOf(historyEnd + WINDOW - 1, tip) + 1),
                    requestAt = null,
                    txStatusFilter = TransactionStatusFilter.Mined,
                    outputStatusFilter = OutputStatusFilter.All,
                    isPostQuantum = true
                )
            }

        fun processor(nu8: BlockHeight?) =
            CompactBlockProcessor(
                backend = backend,
                downloader = downloader,
                minimumHeight = ZcashNetwork.Testnet.saplingActivationHeight,
                repository = mock(DerivedDataRepository::class.java),
                txManager = mock(OutboundTransactionManager::class.java),
                sdkFlags = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false),
                saplingParamFetcher = mock(SaplingParamFetcher::class.java),
                pendingSubmitPlanStore = PendingSubmitPlanStore(),
                submitPlanExecutor = SubmitPlanExecutor(NoSubmitter),
                nu8ActivationHeight = { nu8 }
            )

        /** Runs one enhancement cycle and returns the number of windows it reported checked. */
        suspend fun enhance(processor: CompactBlockProcessor): Int {
            val before = notified
            enhanceResults(processor)
            return notified - before
        }

        suspend fun enhanceResults(processor: CompactBlockProcessor): List<SyncingResult> {
            val repository = mock(DerivedDataRepository::class.java)
            `when`(repository.getTransactionCount()).thenReturn(STORED_TRANSACTION_COUNT)
            return processor
                .enhanceTransactionDetails(
                    range = BlockHeight(START_HEIGHT)..BlockHeight(tip),
                    repository = repository,
                    backend = backend,
                    downloader = downloader,
                    sdkFlags = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false)
                ).toList()
        }

        private fun notify(invocation: InvocationOnMock): Boolean {
            val request = invocation.getArgument<TransactionDataRequest.TransactionsInvolvingAddress>(0)
            if (request.startHeight.value != historyEnd) return false
            historyEnd = requireNotNull(request.endHeight).value
            notified++
            return true
        }

        private fun lookUp(invocation: InvocationOnMock): Flow<RawTransactionUnsafe> {
            val range = invocation.getArgument<ClosedRange<BlockHeight>>(1)
            lookedUpStarts += range.start
            return if (range.start == failingStart) {
                flow {
                    throw LightWalletException.GetTAddressTransactionsException(
                        code = 14,
                        description = "unavailable",
                        cause = IllegalStateException("connection reset")
                    )
                }
            } else {
                emptyFlow()
            }
        }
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
