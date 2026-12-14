package co.electriccoin.lightwallet.client.model

import co.electriccoin.lightwallet.client.ExperimentalPostQuantumOhttp

/**
 * The condition of a network's version 2 anti-rollback state (the file the SDK keeps in
 * [OhttpConfiguration.envelopeV2StateDirectory]). The SDK's own OHTTP transport and the sync engine read it
 * through one verifier, so this is the answer for both: an
 * [co.electriccoin.lightwallet.client.OhttpEnvelopeStateException] from the transport, or a sync error of the
 * engine, while the state is [UNREADABLE], [OTHER_NETWORK] or [STORAGE_FAILED] is that state's failure, and no
 * envelope of the network is used until it is repaired.
 *
 * @property code the value the native library returns for it
 */
@ExperimentalPostQuantumOhttp
enum class OhttpEnvelopeV2State(
    val code: Int,
) {
    /** The network reads the version 1 envelope (or OHTTP is off): there is no state. */
    OFF(0),

    /** The state reads; nothing stored yet counts as ready (the release's compiled floors then apply alone). */
    READY(1),

    /**
     * The stored state is no state this release can read (damaged, truncated, of an unknown format). The only
     * repair is removing it on purpose: `cash.z.ecc.android.sdk.Ohttp.resetUnreadableEnvelopeV2State`.
     */
    UNREADABLE(2),

    /** The file holds the valid state of the other network. It is never read as this network's or removed. */
    OTHER_NETWORK(3),

    /** The storage cannot be read (permissions, I/O). Only the storage can be repaired; nothing is removed. */
    STORAGE_FAILED(4);

    companion object {
        /** The state of [code]; an unknown code is [STORAGE_FAILED], a failure (fail closed). */
        fun of(code: Int): OhttpEnvelopeV2State = entries.firstOrNull { it.code == code } ?: STORAGE_FAILED
    }
}
