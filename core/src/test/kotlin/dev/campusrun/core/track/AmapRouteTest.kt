package dev.campusrun.core.track

import dev.campusrun.core.policy.LatLng
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/**
 * Amap walking-route source (plan A, 12-17 map review): the walking API returns GCJ02
 * polylines per leg, which are closed through the checkpoints themselves.
 */
class AmapRouteTest {

    private val cp0 = LatLng(34.7485, 113.6145)
    private val cp1 = LatLng(34.7485, 113.6155)
    private val cp2 = LatLng(34.7495, 113.6155)

    private fun amapResponse(polylines: List<String>): String {
        val steps = polylines.joinToString(",") { """{"instruction":"walk","polyline":"$it"}""" }
        return """{"status":"1","info":"ok","count":"1","route":{"paths":[{"distance":"100",""" +
            """"duration":"80","steps":[$steps]}]}}"""
    }

    @Test
    fun `parseWalkingPolyline concatenates step polylines in order and drops duplicates`() {
        val json = amapResponse(
            listOf(
                "113.614223,34.748872;113.614588,34.748906;113.614718,34.748906",
                "113.614718,34.748906;113.615195,34.748906",
            ),
        )
        val poly = AmapRouteStore.parseWalkingPolyline(json)
        assertNotNull(poly)
        assertEquals(4, poly!!.size)
        assertEquals(34.748872, poly[0].lat, 1e-6)
        assertEquals(113.614223, poly[0].lng, 1e-6)
        assertEquals(113.615195, poly.last().lng, 1e-6)
        // Rejected / malformed responses are null.
        assertNull(AmapRouteStore.parseWalkingPolyline("""{"status":"0","info":"CUQPS_HAS_EXCEEDED_THE_LIMIT"}"""))
        assertNull(AmapRouteStore.parseWalkingPolyline("not json"))
    }

    @Test
    fun `AmapRouteSource closes the loop through the checkpoints and reports pin arcs`() {
        val legs = listOf(
            listOf(LatLng(34.7485, 113.6148), LatLng(34.7485, 113.6152)), // cp0 -> cp1
            listOf(LatLng(34.7488, 113.6155), LatLng(34.7492, 113.6155)), // cp1 -> cp2
            listOf(LatLng(34.7490, 113.6150), LatLng(34.7488, 113.6145)), // cp2 -> cp0
        )
        val source = AmapRouteSource(listOf(cp0, cp1, cp2), legs)
        val route = source.routeLoop(listOf(cp0, cp1, cp2), targetDistanceM = 1000, seed = 3L)
        assertNotNull(route)
        route!!
        // 3 legs, ~100 m each (2 sides 111 m + 91 m) → ~300 m loop.
        assertTrue(route.loopLengthM in 250.0..400.0, "loop length ${route.loopLengthM}")
        assertEquals(3, route.pinArcsM.size)
        assertEquals(0.0, route.pinArcsM[0], 1e-9)
        assertTrue(route.pinArcsM[1] > route.pinArcsM[0])
        assertTrue(route.pinArcsM[2] > route.pinArcsM[1])
        // Loop passes every checkpoint exactly.
        for (cp in listOf(cp0, cp1, cp2)) {
            assertTrue(route.loopPoints.any { Geo.distanceM(it, cp) < 0.01 }, "cp $cp missing")
        }
        assertEquals(route.loopPoints.first(), route.loopPoints.last(), "loop must close")

        val poly = route.polyline(1000.0)
        assertEquals(1000.0, Geo.pathLengthM(poly), 0.5)

        // A different checkpoint sequence is rejected (cache belongs to another campus).
        val other = listOf(LatLng(34.7490, 113.6145), LatLng(34.7490, 113.6155), cp2)
        assertNull(source.routeLoop(other, 1000, 3L))
        // A target shorter than one loop is rejected.
        assertNull(source.routeLoop(listOf(cp0, cp1, cp2), 100, 3L))
    }

    @Test
    fun `AmapRouteStore reads a cached loop and rejects mismatched checkpoints`() {
        val dir = Files.createTempDirectory("amap-test").toFile()
        try {
            val cacheDir = File(dir, "cache")
            cacheDir.mkdirs()
            val checkpoints = listOf(cp0, cp1, cp2)
            val legs = listOf(
                listOf(LatLng(34.7485, 113.6148), LatLng(34.7485, 113.6152)),
                listOf(LatLng(34.7488, 113.6155), LatLng(34.7492, 113.6155)),
                listOf(LatLng(34.7490, 113.6150), LatLng(34.7488, 113.6145)),
            )
            val encoded = AmapRouteSource(checkpoints, legs).encode()
            File(cacheDir, "amap-test.json").writeText(encoded, Charsets.UTF_8)

            val store = AmapRouteStore(cacheDir)
            val loaded = store.load(checkpoints, apiKey = null, fetchIfMissing = false)
            assertNotNull(loaded)
            assertNotNull(loaded!!.routeLoop(checkpoints, 1000, 1L))

            // Same checkpoints, a few metres of coordinate jitter → still matches.
            val jittered = checkpoints.map { LatLng(it.lat + 0.00003, it.lng - 0.00003) }
            assertNotNull(store.load(jittered, apiKey = null, fetchIfMissing = false))

            // Different checkpoints, no key → null (no network attempt).
            val other = listOf(LatLng(34.7490, 113.6145), LatLng(34.7490, 113.6155), cp2)
            assertNull(store.load(other, apiKey = null, fetchIfMissing = false))
            // Missing key with fetchIfMissing → still null, never throws.
            assertNull(store.load(other, apiKey = "  ", fetchIfMissing = true))
        } finally {
            dir.deleteRecursively()
        }
    }
}
