package com.zodl.slipstream.internal

import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [SlipstreamEngine.broadcastGuard] against a [FakeEngineNative]: the threads it uses, and who releases the guard. */
class SlipstreamEngineBroadcastGuardTest {
    private val native = FakeEngineNative()
    private val engine =
        SlipstreamEngine(
            dbPath = "wallet.db",
            endpoint = LightWalletEndpoint("relay.test", 443, true),
            networkId = 1,
            torDir = null,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            native = native,
            pollIntervalMs = POLL_MS
        )

    @Test
    fun the_wait_runs_beside_the_control_lane_so_a_snapshot_goes_through_meanwhile() =
        runBlocking {
            val gate = CountDownLatch(1)
            native.guardGate = gate
            engine.open(totalMemoryBytes = 0)
            engine.startPolling()
            val guard = async(Dispatchers.Default) { engine.broadcastGuard() }
            try {
                awaitWaitEntered()
                val before = native.snapshots.get()
                withTimeout(WAIT_MS) { while (native.snapshots.get() < before + 2) delay(POLL_MS) }
                withTimeout(WAIT_MS) { engine.stop() }
                assertTrue(guard.isActive, "still waiting for the engine's fetches")
            } finally {
                gate.countDown()
            }

            assertNotNull(withTimeout(WAIT_MS) { guard.await() }).close()

            assertTrue(native.waiterThreads.single().startsWith(CONTROL_LANE), "the handle is used on its own lane")
            assertTrue(!native.waitThreads.single().startsWith(CONTROL_LANE), "the blocking wait is not")
            assertEquals(listOf(FakeEngineNative.WAITER), native.waitersConsumed.toList())
            engine.shutdown()
        }

    @Test
    fun closing_a_guard_twice_releases_it_once() =
        runBlocking {
            engine.open(totalMemoryBytes = 0)
            val guard = assertNotNull(engine.broadcastGuard())
            assertTrue(native.guardsReleased.isEmpty(), "held until closed")

            guard.close()
            guard.close()

            assertEquals(listOf(FakeEngineNative.GUARD), native.guardsReleased.toList())
        }

    @Test
    fun a_cancelled_caller_returns_at_once_and_the_late_guard_is_released() =
        runBlocking {
            val gate = CountDownLatch(1)
            native.guardGate = gate
            engine.open(totalMemoryBytes = 0)
            val guard = async(Dispatchers.Default) { engine.broadcastGuard() }
            try {
                awaitWaitEntered()
                withTimeout(WAIT_MS) { guard.cancelAndJoin() }
                assertTrue(native.guardsReleased.isEmpty(), "the native wait is still running")
            } finally {
                gate.countDown()
            }

            withTimeout(WAIT_MS) { while (native.guardsReleased.isEmpty()) delay(POLL_MS) }
            assertEquals(listOf(FakeEngineNative.GUARD), native.guardsReleased.toList())
        }

    @Test
    fun an_engine_shut_down_during_the_wait_still_hands_the_guard_over() =
        runBlocking {
            val gate = CountDownLatch(1)
            native.guardGate = gate
            engine.open(totalMemoryBytes = 0)
            val guard = async(Dispatchers.Default) { engine.broadcastGuard() }
            try {
                awaitWaitEntered()
                engine.free()
                engine.shutdown()
            } finally {
                gate.countDown()
            }

            assertNotNull(withTimeout(WAIT_MS) { guard.await() }).close()
            assertEquals(listOf(FakeEngineNative.GUARD), native.guardsReleased.toList())
        }

    @Test
    fun an_engine_that_is_not_open_has_nothing_to_hold_back() =
        runBlocking {
            assertNull(engine.broadcastGuard(), "never opened")
            engine.open(totalMemoryBytes = 0)
            engine.free()
            assertNull(engine.broadcastGuard(), "freed")

            assertTrue(native.waiterThreads.isEmpty())
            assertTrue(native.waitersConsumed.isEmpty())
        }

    @Test
    fun a_native_failure_reaches_the_caller_and_leaves_no_guard() =
        runBlocking {
            engine.open(totalMemoryBytes = 0)

            native.waiterThrows = true
            assertFailsWith<RuntimeException> { engine.broadcastGuard() }
            assertTrue(native.waitersConsumed.isEmpty())

            native.waiterThrows = false
            native.waitThrows = true
            assertFailsWith<RuntimeException> { engine.broadcastGuard() }
            assertTrue(native.guardsReleased.isEmpty())

            native.waitThrows = false
            assertNotNull(engine.broadcastGuard(), "a failure does not break the next broadcast").close()
        }

    private suspend fun awaitWaitEntered() =
        withContext(Dispatchers.IO) {
            assertTrue(native.waitEntered.await(WAIT_MS, TimeUnit.MILLISECONDS), "the wait has begun")
        }

    private companion object {
        const val POLL_MS = 20L
        const val WAIT_MS = 10_000L
        const val CONTROL_LANE = "slipstream-io"
    }
}
