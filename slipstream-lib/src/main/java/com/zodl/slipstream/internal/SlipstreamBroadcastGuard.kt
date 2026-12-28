package com.zodl.slipstream.internal

import java.util.concurrent.atomic.AtomicLong

/** Owns a native guard of [SlipstreamEngine.broadcastGuard] and releases it exactly once, at the first [close]. */
internal class SlipstreamBroadcastGuard(
    private val native: EngineNative,
    guard: Long
) : AutoCloseable {
    private val guard = AtomicLong(guard)

    override fun close() {
        val owned = guard.getAndSet(0L)
        if (owned != 0L) native.broadcastGuardRelease(owned)
    }
}
