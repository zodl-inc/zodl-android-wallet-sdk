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
import org.mockito.Mockito.`when`
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val TPQ_LOOKUP_ADDRESS = "utest1pqonly"

private const val START_HEIGHT = 3_000_000L

private const val END_HEIGHT = 3_000_041L

private const val STORED_TRANSACTION_COUNT = 5L

/**
 * [CompactBlockProcessor.enhanceTransactionDetails] evaluates a post-quantum history request by storing the whole
 * response in the backend's order before it reports the request checked, and never fails the sync because the server
 * cannot answer it.
 */
class CompactBlockProcessorTPQHistoryTest {
    private val request =
        TransactionDataRequest.TransactionsInvolvingAddress(
            address = TPQ_LOOKUP_ADDRESS,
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
            verify(backend, never()).notifyTPQHistoryChecked(request)
        }

    @Test
    fun a_mainnet_post_quantum_request_is_looked_up_and_recorded_like_any_other(): Unit =
        runBlocking {
            `when`(backend.network).thenReturn(ZcashNetwork.Mainnet)
            val funding = mined(byteArrayOf(1), START_HEIGHT + 1)
            val stored = listOf(RawTransaction.new(funding))
            `when`(backend.transactionDataRequests()).thenReturn(listOf(request))
            `when`(backend.orderForStorage(stored)).thenReturn(stored)
            `when`(backend.decryptAndStoreTransaction(funding.data, BlockHeight(START_HEIGHT + 1)))
                .thenReturn(FirstClassByteArray(byteArrayOf(1)))
            `when`(backend.notifyTPQHistoryChecked(request)).thenReturn(true)
            serverAnswers(flowOf(funding))

            val results = enhance()

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), results)
            verify(backend).decryptAndStoreTransaction(funding.data, BlockHeight(START_HEIGHT + 1))
            verify(backend).notifyTPQHistoryChecked(request)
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
            `when`(backend.notifyTPQHistoryChecked(request)).thenReturn(true)
            serverAnswers(flowOf(spend, funding))

            val results = enhance()

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), results)
            val order = inOrder(backend)
            order.verify(backend).decryptAndStoreTransaction(funding.data, BlockHeight(START_HEIGHT + 1))
            order.verify(backend).decryptAndStoreTransaction(spend.data, BlockHeight(START_HEIGHT + 1))
            order.verify(backend).notifyTPQHistoryChecked(request)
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
            verify(backend, never()).notifyTPQHistoryChecked(request)
        }

    @Test
    fun a_recorded_request_is_looked_up_once_per_cycle(): Unit =
        runBlocking {
            `when`(backend.transactionDataRequests()).thenReturn(listOf(request))
            `when`(backend.orderForStorage(emptyList())).thenReturn(emptyList())
            `when`(backend.notifyTPQHistoryChecked(request)).thenReturn(true)
            serverAnswers(emptyFlow())

            val results = enhance()

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), results)
            verify(downloader, times(1)).getTAddressTransactions(
                transparentAddress = TPQ_LOOKUP_ADDRESS,
                blockHeightRange = BlockHeight(START_HEIGHT)..BlockHeight(END_HEIGHT - 1),
                serviceMode = ServiceMode.Direct
            )
            verify(backend, times(1)).notifyTPQHistoryChecked(request)
        }

    @Test
    fun an_oversized_reply_is_asked_again_in_halves_and_the_piece_that_fits_is_recorded(): Unit =
        runBlocking {
            val piece = request.copy(endHeight = BlockHeight(START_HEIGHT + 10))
            `when`(backend.transactionDataRequests()).thenReturn(listOf(request))
            `when`(backend.orderForStorage(emptyList())).thenReturn(emptyList())
            `when`(backend.notifyTPQHistoryChecked(piece)).thenReturn(true)
            server = { range ->
                if (range.endInclusive.value - range.start.value + 1 > 10) {
                    tinyTransactions(TPQ_HISTORY_MAX_REPLY_TRANSACTIONS + 1)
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
            verify(backend).notifyTPQHistoryChecked(piece)
            verify(backend, never()).notifyTPQHistoryChecked(request)
        }

    @Test
    fun a_long_request_is_fetched_as_consecutive_windows_in_one_cycle(): Unit =
        runBlocking {
            val chain = TPQHistoryChain(end = START_HEIGHT + 1_000)

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), enhance(chain.backend))

            val windows = (0 until 9).map { START_HEIGHT + it * TPQ_HISTORY_WINDOW_BLOCKS }
            assertEquals(
                windows.map { BlockHeight(it)..BlockHeight(minOf(it + TPQ_HISTORY_WINDOW_BLOCKS, chain.end) - 1) },
                asked,
                "consecutive windows, each from where librustzcash says the history was last checked"
            )
            assertEquals(
                windows.map { BlockHeight(it) to BlockHeight(minOf(it + TPQ_HISTORY_WINDOW_BLOCKS, chain.end)) },
                chain.notified,
                "each window is recorded, in order"
            )
            assertEquals(chain.end, chain.historyEnd)
        }

    @Test
    fun a_failed_round_stops_the_rounds_and_keeps_the_windows_before_it(): Unit =
        runBlocking {
            val failingStart = START_HEIGHT + 2 * TPQ_HISTORY_WINDOW_BLOCKS
            val chain = TPQHistoryChain(end = START_HEIGHT + 1_000)
            server = { range ->
                if (range.start.value == failingStart) {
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

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), enhance(chain.backend))

            assertEquals(3, asked.size, "no round after the failing third one")
            assertEquals(2, chain.notified.size, "the two windows before the failure stay recorded")
            assertEquals(failingStart, chain.historyEnd)
        }

    @Test
    fun the_rounds_of_one_cycle_are_capped(): Unit =
        runBlocking {
            val rounds = 500
            val chain = TPQHistoryChain(end = START_HEIGHT + (rounds + 10L) * TPQ_HISTORY_WINDOW_BLOCKS)

            enhance(chain.backend)

            assertEquals(rounds, asked.size)
            assertEquals(rounds, chain.notified.size)
            assertEquals(START_HEIGHT + rounds.toLong() * TPQ_HISTORY_WINDOW_BLOCKS, chain.historyEnd)
        }

    /**
     * A backend whose receiver's history librustzcash requests from where it was last checked up to [end], as
     * `history_requests` does since zcash/librustzcash#3735; a notified piece that starts there advances it.
     */
    private class TPQHistoryChain(
        val end: Long
    ) {
        var historyEnd = START_HEIGHT
            private set

        val notified = mutableListOf<Pair<BlockHeight, BlockHeight>>()

        val backend: TypesafeBackend =
            mock(TypesafeBackend::class.java) { invocation ->
                when (invocation.method.name) {
                    "getNetwork" -> ZcashNetwork.Testnet
                    "transactionDataRequests" -> listOfNotNull(pending())
                    "orderForStorage" -> invocation.getArgument<List<RawTransaction>>(0)
                    "notifyTPQHistoryChecked" -> notify(invocation.getArgument(0))
                    else -> RETURNS_DEFAULTS.answer(invocation)
                }
            }

        private fun pending(): TransactionDataRequest.TransactionsInvolvingAddress? =
            if (historyEnd >= end) {
                null
            } else {
                TransactionDataRequest.TransactionsInvolvingAddress(
                    address = TPQ_LOOKUP_ADDRESS,
                    startHeight = BlockHeight(historyEnd),
                    endHeight = BlockHeight(end),
                    requestAt = null,
                    txStatusFilter = TransactionStatusFilter.Mined,
                    outputStatusFilter = OutputStatusFilter.All,
                    isPostQuantum = true
                )
            }

        private fun notify(piece: TransactionDataRequest.TransactionsInvolvingAddress): Boolean {
            if (piece.startHeight.value != historyEnd) return false
            val pieceEnd = requireNotNull(piece.endHeight)
            notified += piece.startHeight to pieceEnd
            historyEnd = pieceEnd.value
            return true
        }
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
            `when`(backend.notifyTPQHistoryChecked(oneBlock)).thenReturn(true)
            server = { tinyTransactions(TPQ_HISTORY_MAX_REPLY_TRANSACTIONS + 1) }

            val results = enhance()

            assertEquals(listOf<SyncingResult>(SyncingResult.EnhanceSuccess), results)
            assertEquals(listOf(BlockHeight(START_HEIGHT)..BlockHeight(START_HEIGHT)), asked)
            assertEquals(TPQ_HISTORY_MAX_REPLY_TRANSACTIONS + 1, stored, "the whole reply is ordered for storage")
            verify(backend).notifyTPQHistoryChecked(oneBlock)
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
            verify(backend, never()).notifyTPQHistoryChecked(twoBlocks)
            verify(backend, never()).orderForStorage(emptyList())
        }

    @Test
    fun every_transaction_is_charged_at_least_the_minimum_size(): Unit =
        runBlocking {
            val limits =
                TPQHistoryReplyLimits(
                    transactions = 10,
                    transactionBytes = TPQ_HISTORY_MIN_TRANSACTION_BYTES,
                    bytesPerBlock = 2L * TPQ_HISTORY_MIN_TRANSACTION_BYTES
                )

            assertEquals(
                2,
                (tinyTransactions(2).collectWithin(limits, 1) as TPQHistoryReply.Complete).transactions.size
            )
            assertEquals(
                TPQHistoryReply.TooManyBytes,
                tinyTransactions(3).collectWithin(limits, 1),
                "three 1-byte transactions count as 60 bytes"
            )
        }

    @Test
    fun a_transaction_larger_than_a_block_takes_the_reply_past_the_limits(): Unit =
        runBlocking {
            val oversized = mined(ByteArray(TPQ_HISTORY_MAX_TRANSACTION_BYTES + 1), START_HEIGHT)

            assertEquals(
                TPQHistoryReply.TooManyBytes,
                flowOf(oversized).collectWithin(TPQHistoryReplyLimits.DEFAULT, 1)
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
                transparentAddress = TPQ_LOOKUP_ADDRESS,
                blockHeightRange = BlockHeight(START_HEIGHT)..BlockHeight(END_HEIGHT - 1),
                serviceMode = ServiceMode.Direct
            )
        ).thenReturn(response)
    }

    private suspend fun enhance(backend: TypesafeBackend = this.backend): List<SyncingResult> {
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
