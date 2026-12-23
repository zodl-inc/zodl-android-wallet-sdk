package cash.z.ecc.android.sdk.internal.ext

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.jni.TPQMoveRejectedException
import cash.z.ecc.android.sdk.model.TransactionPool
import kotlinx.coroutines.CancellationException

/**
 * What a failure of the backend's `proposeTPQMove` or `getTPQMoveFee` throws from `proposeTPQMigration` and
 * `getTPQMoveFee`: cancellation as it is, a [TPQMoveRejectedException] as the typed exception of its reason, and
 * everything else as [TransactionEncoderException.ProposalFromParametersException]. Shared by `SdkSynchronizer` and
 * `SlipstreamSynchronizer`.
 */
internal fun Throwable.toTPQMoveException(): Throwable =
    when (this) {
        is CancellationException -> {
            this
        }

        is TPQMoveRejectedException -> {
            tpqMoveRejection() ?: TransactionEncoderException.ProposalFromParametersException(this)
        }

        else -> {
            TransactionEncoderException.ProposalFromParametersException(this)
        }
    }

/**
 * The typed exception of the reason of this rejection, or `null` for a reason this SDK does not know or a
 * pool-specific reason without a known pool.
 */
private fun TPQMoveRejectedException.tpqMoveRejection(): TransactionEncoderException? {
    val pool = TransactionPool.entries.find { it.name == this.pool }
    return when (reason) {
        TPQMoveRejectedException.NOT_ACTIVE -> {
            TransactionEncoderException.TPQMigrationNotActiveException
        }

        TPQMoveRejectedException.BELOW_FEE -> {
            TransactionEncoderException.TPQMigrationAmountBelowFeeException
        }

        TPQMoveRejectedException.SYNC_REQUIRED -> {
            TransactionEncoderException.ProposalSyncRequiredException(this)
        }

        TPQMoveRejectedException.MIXED_INPUTS -> {
            TransactionEncoderException.TPQMigrationMixedInputsUnsupportedException(message.orEmpty())
        }

        TPQMoveRejectedException.TOO_LARGE -> {
            TransactionEncoderException.ProposalTooLargeException(this)
        }

        TPQMoveRejectedException.EXCEEDS_SPENDABLE -> {
            pool?.let { TransactionEncoderException.TPQMigrationAmountExceedsSpendableException(it) }
        }

        TPQMoveRejectedException.INVALID_SOURCE -> {
            pool?.let { TransactionEncoderException.TPQMigrationInvalidSourceException(it) }
        }

        else -> {
            null
        }
    }
}
