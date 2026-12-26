package ru.ruscrafting.farms.domain

import java.lang.Math.floorMod

object FarmGuidancePlanner {
    /** One real, unfinished cell near the middle of each separated patch. Never mark the gap between fields. */
    fun centers(plots: Collection<FarmPlotPosition>, limit: Int = 6, radius: Int = 9): List<FarmPlotPosition> {
        require(limit > 0 && radius >= 0)
        if (plots.isEmpty()) return emptyList()
        val order = compareBy(FarmPlotPosition::x, FarmPlotPosition::z, FarmPlotPosition::y)
        val sorted = plots.sortedWith(order)
        val seeds = mutableListOf(sorted.first())
        val distances = LongArray(sorted.size) { Long.MAX_VALUE }
        while (seeds.size < limit) {
            var farthest = -1
            var distance = radius.toLong() * radius
            for (i in sorted.indices) {
                val nearest = minOf(distances[i], FarmPlotGeometry.horizontalDistanceSquared(sorted[i], seeds.last()))
                distances[i] = nearest
                if (nearest > distance) {
                    farthest = i
                    distance = nearest
                }
            }
            if (farthest < 0) break
            seeds += sorted[farthest]
        }
        return sorted.groupBy { plot -> seeds.minBy { FarmPlotGeometry.horizontalDistanceSquared(plot, it) } }
            .values.mapNotNull(FarmPlotGeometry::center)
    }

    fun individualMissingPlots(
        remaining: Collection<FarmPlotPosition>,
        threshold: Int,
    ): List<FarmPlotPosition> {
        require(threshold > 0) { "Missing plot threshold must be positive" }
        if (remaining.isEmpty() || remaining.size > threshold) return emptyList()
        return remaining.sortedWith(compareBy(FarmPlotPosition::world, FarmPlotPosition::x, FarmPlotPosition::y, FarmPlotPosition::z))
    }
}

object FarmDeliveryPlanner {
    private const val NEAREST_CANDIDATE_LIMIT = 24
    private const val SPREAD_CANDIDATE_LIMIT = 1_024

    fun selectAnchor(
        candidates: Collection<FarmDeliveryPosition>,
        anchorX: Double,
        anchorZ: Double,
        selectionIndex: Int,
    ): FarmDeliveryPosition? {
        val nearest = candidates
            .sortedWith(
                compareBy<FarmDeliveryPosition> { position ->
                    val dx = position.x - anchorX
                    val dz = position.z - anchorZ
                    dx * dx + dz * dz
                }.thenBy(FarmDeliveryPosition::x)
                    .thenBy(FarmDeliveryPosition::y)
                    .thenBy(FarmDeliveryPosition::z),
            )
            .take(NEAREST_CANDIDATE_LIMIT)
        if (nearest.isEmpty()) return null
        return nearest[floorMod(selectionIndex, nearest.size)]
    }

    fun selectTargets(
        candidates: Collection<FarmDeliveryPosition>,
        objectiveX: Double,
        objectiveZ: Double,
        participants: Collection<Pair<Double, Double>>,
        minimumObjectiveDistance: Double,
        maximumParticipantDistance: Double,
        targetCount: Int,
        selectionIndex: Long,
        minimumTargetDistance: Double = 0.0,
    ): List<FarmDeliveryPosition> {
        require(minimumObjectiveDistance >= 0.0 && minimumObjectiveDistance.isFinite()) {
            "Minimum objective distance is invalid"
        }
        require(maximumParticipantDistance > 0.0 && maximumParticipantDistance.isFinite()) {
            "Maximum participant distance is invalid"
        }
        require(targetCount > 0) { "Placement target count must be positive" }
        require(minimumTargetDistance >= 0.0 && minimumTargetDistance.isFinite()) {
            "Minimum target distance is invalid"
        }
        val unique = candidates.distinct().sortedWith(
            compareBy(FarmDeliveryPosition::world, FarmDeliveryPosition::x, FarmDeliveryPosition::y, FarmDeliveryPosition::z),
        )
        if (unique.isEmpty()) return emptyList()
        val minimumSquared = minimumObjectiveDistance * minimumObjectiveDistance
        val objectiveSafe = unique.filter { candidate ->
            horizontalDistanceSquared(candidate.x, candidate.z, objectiveX, objectiveZ) >= minimumSquared
        }.ifEmpty { unique }
        val maximumSquared = maximumParticipantDistance * maximumParticipantDistance
        val participantSafe = objectiveSafe.filter { candidate ->
            participants.isEmpty() || participants.minOf { (x, z) ->
                horizontalDistanceSquared(candidate.x, candidate.z, x, z)
            } <= maximumSquared
        }.ifEmpty { objectiveSafe }
        val nearest = participantSafe.sortedWith(
            compareBy<FarmDeliveryPosition> { candidate ->
                participants.minOfOrNull { (x, z) -> horizontalDistanceSquared(candidate.x, candidate.z, x, z) }
                    ?: horizontalDistanceSquared(candidate.x, candidate.z, objectiveX, objectiveZ)
            }.thenBy(FarmDeliveryPosition::x)
                .thenBy(FarmDeliveryPosition::y)
                .thenBy(FarmDeliveryPosition::z),
        ).take(maxOf(SPREAD_CANDIDATE_LIMIT, targetCount))
        val selected = mutableListOf(nearest[floorMod(selectionIndex, nearest.size.toLong()).toInt()])
        val minimumTargetDistanceSquared = minimumTargetDistance * minimumTargetDistance
        while (selected.size < minOf(targetCount, nearest.size)) {
            val remaining = nearest.asSequence().filterNot(selected::contains).toList()
            val sufficientlyDistant = remaining.filter { candidate ->
                selected.all { existing ->
                    horizontalDistanceSquared(candidate.x, candidate.z, existing.x, existing.z) >= minimumTargetDistanceSquared
                }
            }
            val pool = sufficientlyDistant.ifEmpty { remaining }
            val next = pool.maxWithOrNull(
                compareBy<FarmDeliveryPosition> { candidate ->
                    selected.minOf { existing ->
                        horizontalDistanceSquared(candidate.x, candidate.z, existing.x, existing.z)
                    }
                }.thenByDescending { candidate ->
                    participants.minOfOrNull { (x, z) -> horizontalDistanceSquared(candidate.x, candidate.z, x, z) }
                        ?: 0.0
                }.thenByDescending(FarmDeliveryPosition::x)
                    .thenByDescending(FarmDeliveryPosition::z),
            ) ?: break
            selected += next
        }
        return selected
    }

    private fun horizontalDistanceSquared(firstX: Double, firstZ: Double, secondX: Double, secondZ: Double): Double {
        val dx = firstX - secondX
        val dz = firstZ - secondZ
        return dx * dx + dz * dz
    }
}
