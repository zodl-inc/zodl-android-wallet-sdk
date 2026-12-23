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
