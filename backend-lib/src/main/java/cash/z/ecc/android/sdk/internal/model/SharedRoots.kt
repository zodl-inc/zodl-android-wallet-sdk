package cash.z.ecc.android.sdk.internal.model

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One root per key, shared by everyone who [acquire]s that key, and freed when the last of them
 * releases it.
 *
 * [TorClient.shared] keeps one Tor runtime per Tor directory with it: a second arti client on a
 * directory that one already uses opens it read-only, bootstraps again and holds its own guards,
 * circuits and threads, so every component that made its own [TorClient] used to cost a full Tor
 * client. Each caller gets an isolated handle of the shared root instead, whose streams never share
 * a circuit with anyone else's.
 */
internal class SharedRoots<R : Any, H : Any>(
    private val free: suspend (R) -> Unit
) {
    private class Entry<R : Any>(
        val root: R
    ) {
        var users = 0
    }

    private val mutex = Mutex()
    private val roots = mutableMapOf<String, Entry<R>>()

    /**
     * The handle [isolate] makes from the root of [key], creating the root with [create] when there
     * is none. [isolate] gets the root and the release callback the handle must call exactly once,
     * when it is disposed; the root is freed when the last handle has called it.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun acquire(
        key: String,
        create: suspend () -> R,
        isolate: suspend (root: R, release: suspend () -> Unit) -> H
    ): H =
        mutex.withLock {
            val entry = roots[key] ?: Entry(create()).also { roots[key] = it }
            val handle =
                try {
                    isolate(entry.root) { release(key, entry) }
                } catch (e: Throwable) {
                    if (entry.users == 0) {
                        roots.remove(key)
                        free(entry.root)
                    }
                    throw e
                }
            entry.users++
            handle
        }

    /** The number of roots alive, for the tests. */
    suspend fun size(): Int = mutex.withLock { roots.size }

    private suspend fun release(
        key: String,
        entry: Entry<R>
    ) {
        mutex.withLock {
            check(entry.users > 0) { "A shared root was released more often than acquired" }
            entry.users--
            if (entry.users == 0 && roots[key] === entry) {
                roots.remove(key)
                free(entry.root)
            }
        }
    }
}
