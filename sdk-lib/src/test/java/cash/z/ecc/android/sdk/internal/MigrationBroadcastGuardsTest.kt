package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which source a wallet's broadcasts ask for their guard, and who releases it. */
class MigrationBroadcastGuardsTest {
    private val asked = mutableListOf<String>()
    private var released = 0

    private fun source(name: String) =
        BroadcastGuardSource {
            asked += name
            AutoCloseable { released++ }
        }

    private suspend fun broadcast(
        network: ZcashNetwork = ZcashNetwork.Testnet,
        alias: String = ALIAS
    ) = MigrationBroadcastGuards.holding(network, alias) { "sent" }

    @Test
    fun a_closed_registration_is_not_asked_any_more() =
        runBlocking {
            val registration = MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS, source("engine"))
            assertEquals("sent", broadcast())
            registration.close()
            assertEquals("sent", broadcast())

            assertEquals(listOf("engine"), asked)
            assertEquals(1, released)
        }

    /** A replaced synchronizer can finish closing after its successor has registered. */
    @Test
    fun closing_an_old_registration_leaves_the_newer_one_of_the_same_wallet() =
        runBlocking {
            val old = MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS, source("old"))
            MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS, source("new")).use {
                old.close()
                old.close()
                broadcast()
            }
            broadcast()

            assertEquals(listOf("new"), asked)
        }

    @Test
    fun wallets_are_told_apart_by_network_and_by_alias() =
        runBlocking {
            MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS, source("testnet")).use {
                broadcast(network = ZcashNetwork.Mainnet)
                broadcast(alias = "another_wallet")
                assertTrue(asked.isEmpty())

                broadcast()
            }

            assertEquals(listOf("testnet"), asked)
        }

    @Test
    fun a_source_with_nothing_to_hold_back_does_not_stop_the_broadcast() =
        runBlocking {
            MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS) { null }.use {
                assertEquals("sent", broadcast())
            }
        }

    /** The guard can arrive in the moment the caller is cancelled: it is released, and nothing is sent. */
    @Test
    fun a_caller_cancelled_when_the_guard_arrives_sends_nothing_and_releases_it() =
        runBlocking {
            var sent = false
            val cancelling =
                BroadcastGuardSource {
                    currentCoroutineContext().job.cancel(CancellationException("caller gone"))
                    AutoCloseable { released++ }
                }
            MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS, cancelling).use {
                launch {
                    MigrationBroadcastGuards.holding(ZcashNetwork.Testnet, ALIAS) { sent = true }
                }.join()
            }

            assertFalse(sent)
            assertEquals(1, released)
        }

    private companion object {
        const val ALIAS = "MigrationBroadcastGuardsTest"
    }
}
