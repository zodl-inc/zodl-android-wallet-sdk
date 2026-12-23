package cash.z.ecc.android.sdk.internal.jni

import androidx.annotation.Keep

/**
 * Thrown across the JNI boundary when a proposal is rejected for a reason other than insufficient
 * funds (which is [ProposalInsufficientFundsException]). Thrown by `proposeTransfer`,
 * `proposeTransferFromUri`, `proposeShielding` and `proposeSendMaxTransfer`. The Orchard to
 * Ironwood migration proposals (`proposeOrchardToIronwoodMigration` and
 * `MigrationRustBackend.proposeImmediateSendMax`) throw it only as [TRANSACTION_TOO_LARGE].
 *
 * [reason] is one of the fixed categories reported by `lib.rs` ([TRANSACTION_TOO_LARGE],
 * [TRANSPARENT_MEMO], [UNSUPPORTED_ADDRESS], [INVALID_AMOUNT], [SYNC_REQUIRED]). Neither it nor the
 * message ever contains the recipient, the memo or the amount.
 *
 * Constructed from native code, which is why it must be kept: the class name and the `(String)`
 * constructor signature are part of the JNI contract with `throw_proposal_rejection` in `lib.rs`.
 */
@Keep
class ProposalRejectedException(
    val reason: String
) : RuntimeException("proposal rejected: $reason") {
    companion object {
        /**
         * The transaction would not fit in a block: it would spend too many notes, or, from NU7, exceed a ZIP 218
         * shielded action limit of a block.
         */
        const val TRANSACTION_TOO_LARGE = "transaction_too_large"

        /** A memo was given for a recipient that cannot receive one. */
        const val TRANSPARENT_MEMO = "transparent_memo"

        /** The recipient has no receiver the wallet is able to pay. */
        const val UNSUPPORTED_ADDRESS = "unsupported_address"

        /**
         * A payment is below the smallest amount its output may carry: below the post-quantum dust threshold for a
         * post-quantum output, or zero for a recipient paid only through a transparent output.
         */
        const val INVALID_AMOUNT = "invalid_amount"

        /** The wallet has not scanned enough of the chain to propose a transaction. */
        const val SYNC_REQUIRED = "sync_required"
    }
}
