package cash.z.ecc.android.sdk.internal.transaction

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import cash.z.ecc.android.sdk.internal.OrchardMigrationSdkImpl
import cash.z.ecc.android.sdk.internal.TypesafeMigrationBackend
import cash.z.ecc.android.sdk.internal.ext.toHexReversed
import cash.z.ecc.android.sdk.internal.model.LazyTorClient
import cash.z.ecc.android.sdk.internal.storage.preference.PreferenceHolder
import cash.z.ecc.android.sdk.internal.storage.preference.api.PreferenceProvider
import cash.z.ecc.android.sdk.internal.storage.preference.model.entry.PreferenceKey
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.util.WalletClientFactory
import co.electriccoin.lightwallet.client.CombinedWalletClient
import co.electriccoin.lightwallet.client.ServiceMode
import co.electriccoin.lightwallet.client.model.BlockHeightUnsafe
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import co.electriccoin.lightwallet.client.model.RawTransactionUnsafe
import co.electriccoin.lightwallet.client.model.Response
import co.electriccoin.lightwallet.client.model.SendResponseUnsafe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Dry run of the Tor routing of a Sapling to Ironwood immediate migration. Nothing is built, signed or sent: the
 * transaction is dummy bytes, the backend and the preferences are in memory and the host cannot resolve.
 *
 * The production code under test is real: the migration proposer, the proposal-to-transaction marks, the
 * submit plan store, [SdkBroadcaster], [EndpointTransactionSubmitter], [WalletClientFactory] and the service mode
 * choice. [WalletClientFactory] is final, so which factory and transport were chosen is observed through its
 * inputs:
 * - a [TripwireContext] factory throws as soon as a client is created from it, before any channel exists;
 * - a counting Tor client holder records each Tor bootstrap and fails it, so nothing reaches the network. A direct
 *   call from such a client would not fail as a Tor failure, and fails the assertions.
 */
class SaplingImmediateTorDryRunTest {
    private val preferences = InMemoryPreferenceProvider()
    private val alias = "tor-dry-run-${UUID.randomUUID()}"
    private val namespace = PendingSubmitPlanStore.namespaceFor(ZcashNetwork.Testnet.id, alias)

    // Reserved by RFC 6761: never resolves.
    private val endpoint = LightWalletEndpoint("tor-dry-run.invalid", 9067, true)
    private val txId = FirstClassByteArray(ByteArray(32) { it.toByte() })
    private val transaction =
        CreatedTransaction(
            txId = txId,
            raw = FirstClassByteArray(byteArrayOf(0x02)),
            expiryHeight = BlockHeight(1000)
        )
    private var torBootstraps = 0

    @Test
    fun globalOffWithPerMigrationTorUsesTorOnFirstSubmitAndOnRetryAfterRestart() =
        runBlocking {
            proposeAndCreate(requireTor = true)

            // The second round is a restart: every object is new, only the preferences are kept.
            repeat(2) { round ->
                val result =
                    broadcaster(globalTor = false, regular = tripwireFactory(REGULAR), tor = countingTorFactory())
                        .submit(transaction, endpoint)

                assertTorFailure(result)
                assertEquals(round + 1, torBootstraps)
            }
        }

    @Test
    fun globalOnWithoutARequirementUsesTorModeOnTheRegularFactory() =
        runBlocking {
            proposeAndCreate(requireTor = false)

            val result =
                broadcaster(globalTor = true, regular = countingTorFactory(), tor = tripwireFactory(TOR))
                    .submit(transaction, endpoint)

            assertTorFailure(result)
            assertEquals(1, torBootstraps)
        }

    @Test
    fun bothOffUsesTheRegularFactory() =
        runBlocking {
            proposeAndCreate(requireTor = false)

            val thrown =
                assertFailsWith<TripwireException> {
                    broadcaster(globalTor = false, regular = tripwireFactory(REGULAR), tor = tripwireFactory(TOR))
                        .submit(transaction, endpoint)
                }

            assertEquals(REGULAR, thrown.factory)
        }

    @Test
    fun requiredTorWithoutATorFactoryNeverFallsBack() =
        runBlocking {
            proposeAndCreate(requireTor = true)

            val result =
                broadcaster(globalTor = false, regular = tripwireFactory(REGULAR), tor = null)
                    .submit(transaction, endpoint)

            assertTorFailure(result)
        }

    @Test
    fun requiredTorWithoutATorClientNeverFallsBack() =
        runBlocking {
            proposeAndCreate(requireTor = true)

            val result =
                broadcaster(
                    globalTor = false,
                    regular = tripwireFactory(REGULAR),
                    tor = WalletClientFactory(context(), null)
                ).submit(transaction, endpoint)

            assertTorFailure(result)
        }

    @Test
    fun torModeCoversHeightReadSendAndVerification() =
        runBlocking {
            val calls = mutableListOf<Pair<String, ServiceMode>>()
            val mode: ServiceMode = ServiceMode.Group("submit-${txId.byteArray.toHexReversed()}")

            dryRun(recordingClient(calls), globalTor = true)

            assertEquals(listOf(HEIGHT to mode, SEND to mode, VERIFY to mode), calls)
        }

    @Test
    fun directModeCoversHeightReadSendAndVerificationWhenTorIsOff() =
        runBlocking {
            val calls = mutableListOf<Pair<String, ServiceMode>>()
            val mode: ServiceMode = ServiceMode.Direct

            dryRun(recordingClient(calls), globalTor = false)

            assertEquals(listOf(HEIGHT to mode, SEND to mode, VERIFY to mode), calls)
        }

    @Test
    fun aTorFailureAtTheHeightReadOrTheSendIsNotRetriedDirectly() =
        runBlocking {
            val mode: ServiceMode = ServiceMode.Group("submit-${txId.byteArray.toHexReversed()}")

            val atHeight = mutableListOf<Pair<String, ServiceMode>>()
            assertTorFailure(dryRun(recordingClient(atHeight, heightFails = true), globalTor = true))
            assertEquals(listOf(HEIGHT to mode), atHeight)

            val atSend = mutableListOf<Pair<String, ServiceMode>>()
            assertTorFailure(dryRun(recordingClient(atSend, sendFails = true), globalTor = true))
            assertEquals(listOf(HEIGHT to mode, SEND to mode), atSend)
        }

    private fun assertTorFailure(result: TransactionSubmitResult) {
        assertTrue(assertIs<TransactionSubmitResult.Failure>(result).isTorFailure, "Not a Tor failure: $result")
    }

    private suspend fun dryRun(
        client: CombinedWalletClient,
        globalTor: Boolean
    ) = client.submitTransaction(
        rawTransaction = transaction.raw,
        txId = txId,
        sdkFlags = flags(globalTor),
        network = ZcashNetwork.Testnet,
        // Stands in for the native check, so that no native code sees the dummy bytes.
        submittability = { _, _ -> null },
        walletTip = { null }
    )

    /** Records every call. The send is refused by the server, so that the verification follows. */
    private fun recordingClient(
        calls: MutableList<Pair<String, ServiceMode>>,
        heightFails: Boolean = false,
        sendFails: Boolean = false
    ): CombinedWalletClient {
        val unused =
            Proxy.newProxyInstance(
                CombinedWalletClient::class.java.classLoader,
                arrayOf(CombinedWalletClient::class.java)
            ) { _, method, _ -> error("Unexpected call: ${method.name}") } as CombinedWalletClient

        return object : CombinedWalletClient by unused {
            // Releasing the submission's group after it is not a network call: not recorded.
            override suspend fun closeGroup(serviceMode: ServiceMode) = Unit

            override suspend fun getLatestBlockHeight(serviceMode: ServiceMode): Response<BlockHeightUnsafe> {
                calls += HEIGHT to serviceMode
                return if (heightFails) torError() else Response.Success(BlockHeightUnsafe(100))
            }

            override suspend fun submitTransaction(
                tx: ByteArray,
                serviceMode: ServiceMode
            ): Response<SendResponseUnsafe> {
                calls += SEND to serviceMode
                return if (sendFails) torError() else Response.Success(SendResponseUnsafe(-25, "refused"))
            }

            override suspend fun fetchTransaction(
                txId: ByteArray,
                serviceMode: ServiceMode
            ): Response<RawTransactionUnsafe> {
                calls += VERIFY to serviceMode
                return torError()
            }
        }
    }

    private fun <T> torError(): Response<T> = Response.Failure.OverTor(cause = IOException("synthetic"))

    /** Proposes with the real migration SDK, then creates and marks as [SdkBroadcaster] does. */
    private suspend fun proposeAndCreate(requireTor: Boolean) {
        val proposal =
            OrchardMigrationSdkImpl(
                context = context(),
                network = ZcashNetwork.Testnet,
                alias = alias,
                account = AccountUuid.new(ByteArray(16) { it.toByte() }),
                migrationBackend = saplingOnlyBackend(),
                defaultSubmitEndpoint = endpoint,
                preferenceProviderHolder = InMemoryPreferenceHolder(preferences)
            ).proposeImmediateMigration(TransactionPool.SAPLING, TransactionPool.IRONWOOD, requireTor)

        val store = PendingSubmitPlanStore(preferences, namespace)
        store.createAndMarkAwaitingSubmitPlan(
            isMigration = store.migrationMarks.isMigrationProposal(proposal),
            migrationProposal = proposal
        ) { listOf(transaction) }

        val marks = PendingSubmitPlanStore(preferences, namespace).migrationMarks
        assertTrue(marks.isMigrationTransaction(txId))
        if (requireTor) assertTrue(marks.requiresTor(txId)) else assertFalse(marks.requiresTor(txId))
    }

    /** A [SdkBroadcaster] wired as the synchronizer wires it, from new objects over the same preferences. */
    private fun broadcaster(
        globalTor: Boolean,
        regular: WalletClientFactory,
        tor: WalletClientFactory?
    ): SdkBroadcaster {
        val store = PendingSubmitPlanStore(preferences, namespace)
        return SdkBroadcaster(
            txManager =
                Proxy.newProxyInstance(
                    OutboundTransactionManager::class.java.classLoader,
                    arrayOf(OutboundTransactionManager::class.java)
                ) { _, method, _ -> error("Unexpected call: ${method.name}") } as OutboundTransactionManager,
            transactionSubmitter =
                EndpointTransactionSubmitter(
                    walletClientFactory = regular,
                    torWalletClientFactory = tor,
                    sdkFlags = flags(globalTor),
                    network = ZcashNetwork.Testnet,
                    requiresTor = store.migrationMarks::requiresTor,
                    submitDeadline = store.submitDeadlines::deadlineOf,
                    walletTip = { null }
                ),
            pendingSubmitPlanStore = store
        )
    }

    private fun flags(globalTor: Boolean) = SdkFlags(isTorEnabled = globalTor, isExchangeRateEnabled = false)

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun countingTorFactory() =
        WalletClientFactory(
            context(),
            LazyTorClient {
                torBootstraps++
                throw IOException("synthetic Tor bootstrap failure")
            }
        )

    private fun tripwireFactory(name: String) = WalletClientFactory(TripwireContext(name), null)

    private class TripwireException(
        val factory: String
    ) : RuntimeException("A client was created from the $factory factory")

    private class TripwireContext(
        private val factory: String
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = throw TripwireException(factory)
    }

    private fun saplingOnlyBackend() =
        Proxy.newProxyInstance(
            TypesafeMigrationBackend::class.java.classLoader,
            arrayOf(TypesafeMigrationBackend::class.java)
        ) { _, method, _ ->
            check(method.name == "proposeImmediateSaplingSendMax") { "Unexpected call: ${method.name}" }
            saplingSweep()
        } as TypesafeMigrationBackend

    /** A Proposal protobuf of one step spending one Sapling note (proposal.proto field numbers). */
    private fun saplingSweep() =
        message {
            number(2, 3) // fee rule: ZIP 317
            nested(4) {
                // step
                nested(4) {
                    // input
                    nested(1) {
                        // received output: pool, value
                        number(2, 2)
                        number(4, 100_000)
                    }
                }
                nested(5) { number(2, 10_000) } // balance: fee
            }
        }

    private fun message(build: ByteArrayOutputStream.() -> Unit) = ByteArrayOutputStream().apply(build).toByteArray()

    private fun ByteArrayOutputStream.varint(value: Long) {
        var rest = value
        while (rest >= 0x80) {
            write(((rest and 0x7F) or 0x80).toInt())
            rest = rest ushr 7
        }
        write(rest.toInt())
    }

    private fun ByteArrayOutputStream.number(
        field: Int,
        value: Long
    ) {
        varint((field shl 3).toLong())
        varint(value)
    }

    private fun ByteArrayOutputStream.nested(
        field: Int,
        build: ByteArrayOutputStream.() -> Unit
    ) {
        val bytes = message(build)
        varint(((field shl 3) or 2).toLong())
        varint(bytes.size.toLong())
        write(bytes)
    }

    private class InMemoryPreferenceProvider : PreferenceProvider {
        private val values = mutableMapOf<String, String?>()

        override suspend fun hasKey(key: PreferenceKey) = values.containsKey(key.key)

        override suspend fun putString(
            key: PreferenceKey,
            value: String?
        ) {
            values[key.key] = value
        }

        override suspend fun getString(key: PreferenceKey) = values[key.key]

        override fun observe(key: PreferenceKey): Flow<Unit> = flowOf(Unit)

        override suspend fun clearPreferences(): Boolean {
            values.clear()
            return true
        }
    }

    private class InMemoryPreferenceHolder(
        private val provider: PreferenceProvider
    ) : PreferenceHolder() {
        override suspend fun create() = provider

        override suspend fun clear() = provider.clearPreferences()
    }

    private companion object {
        const val REGULAR = "regular"
        const val TOR = "Tor"
        const val HEIGHT = "height"
        const val SEND = "send"
        const val VERIFY = "verify"
    }
}
