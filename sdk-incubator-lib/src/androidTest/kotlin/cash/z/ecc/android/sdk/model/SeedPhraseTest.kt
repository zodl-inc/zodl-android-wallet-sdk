package cash.z.ecc.android.sdk.model

import androidx.test.filters.SmallTest
import cash.z.ecc.android.sdk.fixture.SeedPhraseFixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class SeedPhraseTest {
    @Test
    @SmallTest
    fun split_and_join() {
        val seedPhrase = SeedPhrase.new(SeedPhraseFixture.SEED_PHRASE)

        assertEquals(SeedPhraseFixture.SEED_PHRASE, seedPhrase.joinToString())
    }

    @Test
    @SmallTest
    fun acceptsSupportedRecoveryPhraseLengths() {
        for (length in listOf(12, 18, 24)) {
            val words = List(length) { "word" }
            assertEquals(words, SeedPhrase(words).split)
            assertEquals(words, SeedPhrase.new(words.joinToString(" ")).split)
        }
    }

    @Test
    @SmallTest
    fun rejectsUnsupportedRecoveryPhraseLengths() {
        for (length in listOf(0, 11, 15, 21, 25)) {
            assertThrows(IllegalArgumentException::class.java) {
                SeedPhrase(List(length) { "word" })
            }
        }
    }

    @Test
    @SmallTest
    fun security() {
        val seedPhrase = SeedPhraseFixture.new()
        seedPhrase.split.forEach {
            assertFalse(seedPhrase.toString().contains(it))
        }
    }
}
