package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.model.PqDraw
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.Zatoshi

/**
 * Checks what the app asked [cash.z.ecc.android.sdk.Synchronizer.proposePqMigration] to move, before anything reaches
 * the backend, and resolves it to the amount to draw per pool.
 *
 * This part needs no core support, so the mock and the Rust-backed implementation share it.
 *
 * @param spendable the spendable balance of a source pool
 * @return the amount to draw from every selected pool, in map order
 * @throws TransactionEncoderException.PqMigrationNothingSelectedException if nothing moves
 * @throws TransactionEncoderException.PqMigrationInvalidSourceException if a source is not allowed
 * @throws TransactionEncoderException.PqMigrationAmountExceedsSpendableException if an amount is too high
 */
internal fun validatePqSources(
    sources: Map<TransactionPool, PqDraw>,
    spendable: (TransactionPool) -> Zatoshi
): Map<TransactionPool, Zatoshi> {
    val drawn = sources.entries.associate { (pool, draw) -> pool to resolveDraw(pool, draw, spendable(pool)) }
    if (drawn.values.none { it.value > 0L }) {
        throw TransactionEncoderException.PqMigrationNothingSelectedException
    }
    return drawn
}

private fun resolveDraw(
    pool: TransactionPool,
    draw: PqDraw,
    available: Zatoshi
): Zatoshi {
    val amount =
        when {
            pool == TransactionPool.PQ_TRANSPARENT -> invalidSource(pool)
            draw is PqDraw.All -> available
            pool == TransactionPool.TRANSPARENT -> invalidSource(pool)
            else -> (draw as PqDraw.Amount).value
        }
    if (amount.value > available.value) {
        throw TransactionEncoderException.PqMigrationAmountExceedsSpendableException(pool)
    }
    return amount
}

private fun invalidSource(pool: TransactionPool): Nothing =
    throw TransactionEncoderException.PqMigrationInvalidSourceException(pool)
