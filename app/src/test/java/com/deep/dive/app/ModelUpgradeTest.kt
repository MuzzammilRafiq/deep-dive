package com.deep.dive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelUpgradeTest {
    @Test fun picksTheHighestVersionOfTheSameFamily() {
        val listed = listOf("gpt-6-luna", "gpt-6.1-terra", "gpt-6.2-terra", "gpt-6.2-terra-mini", "gpt-6.1-sol")
        assertEquals("gpt-6.2-terra", ModelUpgrade.newest("gpt-6.1-terra", listed))
    }

    @Test fun aWholeNumberAboveBeatsAPointRelease() {
        assertEquals("gpt-7-terra", ModelUpgrade.newest("gpt-6.1-terra", listOf("gpt-6.9-terra", "gpt-7-terra", "gpt-6.1-terra")))
    }

    @Test fun geminiKeepsItsTier() {
        val listed = listOf("gemini-3-flash", "gemini-4-pro", "gemini-3.5-flash", "gemini-3.5-flash-lite")
        assertEquals("gemini-3.5-flash", ModelUpgrade.newest("gemini-3-flash", listed))
        assertEquals("gemini-4-pro", ModelUpgrade.newest("gemini-3-pro", listed))
    }

    @Test fun datesAreNotVersions() {
        // A dated snapshot of the same version is not newer, and "0709" is a date, not version 709.
        assertNull(ModelUpgrade.newest("gpt-6.1-terra", listOf("gpt-6.1-terra-2026-10-01", "gpt-6.1-terra-20261001")))
        assertEquals("gemini-3.1-pro", ModelUpgrade.newest("gemini-3-pro", listOf("gemini-3-pro-0709", "gemini-3.1-pro", "gemini-3-pro-preview")))
        assertEquals("gemini-4-pro", ModelUpgrade.newest("gemini-3-pro", listOf("gemini-3-pro-0709", "gemini-4-pro")))
    }

    @Test fun previewsAndOtherVariantsAreAnotherFamily() {
        assertNull(ModelUpgrade.newest("gpt-6.1-terra", listOf("gpt-6.3-terra-preview", "gpt-7-terra-mini", "gpt-7-sol")))
    }

    @Test fun nothingNewerMeansNull() {
        assertNull(ModelUpgrade.newest("gpt-6.1-terra", listOf("gpt-6-terra", "gpt-6.1-terra")))
        assertNull(ModelUpgrade.newest("gpt-6.1-terra", emptyList()))
        // An alias without a number already follows the newest on the provider's side.
        assertNull(ModelUpgrade.newest("gemini-flash-latest", listOf("gemini-flash-latest", "gemini-3-flash")))
    }

    @Test fun geminiIdsMayCarryTheModelsPrefix() {
        assertEquals("models/gemini-3.5-flash", ModelUpgrade.newest("gemini-3-flash", listOf("models/gemini-3-flash", "models/gemini-3.5-flash")))
    }

    @Test fun hugeNumericTokenDoesNotThrowNumberFormatException() {
        assertNull(ModelUpgrade.newest("gpt-6-sol", listOf("gpt-99999999999999999999-sol", "gpt-6-sol")))
    }
}
