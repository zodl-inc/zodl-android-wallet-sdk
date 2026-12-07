package co.electriccoin.lightwallet.client

import co.electriccoin.lightwallet.client.internal.OhttpEndpoints
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import co.electriccoin.lightwallet.client.model.OhttpConfiguration
import co.electriccoin.lightwallet.client.model.OhttpEnvelopeV2Ed25519Key
import co.electriccoin.lightwallet.client.model.OhttpEnvelopeV2SlhDsaKey
import co.electriccoin.lightwallet.client.model.OhttpNetworkConfiguration
import co.electriccoin.lightwallet.client.model.OhttpPqFloor
import co.electriccoin.lightwallet.client.model.OhttpRelayWeightsMlDsaKey
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(InternalOhttpApi::class, ExperimentalPostQuantumOhttp::class)
class OhttpConfigurationTest {
    private val mainnet =
        OhttpNetworkConfiguration(
            gatewayHost = "ohttp-gateway.example",
            relayUrl = "https://relay-mainnet.example/relay",
            keysDnsName = "mainnet.ohttp-keys.example",
            signingPublicKey = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
        )
    private val testnet =
        OhttpNetworkConfiguration(
            gatewayHost = "ohttp-gateway-testnet.example",
            relayUrl = "https://relay-testnet.example/relay",
            keysDnsName = "testnet.ohttp-keys.example",
            signingPublicKey = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
        )
    private val both = OhttpConfiguration(mainnet = mainnet, testnet = testnet)

    @Before
    fun reset() = OhttpEndpoints.resetForTest()

    @After
    fun resetAfter() = OhttpEndpoints.resetForTest()

    @Test
    fun valuesAreTrimmedAndHostNamesLowerCased() {
        val padded =
            OhttpNetworkConfiguration(
                gatewayHost = " OHTTP-Gateway.Example\n",
                relayUrl = "\thttps://relay-mainnet.example/Relay \n",
                keysDnsName = "Mainnet.OHTTP-Keys.example ",
                signingPublicKey = "D75A980182B10AB7D54BFED3C964073A0EE172F3DAA62325AF021A68F707511A\n",
            )
        assertEquals("ohttp-gateway.example", padded.gatewayHost)
        // The relay URL keeps its letter case: its path may depend on it.
        assertEquals("https://relay-mainnet.example/Relay", padded.relayUrl)
        assertEquals("mainnet.ohttp-keys.example", padded.keysDnsName)
        assertEquals(mainnet.signingPublicKey, padded.signingPublicKey)
    }

    @Test
    fun toStringNeverShowsAValue() {
        val shown = both.toString()
        listOf(mainnet, testnet).forEach { network ->
            listOf(network.gatewayHost, network.relayUrl, network.keysDnsName, network.signingPublicKey)
                .forEach { value -> assertFalse(shown.contains(value), shown) }
        }
        assertTrue(shown.contains("<set>"), shown)
        assertTrue(OhttpNetworkConfiguration("", "", "", "").toString().contains("<empty>"))
    }

    @Test
    fun theRelayWeightsKeyIsOptionalAndNormalized() {
        // No key by default: equal to a configuration with an empty one.
        assertEquals("", mainnet.relayWeightsPublicKey)
        val explicitEmpty =
            OhttpNetworkConfiguration(
                gatewayHost = mainnet.gatewayHost,
                relayUrl = mainnet.relayUrl,
                keysDnsName = mainnet.keysDnsName,
                signingPublicKey = mainnet.signingPublicKey,
                relayWeightsPublicKey = " \n",
            )
        assertEquals(mainnet, explicitEmpty)
        assertEquals(mainnet.hashCode(), explicitEmpty.hashCode())
        val withKey =
            OhttpNetworkConfiguration(
                gatewayHost = mainnet.gatewayHost,
                relayUrl = mainnet.relayUrl,
                keysDnsName = mainnet.keysDnsName,
                signingPublicKey = mainnet.signingPublicKey,
                relayWeightsPublicKey = "FC51CD8E6218A1A38DA47ED00230F0580816ED13BA3303AC5DEB911548908025\n",
            )
        assertEquals(
            "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025",
            withKey.relayWeightsPublicKey
        )
        assertFalse(withKey == mainnet)
        val shown = withKey.toString()
        assertFalse(shown.contains(withKey.relayWeightsPublicKey), shown)
        assertTrue(shown.contains("relayWeightsPublicKey=<set>"), shown)
        assertTrue(shown.endsWith("signingPublicKey=<set>, relayWeightsPublicKey=<set>)"), shown)
        assertFalse(mainnet.toString().contains("relayWeightsPublicKey"), mainnet.toString())
        assertTrue(mainnet.toString().endsWith("signingPublicKey=<set>)"), mainnet.toString())
    }

    @Test
    fun withoutAConfigurationOhttpIsOff() {
        assertNull(OhttpEndpoints.configuration)
        assertNull(LightWalletClient.ohttpGatewayHost(isTestnet = false))
        assertNull(LightWalletClient.ohttpGatewayHost(isTestnet = true))
        assertFalse(LightWalletClient.isOhttpGateway(LightWalletEndpoint(mainnet.gatewayHost, 443, true)))
    }

    @Test
    fun anInstalledConfigurationNamesTheGatewayOfEachNetwork() {
        OhttpEndpoints.install(both) {}
        assertEquals(both, OhttpEndpoints.configuration)
        assertEquals(mainnet.gatewayHost, LightWalletClient.ohttpGatewayHost(isTestnet = false))
        assertEquals(testnet.gatewayHost, LightWalletClient.ohttpGatewayHost(isTestnet = true))
        assertTrue(LightWalletClient.isOhttpGateway(LightWalletEndpoint(testnet.gatewayHost, 443, true)))
        assertFalse(LightWalletClient.isOhttpGateway(LightWalletEndpoint("lightwalletd.example", 443, true)))
    }

    @Test
    fun oneNetworkOnlyLeavesTheOtherOff() {
        OhttpEndpoints.install(OhttpConfiguration(mainnet = null, testnet = testnet)) {}
        assertNull(LightWalletClient.ohttpGatewayHost(isTestnet = false))
        assertEquals(testnet.gatewayHost, LightWalletClient.ohttpGatewayHost(isTestnet = true))
    }

    @Test
    fun theConfigurationIsSetOnce() {
        val nativeCalls = AtomicInteger()
        OhttpEndpoints.install(both) { nativeCalls.incrementAndGet() }
        // An equal configuration again (equal after normalization): nothing changes, native is not called.
        val same =
            OhttpConfiguration(
                mainnet =
                    OhttpNetworkConfiguration(
                        gatewayHost = " OHTTP-GATEWAY.example",
                        relayUrl = mainnet.relayUrl,
                        keysDnsName = mainnet.keysDnsName,
                        signingPublicKey = mainnet.signingPublicKey,
                    ),
                testnet = testnet,
            )
        OhttpEndpoints.install(same) { nativeCalls.incrementAndGet() }
        assertEquals(1, nativeCalls.get())
        // A different one is refused and the first stays.
        assertFailsWith<IllegalStateException> {
            OhttpEndpoints.install(OhttpConfiguration(mainnet = mainnet, testnet = null)) {
                nativeCalls.incrementAndGet()
            }
        }
        assertEquals(1, nativeCalls.get())
        assertEquals(testnet.gatewayHost, LightWalletClient.ohttpGatewayHost(isTestnet = true))
    }

    @Test
    fun ohttpOffIsAConfigurationToo() {
        OhttpEndpoints.install(null) {}
        assertFailsWith<IllegalStateException> { OhttpEndpoints.install(both) {} }
        assertNull(LightWalletClient.ohttpGatewayHost(isTestnet = false))
    }

    @Test
    fun aRefusedConfigurationInstallsNothingAndMayBeRetried() {
        assertFailsWith<IllegalArgumentException> {
            OhttpEndpoints.install(both) { throw IllegalArgumentException("mainnet: gateway host: invalid") }
        }
        // Nothing was installed, so the corrected call is a first install (no read in between: a read
        // with nothing installed would block it, see aFirstInstallAfterTheSdkReadTheStateIsRefused).
        val testnetOnly = OhttpConfiguration(mainnet = null, testnet = testnet)
        OhttpEndpoints.install(testnetOnly) {}
        assertEquals(testnetOnly, OhttpEndpoints.configuration)
        assertNull(LightWalletClient.ohttpGatewayHost(isTestnet = false))
    }

    @Test
    fun concurrentInstallsReachTheNativeLibraryOnce() {
        val nativeCalls = AtomicInteger()
        val threads = 16
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val results =
                (1..threads).map {
                    pool.submit {
                        start.await()
                        OhttpEndpoints.install(both) { nativeCalls.incrementAndGet() }
                    }
                }
            start.countDown()
            results.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, nativeCalls.get())
        assertEquals(both, OhttpEndpoints.configuration)
    }

    @Test
    fun aFirstInstallAfterTheSdkReadTheStateIsRefused() {
        // Something read the OHTTP state while none was installed, so it ran with OHTTP off.
        assertNull(LightWalletClient.ohttpGatewayHost(isTestnet = false))
        val failure = assertFailsWith<IllegalStateException> { OhttpEndpoints.install(both) {} }
        assertTrue(failure.message.orEmpty().contains("before it was installed"), failure.message)
        assertNull(OhttpEndpoints.configuration)
    }

    @Test
    fun readsAfterTheInstallDoNotBlockAnEqualInstall() {
        OhttpEndpoints.install(both) {}
        assertEquals(mainnet.gatewayHost, LightWalletClient.ohttpGatewayHost(isTestnet = false))
        OhttpEndpoints.install(both) {}
        assertEquals(both, OhttpEndpoints.configuration)
    }

    @Test
    fun failingClosedTurnsOhttpOffForTheProcess() {
        OhttpEndpoints.install(both)
        OhttpEndpoints.failClosed()
        assertNull(OhttpEndpoints.configuration)
        assertNull(LightWalletClient.ohttpGatewayHost(isTestnet = false))
        assertFalse(LightWalletClient.isOhttpGateway(LightWalletEndpoint(mainnet.gatewayHost, 443, true)))
        assertFailsWith<IllegalStateException> { OhttpEndpoints.install(both) {} }
    }

    @Test
    fun thePostQuantumValuesAreNormalizedComparedAndNeverShown() {
        val ed = "ed25519:1:" + "ab".repeat(32)
        val pq = "slh-dsa-sha2-256s:1:" + "cd".repeat(64)
        val relay = "ml-dsa-87:1:" + "ef".repeat(2592)
        val padded =
            OhttpNetworkConfiguration(
                gatewayHost = mainnet.gatewayHost,
                relayUrl = mainnet.relayUrl,
                keysDnsName = mainnet.keysDnsName,
                signingPublicKey = mainnet.signingPublicKey,
                signingPublicKeyV2Ed25519 = OhttpEnvelopeV2Ed25519Key.parse(" ${ed.uppercase()} "),
                signingPublicKeyPq = OhttpEnvelopeV2SlhDsaKey.parse(pq),
                minSigningGeneration = 1,
                pqFloor = OhttpPqFloor.of(" PQ1\n"),
                relayWeightsPublicKeyPq = OhttpRelayWeightsMlDsaKey.parse("\t$relay "),
            )
        assertEquals(ed, padded.signingPublicKeyV2Ed25519?.encoded)
        assertEquals(1L, padded.signingPublicKeyV2Ed25519?.generation)
        assertEquals(OhttpPqFloor.PQ1, padded.pqFloor)
        assertEquals(relay, padded.relayWeightsPublicKeyPq?.encoded)
        assertEquals(listOf(ed, pq, "", "", "pq1", relay), padded.postQuantumValues)
        val same =
            OhttpNetworkConfiguration(
                gatewayHost = mainnet.gatewayHost,
                relayUrl = mainnet.relayUrl,
                keysDnsName = mainnet.keysDnsName,
                signingPublicKey = mainnet.signingPublicKey,
                signingPublicKeyV2Ed25519 = OhttpEnvelopeV2Ed25519Key.parse(ed),
                signingPublicKeyPq = OhttpEnvelopeV2SlhDsaKey.parse(pq),
                minSigningGeneration = 1,
                pqFloor = OhttpPqFloor.PQ1,
                relayWeightsPublicKeyPq = OhttpRelayWeightsMlDsaKey.parse(relay),
            )
        assertEquals(same, padded)
        assertEquals(same.hashCode(), padded.hashCode())
        // Without the values (the constructor that needs no opt-in): equal to empty values, unequal to these.
        assertEquals(
            mainnet,
            OhttpNetworkConfiguration(
                gatewayHost = mainnet.gatewayHost,
                relayUrl = mainnet.relayUrl,
                keysDnsName = mainnet.keysDnsName,
                signingPublicKey = mainnet.signingPublicKey,
                signingPublicKeyV2Ed25519 = null,
            ),
        )
        assertFalse(mainnet == padded)
        val shown = padded.toString()
        listOf(ed, pq, relay).forEach { assertFalse(shown.contains(it), shown) }
        assertTrue(shown.contains("postQuantumValues=<5 set>"), shown)
        assertFalse(mainnet.toString().contains("postQuantumValues"))
        val withDirectory = OhttpConfiguration(mainnet = padded, testnet = null, envelopeV2StateDirectory = "/data/x")
        assertTrue(withDirectory.toString().contains("envelopeV2StateDirectory=<set>"))
        assertFalse(withDirectory == OhttpConfiguration(mainnet = padded, testnet = null))
    }

    @Test
    fun thePostQuantumKeysAndTheFloorAreCheckedWhereTheyAreCreated() {
        val hex = "ab".repeat(32)
        // A value of another form never becomes a key, and the message names the field, never the value.
        listOf("", hex, "ed25519::$hex", "ed25519:01:$hex", "ed25519:1:${hex}00", "slh-dsa-sha2-256s:1:$hex").forEach {
            val refused = assertFailsWith<IllegalArgumentException> { OhttpEnvelopeV2Ed25519Key.parse(it) }
            assertTrue(refused.message.orEmpty().startsWith("signingPublicKeyV2Ed25519:"))
            assertFalse(refused.message.orEmpty().contains(hex))
        }
        assertFailsWith<IllegalArgumentException> { OhttpEnvelopeV2SlhDsaKey.parse("ed25519:1:$hex") }
        assertFailsWith<IllegalArgumentException> { OhttpRelayWeightsMlDsaKey.parse("ml-dsa-87:1:$hex") }
        // Keys of different kinds are never equal, and none is shown.
        val key = OhttpEnvelopeV2Ed25519Key.parse("ed25519:2:$hex")
        assertEquals(key, OhttpEnvelopeV2Ed25519Key.parse(" ED25519:2:${hex.uppercase()}"))
        assertEquals(2L, key.generation)
        assertFalse(key.toString().contains(hex))
        // The floor has two values; any other name is refused.
        assertEquals(OhttpPqFloor.NONE, OhttpPqFloor.of(""))
        assertEquals(OhttpPqFloor.NONE, OhttpPqFloor.of("none"))
        assertEquals(OhttpPqFloor.PQ1, OhttpPqFloor.of("pq1"))
        listOf("pq-1", "pq2", "1").forEach { assertFailsWith<IllegalArgumentException> { OhttpPqFloor.of(it) } }
    }
}
