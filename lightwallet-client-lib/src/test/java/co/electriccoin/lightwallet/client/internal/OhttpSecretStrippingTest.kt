package co.electriccoin.lightwallet.client.internal

import org.junit.Assert.assertEquals
import org.junit.Test

class OhttpSecretStrippingTest {
    @Test
    fun `stripSecretsForGateway removes Authorization for near_zodl_com`() {
        val headers =
            listOf(
                "Content-Type" to "application/json",
                "Authorization" to "Bearer secret-token",
                "Accept" to "application/json",
            )
        val logged = mutableListOf<String>()
        val stripped = stripSecretsForGateway("near.zodl.com", headers) { logged.add(it) }

        assertEquals(2, stripped.size)
        assertEquals("Content-Type", stripped[0].first)
        assertEquals("Accept", stripped[1].first)
        assertEquals(1, logged.size)
        assert(logged[0].contains("Authorization"))
        assert(logged[0].contains("near.zodl.com"))
    }

    @Test
    fun `stripSecretsForGateway removes X-CMC_PRO_API_KEY for cmc_zodl_com`() {
        val headers =
            listOf(
                "Accept" to "application/json",
                "X-CMC_PRO_API_KEY" to "secret-key-12345",
            )
        val logged = mutableListOf<String>()
        val stripped = stripSecretsForGateway("cmc.zodl.com", headers) { logged.add(it) }

        assertEquals(1, stripped.size)
        assertEquals("Accept", stripped[0].first)
        assertEquals(1, logged.size)
        assert(logged[0].contains("X-CMC_PRO_API_KEY"))
        assert(logged[0].contains("cmc.zodl.com"))
    }

    @Test
    fun `stripSecretsForGateway does not touch headers for non-secret-injecting hosts`() {
        val headers =
            listOf(
                "Content-Type" to "application/json",
                "Authorization" to "Bearer token",
                "X-CMC_PRO_API_KEY" to "key",
            )
        val logged = mutableListOf<String>()
        val stripped = stripSecretsForGateway("vote.zodl.com", headers) { logged.add(it) }

        assertEquals(3, stripped.size)
        assertEquals(0, logged.size)
    }

    @Test
    fun `stripSecretsForGateway handles headers without secrets`() {
        val headers =
            listOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
            )
        val logged = mutableListOf<String>()
        val stripped = stripSecretsForGateway("near.zodl.com", headers) { logged.add(it) }

        assertEquals(2, stripped.size)
        assertEquals(0, logged.size)
    }

    /**
     * HTTP header names are case-insensitive (RFC 9110 §5.1): a caller sending a
     * differently-cased variant of a secret header must still be caught.
     */
    @Test
    fun `stripSecretsForGateway strips secret headers regardless of casing`() {
        val headers =
            listOf(
                "content-type" to "application/json",
                "authorization" to "Bearer secret-token",
                "x-cmc_pro_api_key" to "secret-key",
            )
        val logged = mutableListOf<String>()
        val stripped = stripSecretsForGateway("near.zodl.com", headers) { logged.add(it) }

        assertEquals(1, stripped.size)
        assertEquals("content-type", stripped[0].first)
        assertEquals(1, logged.size)
        assert(logged[0].contains("authorization"))
    }

    @Test
    fun `stripSecretsForGateway matches the gateway host case-insensitively`() {
        val headers = listOf("Authorization" to "Bearer secret-token", "Accept" to "application/json")
        val logged = mutableListOf<String>()
        val stripped = stripSecretsForGateway("NEAR.zodl.com", headers) { logged.add(it) }

        assertEquals(listOf("Accept"), stripped.map { it.first })
        assertEquals(1, logged.size)
    }

    @Test
    fun `stripSecretsForGateway removes both secrets when both present`() {
        val headers =
            listOf(
                "Authorization" to "Bearer token",
                "X-CMC_PRO_API_KEY" to "key",
                "Content-Type" to "application/json",
            )
        val logged = mutableListOf<String>()
        val stripped = stripSecretsForGateway("cmc.zodl.com", headers) { logged.add(it) }

        assertEquals(1, stripped.size)
        assertEquals("Content-Type", stripped[0].first)
        assertEquals(1, logged.size)
        assert(logged[0].contains("Authorization"))
        assert(logged[0].contains("X-CMC_PRO_API_KEY"))
    }

    @Test
    fun `stripSecretsForGateway removes x-api-key and Authorization for swapkit_zodl_com`() {
        val headers =
            listOf(
                "Content-Type" to "application/json",
                "x-api-key" to "swapkit-key",
                "Authorization" to "Bearer secret-token",
                "X-API-KEY" to "swapkit-key",
            )
        val logged = mutableListOf<String>()
        val stripped = stripSecretsForGateway("swapkit.zodl.com", headers) { logged.add(it) }

        assertEquals(listOf("Content-Type"), stripped.map { it.first })
        assertEquals(1, logged.size)
        assert(logged[0].contains("x-api-key"))
        assert(logged[0].contains("Authorization"))
        assert(logged[0].contains("swapkit.zodl.com"))
    }

    @Test
    fun `stripSecretsForGateway removes x-api-key for near_zodl_com and cmc_zodl_com`() {
        val headers = listOf("x-api-key" to "key", "Accept" to "application/json")
        for (host in listOf("near.zodl.com", "cmc.zodl.com")) {
            val logged = mutableListOf<String>()
            val stripped = stripSecretsForGateway(host, headers) { logged.add(it) }

            assertEquals(host, listOf("Accept"), stripped.map { it.first })
            assertEquals(host, 1, logged.size)
        }
    }

    @Test
    fun `stripSecretsForGateway keeps x-api-key for hosts that do not inject secrets`() {
        val headers = listOf("x-api-key" to "key", "Accept" to "application/json")
        val logged = mutableListOf<String>()
        val stripped = stripSecretsForGateway("vote.zodl.com", headers) { logged.add(it) }

        assertEquals(headers, stripped)
        assertEquals(0, logged.size)
    }
}
