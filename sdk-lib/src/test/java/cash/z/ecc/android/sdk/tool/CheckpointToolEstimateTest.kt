package cash.z.ecc.android.sdk.tool

import cash.z.ecc.android.sdk.internal.model.Checkpoint
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class CheckpointToolEstimateTest {
    private val mainnet = bundledCheckpoints(ZcashNetwork.Mainnet)
    private val testnet = bundledCheckpoints(ZcashNetwork.Testnet)

    @Test
    fun bundled_checkpoints_start_at_sapling_and_their_times_increase_with_height() {
        assertEquals(ZcashNetwork.Mainnet.saplingActivationHeight, mainnet.first().height)
        assertEquals(ZcashNetwork.Testnet.saplingActivationHeight, testnet.first().height)
        listOf(mainnet, testnet).forEach { checkpoints ->
            checkpoints.zipWithNext { older, newer -> assertTrue(older.epochSeconds < newer.epochSeconds) }
        }
    }

    @Test
    fun october_2021_is_far_above_sapling() =
        runTest {
            val date = Instant.parse("2021-10-01T00:00:00Z")
            val checkpoint = assertNotNull(mainnet.find(date))

            assertEquals(mainnet.last { it.time <= date }, checkpoint)
            assertTrue(checkpoint.height >= BlockHeight(1_400_000))
        }

    @Test
    fun every_bundled_checkpoint_is_found_from_its_own_time_on() =
        runTest {
            listOf(mainnet, testnet).forEach { checkpoints ->
                checkpoints.forEachIndexed { index, checkpoint ->
                    assertEquals(checkpoints.getOrNull(index - 1), checkpoints.find(checkpoint.time - 1.seconds))
                    assertEquals(checkpoint, checkpoints.find(checkpoint.time))
                    assertEquals(checkpoint, checkpoints.find(checkpoint.time + 1.seconds))
                }
            }
        }

    @Test
    fun only_a_few_files_are_loaded() =
        runTest {
            val maxLoads = Int.SIZE_BITS - mainnet.size.countLeadingZeroBits()

            listOf(mainnet.first(), mainnet[mainnet.size / 2], mainnet.last()).forEach { checkpoint ->
                var loads = 0
                mainnet.find(checkpoint.time) { loads++ }
                assertTrue(loads <= maxLoads, "$loads loads for ${checkpoint.height}")
            }
        }

    @Test
    fun a_malformed_file_falls_back_to_the_next_older_one() =
        runTest {
            mainnet.drop(1).forEachIndexed { olderIndex, malformed ->
                val older = mainnet[olderIndex]

                assertEquals(older, mainnet.find(malformed.time - 1.seconds, malformed))
                assertEquals(older, mainnet.find(malformed.time, malformed))
            }
        }

    private suspend fun List<Checkpoint>.find(
        date: Instant,
        malformed: Checkpoint? = null,
        onLoad: () -> Unit = {}
    ): Checkpoint? {
        val byFileName = associateBy { "${it.height.value}.json" }
        return CheckpointTool.findLastCheckpointNotAfter(date, byFileName.keys.reversed()) { files ->
            onLoad()
            files.firstNotNullOf { file -> byFileName.getValue(file).takeIf { it != malformed } }
        }
    }

    private val Checkpoint.time get() = Instant.fromEpochSeconds(epochSeconds)

    /**
     * The bundled checkpoints from the oldest, without their tree states. `org.json` is only a stub in JVM tests.
     */
    private fun bundledCheckpoints(network: ZcashNetwork): List<Checkpoint> =
        File("src/main/assets/${CheckpointTool.checkpointDirectory(network)}")
            .listFiles()!!
            .map { file ->
                Checkpoint(
                    height = CheckpointTool.checkpointHeightFromFilename(file.name),
                    hash = "",
                    epochSeconds = TIME.find(file.readText())!!.groupValues[1].toLong(),
                    saplingTree = "",
                    orchardTree = "",
                    ironwoodTree = null
                )
            }.sortedBy { it.height.value }
}

private val TIME = Regex("\"time\":\\s*\"?(\\d+)")
