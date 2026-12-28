package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    @Test
    fun a_broadcast_under_way_before_the_engine_opens_is_inherited_until_it_ends() =
        runBlocking {
            val broadcast = startBroadcast()
            MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS, source("engine")).use {
                it.inheritActiveBroadcasts()
                assertEquals(listOf("engine"), asked)
                assertEquals(0, released, "held while the broadcast runs")

                broadcast.finish()
                assertEquals(1, released)
            }
            assertEquals(1, released, "released once")
        }

    /** The broadcast asked the engine before it was open, so it has no guard of its own. */
    @Test
    fun a_broadcast_that_found_the_engine_closed_is_inherited_once_it_is_open() =
        runBlocking {
            var isOpen = false
            val engine = BroadcastGuardSource { if (isOpen) source("open").acquire() else null }
            MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS, engine).use {
                val broadcast = startBroadcast()
                isOpen = true
                it.inheritActiveBroadcasts()
                assertEquals(listOf("open"), asked)
                assertEquals(0, released)

                broadcast.finish()
                assertEquals(1, released)
            }
        }

    @Test
    fun overlapping_broadcasts_keep_the_inherited_guard_until_the_last_one_ends() =
        runBlocking {
            val first = startBroadcast()
            val second = startBroadcast()
            MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS, source("engine")).use {
                it.inheritActiveBroadcasts()
                first.finish()
                assertEquals(0, released, "the second broadcast still runs")
                second.finish()
                assertEquals(1, released)
            }
        }

    @Test
    fun without_an_active_broadcast_of_the_wallet_no_guard_is_inherited() =
        runBlocking {
            val another = startBroadcast(alias = "another_wallet")
            MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS, source("engine")).use {
                it.inheritActiveBroadcasts()
            }
            another.finish()

            assertTrue(asked.isEmpty())
        }

    @Test
    fun closing_the_registration_during_the_broadcast_releases_the_inherited_guard_once() =
        runBlocking {
            val broadcast = startBroadcast()
            val registration = MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS, source("engine"))
            registration.inheritActiveBroadcasts()

            registration.close()
            assertEquals(1, released)
            registration.close()
            broadcast.finish()
            assertEquals(1, released)
        }

    /** The broadcast ends, or the registration closes, in the moment the guard arrives. */
    @Test
    fun a_guard_that_arrives_when_nothing_needs_it_any_more_is_released_at_once() =
        runBlocking {
            val ending = startBroadcast()
            val endsFirst =
                BroadcastGuardSource {
                    ending.finish()
                    AutoCloseable { released++ }
                }
            MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS, endsFirst).use {
                it.inheritActiveBroadcasts()
                assertEquals(1, released, "the broadcast has ended")
            }

            val broadcast = startBroadcast()
            lateinit var closing: MigrationBroadcastGuards.Registration
            closing =
                MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS) {
                    closing.close()
                    AutoCloseable { released++ }
                }
            closing.inheritActiveBroadcasts()
            assertEquals(2, released, "the registration is closed")
            broadcast.finish()
        }

    @Test
    fun a_failed_or_cancelled_broadcast_is_not_counted_any_more() =
        runBlocking {
            assertFailsWith<IllegalStateException> {
                MigrationBroadcastGuards.holding(ZcashNetwork.Testnet, ALIAS) { error("not sent") }
            }
            MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS) { error("no guard") }.use {
                assertFailsWith<IllegalStateException> { broadcast() }
            }
            startBroadcast().job.cancelAndJoin()
            MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS) { awaitCancellation() }.use {
                val waiting = launch(start = CoroutineStart.UNDISPATCHED) { broadcast() }
                waiting.cancelAndJoin()
            }

            MigrationBroadcastGuards.register(ZcashNetwork.Testnet, ALIAS, source("engine")).use {
                it.inheritActiveBroadcasts()
            }
            assertTrue(asked.isEmpty(), "no broadcast is left to hold back for")
        }

    @Test
    fun a_failing_release_of_the_inherited_guard_does_not_fail_the_broadcast() =
        runBlocking {
            val broadcast = startBroadcast()
            MigrationBroadcastGuards
                .register(ZcashNetwork.Testnet, ALIAS) { AutoCloseable { error("release failed") } }
                .use {
                    it.inheritActiveBroadcasts()
                    broadcast.finish()
                    assertFalse(broadcast.job.isCancelled)
                }
        }

    private class RunningBroadcast(
        val job: Job,
        private val gate: CompletableDeferred<Unit>
    ) {
        suspend fun finish() {
            gate.complete(Unit)
            job.join()
        }
    }

    /** A broadcast that is already inside [MigrationBroadcastGuards.holding] and stays there until finished. */
    private fun CoroutineScope.startBroadcast(alias: String = ALIAS): RunningBroadcast {
        val gate = CompletableDeferred<Unit>()
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) {
                MigrationBroadcastGuards.holding(ZcashNetwork.Testnet, alias) { gate.await() }
            }
        return RunningBroadcast(job, gate)
    }

    private companion object {
        const val ALIAS = "MigrationBroadcastGuardsTest"
    }
}
