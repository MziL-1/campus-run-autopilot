package dev.campusrun.core.track

import dev.campusrun.core.policy.LatLng

/**
 * A source of real walkable routes for a run (plan A of the 12-17 map review): given the
 * run's checkpoints in declared order it returns a closed [RoadRoute] loop, or null when
 * it cannot serve the request (the synthesizer then falls back to the synthetic ellipse).
 */
interface WalkRouteSource {
    fun routeLoop(checkpoints: List<LatLng>, targetDistanceM: Int, seed: Long): RoadRoute?
}
