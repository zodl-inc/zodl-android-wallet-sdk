package cash.z.ecc.android.sdk.internal.ext

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.jni.PqMoveRejectedException
import cash.z.ecc.android.sdk.model.TransactionPool
import kotlinx.coroutines.CancellationException

/**
 * What a failure of the backend's `proposePqMove` or `getPqMoveFee` throws from `proposePqMigration` and
 * `getPqMoveFee`: cancellation as it is, a [PqMoveRejectedException] as the typed exception of its reason, and
 * everything else as [TransactionEncoderException.ProposalFromParametersException]. Shared by `SdkSynchronizer` and
 * `SlipstreamSynchronizer`.
 */
internal fun Throwable.toPqMoveException(): Throwable =
    when (this) {
        is CancellationException -> {
            this
        }

        is PqMoveRejectedException -> {
            pqMoveRejection() ?: TransactionEncoderException.ProposalFromParametersException(this)
        }

        else -> {
            TransactionEncoderException.ProposalFromParametersException(this)
        }
    }

/**
 * The typed exception of the reason of this rejection, or `null` for a reason this SDK does not know or a
 * pool-specific reason without a known pool.
 */
private fun PqMoveRejectedException.pqMoveRejection(): TransactionEncoderException? {
    val pool = TransactionPool.entries.find { it.name == this.pool }
    return when (reason) {
        PqMoveRejectedException.NOT_ACTIVE -> {
            TransactionEncoderException.PqMigrationNotActiveException
        }

        PqMoveRejectedException.BELOW_FEE -> {
            TransactionEncoderException.PqMigrationAmountBelowFeeException
        }

        PqMoveRejectedException.SYNC_REQUIRED -> {
            TransactionEncoderException.ProposalSyncRequiredException(this)
        }

        PqMoveRejectedException.MIXED_INPUTS -> {
            TransactionEncoderException.PqMigrationMixedInputsUnsupportedException(message.orEmpty())
        }

        PqMoveRejectedException.TOO_LARGE -> {
            TransactionEncoderException.ProposalTooLargeException(this)
        }

        PqMoveRejectedException.EXCEEDS_SPENDABLE -> {
            pool?.let { TransactionEncoderException.PqMigrationAmountExceedsSpendableException(it) }
        }

        PqMoveRejectedException.INVALID_SOURCE -> {
            pool?.let { TransactionEncoderException.PqMigrationInvalidSourceException(it) }
        }

        else -> {
            null
        }
    }
}
