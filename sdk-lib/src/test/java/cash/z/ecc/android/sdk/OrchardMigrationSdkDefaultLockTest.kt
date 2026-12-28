package cash.z.ecc.android.sdk

import cash.z.ecc.android.sdk.model.TransactionPool
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.Mockito.mock
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The default `lockRemainingBalance(source)` and `unlockRemainingBalance(source)` of [OrchardMigrationSdk], as an
 * implementation written before they existed sees them: only an Orchard lock reaches its own Orchard lock.
 */
class OrchardMigrationSdkDefaultLockTest {
    private class LegacySdk(
        delegate: OrchardMigrationSdk
    ) : OrchardMigrationSdk by delegate {
        var orchardLocks = 0

        override suspend fun lockRemainingOrchardBalance() {
            orchardLocks++
        }

        override suspend fun lockRemainingBalance(source: TransactionPool) =
            super<OrchardMigrationSdk>.lockRemainingBalance(source)

        override suspend fun unlockRemainingBalance(source: TransactionPool) =
            super<OrchardMigrationSdk>.unlockRemainingBalance(source)
    }

    private val sdk = LegacySdk(mock(OrchardMigrationSdk::class.java))

    @Test
    fun locking_orchard_is_the_existing_orchard_lock() =
        runTest {
            sdk.lockRemainingBalance(TransactionPool.ORCHARD)
            assertEquals(1, sdk.orchardLocks)
        }

    @Test
    fun locking_any_other_pool_fails_without_locking_orchard() =
        runTest {
            for (pool in TransactionPool.entries - TransactionPool.ORCHARD) {
                assertFailsWith<UnsupportedOperationException> { sdk.lockRemainingBalance(pool) }
            }
            assertEquals(0, sdk.orchardLocks)
        }

    @Test
    fun unlocking_is_unsupported() =
        runTest {
            for (pool in TransactionPool.entries) {
                assertFailsWith<UnsupportedOperationException> { sdk.unlockRemainingBalance(pool) }
            }
        }
}
