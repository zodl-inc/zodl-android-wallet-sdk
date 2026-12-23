package co.electriccoin.lightwallet.client.internal

import co.electriccoin.lightwallet.client.OhttpCodec
import co.electriccoin.lightwallet.client.OhttpCodecRequest
import co.electriccoin.lightwallet.client.OhttpCodecResponse
import co.electriccoin.lightwallet.client.OhttpException
import co.electriccoin.lightwallet.client.OhttpSealedRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * The transport's part in the post-quantum client: every attempt of one call sealed under the suite of the
 * first, and the key configuration fetched from the URL and with the `Accept` value the codec names (the
 * version 2 envelope's when the gateway's network requires it).
 */
class OhttpTransportPostQuantumTest {
    @get:Rule
    val exampleGateways = ExampleGatewaysRule()

    private val sender = RecordingSender()
    private val codec = FakeOhttpCodec()
    private val request =
        OhttpCodecRequest(
            method = "GET",
            scheme = "https",
            authority = "example.zodl.com",
            path = "/test",
            headers = listOf("Accept" to "application/json"),
            body = ByteArray(0),
        )

    private fun transport(
        codec: OhttpCodec = this.codec,
        initialKey: ByteArray? = null,
    ) = OhttpTransport(
        relayUrl = "https://relay.test/relay",
        gatewayHost = "ohttp-gateway-testnet.example",
        codec = codec,
        sender = sender,
        initialKey = initialKey,
    )

    @Test
    fun `the retry after a freshness refusal is sealed under the suite of the first attempt`() {
        val ok = OhttpCodecResponse(200, emptyList(), emptyList(), byteArrayOf(2))
        codec.answers += listOf(freshnessRefusal(), ok)
        codec.sealSuite = OhttpSealedRequest.SUITE_HYBRID
        repeat(2) { sender.queuePost { "relay answer".toByteArray() } }

        runBlocking { transport(initialKey = ByteArray(33) { 7 }).roundTrip(request, 5_000) }

        assertEquals(listOf(OhttpSealedRequest.SUITE_UNPINNED, OhttpSealedRequest.SUITE_HYBRID), codec.sealedPins)
    }

    @Test
    fun `every call starts unpinned`() {
        codec.sealSuite = OhttpSealedRequest.SUITE_CLASSIC
        repeat(2) { sender.queuePost { "relay answer".toByteArray() } }
        val transport = transport(initialKey = ByteArray(33) { 7 })

        runBlocking {
            transport.roundTrip(request, 5_000)
            transport.roundTrip(request, 5_000)
        }

        assertEquals(listOf(OhttpSealedRequest.SUITE_UNPINNED, OhttpSealedRequest.SUITE_UNPINNED), codec.sealedPins)
    }

    @Test
    fun `the key configuration comes from the URL and with the Accept value the codec names`() {
        val versionTwo =
            object : OhttpCodec by codec {
                override fun keyConfigUrl(
                    gatewayHost: String,
                    relayUrl: String,
                ) = "https://relay.test/ohttp-configs/signed/v2"

                override fun keyFetchAccept(gatewayHost: String) = "application/octet-stream"
            }
        sender.queueGet { "envelope".toByteArray() }

        runBlocking { transport(codec = versionTwo).keyConfig() }

        val (url, headers, _) = sender.getCalls.single()
        assertEquals("https://relay.test/ohttp-configs/signed/v2", url)
        assertEquals("application/octet-stream", headers.single { it.first == "Accept" }.second)
        assertEquals(FakeOhttpCodec.PROFILE.keyFetchHeaders.size, headers.size)
    }

    @Test
    fun `a version 2 network reads its envelope from the DNS manifest and parts, never the version 1 record`() {
        val dns = FakeOhttpCodec(resolvers = arrayOf("https://doh-a.test/dns-query"))
        val assembled = mutableListOf<List<String>>()
        val versionTwo =
            object : OhttpCodec by dns {
                override fun dohV2ManifestUrl(
                    resolver: String,
                    gatewayHost: String,
                ) = "$resolver?name=pq.keys"

                override fun dohV2PartUrls(
                    resolver: String,
                    gatewayHost: String,
                    manifestBody: ByteArray,
                ) = listOf("$resolver?name=p0", "$resolver?name=p1").also {
                    assertEquals("manifest", String(manifestBody))
                }

                override fun dohV2Assemble(
                    gatewayHost: String,
                    manifestBody: ByteArray,
                    partBodies: List<ByteArray>,
                ): ByteArray {
                    assembled += partBodies.map { String(it) }
                    return "v2-envelope".toByteArray()
                }
            }
        sender.queueGet { throw OhttpException("relay down") }
        sender.queueGet { "manifest".toByteArray() }
        sender.queueGet { "part-0".toByteArray() }
        sender.queueGet { "part-1".toByteArray() }

        runBlocking { transport(codec = versionTwo).keyConfig() }

        assertEquals(
            listOf(
                "https://doh-a.test/dns-query?name=pq.keys",
                "https://doh-a.test/dns-query?name=p0",
                "https://doh-a.test/dns-query?name=p1",
            ),
            sender.getCalls.drop(1).map { it.first },
        )
        assertEquals(listOf(listOf("part-0", "part-1")), assembled)
        assertEquals("v2-envelope", String(dns.verified.single().second))
    }

    private fun freshnessRefusal() =
        OhttpCodecResponse(
            400,
            listOf(
                "content-type" to "text/plain",
                "Ohttp-Freshness" to "rejected",
            ),
            emptyList(),
            ByteArray(0),
        )
}
