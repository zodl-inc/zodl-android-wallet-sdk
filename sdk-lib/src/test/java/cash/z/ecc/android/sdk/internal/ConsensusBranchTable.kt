package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.ext.ConsensusBranchId
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.ZcashNetwork
import java.nio.ByteBuffer

/** The NU6.3 activation height on mainnet, as in `zcash_protocol::consensus` at librustzcash d067be10. */
internal const val MAINNET_NU6_3_HEIGHT = 3_428_143L

/** The NU7 activation height on mainnet, as in `zcash_protocol::consensus` at librustzcash d067be10. */
internal const val MAINNET_NU7_HEIGHT = 3_543_405L

/** The NU8 activation height on mainnet, as in `zcash_protocol::consensus` at librustzcash d067be10. */
internal const val MAINNET_NU8_HEIGHT = 3_685_000L

/** The NU6.3 activation height on testnet, as in `zcash_protocol::consensus` at librustzcash d067be10. */
internal const val TESTNET_NU6_3_HEIGHT = 4_134_000L

/** The NU7 activation height on testnet, as in `zcash_protocol::consensus` at librustzcash d067be10. */
internal const val TESTNET_NU7_HEIGHT = 4_465_026L

/** The NU8 activation height on testnet, as in `zcash_protocol::consensus` at librustzcash d067be10. */
internal const val TESTNET_NU8_HEIGHT = 4_726_000L

/**
 * Stands in for the Rust layer's consensus rules ([consensusBranchIdForHeight]) in JVM unit tests, which have no
 * native library: the consensus branch ID of [height] on [network], from NU6.3 on.
 * Null for a network the Rust layer does not know, as the real lookup would answer. A height before NU6.3 is
 * outside the table and fails the test rather than guess. The NU7 and NU8 heights above are the ones the Rust test
 * `consensus_lookup_tests::activation_heights_match_the_sdk_test_table` in backend-lib checks against
 * `zcash_protocol`, so a pin bump that moves them fails `cargo test` until this table follows. The JVM test
 * `BlockSpacingTest.nu7_heights_match_the_consensus_branch_table` in turn pins the NU7 heights of
 * [cash.z.ecc.android.sdk.model.BlockSpacing] to this table.
 */
internal fun consensusBranchIdTable(
    network: ZcashNetwork,
    height: BlockHeight
): Long? {
    val (nu63, nu7, nu8) =
        when (network.id) {
            ZcashNetwork.ID_MAINNET -> Triple(MAINNET_NU6_3_HEIGHT, MAINNET_NU7_HEIGHT, MAINNET_NU8_HEIGHT)
            ZcashNetwork.ID_TESTNET -> Triple(TESTNET_NU6_3_HEIGHT, TESTNET_NU7_HEIGHT, TESTNET_NU8_HEIGHT)
            else -> return null
        }
    check(height.value >= nu63) { "Height $height is before NU6.3, outside the test table" }
    return when {
        height.value >= nu8 -> ConsensusBranchId.NU8.id
        height.value >= nu7 -> ConsensusBranchId.NU7.id
        else -> ConsensusBranchId.NU6_3.id
    }
}

/** The size of a [fakeRawTransaction]: its branch ID and its expiry height, eight bytes each. */
private const val FAKE_RAW_TRANSACTION_BYTES = 2 * Long.SIZE_BYTES

/**
 * A stand-in for a serialized transaction in JVM unit tests, which have no native library to read a real one: it
 * carries only the [branchId] it was built for and its [expiry] height, for [fakeSubmittability] to read back. It is
 * not a transaction encoding; the real layouts are tested in backend-lib, against librustzcash.
 */
internal fun fakeRawTransaction(
    branchId: Long,
    expiry: Long = 0L
): ByteArray =
    ByteBuffer
        .allocate(FAKE_RAW_TRANSACTION_BYTES)
        .putLong(branchId)
        .putLong(expiry)
        .array()

/**
 * Stands in for the Rust layer's submission check ([transactionSubmittability]) in JVM unit tests: it judges a
 * [fakeRawTransaction] at the next height by [consensusBranchIdTable] for [network] and by its expiry height, and
 * gives the code the Rust layer would. Other bytes, like bytes the Rust layer cannot read, and a network the Rust
 * layer does not know are not judged.
 */
internal fun fakeSubmittability(network: ZcashNetwork): SubmittabilityCheck =
    { rawTx, nextHeight ->
        val nextBranchId = consensusBranchIdTable(network, nextHeight)
        if (rawTx.size != FAKE_RAW_TRANSACTION_BYTES || nextBranchId == null) {
            null
        } else {
            val buffer = ByteBuffer.wrap(rawTx)
            val branchId = buffer.getLong()
            val expiry = buffer.getLong()
            when {
                branchId != nextBranchId -> SubmissionRefusal.WRONG_BRANCH.code
                expiry != 0L && expiry < nextHeight.value -> SubmissionRefusal.EXPIRED.code
                else -> 0
            }
        }
    }
