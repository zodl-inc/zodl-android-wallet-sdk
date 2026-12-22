package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.BlockSpacing
import cash.z.ecc.android.sdk.model.ZcashNetwork

private const val MAINNET_NU8_HEIGHT = 3_685_000L
private const val TESTNET_NU8_HEIGHT = 4_726_000L

/**
 * The activation heights of the network upgrades that gate a migration, in ascending order: NU7 and NU8. A migration
 * transaction is built for the consensus branch of the height it was planned at, and no block accepts one built for
 * the branch before a gated upgrade once that upgrade is active. Empty for a network with no known heights.
 */
internal fun gatedUpgradeActivationHeights(network: ZcashNetwork): List<BlockHeight> {
    val nu7 = BlockSpacing.nu7ActivationHeight(network) ?: return emptyList()
    val nu8 =
        when (network.id) {
            ZcashNetwork.ID_MAINNET -> BlockHeight(MAINNET_NU8_HEIGHT)
            ZcashNetwork.ID_TESTNET -> BlockHeight(TESTNET_NU8_HEIGHT)
            else -> null
        }
    return listOfNotNull(nu7, nu8)
}

/**
 * What a migration may start at the wallet's next height, relative to the gated upgrades (NU7 and NU8). Only new
 * scheduled work waits, until the next gated upgrade has activated: there is no cutoff window, and valid committed
 * transactions keep being proved and broadcast.
 */
internal sealed interface MigrationGatePhase {
    /** No restriction: every gated upgrade is active, none is known for the network, or the gate is bypassed. */
    data object Open : MigrationGatePhase

    /** New scheduled work waits for the next gated upgrade. The immediate (single transaction) lane stays available. */
    data class PausedUntil(
        val activation: BlockHeight
    ) : MigrationGatePhase
}

/**
 * The gate phase for a transaction that would be mined at [nextHeight], the height after the
 * wallet's chain tip: paused until the first gated upgrade that is still ahead of it.
 */
internal fun migrationGatePhase(
    network: ZcashNetwork,
    nextHeight: BlockHeight,
    bypass: Boolean
): MigrationGatePhase {
    val upcoming = gatedUpgradeActivationHeights(network).firstOrNull { nextHeight.value < it.value }
    return if (bypass || upcoming == null) MigrationGatePhase.Open else MigrationGatePhase.PausedUntil(upcoming)
}

/** Why a transaction must not be submitted. */
internal enum class SubmissionRefusal {
    WRONG_BRANCH,
    EXPIRED
}

/**
 * Whether a raw transaction can still be mined at [nextHeight]: it was built for the consensus
 * era of that height and has not expired by then. Both are read from the transaction's fixed prefix;
 * the era of [nextHeight] comes from [branchIdForHeight] (see [isBuiltForOtherConsensusEra]).
 * An unreadable transaction does not refuse, so one this check cannot judge is never blocked by it. A
 * zero expiry height means the transaction does not expire.
 */
internal fun checkSubmittable(
    rawTx: ByteArray,
    network: ZcashNetwork,
    nextHeight: BlockHeight,
    branchIdForHeight: (BlockHeight) -> Long? = { consensusBranchIdForHeight(network, it) },
): SubmissionRefusal? {
    val expiryHeight = rawTransactionExpiryHeight(rawTx)
    return when {
        isBuiltForOtherConsensusEra(rawTx, network, nextHeight, branchIdForHeight) -> {
            SubmissionRefusal.WRONG_BRANCH
        }

        expiryHeight != null && expiryHeight != 0L && expiryHeight < nextHeight.value -> {
            SubmissionRefusal.EXPIRED
        }

        else -> {
            null
        }
    }
}
