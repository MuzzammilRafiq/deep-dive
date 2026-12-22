package com.deep.dive.phone

import org.junit.Assert.assertEquals
import org.junit.Test

class PlacesDistanceTest {
    @Test
    fun haversine() {
        // Gangnam station to Yeoksam station: about 790 m along the line.
        val gangnam = LatLng(37.4979, 127.0276)
        val yeoksam = LatLng(37.5006, 127.0364)
        val d = PlacesDistance.haversineMeters(gangnam, yeoksam)
        assertEquals(830.0, d, 30.0)
        // One degree of latitude is about 111.2 km anywhere.
        assertEquals(111_195.0, PlacesDistance.haversineMeters(LatLng(0.0, 0.0), LatLng(1.0, 0.0)), 50.0)
        assertEquals(0.0, PlacesDistance.haversineMeters(gangnam, gangnam), 0.0)
    }
}
