package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import io.ktor.client.HttpClient
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A download that requires Tor goes over Tor or fails, and does not change how the other downloads are routed.
 * Nothing here reaches the network: the Tor providers fail before a request is made.
 */
class SaplingParamFetcherTorTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var torAttempts = 0
    private val failingTor: suspend () -> HttpClient = {
        torAttempts++
        throw IOException("Tor unavailable")
    }

    private fun tool(files: List<SaplingParameters>): SaplingParamTool =
        SaplingParamTool(SaplingParamToolProperties(files, folder.root, folder.root))

    private fun missingParams() =
        listOf(SaplingParameters(folder.root, SaplingParamTool.SPEND_PARAM_FILE_NAME, 1L, "unused"))

    @Test
    fun aFailedTorDownloadDoesNotFallBackToADirectOne() =
        runBlocking {
            val tool = tool(missingParams())
            val fetcher =
                SaplingParamFetcher(
                    saplingParamTool = tool,
                    backend = mock(TypesafeBackend::class.java),
                    requiredTorHttpClientProvider = failingTor
                )

            assertFailsWith<TransactionEncoderException.FetchParamsException> {
                fetcher.forceDownload(requireTor = true)
            }

            assertTrue(torAttempts > 0)
            assertSame(failingTor, tool.torHttpClientProvider)
            assertEquals(
                emptyList(),
                folder.root
                    .listFiles()
                    .orEmpty()
                    .toList<File>()
            )
        }

    @Test
    fun anOrdinaryDownloadKeepsTheGlobalRoutingAfterOneThatRequiredTor() =
        runBlocking {
            File(folder.root, SaplingParamTool.SPEND_PARAM_FILE_NAME).createNewFile()
            File(folder.root, SaplingParamTool.OUTPUT_PARAM_FILE_NAME).createNewFile()
            val tool = tool(emptyList())
            val fetcher =
                SaplingParamFetcher(
                    saplingParamTool = tool,
                    backend = mock(TypesafeBackend::class.java),
                    requiredTorHttpClientProvider = failingTor
                )

            fetcher.forceDownload(requireTor = true)
            assertSame(failingTor, tool.torHttpClientProvider)

            fetcher.forceDownload()
            assertNull(tool.torHttpClientProvider)
        }

    @Test
    fun aDownloadThatRequiresTorFailsWithoutATorProvider() =
        runBlocking<Unit> {
            val fetcher = SaplingParamFetcher(tool(missingParams()), mock(TypesafeBackend::class.java))

            assertFailsWith<IllegalStateException> { fetcher.forceDownload(requireTor = true) }
        }
}
