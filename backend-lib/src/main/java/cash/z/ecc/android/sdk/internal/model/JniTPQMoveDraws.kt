package cash.z.ecc.android.sdk.internal.model

/**
 * How the per-pool draws of the move to the account's own post-quantum address cross JNI to `proposeTPQMove` and
 * `getTPQMoveFee`: one value per source pool at the indices below, each [OMITTED], [ALL] or an exact non-negative
 * amount in zatoshis. The values and the order are JNI contract with `quantum_safe::tpq_move::sources_from_draws`.
 */
object JniTPQMoveDraws {
    /** The pool is not a source of the move. */
    const val OMITTED = -1L

    /** Everything spendable in the pool moves. */
    const val ALL = -2L

    /** The index of the transparent (P2PKH and P2SH) draw. */
    const val TRANSPARENT = 0

    /** The index of the Sapling draw. */
    const val SAPLING = 1

    /** The index of the Orchard draw. */
    const val ORCHARD = 2

    /** The index of the Ironwood draw. */
    const val IRONWOOD = 3

    /** The number of draws. */
    const val COUNT = 4
}
