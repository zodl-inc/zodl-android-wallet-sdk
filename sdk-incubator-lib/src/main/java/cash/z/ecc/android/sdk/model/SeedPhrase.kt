package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.bip39.Mnemonics
import cash.z.ecc.android.bip39.toSeed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Consider using ImmutableList here
data class SeedPhrase(
    val split: List<String>
) {
    init {
        require(split.size in SUPPORTED_WORD_COUNTS) {
            "Seed phrase must split into 12, 18, or 24 words but was ${split.size}"
        }
    }

    // For security, intentionally override the toString method to reduce risk of accidentally logging secrets
    override fun toString() = "SeedPhrase"

    fun joinToString() = split.joinToString(DEFAULT_DELIMITER)

    suspend fun toByteArray() = withContext(Dispatchers.IO) { Mnemonics.MnemonicCode(joinToString()).toSeed() }

    companion object {
        const val SEED_PHRASE_SIZE = 24

        private val SUPPORTED_WORD_COUNTS = setOf(12, 18, SEED_PHRASE_SIZE)

        const val DEFAULT_DELIMITER = " "

        fun new(phrase: String) = SeedPhrase(phrase.split(DEFAULT_DELIMITER))
    }
}
