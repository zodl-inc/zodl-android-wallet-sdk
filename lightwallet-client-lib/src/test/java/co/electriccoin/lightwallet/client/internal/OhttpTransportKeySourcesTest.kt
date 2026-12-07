package co.electriccoin.lightwallet.client.internal

import co.electriccoin.lightwallet.client.OhttpCodecRequest
import co.electriccoin.lightwallet.client.OhttpException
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
