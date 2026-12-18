package cash.z.ecc.android.sdk.model

/** The funds an account holds at its own PQ transparent address. */
data class TPQBalance(
    val spendable: Zatoshi,
    /**
     * The value a payment cannot select yet: too few confirmations, locked, or at a receiver without a registered key.
     */
    val pending: Zatoshi
) {
    val total: Zatoshi get() = Zatoshi(spendable.value + pending.value)

    companion object {
        val ZERO = TPQBalance(spendable = Zatoshi(0), pending = Zatoshi(0))
    }
}

/** How much of a source pool a PQ migration moves. */
sealed interface TPQDraw {
    /** The pool's whole spendable balance (Max). */
    data object All : TPQDraw

    /** Exactly [value] from the pool; the fee comes out of what arrives. */
    data class Amount(
        val value: Zatoshi
    ) : TPQDraw
}
