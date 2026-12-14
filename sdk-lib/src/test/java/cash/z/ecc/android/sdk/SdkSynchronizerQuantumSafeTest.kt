package cash.z.ecc.android.sdk

import android.content.Context
import cash.z.ecc.android.sdk.block.processor.CompactBlockProcessor
import cash.z.ecc.android.sdk.exception.RustLayerException
import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.internal.FastestServerFetcher
import cash.z.ecc.android.sdk.internal.TypesafeBackend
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
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.util.WalletClientFactory
import co.electriccoin.lightwallet.client.CombinedWalletClient
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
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

/**
 * [SdkSynchronizer.getPqTransparentAddress] and [SdkSynchronizer.proposePqMigration] do not read the Quantum Safe
 * conditions from the backend while [cash.z.ecc.android.sdk.internal.model.QuantumSafeGate] keeps the move
 * unbuildable, and a failed read once it is buildable counts as "not available".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SdkSynchronizerQuantumSafeTest {
    private val account = AccountFixture.new()

    private val allHold = QuantumSafeConditions(isSeedAccount = true, isUpgradeActive = true, isNetworkSupported = true)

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
            assertFalse(synchronizer.isQuantumSafeAvailable(account))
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
    fun provisioning_is_not_supported_yet_and_does_not_reach_the_backend() =
        withSynchronizer("pq_provision") { synchronizer, backend ->
            val before = Mockito.mockingDetails(backend).invocations.size

            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.provisionPqReceivers(account, FirstClassByteArray(ByteArray(64)))
            }
            assertEquals(before, Mockito.mockingDetails(backend).invocations.size)
        }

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
