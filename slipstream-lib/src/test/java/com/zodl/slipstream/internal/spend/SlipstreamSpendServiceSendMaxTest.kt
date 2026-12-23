package com.zodl.slipstream.internal.spend

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.exception.proposalTooLargeReason
import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.internal.Backend
import cash.z.ecc.android.sdk.internal.jni.ProposalInsufficientFundsException
import cash.z.ecc.android.sdk.internal.jni.ProposalRejectedException
import cash.z.ecc.android.sdk.internal.model.ProposalUnsafe
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.MemoContent
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.RecipientAddress
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.TransactionSizeBound
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.ZcashNetwork
import co.electriccoin.lightwallet.client.CombinedWalletClient
import com.zodl.slipstream.internal.SlipstreamEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.mockito.ArgumentMatchers
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * [SlipstreamSpendService.proposeSendMax]: the account's whole spendable balance through the backend's own send-max
 * call, with the failure mapping the upstream `TransactionEncoderImpl.proposeSendMax` applies - the typed
 * [ProposalInsufficientFundsException] (or an insufficient-funds text) becomes
 * [TransactionEncoderException.InsufficientFundsException], anything else
 * [TransactionEncoderException.ProposalFromParametersException], and a cancellation stays itself.
 *
 * Conventions follow [SlipstreamSpendServiceErrorMappingTest]: plain Mockito with exact-argument stubs, JUnit4 and
 * `runBlocking`.
 */
class SlipstreamSpendServiceSendMaxTest {
    private val account = Account.new(AccountUuid.new(ByteArray(ACCOUNT_UUID_SIZE)))

    private val recipient =
        mock(RecipientAddress::class.java).also {
            `when`(it.encoding).thenReturn(RECIPIENT)
        }

    @Test
    fun proposesTheWholeSpendableBalanceToTheRecipient() =
        runBlocking<Unit> {
            val backend = mock(Backend::class.java)
            val proposalUnsafe = mock(ProposalUnsafe::class.java)
            `when`(proposalUnsafe.totalFeeRequired()).thenReturn(FEE)
            `when`(backend.proposeSendMaxTransfer(account.accountUuid.value, RECIPIENT, null))
                .thenReturn(proposalUnsafe)

            val proposal = service(backend).proposeSendMax(account, recipient, null)

            assertSame(proposalUnsafe, proposal.toUnsafe())
            assertEquals(Zatoshi(FEE), proposal.totalFeeRequired())
        }

    @Test
    fun passesTheSizeBoundToTheBackendInItsEncoding() =
        runBlocking<Unit> {
            val backend = mock(Backend::class.java)
            val proposalUnsafe = mock(ProposalUnsafe::class.java)
            val bound = TransactionSizeBound(maxShieldedActions = 75)
            var passed: LongArray? = null
            `when`(backend.proposeSendMaxTransfer(anyArg(), anyArg(), anyArg(), anyArg()))
                .thenAnswer { invocation ->
                    passed = invocation.getArgument(3)
                    proposalUnsafe
                }

            val proposal = service(backend).proposeSendMax(account, recipient, null, bound)

            assertSame(proposalUnsafe, proposal.toUnsafe())
            assertContentEquals(longArrayOf(-1, 75, -1, -1, -1, -1, -1, -1), passed)
        }

    @Test
    fun passesTheMemoAsItsBytes() =
        runBlocking<Unit> {
            val backend = mock(Backend::class.java)
            val memo = MemoContent.fromString("Gift Card")
            val memoBytes = memo.asMemoBytes().bytes.byteArray
            val proposalUnsafe = mock(ProposalUnsafe::class.java)
            `when`(proposalUnsafe.totalFeeRequired()).thenReturn(FEE)
            `when`(backend.proposeSendMaxTransfer(account.accountUuid.value, RECIPIENT, memoBytes))
                .thenReturn(proposalUnsafe)

            val proposal = service(backend).proposeSendMax(account, recipient, memo)

            assertSame(proposalUnsafe, proposal.toUnsafe())
        }

    @Test
    fun anEmptyWalletIsInsufficientFunds() {
        val refusal = ProposalInsufficientFundsException("nothing spendable")

        val exception = assertIs<TransactionEncoderException.InsufficientFundsException>(sendMaxFailure(refusal))

        assertSame(refusal, exception.rootCause)
    }

    @Test
    fun aBalanceBelowTheFeeReportedAsTextIsInsufficientFunds() {
        val refusal = RuntimeException("Insufficient balance (have 5000, need 10000 including fee)")

        val exception = assertIs<TransactionEncoderException.InsufficientFundsException>(sendMaxFailure(refusal))

        assertSame(refusal, exception.rootCause)
    }

    @Test
    fun aTooLargeTransactionIsATooLargeProposal() {
        val refusal = ProposalRejectedException(ProposalRejectedException.TRANSACTION_TOO_LARGE)

        val exception = assertIs<TransactionEncoderException.ProposalTooLargeException>(sendMaxFailure(refusal))

        assertSame(refusal, exception.rootCause)
    }

    @Test
    fun aMemoToATransparentRecipientIsARecipientThatCannotReceiveAMemo() {
        val refusal = ProposalRejectedException(ProposalRejectedException.TRANSPARENT_MEMO)

        val exception =
            assertIs<TransactionEncoderException.ProposalRecipientCannotReceiveMemoException>(sendMaxFailure(refusal))

        assertSame(refusal, exception.rootCause)
    }

    @Test
    fun anUnpayableRecipientIsAnUnsupportedRecipient() {
        val refusal = ProposalRejectedException(ProposalRejectedException.UNSUPPORTED_ADDRESS)

        val exception =
            assertIs<TransactionEncoderException.ProposalUnsupportedRecipientException>(sendMaxFailure(refusal))

        assertSame(refusal, exception.rootCause)
    }

    @Test
    fun aWalletThatMustSyncIsASyncRequiredFailure() {
        val refusal = ProposalRejectedException(ProposalRejectedException.SYNC_REQUIRED)

        val exception = assertIs<TransactionEncoderException.ProposalSyncRequiredException>(sendMaxFailure(refusal))

        assertSame(refusal, exception.rootCause)
    }

    @Test
    fun anyOtherFailureIsAParametersProposalFailure() {
        val refusal = RuntimeException("the database is locked")

        val exception = assertIs<TransactionEncoderException.ProposalFromParametersException>(sendMaxFailure(refusal))

        assertSame(refusal, exception.rootCause)
    }

    @Test
    fun aCancellationTravelsAsItself() {
        val cancellation = CancellationException("cancelled")

        assertSame(cancellation, sendMaxFailure(cancellation))
    }

    @Test
    fun proposingNeverTouchesTheEngineOrTheSaplingParameters() =
        runBlocking<Unit> {
            val backend = mock(Backend::class.java)
            val engine = mock(SlipstreamEngine::class.java)
            val proposalUnsafe = mock(ProposalUnsafe::class.java)
            `when`(proposalUnsafe.totalFeeRequired()).thenReturn(FEE)
            `when`(backend.proposeSendMaxTransfer(account.accountUuid.value, RECIPIENT, null))
                .thenReturn(proposalUnsafe)
            var ensured = false

            service(backend, engine) { ensured = true }.proposeSendMax(account, recipient, null)

            verifyNoInteractions(engine)
            assertEquals(false, ensured)
        }

    @Test
    fun sendingAnOrchardOnlyProposalNeverFetchesTheSaplingParameters() =
        runBlocking<Unit> {
            val send = Send(requiresSapling = false)
            `when`(send.backendCreation())
                .thenReturn(emptyList())
            var ensured = 0

            service(send.backend) { ensured++ }
                .createProposedTransactions(send.proposal, send.account, send.seed)
                .toList()

            assertEquals(0, ensured)
        }

    @Test
    fun sendingASaplingProposalFetchesTheSaplingParametersOnceBeforeCreating() =
        runBlocking<Unit> {
            val send = Send(requiresSapling = true)
            val steps = mutableListOf<String>()
            `when`(send.backendCreation()).thenAnswer {
                steps += "create"
                emptyList<ByteArray>()
            }

            service(send.backend) { steps += "ensure" }
                .createProposedTransactions(send.proposal, send.account, send.seed)
                .toList()

            assertEquals(listOf("ensure", "create"), steps)
        }

    @Test
    fun creatingATooLargeTransactionFailsExactlyAsTheBackendThrewIt() =
        runBlocking<Unit> {
            val send = Send(requiresSapling = false)
            val reason = ProposalRejectedException(ProposalRejectedException.TRANSACTION_TOO_LARGE)
            val failure =
                RuntimeException("Error while creating transactions: too large").apply { addSuppressed(reason) }
            `when`(send.backendCreation()).thenThrow(failure)

            val exception =
                assertFailsWith<RuntimeException> {
                    service(send.backend).createProposedTransactions(send.proposal, send.account, send.seed).toList()
                }

            assertSame(failure, exception)
            assertSame(reason, exception.proposalTooLargeReason()?.rootCause)
        }

    @Test
    fun aFailedSaplingParameterFetchFailsTheSendBeforeAnythingIsCreated() =
        runBlocking<Unit> {
            val send = Send(requiresSapling = true)
            val failure = IOException("download.z.cash unreachable")

            val thrown =
                assertFailsWith<IOException> {
                    service(send.backend) { throw failure }
                        .createProposedTransactions(send.proposal, send.account, send.seed)
                        .toList()
                }

            assertEquals(failure.message, thrown.message)
            verify(send.backend, never()).createProposedTransactions(
                send.proposalUnsafe,
                send.accountUuid,
                send.seedBytes
            )
        }

    /**
     * A proposal paying [FEE], whose Sapling proofs the backend [requiresSapling], and the account and seed to send it
     * with.
     */
    private class Send(
        requiresSapling: Boolean
    ) {
        val backend: Backend = mock(Backend::class.java)
        val proposalUnsafe: ProposalUnsafe =
            mock(ProposalUnsafe::class.java).also {
                `when`(it.totalFeeRequired()).thenReturn(FEE)
                `when`(it.toByteArray()).thenReturn(byteArrayOf(4, 2))
            }
        val proposal: Proposal = Proposal.fromUnsafe(proposalUnsafe)
        val account: Account = AccountFixture.new()
        val accountUuid: ByteArray = account.accountUuid.value
        val seedBytes = byteArrayOf(1, 2, 3)
        val seed = FirstClassByteArray(seedBytes.copyOf())

        init {
            runBlocking { `when`(backend.proposalRequiresSaplingProofs(proposalUnsafe)).thenReturn(requiresSapling) }
        }

        /** The backend's creation of [proposal]'s transactions for [account] with [seed], to stub. */
        suspend fun backendCreation(): List<ByteArray> =
            backend.createProposedTransactions(proposalUnsafe, accountUuid, seedBytes)
    }

    /** What [SlipstreamSpendService.proposeSendMax] throws when the backend's send-max call throws [backendFailure]. */
    private fun sendMaxFailure(backendFailure: Exception): Throwable =
        runBlocking {
            val backend = mock(Backend::class.java)
            `when`(backend.proposeSendMaxTransfer(account.accountUuid.value, RECIPIENT, null)).thenThrow(backendFailure)
            assertFails { service(backend).proposeSendMax(account, recipient, null) }
        }

    private fun service(
        backend: Backend,
        engine: SlipstreamEngine = mock(SlipstreamEngine::class.java),
        ensureSaplingParams: suspend () -> Unit = {}
    ): SlipstreamSpendService =
        SlipstreamSpendService(
            backend = backend,
            walletClient = mock(CombinedWalletClient::class.java),
            engine = engine,
            sdkFlags = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false),
            network = ZcashNetwork.Mainnet,
            walletTip = { null },
            ensureSaplingParams = ensureSaplingParams,
            readRawTransaction = { FirstClassByteArray(byteArrayOf()) }
        )

    private companion object {
        const val ACCOUNT_UUID_SIZE = 16
        const val RECIPIENT = "u1recipient"
        const val FEE = 10_000L
    }

    /** `ArgumentMatchers.any()`, typed so that Kotlin does not null-check what it returns. */
    @Suppress("UNCHECKED_CAST")
    private fun <T> anyArg(): T = ArgumentMatchers.any<T>() ?: (null as T)
}
