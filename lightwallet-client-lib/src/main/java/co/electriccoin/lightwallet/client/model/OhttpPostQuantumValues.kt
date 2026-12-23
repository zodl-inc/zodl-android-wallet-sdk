package co.electriccoin.lightwallet.client.model

import co.electriccoin.lightwallet.client.ExperimentalPostQuantumOhttp
import java.util.Locale

/**
 * The post-quantum floor of a network's release: the lowest suite a request may be sealed under.
 *
 * @property configName the name the native library and the build configuration use for it
 */
@ExperimentalPostQuantumOhttp
enum class OhttpPqFloor(
    val configName: String,
) {
    /** No floor: the classic suite is allowed (the default). */
    NONE("none"),

    /**
     * Only the post-quantum hybrid suite: a key configuration without it is refused, never sealed classic, on the
     * SDK's own OHTTP transport and, in libraries built with the sync engine, on the routes the engine makes on its own
     * (see [OhttpNetworkConfiguration]).
     */
    PQ1("pq1");

    companion object {
        /**
         * The floor named [name] in a build configuration (`none`, `pq1`, or empty for [NONE]; surrounding
         * whitespace and letter case ignored).
         *
         * @throws IllegalArgumentException for any other name (the message carries no value)
         */
        fun of(name: String): OhttpPqFloor {
            val normalized = name.trim().lowercase(Locale.ROOT)
            if (normalized.isEmpty()) return NONE
            return entries.firstOrNull { it.configName == normalized }
                ?: throw IllegalArgumentException("pqFloor: must be none or pq1")
        }
    }
}

/**
 * A public key of the post-quantum OHTTP configuration, as its text `<algorithm>:<generation>:<hex>`. Public
 * data; [toString] never shows it, so that a configuration can be logged.
 *
 * The text is not checked here. Its form is checked by the native library alone, when
 * `cash.z.ecc.android.sdk.Ohttp.configure` installs the configuration that carries the key: a configuration is
 * built at startup before the native library is loaded, and the rules have one implementation. What a key of
 * another form does there depends on the key. An envelope key ([OhttpEnvelopeV2Ed25519Key],
 * [OhttpEnvelopeV2SlhDsaKey]) is refused, naming the field and the rule, never the value. A relay weights key
 * ([OhttpRelayWeightsMlDsaKey]) is logged by field name and left out: the configuration is installed and the
 * network stays on version 1 relay weights, so the exclusions of version 2 objects do not apply.
 *
 * Surrounding whitespace is removed and the text is lower-cased, as for the other values of a configuration.
 *
 * @property encoded the key's text, trimmed and lower case
 */
@ExperimentalPostQuantumOhttp
sealed class OhttpTaggedPublicKey(
    text: String,
) {
    val encoded: String = text.trim().lowercase(Locale.ROOT)

    final override fun equals(other: Any?): Boolean =
        other is OhttpTaggedPublicKey && other::class == this::class && other.encoded == encoded

    final override fun hashCode(): Int = encoded.hashCode()

    final override fun toString(): String = "${this::class.simpleName}(<set>)"
}

/** The Ed25519 half of a key pair the gateway's version 2 envelope is signed with, `ed25519:<generation>:<64 hex>`. */
@ExperimentalPostQuantumOhttp
class OhttpEnvelopeV2Ed25519Key private constructor(
    text: String,
) : OhttpTaggedPublicKey(text) {
    companion object {
        /** The key with the text [text]; its form is checked when the configuration is installed. */
        fun of(text: String) = OhttpEnvelopeV2Ed25519Key(text)
    }
}

/**
 * The SLH-DSA-SHA2-256s half of a key pair the gateway's version 2 envelope is signed with,
 * `slh-dsa-sha2-256s:<generation>:<128 hex>`.
 */
@ExperimentalPostQuantumOhttp
class OhttpEnvelopeV2SlhDsaKey private constructor(
    text: String,
) : OhttpTaggedPublicKey(text) {
    companion object {
        /** The key with the text [text]; its form is checked when the configuration is installed. */
        fun of(text: String) = OhttpEnvelopeV2SlhDsaKey(text)
    }
}

/** The ML-DSA-87 key of the gateway's version 2 relay weights objects, `ml-dsa-87:<generation>:<5184 hex>`. */
@ExperimentalPostQuantumOhttp
class OhttpRelayWeightsMlDsaKey private constructor(
    text: String,
) : OhttpTaggedPublicKey(text) {
    companion object {
        /** The key with the text [text]; its form is checked when the configuration is installed. */
        fun of(text: String) = OhttpRelayWeightsMlDsaKey(text)
    }
}
