package com.deep.dive.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.deep.dive.security.SecretBox
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupCleanupTest {
    private class MemoryPrefs : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        private val lock = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = lock.withLock {
            transform(state.value).also { state.value = it }
        }
    }

    private class NoOpBox : SecretBox {
        override fun seal(plain: String): String = plain
        override fun open(sealed: String): String = sealed
    }

    @Test
    fun retiredCleanupRunsOnceAndSkipsSubsequentStarts() = runBlocking {
        val prefs = MemoryPrefs()
        val settings = SettingsStore(prefs, NoOpBox())
        val retiredSecret = stringPreferencesKey("secret_claude_api_key")
        val retiredPref = booleanPreferencesKey("read_aloud")
        prefs.edit {
            it[retiredSecret] = "sealed-old"
            it[retiredPref] = true
        }

        var extraRuns = 0
        assertTrue(settings.runRetiredCleanupOnce { extraRuns++ })
        assertEquals(1, extraRuns)
        assertNull(prefs.data.first()[retiredSecret])
        assertNull(prefs.data.first()[retiredPref])

        // Subsequent cold start skips cleanup completely.
        assertFalse(settings.runRetiredCleanupOnce { extraRuns++ })
        assertEquals(1, extraRuns)
    }

    @Test
    fun retiredCleanupRetriesWhenExtraFails() = runBlocking {
        val prefs = MemoryPrefs()
        val settings = SettingsStore(prefs, NoOpBox())
        var attempts = 0
        val failed = runCatching {
            settings.runRetiredCleanupOnce {
                attempts++
                throw IllegalStateException("disk busy")
            }
        }
        assertTrue(failed.isFailure)
        assertEquals(1, attempts)

        // Because cleanup_version was not persisted on failure, next start retries and succeeds.
        assertTrue(settings.runRetiredCleanupOnce { attempts++ })
        assertEquals(2, attempts)
        assertFalse(settings.runRetiredCleanupOnce { attempts++ })
        assertEquals(2, attempts)
    }

    @Test
    fun distinctUntilChangedSuppressesUnrelatedPreferenceEdits() = runBlocking {
        val prefs = MemoryPrefs()
        val settings = SettingsStore(prefs, NoOpBox())
        val seenAppearance = mutableListOf<Pair<ThemeMode, FontSize>>()
        val seenFast = mutableListOf<Boolean>()
        val job1 = launch { settings.appearance.collect { seenAppearance += it } }
        val job2 = launch { settings.fastMode.collect { seenFast += it } }

        // Let initial values emit, then mutate unrelated preferences.
        while (seenAppearance.isEmpty() || seenFast.isEmpty()) kotlinx.coroutines.yield()
        settings.setWebSearch(false)
        settings.setAutoRemember(false)
        settings.markNotificationsAsked()
        kotlinx.coroutines.yield()

        assertEquals(listOf(ThemeMode.SYSTEM to FontSize.DEFAULT), seenAppearance)
        assertEquals(listOf(SettingsStore.DEFAULT_FAST_MODE), seenFast)

        // Changing a watched preference still emits cleanly.
        settings.setThemeMode(ThemeMode.DARK)
        while (seenAppearance.size < 2) kotlinx.coroutines.yield()
        assertEquals(ThemeMode.DARK to FontSize.DEFAULT, seenAppearance.last())

        job1.cancel()
        job2.cancel()
    }
}
