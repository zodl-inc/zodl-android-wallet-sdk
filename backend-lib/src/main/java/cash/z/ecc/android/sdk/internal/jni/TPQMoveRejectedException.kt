package cash.z.ecc.android.sdk.internal.jni

import androidx.annotation.Keep

/**
 * Thrown from native code by `proposeTPQMove` and `getTPQMoveFee` when the move to the account's own post-quantum
 * address is refused for one of the fixed [reason]s; every other failure stays a plain [RuntimeException].
 *
 * [pool] is the `TransactionPool` constant name of the pool an [EXCEEDS_SPENDABLE] or [INVALID_SOURCE] failure is
 * about, and `null` otherwise. Neither the message nor any field carries an address or a key.
 *
 * Kept because only `throw_if_tpq_move_rejected` in `lib.rs` constructs it: its name and `(String, String, String)`
 * constructor are JNI contract.
 */
@Keep
class TPQMoveRejectedException(
    val reason: String,
    val pool: String?,
    message: String
) : RuntimeException(message) {
    companion object {
        /**
         * The move is not available: a Quantum Safe condition does not hold, NU8 is not active at the target height,
         * the account's post-quantum receiver is not provisioned, or the account has no Ironwood receiver for change.
         */
        const val NOT_ACTIVE = "not_active"

        /** What the move draws does not cover its fee and a post-quantum payment above the dust threshold. */
        const val BELOW_FEE = "below_fee"

        /** The move asks [pool] for more than the wallet can spend from it. */
        const val EXCEEDS_SPENDABLE = "exceeds_spendable"

        /** [pool] cannot be drawn from with the requested amount. */
        const val INVALID_SOURCE = "invalid_source"

        /** The selection cannot be spent in one transaction; the message says why. */
        const val MIXED_INPUTS = "mixed_inputs"

        /** The wallet has not scanned enough of the chain. */
        const val SYNC_REQUIRED = "sync_required"

        /**
         * The move's transaction would not fit in a block, or from NU7 exceeds a ZIP 218 shielded action limit; the
         * message says by how much.
         */
        const val TOO_LARGE = "too_large"
    }
}
