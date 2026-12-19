package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.ext.ConsensusBranchId
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.BlockSpacing
import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlin.test.Test
import kotlin.test.assertNull

class MigrationConsensusEraTest {
    private val nu7 = BlockSpacing.nu7ActivationHeight(ZcashNetwork.Mainnet)!!.value
    private val custom = ZcashNetwork(42, "darkside", BlockHeight(1), BlockHeight(2))

    @Test
    fun without_the_native_library_the_branch_lookup_reads_nothing() {
        assertNull(consensusBranchIdForHeight(ZcashNetwork.Testnet, BlockHeight.new(TESTNET_NU8_HEIGHT)))
    }

    @Test
    fun a_custom_network_has_no_branch_lookup() {
        assertNull(consensusBranchIdForHeight(custom, BlockHeight.new(nu7)))
    }

    @Test
    fun without_the_native_library_the_submission_check_never_refuses() {
        val tx = fakeRawTransaction(ConsensusBranchId.NU7.id, expiry = 1L)
        val next = BlockHeight.new(TESTNET_NU8_HEIGHT)
        assertNull(transactionSubmittability(ZcashNetwork.Testnet, tx, next))
        assertNull(
            checkSubmittable(tx, next) { rawTx, height ->
                transactionSubmittability(ZcashNetwork.Testnet, rawTx, height)
            }
        )
    }

    @Test
    fun a_custom_network_skips_the_submission_check() {
        val tx = fakeRawTransaction(ConsensusBranchId.NU7.id)
        assertNull(transactionSubmittability(custom, tx, BlockHeight.new(nu7)))
    }
}
