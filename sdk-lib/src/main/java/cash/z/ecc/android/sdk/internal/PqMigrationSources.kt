package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.model.JniPqMoveDraws
import cash.z.ecc.android.sdk.model.AccountBalance
import cash.z.ecc.android.sdk.model.PqDraw
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.Zatoshi

/**
 * Checks what the app asked [cash.z.ecc.android.sdk.Synchronizer.proposePqMigration] to move, before anything reaches
 * the backend, and resolves it to the amount to draw per pool.
 *
 * @param spendable the spendable balance of a source pool, read only once every source is allowed, so a source that is
 * not allowed is refused even while a balance is not known
 * @return the amount to draw from every selected pool, in map order
 * @throws TransactionEncoderException.PqMigrationNothingSelectedException if nothing moves
 * @throws TransactionEncoderException.PqMigrationInvalidSourceException if a source is not allowed
 * @throws TransactionEncoderException.PqMigrationAmountExceedsSpendableException if an amount is too high
 */
internal fun validatePqSources(
    sources: Map<TransactionPool, PqDraw>,
    spendable: (TransactionPool) -> Zatoshi
): Map<TransactionPool, Zatoshi> {
    sources.forEach { (pool, draw) -> requireAllowedSource(pool, draw) }
    val drawn = sources.entries.associate { (pool, draw) -> pool to resolveDraw(pool, draw, spendable(pool)) }
    if (drawn.values.none { it.value > 0L }) {
        throw TransactionEncoderException.PqMigrationNothingSelectedException
    }
    return drawn
}

private fun requireAllowedSource(
    pool: TransactionPool,
    draw: PqDraw
) {
    if (pool == TransactionPool.PQ_TRANSPARENT || (pool == TransactionPool.TRANSPARENT && draw is PqDraw.Amount)) {
        invalidSource(pool)
    }
}

private fun resolveDraw(
    pool: TransactionPool,
    draw: PqDraw,
    available: Zatoshi
): Zatoshi {
    val amount =
        when (draw) {
            PqDraw.All -> available
            is PqDraw.Amount -> draw.value
        }
    if (amount.value > available.value) {
        throw TransactionEncoderException.PqMigrationAmountExceedsSpendableException(pool)
    }
    return amount
}

private fun invalidSource(pool: TransactionPool): Nothing =
    throw TransactionEncoderException.PqMigrationInvalidSourceException(pool)

/**
 * The spendable balance of [pool] in this balance, the most [cash.z.ecc.android.sdk.Synchronizer.proposePqMigration]
 * may draw from it. The transparent pool counts [AccountBalance.unshieldedSpendable], the only transparent coins the
 * move selects. [TransactionPool.PQ_TRANSPARENT] is never a source, so it has nothing to draw.
 *
 * @throws TransactionEncoderException.ProposalSyncRequiredException for [TransactionPool.TRANSPARENT] while
 * [AccountBalance.unshieldedSpendable] is not known
 */
internal fun AccountBalance.pqMoveSpendable(pool: TransactionPool): Zatoshi =
    when (pool) {
        TransactionPool.TRANSPARENT -> {
            unshieldedSpendable
                ?: throw TransactionEncoderException.ProposalSyncRequiredException(
                    IllegalStateException("Transparent spendable balance is not known yet")
                )
        }

        TransactionPool.SAPLING -> {
            sapling.available
        }

        TransactionPool.ORCHARD -> {
            orchard.available
        }

        TransactionPool.IRONWOOD -> {
            ironwood.available
        }

        TransactionPool.PQ_TRANSPARENT -> {
            Zatoshi(0)
        }
    }

/**
 * Encodes [sources] as the draws the backend's `proposePqMove` and `getPqMoveFee` take (see [JniPqMoveDraws]).
 *
 * @throws TransactionEncoderException.PqMigrationInvalidSourceException for [TransactionPool.PQ_TRANSPARENT], which
 * [validatePqSources] refuses before any call reaches here
 */
internal fun Map<TransactionPool, PqDraw>.toJniPqMoveDraws(): LongArray {
    val draws = LongArray(JniPqMoveDraws.COUNT) { JniPqMoveDraws.OMITTED }
    forEach { (pool, draw) ->
        val index =
            when (pool) {
                TransactionPool.TRANSPARENT -> JniPqMoveDraws.TRANSPARENT
                TransactionPool.SAPLING -> JniPqMoveDraws.SAPLING
                TransactionPool.ORCHARD -> JniPqMoveDraws.ORCHARD
                TransactionPool.IRONWOOD -> JniPqMoveDraws.IRONWOOD
                TransactionPool.PQ_TRANSPARENT -> invalidSource(pool)
            }
        draws[index] =
            when (draw) {
                PqDraw.All -> JniPqMoveDraws.ALL
                is PqDraw.Amount -> draw.value.value
            }
    }
    return draws
}
