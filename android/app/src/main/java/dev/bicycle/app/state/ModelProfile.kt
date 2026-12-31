package dev.bicycle.app.state

import androidx.annotation.StringRes
import dev.bicycle.app.R

/**
 * Presentation-only view of a raw GGUF model id.
 *
 * `state.json` only stores ids like `qwen2.5-1.5b-instruct-q4_k_m`, so the
 * human-readable name, quantization and family note are derived here instead
 * of duplicating the router's model catalog on the phone.
 */
data class ModelProfile(
    val displayName: String,
    /** Quantization parsed from the id suffix, e.g. "Q4_K_M"; empty when unknown. */
    val quant: String,
    /** Short note about the model family, e.g. "Qwen series"; null when unknown. */
    @param:StringRes val familyNoteRes: Int?,
)

/** Trailing quantization marker: q4_k_m, q8_0, iq4_xs, bf16, f16, f32… */
private val QUANT_SUFFIX = Regex(
    "-((?:i?q\\d+(?:_[a-z0-9]+)+)|(?:bf16|f16|f32))$",
    RegexOption.IGNORE_CASE,
)

/** A "1.5b"/"7b"-style size token inside the id. */
private val PARAM_SIZE = Regex("(\\d+(?:\\.\\d+)?)b\\b")

private val FAMILY_NOTES = listOf(
    "qwen" to R.string.model_family_qwen,
    "gemma" to R.string.model_family_gemma,
    "llama" to R.string.model_family_llama,
    "phi" to R.string.model_family_phi,
    "deepseek" to R.string.model_family_deepseek,
    "minicpm" to R.string.model_family_minicpm,
    "mistral" to R.string.model_family_mistral,
)

fun profileOf(id: String): ModelProfile {
    val quantMatch = QUANT_SUFFIX.find(id)
    val base = if (quantMatch != null) id.substring(0, quantMatch.range.first) else id
    val displayName = base
        .split('-')
        .filter { it.isNotBlank() }
        .map { token ->
            when (token.lowercase()) {
                "it", "instruct" -> "Instruct"
                "chat" -> "Chat"
                "gguf" -> "GGUF"
                else -> token.replaceFirstChar { it.titlecase() }
            }
        }
        .joinToString(" ")
        .let { name -> PARAM_SIZE.replace(name) { it.groupValues[1] + "B" } }
        .ifBlank { id }

    return ModelProfile(
        displayName = displayName,
        quant = quantMatch?.groupValues?.get(1)?.uppercase() ?: "",
        familyNoteRes = FAMILY_NOTES
            .firstOrNull { id.startsWith(it.first, ignoreCase = true) }
            ?.second,
    )
}
