package cash.z.ecc.android.sdk

import cash.z.ecc.android.sdk.internal.Twig
import cash.z.ecc.android.sdk.internal.jni.RustBackend
import cash.z.ecc.android.sdk.internal.jni.RustOhttpTool
import co.electriccoin.lightwallet.client.ExperimentalPostQuantumOhttp
import co.electriccoin.lightwallet.client.InternalOhttpApi
import co.electriccoin.lightwallet.client.OhttpSenderPoolStats
import co.electriccoin.lightwallet.client.internal.OhttpEndpoints
import co.electriccoin.lightwallet.client.model.OhttpConfiguration
import co.electriccoin.lightwallet.client.model.OhttpEnvelopeV2State
import co.electriccoin.lightwallet.client.model.OhttpNetworkConfiguration

/**
 * The OHTTP (RFC 9458) configuration of the process.
 *
 * The SDK carries no OHTTP endpoint or key, neither in its sources nor from its build: the app passes
 * the configuration of mainnet and testnet in once at startup with [configure], before it creates a
 * [Synchronizer] or uses any other OHTTP API of the SDK. Until then, and for a network the configuration
 * leaves null, OHTTP is off (fail closed): no host is that network's gateway, so a lightwalletd endpoint
 * on its gateway host is a plain server, and the OHTTP HTTP client
 * (`co.electriccoin.lightwallet.client.OhttpHttpClient`) refuses every call for that network.
 */
@Suppress("TooManyFunctions")
object Ohttp {
    private val lock = Any()

    /**
     * Installs [configuration] for the whole process, in the Kotlin layer and in the native library.
     *
     * Call it once at startup, for example in `Application.onCreate`, before anything else in the SDK.
     * It never loads the native library and never blocks on it, so it is safe on the main thread:
     * - when the library is already loaded, the native library checks and installs the values right
     *   away, and a refused value throws here;
     * - otherwise the values are installed in the Kotlin layer now and in the native library as soon as
     *   it loads (right after its initialization, before any other use of it). If the native library
     *   refuses them then, OHTTP is turned off for the whole process (every OHTTP route fails closed)
     *   and the refusal is logged; nothing is thrown, since no caller is waiting.
     *
     * The configuration is set once per process and the call is thread-safe:
     * - the first call that succeeds wins; null (OHTTP off for both networks) is a configuration too;
     * - a later call with an equal configuration succeeds and changes nothing;
     * - a later call with a different one throws [IllegalStateException] and the first stays;
     * - a first call made after the SDK already read the OHTTP state (and so ran with OHTTP off) throws
     *   [IllegalStateException] instead of turning OHTTP on for only part of the process.
     *
     * Every OHTTP route reads this configuration: the lightwalletd gateways
     * (`co.electriccoin.lightwallet.client.LightWalletClient.isOhttpGateway`, `ohttpGatewayHost`), the
     * Slipstream engine, the OHTTP HTTP client for the proxied services and voting sessions. With OHTTP
     * off for the wallet's network, a voting session reaches the predefined vote and PIR servers like
     * custom ones (directly with Tor off); with it on they ride the gateway and fail closed.
     *
     * The post-quantum values of a network (its version 2 envelope keys, its `pqFloor` and its post-quantum
     * relay weights key) hold for every OHTTP route of the process: the SDK's own transport (the light client
     * calls through the gateway and the OHTTP HTTP client) and the routes the sync engine makes on its own (the
     * Slipstream sync, OHTTP over Tor, voting, the third-party host list refresh), in libraries built with the sync
     * engine. The engine reads the version 2 envelope through the SDK's own verifier of the network (one
     * verification budget, one anti-rollback state), handed to it once the configuration is installed; an engine
     * route that could not get it fails instead of reading the version 1 envelope.
     *
     * Values are normalized by [co.electriccoin.lightwallet.client.model.OhttpNetworkConfiguration]
     * (trimmed, host names lower-cased) and checked by the native library, the only implementation of
     * the rules.
     *
     * @throws IllegalArgumentException when the library is loaded and a value breaks its rule or the two
     *   networks share a value. The message names the network, the field and the rule, never the value.
     *   Nothing is installed, so the call may be repeated with a corrected configuration.
     * @throws IllegalStateException when a different configuration is already installed (its post-quantum
     *   settings included: in libraries built with the sync engine they are set once the configuration is
     *   installed), or when the SDK read the OHTTP state before this first call
     */
    @JvmStatic
    @OptIn(InternalOhttpApi::class)
    fun configure(configuration: OhttpConfiguration?) =
        synchronized(lock) {
            if (RustBackend.isLoaded) {
                OhttpEndpoints.install(configuration, ::installNative)
                return@synchronized
            }
            OhttpEndpoints.install(configuration)
            RustBackend.onLibraryLoaded = { installNativeAtLoad(configuration) }
            // The library may have finished loading after the check above but before the hook was set.
            if (RustBackend.isLoaded) installNativeAtLoad(configuration)
        }

    /** The installed configuration, or null while none is installed (or OHTTP is off for both networks). */
    @JvmStatic
    @OptIn(InternalOhttpApi::class)
    val configuration: OhttpConfiguration?
        get() = OhttpEndpoints.configuration

    /** Whether OHTTP is on for testnet ([isTestnet] true) or mainnet. */
    @JvmStatic
    fun isOn(isTestnet: Boolean): Boolean = configuration?.forNetwork(isTestnet) != null

    /**
     * For a diagnostics screen: the id of the relay weights block that sets the relays' shares of
     * testnet ([isTestnet] true) or mainnet now, or an empty string for the app's own (equal) shares
     * (no relay weights key configured, no valid block received yet, or OHTTP off). Empty too while the
     * native library is not loaded.
     */
    @JvmStatic
    fun relayWeightsBlockId(isTestnet: Boolean): String =
        if (RustBackend.isLoaded) RustOhttpTool.relayWeightsBlockIdNative(isTestnet) else ""

    @OptIn(InternalOhttpApi::class, ExperimentalPostQuantumOhttp::class)
    private fun installNative(configuration: OhttpConfiguration?) {
        val mainnet = configuration?.mainnet
        val testnet = configuration?.testnet
        // The post-quantum settings first, so that a value they refuse leaves nothing installed; when the base
        // configuration is refused after them, they are reset to the defaults again, so that neither stays
        // installed alone. Version 2 is off unless the app gives a state directory and a network its version 2
        // keys.
        RustOhttpTool.configureEnvelopeV2Native(
            stateDirectory = configuration?.envelopeV2StateDirectory,
            mainnet = mainnet?.postQuantumValues,
            mainnetMinSigningGeneration = mainnet?.minSigningGeneration ?: 0,
            testnet = testnet?.postQuantumValues,
            testnetMinSigningGeneration = testnet?.minSigningGeneration ?: 0,
        )
        try {
            configureBaseNative(mainnet, testnet)
        } catch (
            @Suppress("TooGenericExceptionCaught") e: RuntimeException
        ) {
            resetEnvelopeV2Native()
            throw e
        }
    }

    /**
     * Resets the post-quantum settings to the defaults after the base configuration was refused. The native
     * library refuses that with [IllegalStateException] only when the settings are set already (an earlier
     * configuration was installed, and its post-quantum settings stay as they are); the refusal of the base
     * configuration is what the caller gets. Any other refusal is thrown.
     */
    @Suppress("SwallowedException")
    private fun resetEnvelopeV2Native() {
        try {
            RustOhttpTool.configureEnvelopeV2Native(
                stateDirectory = null,
                mainnet = null,
                mainnetMinSigningGeneration = 0,
                testnet = null,
                testnetMinSigningGeneration = 0,
            )
        } catch (_: IllegalStateException) {
            Twig.warn { "OHTTP post-quantum settings kept: they are set once the configuration is installed" }
        }
    }

    private fun configureBaseNative(
        mainnet: OhttpNetworkConfiguration?,
        testnet: OhttpNetworkConfiguration?,
    ) {
        RustOhttpTool.configureNative(
            mainnetGatewayHost = mainnet?.gatewayHost,
            mainnetRelayUrl = mainnet?.relayUrl,
            mainnetKeysDnsName = mainnet?.keysDnsName,
            mainnetSigningPublicKey = mainnet?.signingPublicKey,
            testnetGatewayHost = testnet?.gatewayHost,
            testnetRelayUrl = testnet?.relayUrl,
            testnetKeysDnsName = testnet?.keysDnsName,
            testnetSigningPublicKey = testnet?.signingPublicKey,
            mainnetRelayWeightsPublicKey = mainnet?.relayWeightsPublicKey,
            testnetRelayWeightsPublicKey = testnet?.relayWeightsPublicKey,
        )
    }

    /**
     * The counters of the pool of prepared sender contexts of the post-quantum hybrid suite (hits, misses,
     * prepared, expired, discarded), for diagnostics and measurements; counts only. Null while the
     * native library is not loaded.
     */
    @JvmStatic
    @ExperimentalPostQuantumOhttp
    fun senderPoolStats(): OhttpSenderPoolStats? = if (RustBackend.isLoaded) RustOhttpTool.poolStatsNative() else null

    /**
     * Lets the pool of sender contexts of the hybrid suite fill, and fills it in the background: call it when the
     * app comes to the foreground (a sync start calls it too). From then on the pool refills only when a request
     * asks it for one. Returns at once; prepares nothing without a hybrid gateway key or while the native
     * library is not loaded.
     */
    @JvmStatic
    @ExperimentalPostQuantumOhttp
    fun warmSenderPool() {
        if (RustBackend.isLoaded) RustOhttpTool.poolWarmNative()
    }

    /**
     * Drops every prepared sender context and stops refilling until the next [warmSenderPool]: call it when the
     * app goes to the background, and before the process memory can be copied (a snapshot or restored state of the
     * process). It empties the sync engine's pool too, which fills again at its next key load or request: stop the
     * synchronizer first where the engine's pool must stay empty.
     */
    @JvmStatic
    @ExperimentalPostQuantumOhttp
    fun clearSenderPool() {
        if (RustBackend.isLoaded) RustOhttpTool.poolClearNative()
    }

    /**
     * The condition of the version 2 anti-rollback state of testnet ([isTestnet] true) or mainnet, read from its
     * storage now, for diagnostics. The SDK's transport and the sync engine read the same state, so after an
     * [co.electriccoin.lightwallet.client.OhttpEnvelopeStateException] or a sync error
     * [OhttpEnvelopeV2State.UNREADABLE], [OhttpEnvelopeV2State.OTHER_NETWORK] or
     * [OhttpEnvelopeV2State.STORAGE_FAILED] names the state as the likely cause
     * (no envelope of the network is used until it is repaired). It reads the state, it does not record the error:
     * a storage that reads but cannot be written shows [OhttpEnvelopeV2State.READY]. [OhttpEnvelopeV2State.OFF] while
     * the native library is not loaded, even when the version 2 envelope is configured. A Slipstream sync failure
     * reads it for its network and, on [OhttpEnvelopeV2State.UNREADABLE], [OhttpEnvelopeV2State.OTHER_NETWORK] or
     * [OhttpEnvelopeV2State.STORAGE_FAILED], reaches `onProcessorErrorHandler` as
     * `com.zodl.slipstream.SlipstreamOhttpEnvelopeStateException`.
     */
    @JvmStatic
    @ExperimentalPostQuantumOhttp
    fun envelopeV2State(isTestnet: Boolean): OhttpEnvelopeV2State =
        if (RustBackend.isLoaded) RustOhttpTool.envelopeV2StateNative(isTestnet) else OhttpEnvelopeV2State.OFF

    /**
     * Repairs an unreadable version 2 anti-rollback state of testnet ([isTestnet] true) or mainnet by removing it,
     * and returns whether it did. Nothing is removed unless [envelopeV2State] is
     * [OhttpEnvelopeV2State.UNREADABLE]: a readable state never (that would let an older key configuration back
     * in), nor one of the other network, nor a storage that fails. Removing it drops what it recorded (the accepted
     * position, the signed floor and revocation floor): the release's compiled floors apply alone until the next
     * envelope is accepted. The network's next request, in the SDK's transport and in the sync engine, fetches the
     * envelope afresh (an engine session retries a failed pass by itself; an engine client created before the
     * repair may keep reporting the failure for up to 10 minutes); the verifications the failures used up
     * are not given back, so for up to 10 minutes a fetch may still be refused for the verification budget. False
     * while the native library is not loaded.
     *
     * @throws IllegalStateException when the state file cannot be removed
     */
    @JvmStatic
    @ExperimentalPostQuantumOhttp
    fun resetUnreadableEnvelopeV2State(isTestnet: Boolean): Boolean =
        RustBackend.isLoaded && RustOhttpTool.resetUnreadableEnvelopeV2StateNative(isTestnet)

    /**
     * For an on-device measurement of a sync burst: the sync engine's sealing statistics as one JSON object (seals
     * per suite, pool hits and misses, a sealing latency histogram, burst sizes; counts and durations only). Null in
     * libraries built without the OHTTP trace feature (release builds) or while the native library is not loaded.
     */
    @JvmStatic
    @ExperimentalPostQuantumOhttp
    @Suppress("SwallowedException")
    fun engineSealStatsJson(): String? =
        if (RustBackend.isLoaded) {
            try {
                RustOhttpTool.engineSealStatsNative()
            } catch (_: UnsatisfiedLinkError) {
                null
            }
        } else {
            null
        }

    /**
     * Starts the sync engine's sealing statistics afresh, before the sync a measurement measures (a separate call
     * from [engineSealStatsJson]: a sealing between the two is in neither read). Returns whether
     * it did: false in libraries built without the OHTTP trace feature (release builds) or while the native library
     * is not loaded.
     */
    @JvmStatic
    @ExperimentalPostQuantumOhttp
    @Suppress("SwallowedException")
    fun resetEngineSealStats(): Boolean =
        RustBackend.isLoaded &&
            try {
                RustOhttpTool.engineSealStatsResetNative()
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            }

    /**
     * The native part of a configuration installed before the library loaded. Installing an equal
     * configuration twice is a no-op in the native library, so the load hook and [configure] may both
     * run it.
     */
    @OptIn(InternalOhttpApi::class)
    private fun installNativeAtLoad(configuration: OhttpConfiguration?) {
        try {
            installNative(configuration)
        } catch (e: IllegalArgumentException) {
            failClosed(e)
        } catch (e: IllegalStateException) {
            failClosed(e)
        }
    }

    @OptIn(InternalOhttpApi::class)
    private fun failClosed(e: RuntimeException) {
        OhttpEndpoints.failClosed()
        // The message names the network, the field and the rule, never a value.
        Twig.error { "OHTTP configuration refused by the native library, OHTTP is off: ${e.message}" }
    }
}
