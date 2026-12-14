package cash.z.ecc.android.sdk

import android.content.Context
import cash.z.ecc.android.sdk.block.processor.CompactBlockProcessor
import cash.z.ecc.android.sdk.exception.RustLayerException
import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.internal.FastestServerFetcher
import cash.z.ecc.android.sdk.internal.TypesafeBackend
import cash.z.ecc.android.sdk.internal.jni.QuantumSafeUnavailableException
import cash.z.ecc.android.sdk.internal.repository.DerivedDataRepository
import cash.z.ecc.android.sdk.internal.storage.preference.api.PreferenceProvider
import cash.z.ecc.android.sdk.internal.transaction.OutboundTransactionManager
import cash.z.ecc.android.sdk.internal.transaction.PendingSubmitPlanStore
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.PercentDecimal
import cash.z.ecc.android.sdk.model.PqDraw
import cash.z.ecc.android.sdk.model.QuantumSafeConditions
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.TransactionPool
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

/**
 * [SdkSynchronizer.getPqTransparentAddress], [SdkSynchronizer.provisionPqReceivers],
 * [SdkSynchronizer.proposePqMigration] and [SdkSynchronizer.getPqMoveFee] do not read the Quantum Safe conditions
 * from the backend while [cash.z.ecc.android.sdk.internal.model.QuantumSafeGate] keeps the move unbuildable, and a
 * failed read once it is buildable counts as "not available". Once it is buildable, provisioning and the address reach
 * the backend only while every condition holds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SdkSynchronizerQuantumSafeTest {
    private val account = AccountFixture.new()

    private val allHold = QuantumSafeConditions(isSeedAccount = true, isUpgradeActive = true, isNetworkSupported = true)

    private val upgradeInactive =
        QuantumSafeConditions(isSeedAccount = true, isUpgradeActive = false, isNetworkSupported = true)

    private val seed = FirstClassByteArray(ByteArray(64))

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

            assertNull(synchronizer.getPqTransparentAddress(account))
            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            }
            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.getPqMoveFee(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            }
            assertFalse(synchronizer.isQuantumSafeAvailable(account))
            assertEquals(0, reads.get())
        }

    @Test
    fun the_move_fee_is_not_active_and_reaches_no_backend_call() =
        withSynchronizer("pq_move_fee") { synchronizer, backend ->
            val before = Mockito.mockingDetails(backend).invocations.size

            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.getPqMoveFee(
                    account,
                    mapOf(
                        TransactionPool.TRANSPARENT to PqDraw.All,
                        TransactionPool.ORCHARD to PqDraw.Amount(Zatoshi(1))
                    )
                )
            }
            assertEquals(before, Mockito.mockingDetails(backend).invocations.size)
        }

    @Test
    fun a_buildable_move_reads_the_conditions_from_the_backend() =
        withSynchronizer("pq_gate_on") { synchronizer, backend ->
            val reads = AtomicInteger()
            `when`(backend.getQuantumSafeConditions(account.accountUuid)).thenAnswer {
                reads.incrementAndGet()
                allHold
            }

            assertTrue(synchronizer.isQuantumSafeAvailable(account, isMoveBuildable = true))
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
                synchronizer.provisionPqReceivers(account, seed)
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

    private fun backendCalls(
        backend: TypesafeBackend,
        method: String
    ) = Mockito.mockingDetails(backend).invocations.filter { it.method.name == method }

    private fun withSynchronizer(
        alias: String,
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
                processor = processorFailingSetup(),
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
    private suspend fun processorFailingSetup(): CompactBlockProcessor {
        val processor = mock(CompactBlockProcessor::class.java)
        `when`(processor.network).thenReturn(ZcashNetwork.Testnet)
        `when`(processor.walletBalances).thenReturn(MutableStateFlow(null))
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
