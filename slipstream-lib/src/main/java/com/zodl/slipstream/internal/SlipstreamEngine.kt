@file:Suppress("MaxLineLength", "LongParameterList", "TooManyFunctions")

package com.zodl.slipstream.internal

import cash.z.ecc.android.sdk.Ohttp
import cash.z.ecc.android.sdk.Synchronizer.Status
import cash.z.ecc.android.sdk.internal.Twig
import cash.z.ecc.android.sdk.internal.model.ConfirmationsPolicy
import cash.z.ecc.android.sdk.model.AccountBalance
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.PercentDecimal
import co.electriccoin.lightwallet.client.ExperimentalPostQuantumOhttp
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import co.electriccoin.lightwallet.client.model.OhttpEnvelopeV2State
import com.zodl.slipstream.SlipstreamOhttpEnvelopeStateException
import com.zodl.slipstream.SlipstreamSyncException
import com.zodl.slipstream.model.SlipstreamSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

/**
 * The Slipstream handle owner and 2 s poll loop (`KOTLIN_ROSETTA.md` section 2.2). Every native
 * call that takes the handle runs on [SlipstreamDispatchers.SLIPSTREAM_IO]; the tick order is
 * fixed: snapshot -> drainEvents -> stall watchdog -> walletSummary -> scalar flows -> state
 * dispatch -> the section 5.4 tx re-query rule.
 */
internal class SlipstreamEngine(
    private val dbPath: String,
    private val endpoint: LightWalletEndpoint,
    /** 1 = mainnet, 0 = testnet (`FFI_JNI_CONTRACT.md` section 3.2). */
    private val networkId: Int,
    /** Engine-owned Tor state directory - NEVER the SDK's own `TorClient` dir (DECISIONS.md D7). */
    private val torDir: String?,
    /** Engine-owned; cancelled via [shutdown], invoked from the synchronizer's `close()`. */
    private val scope: CoroutineScope,
    /** The native binding; a test supplies a fake (see [EngineNative]). */
    private val native: EngineNative = EngineNative.Jni,
    /** The poll period; `HOSTING.md` section 9's 2 s in production, shorter in tests. */
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    /**
     * The exception of a sync failure at `chainTip` on the engine's network (testnet when `true`):
     * [syncFailure] over `Ohttp.envelopeV2State` in production, over a fake state reader in tests.
     */
    private val failureOf: (chainTip: Long, isTestnet: Boolean) -> SlipstreamSyncException = ::productionSyncFailure
) {
    private var handle: Long = 0L
    private var gate = PollGate.INITIAL
    private var errorGate = ErrorEpisodeGate.INITIAL
    private var pollJob: Job? = null

    /** Guards [pollJob] across [startPolling]/[stopPolling] (see [stopPolling]); never the engine itself. */
    private val pollLock = Any()
    private var lastStartBirthday: Long = 0L

    /**
     * True from a successful [start] until the next [stop] ([isRunning]). Written on
     * [SlipstreamDispatchers.SLIPSTREAM_IO] by [start]/[stop].
     */
    @Volatile
    private var running = false

    /**
     * True from the host's start request until [stop], whether or not the native start succeeded: what
     * [nextStatus] reads as "the host wants the engine running". Set BEFORE the native start, so a start
     * that throws (every stop-then-restart site in `SlipstreamSynchronizer` catches and logs it, and
     * keeps polling) leaves an idle engine the host wanted running, reported DISCONNECTED on the next
     * tick instead of keeping the last healthy status indefinitely. Written on
     * [SlipstreamDispatchers.SLIPSTREAM_IO] by [start]/[stop], read by [dispatchState] there too.
     */
    @Volatile
    private var hostWantsRunning = false

    /**
     * Consecutive ticks whose snapshot reported a stale tip; feeds [effectiveTipFresh]'s fail-open.
     * Counted in ticks rather than wall-clock time on purpose - it must measure how long the mask
     * has been applied to LIVE observations, and no tick means no observation to mask.
     */
    private var staleTipTicks = 0

    /**
     * Mirrors the iOS twin's `isRunning` member (`SlipstreamSynchronizer.swift`): true from a
     * successful [start] until the next [stop], including the internal retry [dispatchState] issues
     * on error-episode recovery. Lets a caller (`SlipstreamSynchronizer.onForeground`) tell an
     * already-running engine apart from a stopped one - `FFI_JNI_CONTRACT.md` section 3.5's `start`
     * unconditionally aborts any in-flight pass and reruns its bounded quiescence drain, so calling
     * it again on an engine that is already live churns useful work instead of resuming it.
     */
    val isRunning: Boolean
        get() = running

    /** R63: `state == 2` dispatch, once per error episode (`KOTLIN_ROSETTA.md` section 2.3). Wired in Phase 4, T10. */
    var onProcessorErrorHandler: ((Throwable?) -> Boolean)? = null

    /** R64: fires on the first `state ∈ {0, 1, 3}` tick after an error episode. Wired in Phase 4, T10. */
    var onProcessorErrorResolved: (() -> Unit)? = null

    /** R62: adapter-internal crash during [tick] itself - a poll-loop bug, not an engine state. Wired in Phase 4, T10. */
    var onCriticalErrorHandler: ((Throwable?) -> Boolean)? = null

    /**
     * Fires once per tick, after every engine-owned state update - the only per-heartbeat signal
     * available to host logic that needs a cadence rather than a state change (e.g. the T8
     * resubmission tick, which checks its schedule on every tick and cannot be built on a `StateFlow`,
     * since `StateFlow` suppresses unchanged values). The loop waits for it, so it must return
     * quickly. Exceptions are caught by the same try/catch as the rest of [tick] (see [startPolling]).
     */
    var onTick: (suspend (SlipstreamSnapshot) -> Unit)? = null

    val status = MutableStateFlow(Status.INITIALIZING)
    val progress = MutableStateFlow(PercentDecimal.ZERO_PERCENT)
    val areFundsSpendable = MutableStateFlow(false)
    val networkHeight = MutableStateFlow<BlockHeight?>(null)
    val isChainTipFresh = MutableStateFlow(false)
    val fullyScannedHeight = MutableStateFlow<BlockHeight?>(null)
    val walletBalances = MutableStateFlow<Map<AccountUuid, AccountBalance>?>(null)
    val lastSnapshot = MutableStateFlow<SlipstreamSnapshot?>(null)

    /** Bumped whenever the section 5.4 rule fires; the transaction read path maps it to a re-read. */
    val requeryTicks = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    suspend fun open(totalMemoryBytes: Long) =
        withContext(SlipstreamDispatchers.SLIPSTREAM_IO) {
            check(handle == 0L) { "engine already open" }
            native.ensureLoaded()
            handle =
                native.open(
                    dbPath = dbPath,
                    serverHost = endpoint.host,
                    serverPort = endpoint.port,
                    useTls = endpoint.isSecure,
                    networkId = networkId,
                    totalMemoryBytes = totalMemoryBytes
                )
            check(handle != 0L) { "slipstream open() failed" }
            tick()
        }

    suspend fun start(
        ufvk: String?,
        birthday: Long
    ) = withContext(SlipstreamDispatchers.SLIPSTREAM_IO) {
        if (handle == 0L) {
            Twig.warn { "Slipstream engine start skipped: handle already freed" }
            return@withContext
        }
        lastStartBirthday = birthday
        hostWantsRunning = true
        native.start(handle, ufvk, birthday, torDir)
        running = true
    }

    /**
     * The plain stop (backgrounding, shutdown, a restart that leaves the wallet alone).
     *
     * @return the engine's quiescence verdict: `true` if every aborted pass on the engine's record
     * finished and its wallet commit drained within their bounded waits, `false` if either ran out
     * - also for a pass an earlier stop or start gave up on. `true` unconditionally when the handle
     * is already closed (`handle == 0L`), since there is nothing left to quiesce.
     */
    suspend fun stop(): Boolean =
        withContext(SlipstreamDispatchers.SLIPSTREAM_IO) {
            // Cleared before the native stop leaves the engine idle, so no tick can read that idle as the
            // engine's own (see [nextStatus]).
            hostWantsRunning = false
            running = false
            if (handle != 0L) native.stop(handle) else true
        }

    /**
     * The stop to make right before changing the wallet (an account import or deletion, a rewind):
     * the engine asks the running session to end at its next block, then stops exactly as [stop]
     * does. The caller refuses the change on `false`.
     *
     * @return the same verdict as [stop].
     */
    suspend fun stopForWalletChange(): Boolean =
        withContext(SlipstreamDispatchers.SLIPSTREAM_IO) {
            val quiescent = if (handle != 0L) native.stopForWalletChange(handle) else true
            running = false
            quiescent
        }

    suspend fun notifyTxChange() =
        withContext(SlipstreamDispatchers.SLIPSTREAM_IO) {
            if (handle != 0L) native.notifyTxChange(handle)
        }

    /**
     * Holds back the engine's fetches of the wallet's own transactions, for a broadcast: with Tor on they run after a
     * pass is reported complete, and the server could link a transaction sent next to them to the wallet. Suspends
     * until the fetches in progress have stopped (at most one slice of 256 transactions, or a [stop]); none runs until
     * the returned guard is closed. `null` when the engine is not open: there is nothing to hold back, and an engine
     * opened while the broadcast still runs takes a guard for it before it starts (see
     * [cash.z.ecc.android.sdk.internal.MigrationBroadcastGuards.Registration.inheritActiveBroadcasts]).
     *
     * Only the waiter is taken on [SlipstreamDispatchers.SLIPSTREAM_IO]; the blocking wait runs beside it, so a stop, a
     * snapshot or a free is never queued behind it. The native work runs in [broadcastGuardScope], outside the
     * caller's job: a waiter once taken is always waited for, also when this engine shuts down meanwhile, while a
     * cancelled caller returns at once and the guard that arrives later is released.
     *
     * @throws RuntimeException if the native side fails: no guard is held, so nothing may be broadcast
     */
    suspend fun broadcastGuard(): AutoCloseable? {
        val acquiring = broadcastGuardScope.async { acquireBroadcastGuard() }
        return try {
            acquiring.await()
        } catch (e: CancellationException) {
            broadcastGuardScope.launch {
                runCatching { acquiring.await()?.close() }
                    .onFailure { Twig.warn { "Slipstream broadcast guard of a cancelled caller was not taken" } }
            }
            throw e
        }
    }

    private suspend fun acquireBroadcastGuard(): AutoCloseable? {
        val waiter =
            withContext(SlipstreamDispatchers.SLIPSTREAM_IO) {
                if (handle != 0L) native.broadcastGuardWaiter(handle) else null
            }
        return waiter?.let { SlipstreamBroadcastGuard(native, native.broadcastGuardWait(it)) }
    }

    /**
     * A tick crash never kills the loop; [onCriticalErrorHandler] is offered the exception instead
     * of a silent swallow. Cancellation is never reported as critical - it exits the loop instead,
     * exactly like any other coroutine cancellation.
     */
    @Suppress("TooGenericExceptionCaught")
    fun startPolling() {
        if (handle == 0L) return
        synchronized(pollLock) {
            pollJob?.cancel()
            pollJob =
                scope.launch(SlipstreamDispatchers.SLIPSTREAM_IO) {
                    while (isActive) {
                        try {
                            tick()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            onCriticalErrorHandler?.invoke(e)
                        }
                        delay(pollIntervalMs.milliseconds)
                    }
                }
        }
    }

    /**
     * [startPolling] and this are serialized on [pollLock]: both are reached from several host
     * coroutines (the preparation tail, `onForeground`, `resume`, a sync burst's restore), and an
     * unsynchronized cancel-then-relaunch could leave a loop running that no later stop reaches. A
     * private lock rather than `@Synchronized`: a synchronized method takes the instance's monitor
     * before anything else runs, which the unit tests' Mockito mocks of this class contend on.
     */
    fun stopPolling() {
        synchronized(pollLock) {
            pollJob?.cancel()
            pollJob = null
        }
    }

    /**
     * Stops the poll loop and cancels [scope] - the engine's own, not the synchronizer's. Called
     * once, from the synchronizer's `close()`.
     */
    fun shutdown() {
        stopPolling()
        scope.cancel()
    }

    /** Runs ON [SlipstreamDispatchers.SLIPSTREAM_IO]. One tick, `KOTLIN_ROSETTA.md` section 2.2 order. */
    private suspend fun tick() {
        if (handle == 0L) return

        val snap = native.snapshot(handle)

        native.drainEvents(handle)

        if (snap.state == 1 && snap.stalledSeconds >= STALL_LOG_SECONDS) {
            android.util.Log.e(
                "slipstream",
                "[slipstream] sync stalled: no counter movement for ${snap.stalledSeconds}s (state=1)"
            )
        }

        val summary =
            native.walletSummary(
                handle = handle,
                trustedConfirmations = ConfirmationsPolicy.TRUSTED_CONFIRMATIONS,
                untrustedConfirmations = ConfirmationsPolicy.UNTRUSTED_CONFIRMATIONS,
                allowZeroConfShielding = ConfirmationsPolicy.ALLOW_ZERO_CONF_SHIELDING
            )
        summary?.let {
            walletBalances.value =
                it.toAccountBalances(
                    isRecovering = snap.isRecovering,
                    tipFresh = effectiveTipFresh(snap.tipFresh, staleTipTicks)
                )
            fullyScannedHeight.value = it.fullyScannedHeight.takeIf { height -> height > 0 }?.let(BlockHeight::new)
        }
        staleTipTicks = if (snap.tipFresh) 0 else staleTipTicks + 1

        if (snap.chainTip > 0) networkHeight.value = BlockHeight.new(snap.chainTip)
        isChainTipFresh.value = snap.tipFresh
        progress.value = permilleToPercentDecimal(snap.progressPermille)
        areFundsSpendable.value = snap.spendableHint

        val previous = lastSnapshot.value
        lastSnapshot.value = snap
        dispatchState(snap, previous)

        val decision = gate.reduce(snap)
        gate = decision.next
        if (decision.requeryTransactions) requeryTicks.tryEmit(Unit)

        onTick?.invoke(snap)
    }

    /**
     * `KOTLIN_ROSETTA.md` section 2.3 verbatim: `state == 2` dispatches [onProcessorErrorHandler]
     * exactly once per episode (a `true` return retries via [start]); the first `state ∈ {0, 1, 3}`
     * tick after an episode dispatches [onProcessorErrorResolved]. [ErrorEpisodeGate] is the pure
     * enter/stay/leave/none decision; this function is only the side-effecting shell around it.
     * The status itself is [nextStatus]: an idle engine the host stopped keeps its last status; an
     * engine retrying a failed pass stays DISCONNECTED until a snapshot shows the server was reached
     * ([serverReached], against the previous tick's snapshot).
     */
    private suspend fun dispatchState(
        snap: SlipstreamSnapshot,
        previous: SlipstreamSnapshot?
    ) {
        status.value =
            nextStatus(
                previous = status.value,
                state = snap.state,
                hostWantsRunning = hostWantsRunning,
                serverReached = serverReached(previous, snap)
            )
        val (transition, next) = errorGate.reduce(snap.state)
        errorGate = next
        when (transition) {
            ErrorEpisodeTransition.ENTER -> {
                val handler = onProcessorErrorHandler
                val retry =
                    handler != null &&
                        handler(failureOf(snap.chainTip, networkId != MAINNET_ID))
                if (retry) start(ufvk = null, birthday = lastStartBirthday)
            }

            ErrorEpisodeTransition.LEAVE -> {
                onProcessorErrorResolved?.invoke()
            }

            ErrorEpisodeTransition.STAY, ErrorEpisodeTransition.NONE -> {
                Unit
            }
        }
    }

    suspend fun free() =
        withContext(SlipstreamDispatchers.SLIPSTREAM_IO) {
            if (handle != 0L) {
                native.free(handle)
                handle = 0L
            }
        }

    companion object {
        /** `networkId` of mainnet (`FFI_JNI_CONTRACT.md` section 3.2); every other value is testnet. */
        private const val MAINNET_ID = 1

        /** `HOSTING.md` section 9: a steady 1-2 s tick. */
        const val POLL_INTERVAL_MS = 2_000L
        const val STALL_LOG_SECONDS = 120L

        /** Never cancelled, so that every native waiter is consumed and every guard released; see [broadcastGuard]. */
        private val broadcastGuardScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

/** [syncFailure] over `Ohttp.envelopeV2State`: the production [SlipstreamEngine] failure. */
@OptIn(ExperimentalPostQuantumOhttp::class)
private fun productionSyncFailure(
    chainTip: Long,
    isTestnet: Boolean
): SlipstreamSyncException = syncFailure(chainTip, isTestnet) { Ohttp.envelopeV2State(it) }

/**
 * The exception an error episode dispatches: [SlipstreamOhttpEnvelopeStateException] when the network's
 * version 2 OHTTP anti-rollback state ([envelopeV2State], read now) fails (unreadable, of the other network,
 * a failing storage: the iOS twin's set), so that the app can offer the repair; the generic
 * [SlipstreamSyncException] otherwise, also when the state cannot be read at all (the failure must still be
 * dispatched).
 */
@OptIn(ExperimentalPostQuantumOhttp::class)
@Suppress("TooGenericExceptionCaught", "SwallowedException", "ReturnCount")
internal fun syncFailure(
    chainTip: Long,
    isTestnet: Boolean,
    envelopeV2State: (Boolean) -> OhttpEnvelopeV2State
): SlipstreamSyncException {
    val state =
        try {
            envelopeV2State(isTestnet)
        } catch (_: RuntimeException) {
            // A fixed message: a native failure's text is not logged.
            Twig.warn { "OHTTP version 2 state not readable at a sync failure" }
            null
        } catch (_: LinkageError) {
            // A native library without the entry point: the failure is still dispatched.
            Twig.warn { "OHTTP version 2 state not readable at a sync failure" }
            null
        }
    return when (state) {
        OhttpEnvelopeV2State.UNREADABLE, OhttpEnvelopeV2State.OTHER_NETWORK, OhttpEnvelopeV2State.STORAGE_FAILED -> {
            SlipstreamOhttpEnvelopeStateException(chainTip, isTestnet, state)
        }

        else -> {
            SlipstreamSyncException(chainTip)
        }
    }
}
