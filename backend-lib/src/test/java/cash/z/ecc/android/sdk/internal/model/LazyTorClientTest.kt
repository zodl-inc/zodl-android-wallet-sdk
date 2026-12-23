package cash.z.ecc.android.sdk.internal.model

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LazyTorClientTest {
    @Test
    fun getOrCreate_after_dispose_throws() =
        runTest {
            val lazyTorClient = LazyTorClient { error("factory should not be invoked once disposed") }

            lazyTorClient.dispose()

            assertFailsWith<IllegalStateException> { lazyTorClient.getOrCreate() }
        }

    @Test
    fun dispose_is_idempotent() =
        runTest {
            val lazyTorClient = LazyTorClient { error("factory should not be invoked once disposed") }

            lazyTorClient.dispose()
            lazyTorClient.dispose()

            assertFailsWith<IllegalStateException> { lazyTorClient.getOrCreate() }
        }

    @Test
    fun ifCreated_does_not_wait_for_a_creation_in_progress() =
        runTest {
            val bootstrap = CompletableDeferred<Unit>()
            val lazyTorClient =
                LazyTorClient {
                    bootstrap.await()
                    error("never created in this test")
                }
            val creating = async { runCatching { lazyTorClient.getOrCreate() } }
            runCurrent()

            var ran = false
            lazyTorClient.ifCreated { ran = true }
            assertFalse(ran)

            bootstrap.complete(Unit)
            creating.await()
        }

    @Test
    fun calls_waiting_when_dispose_starts_fail_without_creating() =
        runTest {
            val bootstrap = CompletableDeferred<Unit>()
            var factoryCalls = 0
            val lazyTorClient =
                LazyTorClient {
                    factoryCalls++
                    bootstrap.await()
                    error("the network blocks Tor")
                }
            val first = async { runCatching { lazyTorClient.getOrCreate() } }
            runCurrent()
            // A second use waits for the first bootstrap.
            val second = async { runCatching { lazyTorClient.getOrCreate() } }
            runCurrent()

            val disposing = async { lazyTorClient.dispose() }
            runCurrent()
            bootstrap.complete(Unit)
            disposing.await()

            assertTrue(first.await().isFailure)
            assertIs<IllegalStateException>(second.await().exceptionOrNull())
            assertEquals(1, factoryCalls, "the waiting call does not bootstrap again")
        }

    @Test
    fun getOrCreate_failure_does_not_cache_and_factory_is_retried() =
        runTest {
            var factoryCallCount = 0
            val lazyTorClient =
                LazyTorClient {
                    factoryCallCount++
                    error("boom $factoryCallCount")
                }

            assertFailsWith<IllegalStateException> { lazyTorClient.getOrCreate() }
            assertFailsWith<IllegalStateException> { lazyTorClient.getOrCreate() }

            assertEquals(2, factoryCallCount)
        }
}
