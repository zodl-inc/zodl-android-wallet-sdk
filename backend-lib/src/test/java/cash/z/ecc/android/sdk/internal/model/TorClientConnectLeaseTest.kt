package cash.z.ecc.android.sdk.internal.model

import cash.z.ecc.android.sdk.internal.Backend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TorClientConnectLeaseTest {
    // The connects under test never reach the wallet backend.
    private val backend =
        Proxy.newProxyInstance(Backend::class.java.classLoader, arrayOf(Backend::class.java)) { _, method, _ ->
            error("unexpected Backend call: ${method.name}")
        } as Backend

    @Test
    fun a_slow_connect_does_not_hold_up_another_connect() =
        runTest {
            val client = TorClient.forTests(handle = HANDLE, backend = backend, free = {})
            val stuck = CompletableDeferred<Unit>()

            val slow =
                async {
                    client.withConnectLease { handle ->
                        stuck.await()
                        handle
                    }
                }
            runCurrent()
            assertFalse(slow.isCompleted)

            // A submission's connect on the same handle runs while the slow one waits.
            assertEquals(HANDLE, client.withConnectLease { it })
            assertFalse(slow.isCompleted)

            stuck.complete(Unit)
            assertEquals(HANDLE, slow.await())
        }

    @Test
    fun dispose_during_a_connect_frees_the_runtime_after_it() =
        runTest {
            val freed = mutableListOf<Long>()
            val client = TorClient.forTests(handle = HANDLE, backend = backend, free = { freed += it })
            val stuck = CompletableDeferred<Unit>()

            val slow = async { client.withConnectLease { stuck.await() } }
            runCurrent()

            client.dispose()
            assertTrue(freed.isEmpty(), "not freed under a running connect")
            assertFailsWith<IllegalStateException> { client.withConnectLease { it } }

            stuck.complete(Unit)
            slow.await()
            assertEquals(listOf(HANDLE), freed)
        }

    private companion object {
        const val HANDLE = 7L
    }
}
