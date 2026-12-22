package com.deep.dive.agent

import com.deep.dive.i18n.tr
import com.deep.dive.model.ToolSpec
import com.deep.dive.phone.AlarmTool
import com.deep.dive.phone.CalendarTool
import com.deep.dive.phone.CallLogTool
import com.deep.dive.phone.CallTool
import com.deep.dive.phone.ContactAdder
import com.deep.dive.phone.ContactsTool
import com.deep.dive.phone.ControlsTool
import com.deep.dive.phone.EventDraft
import com.deep.dive.phone.LocationReply
import com.deep.dive.phone.LocationTool
import com.deep.dive.phone.MapsIntents
import com.deep.dive.phone.Near
import com.deep.dive.phone.PhoneReply
import com.deep.dive.phone.PhoneOutcome
import com.deep.dive.phone.PhotoQuery
import com.deep.dive.phone.PhotosTool
import com.deep.dive.phone.PlaceSearch
import com.deep.dive.risk.RiskCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.DayOfWeek
import java.time.ZonedDateTime

/** Phone data tools a run may use; a null part leaves its tool out. */
class PhoneAccess(
    val location: LocationTool?,
    val places: PlaceSearch?,
    val contacts: ContactsTool? = null,
    val calendar: CalendarTool? = null,
    val alarms: AlarmTool? = null,
    val photos: PhotosTool? = null,
    val calls: CallTool? = null,
    /** The direct controls, the call log and saving a contact: ControlsModule's and PeopleModule's tools. */
    val controls: ControlsTool? = null,
    val callLog: CallLogTool? = null,
    val contactAdder: ContactAdder? = null,
    val now: () -> ZonedDateTime = ZonedDateTime::now,
)

/**
 * get_location / geocode, contacts, calls, calendar, alarms and photos, plus open_route (directions in
 * the map app, which needs only the [device]). Tools that
 * change something ask on [gate] first and call on [asks]; alarms, timers and calls do not when the user's own message
 * asked for exactly that.
 */
internal class PhoneModule(
    private val access: PhoneAccess?,
    private val device: DeviceController,
    private val gate: UserGate? = null,
    /** Asks every time: a call's card is not one Settings can switch off. */
    private val asks: UserGate? = null,
    private val userAskedCall: (names: List<String>, number: String) -> Boolean = { _, _ -> false },
    private val userAskedAlarm: () -> Boolean = { false },
    private val userAskedTimer: () -> Boolean = { false },
) : ToolModule {
    override val specs: List<ToolSpec> get() = PhoneToolSpecs.all

    /** The phone-data tools this run may use (open_route aside). */
    private val enabled: Set<String> = buildSet {
        val a = access ?: return@buildSet
        if (a.location != null) add("get_location")
        if (a.places != null) add("geocode")
        if (a.contacts != null) add("find_contact")
        if (a.calls != null && asks != null) add("call")
        if (a.calendar != null) {
            add("calendar_list")
            if (gate != null) add("calendar_add")
        }
        if (a.alarms != null) {
            add("next_alarm")
            if (gate != null) addAll(listOf("set_alarm", "set_timer"))
        }
        if (a.photos != null) {
            addAll(listOf("photos_find", "photos_look"))
            if (gate != null) addAll(listOf("photos_album", "set_wallpaper"))
        }
    }

    override val offered: Set<String> = enabled + ROUTE

    override val userText: Set<String> get() = OWN_DATA

    override suspend fun run(name: String, args: JsonObject, context: ToolContext): ToolResult {
        if (name == ROUTE) return openRoute(args, context)
        if (name !in enabled) return fail("$name is not available")
        val a = access ?: return fail("$name is not available")
        return try {
            when (name) {
                "get_location" -> location(a.location!!)
                "geocode" -> geocode(a.places!!, args)
                "find_contact" -> reply(io { a.contacts!!.find(args.str("name") ?: throw IllegalArgumentException("name required")) })
                "call" -> {
                    val to = args.requireStr("to")
                    val result = a.calls!!.call(
                        to, onRequested = { context.recordFact(ActionFact.Native(PhoneOutcome.callRequested)) },
                    ) { who, summary ->
                        userAskedCall(listOfNotNull(who.name, who.asked), who.number) || asks!!.confirm(RiskCategory.SEND, summary)
                    }
                    reply(result)
                }
                "calendar_list" -> reply(io { a.calendar!!.list(args.requireStr("from"), args.requireStr("to")) })
                "calendar_add" -> {
                    val draft = EventDraft(args.requireStr("title"), args.requireStr("start"), args.requireStr("end"), args.str("location"), args.int("reminder_min"))
                    reply(io { a.calendar!!.add(draft) { gate!!.confirm(RiskCategory.CHANGE, it) } })
                }
                "next_alarm" -> reply(io { a.alarms!!.next() })
                "set_alarm" -> {
                    val hour = args.int("hour") ?: throw IllegalArgumentException("hour required")
                    val minute = args.int("minute") ?: throw IllegalArgumentException("minute required")
                    val days = days(args)
                    val label = args.str("label").orEmpty()
                    // Keep on caller context (like "call"): onRequested emits ActionFact on the Flow collector's dispatcher.
                    val result = a.alarms!!.set(
                        hour, minute, label, days,
                        onRequested = { context.recordFact(ActionFact.Native(PhoneOutcome.alarmRequested)) },
                    ) { summary ->
                        userAskedAlarm() || gate!!.confirm(RiskCategory.CHANGE, summary)
                    }
                    reply(result)
                }
                "set_timer" -> {
                    val seconds = args.int("seconds") ?: throw IllegalArgumentException("seconds required")
                    val label = args.str("label").orEmpty()
                    reply(a.alarms!!.timer(seconds, label) { userAskedTimer() || gate!!.confirm(RiskCategory.CHANGE, it) })
                }
                "photos_find" -> {
                    val near = (args["near"] as? JsonObject)?.let {
                        Near(
                            it.num("lat") ?: throw IllegalArgumentException("near.lat required"),
                            it.num("lng") ?: throw IllegalArgumentException("near.lng required"),
                            it.num("radius_km") ?: DEFAULT_RADIUS_KM,
                        )
                    }
                    val query = PhotoQuery.parse(args.str("from"), args.str("to"), near, args.str("album"), args.int("limit"), a.now().zone)
                        .getOrElse { throw IllegalArgumentException(it.message) }
                    reply(io { a.photos!!.find(query, args.str("place")) })
                }
                "photos_look" -> reply(io { a.photos!!.look(args.strings("uris"), args.requireStr("question")) })
                "photos_album" -> {
                    val name = args.requireStr("name")
                    val uris = args.strings("uris")
                    reply(io { a.photos!!.album(name, uris) { gate!!.confirm(RiskCategory.CHANGE, it) } })
                }
                "set_wallpaper" -> {
                    val uri = args.requireStr("uri")
                    reply(io { a.photos!!.wallpaper(uri) { gate!!.confirm(RiskCategory.CHANGE, it) } })
                }
                else -> fail("unknown tool $name")
            }
        } catch (e: IllegalArgumentException) {
            fail("invalid arguments: ${e.message}")
        } catch (e: IOException) {
            fail(e.message ?: "network error")
        }
    }

    /** set_alarm's days: "mon".."sun" (a longer spelling counts by its first three letters); none is a one-time alarm. */
    private fun days(args: JsonObject): List<DayOfWeek> {
        val given = args["days"]
        if (given == null || given is JsonNull) return emptyList()
        return args.strings("days").map { day ->
            DayOfWeek.values().firstOrNull { it.name.take(3).equals(day.trim().take(3), ignoreCase = true) }
                ?: throw IllegalArgumentException("days must be mon, tue, wed, thu, fri, sat or sun")
        }
    }

    /** Opens transit directions in the first installed map app (MapsIntents order), then the settled screen. */
    private suspend fun openRoute(args: JsonObject, context: ToolContext): ToolResult {
        val lat = args.requireNum("lat")
        val lng = args.requireNum("lng")
        val name = args.requireStr("name")
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) throw ArgException("lat/lng out of range")
        val installed = device.installedApps().mapTo(HashSet()) { it.packageName }
        val target = MapsIntents.routeTarget(lat, lng, name) { it in installed }
        // The app's own link first; a plain link (browser) if that app refuses it.
        if (!device.openUri(MapsIntents.launchUri(target)) && !(target.packageName != null && device.openUri(target.uri))) {
            return fail("$ROUTE failed")
        }
        return context.settled("OK: ${MapsIntents.appName(target.packageName)}에서 경로를 열었어요", ROUTE, launched = target.packageName)
    }

    private suspend fun location(tool: LocationTool): ToolResult = when (val reply = tool.get()) {
        is LocationReply.Ok -> {
            ok(reply.text)
        }
        LocationReply.PermissionNeeded -> permissionNeeded(reply.text, tr("Location", "위치"))
        is LocationReply.Failed -> ToolResult(reply.text, null, null, null, fact = ActionFact.Failed)
    }

    private suspend fun geocode(places: PlaceSearch, args: JsonObject): ToolResult {
        val query = args.str("query")?.trim()?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("query required")
        val lat = args.num("near_lat")
        val lng = args.num("near_lng")
        if ((lat == null) != (lng == null)) throw IllegalArgumentException("near_lat and near_lng go together")
        if (lat != null && lat !in -90.0..90.0 || lng != null && lng !in -180.0..180.0) throw IllegalArgumentException("near_lat/near_lng out of range")
        val hits = places.search(query, lat, lng)
        if (hits.isEmpty()) return ok("결과 없음. 더 정확한 이름이나 주소로 다시 찾아보세요.")
        return ok(
            buildJsonArray {
                for (p in hits) {
                    add(
                        buildJsonObject {
                            put("name", p.name)
                            put("lat", p.lat)
                            put("lng", p.lng)
                            put("address", p.address)
                            p.distanceM?.let { put("distance_m", it.toInt()) }
                        },
                    )
                }
            }.toString(),
        )
    }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

    /** A data tool's answer as a tool result; a missing permission says where the user allows it. */
    private fun reply(r: PhoneReply): ToolResult = when (r) {
        is PhoneReply.Ok -> ToolResult(r.text, null, null, null, fact = r.actionFact())
        is PhoneReply.PermissionNeeded -> permissionNeeded(r.text, r.label)
        is PhoneReply.Failed, PhoneReply.Cancelled -> ToolResult(r.text, null, null, null, fact = r.actionFact())
    }

    private fun permissionNeeded(head: String, label: String) =
        ToolResult(PermissionNote.text(head, label), null, null, null, fact = ActionFact.Permission)

    private fun ok(output: String) = ToolResult(output, null, null, null, fact = ActionFact.Returned)

    private fun fail(reason: String) = ToolResult("ERROR: $reason", null, null, null, fact = ActionFact.Failed)

    companion object {
        private const val ROUTE = "open_route"
        const val DEFAULT_RADIUS_KM = 1.0

        /** Tools whose output is the user's own data or the app's words, so it does not mark the run third-party. */
        val OWN_DATA = setOf("find_contact", "call", "next_alarm", "set_alarm", "set_timer", "photos_find", "photos_album", "set_wallpaper")
    }
}
