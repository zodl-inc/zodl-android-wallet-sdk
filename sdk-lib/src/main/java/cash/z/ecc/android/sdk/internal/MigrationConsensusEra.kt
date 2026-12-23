package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.internal.jni.RustBackend
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.ZcashNetwork

/**
 * The consensus branch ID of the block at [height] on [network], by the consensus rules of the Rust layer, or null
 * when it cannot be read: the network is a custom one (for example darkside) the Rust layer does not know, the native
 * library is not loaded yet, or the call fails.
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
 * Whether the serialized transaction [rawTx] can still be mined in the block at [nextHeight] on [network], as the
 * Rust layer reads and judges it ([RustBackend.checkTransactionSubmittable]): its code, `0` submittable, `1` built for
 * another consensus branch, `2` expired (see [SubmissionRefusal.fromCode]). The Rust layer parses the transaction
 * with librustzcash, so the branch ID and the expiry height are read where the transaction's own version puts them.
 *
 * Null when it cannot be judged: the network is a custom one (for example darkside) the Rust layer does not know, the
 * native library is not loaded yet, the call fails, or the Rust layer cannot read the bytes as a transaction. Each of
 * those skips the check, so a transaction it cannot judge is never refused. A custom network returns null without a
 * log and without calling the Rust layer; the native library not being loaded and a failed call are logged as errors.
 */
@Suppress("TooGenericExceptionCaught")
internal fun transactionSubmittability(
    network: ZcashNetwork,
    rawTx: ByteArray,
    nextHeight: BlockHeight
): Int? =
    if (!network.isMainnet() && !network.isTestnet()) {
        null
    } else if (RustBackend.isLoaded) {
        try {
            RustBackend
                .checkTransactionSubmittable(rawTx, nextHeight.value, network.id)
                .takeIf { it >= 0 }
        } catch (e: Exception) {
            Twig.error(e) { "Skipping the submission check: could not judge the transaction at $nextHeight" }
            null
        }
    } else {
        Twig.error { "Skipping the submission check at $nextHeight: the native library is not loaded" }
        null
    }
