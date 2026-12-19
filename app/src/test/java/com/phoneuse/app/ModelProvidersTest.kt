package com.phoneuse.app

import androidx.datastore.preferences.core.mutablePreferencesOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelProvidersTest {
    @Test fun fastModeAndWebSearchAreForTheChatGptPlan() {
        assertEquals(listOf(AuthMode.CHATGPT), AuthMode.entries.filter { ModelProviders.supportsWebSearch(it) })
        assertEquals(listOf(AuthMode.CHATGPT), AuthMode.entries.filter { ModelProviders.supportsFast(it) })
    }

    @Test fun astraIsOfferedWithTheChatGptPlan() {
        val presets = ModelProviders.presets(AuthMode.CHATGPT)
        assertTrue(presets.contains("gpt-6-astra"))
        assertTrue(presets.contains("gpt-6.1-terra"))
        assertEquals("gpt-6.2-sol", presets.first())
    }

    @Test fun aNewerListedModelBecomesTheDefaultUnlessOneWasPicked() {
        val prefs = mutablePreferencesOf()
        assertEquals("gpt-6.2-sol", ModelProviders.chosenModel(prefs, AuthMode.CHATGPT))
        val (default, light) = ModelProviders.upgrades(AuthMode.CHATGPT, listOf("gpt-6.2-sol", "gpt-6.3-sol", "gpt-6.2-terra", "gpt-6-luna", "gpt-7-luna"))
        assertEquals("gpt-6.3-sol", default)
        assertEquals("gpt-7-luna", light)
        prefs[ModelProviders.autoPref(AuthMode.CHATGPT)] = default!!
        prefs[ModelProviders.autoLightPref(AuthMode.CHATGPT)] = light!!
        assertEquals("gpt-6.3-sol", ModelProviders.chosenModel(prefs, AuthMode.CHATGPT))
        assertEquals("gpt-7-luna", ModelProviders.routineModel(prefs, AuthMode.CHATGPT, light = true))
        prefs[ModelProviders.modelPref(AuthMode.CHATGPT)] = "gpt-6-astra"
        assertEquals("gpt-6-astra", ModelProviders.chosenModel(prefs, AuthMode.CHATGPT))
    }

    // The default moved from Terra to Sol: a Terra upgrade saved by an older version must not keep people on Terra.
    @Test fun aSavedUpgradeFromAnotherFamilyIsIgnored() {
        val prefs = mutablePreferencesOf()
        prefs[ModelProviders.autoPref(AuthMode.CHATGPT)] = "gpt-6.2-terra"
        assertEquals("gpt-6.2-sol", ModelProviders.chosenModel(prefs, AuthMode.CHATGPT))
        prefs[ModelProviders.autoPref(AuthMode.CHATGPT)] = "gpt-6.1-sol"
        assertEquals("gpt-6.2-sol", ModelProviders.chosenModel(prefs, AuthMode.CHATGPT))
        prefs[ModelProviders.autoLightPref(AuthMode.CHATGPT)] = "gpt-7-terra"
        assertEquals(SettingsStore.ROUTINE_LIGHT_MODEL, ModelProviders.routineModel(prefs, AuthMode.CHATGPT, light = true))
    }

    @Test fun aModelPickedByHandStaysEvenIfItIsTerra() {
        val prefs = mutablePreferencesOf()
        prefs[ModelProviders.modelPref(AuthMode.CHATGPT)] = "gpt-6.1-terra"
        assertEquals("gpt-6.1-terra", ModelProviders.chosenModel(prefs, AuthMode.CHATGPT))
    }

    @Test fun geminiHasItsOwnModelAndNoLightOne() {
        val prefs = mutablePreferencesOf()
        prefs[ModelProviders.modelPref(AuthMode.CHATGPT)] = "gpt-6.1-terra"
        assertEquals(ModelProviders.GEMINI_DEFAULT, ModelProviders.chosenModel(prefs, AuthMode.GEMINI))
        assertEquals(null, ModelProviders.lightModel(prefs, AuthMode.GEMINI))
    }

    @Test fun geminiModelsThatCannotChatAreLeftOut() {
        for (id in listOf("gemini-flash-latest", "gemini-3-pro")) assertTrue(id, ModelProviders.chatCapable(id))
        for (id in listOf("gemini-embedding-001", "imagen-4", "gemini-3-flash-image", "veo-3", "gemini-3-flash-tts", "gemini-live-3"))
            assertFalse(id, ModelProviders.chatCapable(id))
    }
}
