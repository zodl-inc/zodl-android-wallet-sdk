package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.BlockSpacing
import cash.z.ecc.android.sdk.model.ZcashNetwork

/**
 * What a migration may start at the wallet's next height, relative to the NU7 activation. A migration
 * transaction is built for the consensus branch of the height it was planned at, and no block
 * accepts one built for the branch before NU7 once NU7 is active. Only new scheduled work waits:
 * there is no cutoff window, and valid committed transactions keep being proved and broadcast.
 */
internal sealed interface MigrationGatePhase {
    /** No restriction: NU7 is active, unknown for the network, or the gate is bypassed. */
    data object Open : MigrationGatePhase

    /** New scheduled work waits for NU7. The immediate (single transaction) lane stays available. */
    data class PausedUntil(
        val activation: BlockHeight
    ) : MigrationGatePhase
}

/**
 * The gate phase for a transaction that would be mined at [nextHeight], the height after the
 * wallet's chain tip.
 */
internal fun migrationGatePhase(
    network: ZcashNetwork,
    nextHeight: BlockHeight,
    bypass: Boolean
): MigrationGatePhase {
    val activation = BlockSpacing.nu7ActivationHeight(network)
    return when {
        activation == null || bypass || nextHeight.value >= activation.value -> {
            MigrationGatePhase.Open
        }

        else -> {
            MigrationGatePhase.PausedUntil(activation)
        }
    }
}

/** Why a transaction must not be submitted, by the code the Rust layer's submission check gives it. */
internal enum class SubmissionRefusal(
    val code: Int
) {
    WRONG_BRANCH(1),
    EXPIRED(2);

    companion object {
        /** The refusal the Rust layer's [code] stands for, or null for any other code (`0` submittable). */
        fun fromCode(code: Int?): SubmissionRefusal? = entries.firstOrNull { it.code == code }
    }
}

/**
 * The Rust layer's verdict on a raw transaction at the next height, as [transactionSubmittability] gives it: a code
 * [SubmissionRefusal.fromCode] decodes, or null when it cannot be judged. Production callers bind
 * [transactionSubmittability] to their network; a plain JVM unit test, which has no native library, substitutes a
 * stand-in.
 */
internal typealias SubmittabilityCheck = (rawTx: ByteArray, nextHeight: BlockHeight) -> Int?

/**
 * Whether a raw transaction can still be mined at [nextHeight]: it was built for the consensus
 * era of that height and has not expired by then. Both are judged by [submittability], in production the
 * Rust layer, which reads the transaction with librustzcash. A zero expiry height means the transaction
 * does not expire. A transaction the check cannot judge does not refuse, so one it cannot read is never
 * blocked by it.
 */
internal fun checkSubmittable(
    rawTx: ByteArray,
    nextHeight: BlockHeight,
    submittability: SubmittabilityCheck,
): SubmissionRefusal? = SubmissionRefusal.fromCode(submittability(rawTx, nextHeight))
