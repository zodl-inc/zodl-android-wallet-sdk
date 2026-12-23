package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.model.JniTPQMoveDraws
import cash.z.ecc.android.sdk.model.AccountBalance
import cash.z.ecc.android.sdk.model.TPQBalance
import cash.z.ecc.android.sdk.model.TPQDraw
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TPQMigrationSourcesTest {
    private val spendable =
        mapOf(
            TransactionPool.TRANSPARENT to Zatoshi(50_000_000),
            TransactionPool.ORCHARD to Zatoshi(200_000_000),
            TransactionPool.IRONWOOD to Zatoshi(10_000_000)
        )

    private fun validate(sources: Map<TransactionPool, TPQDraw>) =
        validateTPQSources(sources) { spendable[it] ?: Zatoshi(0) }

    @Test
    fun all_resolves_to_the_whole_spendable_balance() {
        val drawn = validate(mapOf(TransactionPool.TRANSPARENT to TPQDraw.All, TransactionPool.IRONWOOD to TPQDraw.All))

        assertEquals(Zatoshi(50_000_000), drawn.getValue(TransactionPool.TRANSPARENT))
        assertEquals(Zatoshi(10_000_000), drawn.getValue(TransactionPool.IRONWOOD))
    }

    @Test
    fun an_amount_up_to_the_spendable_balance_is_kept() {
        val drawn = validate(mapOf(TransactionPool.ORCHARD to TPQDraw.Amount(Zatoshi(120_000_000))))

        assertEquals(Zatoshi(120_000_000), drawn.getValue(TransactionPool.ORCHARD))
    }

    @Test
    fun an_empty_selection_is_rejected() {
        assertFailsWith<TransactionEncoderException.TPQMigrationNothingSelectedException> { validate(emptyMap()) }
    }

    @Test
    fun a_pool_with_nothing_spendable_selected_alone_moves_nothing() {
        assertFailsWith<TransactionEncoderException.TPQMigrationNothingSelectedException> {
            validate(mapOf(TransactionPool.SAPLING to TPQDraw.All))
        }
    }

    @Test
    fun the_tpq_pool_is_never_a_source() {
        val error =
            assertFailsWith<TransactionEncoderException.TPQMigrationInvalidSourceException> {
                validate(mapOf(TransactionPool.TPQ to TPQDraw.All))
            }
        assertEquals(TransactionPool.TPQ, error.pool)
    }

    @Test
    fun the_transparent_pool_takes_no_custom_amount() {
        assertFailsWith<TransactionEncoderException.TPQMigrationInvalidSourceException> {
            validate(mapOf(TransactionPool.TRANSPARENT to TPQDraw.Amount(Zatoshi(1))))
        }
    }

    @Test
    fun an_amount_above_the_spendable_balance_names_its_pool() {
        val error =
            assertFailsWith<TransactionEncoderException.TPQMigrationAmountExceedsSpendableException> {
                validate(mapOf(TransactionPool.ORCHARD to TPQDraw.Amount(Zatoshi(200_000_001))))
            }
        assertEquals(TransactionPool.ORCHARD, error.pool)
    }

    @Test
    fun the_draws_cross_jni_one_per_pool_in_order() {
        val draws =
            mapOf(
                TransactionPool.IRONWOOD to TPQDraw.Amount(Zatoshi(7)),
                TransactionPool.TRANSPARENT to TPQDraw.All,
                TransactionPool.ORCHARD to TPQDraw.Amount(Zatoshi(0))
            ).toJniTPQMoveDraws()

        assertContentEquals(longArrayOf(JniTPQMoveDraws.ALL, JniTPQMoveDraws.OMITTED, 0, 7), draws)
        assertEquals(JniTPQMoveDraws.COUNT, draws.size)
    }

    @Test
    fun the_tpq_pool_never_crosses_jni() {
        val error =
            assertFailsWith<TransactionEncoderException.TPQMigrationInvalidSourceException> {
                mapOf(TransactionPool.TPQ to TPQDraw.All).toJniTPQMoveDraws()
            }
        assertEquals(TransactionPool.TPQ, error.pool)
    }

    @Test
    fun the_spendable_balance_of_a_pool_is_its_available_value_and_the_tpq_pool_has_none() {
        val balance =
            AccountBalance(
                sapling = WalletBalance(Zatoshi(1), Zatoshi(10), Zatoshi(10)),
                orchard = WalletBalance(Zatoshi(2), Zatoshi(10), Zatoshi(10)),
                ironwood = WalletBalance(Zatoshi(3), Zatoshi(10), Zatoshi(10)),
                unshielded = Zatoshi(7),
                tpq = TPQBalance(spendable = Zatoshi(5), pending = Zatoshi(0)),
                unshieldedSpendable = Zatoshi(6)
            )

        assertEquals(
            listOf(Zatoshi(6), Zatoshi(1), Zatoshi(2), Zatoshi(3), Zatoshi(0)),
            TransactionPool.entries.map { balance.tpqMoveSpendable(it) }
        )
    }

    @Test
    fun only_the_spendable_part_of_the_unshielded_balance_can_be_drawn() {
        val balance =
            AccountBalance(
                sapling = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                orchard = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                ironwood = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                unshielded = Zatoshi(50_000),
                unshieldedSpendable = Zatoshi(20_000)
            )

        val drawn =
            validateTPQSources(mapOf(TransactionPool.TRANSPARENT to TPQDraw.All)) { balance.tpqMoveSpendable(it) }

        assertEquals(Zatoshi(20_000), drawn.getValue(TransactionPool.TRANSPARENT))
    }

    @Test
    fun an_unshielded_balance_with_nothing_spendable_moves_nothing() {
        val balance =
            AccountBalance(
                sapling = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                orchard = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                ironwood = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                unshielded = Zatoshi(50_000),
                unshieldedSpendable = Zatoshi(0)
            )

        assertFailsWith<TransactionEncoderException.TPQMigrationNothingSelectedException> {
            validateTPQSources(mapOf(TransactionPool.TRANSPARENT to TPQDraw.All)) { balance.tpqMoveSpendable(it) }
        }
    }

    @Test
    fun an_unknown_unshielded_spendable_value_requires_a_sync_rather_than_moving_nothing() {
        val balance =
            AccountBalance(
                sapling = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                orchard = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                ironwood = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                unshielded = Zatoshi(50_000),
                unshieldedSpendable = null
            )

        assertFailsWith<TransactionEncoderException.ProposalSyncRequiredException> {
            validateTPQSources(mapOf(TransactionPool.TRANSPARENT to TPQDraw.All)) { balance.tpqMoveSpendable(it) }
        }
    }

    @Test
    fun a_transparent_amount_is_an_invalid_source_even_while_the_spendable_value_is_unknown() {
        val balance =
            AccountBalance(
                sapling = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                orchard = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                ironwood = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                unshielded = Zatoshi(50_000),
                unshieldedSpendable = null
            )

        val refused =
            assertFailsWith<TransactionEncoderException.TPQMigrationInvalidSourceException> {
                validateTPQSources(mapOf(TransactionPool.TRANSPARENT to TPQDraw.Amount(Zatoshi(10_000)))) {
                    balance.tpqMoveSpendable(it)
                }
            }
        assertEquals(TransactionPool.TRANSPARENT, refused.pool)
    }

    @Test
    fun no_spendable_balance_is_read_while_any_source_is_not_allowed() {
        val read = mutableListOf<TransactionPool>()

        assertFailsWith<TransactionEncoderException.TPQMigrationInvalidSourceException> {
            validateTPQSources(
                mapOf(TransactionPool.ORCHARD to TPQDraw.All, TransactionPool.TPQ to TPQDraw.All)
            ) {
                read += it
                Zatoshi(0)
            }
        }
        assertEquals(emptyList<TransactionPool>(), read)
    }

    @Test
    fun an_unknown_unshielded_spendable_value_does_not_block_a_shielded_source() {
        val balance =
            AccountBalance(
                sapling = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                orchard = WalletBalance(Zatoshi(30_000), Zatoshi(0), Zatoshi(0)),
                ironwood = WalletBalance(Zatoshi(0), Zatoshi(0), Zatoshi(0)),
                unshielded = Zatoshi(50_000),
                unshieldedSpendable = null
            )

        val drawn = validateTPQSources(mapOf(TransactionPool.ORCHARD to TPQDraw.All)) { balance.tpqMoveSpendable(it) }

        assertEquals(Zatoshi(30_000), drawn.getValue(TransactionPool.ORCHARD))
    }
}
