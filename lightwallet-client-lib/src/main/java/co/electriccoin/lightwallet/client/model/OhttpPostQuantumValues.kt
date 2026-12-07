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

    /** Only the post-quantum hybrid suite: a key configuration without it is refused, never sealed classic. */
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
 * A public key of the post-quantum OHTTP configuration in its tagged form `<algorithm>:<generation>:<hex>`,
 * checked for that form when it is created. Public data; [toString] never shows it, so that a configuration
 * can be logged.
 *
 * @property encoded the key in its tagged form, lower case
 */
@ExperimentalPostQuantumOhttp
sealed class OhttpTaggedPublicKey(
    val encoded: String,
) {
    /** The key's generation. */
    val generation: Long
        get() = encoded.split(':')[1].toLong()

    final override fun equals(other: Any?): Boolean =
        other is OhttpTaggedPublicKey && other::class == this::class && other.encoded == encoded

    final override fun hashCode(): Int = encoded.hashCode()

    final override fun toString(): String = "${this::class.simpleName}(<set>)"
}

/** The Ed25519 half of a key pair the gateway's version 2 envelope is signed with, `ed25519:<generation>:<64 hex>`. */
@ExperimentalPostQuantumOhttp
class OhttpEnvelopeV2Ed25519Key private constructor(
    encoded: String,
) : OhttpTaggedPublicKey(encoded) {
    companion object {
        /**
         * The key in [text].
         *
         * @throws IllegalArgumentException when [text] does not have the key's form (the message carries no value)
         */
        fun parse(text: String) =
            OhttpEnvelopeV2Ed25519Key(
                checkedTaggedKey(text, "signingPublicKeyV2Ed25519", "ed25519", ED25519_HEX_LENGTH)
            )
    }
}

/**
 * The SLH-DSA-SHA2-256s half of a key pair the gateway's version 2 envelope is signed with,
 * `slh-dsa-sha2-256s:<generation>:<128 hex>`.
 */
@ExperimentalPostQuantumOhttp
class OhttpEnvelopeV2SlhDsaKey private constructor(
    encoded: String,
) : OhttpTaggedPublicKey(encoded) {
    companion object {
        /**
         * The key in [text].
         *
         * @throws IllegalArgumentException when [text] does not have the key's form (the message carries no value)
         */
        fun parse(text: String) =
            OhttpEnvelopeV2SlhDsaKey(
                checkedTaggedKey(text, "signingPublicKeyPq", "slh-dsa-sha2-256s", SLH_DSA_HEX_LENGTH)
            )
    }
}

/** The ML-DSA-87 key of the gateway's version 2 relay weights objects, `ml-dsa-87:<generation>:<5184 hex>`. */
@ExperimentalPostQuantumOhttp
class OhttpRelayWeightsMlDsaKey private constructor(
    encoded: String,
) : OhttpTaggedPublicKey(encoded) {
    companion object {
        /**
         * The key in [text].
         *
         * @throws IllegalArgumentException when [text] does not have the key's form (the message carries no value)
         */
        fun parse(text: String) =
            OhttpRelayWeightsMlDsaKey(checkedTaggedKey(text, "relayWeightsPublicKeyPq", "ml-dsa-87", ML_DSA_HEX_LENGTH))
    }
}

/**
 * [text] trimmed and lower-cased when it is `<algorithm>:<generation>:<hexLength hex digits>`, the generation a
 * decimal number without leading zeros that fits a `Long`.
 *
 * @throws IllegalArgumentException naming [field] and the rule, never the value
 */
private fun checkedTaggedKey(
    text: String,
    field: String,
    algorithm: String,
    hexLength: Int,
): String {
    val normalized = text.trim().lowercase(Locale.ROOT)
    val form = Regex("$algorithm:(0|[1-9][0-9]*):[0-9a-f]{$hexLength}")
    val generation = form.matchEntire(normalized)?.groupValues?.get(1)
    require(generation?.toLongOrNull() != null) { "$field: must be $algorithm:<generation>:<$hexLength hex digits>" }
    return normalized
}

private const val ED25519_HEX_LENGTH = 64
private const val SLH_DSA_HEX_LENGTH = 128
private const val ML_DSA_HEX_LENGTH = 5184
