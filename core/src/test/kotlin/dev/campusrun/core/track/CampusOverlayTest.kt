package dev.campusrun.core.track

import dev.campusrun.core.policy.LatLng
import dev.campusrun.core.policy.RunPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.cos

/**
 * Campus overlay (12-18 field review): an enclosed track field whose interior can only be
 * entered through its gates and traversed on the track loop; the route visits the
 * checkpoints in order and then runs laps on the track loop to fill the distance.
 *
 * Fixture: a square ring road around the field, a road cutting straight through the field
 * (must be clipped), a square track loop inside the field and two gates (east and south).
 */
class CampusOverlayTest {

    // Field rectangle and track loop inside it.
    private val field = listOf(
        LatLng(34.7495, 113.6145), LatLng(34.7495, 113.6155),
        LatLng(34.7505, 113.6155), LatLng(34.7505, 113.6145),
    )
    private val loop = listOf(
        LatLng(34.7496, 113.6146), LatLng(34.7496, 113.6154),
        LatLng(34.7504, 113.6154), LatLng(34.7504, 113.6146),
        LatLng(34.7496, 113.6146),
    )
    private val eastGate = LatLng(34.7500, 113.61555)
    private val southGate = LatLng(34.7495, 113.6149)

    private val overlay = CampusOverlay(field, loop, listOf(eastGate, southGate))

    private fun node(id: Long, p: LatLng) = """{"type":"node","id":$id,"lat":${p.lat},"lon":${p.lng}}"""
    private fun way(id: Long, nodes: List<Long>, highway: String) =
        """{"type":"way","id":$id,"nodes":[${nodes.joinToString(",")}],"tags":{"highway":"$highway"}}"""

    /** Ring road A-B1-B-C-D1-D-A plus a through-road B1-D1 cutting across the field. */
    private fun osmJson(): String {
        val a = LatLng(34.7490, 113.6140)
        val b1 = LatLng(34.7490, 113.6150)
        val b = LatLng(34.7490, 113.6160)
        val c = LatLng(34.7510, 113.6160)
        val d1 = LatLng(34.7510, 113.6150)
        val d = LatLng(34.7510, 113.6140)
        val elements = listOf(
            node(1, a), node(2, b1), node(3, b), node(4, c), node(5, d1), node(6, d),
            way(100, listOf(1, 2), "service"),
            way(101, listOf(2, 3), "service"),
            way(102, listOf(3, 4), "service"),
            way(103, listOf(4, 5), "service"),
            way(104, listOf(5, 6), "service"),
            way(105, listOf(6, 1), "service"),
            // cuts straight through the field: must be clipped by the overlay
            way(106, listOf(2, 5), "service"),
        )
        return """{"version":0.6,"elements":[${elements.joinToString(",")}]}"""
    }

    private fun hv(a: LatLng, b: LatLng): Double = Geo.distanceM(a, b)

    private fun inside(p: LatLng): Boolean = overlay.insideField(p)

    /** Crossing point of segment a-b with the field boundary, or null when it stays on one side. */
    private fun boundaryCrossing(a: LatLng, b: LatLng): LatLng? {
        if (inside(a) == inside(b)) return null
        val steps = 40
        for (k in 1..steps) {
            val t = k.toDouble() / steps
            val p = LatLng(a.lat + (b.lat - a.lat) * t, a.lng + (b.lng - a.lng) * t)
            if (inside(p) != inside(a)) return p
        }
        return null
    }

    @Test
    fun `overlay round-trips through encode and decode and matches its campus`() {
        val decoded = CampusOverlay.decode(overlay.encode())
        assertNotNull(decoded)
        assertEquals(field.size, decoded!!.fieldPolygon.size)
        assertEquals(loop.size, decoded.trackLoop.size)
        assertEquals(2, decoded.entrances.size)
        assertEquals(overlay.insideField(LatLng(34.7500, 113.6150)), decoded.insideField(LatLng(34.7500, 113.6150)))
        assertTrue(decoded.matches(listOf(LatLng(34.7500, 113.6150))))
        assertTrue(!decoded.matches(listOf(LatLng(31.2, 121.4))))
        assertNull(CampusOverlay.decode("not json"))
    }

    @Test
    fun `overlay store loads a cached campus file matching the checkpoints`() {
        val dir = Files.createTempDirectory("overlay-test").toFile()
        try {
            val cache = File(dir, "cache").apply { mkdirs() }
            File(cache, "campus-test.json").writeText(overlay.encode(), Charsets.UTF_8)
            val store = CampusOverlayStore(cache)
            assertNotNull(store.load(listOf(LatLng(34.7490, 113.6140))))
            assertNull(store.load(listOf(LatLng(31.2, 121.4))))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `overlay route passes checkpoints in order and enters the field only through the gates`() {
        val network = RoadNetwork.fromOverpassJson(osmJson())!!
        // The through-road is clipped by the overlay; plain routing still has it.
        val cp0 = LatLng(34.7488, 113.6142) // outside, SW
        val cp1 = LatLng(34.7500, 113.6152) // inside the field, near the loop
        val cp2 = LatLng(34.7512, 113.6158) // outside, NE
        val checkpoints = listOf(cp0, cp1, cp2)
        val plan = network.routeWithOverlay(checkpoints, targetDistanceM = 1000, seed = 7L, overlay = overlay)
        assertNotNull(plan)
        plan!!
        assertEquals(3, plan.pinArcsM.size)
        assertEquals(0.0, plan.pinArcsM[0], 1e-9)
        assertTrue(plan.pinArcsM[1] > plan.pinArcsM[0])
        assertTrue(plan.pinArcsM[2] > plan.pinArcsM[1])

        val poly = plan.polyline(1000.0)
        assertEquals(1000.0, Geo.pathLengthM(poly), 0.5)

        // Every crossing of the field boundary happens at a gate (≤ 15 m away).
        val gates = listOf(eastGate, southGate)
        for (i in 1 until poly.size) {
            val crossing = boundaryCrossing(poly[i - 1], poly[i]) ?: continue
            val nearest = gates.minOf { hv(crossing, it) }
            assertTrue(nearest <= 15.0, "route crosses the field boundary ${"%.1f".format(nearest)} m from any gate at $crossing")
        }
        // Points deep inside the field lie on/near the track loop.
        for (p in poly) {
            if (!inside(p)) continue
            val d = minOf(
                distToSegment(p, loop[0], loop[1]), distToSegment(p, loop[1], loop[2]),
                distToSegment(p, loop[2], loop[3]), distToSegment(p, loop[3], loop[4]),
            )
            assertTrue(d <= 25.0, "route point $p inside the field is ${"%.1f".format(d)} m off the track loop")
        }
        // The track loop is traversed (laps after the tour): the route covers the loop's corners.
        val corners = loop.dropLast(1)
        for (c in corners) {
            val nearest = poly.minOf { hv(it, c) }
            assertTrue(nearest <= 6.0, "track loop corner $c not visited (nearest ${"%.1f".format(nearest)} m)")
        }
        // Checkpoints are passed closely (cp1 is visited on the loop, ~18 m from its loop node).
        assertTrue(poly.minOf { hv(it, cp0) } < 3.0)
        assertTrue(poly.minOf { hv(it, cp1) } < 25.0)
        assertTrue(poly.minOf { hv(it, cp2) } < 3.0)
    }

    @Test
    fun `synthesize with an overlay source lands in the randomized target band and keeps off the field`() {
        val network = RoadNetwork.fromOverpassJson(osmJson())!!
        val source = OverlayRouteSource(network, overlay)
        val checkpoints = listOf(LatLng(34.7488, 113.6142), LatLng(34.7500, 113.6152), LatLng(34.7512, 113.6158))
        val fence = listOf(
            LatLng(34.7475, 113.6130), LatLng(34.7475, 113.6170),
            LatLng(34.7520, 113.6170), LatLng(34.7520, 113.6130),
        )
        val policy = RunPolicy(
            requiredPoints = checkpoints,
            optionalPoints = emptyList(),
            fence = fence,
            paceMinSecPerKm = 180,
            paceMaxSecPerKm = 600,
            validFromHour = 10,
            validToHour = 22,
            maxDistancePerRunM = 0,
            dailyRunLimit = 1,
            faceWindow = null,
        )
        val track = TrackSynthesizer.synthesize(policy, 1000, 400, 42L, source)
        val length = Geo.pathLengthM(track.map { LatLng(it.lat, it.lng) })
        // The effective target is randomized in [target - 25, target] for a 1000 m target.
        assertTrue(length <= 1000.0 && length >= 970.0, "length $length")
        val gates = listOf(eastGate, southGate)
        for (i in 1 until track.size) {
            val a = LatLng(track[i - 1].lat, track[i - 1].lng)
            val b = LatLng(track[i].lat, track[i].lng)
            val crossing = boundaryCrossing(a, b) ?: continue
            assertTrue(gates.minOf { hv(crossing, it) } <= 20.0, "sample crossing away from gates at $crossing")
        }
    }

    private fun distToSegment(p: LatLng, a: LatLng, b: LatLng): Double {
        val kx = 111_320.0 * cos(Math.toRadians(p.lat))
        val ky = 111_320.0
        val px = (p.lng - a.lng) * kx
        val py = (p.lat - a.lat) * ky
        val bx = (b.lng - a.lng) * kx
        val by = (b.lat - a.lat) * ky
        val len2 = bx * bx + by * by
        val t = if (len2 <= 0.0) 0.0 else ((px * bx + py * by) / len2).coerceIn(0.0, 1.0)
        val dx = px - t * bx
        val dy = py - t * by
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }
}
