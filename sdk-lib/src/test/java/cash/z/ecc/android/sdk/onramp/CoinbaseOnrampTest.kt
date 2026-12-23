package cash.z.ecc.android.sdk.onramp

import cash.z.ecc.android.sdk.internal.model.JniCoinbaseOnrampAnswer
import co.electriccoin.lightwallet.client.OhttpHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoinbaseOnrampApi::class, InternalCoinbaseOnrampApi::class)
class CoinbaseOnrampTest {
    @Test
    fun alias_host_must_be_a_plain_host_name() {
        assertTrue(CoinbaseOnramp.isHostName("onramp.example.com"))
        assertTrue(CoinbaseOnramp.isHostName("a-b.example"))
        listOf(
            "",
            "example",
            "https://onramp.example.com",
            "onramp.example.com:443",
            "onramp.example.com/v1",
            "Onramp.example.com",
            "-a.example.com",
            "a..example.com",
            "onramp.example.com.",
        ).forEach { assertFalse(CoinbaseOnramp.isHostName(it), it) }
    }

    @Test
    fun a_session_answer_becomes_a_session() {
        val session =
            CoinbaseOnramp.sessionOf(
                JniCoinbaseOnrampAnswer(0, "https://pay.coinbase.com/buy/select-asset?sessionToken=t", 1_700_000_300),
                emptyList()
            )
        assertEquals("https://pay.coinbase.com/buy/select-asset?sessionToken=t", session.url)
        assertEquals(1_700_000_300, session.expiresAtEpochSeconds)
        assertFalse(session.toString().contains("sessionToken"))
    }

    @Test
    fun refusals_become_typed_exceptions() {
        fun refusal(
            code: Int,
            headers: List<Pair<String, String>> = emptyList()
        ) = assertFailsWith<CoinbaseOnrampException> {
            CoinbaseOnramp.sessionOf(JniCoinbaseOnrampAnswer(code, null, 0), headers)
        }

        assertTrue(refusal(1) is CoinbaseOnrampException.Rejected)
        assertTrue(refusal(2) is CoinbaseOnrampException.Rejected)
        assertTrue(refusal(3) is CoinbaseOnrampException.InvalidSignature)
        assertTrue(refusal(4) is CoinbaseOnrampException.Unavailable)
        assertTrue(refusal(6) is CoinbaseOnrampException.Upstream)
        assertTrue(refusal(7) is CoinbaseOnrampException.MalformedAnswer)
        val limited = refusal(5, listOf("Retry-After" to "60")) as CoinbaseOnrampException.RateLimited
        assertEquals(60L, limited.retryAfterSeconds)
        val noHint = refusal(5, listOf("retry-after" to "Wed, 21 Oct 2015 07:28:00 GMT"))
        assertNull((noHint as CoinbaseOnrampException.RateLimited).retryAfterSeconds)
        // Digits of another script are not seconds.
        val arabic = refusal(5, listOf("retry-after" to "\u0666\u0660"))
        assertNull((arabic as CoinbaseOnrampException.RateLimited).retryAfterSeconds)
    }

    @Test
    fun availability_refusals_are_typed() {
        fun refusal(status: Int) = CoinbaseOnramp.refusalOfAvailability(OhttpHttpClient.Response(status, ByteArray(0)))
        assertTrue(refusal(403) is CoinbaseOnrampException.Unavailable)
        assertTrue(refusal(503) is CoinbaseOnrampException.Unavailable)
        assertTrue(refusal(429) is CoinbaseOnrampException.RateLimited)
        assertNull(refusal(200))
        assertNull(refusal(500))
    }

    @Test
    fun nothing_prints_the_request_or_the_url() {
        val request = CoinbaseOnrampBuyRequest.new("""{"address":"t1secret"}""")
        assertFalse(request.toString().contains("t1secret"))
        val answer = JniCoinbaseOnrampAnswer(0, "https://pay.coinbase.com/x?sessionToken=t", 1)
        assertFalse(answer.toString().contains("sessionToken"))
    }

    @Test
    fun availability_is_per_country() {
        val availability = CoinbaseOnrampAvailability(setOf("US", "GB"))
        assertTrue(availability.offersBuy("us"))
        assertTrue(availability.offersBuy("GB"))
        assertFalse(availability.offersBuy("DE"))
        assertFalse(CoinbaseOnrampAvailability(emptySet()).offersBuy("US"))
    }
}
