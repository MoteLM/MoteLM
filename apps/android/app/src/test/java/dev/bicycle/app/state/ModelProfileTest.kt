package dev.bicycle.app.state

import dev.bicycle.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelProfileTest {
    @Test
    fun parsesPhiId() {
        val profile = profileOf("phi-4-mini-instruct-q4_k_m")
        assertEquals("Phi 4 Mini Instruct", profile.displayName)
        assertEquals("Q4_K_M", profile.quant)
        assertEquals(R.string.model_family_phi, profile.familyNoteRes)
    }

    @Test
    fun parsesQwenSizeToken() {
        val profile = profileOf("qwen2.5-1.5b-instruct-q4_k_m")
        assertEquals("Qwen2.5 1.5B Instruct", profile.displayName)
        assertEquals("Q4_K_M", profile.quant)
        assertEquals(R.string.model_family_qwen, profile.familyNoteRes)
    }

    @Test
    fun mapsItToInstruct() {
        assertEquals("Gemma 3 4B Instruct", profileOf("gemma-3-4b-it-q4_k_m").displayName)
    }

    @Test
    fun parsesSinglePartQuant() {
        val profile = profileOf("llama-3.2-3b-instruct-q8_0")
        assertEquals("Llama 3.2 3B Instruct", profile.displayName)
        assertEquals("Q8_0", profile.quant)
    }

    @Test
    fun keepsUnknownIdsReadable() {
        val profile = profileOf("mystery-model")
        assertEquals("Mystery Model", profile.displayName)
        assertEquals("", profile.quant)
        assertNull(profile.familyNoteRes)
    }
}
