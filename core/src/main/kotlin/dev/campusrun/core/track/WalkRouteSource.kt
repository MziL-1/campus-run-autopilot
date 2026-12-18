package dev.campusrun.core.track

import dev.campusrun.core.policy.LatLng
import dev.campusrun.core.policy.RunPolicy

/**
 * A planned route for one run: where the checkpoints are passed and the polyline for a
 * requested total length.
 *
 * Implementations: [RoadRoute] (a loop through the checkpoints repeated until the target
 * length) and [OverlayRoutePlan] (a checkpoint tour + repeated track laps).
 */
interface RoutePlan {
    /** Arc (metres from the route start) of each checkpoint's first pass, in declared order. */
    val pinArcsM: List<Double>

    /** Every arc up to [upToM] where checkpoint [pinIndex] is passed (loop routes repeat pins). */
    fun passesOf(pinIndex: Int, upToM: Double): List<Double>

    /** Polyline covering [lengthM] metres; must be at least the checkpoint tour length. */
    fun polyline(lengthM: Double): List<LatLng>
}

/**
 * A source of real walkable routes for a run (plan A of the 12-17 map review): given the
 * run's checkpoints in declared order it returns a [RoutePlan], or null when it cannot
 * serve the request (the synthesizer then falls back to the synthetic ellipse).
 */
interface WalkRouteSource {
    fun routeLoop(checkpoints: List<LatLng>, targetDistanceM: Int, seed: Long): RoutePlan?
}

/**
 * The checkpoints of [policy] in the order the route must pass them: the server's issued
 * order when present (`fivePointJson` positions), else required-then-optional, with any
 * extra issued points appended. Used for route-source lookup/fetch so an Amap leg list is
 * keyed by the same sequence the synthesizer routes through.
 */
fun routeCheckpoints(policy: RunPolicy): List<LatLng> {
    val declared = if (policy.issuedPoints.isNotEmpty()) {
        policy.issuedPoints.map { it.gcj }
    } else {
        policy.requiredPoints + policy.optionalPoints
    }
    return (declared + policy.requiredPoints + policy.optionalPoints).distinct()
}
