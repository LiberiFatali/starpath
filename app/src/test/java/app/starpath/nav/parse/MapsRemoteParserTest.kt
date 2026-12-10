package app.starpath.nav.parse

import app.starpath.nav.model.NavManeuver
import app.starpath.nav.model.NavState
import app.starpath.nav.model.NavUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for the icon-vs-text arbitration in `MapsRemoteParser`.
 * `parseOutcome` itself is Android-bound (StatusBarNotification/Bitmap);
 * only the decision core [MapsRemoteParser.resolveUpdate] is tested here.
 */
class MapsRemoteParserTest {

    private fun enroute(maneuver: NavManeuver, street: String = "Oak St", trip: String = "") =
        NavUpdate(maneuver, street, trip, NavState.ENROUTE)

    @Test
    fun `icon-only frame synthesizes update from icon and trip line`() {
        // Issue #4: Live Update layouts can leave the classic extras empty;
        // the arrow alone must still produce a turn (empty street, no fake).
        val r = MapsRemoteParser.resolveUpdate(
            textUpdate = null,
            icon = NavManeuver.TURN_RIGHT,
            tripCandidate = "13 min · 3.5 km · 19:22 ETA",
        )
        assertEquals(
            NavUpdate(NavManeuver.TURN_RIGHT, "", "13 min · 3.5 km · 19:22 ETA", NavState.ENROUTE),
            r.update,
        )
        assertEquals(MapsRemoteParser.Source.ICON, r.source)
        assertTrue(r.appliedIcon)
        assertEquals("", r.note)
    }

    @Test
    fun `icon-only without trip-like subText keeps trip empty`() {
        // "Arrive 19:58" is an ETA clock, not trip remaining (issue #4 dump).
        val r = MapsRemoteParser.resolveUpdate(null, NavManeuver.TURN_LEFT, "Arrive 19:58")
        assertEquals(NavUpdate(NavManeuver.TURN_LEFT, "", "", NavState.ENROUTE), r.update)
        assertEquals(MapsRemoteParser.Source.ICON, r.source)
    }

    @Test
    fun `icon-only far DEST is suppressed`() {
        val r = MapsRemoteParser.resolveUpdate(null, NavManeuver.DESTINATION, "13 min · 3.5 km · 19:22 ETA")
        assertNull(r.update)
        assertFalse(r.appliedIcon)
        assertEquals(" icon DEST suppressed (trip far)", r.note)
    }

    @Test
    fun `icon-only near DEST is applied`() {
        val r = MapsRemoteParser.resolveUpdate(null, NavManeuver.DESTINATION, "0 min · 10 m · 16:13 ETA")
        assertEquals(NavManeuver.DESTINATION, r.update?.maneuver)
        assertTrue(r.appliedIcon)
    }

    @Test
    fun `confident icon overrides text maneuver, note records change`() {
        val r = MapsRemoteParser.resolveUpdate(enroute(NavManeuver.UNKNOWN), NavManeuver.TURN_RIGHT, "")
        assertEquals(NavManeuver.TURN_RIGHT, r.update?.maneuver)
        assertEquals("Oak St", r.update?.street)
        assertEquals(MapsRemoteParser.Source.EXTRAS, r.source)
        assertTrue(r.appliedIcon)
        assertEquals(" icon→TURN_RIGHT", r.note)
    }

    @Test
    fun `confident icon over real text verdict records over-note`() {
        val r = MapsRemoteParser.resolveUpdate(enroute(NavManeuver.STRAIGHT), NavManeuver.TURN_LEFT, "")
        assertEquals(NavManeuver.TURN_LEFT, r.update?.maneuver)
        assertEquals(" icon→TURN_LEFT over text STRAIGHT", r.note)
    }

    @Test
    fun `agreeing icon keeps text update with no note`() {
        val r = MapsRemoteParser.resolveUpdate(enroute(NavManeuver.TURN_LEFT), NavManeuver.TURN_LEFT, "")
        assertEquals(MapsRemoteParser.Source.EXTRAS, r.source)
        assertTrue(r.appliedIcon)
        assertEquals("", r.note)
    }

    @Test
    fun `far DEST over text verdict is suppressed, text kept`() {
        val text = enroute(NavManeuver.UNKNOWN, trip = "13 min · 3.5 km · 19:22 ETA")
        val r = MapsRemoteParser.resolveUpdate(text, NavManeuver.DESTINATION, "")
        assertEquals(text, r.update)
        assertFalse(r.appliedIcon)
        assertEquals(MapsRemoteParser.Source.EXTRAS, r.source)
        assertEquals(" icon DEST suppressed (trip far)", r.note)
    }
}
