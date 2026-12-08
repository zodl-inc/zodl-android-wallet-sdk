package co.electriccoin.lightwallet.client.internal

import co.electriccoin.lightwallet.client.OhttpCodecRequest
import co.electriccoin.lightwallet.client.OhttpEnvelopeStateException
import co.electriccoin.lightwallet.client.OhttpException
import co.electriccoin.lightwallet.client.OhttpVerifiedKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.SocketTimeoutException
import kotlin.test.assertFailsWith

/**
 * The key fetch of a transport with a relay list: the order of its sources is the codec's, and after a fetch
 * whose envelope gave no valid relay weights object while one is due, other relays are asked for the object alone.
 */
class OhttpTransportKeySourcesTest {
    @get:Rule
    val exampleGateways = ExampleGatewaysRule()

    // Relay names of this test class alone: the relay pauses are process-wide.
    private val relayA = "https://relay-sources-a.example/relay"
    private val relayB = "https://relay-sources-b.example/relay"
    private val relayC = "https://relay-sources-c.example/relay"

    private val sender = RecordingSender()
    private val codec = FakeOhttpCodec().apply { relayList = listOf(relayA, relayB, relayC) }

    private val request =
        OhttpCodecRequest(
            method = "GET",
            scheme = "https",
            authority = "example.com",
            path = "/test",
            headers = emptyList(),
            body = ByteArray(0),
        )

    private fun transport() =
        OhttpTransport(
            relayUrl = relayA,
            gatewayHost = "ohttp-gateway-testnet.example",
            codec = codec,
            sender = sender,
            initialKey = null,
        )

    @Test
    fun `the key fetch follows the codec's order of sources`() {
        // As the core's draw with version 2 relay weights on: another relay first, an excluded one left out.
        codec.keySourceOrder = listOf(relayC, relayA)
        sender.queueGet { throw OhttpException("Relay/gateway returned HTTP 503", 503) }
        sender.queueGet { "envelope".toByteArray() }

        runBlocking { transport().keyConfig() }

        assertEquals(
            listOf(
                "https://relay-sources-c.example/ohttp-configs/signed",
                "https://relay-sources-a.example/ohttp-configs/signed",
            ),
            sender.getCalls.map { it.first },
        )
    }

    @Test
    fun `a key fetch asks other relays for the relay weights object alone while one is due`() {
        // The core names the relays worth asking: the envelope gave no valid object and one is due.
        codec.weightsSources = listOf(relayA, relayB, relayC)
        codec.weightsTaken = false
        sender.queueGet { "envelope".toByteArray() }
        sender.queueGet { "weights-b".toByteArray() }
        sender.queueGet { throw SocketTimeoutException("no answer") }

        val key = runBlocking { transport().keyConfig() }

        // The key is the first source's; the two others were asked for the object alone, and a failure there
        // fails nothing.
        assertTrue(key.contentEquals(FakeOhttpCodec.KEY))
        assertEquals(
            listOf(
                "https://relay-sources-a.example/ohttp-configs/signed",
                "https://relay-sources-b.example/ohttp-configs/signed",
                "https://relay-sources-c.example/ohttp-configs/signed",
            ),
            sender.getCalls.map { it.first },
        )
        assertEquals(listOf("weights-b"), codec.weightsEnvelopes.map { String(it) })
        assertTrue(sender.getCalls.drop(1).all { it.third <= 2_000 })
    }

    @Test
    fun `no relay is asked for the relay weights object when none is due or one was just taken`() {
        sender.queueGet { "envelope".toByteArray() }
        runBlocking { transport().keyConfig() }
        assertEquals(1, sender.getCalls.size)

        // Due: the first other relay gives a valid object, so the next one is not asked.
        codec.weightsSources = listOf(relayB, relayC)
        sender.queueGet { "envelope".toByteArray() }
        sender.queueGet { "weights-b".toByteArray() }
        runBlocking { transport().keyConfig() }
        assertEquals(3, sender.getCalls.size)
        assertEquals(1, codec.weightsEnvelopes.size)
    }

    @Test
    fun `a failure of the envelope's state ends the key fetch at its first source`() {
        // The anti-rollback state refuses every source alike: only the app can repair it.
        val failing =
            FakeOhttpCodec(
                verify = { _, _, _ -> throw OhttpEnvelopeStateException("version 2 envelope state: storage") },
            ).apply { relayList = listOf(relayA, relayB, relayC) }
        val transport =
            OhttpTransport(
                relayUrl = relayA,
                gatewayHost = "ohttp-gateway-testnet.example",
                codec = failing,
                sender = sender,
                initialKey = null,
            )
        repeat(3) { sender.queueGet { "envelope".toByteArray() } }

        assertFailsWith<OhttpEnvelopeStateException> { runBlocking { transport.keyConfig() } }

        // The first relay alone was asked: no other relay, and no DNS resolver.
        assertEquals(
            listOf("https://relay-sources-a.example/ohttp-configs/signed"),
            sender.getCalls.map { it.first },
        )
    }

    @Test
    fun `a key fetch whose envelope gave a valid relay weights object asks no other relay`() {
        // The envelope itself decides, whatever the core would name: its key says the object was taken.
        val supplied =
            FakeOhttpCodec(
                verify = { _, _, now ->
                    OhttpVerifiedKey(
                        key = FakeOhttpCodec.KEY,
                        notAfter = now + 3_600,
                        network = "testnet",
                        weightsSupplied = true,
                    )
                },
            ).apply {
                relayList = listOf(relayA, relayB, relayC)
                weightsSources = listOf(relayB, relayC)
            }
        val transport =
            OhttpTransport(
                relayUrl = relayA,
                gatewayHost = "ohttp-gateway-testnet.example",
                codec = supplied,
                sender = sender,
                initialKey = null,
            )
        sender.queueGet { "envelope".toByteArray() }

        runBlocking { transport.keyConfig() }

        assertEquals(1, sender.getCalls.size)
        assertTrue(supplied.weightsEnvelopes.isEmpty())
    }

    @Test
    fun `a 429 on a fetch for the relay weights object alone pauses that relay`() {
        // Relays of this test alone: the pause it leaves is process-wide.
        val a = "https://relay-sources-429-a.example/relay"
        val b = "https://relay-sources-429-b.example/relay"
        val c = "https://relay-sources-429-c.example/relay"
        val limited = FakeOhttpCodec().apply { relayList = listOf(a, b, c) }
        limited.weightsSources = listOf(b, c)
        limited.weightsTaken = false
        val transport =
            OhttpTransport(
                relayUrl = a,
                gatewayHost = "ohttp-gateway-testnet.example",
                codec = limited,
                sender = sender,
                initialKey = null,
            )
        sender.queueGet { "envelope".toByteArray() }
        sender.queueGet { throw OhttpException("rate limited", 429, retryAfterSeconds = 30) }
        sender.queueGet { "weights-c".toByteArray() }

        // The 429 fails nothing: the key is the first source's, and the next relay is still asked.
        val key = runBlocking { transport.keyConfig() }
        assertTrue(key.contentEquals(FakeOhttpCodec.KEY))

        // The next key fetch passes over the paused relay, and asks one more in its place.
        sender.queueGet { "envelope".toByteArray() }
        sender.queueGet { "weights-c".toByteArray() }
        runBlocking { transport.keyConfig(forceRefresh = true) }

        assertEquals(
            listOf("a", "b", "c", "a", "c").map { "https://relay-sources-429-$it.example/ohttp-configs/signed" },
            sender.getCalls.map { it.first },
        )
    }

    @Test
    fun `the one relay of a network takes no post while it is excluded`() {
        val single = FakeOhttpCodec()
        val relay = checkNotNull(single.relayUrlFor("ohttp-gateway-testnet.example"))
        single.excludedRelays += relay
        val transport =
            OhttpTransport(
                relay,
                "ohttp-gateway-testnet.example",
                single,
                sender,
                initialKey = FakeOhttpCodec.KEY,
            )

        assertFailsWith<OhttpException> { runBlocking { transport.roundTrip(request, 10_000) } }
        assertTrue(sender.postCalls.isEmpty())

        // Permitted again (the object expired, or a newer one lists it): the post goes through.
        single.excludedRelays.clear()
        sender.queuePost { "answer".toByteArray() }
        runBlocking { transport.roundTrip(request, 10_000) }
        assertEquals(listOf(relay), sender.postCalls.map { it.first })
    }
}
