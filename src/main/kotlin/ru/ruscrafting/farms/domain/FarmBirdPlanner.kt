package ru.ruscrafting.farms.domain

import ru.ruscrafting.farms.domain.worksite.WorksiteDeterministicSeed

/** Deterministically spreads a small flock over the full indexed field. */
object FarmBirdPlanner {
    fun select(
        beds: Collection<FarmPlotPosition>,
        count: Int,
        sequence: Long,
    ): List<FarmPlotPosition> {
        require(count in 0..64) { "Farm bird count is invalid" }
        val available = beds.distinct().sortedWith(
            compareBy<FarmPlotPosition> { it.world }.thenBy { it.x }.thenBy { it.z }.thenBy { it.y },
        )
        if (available.isEmpty() || count == 0) return emptyList()
        val mixed = WorksiteDeterministicSeed.derive(sequence, 0x42495244L)
        val first = java.lang.Math.floorMod((mixed xor (mixed ushr 32)).toInt(), available.size)
        // A plot's nearest bird only changes when the newest bird is nearer.
        // Canonical x/z/y order keeps the original tie-break without sorting each round.
        val selected = ArrayList<FarmPlotPosition>(minOf(available.size, count))
        val nearest = LongArray(available.size) { Long.MAX_VALUE }
        var next = first
        while (selected.size < count && next >= 0) {
            val chosen = available[next]
            selected += chosen
            nearest[next] = -1L
            next = -1
            var farthest = -1L
            for (index in available.indices) {
                if (nearest[index] < 0L) continue
                val distance = minOf(nearest[index], distanceSquared(available[index], chosen))
                nearest[index] = distance
                if (distance > farthest) {
                    farthest = distance
                    next = index
                }
            }
        }
        return selected
    }

    private fun distanceSquared(left: FarmPlotPosition, right: FarmPlotPosition): Long {
        if (left.world != right.world) return Long.MAX_VALUE
        val dx = left.x.toLong() - right.x
        val dz = left.z.toLong() - right.z
        return dx * dx + dz * dz
    }
}
