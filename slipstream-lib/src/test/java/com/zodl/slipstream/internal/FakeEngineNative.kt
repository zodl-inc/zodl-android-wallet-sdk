package com.zodl.slipstream.internal

import com.zodl.slipstream.model.SlipstreamEvent
import com.zodl.slipstream.model.SlipstreamSnapshot
import com.zodl.slipstream.model.SlipstreamWalletSummary
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** An [EngineNative] whose snapshot a test sets, and whose broadcast guards it can hold up, fail and count. */
internal class FakeEngineNative : EngineNative {
    @Volatile
    var snapshot: SlipstreamSnapshot = snapshotOf(ENGINE_STATE_IDLE)

    @Volatile
    var startThrows = false

    val starts = AtomicInteger()

    val snapshots = AtomicInteger()

    @Volatile
    var waiterThrows = false

    @Volatile
    var waitThrows = false

    /** What a guard waits for; `null` returns it at once. */
    @Volatile
    var guardGate: CountDownLatch? = null

    /** Counted down when a guard wait begins. */
    val waitEntered = CountDownLatch(1)

    val waiterThreads = CopyOnWriteArrayList<String>()

    val waitThreads = CopyOnWriteArrayList<String>()

    val waitersConsumed = CopyOnWriteArrayList<Long>()

    val guardsReleased = CopyOnWriteArrayList<Long>()

    override suspend fun ensureLoaded() = Unit

    override fun open(
        dbPath: String,
        serverHost: String,
        serverPort: Int,
        useTls: Boolean,
        networkId: Int,
        totalMemoryBytes: Long
    ): Long = HANDLE

    override fun start(
        handle: Long,
        ufvk: String?,
        birthdayHeight: Long,
        torDir: String?
    ): Boolean {
        starts.incrementAndGet()
        check(!startThrows) { "slipstream start failed" }
        return true
    }

    override fun stop(handle: Long): Boolean = true

    override fun stopForWalletChange(handle: Long): Boolean = true

    override fun snapshot(handle: Long): SlipstreamSnapshot {
        snapshots.incrementAndGet()
        return snapshot
    }

    override fun drainEvents(handle: Long): Array<SlipstreamEvent> = emptyArray()

    override fun walletSummary(
        handle: Long,
        trustedConfirmations: Int,
        untrustedConfirmations: Int,
        allowZeroConfShielding: Boolean
    ): SlipstreamWalletSummary? = null

    override fun notifyTxChange(handle: Long): Boolean = true

    override fun broadcastGuardWaiter(handle: Long): Long {
        waiterThreads += Thread.currentThread().name
        check(!waiterThrows) { "native waiter failure" }
        return WAITER
    }

    override fun broadcastGuardWait(waiter: Long): Long {
        waitThreads += Thread.currentThread().name
        waitersConsumed += waiter
        waitEntered.countDown()
        guardGate?.await()
        check(!waitThrows) { "native wait failure" }
        return GUARD
    }

    override fun broadcastGuardRelease(guard: Long) {
        guardsReleased += guard
    }

    override fun free(handle: Long) = Unit

    companion object {
        const val HANDLE = 7L

        /** Negative, as a tagged Android heap pointer is when read as a `Long`. */
        const val WAITER = -11L

        const val GUARD = -13L
    }
}

/** The chain tip of every [snapshotOf], also of the one a fake engine opens with. */
internal const val PERSISTED_TIP = 100L

internal fun snapshotOf(
    state: Int,
    fetched: Long = 0,
    tipFresh: Boolean = false,
    txSetVersion: Long = 0
) = SlipstreamSnapshot(
    chainTip = PERSISTED_TIP,
    fetchedBlocks = fetched,
    scannedBlocks = 0,
    enhancedTxs = 0,
    currentRangeEnd = 0,
    state = state,
    passTotalBlocks = 0,
    spendableHint = false,
    rangesCompleted = 0,
    isRecovering = false,
    progressPermille = 0,
    stalledSeconds = 0,
    tipFresh = tipFresh,
    txSetVersion = txSetVersion
)
