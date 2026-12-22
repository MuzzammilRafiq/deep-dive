package com.deep.dive.phone

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class CalendarToolTest {
    private class Source(var read: Boolean = true, var write: Boolean = true) : CalendarSource {
        val events = mutableListOf(
            CalendarEvent(1, "팀 회의", LocalDateTime.of(2026, 11, 3, 14, 0), LocalDateTime.of(2026, 11, 3, 15, 0), "3층", false),
            CalendarEvent(2, "점심", LocalDateTime.of(2026, 11, 3, 12, 0), LocalDateTime.of(2026, 11, 3, 13, 0), null, false),
        )
        val inserted = mutableListOf<CalendarEvent>()
        override fun canRead() = read
        override fun canWrite() = write
        override fun events(from: LocalDateTime, to: LocalDateTime): List<CalendarEvent> {
            if (!read) throw SecurityException("no")
            return events.filter { it.start < to && from < it.end }
        }

        override fun insert(title: String, start: LocalDateTime, end: LocalDateTime, location: String?, reminderMin: Int?, allDay: Boolean): Long? {
            if (!write) throw SecurityException("no")
            val e = CalendarEvent(100L + inserted.size, title, start, end, location, allDay)
            inserted += e
            events += e
            return e.id
        }
    }

    private val source = Source()
    private val tool = CalendarTool(source)
    private val asked = mutableListOf<String>()
    private suspend fun add(d: EventDraft, yes: Boolean = true) = tool.add(d) { asked += it; yes }
    private val draft = EventDraft("치과", "2026-11-03T14:30", "2026-11-03T15:30", "강남역", 30)

    @Test
    fun addAsksWithTheOverlapsAndThenSaves() = runBlocking {
        assertTrue(add(draft, yes = false) is PhoneReply.Cancelled)
        assertTrue(source.inserted.isEmpty())
        assertEquals(listOf("캘린더에 추가: '치과' 2026-11-03T14:30 – 2026-11-03T15:30\n겹치는 일정: 팀 회의 14:00–15:00"), asked)
        val saved = add(draft)
        assertTrue(saved.text, saved.text.startsWith("OK") && "팀 회의" in saved.text)
        assertEquals(listOf("치과"), source.inserted.map { it.title })
        assertEquals(LocalDateTime.of(2026, 11, 3, 14, 30), source.inserted[0].start)
        // The same event again is not asked about or saved twice.
        val again = add(draft)
        assertTrue(again.text, again.text.contains("이미"))
        assertEquals(1, source.inserted.size)
        assertEquals(2, asked.size)
    }

    @Test
    fun returnsPermissionNeededWhenDenied() = runBlocking {
        source.read = false
        val list = tool.list("2026-11-03", "2026-11-03")
        assertTrue(list.text, list.text.startsWith("권한 필요: 캘린더"))
        assertEquals(CalendarTool.READ_PERMISSIONS, (list as PhoneReply.PermissionNeeded).permissions)
        assertEquals(CalendarTool.PERMISSIONS, (add(draft) as PhoneReply.PermissionNeeded).permissions)
        // Read allowed but write not: the save asks too.
        source.read = true
        source.write = false
        assertTrue(add(draft) is PhoneReply.PermissionNeeded)
        assertTrue(source.inserted.isEmpty())
    }

    @Test
    fun listReturnsEventsOfTheRange() {
        val r = tool.list("2026-11-03", "2026-11-03")
        assertTrue(r.text, r is PhoneReply.Ok && r.text.contains("\"title\":\"점심\"") && r.text.contains("\"start\":\"2026-11-03T12:00\""))
        // Sorted by start.
        assertTrue(r.text.indexOf("점심") < r.text.indexOf("팀 회의"))
        assertTrue(tool.list("2026-11-04", "2026-11-04").text.startsWith("일정 없음"))
        assertTrue(tool.list("내일", "2026-11-04") is PhoneReply.Failed)
        assertTrue(tool.list("2026-11-05", "2026-11-04") is PhoneReply.Failed)
    }

    @Test
    fun allDayEndIsTheLastDayInclusive() = runBlocking {
        val trip = EventDraft("제주 여행", "2026-11-03", "2026-11-05")
        assertTrue(add(trip).text.startsWith("OK"))
        // The question shows the last day; the save covers three whole days, and shows the timed events of those days.
        assertTrue(asked.single(), "2026-11-03 – 2026-11-05" in asked.single() && "점심" in asked.single() && "팀 회의" in asked.single())
        val saved = source.inserted.single()
        assertEquals(LocalDateTime.of(2026, 11, 6, 0, 0), saved.end)
        assertTrue(saved.allDay)
        val list = tool.list("2026-11-03", "2026-11-05").text
        assertTrue(list, list.contains("\"start\":\"2026-11-03\",\"end\":\"2026-11-05\",\"all_day\":true"))
    }

    @Test
    fun listAsksOnlyToRead() {
        source.read = false
        assertEquals(listOf("android.permission.READ_CALENDAR"), (tool.list("2026-11-03", "2026-11-03") as PhoneReply.PermissionNeeded).permissions)
    }

    @Test
    fun badTimesAreRejected() = runBlocking {
        assertTrue(add(draft.copy(start = "오후 2시")) is PhoneReply.Failed)
        assertTrue(add(draft.copy(end = "2026-11-03T13:00")) is PhoneReply.Failed)
        assertTrue(add(draft.copy(title = " ")) is PhoneReply.Failed)
        assertTrue(add(draft.copy(reminderMin = -5)) is PhoneReply.Failed)
        assertEquals(0, source.inserted.size)
    }
}
