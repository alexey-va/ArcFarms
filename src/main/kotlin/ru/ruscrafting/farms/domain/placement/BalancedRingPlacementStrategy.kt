package ru.ruscrafting.farms.domain.placement

import ru.ruscrafting.farms.domain.worksite.WorksiteDeterministicSeed
import java.lang.Math.floorMod
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Favors varied targets on a middle ellipse, occasionally explores the wider
 * field, then falls back through the broad ring, all spaced points, and finally
 * spacing relaxation. No valid candidate is discarded by the preference.
 */
object BalancedRingPlacementStrategy : WorksitePlacementStrategy {
    override val id: String = "balanced_ring"

    override fun select(
        candidates: List<WorksitePlacementPoint>,
        request: WorksitePlacementRequest,
        minimumSpacing: Double,
    ): List<WorksitePlacementPoint> {
        val available = candidates.distinct().sortedWith(WorksitePlacementPlanner.POINT_ORDER)
        if (request.count == 0 || available.isEmpty()) return emptyList()
        if (available.size <= request.count) return available

        val geometry = geometry(available)
        val target = minOf(request.count, available.size)
        val selected = mutableListOf<WorksitePlacementPoint>()
        val radii = DoubleArray(available.size) { normalizedRadius(available[it], geometry) }
        val nearest = DoubleArray(available.size) { Double.POSITIVE_INFINITY }
        val minimumSpacingSquared = minimumSpacing * minimumSpacing

        // Each candidate only needs to check the latest pick. Preserve the tier ordering and
        // tie-breaks of the original ring search without rebuilding three lists for every slot.
        while (selected.size < target) {
            val aim = targetPoint(selected.size, target, request.seed)
            var winner = -1
            var bestTier = Int.MAX_VALUE
            var bestDistance = Double.POSITIVE_INFINITY
            for (index in available.indices) {
                if (nearest[index] < 0.0) continue
                val point = available[index]
                if (selected.isNotEmpty()) {
                    nearest[index] = minOf(nearest[index], horizontalDistanceSquared(point, selected.last()))
                }
                val tier = when {
                    nearest[index] < minimumSpacingSquared -> RELAXED
                    radii[index] in PREFERRED_RING || aim.explore && radii[index] in BROAD_RING -> 0
                    radii[index] in BROAD_RING -> 1
                    else -> 2
                }
                if (tier > bestTier) continue
                val distance = targetDistanceSquared(point, geometry, aim)
                val better = when {
                    tier < bestTier -> true
                    tier == RELAXED && nearest[index] != nearest[winner] -> nearest[index] > nearest[winner]
                    distance != bestDistance -> distance < bestDistance
                    nearest[index] != nearest[winner] -> nearest[index] > nearest[winner]
                    tier == RELAXED -> tieRank(point, request.seed) >= tieRank(available[winner], request.seed)
                    else -> {
                        val seed = request.seed xor selected.size.toLong()
                        tieRank(point, seed) < tieRank(available[winner], seed)
                    }
                }
                if (better) {
                    winner = index
                    bestTier = tier
                    bestDistance = distance
                }
            }
            selected += available[winner]
            nearest[winner] = -1.0
        }
        return selected
    }

    private fun geometry(positions: Collection<WorksitePlacementPoint>): FieldGeometry = FieldGeometry(
        centerX = (positions.minOf(WorksitePlacementPoint::x) + positions.maxOf(WorksitePlacementPoint::x)) / 2.0,
        centerZ = (positions.minOf(WorksitePlacementPoint::z) + positions.maxOf(WorksitePlacementPoint::z)) / 2.0,
        halfWidth = (positions.maxOf(WorksitePlacementPoint::x) - positions.minOf(WorksitePlacementPoint::x)) / 2.0,
        halfDepth = (positions.maxOf(WorksitePlacementPoint::z) - positions.minOf(WorksitePlacementPoint::z)) / 2.0,
    )

    private fun targetPoint(slot: Int, count: Int, seed: Long): RingTarget {
        val phase = unit(WorksiteDeterministicSeed.orderScore(seed, PHASE_SALT)) * 2.0 * PI
        val explore = floorMod(
            WorksiteDeterministicSeed.orderScore(seed, (slot + 1L) * EXPLORE_SALT),
            EXPLORE_EVERY,
        ) == 0L
        val radiusUnit = unit(WorksiteDeterministicSeed.orderScore(seed, (slot + 1L) * RADIUS_SALT))
        val radius = if (explore) {
            BROAD_TARGET_MIN + radiusUnit * (BROAD_TARGET_MAX - BROAD_TARGET_MIN)
        } else {
            PREFERRED_TARGET_MIN + radiusUnit * (PREFERRED_TARGET_MAX - PREFERRED_TARGET_MIN)
        }
        val jitter = (unit(WorksiteDeterministicSeed.orderScore(seed, (slot + 1L) * ANGLE_SALT)) - 0.5) * ANGLE_JITTER
        val angle = phase + slot * (2.0 * PI / count) + jitter
        return RingTarget(radius * cos(angle), radius * sin(angle), explore)
    }

    private fun targetDistanceSquared(
        position: WorksitePlacementPoint,
        geometry: FieldGeometry,
        target: RingTarget,
    ): Double {
        val dx = normalized(position.x - geometry.centerX, geometry.halfWidth) - target.x
        val dz = normalized(position.z - geometry.centerZ, geometry.halfDepth) - target.z
        return dx * dx + dz * dz
    }

    private fun normalizedRadius(position: WorksitePlacementPoint, geometry: FieldGeometry): Double = hypot(
        normalized(position.x - geometry.centerX, geometry.halfWidth),
        normalized(position.z - geometry.centerZ, geometry.halfDepth),
    )

    private fun normalized(offset: Double, halfExtent: Double): Double = if (halfExtent == 0.0) 0.0 else offset / halfExtent

    private fun horizontalDistanceSquared(first: WorksitePlacementPoint, second: WorksitePlacementPoint): Double {
        if (first.world != second.world) return Double.POSITIVE_INFINITY
        val dx = first.x - second.x
        val dz = first.z - second.z
        return dx * dx + dz * dz
    }

    private fun unit(value: Long): Double = floorMod(value, UNIT_DENOMINATOR).toDouble() / UNIT_DENOMINATOR

    private fun tieRank(position: WorksitePlacementPoint, seed: Long): Long =
        WorksiteDeterministicSeed.positionScore(seed, position)

    private data class FieldGeometry(
        val centerX: Double,
        val centerZ: Double,
        val halfWidth: Double,
        val halfDepth: Double,
    )

    private data class RingTarget(val x: Double, val z: Double, val explore: Boolean)

    private const val RELAXED = 3
    private val PREFERRED_RING = 0.40..0.84
    private val BROAD_RING = 0.24..1.16
    private const val PREFERRED_TARGET_MIN = 0.52
    private const val PREFERRED_TARGET_MAX = 0.72
    private const val BROAD_TARGET_MIN = 0.30
    private const val BROAD_TARGET_MAX = 1.10
    private const val ANGLE_JITTER = 0.30
    private const val EXPLORE_EVERY = 9L
    private const val UNIT_DENOMINATOR = 1_000_003L
    private const val PHASE_SALT = 0x63D83595L
    private const val EXPLORE_SALT = 0x4F1BBCDCL
    private const val RADIUS_SALT = 0x2C1B3C6DL
    private const val ANGLE_SALT = 0x7A4D91E3L
}
