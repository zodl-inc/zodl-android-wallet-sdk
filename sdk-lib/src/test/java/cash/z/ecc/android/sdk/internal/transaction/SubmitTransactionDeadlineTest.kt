package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.internal.SubmittabilityCheck
import cash.z.ecc.android.sdk.internal.fakeRawTransaction
import cash.z.ecc.android.sdk.internal.model.EncodedTransaction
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.mockito.invocation.Invocation
import org.mockito.stubbing.OngoingStubbing
import kotlin.coroutines.Continuation
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** The clock is the virtual time of the test, from [START]. */
@OptIn(ExperimentalCoroutinesApi::class)
class SubmitTransactionDeadlineTest {
    private val txId = FirstClassByteArray(ByteArray(32) { it.toByte() })
    private val raw = FirstClassByteArray(fakeRawTransaction(0L, 0L))
    private val success = TransactionSubmitResult.Success(txId)
    private val accepting: SubmittabilityCheck = { _, _ -> null }
    private val client = mock(CombinedWalletClient::class.java)

    @Test
    fun nothing_is_requested_from_5_minutes_before_the_deadline() =
        runTest {
            listOf(5.minutes, 1.minutes, Duration.ZERO, -(1.minutes)).forEach { left ->
                assertDeadlineRefusal(submit(left))
            }

            verifyNoInteractions(client)
        }

    @Test
    fun just_before_the_limit_and_without_a_deadline_the_transaction_is_sent() =
        runTest {
            answers()

            assertEquals(success, submit(5.minutes + 1.milliseconds))
            assertEquals(success, submit(null))
        }

    @Test
    fun the_limit_is_checked_again_after_a_slow_height_read() =
        runTest {
            answers()

            val result = submit(6.minutes) { null.also { delay(1.minutes) } }

            assertDeadlineRefusal(result)
            verify(client).getLatestBlockHeight(ServiceMode.Direct)
            verifyNotSent()
        }

    @Test
    fun a_height_read_that_never_ends_is_cut_off_and_nothing_is_sent() =
        runTest {
            answers()

            assertDeadlineRefusal(submit(6.minutes) { awaitCancellation() })

            assertEquals(3.minutes.inWholeMilliseconds, currentTime)
            verifyNotSent()
        }

    @Test
    fun a_send_still_running_3_minutes_before_the_deadline_is_a_transport_failure() =
        runTest {
            answers()
            `when`(client.submitTransaction(raw.byteArray, ServiceMode.Direct)).thenSuspend { awaitCancellation() }

            val result = submit(6.minutes)

            assertEquals(3.minutes.inWholeMilliseconds, currentTime)
            require(result is TransactionSubmitResult.Failure)
            assertTrue(result.grpcError)
            assertFalse(result.isSubmitDeadlinePassed)
            assertFalse(result.isExplicitServerAnswer())
        }

    @Test
    fun a_cancellation_of_the_caller_is_rethrown() =
        runTest {
            answers()
            `when`(client.submitTransaction(raw.byteArray, ServiceMode.Direct)).thenSuspend { awaitCancellation() }

            val submission = async { submit(6.minutes) }
            runCurrent()
            verify(client).submitTransaction(raw.byteArray, ServiceMode.Direct)
            submission.cancel()

            assertFailsWith<CancellationException> { submission.await() }
            assertEquals(0, currentTime)
        }

    @Test
    fun a_refusal_never_asks_whether_the_transaction_is_mined() {
        val refusal =
            TransactionSubmitResult.Failure(
                txId,
                false,
                TransactionSubmitResult.Failure.CODE_SUBMIT_DEADLINE_PASSED,
                "too late"
            )

        assertTrue(refusal.isLocalRefusal())
        assertFalse(refusal.isExplicitServerAnswer())
        assertEquals(TransactionSubmitResult.NotAttempted(txId), refusal.withoutDeadlineRefusal())
        assertEquals(success, success.withoutDeadlineRefusal())
    }

    @Test
    fun the_endpoint_submitter_applies_the_stored_deadline_on_both_routes() =
        runBlocking<Unit> {
            val endpoint = LightWalletEndpoint("localhost", 9067, false)
            val factory = mock(WalletClientFactory::class.java)
            `when`(factory.create(endpoint)).thenReturn(client)
            listOf(false, true).forEach { isTorRequired ->
                val submitter =
                    EndpointTransactionSubmitter(
                        walletClientFactory = factory,
                        torWalletClientFactory = factory,
                        sdkFlags = DIRECT,
                        network = ZcashNetwork.Mainnet,
                        requiresTor = { isTorRequired },
                        submitDeadline = { SubmitDeadline(START) { START }.takeIf { _ -> it == txId } },
                        walletTip = { null }
                    )

                assertDeadlineRefusal(submitter.submit(CreatedTransaction(txId, raw, null), endpoint))
            }

            verify(client, never()).getLatestBlockHeight(ServiceMode.Direct)
            verify(client, never()).getLatestBlockHeight(txId.submitGroup)
            verifyNotSent()
        }

    @Test
    fun the_transaction_manager_applies_the_stored_deadline() =
        runBlocking<Unit> {
            val manager =
                OutboundTransactionManagerImpl(
                    encoder = mock(TransactionEncoder::class.java),
                    walletClient = client,
                    sdkFlags = DIRECT,
                    network = ZcashNetwork.Mainnet,
                    submitDeadline = { SubmitDeadline(START) { START }.takeIf { _ -> it == txId } },
                    walletTip = { null }
                )

            assertDeadlineRefusal(manager.submit(EncodedTransaction(txId, raw, null)))

            verifyNoInteractions(client)
        }

    private suspend fun answers() {
        `when`(client.getLatestBlockHeight(ServiceMode.Direct)).thenReturn(Response.Success(BlockHeightUnsafe(100)))
        `when`(client.submitTransaction(raw.byteArray, ServiceMode.Direct))
            .thenReturn(Response.Success(SendResponseUnsafe(0, "")))
    }

    private suspend fun verifyNotSent() {
        verify(client, never()).submitTransaction(raw.byteArray, ServiceMode.Direct)
        verify(client, never()).submitTransaction(raw.byteArray, txId.submitGroup)
    }

    /** Submits with a deadline [left] from now, or with none. */
    private suspend fun TestScope.submit(
        left: Duration?,
        walletTip: suspend () -> Long? = { null }
    ): TransactionSubmitResult {
        val now = { START + currentTime.milliseconds }
        return client.submitTransaction(
            rawTransaction = raw,
            txId = txId,
            sdkFlags = DIRECT,
            network = ZcashNetwork.Mainnet,
            submittability = accepting,
            submitDeadline = left?.let { SubmitDeadline(now() + it, now) },
            walletTip = walletTip
        )
    }

    private fun assertDeadlineRefusal(result: TransactionSubmitResult) {
        assertIs<TransactionSubmitResult.Failure>(result)
        assertTrue(result.isSubmitDeadlinePassed)
        assertFalse(result.grpcError)
    }

    /** Answers a suspending call with [block], which may suspend. */
    @Suppress("UNCHECKED_CAST")
    private fun <T> OngoingStubbing<T>.thenSuspend(block: suspend () -> T) {
        thenAnswer { invocation ->
            val continuation = (invocation as Invocation).rawArguments.last() as Continuation<T>
            block.startCoroutineUninterceptedOrReturn(continuation)
        }
    }

    private companion object {
        val START = Instant.parse("2026-12-28T10:00:00Z")
        val DIRECT = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false)
    }
}
