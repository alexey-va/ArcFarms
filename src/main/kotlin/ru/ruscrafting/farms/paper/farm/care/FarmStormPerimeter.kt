package ru.ruscrafting.farms.paper.farm.care

import ru.ruscrafting.farms.domain.FarmCarePlanner
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.domain.FarmCareTarget
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointPosition
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Pick real beds on the outer edge, ignoring interior gaps such as irrigation holes. */
internal fun stormAnchors(patch: List<FarmPlotPosition>, count: Int, seed: Long): List<FarmCareTarget> {
    if (patch.isEmpty() || count == 0) return emptyList()
    val edge = linkedSetOf<FarmPlotPosition>()
    for (row in patch.groupBy { it.z }.values) {
        edge += row.minBy { it.x }
        edge += row.maxBy { it.x }
    }
    for (column in patch.groupBy { it.x }.values) {
        edge += column.minBy { it.z }
        edge += column.maxBy { it.z }
    }
    val chosen = FarmCarePlanner.corners(edge).take(count).toMutableList()
    // On a rounded field a corner may be several blocks short of an actual extremum.
    for (extreme in listOf(edge.minBy { it.x }, edge.maxBy { it.x }, edge.minBy { it.z }, edge.maxBy { it.z })) {
        if (chosen.size >= count) break
        if (extreme.x !in chosen.minOf { it.x }..chosen.maxOf { it.x } ||
            extreme.z !in chosen.minOf { it.z }..chosen.maxOf { it.z }) chosen += extreme
    }
    fun FarmPlotPosition.point() = FarmPointPosition(world, x + .5, y + 1.05, z + .5)
    // A very small patch can have fewer distinct outer beds than workers' assigned actions.
    edge.removeAll(chosen.toSet())
    while (chosen.size < count) {
        if (edge.isEmpty()) edge += patch.filterNot { it in chosen }
        val next = FarmCarePlanner.relocate(edge, chosen.map { it.point() }, seed) ?: break
        chosen += next
        edge.remove(next)
    }
    val x = (chosen.minOf { it.x }.toDouble() + chosen.maxOf { it.x }) / 2
    val z = (chosen.minOf { it.z }.toDouble() + chosen.maxOf { it.z }) / 2
    return chosen.sortedBy { atan2(it.z - z, it.x - x) }.mapIndexed { index, plot ->
        FarmCareTarget(index, FarmCareRole.COVER_ANCHOR, plot.point())
    }
}

/** Fit once per scene, including the corners of every active bed even when the saved stakes predate this layout. */
internal class FarmStormFootprint(
    val x: Double, val z: Double, val yaw: Double, val halfWidth: Float, val halfLength: Float,
) {
    companion object {
        fun fit(targets: List<FarmCareTarget>, patch: List<FarmPlotPosition>): FarmStormFootprint {
            val world = targets.first().position.world
            fun measure(yaw: Double): FarmStormFootprint {
                val c = cos(yaw)
                val s = sin(yaw)
                var left = Double.POSITIVE_INFINITY
                var right = Double.NEGATIVE_INFINITY
                var near = Double.POSITIVE_INFINITY
                var far = Double.NEGATIVE_INFINITY
                fun include(x: Double, z: Double) {
                    val cross = c * x - s * z
                    val along = s * x + c * z
                    left = minOf(left, cross)
                    right = maxOf(right, cross)
                    near = minOf(near, along)
                    far = maxOf(far, along)
                }
                for (target in targets) include(target.position.x, target.position.z)
                for (bed in patch) if (bed.world == world) include(bed.x + .5, bed.z + .5)
                val cross = (left + right) / 2
                val along = (near + far) / 2
                val margin = (abs(c) + abs(s)) / 2 + .14
                return FarmStormFootprint(c * cross + s * along, c * along - s * cross, yaw,
                    ((right - left) / 2 + margin).toFloat(), ((far - near) / 2 + margin).toFloat())
            }
            // The terraces of sp11 run diagonally. A north-aligned rectangle also covers adjacent fields.
            val best = (0 until 90 step 5).map { measure(Math.toRadians(it.toDouble())) }
                .minBy { it.halfWidth * it.halfLength }
            return if (best.halfWidth <= best.halfLength) best else measure(best.yaw + Math.PI / 2)
        }
    }
}
