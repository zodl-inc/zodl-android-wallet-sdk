package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.ext.ConsensusBranchId
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.BlockSpacing
import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MigrationConsensusEraTest {
    private val nu7 = BlockSpacing.nu7ActivationHeight(ZcashNetwork.Mainnet)!!.value

    private fun rawTx(
        branchId: Long,
        header: Long = 0x8000_0005L,
    ): ByteArray {
        fun le(value: Long) = ByteArray(4) { i -> ((value shr (8 * i)) and 0xFF).toByte() }
        return le(header) + le(0x26A7_270AL) + le(branchId) + ByteArray(16)
    }

    @Test
    fun parses_branch_id_little_endian() {
        assertEquals(ConsensusBranchId.NU7.id, rawTransactionBranchId(rawTx(ConsensusBranchId.NU7.id)))
        assertEquals(ConsensusBranchId.NU6_3.id, rawTransactionBranchId(rawTx(ConsensusBranchId.NU6_3.id)))
    }

    @Test
    fun unreadable_transactions_have_no_branch_id() {
        assertNull(rawTransactionBranchId(ByteArray(11)))
        assertNull(rawTransactionBranchId(rawTx(ConsensusBranchId.NU7.id, header = 0x0000_0004L)))
    }

    @Test
    fun a_v4_transaction_has_no_branch_id_in_its_prefix() {
        assertNull(rawTransactionBranchId(rawTx(ConsensusBranchId.NU7.id, header = 0x8000_0004L)))
    }

    @Test
    fun a_v6_transaction_has_its_branch_id_in_the_same_place() {
        assertEquals(
            ConsensusBranchId.NU7.id,
            rawTransactionBranchId(rawTx(ConsensusBranchId.NU7.id, header = 0x8000_0006L))
        )
    }

    private fun isOtherEra(
        tx: ByteArray,
        network: ZcashNetwork,
        target: Long
    ) = isBuiltForOtherConsensusEra(tx, BlockHeight.new(target), consensusBranchIdTable(network))

    @Test
    fun pre_nu7_transaction_is_stale_from_the_activation_height() {
        val tx = rawTx(ConsensusBranchId.NU6_3.id)
        assertFalse(isOtherEra(tx, ZcashNetwork.Mainnet, nu7 - 1))
        assertTrue(isOtherEra(tx, ZcashNetwork.Mainnet, nu7))
        assertTrue(isOtherEra(tx, ZcashNetwork.Mainnet, nu7 + 1_000))
    }

    @Test
    fun nu7_transaction_is_fine_from_the_activation_height_only() {
        val tx = rawTx(ConsensusBranchId.NU7.id)
        assertTrue(isOtherEra(tx, ZcashNetwork.Mainnet, nu7 - 1))
        assertFalse(isOtherEra(tx, ZcashNetwork.Mainnet, nu7))
    }

    @Test
    fun mainnet_nu7_transaction_is_fine_until_nu8_and_a_nu8_one_from_it() {
        val nu7Tx = rawTx(ConsensusBranchId.NU7.id)
        val nu8Tx = rawTx(ConsensusBranchId.NU8.id)
        assertFalse(isOtherEra(nu7Tx, ZcashNetwork.Mainnet, MAINNET_NU8_HEIGHT - 1))
        assertTrue(isOtherEra(nu7Tx, ZcashNetwork.Mainnet, MAINNET_NU8_HEIGHT))
        assertTrue(isOtherEra(nu8Tx, ZcashNetwork.Mainnet, MAINNET_NU8_HEIGHT - 1))
        assertFalse(isOtherEra(nu8Tx, ZcashNetwork.Mainnet, MAINNET_NU8_HEIGHT))
    }

    @Test
    fun testnet_nu7_transaction_is_fine_between_nu7_and_nu8() {
        val tx = rawTx(ConsensusBranchId.NU7.id)
        assertFalse(isOtherEra(tx, ZcashNetwork.Testnet, TESTNET_NU7_HEIGHT))
        assertFalse(isOtherEra(tx, ZcashNetwork.Testnet, TESTNET_NU8_HEIGHT - 1))
    }

    @Test
    fun testnet_nu8_transaction_is_fine_from_the_nu8_activation_height() {
        val tx = rawTx(ConsensusBranchId.NU8.id)
        assertFalse(isOtherEra(tx, ZcashNetwork.Testnet, TESTNET_NU8_HEIGHT))
        assertFalse(isOtherEra(tx, ZcashNetwork.Testnet, 4_726_494L))
    }

    @Test
    fun testnet_nu7_transaction_is_stale_from_the_nu8_activation_height() {
        val tx = rawTx(ConsensusBranchId.NU7.id)
        assertTrue(isOtherEra(tx, ZcashNetwork.Testnet, TESTNET_NU8_HEIGHT))
        assertTrue(isOtherEra(tx, ZcashNetwork.Testnet, 4_726_494L))
    }

    @Test
    fun testnet_nu8_transaction_is_stale_before_the_nu8_activation_height() {
        val tx = rawTx(ConsensusBranchId.NU8.id)
        assertTrue(isOtherEra(tx, ZcashNetwork.Testnet, TESTNET_NU8_HEIGHT - 1))
        assertTrue(isOtherEra(tx, ZcashNetwork.Testnet, TESTNET_NU7_HEIGHT))
    }

    @Test
    fun unreadable_transaction_never_blocks() {
        assertFalse(isOtherEra(ByteArray(3), ZcashNetwork.Mainnet, nu7 + 1))
        assertFalse(isOtherEra(ByteArray(3), ZcashNetwork.Testnet, TESTNET_NU8_HEIGHT))
    }

    @Test
    fun an_unreadable_target_branch_never_blocks() {
        val tx = rawTx(ConsensusBranchId.NU6_3.id)
        assertFalse(isBuiltForOtherConsensusEra(tx, BlockHeight.new(nu7)) { null })
    }

    @Test
    fun without_the_native_library_the_default_lookup_never_blocks() {
        assertNull(consensusBranchIdForHeight(ZcashNetwork.Testnet, BlockHeight.new(TESTNET_NU8_HEIGHT)))
        assertFalse(
            isBuiltForOtherConsensusEra(
                rawTx(ConsensusBranchId.NU7.id),
                BlockHeight.new(TESTNET_NU8_HEIGHT)
            ) { consensusBranchIdForHeight(ZcashNetwork.Testnet, it) }
        )
    }

    @Test
    fun a_custom_network_has_no_branch_lookup() {
        val custom = ZcashNetwork(42, "darkside", BlockHeight(1), BlockHeight(2))
        assertNull(consensusBranchIdForHeight(custom, BlockHeight.new(nu7)))
    }
}
