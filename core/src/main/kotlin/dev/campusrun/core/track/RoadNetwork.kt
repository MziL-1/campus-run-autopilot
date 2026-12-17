package dev.campusrun.core.track

import dev.campusrun.core.policy.LatLng
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * A closed running route routed over a real walkable road network.
 *
 * [loopPoints] is one full lap: it starts at checkpoint 0, passes every checkpoint in the
 * declared order and returns to checkpoint 0. [polyline] repeats the lap (with a small
 * per-lap lateral wobble, so laps do not retrace byte-identical geometry) and cuts the
 * final lap at the requested distance.
 */
class RoadRoute internal constructor(
    val loopPoints: List<LatLng>,
    val loopLengthM: Double,
    val pinArcsM: List<Double>,
    private val seed: Long,
) {
    /**
     * A polyline of [lengthM] metres: as many complete laps of [loopPoints] as fit, then
     * the prefix of one more lap cut exactly at [lengthM]. Every lap after the first is
     * offset sideways by a small seeded wobble (≤ [Wobble.AMPLITUDE_M]) so repeated laps
     * differ like a real runner's lines do.
     */
    fun polyline(lengthM: Double): List<LatLng> {
        require(lengthM > 0.0) { "route length must be positive, got $lengthM" }
        val laps = max(1, floor(lengthM / loopLengthM).toInt())
        val out = ArrayList<LatLng>()
        var total = 0.0
        for (lap in 0..laps) {
            val lapPoints = wobble(loopPoints, lap)
            for (k in lapPoints.indices) {
                if (lap > 0 && k == 0) continue
                val p = lapPoints[k]
                if (out.isEmpty()) {
                    out += p
                    continue
                }
                val last = out.last()
                if (last.lat == p.lat && last.lng == p.lng) continue
                val segLen = Geo.distanceM(last, p)
                if (total + segLen >= lengthM) {
                    // Interpolate the exact cut point on this segment.
                    val remain = lengthM - total
                    val f = if (segLen > 0.0) (remain / segLen).coerceIn(0.0, 1.0) else 0.0
                    out += LatLng(last.lat + (p.lat - last.lat) * f, last.lng + (p.lng - last.lng) * f)
                    return out
                }
                total += segLen
                out += p
            }
        }
        return out
    }

    private fun wobble(points: List<LatLng>, lap: Int): List<LatLng> {
        if (lap == 0) return points
        val rng = Random(seed xor (0x5EEDL * (lap + 1)))
        val phase1 = rng.nextDouble() * 2 * Math.PI
        val phase2 = rng.nextDouble() * 2 * Math.PI
        val out = ArrayList<LatLng>(points.size)
        var arc = 0.0
        for (i in points.indices) {
            val p = points[i]
            if (i > 0) arc += Geo.distanceM(points[i - 1], p)
            if (i == 0 || i == points.size - 1) {
                out += p
                continue
            }
            val prev = points[i - 1]
            val next = points[i + 1]
            // Local perpendicular in metres (east/north).
            val kx = 111_320.0 * cos(Math.toRadians(p.lat))
            val ky = 111_320.0
            val dx = (next.lng - prev.lng) * kx
            val dy = (next.lat - prev.lat) * ky
            val len = sqrt(dx * dx + dy * dy)
            if (len < 1e-9) {
                out += p
                continue
            }
            val nx = -dy / len
            val ny = dx / len
            val offset = Wobble.AMPLITUDE_M * (
                0.65 * sin(2 * Math.PI * arc / Wobble.WAVELENGTH_A_M + phase1) +
                    0.35 * sin(2 * Math.PI * arc / Wobble.WAVELENGTH_B_M + phase2)
                )
            out += LatLng(p.lat + ny * offset / ky, p.lng + nx * offset / kx)
        }
        return out
    }

    internal object Wobble {
        const val AMPLITUDE_M = 1.1
        const val WAVELENGTH_A_M = 41.0
        const val WAVELENGTH_B_M = 17.0
    }
}

/**
 * Walkable road network parsed from an OpenStreetMap Overpass API response
 * (`[out:json];(way["highway"](bbox););out body;>;out skel qt;`).
 *
 * Why this exists (12-17 map review): the synthesizer used to inscribe a wavy ellipse in
 * the fence bounding box and pull a straight chord to each checkpoint, which on the real
 * map looked like a geometric ring with a diagonal line cutting through campus buildings.
 * Routing over the real walkable network keeps the run on roads: Dijkstra shortest paths
 * between consecutive checkpoints in declared order, closed back to the first checkpoint.
 *
 * Checkpoints usually sit a few metres off a mapped road (a track field, a building
 * entrance), so each checkpoint is snapped to the nearest point on the nearest road edge
 * (the edge is split there) and connected by a short straight connector. The route then
 * passes through the checkpoint's exact coordinates.
 *
 * The graph is small (a campus bbox is a few hundred nodes), so all searches are plain
 * Dijkstra with a priority queue and no preprocessing.
 */
class RoadNetwork private constructor(
    private val lat: DoubleArray,
    private val lng: DoubleArray,
    private val edges: List<Edge>,
) : WalkRouteSource {
    internal data class Edge(val a: Int, val b: Int, val lengthM: Double)
    private data class Link(val to: Int, val lengthM: Double)

    /** Number of walkable edges parsed from the Overpass response. */
    val edgeCount: Int get() = edges.size

    /**
     * True when every checkpoint is within [maxSnapM] of some road node — the cheap
     * "does this cached graph belong to this campus" test used by [RoadNetworkStore].
     */
    fun covers(checkpoints: List<LatLng>, maxSnapM: Double = 300.0): Boolean {
        if (edges.isEmpty()) return false
        for (cp in checkpoints) {
            var best = Double.MAX_VALUE
            for (i in lat.indices) {
                val d = Geo.distanceM(cp, LatLng(lat[i], lng[i]))
                if (d < best) best = d
                if (best <= maxSnapM) break
            }
            if (best > maxSnapM) return false
        }
        return true
    }

    /**
     * Routes a closed loop through [checkpoints] in the given (declared) order.
     *
     * Returns null when the network cannot serve the request — no edges, an unreachable
     * checkpoint, or a single lap already longer than [targetDistanceM] — so the caller
     * can fall back to the ellipse synthesizer.
     */
    override fun routeLoop(checkpoints: List<LatLng>, targetDistanceM: Int, seed: Long): RoadRoute? {
        if (checkpoints.isEmpty() || edges.isEmpty() || targetDistanceM <= 0) return null

        // Mutable adjacency over the base nodes plus the virtual snap/checkpoint nodes.
        val adj = ArrayList<ArrayList<Link>>(lat.size + checkpoints.size * 2)
        for (i in lat.indices) adj.add(ArrayList())
        for (e in edges) {
            adj[e.a] += Link(e.b, e.lengthM)
            adj[e.b] += Link(e.a, e.lengthM)
        }
        val nodeLat = lat.toMutableList()
        val nodeLng = lng.toMutableList()
        val cpNodes = IntArray(checkpoints.size)

        for ((ci, cp) in checkpoints.withIndex()) {
            // Nearest point on any base edge.
            var bestDist = Double.MAX_VALUE
            var bestEdge = -1
            var bestQ = cp
            for (ei in edges.indices) {
                val e = edges[ei]
                val a = LatLng(lat[e.a], lng[e.a])
                val b = LatLng(lat[e.b], lng[e.b])
                val proj = projectOnSegment(cp, a, b)
                if (proj.distM < bestDist) {
                    bestDist = proj.distM
                    bestEdge = ei
                    bestQ = proj.point
                }
            }
            if (bestEdge < 0) return null
            val e = edges[bestEdge]

            // Split a-b at the snap point.
            val snapIdx = nodeLat.size
            nodeLat += bestQ.lat
            nodeLng += bestQ.lng
            val cpIdx = nodeLat.size
            nodeLat += cp.lat
            nodeLng += cp.lng
            adj.add(ArrayList())
            adj.add(ArrayList())

            removeLink(adj[e.a], e.b)
            removeLink(adj[e.b], e.a)
            val aLat = LatLng(lat[e.a], lng[e.a])
            val bLat = LatLng(lat[e.b], lng[e.b])
            val lenA = Geo.distanceM(aLat, bestQ)
            val lenB = Geo.distanceM(bestQ, bLat)
            if (lenA > 0.0) {
                adj[e.a] += Link(snapIdx, lenA)
                adj[snapIdx] += Link(e.a, lenA)
            }
            if (lenB > 0.0) {
                adj[snapIdx] += Link(e.b, lenB)
                adj[e.b] += Link(snapIdx, lenB)
            }
            if (bestDist > 0.0) {
                adj[snapIdx] += Link(cpIdx, bestDist)
                adj[cpIdx] += Link(snapIdx, bestDist)
            }
            cpNodes[ci] = cpIdx
        }

        // Dijkstra legs between consecutive checkpoints (cyclic).
        val loop = ArrayList<LatLng>()
        val pinArcs = DoubleArray(checkpoints.size)
        var loopLen = 0.0
        for (i in checkpoints.indices) {
            pinArcs[i] = loopLen
            val path = shortestPath(adj, cpNodes[i], cpNodes[(i + 1) % checkpoints.size]) ?: return null
            for (k in 1 until path.size) {
                val node = path[k]
                val p = LatLng(nodeLat[node], nodeLng[node])
                if (loop.isNotEmpty()) {
                    val d = Geo.distanceM(loop.last(), p)
                    if (d <= 0.0) continue
                    loopLen += d
                }
                loop += p
            }
        }
        if (loop.size < 3 || loopLen <= 0.0) return null
        // The loop must start/end at checkpoint 0.
        if (Geo.distanceM(loop.first(), loop.last()) > 0.5) {
            loopLen += Geo.distanceM(loop.last(), loop.first())
            loop += loop.first()
        }
        if (loopLen > targetDistanceM) return null
        return RoadRoute(loop, loopLen, pinArcs.toList(), seed = seed)
    }

    private data class Projection(val t: Double, val point: LatLng, val distM: Double)

    private fun projectOnSegment(p: LatLng, a: LatLng, b: LatLng): Projection {
        val kx = 111_320.0 * cos(Math.toRadians(p.lat))
        val ky = 111_320.0
        val px = (p.lng - a.lng) * kx
        val py = (p.lat - a.lat) * ky
        val bx = (b.lng - a.lng) * kx
        val by = (b.lat - a.lat) * ky
        val len2 = bx * bx + by * by
        val t = if (len2 <= 0.0) 0.0 else ((px * bx + py * by) / len2).coerceIn(0.0, 1.0)
        val q = LatLng(a.lat + (b.lat - a.lat) * t, a.lng + (b.lng - a.lng) * t)
        return Projection(t, q, Geo.distanceM(p, q))
    }

    private fun removeLink(list: ArrayList<Link>, to: Int) {
        val idx = list.indexOfFirst { it.to == to }
        if (idx >= 0) list.removeAt(idx)
    }

    private fun shortestPath(adj: List<List<Link>>, from: Int, to: Int): List<Int>? {
        if (from == to) return listOf(from)
        val dist = DoubleArray(adj.size) { Double.POSITIVE_INFINITY }
        val prev = IntArray(adj.size) { -1 }
        val queue = PriorityQueue<Pair<Double, Int>>(compareBy { it.first })
        dist[from] = 0.0
        queue += 0.0 to from
        while (queue.isNotEmpty()) {
            val (d, u) = queue.poll()
            if (d > dist[u]) continue
            if (u == to) break
            for (link in adj[u]) {
                val nd = d + link.lengthM
                if (nd < dist[link.to]) {
                    dist[link.to] = nd
                    prev[link.to] = u
                    queue += nd to link.to
                }
            }
        }
        if (dist[to] == Double.POSITIVE_INFINITY) return null
        val path = ArrayList<Int>()
        var cur = to
        while (cur != -1) {
            path += cur
            if (cur == from) break
            cur = prev[cur]
        }
        if (path.last() != from) return null
        path.reverse()
        return path
    }

    companion object {
        /**
         * Highway classes a runner can legally use. Motorways/trunk roads and anything
         * under construction are excluded; `service` covers campus lanes and parking
         * aisles, which is what most Chinese campuses have mapped in OSM.
         */
        private val WALKABLE_HIGHWAYS = setOf(
            "footway", "path", "pedestrian", "steps", "living_street", "residential",
            "service", "unclassified", "tertiary", "secondary", "primary", "track",
            "cycleway", "road",
        )

        /** Parses an Overpass `out body; >; out skel qt;` JSON response; null when unusable. */
        fun fromOverpassJson(json: String): RoadNetwork? {
            val root = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject ?: return null
            val elements = root["elements"] as? JsonArray ?: return null
            val idToIndex = HashMap<Long, Int>()
            val lats = ArrayList<Double>()
            val lngs = ArrayList<Double>()
            for (el in elements) {
                val o = el as? JsonObject ?: continue
                if (o.string("type") != "node") continue
                val id = o.long("id") ?: continue
                val la = o.double("lat") ?: continue
                val lo = o.double("lon") ?: continue
                if (id !in idToIndex) {
                    idToIndex[id] = lats.size
                    lats += la
                    lngs += lo
                }
            }
            val edges = ArrayList<Edge>()
            for (el in elements) {
                val o = el as? JsonObject ?: continue
                if (o.string("type") != "way") continue
                val tags = o["tags"] as? JsonObject
                val highway = (tags?.get("highway") as? JsonPrimitive)?.contentOrNull
                if (highway !in WALKABLE_HIGHWAYS) continue
                val nodes = o["nodes"] as? JsonArray ?: continue
                var prev = -1
                for (n in nodes) {
                    val raw = n as? JsonPrimitive ?: continue
                    val idx = idToIndex[raw.longOrNull ?: continue] ?: continue
                    if (prev >= 0 && prev != idx) {
                        val len = Geo.distanceM(LatLng(lats[prev], lngs[prev]), LatLng(lats[idx], lngs[idx]))
                        if (len > 0.0) edges += Edge(prev, idx, len)
                    }
                    prev = idx
                }
            }
            if (edges.isEmpty()) return null
            return RoadNetwork(lats.toDoubleArray(), lngs.toDoubleArray(), edges)
        }

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.long(key: String): Long? =
            (this[key] as? JsonPrimitive)?.longOrNull

        private fun JsonObject.double(key: String): Double? =
            (this[key] as? JsonPrimitive)?.doubleOrNull
    }
}
