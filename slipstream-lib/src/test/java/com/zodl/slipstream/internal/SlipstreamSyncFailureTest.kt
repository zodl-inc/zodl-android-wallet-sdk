package com.zodl.slipstream.internal

import co.electriccoin.lightwallet.client.ExperimentalPostQuantumOhttp
import co.electriccoin.lightwallet.client.model.OhttpEnvelopeV2State
import com.zodl.slipstream.SlipstreamOhttpEnvelopeStateException
import com.zodl.slipstream.SlipstreamSyncException
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/**
 * [syncFailure]: the typed [SlipstreamOhttpEnvelopeStateException] exactly for a failing version 2 anti-rollback
 * state of the failing network (unreadable, of the other network, a failing storage), the generic
 * [SlipstreamSyncException] for every other state and when the state cannot be read.
 */
@OptIn(ExperimentalPostQuantumOhttp::class)
class SlipstreamSyncFailureTest {
    @Test
    fun an_unreadable_or_failing_state_is_typed() {
        for (state in FAILING) {
            for (isTestnet in listOf(true, false)) {
                val failure = syncFailure(CHAIN_TIP, isTestnet) { state }
                assertIs<SlipstreamOhttpEnvelopeStateException>(failure)
                assertEquals(state, failure.state)
                assertEquals(isTestnet, failure.isTestnet)
                assertEquals(CHAIN_TIP, failure.chainTip)
            }
        }
    }

    @Test
    fun every_other_state_is_the_generic_failure() {
        for (state in OhttpEnvelopeV2State.entries - FAILING) {
            val failure = syncFailure(CHAIN_TIP, isTestnet = false) { state }
            assertFalse(failure is SlipstreamOhttpEnvelopeStateException, "$state")
            assertEquals(CHAIN_TIP, failure.chainTip)
        }
    }

    @Test
    fun the_state_of_the_failing_network_is_read() {
        val asked = mutableListOf<Boolean>()
        syncFailure(CHAIN_TIP, isTestnet = true) {
            asked += it
            OhttpEnvelopeV2State.READY
        }
        assertEquals(listOf(true), asked)
    }

    @Test
    fun a_state_that_cannot_be_read_is_the_generic_failure() {
        val failures: List<(Boolean) -> OhttpEnvelopeV2State> =
            listOf({ error("native failure") }, { throw UnsatisfiedLinkError("no entry point") })
        for (read in failures) {
            val failure = syncFailure(CHAIN_TIP, isTestnet = false, read)
            assertIs<SlipstreamSyncException>(failure)
            assertFalse(failure is SlipstreamOhttpEnvelopeStateException)
        }
    }

    private companion object {
        const val CHAIN_TIP = 3_000_000L

        /** The failing states, as the iOS twin's `isFailing`. */
        val FAILING =
            setOf(
                OhttpEnvelopeV2State.UNREADABLE,
                OhttpEnvelopeV2State.OTHER_NETWORK,
                OhttpEnvelopeV2State.STORAGE_FAILED
            )
    }
}
