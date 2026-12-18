package cash.z.ecc.android.sdk.internal.jni

import androidx.annotation.Keep

/**
 * Thrown from native code by `createProposedTransactions` when the transactions of a proposal cannot be built from
 * the wallet's seed for one of the fixed [reason]s; every other failure stays a plain [RuntimeException].
 *
 * Neither the message nor any field carries the seed, a key or an outpoint.
 *
 * Kept because only `throw_seed_spend_exception` in `lib.rs` constructs it: its name and `(String, String)`
 * constructor are JNI contract.
 */
@Keep
class SeedSpendException(
    val reason: String,
    message: String
) : RuntimeException(message) {
    companion object {
        /** The seed is not the one the account was derived from. */
        const val SEED_MISMATCH = "seed_mismatch"

        /** The account records no derivation from a seed (a view-only account), so no seed signs for it. */
        const val NO_SEED_DERIVATION = "no_seed_derivation"

        /**
         * A post-quantum coin of the proposal has no key the seed can sign it with: the wallet holds no spending data
         * for it, or its key is not one the seed derives.
         */
        const val TPQ_KEY_UNAVAILABLE = "pq_key_unavailable"

        /** The post-quantum signer failed while it signed the transaction. */
        const val TPQ_SIGNING_FAILED = "pq_signing_failed"
    }
}
