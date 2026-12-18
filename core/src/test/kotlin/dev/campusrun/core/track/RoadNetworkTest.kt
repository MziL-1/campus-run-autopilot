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

/**
 * Plan A (12-17 map review): routing over a real walkable road network.
 *
 * The fixture is a small Overpass-shaped JSON with a square walkable loop (four corners,
 * `highway=service` / `footway`), one `motorway` way that must be ignored and two
 * checkpoints sitting on the loop edges.
 */
class RoadNetworkTest {

    private val sw = LatLng(34.7485, 113.6145)
    private val se = LatLng(34.7485, 113.6155)
    private val ne = LatLng(34.7495, 113.6155)
    private val nw = LatLng(34.7495, 113.6145)

    private fun node(id: Long, p: LatLng) =
        """{"type":"node","id":$id,"lat":${p.lat},"lon":${p.lng}}"""

    private fun way(id: Long, nodes: List<Long>, highway: String) =
        """{"type":"way","id":$id,"nodes":[${nodes.joinToString(",")}],"tags":{"highway":"$highway"}}"""

    private fun overpassJson(): String {
        val elements = listOf(
            node(1, sw), node(2, se), node(3, ne), node(4, nw),
            // far-away motorway nodes that must be ignored
            node(10, LatLng(34.74, 113.60)), node(11, LatLng(34.74, 113.62)),
            way(100, listOf(1, 2), "service"),
            way(101, listOf(2, 3), "footway"),
            way(102, listOf(3, 4), "service"),
            way(103, listOf(4, 1), "footway"),
            way(104, listOf(10, 11), "motorway"),
        )
        return """{"version":0.6,"elements":[${elements.joinToString(",")}]}"""
    }

    @Test
    fun `parses only walkable ways from Overpass JSON`() {
        val network = RoadNetwork.fromOverpassJson(overpassJson())
        assertNotNull(network)
        // 4 sides of the square; the motorway is not walkable.
        assertEquals(4, network!!.edgeCount)
        assertNull(RoadNetwork.fromOverpassJson("not json"))
        assertNull(RoadNetwork.fromOverpassJson("""{"elements":[]}"""))
    }

    @Test
    fun `routeLoop passes the checkpoints in declared order and repeats laps`() {
        val network = RoadNetwork.fromOverpassJson(overpassJson())!!
        // Checkpoints sit on the south and north edges (2 m off the line).
        val cp0 = LatLng(34.74852, 113.6149)
        val cp1 = LatLng(34.74948, 113.6151)
        val route = network.routeLoop(listOf(cp0, cp1), targetDistanceM = 1000, seed = 7L)
        assertNotNull(route)
        route!!
        // One lap: cp0 -> cp1 along one side, cp1 -> cp0 back the other way.
        assertTrue(route.loopLengthM in 380.0..440.0, "loop length ${route.loopLengthM}")
        assertEquals(2, route.pinArcsM.size)
        assertEquals(0.0, route.pinArcsM[0], 1e-9)
        assertTrue(route.pinArcsM[1] > 0.0 && route.pinArcsM[1] < route.loopLengthM)
        // The loop passes both checkpoints exactly (snapped + connector).
        val near0 = route.loopPoints.minOf { Geo.distanceM(it, cp0) }
        val near1 = route.loopPoints.minOf { Geo.distanceM(it, cp1) }
        assertTrue(near0 < 0.5, "cp0 nearest ${near0}")
        assertTrue(near1 < 0.5, "cp1 nearest ${near1}")

        // The polyline for a 1000 m target is 1000 m long and covers the loop 2.4 times.
        val poly = route.polyline(1000.0)
        assertEquals(1000.0, Geo.pathLengthM(poly), 0.5)
        // Every point stays within ~5 m of the square loop (connectors included).
        for (p in poly) {
            val d = minOf(
                distToSegment(p, sw, se), distToSegment(p, se, ne),
                distToSegment(p, ne, nw), distToSegment(p, nw, sw),
            )
            assertTrue(d < 6.0, "route point $p strays $d m from the roads")
        }
    }

    @Test
    fun `routeLoop returns null when the lap is longer than the target`() {
        val network = RoadNetwork.fromOverpassJson(overpassJson())!!
        val cp0 = LatLng(34.74852, 113.6149)
        val cp1 = LatLng(34.74948, 113.6151)
        assertNull(network.routeLoop(listOf(cp0, cp1), targetDistanceM = 100, seed = 1L))
    }

    @Test
    fun `synthesize with a road network follows the roads and still hits the target`() {
        val network = RoadNetwork.fromOverpassJson(overpassJson())!!
        val cp0 = LatLng(34.74852, 113.6149)
        val cp1 = LatLng(34.74948, 113.6151)
        val fence = listOf(
            LatLng(34.7480, 113.6140), LatLng(34.7480, 113.6160),
            LatLng(34.7500, 113.6160), LatLng(34.7500, 113.6140),
        )
        val policy = RunPolicy(
            requiredPoints = listOf(cp0, cp1),
            optionalPoints = emptyList(),
            fence = fence,
            paceMinSecPerKm = 210,
            paceMaxSecPerKm = 600,
            validFromHour = 10,
            validToHour = 22,
            maxDistancePerRunM = 0,
            dailyRunLimit = 1,
            faceWindow = null,
        )
        val track = TrackSynthesizer.synthesize(policy, 1000, 500, 42L, network)
        val length = Geo.pathLengthM(track.map { LatLng(it.lat, it.lng) })
        assertTrue(kotlin.math.abs(length - 1000.0) / 1000.0 <= 0.03, "length $length")
        // The bisection lands just BELOW the target: a dayGoal+30 m ceiling refuses a
        // track of 1000.0x m (12-18 live run was refused for 2030.0x > 2030). The target
        // itself is randomized 0..24 m below the requested distance (12-18 review).
        assertTrue(length <= 1000.0 && length >= 970.0, "length must be just under target: $length")
        // Both checkpoints are passed closely.
        for (cp in listOf(cp0, cp1)) {
            val nearest = track.minOf { Geo.distanceM(LatLng(it.lat, it.lng), cp) }
            assertTrue(nearest < 2.0, "checkpoint nearest $nearest m")
        }
        // Every sample stays close to the square roads (≤ 8 m), i.e. no chord through the
        // interior and no ellipse straying off the network.
        for (p in track) {
            val d = minOf(
                distToSegment(LatLng(p.lat, p.lng), sw, se),
                distToSegment(LatLng(p.lat, p.lng), se, ne),
                distToSegment(LatLng(p.lat, p.lng), ne, nw),
                distToSegment(LatLng(p.lat, p.lng), nw, sw),
            )
            assertTrue(d < 8.0, "sample at t=${p.elapsedSec} strays $d m from the roads")
        }
        // A missing network falls back to the ellipse synthesizer (still a valid track).
        val fallback = TrackSynthesizer.synthesize(policy, 1000, 500, 42L, null)
        assertTrue(fallback.size >= 490)
    }

    @Test
    fun `store reads a cached file and returns null when the cache is empty`() {
        val dir = Files.createTempDirectory("roadnet-test").toFile()
        try {
            val cacheDir = File(dir, "cache")
            val store = RoadNetworkStore(cacheDir)
            val checkpoints = listOf(sw, ne)
            assertNull(store.load(checkpoints, fetchIfMissing = false))
            // Cache hit by exact padded-bbox file name.
            cacheDir.mkdirs()
            val name = "roadnet-%.3f_%.3f_%.3f_%.3f.json".format(
                sw.lat - 0.002, sw.lng - 0.002, ne.lat + 0.002, ne.lng + 0.002,
            )
            File(cacheDir, name).writeText(overpassJson(), Charsets.UTF_8)
            val loaded = store.load(checkpoints, fetchIfMissing = false)
            assertNotNull(loaded)
            assertEquals(4, loaded!!.edgeCount)
            // A rotated checkpoint set on the same campus still finds the cached graph.
            val rotated = listOf(LatLng(34.7486, 113.6147), LatLng(34.7493, 113.6153))
            assertNotNull(store.load(rotated, fetchIfMissing = false))
            // A far-away campus does not match the cached graph.
            assertNull(store.load(listOf(LatLng(31.2, 121.4)), fetchIfMissing = false))
            val file = File(dir, "campus.json")
            file.writeText(overpassJson(), Charsets.UTF_8)
            assertEquals(4, store.loadFile(file)!!.edgeCount)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun distToSegment(p: LatLng, a: LatLng, b: LatLng): Double {
        val kx = 111_320.0 * kotlin.math.cos(Math.toRadians(p.lat))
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
