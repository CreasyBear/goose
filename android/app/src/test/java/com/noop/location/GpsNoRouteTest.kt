package com.noop.location

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A workout whose route cannot be recorded says so, until the first place comes in. */
class GpsNoRouteTest {
    @After fun stop() { GpsSession.stop() }

    @Test fun theReasonStandsUntilAPlaceComesIn() {
        GpsSession.noRoute(GpsSession.NoRoute.NOT_ALLOWED)
        assertNull("no workout runs", GpsSession.state.value.noRoute)

        GpsSession.start(System.currentTimeMillis(), "Running")
        GpsSession.noRoute(GpsSession.NoRoute.SWITCHED_OFF)
        assertEquals(GpsSession.NoRoute.SWITCHED_OFF, GpsSession.state.value.noRoute)
        GpsSession.append(RoutePoint(-31.95, 115.86, System.currentTimeMillis(), null))
        assertNull(GpsSession.state.value.noRoute)
        assertEquals(1, GpsSession.state.value.track.size)

        GpsSession.noRoute(GpsSession.NoRoute.STOPPED)
        GpsSession.start(System.currentTimeMillis(), "Running")
        assertNull("the next workout begins clean", GpsSession.state.value.noRoute)
        assertTrue(GpsSession.state.value.active)
    }
}
