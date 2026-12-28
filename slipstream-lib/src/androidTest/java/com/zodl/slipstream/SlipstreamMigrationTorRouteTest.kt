package com.zodl.slipstream

import android.content.Context
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cash.z.ecc.android.sdk.exception.TorUnavailableException
import cash.z.ecc.android.sdk.internal.Backend
import cash.z.ecc.android.sdk.internal.model.LazyTorClient
import cash.z.ecc.android.sdk.internal.storage.preference.api.PreferenceProvider
import cash.z.ecc.android.sdk.internal.storage.preference.model.entry.PreferenceKey
import cash.z.ecc.android.sdk.internal.transaction.MigrationTransactionMarks
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.util.WalletClientFactory
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import com.zodl.slipstream.internal.SlipstreamEngine
import com.zodl.slipstream.internal.db.SlipstreamTransactionReader
import com.zodl.slipstream.internal.spend.MigrationTorRouting
import com.zodl.slipstream.internal.spend.SlipstreamBroadcaster
import com.zodl.slipstream.internal.spend.SubmitPlanStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The route the production [SlipstreamBroadcaster] and [MigrationTorRouting] take on a device, with the real
 * [WalletClientFactory] and wallet clients. Nothing can be broadcast: the Tor runtime is a [LazyTorClient] that
 * always fails to start, the transaction bytes are invalid, and the server name is reserved as unresolvable. A
 * submission that fails as a Tor failure asked for Tor; the count of start attempts tells which factory it used.
 */
@RunWith(AndroidJUnit4::class)
class SlipstreamMigrationTorRouteTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferencesName = "slipstream_tor_route_test_${UUID.randomUUID()}"
    private val namespace = "tor-route-test-${UUID.randomUUID()}"
    private val markPreferences = InMemoryPreferenceProvider()
    private val txId = FirstClassByteArray(ByteArray(32) { 1 })
    private val transaction = CreatedTransaction(txId, FirstClassByteArray(byteArrayOf(0)), null)
    private val endpoint = LightWalletEndpoint("offline.invalid", 443, true)
    private val globalOff = SdkFlags(isTorEnabled = false, isExchangeRateEnabled = false)

    @After
    fun deletePlans() {
        context.deleteSharedPreferences(preferencesName)
    }

    @Test
    fun aMarkedMigrationGoesOverTorOnlyWithTorOffGloballyAndEveryRetryDoesToo() =
        runBlocking<Unit> {
            markAsTorMigration()
            val wallet = Wallet()

            assertTorFailure(wallet.broadcaster.submit(transaction, endpoint))
            assertEquals(1, wallet.migrationTorStarts.get())
            assertTorFailure(wallet.broadcaster.submit(transaction, endpoint))
            assertEquals(2, wallet.migrationTorStarts.get())
        }

    @Test
    fun theRetainedMarkStillForcesTorAfterARestart() =
        runBlocking<Unit> {
            markAsTorMigration()
            assertTorFailure(Wallet().broadcaster.submit(transaction, endpoint))

            val restarted = Wallet()

            assertTorFailure(restarted.broadcaster.submit(transaction, endpoint))
            assertEquals(1, restarted.migrationTorStarts.get())
            // The route the background resubmission takes.
            val resubmitted =
                restarted.torRouting.submit(endpoint, transaction.raw, txId, null) {
                    fail("a migration that requires Tor must not take the ordinary route")
                }
            assertTorFailure(resubmitted)
            assertEquals(2, restarted.migrationTorStarts.get())
        }

    @Test
    fun withoutATorCapableFactoryNothingIsSent() =
        runBlocking<Unit> {
            markAsTorMigration()
            val wallet = Wallet(hasTorFactory = false)

            assertFailsWith<TorUnavailableException> { wallet.broadcaster.submit(transaction, endpoint) }
            assertEquals(0, wallet.migrationTorStarts.get())
        }

    @Test
    fun anUnmarkedTransactionFollowsTheGlobalSetting() =
        runBlocking<Unit> {
            val off = Wallet()
            val success = TransactionSubmitResult.Success(txId)
            // With Tor off the ordinary route would reach for the network, so it is stood in for here.
            assertEquals(success, off.torRouting.submit(endpoint, transaction.raw, txId, null) { success })
            assertEquals(0, off.migrationTorStarts.get())

            val on = Wallet(isTorEnabled = true)

            assertTorFailure(on.broadcaster.submit(transaction, endpoint))
            assertEquals(1, on.ordinaryTorStarts.get())
            assertEquals(0, on.migrationTorStarts.get())
        }

    private fun marks() = MigrationTransactionMarks(markPreferences, namespace)

    private suspend fun markAsTorMigration() {
        marks().requireTor(listOf(txId))
        marks().markTransactions(listOf(txId))
    }

    private fun assertTorFailure(result: TransactionSubmitResult) {
        val failure = assertIs<TransactionSubmitResult.Failure>(result)
        assertTrue(failure.isTorFailure, "not a Tor failure: $failure")
    }

    /** One process's components, wired as `SlipstreamSynchronizer` wires them, over the stored marks and plans. */
    private inner class Wallet(
        isTorEnabled: Boolean = false,
        hasTorFactory: Boolean = true
    ) {
        val migrationTorStarts = AtomicInteger()
        val ordinaryTorStarts = AtomicInteger()

        private val migrationMarks = marks()

        val torRouting =
            MigrationTorRouting(
                marks = migrationMarks,
                torWalletClientFactory =
                    if (hasTorFactory) WalletClientFactory(context, failingTor(migrationTorStarts)) else null,
                network = ZcashNetwork.Mainnet,
                walletTip = { null }
            )

        val broadcaster =
            SlipstreamBroadcaster(
                backend = unusedBackend(),
                walletClientFactory =
                    WalletClientFactory(context, if (isTorEnabled) failingTor(ordinaryTorStarts) else null),
                sdkFlags = if (isTorEnabled) globalOff.copy(isTorEnabled = true) else globalOff,
                network = ZcashNetwork.Mainnet,
                walletTip = { null },
                // Never started, so it has no native handle and loads no library.
                engine =
                    SlipstreamEngine(
                        dbPath = File(context.cacheDir, "unused.sqlite3").absolutePath,
                        endpoint = endpoint,
                        networkId = ZcashNetwork.Mainnet.id,
                        torDir = null,
                        scope = CoroutineScope(Job())
                    ),
                planStore =
                    SubmitPlanStore(
                        context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE),
                        migrationMarks
                    ),
                saplingParamsDir = context.cacheDir,
                transactionReader = SlipstreamTransactionReader(File(context.cacheDir, "unused.sqlite3")),
                ensureSaplingParams = { fail("a submission needs no parameters") },
                torRouting = torRouting
            )

        private fun failingTor(starts: AtomicInteger) =
            LazyTorClient {
                starts.incrementAndGet()
                error("Tor is unavailable in this test")
            }

        private fun unusedBackend() =
            Proxy.newProxyInstance(Backend::class.java.classLoader, arrayOf(Backend::class.java)) { _, method, _ ->
                fail("a submission must not call the backend: ${method.name}")
            } as Backend
    }

    private class InMemoryPreferenceProvider : PreferenceProvider {
        private val values = mutableMapOf<String, String?>()

        override suspend fun hasKey(key: PreferenceKey) = key.key in values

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
}
