package cash.z.ecc.android.sdk

import android.content.Context
import cash.z.ecc.android.sdk.block.processor.CompactBlockProcessor
import cash.z.ecc.android.sdk.exception.RustLayerException
import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.internal.FastestServerFetcher
import cash.z.ecc.android.sdk.internal.TypesafeBackend
import cash.z.ecc.android.sdk.internal.jni.PqMoveRejectedException
import cash.z.ecc.android.sdk.internal.jni.QuantumSafeUnavailableException
import cash.z.ecc.android.sdk.internal.repository.DerivedDataRepository
import cash.z.ecc.android.sdk.internal.storage.preference.api.PreferenceProvider
import cash.z.ecc.android.sdk.internal.transaction.OutboundTransactionManager
import cash.z.ecc.android.sdk.internal.transaction.PendingSubmitPlanStore
import cash.z.ecc.android.sdk.model.AccountBalance
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.PercentDecimal
import cash.z.ecc.android.sdk.model.PqDraw
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.QuantumSafeConditions
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.util.WalletClientFactory
import co.electriccoin.lightwallet.client.CombinedWalletClient
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val PORT = 9067

private const val PQ_ADDRESS = "tutest1pqaddress"

private const val ORDINARY_ADDRESS = "utest1ordinaryaddress"

private const val ORCHARD_VALUE = 100_000L

private const val MOVE_FEE = 15_000L

private const val TRANSPARENT_VALUE = 50_000L

private const val TRANSPARENT_SPENDABLE = 20_000L

/**
 * [SdkSynchronizer.getPqTransparentAddress], [SdkSynchronizer.provisionPqReceivers],
 * [SdkSynchronizer.proposePqMigration] and [SdkSynchronizer.getPqMoveFee] do not read the Quantum Safe conditions
 * from the backend while [cash.z.ecc.android.sdk.internal.model.QuantumSafeGate] keeps the move unbuildable, and a
 * failed read once it is buildable counts as "not available". Once it is buildable, provisioning, the address and the
 * move reach the backend only while every condition holds, and the move's refusals arrive as its typed exceptions.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SdkSynchronizerQuantumSafeTest {
    private val account = AccountFixture.new()

    private val allHold = QuantumSafeConditions(isSeedAccount = true, isUpgradeActive = true, isNetworkSupported = true)

    private val upgradeInactive =
        QuantumSafeConditions(isSeedAccount = true, isUpgradeActive = false, isNetworkSupported = true)

    private val seed = FirstClassByteArray(ByteArray(64))

    private val orchardAll = mapOf(TransactionPool.ORCHARD to PqDraw.All)

    private val transparentAll = mapOf(TransactionPool.TRANSPARENT to PqDraw.All)

    private val transparentBalance =
        AccountBalance(
            sapling = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
            orchard = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
            ironwood = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
            unshielded = Zatoshi(TRANSPARENT_VALUE)
        )

    private val orchardBalance =
        AccountBalance(
            sapling = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
            orchard = WalletBalance(Zatoshi(ORCHARD_VALUE), Zatoshi(0), Zatoshi(0)),
            ironwood = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
            unshielded = Zatoshi(0)
        )

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun an_unbuildable_move_does_not_reach_the_backend() =
        withSynchronizer("pq_gate_off") { synchronizer, backend ->
            val reads = AtomicInteger()
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenAnswer {
                reads.incrementAndGet()
                allHold
            }

            assertNull(synchronizer.getPqTransparentAddress(account, isMoveBuildable = false))
            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.proposePqMigration(account, orchardAll, isMoveBuildable = false)
            }
            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.getPqMoveFee(account, orchardAll, isMoveBuildable = false)
            }
            assertFalse(synchronizer.isQuantumSafeAvailable(account, isMoveBuildable = false))
            assertEquals(0, reads.get())
        }

    @Test
    fun a_buildable_move_reads_the_conditions_from_the_backend() =
        withSynchronizer("pq_gate_on") { synchronizer, backend ->
            val reads = AtomicInteger()
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenAnswer {
                reads.incrementAndGet()
                allHold
            }

            assertTrue(synchronizer.isQuantumSafeAvailable(account))
            assertEquals(1, reads.get())
        }

    @Test
    fun a_failed_read_of_the_conditions_is_not_available() =
        withSynchronizer("pq_gate_on_failure") { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid))
                .thenThrow(RuntimeException("Account not found"))

            assertFalse(synchronizer.isQuantumSafeAvailable(account, isMoveBuildable = true))
        }

    @Test
    fun the_conditions_are_read_from_the_backend_whatever_the_gate_says() =
        withSynchronizer("pq_conditions") { synchronizer, backend ->
            val conditions =
                QuantumSafeConditions(isSeedAccount = true, isUpgradeActive = false, isNetworkSupported = true)
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(conditions)

            assertEquals(conditions, synchronizer.getQuantumSafeConditions(account))
        }

    @Test
    fun a_failed_read_of_the_conditions_is_a_typed_exception() =
        withSynchronizer("pq_conditions_failure") { synchronizer, backend ->
            val failure = RuntimeException("Account not found")
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenThrow(failure)

            val thrown =
                assertFailsWith<RustLayerException.QuantumSafeConditionsException> {
                    synchronizer.getQuantumSafeConditions(account)
                }
            assertSame(failure, thrown.cause)
            assertFalse(thrown.message.orEmpty().contains("Account not found"))
        }

    @Test
    fun an_unbuildable_move_provisions_nothing_and_does_not_reach_the_backend() =
        withSynchronizer("pq_provision") { synchronizer, backend ->
            val before = Mockito.mockingDetails(backend).invocations.size

            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.provisionPqReceivers(account, seed, isMoveBuildable = false)
            }
            assertEquals(before, Mockito.mockingDetails(backend).invocations.size)
        }

    @Test
    fun a_buildable_move_provisions_the_receivers_through_the_backend() =
        withSynchronizer("pq_provision_on") { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)

            synchronizer.provisionPqReceivers(account, seed, isMoveBuildable = true)

            val call = backendCalls(backend, "provisionPqReceivers").single()
            assertEquals(account.accountUuid, call.arguments[0])
            assertSame(seed, call.arguments[1])
        }

    @Test
    fun provisioning_is_refused_without_the_backend_while_a_condition_does_not_hold() =
        withSynchronizer("pq_provision_inactive") { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(upgradeInactive)

            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.provisionPqReceivers(account, seed, isMoveBuildable = true)
            }
            assertTrue(backendCalls(backend, "provisionPqReceivers").isEmpty())
        }

    @Test
    fun a_condition_the_backend_finds_broken_is_not_active() =
        withSynchronizer("pq_provision_unavailable") { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            `when`(backend.provisionPqReceivers(account.accountUuid, seed))
                .thenThrow(QuantumSafeUnavailableException("NU8 is not active"))

            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.provisionPqReceivers(account, seed, isMoveBuildable = true)
            }
        }

    @Test
    fun a_failed_provisioning_is_a_typed_exception() =
        withSynchronizer("pq_provision_failure") { synchronizer, backend ->
            val failure = RuntimeException("The seed is not the one the account was derived from.")
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            `when`(backend.provisionPqReceivers(account.accountUuid, seed)).thenThrow(failure)

            val thrown =
                assertFailsWith<RustLayerException.ProvisionPqReceiversException> {
                    synchronizer.provisionPqReceivers(account, seed, isMoveBuildable = true)
                }
            assertSame(failure, thrown.cause)
        }

    @Test
    fun a_buildable_move_reads_the_address_from_the_backend() =
        withSynchronizer("pq_address_on") { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            `when`(backend.getPqTransparentAddress(account.accountUuid)).thenReturn(PQ_ADDRESS)

            assertEquals(PQ_ADDRESS, synchronizer.getPqTransparentAddress(account, isMoveBuildable = true))
        }

    @Test
    fun an_unprovisioned_account_has_no_address() =
        withSynchronizer("pq_address_unprovisioned") { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            `when`(backend.getPqTransparentAddress(account.accountUuid)).thenReturn(null)

            assertNull(synchronizer.getPqTransparentAddress(account, isMoveBuildable = true))
        }

    @Test
    fun the_address_is_not_read_while_a_condition_does_not_hold() =
        withSynchronizer("pq_address_inactive") { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(upgradeInactive)

            assertNull(synchronizer.getPqTransparentAddress(account, isMoveBuildable = true))
            assertTrue(backendCalls(backend, "getPqTransparentAddress").isEmpty())
        }

    @Test
    fun a_condition_the_backend_finds_broken_has_no_address() =
        withSynchronizer("pq_address_unavailable") { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            `when`(backend.getPqTransparentAddress(account.accountUuid))
                .thenThrow(QuantumSafeUnavailableException("NU8 is not active"))

            assertNull(synchronizer.getPqTransparentAddress(account, isMoveBuildable = true))
        }

    @Test
    fun a_failed_read_of_the_address_is_a_typed_exception() =
        withSynchronizer("pq_address_failure") { synchronizer, backend ->
            val failure = RuntimeException("database is locked")
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            `when`(backend.getPqTransparentAddress(account.accountUuid)).thenThrow(failure)

            val thrown =
                assertFailsWith<RustLayerException.GetAddressException> {
                    synchronizer.getPqTransparentAddress(account, isMoveBuildable = true)
                }
            assertSame(failure, thrown.cause)
        }

    @Test
    fun cancellation_in_the_backend_is_rethrown_unwrapped() =
        withSynchronizer("pq_cancellation") { synchronizer, backend ->
            val cancellation = CancellationException("cancelled")
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            `when`(backend.provisionPqReceivers(account.accountUuid, seed)).thenThrow(cancellation)
            `when`(backend.getPqTransparentAddress(account.accountUuid)).thenThrow(cancellation)

            val fromProvisioning =
                assertFailsWith<CancellationException> {
                    synchronizer.provisionPqReceivers(account, seed, isMoveBuildable = true)
                }
            val fromAddress =
                assertFailsWith<CancellationException> {
                    synchronizer.getPqTransparentAddress(account, isMoveBuildable = true)
                }
            assertSame(cancellation, fromProvisioning)
            assertSame(cancellation, fromAddress)
        }

    @Test
    fun the_post_quantum_recipient_check_is_the_backend_answer_for_the_address() =
        withSynchronizer("pq_recipient") { synchronizer, backend ->
            `when`(backend.isPqTransparentAddr(PQ_ADDRESS)).thenReturn(true)
            `when`(backend.isPqTransparentAddr(ORDINARY_ADDRESS)).thenReturn(false)

            assertTrue(synchronizer.isPqTransparentAddress(PQ_ADDRESS))
            assertFalse(synchronizer.isPqTransparentAddress(ORDINARY_ADDRESS))
            assertEquals(
                listOf(PQ_ADDRESS, ORDINARY_ADDRESS),
                backendCalls(backend, "isPqTransparentAddr").map { it.arguments.single() }
            )
        }

    @Test
    fun the_memo_capability_check_is_the_backend_answer_for_the_address() =
        withSynchronizer("memo_recipient") { synchronizer, backend ->
            `when`(backend.canReceiveMemo(ORDINARY_ADDRESS)).thenReturn(true)
            `when`(backend.canReceiveMemo(PQ_ADDRESS)).thenReturn(false)

            assertTrue(synchronizer.canReceiveMemo(ORDINARY_ADDRESS))
            assertFalse(synchronizer.canReceiveMemo(PQ_ADDRESS))
            assertEquals(
                listOf(ORDINARY_ADDRESS, PQ_ADDRESS),
                backendCalls(backend, "canReceiveMemo").map { it.arguments.single() }
            )
        }

    @Test
    fun a_buildable_move_is_priced_by_the_backend() =
        withSynchronizer("pq_fee_on") { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            `when`(backend.getPqMoveFee(account.accountUuid, orchardAll)).thenReturn(Zatoshi(MOVE_FEE))

            assertEquals(Zatoshi(MOVE_FEE), synchronizer.getPqMoveFee(account, orchardAll))
        }

    @Test
    fun a_buildable_move_is_proposed_by_the_backend() =
        withSynchronizer("pq_propose_on") { synchronizer, backend ->
            val proposal = mock(Proposal::class.java)
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            `when`(backend.proposePqMove(account.accountUuid, orchardAll)).thenReturn(proposal)

            assertSame(proposal, synchronizer.proposePqMigration(account, orchardAll))
        }

    @Test
    fun the_move_does_not_reach_the_backend_while_a_condition_does_not_hold() =
        withSynchronizer("pq_move_inactive") { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(upgradeInactive)

            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.proposePqMigration(account, orchardAll)
            }
            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.getPqMoveFee(account, orchardAll)
            }
            assertTrue(backendCalls(backend, "proposePqMove").isEmpty())
            assertTrue(backendCalls(backend, "getPqMoveFee").isEmpty())
        }

    @Test
    fun sources_that_move_nothing_do_not_reach_the_backend() =
        withSynchronizer("pq_move_nothing") { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)

            assertFailsWith<TransactionEncoderException.PqMigrationNothingSelectedException> {
                synchronizer.proposePqMigration(account, mapOf(TransactionPool.SAPLING to PqDraw.All))
            }
            assertFailsWith<TransactionEncoderException.PqMigrationInvalidSourceException> {
                synchronizer.getPqMoveFee(account, mapOf(TransactionPool.PQ_TRANSPARENT to PqDraw.All))
            }
            assertTrue(backendCalls(backend, "proposePqMove").isEmpty())
            assertTrue(backendCalls(backend, "getPqMoveFee").isEmpty())
        }

    @Test
    fun the_move_waits_for_the_balances() =
        withSynchronizer("pq_move_no_balances", balances = null) { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)

            assertFailsWith<TransactionEncoderException.ProposalSyncRequiredException> {
                synchronizer.proposePqMigration(account, orchardAll)
            }
            assertTrue(backendCalls(backend, "proposePqMove").isEmpty())
        }

    @Test
    fun each_refusal_of_the_backend_is_its_typed_exception() =
        withSynchronizer("pq_move_refusals") { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            val refusals =
                listOf(
                    rejected(PqMoveRejectedException.NOT_ACTIVE) to
                        TransactionEncoderException.PqMigrationNotActiveException,
                    rejected(PqMoveRejectedException.BELOW_FEE) to
                        TransactionEncoderException.PqMigrationAmountBelowFeeException,
                    rejected(PqMoveRejectedException.EXCEEDS_SPENDABLE, "ORCHARD") to
                        TransactionEncoderException.PqMigrationAmountExceedsSpendableException(TransactionPool.ORCHARD),
                    rejected(PqMoveRejectedException.INVALID_SOURCE, "TRANSPARENT") to
                        TransactionEncoderException.PqMigrationInvalidSourceException(TransactionPool.TRANSPARENT),
                    rejected(PqMoveRejectedException.MIXED_INPUTS, message = "ephemeral") to
                        TransactionEncoderException.PqMigrationMixedInputsUnsupportedException("ephemeral")
                )

            var current = refusals.first().first
            `when`(backend.proposePqMove(account.accountUuid, orchardAll)).thenAnswer { throw current }
            `when`(backend.getPqMoveFee(account.accountUuid, orchardAll)).thenAnswer { throw current }

            refusals.forEach { (refusal, expected) ->
                current = refusal

                val fromProposal = runCatching { synchronizer.proposePqMigration(account, orchardAll) }
                val fromFee = runCatching { synchronizer.getPqMoveFee(account, orchardAll) }

                assertEquals(expected, fromProposal.exceptionOrNull())
                assertEquals(expected, fromFee.exceptionOrNull())
            }
        }

    @Test
    fun a_move_too_large_for_a_block_is_a_too_large_proposal() =
        withSynchronizer("pq_move_too_large") { synchronizer, backend ->
            val refusal = rejected(PqMoveRejectedException.TOO_LARGE)
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            `when`(backend.proposePqMove(account.accountUuid, orchardAll)).thenThrow(refusal)

            val thrown =
                assertFailsWith<TransactionEncoderException.ProposalTooLargeException> {
                    synchronizer.proposePqMigration(account, orchardAll)
                }
            assertSame(refusal, thrown.rootCause)
        }

    @Test
    fun only_the_spendable_unshielded_funds_can_move() =
        withSynchronizer(
            "pq_move_unshielded_spendable",
            balances = mapOf(account.accountUuid to transparentBalance),
            unshieldedSpendable = mapOf(account.accountUuid to Zatoshi(TRANSPARENT_SPENDABLE))
        ) { synchronizer, backend ->
            val proposal = mock(Proposal::class.java)
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            `when`(backend.proposePqMove(account.accountUuid, transparentAll)).thenReturn(proposal)

            assertSame(proposal, synchronizer.proposePqMigration(account, transparentAll))
        }

    @Test
    fun unshielded_funds_that_are_not_spendable_yet_move_nothing() =
        withSynchronizer(
            "pq_move_unshielded_unconfirmed",
            balances = mapOf(account.accountUuid to transparentBalance)
        ) { synchronizer, backend ->
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)

            assertFailsWith<TransactionEncoderException.PqMigrationNothingSelectedException> {
                synchronizer.proposePqMigration(account, transparentAll)
            }
            assertTrue(backendCalls(backend, "proposePqMove").isEmpty())
        }

    @Test
    fun a_backend_that_asks_for_a_sync_is_sync_required() =
        withSynchronizer("pq_move_sync") { synchronizer, backend ->
            val refusal = rejected(PqMoveRejectedException.SYNC_REQUIRED)
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            `when`(backend.proposePqMove(account.accountUuid, orchardAll)).thenThrow(refusal)

            val thrown =
                assertFailsWith<TransactionEncoderException.ProposalSyncRequiredException> {
                    synchronizer.proposePqMigration(account, orchardAll)
                }
            assertSame(refusal, thrown.rootCause)
        }

    @Test
    fun any_other_failure_of_the_move_is_a_failed_proposal() =
        withSynchronizer("pq_move_failure") { synchronizer, backend ->
            val failure = RuntimeException("database is locked")
            val unknownPool = rejected(PqMoveRejectedException.EXCEEDS_SPENDABLE, "NOT_A_POOL")
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenReturn(allHold)
            `when`(backend.proposePqMove(account.accountUuid, orchardAll)).thenThrow(failure)
            `when`(backend.getPqMoveFee(account.accountUuid, orchardAll)).thenThrow(unknownPool)

            val fromProposal =
                assertFailsWith<TransactionEncoderException.ProposalFromParametersException> {
                    synchronizer.proposePqMigration(account, orchardAll)
                }
            val fromFee =
                assertFailsWith<TransactionEncoderException.ProposalFromParametersException> {
                    synchronizer.getPqMoveFee(account, orchardAll)
                }
            assertSame(failure, fromProposal.rootCause)
            assertSame(unknownPool, fromFee.rootCause)
        }

    private fun rejected(
        reason: String,
        pool: String? = null,
        message: String = reason
    ) = PqMoveRejectedException(reason, pool, message)

    private fun backendCalls(
        backend: TypesafeBackend,
        method: String
    ) = Mockito.mockingDetails(backend).invocations.filter { it.method.name == method }

    private fun withSynchronizer(
        alias: String,
        balances: Map<AccountUuid, AccountBalance>? = mapOf(account.accountUuid to orchardBalance),
        unshieldedSpendable: Map<AccountUuid, Zatoshi> = emptyMap(),
        block: suspend (SdkSynchronizer, TypesafeBackend) -> Unit
    ) = runBlocking {
        val backend = mock(TypesafeBackend::class.java)
        val synchronizer =
            SdkSynchronizer.new(
                context = mock(Context::class.java),
                zcashNetwork = ZcashNetwork.Testnet,
                alias = alias,
                repository = mock(DerivedDataRepository::class.java),
                txManager = mock(OutboundTransactionManager::class.java),
                processor = processorFailingSetup(balances, unshieldedSpendable),
                backend = backend,
                fastestServerFetcher = mock(FastestServerFetcher::class.java),
                fetchExchangeChangeUsd = null,
                preferenceProvider = mock(PreferenceProvider::class.java),
                lazyTorClient = null,
                walletClient = mock(CombinedWalletClient::class.java),
                walletClientFactory = mock(WalletClientFactory::class.java),
                defaultSubmitEndpoint = LightWalletEndpoint("localhost", PORT, false),
                pendingSubmitPlanStore = PendingSubmitPlanStore(),
                sdkFlags = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false),
                onCriticalErrorHandler = { false }
            )
        try {
            block(synchronizer as SdkSynchronizer, backend)
        } finally {
            synchronizer.close()
        }
    }

    /**
     * A processor whose setup fails at once, so the synchronizer never starts syncing; the Quantum Safe entry points
     * under test do not depend on it.
     */
    private suspend fun processorFailingSetup(
        balances: Map<AccountUuid, AccountBalance>?,
        unshieldedSpendable: Map<AccountUuid, Zatoshi>
    ): CompactBlockProcessor {
        val processor = mock(CompactBlockProcessor::class.java)
        `when`(processor.network).thenReturn(ZcashNetwork.Testnet)
        `when`(processor.walletBalances).thenReturn(MutableStateFlow(balances))
        `when`(processor.unshieldedSpendable).thenReturn(MutableStateFlow(unshieldedSpendable))
        `when`(processor.progress).thenReturn(MutableStateFlow(PercentDecimal.ZERO_PERCENT))
        `when`(processor.scanProgress).thenReturn(MutableStateFlow(PercentDecimal.ZERO_PERCENT))
        `when`(processor.processorInfo).thenReturn(
            MutableStateFlow(CompactBlockProcessor.ProcessorInfo(null, null, null))
        )
        `when`(processor.networkHeight).thenReturn(MutableStateFlow(null))
        `when`(processor.fullyScannedHeight).thenReturn(MutableStateFlow(null))
        `when`(processor.verifySetup()).thenThrow(IllegalStateException("not started in this test"))
        return processor
    }
}
