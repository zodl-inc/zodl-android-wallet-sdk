package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.ZcashNetwork

/**
 * The height at which a transaction built now is expected to be mined: the block after
 * [networkHeight], the chain tip the wallet reports. When the chain tip is not known, this is the
 * Sapling activation height of [network]: the ZIP 317 fees are the highest there (the fees before
 * ZIP 2009), so a fee priced at it is never lower than the fee the transaction can cost.
 */
internal fun nextBlockTargetHeight(
    networkHeight: BlockHeight?,
    network: ZcashNetwork
): BlockHeight = networkHeight?.plus(1) ?: network.saplingActivationHeight
