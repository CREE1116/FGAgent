package io.github.fate_grand_automata.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/**
 * What the models are called, from `ai/models.json`. A model is known by what is in the file, so that a new file can never
 * be shown with the name of the one before it.
 */
class ModelBook(private val models: List<Model>) {
    /** @param date when it became this version, like 2026-12-27 */
    @Serializable
    data class Model(val model: String, val version: String, val date: String, val sha256: String) {
        val text get() = "$version · ${date.replace('-', '.')}"
    }

    /** `null` if nobody has written down which one it is */
    fun find(file: ByteArray): Model? {
        val sha = MessageDigest.getInstance("SHA-256").digest(file).joinToString("") { "%02x".format(it) }

        return models.find { it.sha256 == sha }
    }

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }

        /** @throws IllegalArgumentException if it is something else */
        fun parse(json: String) = ModelBook(JSON.decodeFromString<List<Model>>(json))
    }
}
