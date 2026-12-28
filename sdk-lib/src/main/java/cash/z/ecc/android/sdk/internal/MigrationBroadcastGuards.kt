package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.internal.transaction.PendingSubmitPlanStore
import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap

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
 * broadcast sent next to them could be linked to the wallet by its timing.
 */
internal object MigrationBroadcastGuards {
    private class Registration(
        val source: BroadcastGuardSource
    )

    private val registrations = ConcurrentHashMap<String, Registration>()

    /**
     * Makes [source] the one asked for the wallet's guards, in place of an earlier registration.
     *
     * @return closes exactly this registration: it does nothing once a newer one has taken its place
     */
    fun register(
        network: ZcashNetwork,
        alias: String,
        source: BroadcastGuardSource
    ): AutoCloseable {
        val key = PendingSubmitPlanStore.namespaceFor(network.id, alias)
        val registration = Registration(source)
        registrations[key] = registration
        return AutoCloseable { registrations.remove(key, registration) }
    }

    /**
     * Runs [broadcast] while the wallet's guard is held, and releases it when [broadcast] ends in any way. Without a
     * registration there is nothing to wait for. [broadcast] does not run when the guard cannot be taken, nor when the
     * caller was cancelled by the time it was.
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
        val guard = registrations[key]?.source?.acquire()
        return try {
            currentCoroutineContext().ensureActive()
            broadcast()
        } finally {
            guard?.close()
        }
    }
}
