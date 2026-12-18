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
    override val pinArcsM: List<Double>,
    private val seed: Long,
) : RoutePlan {
    override fun passesOf(pinIndex: Int, upToM: Double): List<Double> {
        val out = ArrayList<Double>()
        var arc = pinArcsM[pinIndex]
        while (arc < upToM) {
            out += arc
            arc += loopLengthM
        }
        return out
    }

    /**
     * A polyline of [lengthM] metres: as many complete laps of [loopPoints] as fit, then
     * the prefix of one more lap cut exactly at [lengthM]. Every lap after the first is
     * offset sideways by a small seeded wobble so repeated laps differ like a real
     * runner's lines do.
     */
    override fun polyline(lengthM: Double): List<LatLng> {
        require(lengthM > 0.0) { "route length must be positive, got $lengthM" }
        val laps = max(1, floor(lengthM / loopLengthM).toInt())
        val out = ArrayList<LatLng>()
        var total = 0.0
        for (lap in 0..laps) {
            val lapPoints = wobbleLap(loopPoints, lap, seed)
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
}

/**
 * A route for a campus with a [CampusOverlay]: the checkpoint tour (a prefix polyline from
 * checkpoint 0 through every checkpoint to the point where the track loop is joined),
 * followed by repeated laps of the 400 m track loop (counter-clockwise) until the target
 * length. Checkpoints are passed once, on the tour; laps only fill the distance.
 */
class OverlayRoutePlan internal constructor(
    private val prefix: List<LatLng>,
    private val loop: List<LatLng>,
    override val pinArcsM: List<Double>,
    private val seed: Long,
) : RoutePlan {
    private val prefixLengthM: Double = Geo.pathLengthM(prefix)
    private val loopLengthM: Double = Geo.pathLengthM(loop)

    override fun passesOf(pinIndex: Int, upToM: Double): List<Double> =
        if (pinArcsM[pinIndex] < upToM) listOf(pinArcsM[pinIndex]) else emptyList()

    override fun polyline(lengthM: Double): List<LatLng> {
        require(lengthM >= prefixLengthM - 1e-6) {
            "route length $lengthM is shorter than the checkpoint tour ($prefixLengthM)"
        }
        val out = ArrayList<LatLng>()
        var total = 0.0
        fun append(p: LatLng): Boolean {
            if (out.isEmpty()) {
                out += p
                return false
            }
            val last = out.last()
            if (last.lat == p.lat && last.lng == p.lng) return false
            val segLen = Geo.distanceM(last, p)
            if (total + segLen >= lengthM) {
                val remain = lengthM - total
                val f = if (segLen > 0.0) (remain / segLen).coerceIn(0.0, 1.0) else 0.0
                out += LatLng(last.lat + (p.lat - last.lat) * f, last.lng + (p.lng - last.lng) * f)
                return true
            }
            total += segLen
            out += p
            return false
        }
        for (p in prefix) {
            if (append(p)) return out
        }
        val laps = max(1, floor((lengthM - prefixLengthM) / loopLengthM).toInt() + 1)
        for (lap in 0 until laps) {
            val lapPoints = wobbleLap(loop, lap, seed)
            for (k in lapPoints.indices) {
                if (lap > 0 && k == 0) continue
                if (append(lapPoints[k])) return out
            }
        }
        return out
    }
}

/** Per-lap lateral wobble of a loop polyline; lap 0 is the untouched geometry. */
private fun wobbleLap(points: List<LatLng>, lap: Int, seed: Long): List<LatLng> {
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
        val offset = ROUTE_WOBBLE_AMPLITUDE_M * (
            0.65 * sin(2 * Math.PI * arc / 41.0 + phase1) +
                0.35 * sin(2 * Math.PI * arc / 17.0 + phase2)
            )
        out += LatLng(p.lat + ny * offset / ky, p.lng + nx * offset / kx)
    }
    return out
}

private const val ROUTE_WOBBLE_AMPLITUDE_M = 1.1

/** A checkpoint inside the field within this distance of the track loop is visited on the loop. */
private const val INSIDE_PIN_MAX_M = 15.0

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

    /**
     * Routes [checkpoints] (declared order) over the OSM graph constrained by [overlay]
     * (12-18 field review): OSM edges touching the field polygon are removed (工人路 and
     * the service road used to cut straight through the field), the track loop is added
     * as the only path inside the field, the entrances join the outside road network to
     * the loop, checkpoints inside the field are visited at the nearest loop node (within
     * [INSIDE_PIN_MAX_M]) and outside checkpoints attach to outside nodes only. The route
     * is the checkpoint tour followed by counter-clockwise track laps to the target.
     */
    fun routeWithOverlay(
        checkpoints: List<LatLng>,
        targetDistanceM: Int,
        seed: Long,
        overlay: CampusOverlay,
    ): RoutePlan? {
        if (checkpoints.isEmpty() || edges.isEmpty() || targetDistanceM <= 0) return null
        // Copy adjacency, clipping every OSM edge that touches the field polygon.
        val adj = ArrayList<ArrayList<Link>>(lat.size + overlay.trackLoop.size + overlay.entrances.size + checkpoints.size)
        for (i in lat.indices) adj.add(ArrayList())
        for (e in edges) {
            val a = LatLng(lat[e.a], lng[e.a])
            val b = LatLng(lat[e.b], lng[e.b])
            if (overlay.segmentCrossesField(a, b)) continue
            adj[e.a] += Link(e.b, e.lengthM)
            adj[e.b] += Link(e.a, e.lengthM)
        }
        val nodeLat = lat.toMutableList()
        val nodeLng = lng.toMutableList()
        fun addNode(p: LatLng): Int {
            nodeLat += p.lat
            nodeLng += p.lng
            adj.add(ArrayList())
            return nodeLat.size - 1
        }
        fun addUndirected(a: Int, b: Int) {
            val len = Geo.distanceM(LatLng(nodeLat[a], nodeLng[a]), LatLng(nodeLat[b], nodeLng[b]))
            if (len <= 0.0) return
            adj[a] += Link(b, len)
            adj[b] += Link(a, len)
        }
        fun nodeOf(i: Int): LatLng = LatLng(nodeLat[i], nodeLng[i])

        // Outside road nodes: base nodes not inside the field.
        val outsideRoad = (0 until lat.size).filter { !overlay.insideField(LatLng(lat[it], lng[it])) }

        // Track loop: closed polyline; drop a duplicated closing point for the node ring.
        val loopPts = if (overlay.trackLoop.size > 1 &&
            Geo.distanceM(overlay.trackLoop.first(), overlay.trackLoop.last()) < 0.5
        ) {
            overlay.trackLoop.dropLast(1)
        } else {
            overlay.trackLoop
        }
        if (loopPts.size < 3) return null
        val ring = loopPts.indices.map { addNode(loopPts[it]) }.toMutableList()
        for (i in ring.indices) addUndirected(ring[i], ring[(i + 1) % ring.size])

        // Nearest point on the loop: a gate or inside checkpoint attaches to the closest
        // point of the nearest loop SEGMENT (splitting that edge with a new ring node),
        // not to the nearest existing vertex. With sparse loops that keeps the connector
        // perpendicular to the track, so the field boundary is crossed right at the gate.
        fun nearestOnRing(p: LatLng): Int {
            var bestIdx = 0
            var bestT = 0.0
            var bestPoint = nodeOf(ring[0])
            var bestDist = Double.POSITIVE_INFINITY
            for (i in ring.indices) {
                val a = nodeOf(ring[i])
                val b = nodeOf(ring[(i + 1) % ring.size])
                val proj = projectOnSegment(p, a, b)
                if (proj.distM < bestDist) {
                    bestDist = proj.distM
                    bestIdx = i
                    bestT = proj.t
                    bestPoint = proj.point
                }
            }
            if (bestT <= 1e-9) return ring[bestIdx]
            if (bestT >= 1.0 - 1e-9) return ring[(bestIdx + 1) % ring.size]
            val a = ring[bestIdx]
            val b = ring[(bestIdx + 1) % ring.size]
            val node = addNode(bestPoint)
            adj[a].removeAll { it.to == b }
            adj[b].removeAll { it.to == a }
            addUndirected(a, node)
            addUndirected(node, b)
            ring.add(bestIdx + 1, node)
            return node
        }

        // Entrances: gate nodes joining outside roads and the track loop.
        val entranceNodes = IntArray(overlay.entrances.size)
        for ((i, gate) in overlay.entrances.withIndex()) {
            val node = addNode(gate)
            entranceNodes[i] = node
            outsideRoad.sortedBy { Geo.distanceM(nodeOf(it), gate) }.take(2).forEach { addUndirected(node, it) }
            addUndirected(node, nearestOnRing(gate))
        }

        // Checkpoint nodes: inside ones visit the nearest point of the track loop (no
        // straight cut across the field); outside ones attach to outside road/entrance
        // nodes only.
        val cpNodes = IntArray(checkpoints.size)
        for ((i, cp) in checkpoints.withIndex()) {
            if (overlay.insideField(cp)) {
                val nearLoop = nearestOnRing(cp)
                val d = Geo.distanceM(nodeOf(nearLoop), cp)
                cpNodes[i] = if (d <= INSIDE_PIN_MAX_M) nearLoop else {
                    val n = addNode(cp)
                    addUndirected(n, nearLoop)
                    n
                }
            } else {
                val n = addNode(cp)
                val cand = outsideRoad + entranceNodes.toList()
                cand.sortedBy { Geo.distanceM(nodeOf(it), cp) }.take(2).forEach { addUndirected(n, it) }
                cpNodes[i] = n
            }
        }

        fun dijkstraAll(from: Int): Pair<DoubleArray, IntArray> {
            val dist = DoubleArray(adj.size) { Double.POSITIVE_INFINITY }
            val prev = IntArray(adj.size) { -1 }
            val queue = PriorityQueue<Pair<Double, Int>>(compareBy { it.first })
            dist[from] = 0.0
            queue += 0.0 to from
            while (queue.isNotEmpty()) {
                val (d, u) = queue.poll()
                if (d > dist[u]) continue
                for (link in adj[u]) {
                    val nd = d + link.lengthM
                    if (nd < dist[link.to]) {
                        dist[link.to] = nd
                        prev[link.to] = u
                        queue += nd to link.to
                    }
                }
            }
            return dist to prev
        }
        fun pathTo(prev: IntArray, from: Int, to: Int): List<Int>? {
            val path = ArrayList<Int>()
            var cur = to
            while (cur != -1) {
                path += cur
                if (cur == from) break
                cur = prev[cur]
            }
            if (path.lastOrNull() != from) return null
            path.reverse()
            return path
        }

        val route = ArrayList<LatLng>()
        var arc = 0.0
        val pinArcs = DoubleArray(checkpoints.size)
        fun appendNode(node: Int) {
            val p = nodeOf(node)
            if (route.isEmpty()) {
                route += p
                return
            }
            val last = route.last()
            val d = Geo.distanceM(last, p)
            if (d <= 1e-9) return
            arc += d
            route += p
        }
        fun appendPath(path: List<Int>, skipFirst: Boolean) {
            for (k in path.indices) {
                if (k == 0 && skipFirst) continue
                appendNode(path[k])
            }
        }

        // Legs between consecutive checkpoints (declared order).
        appendNode(cpNodes[0])
        pinArcs[0] = 0.0
        for (i in 0 until checkpoints.size - 1) {
            val (dist, prev) = dijkstraAll(cpNodes[i])
            if (dist[cpNodes[i + 1]] == Double.POSITIVE_INFINITY) return null
            val path = pathTo(prev, cpNodes[i], cpNodes[i + 1]) ?: return null
            appendPath(path, skipFirst = true)
            pinArcs[i + 1] = arc
        }
        // From the last checkpoint to the nearest reachable track-loop node.
        val lastDij = dijkstraAll(cpNodes[checkpoints.size - 1])
        var joinNode = -1
        var joinDist = Double.POSITIVE_INFINITY
        for (n in ring) {
            if (lastDij.first[n] < joinDist) {
                joinDist = lastDij.first[n]
                joinNode = n
            }
        }
        if (joinNode < 0 || joinDist == Double.POSITIVE_INFINITY) return null
        val joinPath = pathTo(lastDij.second, cpNodes[checkpoints.size - 1], joinNode) ?: return null
        appendPath(joinPath, skipFirst = true)
        if (arc >= targetDistanceM) return null

        // Rotate the loop to start at the join node, keeping its CCW direction.
        val joinIdx = ring.indexOf(joinNode)
        if (joinIdx < 0) return null
        val rotated = ArrayList<LatLng>(ring.size + 1)
        for (k in ring.indices) rotated += nodeOf(ring[(joinIdx + k) % ring.size])
        rotated += rotated.first()
        return OverlayRoutePlan(route, rotated, pinArcs.toList(), seed)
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
