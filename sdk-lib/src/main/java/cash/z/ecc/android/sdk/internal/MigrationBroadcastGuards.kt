package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.internal.transaction.PendingSubmitPlanStore
import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Suspends until the sync engine of a wallet fetches none of the wallet's own transactions, and returns the guard that
 * keeps it so until closed, or `null` when there is no such engine to hold back. A failure means that nothing may be
 * broadcast. A caller cancelled while it waits owns no guard.
 */
internal fun interface BroadcastGuardSource {
    suspend fun acquire(): AutoCloseable?
}

/**
 * Connects the migration broadcasts of a wallet to the sync engine that runs for it in this process.
 *
 * [OrchardMigrationSdkImpl] is independent of any `Synchronizer`, so it cannot ask the engine itself: a synchronizer
 * that owns an engine [register]s here under its network and alias, and every migration broadcast of that wallet runs
 * inside [holding]. With Tor on, the engine fetches the wallet's own transactions after it has reported a sync done; a
 * broadcast sent next to them could be linked to the wallet by its timing. Only those fetches after a sync are held
 * back: a sync pass is never held, and still fetches by transaction id what it needs.
 *
 * A guard belongs to one open engine, so a broadcast that starts before the wallet's engine is open, or that runs on
 * while the synchronizer is replaced, has none on the new engine. The new engine then takes one itself, before it
 * starts: see [Registration.inheritActiveBroadcasts].
 */
internal object MigrationBroadcastGuards {
    /** The engine of one synchronizer, as [register]ed for its wallet. */
    class Registration internal constructor(
        internal val key: String,
        internal val source: BroadcastGuardSource
    ) : AutoCloseable {
        /**
         * Takes a guard for the broadcasts of the wallet that are under way, and holds it until the last of them has
         * ended or this registration is closed. Does nothing without such a broadcast.
         *
         * To be called once the engine is open and before it starts. No broadcast is missed between the two ways to a
         * guard: [holding] counts a broadcast before it asks [source], and [source] has a guard to give from the
         * moment the engine is open. So a broadcast that found no engine was counted before this call, which sees it,
         * and one that is counted after this call finds the open engine and gets a guard of its own. An engine that has
         * not started fetches nothing, so its guard is ready at once and the start is not held up.
         *
         * @throws RuntimeException if [source] fails; no guard is held then
         */
        suspend fun inheritActiveBroadcasts() {
            if (isBroadcasting(key)) {
                source.acquire()?.let { inherit(this, it) }
            }
        }

        /**
         * Ends the registration and releases the guard it inherited. Closes exactly this registration: it does nothing
         * to a newer one that has taken its place.
         */
        override fun close() = unregister(this)
    }

    /**
     * Guards [registrations], [activeBroadcasts] and [inheritedGuards]; never held while a guard is taken or released.
     */
    private val lock = Any()

    private val registrations = mutableMapOf<String, Registration>()

    /** How many broadcasts of each wallet are inside [holding]; a wallet without any has no entry. */
    private val activeBroadcasts = mutableMapOf<String, Int>()

    /** The guards of [Registration.inheritActiveBroadcasts], only while the wallet has an active broadcast. */
    private val inheritedGuards = mutableMapOf<Registration, AutoCloseable>()

    /**
     * Makes [source] the one asked for the wallet's guards, in place of an earlier registration.
     *
     * @return the registration, to be closed when the engine is gone
     */
    fun register(
        network: ZcashNetwork,
        alias: String,
        source: BroadcastGuardSource
    ): Registration {
        val registration = Registration(PendingSubmitPlanStore.namespaceFor(network.id, alias), source)
        synchronized(lock) { registrations[registration.key] = registration }
        return registration
    }

    /**
     * Runs [broadcast] while the wallet's guard is held, and releases it when [broadcast] ends in any way. Without a
     * registration there is nothing to wait for. [broadcast] does not run when the guard cannot be taken, nor when the
     * caller was cancelled by the time it was. Calls may overlap, also for one wallet.
     *
     * It does not refuse a broadcast while the engine syncs, unlike the iOS SDK: the app makes that check before it
     * calls, and its forced broadcast window broadcasts on purpose while the engine follows the chain tip.
     */
    suspend fun <T> holding(
        network: ZcashNetwork,
        alias: String,
        broadcast: suspend () -> T
    ): T {
        val key = PendingSubmitPlanStore.namespaceFor(network.id, alias)
        synchronized(lock) { activeBroadcasts[key] = (activeBroadcasts[key] ?: 0) + 1 }
        try {
            val guard = synchronized(lock) { registrations[key] }?.source?.acquire()
            return try {
                currentCoroutineContext().ensureActive()
                broadcast()
            } finally {
                guard?.close()
            }
        } finally {
            endBroadcast(key)
        }
    }

    private fun isBroadcasting(key: String) = synchronized(lock) { key in activeBroadcasts }

    /** Keeps [guard] for [registration], or releases it at once when nothing needs it any more. */
    private fun inherit(
        registration: Registration,
        guard: AutoCloseable
    ) {
        val unneeded =
            synchronized(lock) {
                if (registration.key in activeBroadcasts && registrations[registration.key] === registration) {
                    inheritedGuards.put(registration, guard)
                } else {
                    guard
                }
            }
        releaseInherited(listOfNotNull(unneeded))
    }

    private fun unregister(registration: Registration) {
        val inherited =
            synchronized(lock) {
                registrations.remove(registration.key, registration)
                inheritedGuards.remove(registration)
            }
        releaseInherited(listOfNotNull(inherited))
    }

    private fun endBroadcast(key: String) {
        val ended =
            synchronized(lock) {
                val remaining = (activeBroadcasts[key] ?: 0) - 1
                if (remaining > 0) {
                    activeBroadcasts[key] = remaining
                    emptyList()
                } else {
                    activeBroadcasts -= key
                    inheritedGuards.keys.filter { it.key == key }.mapNotNull { inheritedGuards.remove(it) }
                }
            }
        releaseInherited(ended)
    }

    /**
     * A failed release is only logged: it must neither turn the result of the broadcast that ended into a failure, nor
     * stop the shutdown of the synchronizer.
     */
    private fun releaseInherited(guards: List<AutoCloseable>) =
        guards.forEach { guard ->
            runCatching { guard.close() }
                .onFailure { Twig.warn(it) { "An inherited broadcast guard could not be released" } }
        }
}
