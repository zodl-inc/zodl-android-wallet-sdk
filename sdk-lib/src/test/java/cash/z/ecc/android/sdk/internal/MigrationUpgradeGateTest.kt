package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.ext.ConsensusBranchId
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.BlockSpacing
import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class MigrationUpgradeGateTest {
    private val activation = BlockSpacing.nu7ActivationHeight(ZcashNetwork.Mainnet)!!
    private val nu7 = activation.value
    private val mainnetCheck = fakeSubmittability(ZcashNetwork.Mainnet)
    private val testnetCheck = fakeSubmittability(ZcashNetwork.Testnet)

    private fun phase(
        next: Long,
        bypass: Boolean = false,
        network: ZcashNetwork = ZcashNetwork.Mainnet
    ) = migrationGatePhase(network, BlockHeight.new(next), bypass)

    @Test
    fun pauses_until_activation_with_no_cutoff_window() {
        assertEquals(MigrationGatePhase.PausedUntil(activation), phase(nu7 - 1_000))
        assertEquals(MigrationGatePhase.PausedUntil(activation), phase(nu7 - 48))
        assertEquals(MigrationGatePhase.PausedUntil(activation), phase(nu7 - 1))
    }

    @Test
    fun opens_at_activation() {
        assertEquals(MigrationGatePhase.Open, phase(nu7))
        assertEquals(MigrationGatePhase.Open, phase(nu7 + 1_000_000))
    }

    @Test
    fun bypass_opens_the_gate() {
        assertEquals(MigrationGatePhase.Open, phase(nu7 - 1_000, bypass = true))
        assertEquals(MigrationGatePhase.Open, phase(nu7 - 1, bypass = true))
    }

    @Test
    fun uses_the_networks_own_activation_height() {
        val testnetNu7 = BlockSpacing.nu7ActivationHeight(ZcashNetwork.Testnet)!!
        assertEquals(MigrationGatePhase.Open, phase(testnetNu7.value, network = ZcashNetwork.Testnet))
        assertEquals(
            MigrationGatePhase.PausedUntil(testnetNu7),
            phase(testnetNu7.value - 1, network = ZcashNetwork.Testnet)
        )
    }

    @Test
    fun maps_the_rust_codes_to_refusals() {
        val tx = fakeRawTransaction(ConsensusBranchId.NU7.id)
        val next = BlockHeight.new(nu7)
        assertNull(checkSubmittable(tx, next) { _, _ -> 0 })
        assertEquals(SubmissionRefusal.WRONG_BRANCH, checkSubmittable(tx, next) { _, _ -> 1 })
        assertEquals(SubmissionRefusal.EXPIRED, checkSubmittable(tx, next) { _, _ -> 2 })
    }

    @Test
    fun a_transaction_the_check_cannot_judge_is_never_refused() {
        val tx = fakeRawTransaction(ConsensusBranchId.NU7.id)
        val next = BlockHeight.new(nu7)
        assertNull(checkSubmittable(tx, next) { _, _ -> null })
        assertNull(checkSubmittable(tx, next) { _, _ -> -1 })
        assertNull(checkSubmittable(ByteArray(3), next, mainnetCheck))
    }

    @Test
    fun hands_the_raw_transaction_and_the_next_height_to_the_check() {
        val tx = fakeRawTransaction(ConsensusBranchId.NU6_3.id, expiry = nu7 + 100)
        var seen: Pair<ByteArray, BlockHeight>? = null
        checkSubmittable(tx, BlockHeight.new(nu7 - 2)) { rawTx, next ->
            seen = rawTx to next
            0
        }
        assertSame(tx, seen?.first)
        assertEquals(BlockHeight.new(nu7 - 2), seen?.second)
    }

    @Test
    fun refuses_what_the_check_judges_unminable_at_the_next_height() {
        val tx = fakeRawTransaction(ConsensusBranchId.NU6_3.id, expiry = nu7 + 100)
        assertNull(checkSubmittable(tx, BlockHeight.new(nu7 - 2), mainnetCheck))
        assertEquals(SubmissionRefusal.WRONG_BRANCH, checkSubmittable(tx, BlockHeight.new(nu7), mainnetCheck))
        val expired = fakeRawTransaction(ConsensusBranchId.NU6_3.id, expiry = nu7 - 101)
        assertEquals(SubmissionRefusal.EXPIRED, checkSubmittable(expired, BlockHeight.new(nu7 - 100), mainnetCheck))
        val next = BlockHeight.new(TESTNET_NU8_HEIGHT + 495)
        assertNull(checkSubmittable(fakeRawTransaction(ConsensusBranchId.NU8.id, next.value + 40), next, testnetCheck))
    }
}
