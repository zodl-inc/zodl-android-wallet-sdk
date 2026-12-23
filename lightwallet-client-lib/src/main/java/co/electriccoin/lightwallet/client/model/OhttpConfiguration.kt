package co.electriccoin.lightwallet.client.model

import co.electriccoin.lightwallet.client.ExperimentalPostQuantumOhttp
import co.electriccoin.lightwallet.client.InternalOhttpApi
import java.util.Locale

/**
 * The OHTTP configuration of one network, as the app has it: the gateway host, the relay URL, the DNS
 * name of the gateway's signed key configuration and the key that signs it, and optionally the key
 * that signs the gateway's relay weights block.
 *
 * The SDK carries none of these values. The app installs them once at startup with
 * `cash.z.ecc.android.sdk.Ohttp.configure`, which checks every value against the rule its property
 * states and throws an [IllegalArgumentException] naming the field and the rule (never the value).
 *
 * The values are normalized when the configuration is created: surrounding whitespace (for example a
 * trailing newline from a secret store) is removed from all values, and the gateway host, the key DNS
 * name and the two keys are lower-cased. The relay URL keeps its letter case, since its path may
 * depend on it.
 *
 * [toString] says only whether each value is set, never the value, so a configuration can be logged.
 *
 * @param gatewayHost the gateway's host name, which is also the `:authority` of the lightwalletd
 *   requests sent through it: a bare DNS host name (no scheme, port, path or trailing dot).
 * @param relayUrl the URL sealed requests are posted to: `https://`, a host (a DNS name or an IP
 *   literal), an optional numeric port and an optional path, without userinfo, query, fragment,
 *   backslash, whitespace or control characters. Or several relays in front of the gateway, separated
 *   by `,` with each entry after the first starting `https://` (`https://relay-a.example/relay,` +
 *   `https://relay-b.example/relay`, at most 8, no relay twice): the first is the stable relay (the key
 *   configuration source, the route's identity), and every request goes to one of them.
 * @param keysDnsName the DNS TXT name of the gateway's signed key configuration, its last-resort
 *   source: a bare DNS host name.
 * @param signingPublicKey the key the gateway's key configuration is signed with: a raw Ed25519 public
 *   key as 64 hex digits, a valid curve point not of small order.
 * @param relayWeightsPublicKey the key the gateway's relay weights block (the relays' shares, carried
 *   in the signed key configuration) is signed with, in the same form as [signingPublicKey] and not
 *   equal to it nor to a key of the other network. Empty (the default): no key, no block is read and
 *   every relay gets an equal share, exactly as without the parameter.
 *
 * The post-quantum values are optional and experimental ([ExperimentalPostQuantumOhttp]: the constructor that
 * takes them needs the opt-in, the ones without them do not); empty (the defaults) means exactly the
 * behaviour without them. The version 2 key-configuration envelope is used only when
 * [OhttpConfiguration.envelopeV2StateDirectory] is set and [signingPublicKeyV2Ed25519] is.
 *
 * The keys and the floor have types of their own ([OhttpEnvelopeV2Ed25519Key], [OhttpEnvelopeV2SlhDsaKey],
 * [OhttpRelayWeightsMlDsaKey], [OhttpPqFloor]), so that one cannot be passed for another. The form of a key is
 * checked, like every other value, by the native library when the configuration is installed.
 *
 * **What the version 2 envelope and the floor cover.** Every OHTTP route of the process: the SDK's own
 * transport (the light client calls it makes through the gateway, `LightWalletClient`, unary and streaming,
 * and its key fetches) and, in libraries built with the sync engine, the routes the engine makes on its own (the
 * Slipstream sync, OHTTP over Tor, voting and the third-party host list refresh). The engine reads the version 2
 * envelope through the SDK's own verifier of the network, so both share one anti-rollback state;
 * [OhttpPqFloor.PQ1] means "never classic" on all of them. In libraries built with the sync engine the post-quantum
 * settings are set for the rest of the process once the configuration is installed.
 *
 * @param signingPublicKeyV2Ed25519 the Ed25519 half of the key pair the gateway's version 2 envelope is
 *   signed with, or null (the default): no version 2 envelope.
 * @param signingPublicKeyPq its SLH-DSA-SHA2-256s half, of the same generation; set exactly when
 *   [signingPublicKeyV2Ed25519] is.
 * @param signingPublicKeyV2Ed25519Next the successor pair's Ed25519 half (another generation), or null.
 * @param signingPublicKeyPqNext the successor pair's SLH-DSA-SHA2-256s half, or null.
 * @param minSigningGeneration the lowest signing generation of the version 2 envelope this release
 *   accepts (default 0).
 * @param pqFloor the release's post-quantum floor, [OhttpPqFloor.NONE] by default. With [OhttpPqFloor.PQ1]
 *   OHTTP seals only under the hybrid suite: a key configuration without it leaves OHTTP unavailable for the
 *   network, never classic.
 *   [OhttpPqFloor.PQ1] is refused by `Ohttp.configure` unless the network has the version 2 envelope on (its
 *   key pair and [OhttpConfiguration.envelopeV2StateDirectory]).
 * @param relayWeightsPublicKeyPq the ML-DSA-87 key of the gateway's version 2 relay weights objects, or null.
 *   With it and the version 2 envelope on (and [relayWeightsPublicKey], the Ed25519 half), the relays' shares
 *   and exclusions come from the version 2 object the envelope carries; without it, or with a key the
 *   configuration cannot use (a malformed one, no Ed25519 half, the other network's key), the network stays
 *   on version 1 relay weights, logged by field name (never a configuration error): the exclusions of
 *   version 2 objects then do not apply.
 */
@Suppress("LongParameterList")
@OptIn(ExperimentalPostQuantumOhttp::class)
class OhttpNetworkConfiguration
    @ExperimentalPostQuantumOhttp
    constructor(
        gatewayHost: String,
        relayUrl: String,
        keysDnsName: String,
        signingPublicKey: String,
        relayWeightsPublicKey: String = "",
        @property:ExperimentalPostQuantumOhttp
        val signingPublicKeyV2Ed25519: OhttpEnvelopeV2Ed25519Key? = null,
        @property:ExperimentalPostQuantumOhttp
        val signingPublicKeyPq: OhttpEnvelopeV2SlhDsaKey? = null,
        @property:ExperimentalPostQuantumOhttp
        val signingPublicKeyV2Ed25519Next: OhttpEnvelopeV2Ed25519Key? = null,
        @property:ExperimentalPostQuantumOhttp
        val signingPublicKeyPqNext: OhttpEnvelopeV2SlhDsaKey? = null,
        @property:ExperimentalPostQuantumOhttp
        val minSigningGeneration: Long = 0,
        @property:ExperimentalPostQuantumOhttp
        val pqFloor: OhttpPqFloor = OhttpPqFloor.NONE,
        @property:ExperimentalPostQuantumOhttp
        val relayWeightsPublicKeyPq: OhttpRelayWeightsMlDsaKey? = null,
    ) {
        /** A configuration without the post-quantum values (no opt-in needed). */
        constructor(
            gatewayHost: String,
            relayUrl: String,
            keysDnsName: String,
            signingPublicKey: String,
        ) : this(gatewayHost, relayUrl, keysDnsName, signingPublicKey, relayWeightsPublicKey = "")

        /** A configuration with a relay weights key and without the post-quantum values (no opt-in needed). */
        constructor(
            gatewayHost: String,
            relayUrl: String,
            keysDnsName: String,
            signingPublicKey: String,
            relayWeightsPublicKey: String,
        ) : this(
            gatewayHost,
            relayUrl,
            keysDnsName,
            signingPublicKey,
            relayWeightsPublicKey,
            signingPublicKeyV2Ed25519 = null,
        )

        val gatewayHost: String = gatewayHost.trim().lowercase(Locale.ROOT)
        val relayUrl: String = relayUrl.trim()
        val keysDnsName: String = keysDnsName.trim().lowercase(Locale.ROOT)
        val signingPublicKey: String = signingPublicKey.trim().lowercase(Locale.ROOT)
        val relayWeightsPublicKey: String = relayWeightsPublicKey.trim().lowercase(Locale.ROOT)

        /**
         * The post-quantum values in the order and the text form the native library takes them (a key that is
         * not set and [OhttpPqFloor.NONE] are empty), with [minSigningGeneration] apart.
         */
        @InternalOhttpApi
        val postQuantumValues: List<String>
            get() = pqValues

        private val pqValues: List<String>
            get() =
                listOf(
                    signingPublicKeyV2Ed25519?.encoded.orEmpty(),
                    signingPublicKeyPq?.encoded.orEmpty(),
                    signingPublicKeyV2Ed25519Next?.encoded.orEmpty(),
                    signingPublicKeyPqNext?.encoded.orEmpty(),
                    if (pqFloor == OhttpPqFloor.NONE) "" else pqFloor.configName,
                    relayWeightsPublicKeyPq?.encoded.orEmpty(),
                )

        override fun equals(other: Any?): Boolean =
            other is OhttpNetworkConfiguration &&
                gatewayHost == other.gatewayHost &&
                relayUrl == other.relayUrl &&
                keysDnsName == other.keysDnsName &&
                signingPublicKey == other.signingPublicKey &&
                relayWeightsPublicKey == other.relayWeightsPublicKey &&
                pqValues == other.pqValues &&
                minSigningGeneration == other.minSigningGeneration

        override fun hashCode(): Int =
            listOf(
                gatewayHost,
                relayUrl,
                keysDnsName,
                signingPublicKey,
                relayWeightsPublicKey,
                pqValues,
                minSigningGeneration,
            ).hashCode()

        override fun toString(): String =
            "OhttpNetworkConfiguration(gatewayHost=${shown(gatewayHost)}, relayUrl=${shown(relayUrl)}, " +
                "keysDnsName=${shown(keysDnsName)}, signingPublicKey=${shown(signingPublicKey)}$shownRelayWeightsKey" +
                "$shownEnvelopeV2Keys)"

        /** The post-quantum values are named only when set, so that a configuration without them is shown as before. */
        private val shownEnvelopeV2Keys: String
            get() {
                val set = pqValues.count { it.isNotEmpty() } + if (minSigningGeneration != 0L) 1 else 0
                return if (set == 0) "" else ", postQuantumValues=<$set set>"
            }

        /** The relay weights key is named only when set, so that a configuration without one is shown as before. */
        private val shownRelayWeightsKey: String
            get() =
                if (relayWeightsPublicKey.isEmpty()) "" else ", relayWeightsPublicKey=${shown(relayWeightsPublicKey)}"

        private fun shown(value: String) = if (value.isEmpty()) "<empty>" else "<set>"
    }

/**
 * The OHTTP configuration of mainnet and testnet that the app installs once at startup with
 * `cash.z.ecc.android.sdk.Ohttp.configure`. A network left null has OHTTP off: its gateway host, if
 * an app still uses it as a server, is a plain lightwalletd server. The two networks must not share a
 * value (host names and URLs compared ignoring ASCII case).
 *
 * [toString] says which networks and values are set, never a value.
 *
 * @property envelopeV2StateDirectory an app-private directory (kept across restarts and updates, never
 *   backed up to another device; for example a directory under `Context.noBackupFilesDir`) for the
 *   anti-rollback state of the version 2 key-configuration envelope, created if missing. Set, the
 *   networks that carry [OhttpNetworkConfiguration.signingPublicKeyV2Ed25519] fetch and accept only the
 *   version 2 envelope, and seal under the higher of their [OhttpNetworkConfiguration.pqFloor] and the floor
 *   the envelope signs (`pq1`: only the post-quantum hybrid suite); it also holds their version 2
 *   relay weights state. An absolute path. Null (the default): version 2 is off and every network uses the
 *   version 1 envelope, as before; a network with version 2 keys is then refused by `Ohttp.configure`.
 *   Experimental.
 */
@OptIn(ExperimentalPostQuantumOhttp::class)
class OhttpConfiguration
    @ExperimentalPostQuantumOhttp
    constructor(
        val mainnet: OhttpNetworkConfiguration?,
        val testnet: OhttpNetworkConfiguration?,
        @property:ExperimentalPostQuantumOhttp
        val envelopeV2StateDirectory: String?,
    ) {
        /** The configuration of both networks without the version 2 state directory (no opt-in needed). */
        constructor(
            mainnet: OhttpNetworkConfiguration?,
            testnet: OhttpNetworkConfiguration?,
        ) : this(mainnet, testnet, envelopeV2StateDirectory = null)

        /** The configuration of testnet ([isTestnet] true) or mainnet, null when OHTTP is off for it. */
        fun forNetwork(isTestnet: Boolean): OhttpNetworkConfiguration? = if (isTestnet) testnet else mainnet

        override fun equals(other: Any?): Boolean =
            other is OhttpConfiguration &&
                mainnet == other.mainnet &&
                testnet == other.testnet &&
                envelopeV2StateDirectory == other.envelopeV2StateDirectory

        override fun hashCode(): Int = listOf(mainnet, testnet, envelopeV2StateDirectory).hashCode()

        override fun toString(): String =
            "OhttpConfiguration(mainnet=$mainnet, testnet=$testnet" +
                (if (envelopeV2StateDirectory == null) "" else ", envelopeV2StateDirectory=<set>") + ")"
    }
