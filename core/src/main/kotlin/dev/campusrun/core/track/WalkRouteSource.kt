package dev.campusrun.core.track

import dev.campusrun.core.policy.LatLng
import dev.campusrun.core.policy.RunPolicy

/**
 * A source of real walkable routes for a run (plan A of the 12-17 map review): given the
 * run's checkpoints in declared order it returns a closed [RoadRoute] loop, or null when
 * it cannot serve the request (the synthesizer then falls back to the synthetic ellipse).
 */
interface WalkRouteSource {
    fun routeLoop(checkpoints: List<LatLng>, targetDistanceM: Int, seed: Long): RoadRoute?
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
