package com.zodl.slipstream

import co.electriccoin.lightwallet.client.ExperimentalPostQuantumOhttp
import co.electriccoin.lightwallet.client.model.OhttpEnvelopeV2State

/**
 * Dispatched to [SlipstreamSynchronizer.onProcessorErrorHandler] when the engine snapshot reports
 * `state == 2` - an engine logic error or panic (transient network trouble is retried internally
 * and never surfaces this way, `FFI_JNI_CONTRACT.md` section 3.5). [chainTip] mirrors the iOS
 * `ZRUST0096` twin's semantics: it is the chain tip at failure, not an error code
 * (`KOTLIN_ROSETTA.md` section 2.3).
 */
open class SlipstreamSyncException internal constructor(
    val chainTip: Long,
    message: String
) : RuntimeException(message) {
    constructor(chainTip: Long) : this(chainTip, "Slipstream sync failed (state=2, chainTip=$chainTip)")
}

/**
 * The [SlipstreamSyncException] dispatched instead of the generic one when, at the failure, the
 * network's version 2 OHTTP anti-rollback state fails: [OhttpEnvelopeV2State.UNREADABLE],
 * [OhttpEnvelopeV2State.OTHER_NETWORK] or [OhttpEnvelopeV2State.STORAGE_FAILED]
 * (`Ohttp.envelopeV2State`). No key configuration envelope of the network is used until the state is
 * repaired. The twin of the iOS `ZRUST0192` (`rustSlipstreamOhttpEnvelopeStateFailed`), with the
 * same three states.
 *
 * Repair: for [OhttpEnvelopeV2State.UNREADABLE] the app can offer
 * `Ohttp.resetUnreadableEnvelopeV2State(isTestnet)` and then start the sync again (the handler may do
 * both and return true); for the other two only the storage can be repaired (space, permissions, a
 * file of the other network in its place). Failures are dispatched once per error episode: if the
 * restarted pass fails again before the engine ever leaves its error state, nothing more is
 * dispatched until a pass succeeds, so a repair that did not work shows as the episode not ending
 * (`onProcessorErrorResolved` not called), not as a second exception.
 *
 * The attribution is by the state as it is read when the failure is dispatched, not by an error the
 * engine records (it reports none): a failure with another cause while the state fails is typed too,
 * and a storage that reads but cannot be written reads as [OhttpEnvelopeV2State.READY], so that
 * failure stays generic. After a repair, failures within the verification budget's window (up to 10
 * minutes) read [OhttpEnvelopeV2State.READY] and are generic as well. Handlers that only know
 * [SlipstreamSyncException] keep working: this is one.
 *
 * @property isTestnet the network whose state failed (testnet when true, else mainnet)
 * @property state the failing state read at the failure
 */
@ExperimentalPostQuantumOhttp
class SlipstreamOhttpEnvelopeStateException(
    chainTip: Long,
    val isTestnet: Boolean,
    val state: OhttpEnvelopeV2State
) : SlipstreamSyncException(
        chainTip,
        "Slipstream sync failed: the OHTTP version 2 anti-rollback state is $state (chainTip=$chainTip)"
    )

/**
 * Thrown by every engine- or database-backed [SlipstreamSynchronizer] member that was called while
 * the synchronizer's deferred preparation (`Companion.new`'s heavy tail - anchor resolution, data-DB
 * provisioning, `engine.open`/`start`) had already failed, or while it was cancelled by
 * [SlipstreamSynchronizer.close]. Callers that arrive while preparation is still running suspend
 * until it settles instead of seeing this.
 *
 * [cause] is the preparation failure when there was one, and `null` when preparation never
 * completed because the synchronizer was closed underneath it.
 */
class SlipstreamNotReadyException(
    cause: Throwable?
) : IllegalStateException(
        "Slipstream synchronizer preparation did not complete; this instance is not usable",
        cause
    )
