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
import org.mockito.ArgumentMatchers.anyList
import org.mockito.Mockito.RETURNS_DEFAULTS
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

    /** The block ranges the server was asked for, by the lookups no test stubs. */
    private val asked = mutableListOf<ClosedRange<BlockHeight>>()

    /** The server's reply to a lookup no test stubs, by the block range it asks for. */
    private var server: (ClosedRange<BlockHeight>) -> Flow<RawTransactionUnsafe> = { emptyFlow() }

    private val downloader =
        mock(CompactBlockDownloader::class.java) { invocation ->
            if (invocation.method.name == "getTAddressTransactions") {
                val range = invocation.getArgument<ClosedRange<BlockHeight>>(1)
                asked += range
                server(range)
            } else {
                RETURNS_DEFAULTS.answer(invocation)
            }
        }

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

    @Test
    fun an_oversized_reply_is_asked_again_in_halves_and_the_piece_that_fits_is_recorded(): Unit =
        runBlocking {
            val piece = request.copy(endHeight = BlockHeight(START_HEIGHT + 10))
            `when`(backend.transactionDataRequests()).thenReturn(listOf(request))
            `when`(backend.orderForStorage(emptyList())).thenReturn(emptyList())
            `when`(backend.notifyPqHistoryChecked(piece)).thenReturn(true)
            server = { range ->
                if (range.endInclusive.value - range.start.value + 1 > 10) {
                    tinyTransactions(PQ_HISTORY_MAX_REPLY_TRANSACTIONS + 1)
                } else {
                    emptyFlow()
                }
            }

            val results = enhance()

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), results)
            assertEquals(
                listOf(
                    BlockHeight(START_HEIGHT)..BlockHeight(END_HEIGHT - 1),
                    BlockHeight(START_HEIGHT)..BlockHeight(START_HEIGHT + 19),
                    BlockHeight(START_HEIGHT)..BlockHeight(START_HEIGHT + 9)
                ),
                asked,
                "the 41 blocks, then their first 20, then their first 10"
            )
            verify(backend).notifyPqHistoryChecked(piece)
            verify(backend, never()).notifyPqHistoryChecked(request)
        }

    @Test
    fun a_long_request_is_fetched_one_window_per_cycle(): Unit =
        runBlocking {
            val end = BlockHeight(START_HEIGHT + 1_000)
            val firstWindowEnd = START_HEIGHT + PQ_HISTORY_WINDOW_BLOCKS
            val long = request.copy(endHeight = end)
            val rest = long.copy(startHeight = BlockHeight(firstWindowEnd))
            val firstWindow = long.copy(endHeight = BlockHeight(firstWindowEnd))
            val secondWindow = rest.copy(endHeight = BlockHeight(firstWindowEnd + PQ_HISTORY_WINDOW_BLOCKS))
            `when`(backend.transactionDataRequests()).thenReturn(listOf(long), listOf(rest))
            `when`(backend.orderForStorage(emptyList())).thenReturn(emptyList())
            `when`(backend.notifyPqHistoryChecked(firstWindow)).thenReturn(true)
            `when`(backend.notifyPqHistoryChecked(secondWindow)).thenReturn(true)

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), enhance())
            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), enhance())

            assertEquals(
                listOf(
                    BlockHeight(START_HEIGHT)..BlockHeight(firstWindowEnd - 1),
                    BlockHeight(firstWindowEnd)..BlockHeight(firstWindowEnd + PQ_HISTORY_WINDOW_BLOCKS - 1)
                ),
                asked,
                "each cycle asks for one window, the second from where the first ended"
            )
            val order = inOrder(backend)
            order.verify(backend).notifyPqHistoryChecked(firstWindow)
            order.verify(backend).notifyPqHistoryChecked(secondWindow)
            verify(backend, never()).notifyPqHistoryChecked(long)
        }

    @Test
    fun a_single_block_has_no_transaction_limit_and_is_recorded(): Unit =
        runBlocking {
            val oneBlock = request.copy(endHeight = BlockHeight(START_HEIGHT + 1))
            `when`(backend.transactionDataRequests()).thenReturn(listOf(oneBlock))
            var stored = 0
            `when`(backend.orderForStorage(anyList())).thenAnswer {
                stored = it.getArgument<List<RawTransaction>>(0).size
                emptyList<RawTransaction>()
            }
            `when`(backend.notifyPqHistoryChecked(oneBlock)).thenReturn(true)
            server = { tinyTransactions(PQ_HISTORY_MAX_REPLY_TRANSACTIONS + 1) }

            val results = enhance()

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), results)
            assertEquals(listOf(BlockHeight(START_HEIGHT)..BlockHeight(START_HEIGHT)), asked)
            assertEquals(PQ_HISTORY_MAX_REPLY_TRANSACTIONS + 1, stored, "the whole reply is ordered for storage")
            verify(backend).notifyPqHistoryChecked(oneBlock)
        }

    @Test
    fun a_reply_past_the_byte_limit_is_a_failure_that_records_nothing(): Unit =
        runBlocking {
            val twoBlocks = request.copy(endHeight = BlockHeight(START_HEIGHT + 2))
            `when`(backend.transactionDataRequests()).thenReturn(listOf(twoBlocks))
            server = {
                flow {
                    repeat(5) { emit(mined(ByteArray(1_000_000), START_HEIGHT)) }
                }
            }

            val results = enhance()

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), results)
            assertEquals(
                listOf(BlockHeight(START_HEIGHT)..BlockHeight(START_HEIGHT + 1)),
                asked,
                "a byte overflow is not split"
            )
            verify(backend, never()).notifyPqHistoryChecked(twoBlocks)
            verify(backend, never()).orderForStorage(emptyList())
        }

    @Test
    fun every_transaction_is_charged_at_least_the_minimum_size(): Unit =
        runBlocking {
            val limits =
                PqHistoryReplyLimits(
                    transactions = 10,
                    transactionBytes = PQ_HISTORY_MIN_TRANSACTION_BYTES,
                    bytesPerBlock = 2L * PQ_HISTORY_MIN_TRANSACTION_BYTES
                )

            assertEquals(2, (tinyTransactions(2).collectWithin(limits, 1) as PqHistoryReply.Complete).transactions.size)
            assertEquals(
                PqHistoryReply.TooManyBytes,
                tinyTransactions(3).collectWithin(limits, 1),
                "three 1-byte transactions count as 60 bytes"
            )
        }

    @Test
    fun a_transaction_larger_than_a_block_takes_the_reply_past_the_limits(): Unit =
        runBlocking {
            val oversized = mined(ByteArray(PQ_HISTORY_MAX_TRANSACTION_BYTES + 1), START_HEIGHT)

            assertEquals(
                PqHistoryReply.TooManyBytes,
                flowOf(oversized).collectWithin(PqHistoryReplyLimits.DEFAULT, 1)
            )
        }

    /** [count] mined transactions of one byte each. */
    private fun tinyTransactions(count: Int): Flow<RawTransactionUnsafe> =
        flow {
            repeat(count) { emit(mined(byteArrayOf(0), START_HEIGHT)) }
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
