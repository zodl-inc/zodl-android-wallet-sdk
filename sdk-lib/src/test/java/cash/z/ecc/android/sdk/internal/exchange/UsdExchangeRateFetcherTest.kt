package cash.z.ecc.android.sdk.internal.exchange

import cash.z.ecc.android.sdk.internal.model.LazyTorClient
import cash.z.ecc.android.sdk.model.FetchFiatCurrencyResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UsdExchangeRateFetcherTest {
    private fun TestScope.fetcher(fetch: suspend (Long) -> BigDecimal) =
        UsdExchangeRateFetcher(
            isolatedTorClient = LazyTorClient { error("no Tor client in this test") },
            startTor = {},
            fetchRate = fetch,
            nowMillis = { currentTime }
        )

    @Test
    fun a_failed_attempt_is_retried() =
        runTest {
            var calls = 0
            val result =
                fetcher {
                    calls++
                    if (calls < 3) error("exchange unreachable") else BigDecimal("42.5")
                }()

            assertIs<FetchFiatCurrencyResult.Success>(result)
            assertEquals(42.5, result.currencyConversion.priceOfZec)
            assertEquals(3, calls)
        }

    @Test
    fun it_gives_up_after_the_last_attempt() =
        runTest {
            var calls = 0
            val result =
                fetcher {
                    calls++
                    error("exchange unreachable")
                }()

            assertIs<FetchFiatCurrencyResult.Error>(result)
            assertEquals(UsdExchangeRateFetcher.MAX_ATTEMPTS, calls)
        }

    @Test
    fun the_attempts_share_one_overall_deadline() =
        runTest {
            val timeouts = mutableListOf<Long>()
            val result =
                fetcher { timeoutMs ->
                    timeouts += timeoutMs
                    // A native call that runs out its whole deadline.
                    delay(timeoutMs)
                    error("timed out")
                }()

            assertIs<FetchFiatCurrencyResult.Error>(result)
            assertTrue(currentTime <= UsdExchangeRateFetcher.OVERALL_DEADLINE_MS, "took $currentTime ms")
            assertEquals(UsdExchangeRateFetcher.ATTEMPT_DEADLINE_MS, timeouts.first())
            // The second attempt gets what is left, never a full attempt past the deadline.
            val spent = timeouts.sum() + UsdExchangeRateFetcher.INITIAL_BACKOFF_MS
            assertTrue(spent <= UsdExchangeRateFetcher.OVERALL_DEADLINE_MS, "spent $spent ms")
        }

    @Test
    fun no_attempt_starts_once_the_deadline_has_passed() =
        runTest {
            // A wall clock that jumps past the whole deadline during the first backoff (the device
            // slept): the next attempt must not run, since `<= 0` would mean no deadline at all.
            val timeouts = mutableListOf<Long>()
            val result =
                UsdExchangeRateFetcher(
                    isolatedTorClient = LazyTorClient { error("no Tor client in this test") },
                    startTor = {},
                    fetchRate = { timeoutMs ->
                        timeouts += timeoutMs
                        error("exchange unreachable")
                    },
                    // The attempt fails at once (virtual time 0); any later reading is past the deadline.
                    nowMillis = {
                        if (currentTime == 0L) 0L else currentTime + UsdExchangeRateFetcher.OVERALL_DEADLINE_MS
                    }
                )()

            assertIs<FetchFiatCurrencyResult.Error>(result)
            assertEquals(listOf(UsdExchangeRateFetcher.ATTEMPT_DEADLINE_MS), timeouts)
        }

    @Test
    fun starting_tor_is_not_counted_in_the_deadline() =
        runTest {
            val timeouts = mutableListOf<Long>()
            val result =
                UsdExchangeRateFetcher(
                    isolatedTorClient = LazyTorClient { error("no Tor client in this test") },
                    // A slow bootstrap.
                    startTor = { delay(UsdExchangeRateFetcher.OVERALL_DEADLINE_MS - 1) },
                    fetchRate = { timeoutMs ->
                        timeouts += timeoutMs
                        BigDecimal.ONE
                    },
                    nowMillis = { currentTime }
                )()

            assertIs<FetchFiatCurrencyResult.Success>(result)
            assertEquals(listOf(UsdExchangeRateFetcher.ATTEMPT_DEADLINE_MS), timeouts)
        }

    @Test
    fun a_failed_start_of_tor_is_reported_without_attempts() =
        runTest {
            var calls = 0
            val result =
                UsdExchangeRateFetcher(
                    isolatedTorClient = LazyTorClient { error("no Tor client in this test") },
                    startTor = { error("the network blocks Tor") },
                    fetchRate = {
                        calls++
                        BigDecimal.ONE
                    },
                    nowMillis = { currentTime }
                )()

            assertIs<FetchFiatCurrencyResult.Error>(result)
            assertEquals(0, calls)
        }

    @Test
    fun a_success_returns_at_once() =
        runTest {
            var calls = 0
            val result =
                fetcher {
                    calls++
                    BigDecimal.ONE
                }()

            assertIs<FetchFiatCurrencyResult.Success>(result)
            assertEquals(1, calls)
            assertEquals(0, currentTime)
        }
}
