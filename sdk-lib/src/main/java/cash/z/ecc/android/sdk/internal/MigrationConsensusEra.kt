package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.internal.jni.RustBackend
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.ZcashNetwork

private const val RAW_TX_HEADER_BYTES = 4
private const val RAW_TX_VERSION_GROUP_BYTES = 4
private const val RAW_TX_BRANCH_ID_BYTES = 4
private const val RAW_TX_BRANCH_ID_OFFSET = RAW_TX_HEADER_BYTES + RAW_TX_VERSION_GROUP_BYTES
private const val RAW_TX_PREFIX_BYTES = RAW_TX_BRANCH_ID_OFFSET + RAW_TX_BRANCH_ID_BYTES
private const val RAW_TX_LOCK_TIME_BYTES = 4
private const val RAW_TX_EXPIRY_OFFSET = RAW_TX_PREFIX_BYTES + RAW_TX_LOCK_TIME_BYTES
private const val RAW_TX_EXPIRY_END = RAW_TX_EXPIRY_OFFSET + 4
private const val OVERWINTERED_FLAG = 0x8000_0000L
private const val VERSION_MASK = 0x7FFF_FFFFL
private const val FIRST_VERSION_WITH_BRANCH_ID_IN_PREFIX = 5L
private const val BYTE_MASK = 0xFFL
private const val BITS_PER_BYTE = 8

/**
 * The consensus branch ID a serialized v5+ transaction was built for, or null when [rawTx] is too
 * short or is not a v5 or later transaction. The header, version group ID and branch ID are the
 * first twelve bytes (ZIP 225, ZIP 230), all little-endian. In an earlier version those bytes are
 * something else (a v4 transaction has its inputs there), so they are not read as a branch ID.
 */
internal fun rawTransactionBranchId(rawTx: ByteArray): Long? {
    val header = if (rawTx.size >= RAW_TX_PREFIX_BYTES) littleEndianUInt(rawTx, 0) else 0L
    val isV5OrLater =
        header and OVERWINTERED_FLAG != 0L && (header and VERSION_MASK) >= FIRST_VERSION_WITH_BRANCH_ID_IN_PREFIX
    return if (isV5OrLater) littleEndianUInt(rawTx, RAW_TX_BRANCH_ID_OFFSET) else null
}

/**
 * The expiry height of a serialized v5+ transaction (zero means it does not expire), or null when
 * [rawTx] is too short or is not a v5 or later transaction. It follows the branch ID and
 * the lock time in the fixed prefix (ZIP 225).
 */
internal fun rawTransactionExpiryHeight(rawTx: ByteArray): Long? {
    val isReadable = rawTransactionBranchId(rawTx) != null && rawTx.size >= RAW_TX_EXPIRY_END
    return if (isReadable) littleEndianUInt(rawTx, RAW_TX_EXPIRY_OFFSET) else null
}

private fun littleEndianUInt(
    bytes: ByteArray,
    offset: Int
): Long =
    (0 until RAW_TX_BRANCH_ID_BYTES).fold(0L) { acc, i ->
        acc or ((bytes[offset + i].toLong() and BYTE_MASK) shl (BITS_PER_BYTE * i))
    }

/**
 * The consensus branch ID of the block at [height] on [network], by the consensus rules of the Rust layer, or null
 * when it cannot be read: the network is a custom one (for example darkside) the Rust layer does not know, the native
 * library is not loaded yet, or the call fails. Each of those skips the branch check of [isBuiltForOtherConsensusEra].
 * A custom network is expected to have no branch table, so it returns null without a log and without calling the
 * Rust layer; the other two are logged as errors.
 */
@Suppress("TooGenericExceptionCaught")
internal fun consensusBranchIdForHeight(
    network: ZcashNetwork,
    height: BlockHeight
): Long? =
    if (!network.isMainnet() && !network.isTestnet()) {
        null
    } else if (RustBackend.isLoaded) {
        try {
            RustBackend.consensusBranchIdForHeight(height.value, network.id)
        } catch (e: Exception) {
            Twig.error(e) { "Skipping the consensus branch check: could not read the branch at $height" }
            null
        }
    } else {
        Twig.error { "Skipping the consensus branch check at $height: the native library is not loaded" }
        null
    }

/**
 * Whether a transaction was built for another consensus era than the block at [targetHeight]: its consensus branch
 * ID differs from the one the consensus rules give for [targetHeight] ([branchIdForHeight], in production the Rust
 * layer's [consensusBranchIdForHeight]). Every network upgrade changes the branch ID, so a transaction
 * built on one side of an activation height is invalid on the other, and it stays invalid whatever its expiry height
 * says. A migration schedule is signed up front, so one that is still running when an upgrade activates contains such
 * transactions, and a send signed just before an activation and submitted just after it is one too. Submitting one
 * only reveals it to the network without any chance of it being mined.
 *
 * Every upgrade the consensus rules know is checked (NU7, and NU8 where it has an activation height). It returns
 * false when the transaction's branch ID or the target height's branch ID cannot be read, so a transaction this check
 * cannot judge never blocks a send.
 */
internal fun isBuiltForOtherConsensusEra(
    rawTx: ByteArray,
    targetHeight: BlockHeight,
    branchIdForHeight: (BlockHeight) -> Long?,
): Boolean {
    val branchId = rawTransactionBranchId(rawTx)
    val targetBranchId = branchId?.let { branchIdForHeight(targetHeight) }
    return targetBranchId != null && branchId != targetBranchId
}
