package com.deep.dive.agent

import com.deep.dive.model.InputItem
import com.deep.dive.phone.GeoPlace
import com.deep.dive.phone.LocationFix
import com.deep.dive.phone.LocationSource
import com.deep.dive.phone.LocationTool
import com.deep.dive.phone.MapsIntents
import com.deep.dive.phone.PlaceSearch
import com.deep.dive.screen.ScreenSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class PhoneToolsTest {
    private class Source(var permitted: Boolean = true) : LocationSource {
        override fun hasPermission() = permitted
        override fun isEnabled() = true
        override suspend fun current() = LocationFix(37.4979, 127.0276, 10f)
    }

    private val search = object : PlaceSearch {
        val queries = mutableListOf<String>()
        override suspend fun search(query: String, nearLat: Double?, nearLng: Double?): List<GeoPlace> {
            queries += "$query@$nearLat,$nearLng"
            return listOf(GeoPlace("역삼역", 37.5006, 127.0364, "역삼역, 서울", 830.0))
        }
    }

    private val seoul = ZoneId.of("Asia/Seoul")
    private val source = Source()
    private val dev = FakeDeviceController(listOf(ScreenSnapshot("com.app", 1080, 2400, emptyList())))
    private val ex = ToolExecutor(
        dev, FakeUserGate(),
        phone = PhoneAccess(LocationTool(source), search) { ZonedDateTime.of(2026, 11, 1, 17, 0, 0, 0, seoul) },
    )

    private fun run(name: String, args: String) = runBlocking { ex.execute(InputItem.FunctionCall("c", name, args), null) }

    @Test
    fun toolsOnlyWithPhoneAccess() {
        val names = ex.specs.map { it.name }
        assertTrue(names.containsAll(listOf("get_location", "geocode", "open_route")))
        val bare = ToolExecutor(dev, FakeUserGate()).specs.map { it.name }
        assertFalse("get_location" in bare || "geocode" in bare)
        // open_route needs nothing but the device.
        assertTrue("open_route" in bare)
    }

    @Test
    fun locationPermissionNeededShowsPermissionCard() {
        source.permitted = false
        val r = run("get_location", "{}")
        assertTrue(r.output, r.output.startsWith("권한 필요: 위치"))
        assertTrue(r.output, "폰 권한" in r.output)
    }

    @Test
    fun geocodeReturnsJson() {
        val r = run("geocode", """{"query":"역삼역","near_lat":37.5,"near_lng":127.0}""")
        assertEquals(listOf("역삼역@37.5,127.0"), search.queries)
        assertTrue(r.output, r.output.startsWith("[") && r.output.contains("\"name\":\"역삼역\"") && r.output.contains("\"lng\":127.0364"))
        assertTrue(run("geocode", "{}").output.startsWith("ERROR: invalid arguments"))
    }

    @Test
    fun openRoutePrefersInstalledMapApp() {
        dev.apps = listOf(AppInfo(MapsIntents.KAKAO, "카카오맵"))
        val r = run("open_route", """{"lat":37.5,"lng":127.0,"name":"회사"}""")
        assertTrue(r.output, r.output.startsWith("OK"))
        assertTrue(dev.calls.toString(), "openUri(kakaomap://route?ep=37.5,127.0&by=PUBLICTRANSIT)" in dev.calls)
        assertTrue(r.deviceTool)
        assertTrue(run("open_route", """{"lat":137.5,"lng":127.0,"name":"x"}""").output.startsWith("ERROR"))
    }

    @Test
    fun openRouteSendsGoogleLinkToTheMapsApp() {
        dev.apps = listOf(AppInfo(MapsIntents.GOOGLE, "Google 지도"))
        val r = run("open_route", """{"lat":37.5,"lng":127.0,"name":"회사"}""")
        assertTrue(r.output, r.output.startsWith("OK") && r.output.contains("Google 지도"))
        val uri = "intent://www.google.com/maps/dir/?api=1&destination=37.5,127.0&travelmode=transit" +
            "#Intent;scheme=https;package=com.google.android.apps.maps;end"
        assertTrue(dev.calls.toString(), "openUri($uri)" in dev.calls)
    }
}
