package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.internal.jni.MigrationRustBackend
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TypesafeMigrationBackendImplTest {
    private val account = AccountUuid.new(ByteArray(16) { it.toByte() })

    @Test
    fun lockable_pools_have_their_own_backend_code() {
        assertEquals(MigrationRustBackend.LOCK_POOL_ORCHARD, TransactionPool.ORCHARD.toLockPoolCode())
        assertEquals(MigrationRustBackend.LOCK_POOL_SAPLING, TransactionPool.SAPLING.toLockPoolCode())
    }

    @Test
    fun every_other_pool_is_refused_before_the_rust_backend_is_loaded() =
        runTest {
            var loads = 0
            val backend =
                TypesafeMigrationBackendImpl {
                    loads++
                    error("The Rust backend must not be loaded")
                }
            for (pool in TransactionPool.entries - setOf(TransactionPool.ORCHARD, TransactionPool.SAPLING)) {
                assertFailsWith<IllegalArgumentException> {
                    backend.lockRemainingBalance(DB_PATH, ZcashNetwork.Testnet, account, pool)
                }
                assertFailsWith<IllegalArgumentException> {
                    backend.unlockRemainingBalance(DB_PATH, ZcashNetwork.Testnet, account, pool)
                }
            }
            assertEquals(0, loads)
        }

    private companion object {
        const val DB_PATH = "unused.sqlite3"
    }
}
