package com.phoneuse.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import com.phoneuse.security.SecretBox
import com.phoneuse.today.TodayCorner
import com.phoneuse.today.TodayKind
import com.phoneuse.today.TodayLayout
import com.phoneuse.today.TodaySlot
import com.phoneuse.today.previewPlacement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TodayLayoutSettingsTest {
    private val prefs = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        private val lock = Mutex()
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
            lock.withLock { transform(data.value).also { data.value = it } }
    }
    private val secrets = object : SecretBox {
        override fun seal(plain: String) = plain
        override fun open(sealed: String) = sealed
    }
    private val initial = TodayLayout(listOf(TodaySlot(TodayKind.SPENDING, 0, 0, 4)))
    private fun reopen() = SettingsStore(prefs, secrets)

    @Test fun stockUntilFirstChangeThenAllHiddenSurvivesReopening() = runBlocking {
        val settings = reopen()
        assertNull(settings.todayLayout.first())
        settings.updateTodayLayout(initial) { it }
        assertNull(reopen().todayLayout.first())
        settings.updateTodayLayout(initial) { it.remove(TodayKind.SPENDING) }
        assertEquals(TodayLayout(emptyList()), reopen().todayLayout.first())
    }

    @Test fun movingEventsToTheFirstRowSurvivesReopeningAndExplicitRemovalHidesOnlyTheRemovedTile() = runBlocking {
        val stock = TodayLayout.default(wide = false)
        val events = stock.slots.single { it.kind == TodayKind.EVENTS }
        val preview = requireNotNull(stock.previewPlacement(events, events.copy(row = 0)))
        reopen().updateTodayLayout(stock) { it.applyPlacement(stock, preview) }
        val saved = requireNotNull(reopen().todayLayout.first())
        assertEquals(events.copy(row = 0), saved.slots.first())
        assertEquals(TodayKind.entries.toSet(), saved.slots.map { it.kind }.toSet())
        assertEquals(preview, saved)

        reopen().updateTodayLayout(stock) { it.remove(TodayKind.PARCELS) }
        assertEquals(preview.remove(TodayKind.PARCELS), reopen().todayLayout.first())
    }

    @Test fun concurrentEditsFromTwoScreensBothUseTheLatestLayout() = runBlocking {
        listOf(TodayKind.EVENTS, TodayKind.ALARM).map { kind ->
            async(Dispatchers.Default) { reopen().updateTodayLayout(initial) { it.put(kind, 2) } }
        }.awaitAll()
        val slots = reopen().todayLayout.first()!!.slots
        assertEquals(setOf(TodayKind.EVENTS, TodayKind.ALARM, TodayKind.SPENDING), slots.map { it.kind }.toSet())
        assertEquals(listOf(0 to 0, 1 to 0, 1 to 2), slots.map { it.row to it.col })
    }

    @Test fun cornerResizeSurvivesReopeningAndAnOlderDragCannotOverwriteIt() = runBlocking {
        val original = initial.slots.single()
        val resized = original.resized(TodayCorner.BOTTOM_RIGHT, -1, 1)
        reopen().updateTodayLayout(initial) { it.place(original, resized) }
        reopen().updateTodayLayout(initial) { it.place(original, original.copy(row = 3)) }
        assertEquals(listOf(TodaySlot(TodayKind.SPENDING, 0, 0, 3, 2)), reopen().todayLayout.first()!!.slots)
    }

    @Test fun aDamagedPreferenceKeepsPrivateCardsHiddenAndCanBeReplaced() = runBlocking {
        prefs.edit { it[intPreferencesKey("today_layout")] = 1 }
        val settings = reopen()
        assertEquals(TodayLayout(emptyList()), settings.todayLayout.first())
        settings.updateTodayLayout(initial) { it.put(TodayKind.ALARM, 2) }
        assertEquals(listOf(TodaySlot(TodayKind.ALARM, 0, 0, 2)), reopen().todayLayout.first()!!.slots)
    }
}
