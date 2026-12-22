package com.phoneuse.agent

import com.phoneuse.chat.ConversationSearch
import com.phoneuse.memory.InMemoryMemoryStore
import com.phoneuse.model.ToolSpec
import com.phoneuse.phone.AlarmSource
import com.phoneuse.phone.AlarmTool
import com.phoneuse.phone.CalendarSource
import com.phoneuse.phone.CalendarTool
import com.phoneuse.phone.CallLogSource
import com.phoneuse.phone.CallLogTool
import com.phoneuse.phone.CallSource
import com.phoneuse.phone.CallTool
import com.phoneuse.phone.ContactAdder
import com.phoneuse.phone.ContactWriter
import com.phoneuse.phone.ContactsSource
import com.phoneuse.phone.ContactsTool
import com.phoneuse.phone.ControlsSource
import com.phoneuse.phone.ControlsTool
import com.phoneuse.phone.LocationSource
import com.phoneuse.phone.LocationTool
import com.phoneuse.phone.NotificationSource
import com.phoneuse.phone.NotificationTool
import com.phoneuse.phone.PhotoSource
import com.phoneuse.phone.PhotosTool
import com.phoneuse.phone.PlaceSearch
import com.phoneuse.phone.RecipientResolver
import com.phoneuse.phone.SmsSource
import com.phoneuse.phone.SmsTool
import com.phoneuse.screen.ScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.security.MessageDigest

/**
 * Pins the tool list the model sees: names, order, descriptions and schemas. They are part of the prompt and
 * its cache, so a refactor of how tools are declared must not change a byte of them. When a tool really
 * changes, update the expected names and hashes here on purpose.
 */
class ToolSpecsPinTest {
    /** A source that is never called: the tools are only built so that their specs are offered. */
    private inline fun <reified T> stub(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, _, _ -> null } as T

    private fun device() = FakeDeviceController(listOf(ScreenSnapshot("com.app", 1080, 2400, emptyList())))

    /** Every optional part present: the longest tool list a run can have. */
    private fun full() = ToolExecutor(
        device(), FakeUserGate(),
        memory = MemoryAccess(InMemoryMemoryStore(), ConversationSearch { _, _, _ -> emptyList() }),
        phone = PhoneAccess(
            LocationTool(stub<LocationSource>()), stub<PlaceSearch>(),
            contacts = ContactsTool(stub<ContactsSource>()),
            calendar = CalendarTool(stub<CalendarSource>()),
            alarms = AlarmTool(stub<AlarmSource>()),
            photos = PhotosTool(stub<PhotoSource>(), null),
            calls = CallTool(stub<CallSource>(), RecipientResolver(stub<ContactsSource>())),
            controls = ControlsTool(stub<ControlsSource>()),
            callLog = CallLogTool(stub<CallLogSource>()),
            contactAdder = ContactAdder(stub<ContactWriter>()),
        ),
        messaging = MessagingAccess(NotificationTool(stub<NotificationSource>()), SmsTool(stub<SmsSource>())),
    )

    private fun hash(specs: List<ToolSpec>): String {
        val text = specs.joinToString("\u0002") { "${it.name}\u0001${it.description}\u0001${it.parameters}" }
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    @Test fun fullToolListIsPinned() {
        val specs = full().specs
        assertEquals(FULL_NAMES, specs.map { it.name })
        assertEquals(FULL_HASH, hash(specs))
    }

    @Test fun noToolTellsTheModelToWriteKorean() {
        for (s in full().specs) assertFalse(s.name, "${s.description}${s.parameters}".contains("in Korean"))
    }

    @Test fun bareToolListIsPinned() {
        val specs = ToolExecutor(device(), FakeUserGate()).specs
        assertEquals(BARE_NAMES, specs.map { it.name })
        assertEquals(BARE_HASH, hash(specs))
    }

    @Test fun inlineRiskEnabledReattachesRiskPropsOnAllJudgedTools() {
        val off = ToolExecutor(device(), FakeUserGate(), inlineRisk = false).specs.associateBy { it.name }
        val on = ToolExecutor(device(), FakeUserGate(), inlineRisk = true).specs.associateBy { it.name }
        assertEquals(off.keys, on.keys)
        for (tool in RiskJudge.JUDGED_TOOLS) {
            val offProps = off.getValue(tool).parameters.toString()
            val onProps = on.getValue(tool).parameters.toString()
            assertFalse("$tool off omits risk", "\"risk\"" in offProps)
            assertTrue("$tool on includes risk", "\"risk\"" in onProps)
        }
    }

    private companion object {
        val BARE_NAMES = listOf(
            "tap", "long_press", "type_text", "scroll", "swipe", "drag", "pinch", "rotate", "two_finger_swipe", "press_key", "open_app", "open_uri", "list_apps",
            "screenshot", "wait", "batch", "delegate", "get_screen",
            "list_dir", "search_files", "file_info", "mkdir", "move_file", "move_files", "copy_file", "rename_file", "trash_files",
            "ask_user", "hand_to_user", "open_route", "finish", "update_plan", "note_outcome",
        )
        val FULL_NAMES = listOf(
            "tap", "long_press", "type_text", "scroll", "swipe", "drag", "pinch", "rotate", "two_finger_swipe", "press_key", "open_app", "open_uri", "list_apps",
            "screenshot", "wait", "batch", "delegate", "get_screen",
            "list_dir", "search_files", "file_info", "mkdir", "move_file", "move_files", "copy_file", "rename_file", "trash_files",
            "ask_user", "hand_to_user",
            "remember", "forget", "recall", "search_conversations",
            "get_location", "geocode", "open_route", "find_contact", "call", "calendar_list", "calendar_add",
            "next_alarm", "set_alarm", "set_timer", "photos_find", "photos_look", "photos_album", "set_wallpaper",
            "finish",
            "notifications_recent", "dismiss_notifications", "sms_search", "send_sms",
            "update_plan",
            "flashlight", "set_volume", "media_control", "device_status", "recent_calls", "add_contact",
            "note_outcome",
        )
        const val BARE_HASH = "6a03a71f7812d2eaa024ea6c8e558dc28054a08af839f7c09990adc3c57b109b"
        const val FULL_HASH = "42f2a247528ac8a99e0c41fe53afe018da6196a05532ff4fcc07ad96df0e9391"
    }
}
