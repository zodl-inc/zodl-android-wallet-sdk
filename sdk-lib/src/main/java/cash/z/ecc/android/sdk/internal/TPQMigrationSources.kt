package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.model.JniTPQMoveDraws
import cash.z.ecc.android.sdk.model.AccountBalance
import cash.z.ecc.android.sdk.model.TPQDraw
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.Zatoshi

/**
 * Checks what the app asked [cash.z.ecc.android.sdk.Synchronizer.proposeTPQMigration] to move, before anything reaches
 * the backend, and resolves it to the amount to draw per pool.
 *
 * @param spendable the spendable balance of a source pool, read only once every source is allowed, so a source that is
 * not allowed is refused even while a balance is not known
 * @return the amount to draw from every selected pool, in map order
 * @throws TransactionEncoderException.TPQMigrationNothingSelectedException if nothing moves
 * @throws TransactionEncoderException.TPQMigrationInvalidSourceException if a source is not allowed
 * @throws TransactionEncoderException.TPQMigrationAmountExceedsSpendableException if an amount is too high
 */
internal fun validateTPQSources(
    sources: Map<TransactionPool, TPQDraw>,
    spendable: (TransactionPool) -> Zatoshi
): Map<TransactionPool, Zatoshi> {
    sources.forEach { (pool, draw) -> requireAllowedSource(pool, draw) }
    val drawn = sources.entries.associate { (pool, draw) -> pool to resolveDraw(pool, draw, spendable(pool)) }
    if (drawn.values.none { it.value > 0L }) {
        throw TransactionEncoderException.TPQMigrationNothingSelectedException
    }
    return drawn
}

private fun requireAllowedSource(
    pool: TransactionPool,
    draw: TPQDraw
) {
    if (pool == TransactionPool.TPQ || (pool == TransactionPool.TRANSPARENT && draw is TPQDraw.Amount)) {
        invalidSource(pool)
    }
}

private fun resolveDraw(
    pool: TransactionPool,
    draw: TPQDraw,
    available: Zatoshi
): Zatoshi {
    val amount =
        when (draw) {
            TPQDraw.All -> available
            is TPQDraw.Amount -> draw.value
        }
    if (amount.value > available.value) {
        throw TransactionEncoderException.TPQMigrationAmountExceedsSpendableException(pool)
    }
    return amount
}

private fun invalidSource(pool: TransactionPool): Nothing =
    throw TransactionEncoderException.TPQMigrationInvalidSourceException(pool)

/**
 * The spendable balance of [pool] in this balance, the most [cash.z.ecc.android.sdk.Synchronizer.proposeTPQMigration]
 * may draw from it. The transparent pool counts [AccountBalance.unshieldedSpendable], the only transparent coins the
 * move selects. [TransactionPool.TPQ] is never a source, so it has nothing to draw.
 *
 * @throws TransactionEncoderException.ProposalSyncRequiredException for [TransactionPool.TRANSPARENT] while
 * [AccountBalance.unshieldedSpendable] is not known
 */
internal fun AccountBalance.tpqMoveSpendable(pool: TransactionPool): Zatoshi =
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

        TransactionPool.TPQ -> {
            Zatoshi(0)
        }
    }

/**
 * Encodes [sources] as the draws the backend's `proposeTPQMove` and `getTPQMoveFee` take (see [JniTPQMoveDraws]).
 *
 * @throws TransactionEncoderException.TPQMigrationInvalidSourceException for [TransactionPool.TPQ], which
 * [validateTPQSources] refuses before any call reaches here
 */
internal fun Map<TransactionPool, TPQDraw>.toJniTPQMoveDraws(): LongArray {
    val draws = LongArray(JniTPQMoveDraws.COUNT) { JniTPQMoveDraws.OMITTED }
    forEach { (pool, draw) ->
        val index =
            when (pool) {
                TransactionPool.TRANSPARENT -> JniTPQMoveDraws.TRANSPARENT
                TransactionPool.SAPLING -> JniTPQMoveDraws.SAPLING
                TransactionPool.ORCHARD -> JniTPQMoveDraws.ORCHARD
                TransactionPool.IRONWOOD -> JniTPQMoveDraws.IRONWOOD
                TransactionPool.TPQ -> invalidSource(pool)
            }
        draws[index] =
            when (draw) {
                TPQDraw.All -> JniTPQMoveDraws.ALL
                is TPQDraw.Amount -> draw.value.value
            }
    }
    return draws
}
