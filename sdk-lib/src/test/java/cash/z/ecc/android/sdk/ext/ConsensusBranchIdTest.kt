package cash.z.ecc.android.sdk.ext

import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConsensusBranchIdTest {
    // Branch ids as defined by `zcash_protocol::consensus::BranchId`.
    @Test
    fun post_canopy_branch_ids_resolve() {
        assertEquals(ConsensusBranchId.NU5, ConsensusBranchId.fromId(0xc2d6_d0b4))
        assertEquals(ConsensusBranchId.NU6, ConsensusBranchId.fromId(0xc8e7_1055))
        assertEquals(ConsensusBranchId.NU6_1, ConsensusBranchId.fromId(0x4dec_4df0))
        assertEquals(ConsensusBranchId.NU6_2, ConsensusBranchId.fromId(0x5437_f330))
        assertEquals(ConsensusBranchId.NU6_3, ConsensusBranchId.fromId(0x37a5_165b))
        assertEquals(ConsensusBranchId.NU7, ConsensusBranchId.fromId(0x7719_0ad9))
        assertEquals(ConsensusBranchId.NU8, ConsensusBranchId.fromId(0x42e1_3092))
    }

    @Test
    fun nu8_resolves_from_hex_and_name_and_sorts_after_nu7() {
        assertEquals(ConsensusBranchId.NU8, ConsensusBranchId.fromHex("42E13092"))
        assertEquals(ConsensusBranchId.NU8, ConsensusBranchId.fromName("nu8"))
        assertEquals("NU8", ConsensusBranchId.NU8.toString())
        assertEquals(ZcashNetwork.NU8_CONSENSUS_BRANCH_ID.toLong(), ConsensusBranchId.NU8.id)
        assertTrue(ConsensusBranchId.NU8.ordinal > ConsensusBranchId.NU7.ordinal)
    }

    @Test
    fun nu7_resolves_from_hex_and_name() {
        assertEquals(ConsensusBranchId.NU7, ConsensusBranchId.fromHex("77190AD9"))
        assertEquals(ConsensusBranchId.NU7, ConsensusBranchId.fromHex("0x7719_0ad9"))
        assertEquals(ConsensusBranchId.NU7, ConsensusBranchId.fromName("nu7"))
        assertEquals("NU7", ConsensusBranchId.NU7.toString())
    }

    @Test
    fun hex_ids_match_numeric_ids() {
        ConsensusBranchId.entries.filter { it != ConsensusBranchId.SPROUT }.forEach {
            assertEquals(it.id, it.hexId.toLong(16), "hexId mismatch for ${it.displayName}")
        }
    }

    @Test
    fun unknown_id_is_null() {
        assertNull(ConsensusBranchId.fromId(0x1234_5678))
    }
}
