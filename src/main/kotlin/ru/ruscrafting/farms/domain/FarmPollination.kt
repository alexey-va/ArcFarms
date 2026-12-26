package ru.ruscrafting.farms.domain

import kotlin.math.abs

/** Hives are equivalent refill stations. The flower assignment stays fixed if the operator moves the hive. */
internal object FarmPollination {
    const val HIVE_SIZE = 3
    private const val HIVE_SPACING = 7.0
    private const val FLOWER_RANGE = 20.0

    fun targets(
        hive: FarmPointPosition,
        patch: List<FarmPlotPosition>,
        beds: List<FarmPlotPosition>,
        count: Int,
        seed: Long,
        procedural: Boolean,
        previous: List<FarmCareTarget> = emptyList(),
    ): List<FarmCareTarget>? {
        val flowers = previous.filter { it.role == FarmCareRole.FLOWER_PATCH }.ifEmpty {
            val available = patch.filterNot { overlaps(hive, it.x + .5, it.z + .5) }
            if (available.isEmpty()) return null
            FarmCarePlanner.spread(available, minOf(count, available.size), seed).mapIndexed { index, plot ->
                FarmCareTarget(index + 1, FarmCareRole.FLOWER_PATCH,
                    FarmPointPosition(plot.world, plot.x + .5, plot.y + 1.05, plot.z + .5))
            }
        }
        if (flowers.any { !it.complete && overlaps(hive, it.position.x, it.position.z) }) return null
        val hives = mutableListOf(hive)
        if (procedural) {
            // Reserve a flat, loaded 3×3 footprint in the already captured outdoor bed index.
            val outdoor = beds.toHashSet()
            val candidates = beds.filter { bed ->
                val x = bed.x + .5
                val z = bed.z + .5
                bed.world == hive.world && farEnough(hive, x, z) &&
                    flowers.any { distanceSquared(it.position, x, z) <= FLOWER_RANGE * FLOWER_RANGE } &&
                    flowers.none { overlaps(it.position, x, z) } &&
                    (-1..1).all { dx -> (-1..1).all { dz -> bed.copy(x = bed.x + dx, z = bed.z + dz) in outdoor } }
            }
            FarmCarePlanner.centralSpread(candidates, 2, HIVE_SPACING, seed).forEach { bed ->
                val x = bed.x + .5
                val z = bed.z + .5
                if (hives.all { farEnough(it, x, z) }) hives += FarmPointPosition(bed.world, x, bed.y + 1.0, z)
            }
        }
        return hives.mapIndexed { index, point -> FarmCareTarget(index, FarmCareRole.HIVE, point) } +
            flowers.mapIndexed { index, target -> target.copy(id = hives.size + index) }
    }

    private fun overlaps(point: FarmPointPosition, x: Double, z: Double): Boolean =
        abs(point.x - x) < HIVE_SIZE / 2.0 + .6 && abs(point.z - z) < HIVE_SIZE / 2.0 + .6

    private fun farEnough(point: FarmPointPosition, x: Double, z: Double) =
        distanceSquared(point, x, z) >= HIVE_SPACING * HIVE_SPACING

    private fun distanceSquared(point: FarmPointPosition, x: Double, z: Double) =
        (point.x - x) * (point.x - x) + (point.z - z) * (point.z - z)
}
