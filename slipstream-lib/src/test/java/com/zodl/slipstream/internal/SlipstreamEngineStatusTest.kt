package com.zodl.slipstream.internal

import cash.z.ecc.android.sdk.Synchronizer.Status
import cash.z.ecc.android.sdk.model.BlockHeight
import co.electriccoin.lightwallet.client.ExperimentalPostQuantumOhttp
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import co.electriccoin.lightwallet.client.model.OhttpEnvelopeV2State
import com.zodl.slipstream.SlipstreamOhttpEnvelopeStateException
import com.zodl.slipstream.SlipstreamSyncException
import com.zodl.slipstream.model.SlipstreamSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [SlipstreamEngine]'s status against a fake [EngineNative], driven by its own poll loop (a short
 * period): what the pure [nextStatus] cannot show - that the host's wish to run is recorded before the
 * native start, so a start that throws is reported, and that the previous tick's snapshot is the one
 * [serverReached] compares with.
 */
@OptIn(ExperimentalPostQuantumOhttp::class)
class SlipstreamEngineStatusTest {
    private class Harness(
        networkId: Int = 1,
        envelopeV2State: (Boolean) -> OhttpEnvelopeV2State = { OhttpEnvelopeV2State.OFF }
    ) {
        val native = FakeEngineNative()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine =
            SlipstreamEngine(
                dbPath = "wallet.db",
                endpoint = LightWalletEndpoint("relay.test", 443, true),
                networkId = networkId,
                torDir = null,
                scope = scope,
                native = native,
                pollIntervalMs = POLL_MS,
                failureOf = { chainTip, isTestnet -> syncFailure(chainTip, isTestnet, envelopeV2State) }
            )
        private val ticks = Channel<SlipstreamSnapshot>(Channel.UNLIMITED)

        /** Ticks that ended with [SlipstreamEngine.isChainTipFresh] different from their own snapshot. */
        val tipFreshMismatches = AtomicInteger()

        init {
            engine.onTick = {
                if (engine.isChainTipFresh.value != it.tipFresh) tipFreshMismatches.incrementAndGet()
                ticks.send(it)
            }
        }

        suspend fun awaitStatus(expected: Status) = withTimeout(WAIT_MS) { engine.status.first { it == expected } }

        suspend fun awaitTipFresh(expected: Boolean) =
            withTimeout(WAIT_MS) { engine.isChainTipFresh.first { it == expected } }

        /** Waits for [count] ticks that end after this call (whatever was already recorded is dropped). */
        suspend fun awaitTicks(count: Int) {
            var drained = ticks.tryReceive()
            while (drained.isSuccess) drained = ticks.tryReceive()
            withTimeout(WAIT_MS) { repeat(count) { ticks.receive() } }
        }

        fun close() = engine.shutdown()
    }

    /**
     * Regression (review 2026-10-23, M1): every stop-then-restart site of the synchronizer catches a failed
     * `start` and keeps polling. The idle engine the host wanted running must read DISCONNECTED, not keep
     * SYNCED for as long as the outage lasts; a later start that works recovers within a tick.
     */
    @Test
    fun a_failed_restart_is_disconnected_on_the_next_tick_and_a_later_start_recovers() =
        runBlocking {
            val h = Harness()
            try {
                h.engine.open(totalMemoryBytes = 0)
                assertEquals(Status.INITIALIZING, h.engine.status.value, "opened, not started")

                h.native.snapshot = snapshotOf(ENGINE_STATE_DONE)
                h.engine.start(ufvk = null, birthday = 0)
                h.engine.startPolling()
                h.awaitStatus(Status.SYNCED)

                // The host stops it (background): idle ticks say nothing about the network.
                h.engine.stop()
                h.native.snapshot = snapshotOf(ENGINE_STATE_IDLE)
                h.awaitTicks(3)
                assertEquals(Status.SYNCED, h.engine.status.value, "a host-stopped engine keeps its status")

                // The restart throws: the engine stays idle while the host wants it running.
                h.native.startThrows = true
                assertFailsWith<IllegalStateException> { h.engine.start(ufvk = null, birthday = 0) }
                assertFalse(h.engine.isRunning, "isRunning follows the native start, which failed")
                h.awaitStatus(Status.DISCONNECTED)

                // A start that works: Done on the next snapshot, SYNCED within a tick.
                h.native.startThrows = false
                h.native.snapshot = snapshotOf(ENGINE_STATE_DONE)
                h.engine.start(ufvk = null, birthday = 0)
                assertTrue(h.engine.isRunning)
                h.awaitStatus(Status.SYNCED)
                assertEquals(3, h.native.starts.get())
            } finally {
                h.close()
            }
        }

    /**
     * Review 2026-10-23, M4: a failed initial pass alternates attempts (state 1) and backoff idles under the
     * host's 20 s grace. The status stays DISCONNECTED across the attempts and comes back once a snapshot
     * shows the server answered (here: blocks fetched).
     */
    @Test
    fun a_retried_initial_pass_stays_disconnected_until_a_snapshot_shows_the_server_answered() =
        runBlocking {
            val h = Harness()
            try {
                h.engine.open(totalMemoryBytes = 0)
                h.native.snapshot = snapshotOf(ENGINE_STATE_SYNCING)
                h.engine.start(ufvk = null, birthday = 0)
                h.engine.startPolling()
                h.awaitStatus(Status.SYNCING)

                h.native.snapshot = snapshotOf(ENGINE_STATE_IDLE)
                h.awaitStatus(Status.DISCONNECTED)

                h.native.snapshot = snapshotOf(ENGINE_STATE_SYNCING)
                h.awaitTicks(3)
                assertEquals(Status.DISCONNECTED, h.engine.status.value, "an attempt that got no answer")

                h.native.snapshot = snapshotOf(ENGINE_STATE_SYNCING, fetched = 5)
                h.awaitStatus(Status.SYNCING)

                h.native.snapshot = snapshotOf(ENGINE_STATE_SYNCING, fetched = 5)
                h.awaitTicks(3)
                assertEquals(Status.SYNCING, h.engine.status.value, "a quiet tick of a healthy pass")
            } finally {
                h.close()
            }
        }

    /**
     * MOB-2338: [SlipstreamEngine.isChainTipFresh] is the engine's own `tipFresh`, published on the same tick
     * as the status and the network height. A persisted tip read at open fills the network height but is not
     * fresh; the flag follows the engine latch up, holds while the engine is stopped, and drops when a restart
     * re-masks it.
     */
    @Test
    fun chain_tip_freshness_follows_the_engine_latch_not_the_persisted_tip() =
        runBlocking {
            val h = Harness()
            try {
                h.engine.open(totalMemoryBytes = 0)
                assertEquals(BlockHeight.new(PERSISTED_TIP), h.engine.networkHeight.value, "persisted tip from open")
                assertFalse(h.engine.isChainTipFresh.value, "a persisted tip is not fresh")

                h.native.snapshot = snapshotOf(ENGINE_STATE_SYNCING)
                h.engine.start(ufvk = null, birthday = 0)
                h.engine.startPolling()
                h.awaitStatus(Status.SYNCING)
                h.awaitTicks(3)
                assertFalse(h.engine.isChainTipFresh.value, "syncing against the persisted tip, no server yet")

                h.native.snapshot = snapshotOf(ENGINE_STATE_SYNCING, fetched = 5, tipFresh = true)
                h.awaitTipFresh(true)
                h.awaitTicks(1)
                assertEquals(0, h.tipFreshMismatches.get(), "every tick publishes its own snapshot's tipFresh")

                h.engine.stop()
                h.native.snapshot = snapshotOf(ENGINE_STATE_IDLE, fetched = 5, tipFresh = true)
                h.awaitTicks(3)
                assertTrue(h.engine.isChainTipFresh.value, "the latch holds while the engine is stopped")

                h.native.snapshot = snapshotOf(ENGINE_STATE_SYNCING, tipFresh = false)
                h.engine.start(ufvk = null, birthday = 0)
                h.awaitTipFresh(false)
                h.awaitTicks(1)
                assertEquals(0, h.tipFreshMismatches.get(), "every tick publishes its own snapshot's tipFresh")
            } finally {
                h.close()
            }
        }

    /**
     * A sync failure while the network's version 2 OHTTP anti-rollback state is unreadable reaches the error
     * handler as [SlipstreamOhttpEnvelopeStateException], read for the engine's network; with a readable state
     * the same failure is the generic [SlipstreamSyncException].
     */
    @Test
    fun a_sync_failure_with_an_unreadable_envelope_state_is_typed() =
        runBlocking {
            val (typed, askedTyped) = dispatchedFailure(OhttpEnvelopeV2State.UNREADABLE)
            assertIs<SlipstreamOhttpEnvelopeStateException>(typed)
            assertEquals(100L, typed.chainTip)
            assertTrue(typed.isTestnet)
            assertEquals(OhttpEnvelopeV2State.UNREADABLE, typed.state)
            assertEquals(listOf(true), askedTyped, "the engine's network (testnet) is the one read")

            val (generic, _) = dispatchedFailure(OhttpEnvelopeV2State.READY)
            assertIs<SlipstreamSyncException>(generic)
            assertFalse(generic is SlipstreamOhttpEnvelopeStateException)

            val (mainnet, askedMainnet) = dispatchedFailure(OhttpEnvelopeV2State.STORAGE_FAILED, networkId = 1)
            assertIs<SlipstreamOhttpEnvelopeStateException>(mainnet)
            assertFalse(mainnet.isTestnet)
            assertEquals(listOf(false), askedMainnet, "the engine's network (mainnet) is the one read")
        }

    /**
     * The typed path across episodes: a handler that returns `true` on a [SlipstreamOhttpEnvelopeStateException]
     * restarts the engine (the app repaired the state); the failure resolves; a second error episode dispatches
     * again, with the state read afresh for it, and is generic once the state reads [OhttpEnvelopeV2State.READY].
     */
    @Test
    fun a_typed_failure_retries_and_a_second_episode_reads_the_state_again() =
        runBlocking {
            val reads = AtomicInteger()
            val stateNow = AtomicReference(OhttpEnvelopeV2State.UNREADABLE)
            val h =
                Harness(networkId = 0) {
                    reads.incrementAndGet()
                    stateNow.get()
                }
            val dispatched = Channel<Throwable?>(Channel.UNLIMITED)
            val resolved = Channel<Unit>(Channel.UNLIMITED)
            h.engine.onProcessorErrorHandler = { error ->
                dispatched.trySend(error)
                // As an app does: repair the state, then ask for the retry.
                val typed = error is SlipstreamOhttpEnvelopeStateException
                if (typed) stateNow.set(OhttpEnvelopeV2State.READY)
                typed
            }
            h.engine.onProcessorErrorResolved = { resolved.trySend(Unit) }
            try {
                h.engine.open(totalMemoryBytes = 0)
                h.native.snapshot = snapshotOf(ENGINE_STATE_ERROR)
                h.engine.start(ufvk = null, birthday = 0)
                val startsBefore = h.native.starts.get()
                h.engine.startPolling()

                val first = withTimeout(WAIT_MS) { dispatched.receive() }
                assertIs<SlipstreamOhttpEnvelopeStateException>(first)
                withTimeout(WAIT_MS) { while (h.native.starts.get() == startsBefore) delay(POLL_MS) }
                // The episode lasts (the retried pass fails too): no further read, dispatch or restart.
                h.awaitTicks(3)
                assertEquals(1, reads.get(), "one read for the episode")
                assertTrue(dispatched.tryReceive().isFailure, "one dispatch for the episode")
                assertEquals(startsBefore + 1, h.native.starts.get(), "one retry for the episode")

                // The repair worked: the next pass completes and the episode ends.
                h.native.snapshot = snapshotOf(ENGINE_STATE_DONE)
                withTimeout(WAIT_MS) { resolved.receive() }
                h.awaitTicks(3)
                assertTrue(dispatched.tryReceive().isFailure, "no dispatch while the episode is clear or ongoing")

                // A second episode: dispatched once more, with the state read again.
                h.native.snapshot = snapshotOf(ENGINE_STATE_ERROR)
                val second = withTimeout(WAIT_MS) { dispatched.receive() }
                assertIs<SlipstreamSyncException>(second)
                assertFalse(second is SlipstreamOhttpEnvelopeStateException)
                assertEquals(2, reads.get(), "the second episode reads the state again")
                h.awaitTicks(3)
                assertTrue(dispatched.tryReceive().isFailure, "one dispatch per episode")
                assertEquals(2, reads.get(), "no read while the episode lasts")
            } finally {
                h.close()
            }
        }

    /**
     * With Tor on, the engine fetches memos, sent outputs and fees after it reported the pass done: a raised
     * `txSetVersion` must re-read the transactions while the status stays SYNCED, once for each raise.
     */
    @Test
    fun transaction_data_that_arrives_after_the_sync_is_done_requeries_the_transactions() =
        runBlocking {
            val h = Harness()
            val requeries = Channel<Unit>(Channel.UNLIMITED)
            val collector = launch(Dispatchers.Default) { h.engine.requeryTicks.collect { requeries.send(it) } }
            try {
                h.engine.open(totalMemoryBytes = 0)
                h.native.snapshot = snapshotOf(ENGINE_STATE_DONE, txSetVersion = 1)
                h.engine.start(ufvk = null, birthday = 0)
                h.engine.startPolling()
                h.awaitStatus(Status.SYNCED)
                h.awaitTicks(3)
                delay(SETTLE_MS)
                while (requeries.tryReceive().isSuccess) Unit

                h.awaitTicks(3)
                assertTrue(requeries.tryReceive().isFailure, "nothing changed")

                h.native.snapshot = snapshotOf(ENGINE_STATE_DONE, txSetVersion = 2)
                withTimeout(WAIT_MS) { requeries.receive() }
                h.awaitTicks(3)
                assertTrue(requeries.tryReceive().isFailure, "one re-read for one change")
                assertEquals(Status.SYNCED, h.engine.status.value)
            } finally {
                collector.cancel()
                h.close()
            }
        }

    /** The exception an engine's first error episode dispatches with [stateNow], and the networks read. */
    private suspend fun dispatchedFailure(
        stateNow: OhttpEnvelopeV2State,
        networkId: Int = 0
    ): Pair<Throwable?, List<Boolean>> {
        val asked = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val h =
            Harness(networkId = networkId) { isTestnet ->
                asked += isTestnet
                stateNow
            }
        val dispatched = Channel<Throwable?>(Channel.UNLIMITED)
        h.engine.onProcessorErrorHandler = { error ->
            dispatched.trySend(error)
            false
        }
        return try {
            h.engine.open(totalMemoryBytes = 0)
            h.native.snapshot = snapshotOf(ENGINE_STATE_ERROR)
            h.engine.start(ufvk = null, birthday = 0)
            h.engine.startPolling()
            withTimeout(WAIT_MS) { dispatched.receive() } to asked.toList()
        } finally {
            h.close()
        }
    }

    private companion object {
        const val POLL_MS = 20L
        const val SETTLE_MS = 200L
        const val WAIT_MS = 10_000L
    }
}
