package ru.ruscrafting.farms.domain

import java.lang.Math.floorMod
import ru.ruscrafting.farms.domain.placement.WorksitePlacementPlanner
import ru.ruscrafting.farms.domain.placement.WorksitePlacementProfiles
import ru.ruscrafting.farms.domain.placement.WorksitePlacementRequest

object FarmCarePlanner {
    const val MAX_SPREAD_TARGETS = 256

    fun targetCount(activePlayers: Int, perPlayer: Int, maximum: Int, available: Int): Int {
        require(activePlayers >= 0 && perPlayer in 1..64 && maximum in 1..64 && available >= 0) {
            "Farm care target scaling is invalid"
        }
        return (activePlayers.coerceAtLeast(1).toLong() * perPlayer)
            .coerceAtMost(maximum.toLong()).coerceAtMost(available.toLong()).toInt()
    }

    /** Count the work once at stage selection, before any late arrivals or departures. */
    fun targetCount(type: FarmCareType, activePlayers: Int, perPlayer: Int, maximum: Int, available: Int): Int {
        val perWorker = when (type) {
            FarmCareType.IRRIGATION, FarmCareType.STORM_COVERS -> (perPlayer + 1) / 2
            // The first pollen pickup is one additional shared action.
            FarmCareType.POLLINATION -> (perPlayer / 2).coerceAtLeast(1)
            else -> perPlayer
        }
        val cap = if (type == FarmCareType.IRRIGATION || type == FarmCareType.STORM_COVERS ||
            type == FarmCareType.POLLINATION) (maximum + 1) / 2 else maximum
        return targetCount(activePlayers, perWorker, cap, available)
    }

    fun animals(activePlayers: Int, configured: Int): Int =
        if (activePlayers <= 1) minOf(3, configured) else configured

    internal fun scarecrows(
        beds: List<FarmPlotPosition>,
        activePlayers: Int,
        configuredCount: Int,
        minimumSpacing: Double,
        selectionIndex: Long,
        anchor: FarmPointPosition?,
    ): List<FarmCareTarget> {
        if (beds.isEmpty()) return emptyList()
        val count = if (activePlayers <= 1) minOf(3, configuredCount) else configuredCount
        // Use the entire indexed field, even when the current harvest patch is smaller.
        val plots = centralSpread(beds, minOf(count, beds.size), minimumSpacing, selectionIndex)
        val targets = plots.mapIndexed { index, plot ->
            val position = FarmPointPosition(plot.world, plot.x + 0.5, plot.y + 1.05, plot.z + 0.5)
            FarmCareTarget(index, FarmCareRole.SCARECROW, position)
        }
        return orient(targets, anchor)
    }

    fun orient(
        targets: List<FarmCareTarget>,
        anchor: FarmPointPosition?,
    ): List<FarmCareTarget> {
        if (anchor == null || targets.size <= 1) return targets
        val remaining = targets.toMutableList()
        val ordered = ArrayList<FarmCareTarget>(targets.size)
        var cursor = requireNotNull(anchor)
        while (remaining.isNotEmpty()) {
            val next = remaining.minWith(
                compareBy<FarmCareTarget> { target -> horizontalDistanceSquared(cursor, target.position) }
                    .thenBy(FarmCareTarget::id),
            )
            remaining.remove(next)
            ordered += next
            cursor = next.position
        }
        return ordered.mapIndexed { index, target -> target.copy(id = index) }
    }

    /** Collecting pollen is one shared step, regardless of which hive is used. */
    fun required(targets: List<FarmCareTarget>): Int {
        val hives = targets.count { it.role == FarmCareRole.HIVE }
        return targets.sumOf(FarmCareTarget::required) - (hives - 1).coerceAtLeast(0)
    }

    fun preserveProgress(
        previous: List<FarmCareTarget>,
        rebuilt: List<FarmCareTarget>,
    ): List<FarmCareTarget> {
        val previousByPosition = previous.associateBy { target -> target.role to target.position }
        val previousByRole = previous.groupBy(FarmCareTarget::role)
        val collected = previous.firstOrNull { it.role == FarmCareRole.HIVE && it.complete }
        val creditedHive = collected?.let { old ->
            rebuilt.firstOrNull { it.role == FarmCareRole.HIVE && it.position == old.position }
                ?: rebuilt.firstOrNull { it.role == FarmCareRole.HIVE }
        }
        return rebuilt.map { target ->
            if (target.role == FarmCareRole.HIVE) return@map target.copy(progress = if (target == creditedHive) 1 else 0)
            val old = previousByPosition[target.role to target.position]
                ?: previousByRole[target.role]?.singleOrNull()
            target.copy(progress = (old?.progress ?: 0).coerceAtMost(target.required))
        }
    }

    fun spread(
        candidates: Collection<FarmPlotPosition>,
        targetCount: Int,
        selectionIndex: Long,
    ): List<FarmPlotPosition> {
        require(targetCount in 1..MAX_SPREAD_TARGETS) { "Farm care target count is invalid" }
        return WorksitePlacementPlanner.select(
            candidates,
            WorksitePlacementRequest(targetCount, selectionIndex),
            WorksitePlacementProfiles.evenSpread(),
            FarmPlotPosition::toWorksitePlacementPoint,
        )
    }

    fun centralSpread(
        candidates: Collection<FarmPlotPosition>,
        targetCount: Int,
        minimumSpacing: Double,
        selectionIndex: Long,
    ): List<FarmPlotPosition> {
        require(targetCount in 1..MAX_SPREAD_TARGETS) { "Farm care target count is invalid" }
        return WorksitePlacementPlanner.select(
            candidates,
            WorksitePlacementRequest(targetCount, selectionIndex),
            WorksitePlacementProfiles.balancedRing(minimumSpacing),
            FarmPlotPosition::toWorksitePlacementPoint,
        )
    }

    fun corners(candidates: Collection<FarmPlotPosition>): List<FarmPlotPosition> {
        val unique = candidates.distinct()
        if (unique.size <= 4) return unique
        val minX = unique.minOf(FarmPlotPosition::x)
        val maxX = unique.maxOf(FarmPlotPosition::x)
        val minZ = unique.minOf(FarmPlotPosition::z)
        val maxZ = unique.maxOf(FarmPlotPosition::z)
        return listOf(minX to minZ, minX to maxZ, maxX to minZ, maxX to maxZ)
            .map { (x, z) ->
                unique.minWith(
                    compareBy<FarmPlotPosition> { candidate ->
                        val dx = candidate.x - x
                        val dz = candidate.z - z
                        dx * dx + dz * dz
                    }.thenBy(FarmPlotPosition::x).thenBy(FarmPlotPosition::z),
                )
            }
            .distinct()
    }

    fun relocate(
        candidates: Collection<FarmPlotPosition>,
        occupied: Collection<FarmPointPosition>,
        selectionIndex: Long,
    ): FarmPlotPosition? {
        val unique = candidates.distinct().sortedWith(
            compareBy(FarmPlotPosition::world, FarmPlotPosition::y, FarmPlotPosition::x, FarmPlotPosition::z),
        )
        if (unique.isEmpty()) return null
        if (occupied.isEmpty()) return unique[floorMod(selectionIndex, unique.size.toLong()).toInt()]
        val rotated = unique.drop(floorMod(selectionIndex, unique.size.toLong()).toInt()) +
            unique.take(floorMod(selectionIndex, unique.size.toLong()).toInt())
        return rotated.maxWithOrNull(
            compareBy<FarmPlotPosition> { candidate ->
                occupied.minOf { point ->
                    val dx = candidate.x + 0.5 - point.x
                    val dz = candidate.z + 0.5 - point.z
                    dx * dx + dz * dz
                }
            }.thenByDescending(FarmPlotPosition::x).thenByDescending(FarmPlotPosition::z),
        )
    }

    fun diseaseFrontier(
        candidates: Collection<FarmPlotPosition>,
        sources: Collection<FarmPointPosition>,
        radius: Double,
        selectionIndex: Long,
    ): FarmPlotPosition? {
        require(radius in 1.0..32.0) { "Farm disease spread radius is invalid" }
        if (sources.isEmpty()) return null
        val occupied = sources.mapTo(hashSetOf()) { source ->
            Triple(kotlin.math.floor(source.x).toInt(), kotlin.math.floor(source.y).toInt() - 1, kotlin.math.floor(source.z).toInt())
        }
        val radiusSquared = radius * radius
        val frontier = candidates.distinct().filter { candidate ->
            Triple(candidate.x, candidate.y, candidate.z) !in occupied && sources.any { source ->
                source.world == candidate.world && horizontalDistanceSquared(candidate, source) <= radiusSquared
            }
        }.sortedWith(compareBy(FarmPlotPosition::world, FarmPlotPosition::y, FarmPlotPosition::x, FarmPlotPosition::z))
        if (frontier.isEmpty()) return null
        return frontier[floorMod(selectionIndex, frontier.size.toLong()).toInt()]
    }

    private fun horizontalDistanceSquared(first: FarmPlotPosition, second: FarmPlotPosition): Int {
        val dx = first.x - second.x
        val dz = first.z - second.z
        return dx * dx + dz * dz
    }

    private fun horizontalDistanceSquared(first: FarmPointPosition, second: FarmPointPosition): Double {
        if (first.world != second.world) return Double.POSITIVE_INFINITY
        val dx = first.x - second.x
        val dz = first.z - second.z
        return dx * dx + dz * dz
    }

    private fun horizontalDistanceSquared(first: FarmPlotPosition, second: FarmPointPosition): Double {
        if (first.world != second.world) return Double.POSITIVE_INFINITY
        val dx = first.x + 0.5 - second.x
        val dz = first.z + 0.5 - second.z
        return dx * dx + dz * dz
    }
}
