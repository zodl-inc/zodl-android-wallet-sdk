package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.model.PqDraw
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.Zatoshi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PqMigrationSourcesTest {
    private val spendable =
        mapOf(
            TransactionPool.TRANSPARENT to Zatoshi(50_000_000),
            TransactionPool.ORCHARD to Zatoshi(200_000_000),
            TransactionPool.IRONWOOD to Zatoshi(10_000_000)
        )

    private fun validate(sources: Map<TransactionPool, PqDraw>) =
        validatePqSources(sources) { spendable[it] ?: Zatoshi(0) }

    @Test
    fun all_resolves_to_the_whole_spendable_balance() {
        val drawn = validate(mapOf(TransactionPool.TRANSPARENT to PqDraw.All, TransactionPool.IRONWOOD to PqDraw.All))

        assertEquals(Zatoshi(50_000_000), drawn.getValue(TransactionPool.TRANSPARENT))
        assertEquals(Zatoshi(10_000_000), drawn.getValue(TransactionPool.IRONWOOD))
    }

    @Test
    fun an_amount_up_to_the_spendable_balance_is_kept() {
        val drawn = validate(mapOf(TransactionPool.ORCHARD to PqDraw.Amount(Zatoshi(120_000_000))))

        assertEquals(Zatoshi(120_000_000), drawn.getValue(TransactionPool.ORCHARD))
    }

    @Test
    fun an_empty_selection_is_rejected() {
        assertFailsWith<TransactionEncoderException.PqMigrationNothingSelectedException> { validate(emptyMap()) }
    }

    @Test
    fun a_pool_with_nothing_spendable_selected_alone_moves_nothing() {
        assertFailsWith<TransactionEncoderException.PqMigrationNothingSelectedException> {
            validate(mapOf(TransactionPool.SAPLING to PqDraw.All))
        }
    }

    @Test
    fun the_pq_pool_is_never_a_source() {
        val error =
            assertFailsWith<TransactionEncoderException.PqMigrationInvalidSourceException> {
                validate(mapOf(TransactionPool.PQ_TRANSPARENT to PqDraw.All))
            }
        assertEquals(TransactionPool.PQ_TRANSPARENT, error.pool)
    }

    @Test
    fun the_transparent_pool_takes_no_custom_amount() {
        assertFailsWith<TransactionEncoderException.PqMigrationInvalidSourceException> {
            validate(mapOf(TransactionPool.TRANSPARENT to PqDraw.Amount(Zatoshi(1))))
        }
    }

    @Test
    fun an_amount_above_the_spendable_balance_names_its_pool() {
        val error =
            assertFailsWith<TransactionEncoderException.PqMigrationAmountExceedsSpendableException> {
                validate(mapOf(TransactionPool.ORCHARD to PqDraw.Amount(Zatoshi(200_000_001))))
            }
        assertEquals(TransactionPool.ORCHARD, error.pool)
    }
}
