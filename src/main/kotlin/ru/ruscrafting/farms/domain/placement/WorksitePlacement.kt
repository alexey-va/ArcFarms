package ru.ruscrafting.farms.domain.placement

import ru.ruscrafting.farms.domain.DomainIdentifiers
import ru.ruscrafting.farms.domain.worksite.WorksiteDeterministicSeed
import ru.ruscrafting.farms.domain.worksite.WorksitePosition

/** Platform-neutral horizontal point consumed by reusable worksite placement strategies. */
data class WorksitePlacementPoint(
    val world: String,
    val x: Double,
    val y: Double,
    val z: Double,
) {
    init {
        require(DomainIdentifiers.isWorld(world)) { "Invalid placement world: $world" }
        require(listOf(x, y, z).all(Double::isFinite)) { "Placement coordinates must be finite" }
    }
}

fun WorksitePosition.toPlacementPoint(): WorksitePlacementPoint =
    WorksitePlacementPoint(world, x + 0.5, y.toDouble(), z + 0.5)

data class WorksitePlacementRequest(
    val count: Int,
    val seed: Long,
) {
    init {
        require(count >= 0) { "Placement count must not be negative" }
    }
}

/**
 * One replaceable spatial policy. Strategies receive canonical, unique points
 * from one worksite world and must return only points from that input.
 */
interface WorksitePlacementStrategy {
    val id: String

    fun select(
        candidates: List<WorksitePlacementPoint>,
        request: WorksitePlacementRequest,
        minimumSpacing: Double,
    ): List<WorksitePlacementPoint>
}

data class WorksitePlacementProfile(
    val strategy: WorksitePlacementStrategy,
    val minimumSpacing: Double = 0.0,
) {
    init {
        require(minimumSpacing.isFinite() && minimumSpacing >= 0.0) { "Placement spacing is invalid" }
    }
}

/** Named defaults let an event choose spatial intent without owning its algorithm. */
object WorksitePlacementProfiles {
    fun balancedRing(minimumSpacing: Double): WorksitePlacementProfile =
        WorksitePlacementProfile(BalancedRingPlacementStrategy, minimumSpacing)

    fun evenSpread(minimumSpacing: Double = 0.0): WorksitePlacementProfile =
        WorksitePlacementProfile(FarthestPointPlacementStrategy, minimumSpacing)
}

/**
 * Adapts any event-owned candidate type to a shared strategy and maps the
 * selected canonical points back to the original values.
 */
object WorksitePlacementPlanner {
    /**
     * Stable pseudo-random ordering for event candidate pools. The same seed can be replayed after a restart;
     * changing the objective sequence changes the sampled area without introducing event-local hash functions.
     */
    fun <T> seededOrder(
        candidates: Collection<T>,
        seed: Long,
        positionOf: (T) -> WorksitePlacementPoint,
    ): List<T> {
        val valuesByPoint = valuesByPoint(candidates, positionOf)
        return valuesByPoint.keys.sortedWith(
            compareBy<WorksitePlacementPoint> { point ->
                WorksiteDeterministicSeed.positionScore(seed, point)
            }.then(POINT_ORDER),
        ).map(valuesByPoint::getValue)
    }

    /** Same deterministic prefix as seededOrder, without sorting the entire field for a few anchors. */
    fun <T> seededPrefix(
        candidates: Collection<T>,
        seed: Long,
        count: Int,
        positionOf: (T) -> WorksitePlacementPoint,
    ): List<T> {
        require(count >= 0)
        if (count == 0 || candidates.isEmpty()) return emptyList()
        val byPoint = valuesByPoint(candidates, positionOf)
        val order = compareBy<WorksitePlacementPoint> { WorksiteDeterministicSeed.positionScore(seed, it) }
            .then(POINT_ORDER)
        val best = java.util.PriorityQueue(minOf(count, byPoint.size), order.reversed())
        for (point in byPoint.keys) {
            if (best.size == count) {
                if (order.compare(point, best.peek()) >= 0) continue
                best.remove()
            }
            best.add(point)
        }
        return best.sortedWith(order).map(byPoint::getValue)
    }

    fun <T> select(
        candidates: Collection<T>,
        request: WorksitePlacementRequest,
        profile: WorksitePlacementProfile,
        positionOf: (T) -> WorksitePlacementPoint,
    ): List<T> {
        if (request.count == 0 || candidates.isEmpty()) return emptyList()
        val valuesByPoint = valuesByPoint(candidates, positionOf)
        val available = valuesByPoint.keys.sortedWith(POINT_ORDER)
        require(available.map(WorksitePlacementPoint::world).distinct().size == 1) {
            "A placement request must belong to exactly one worksite world"
        }
        if (available.size <= request.count) return available.map(valuesByPoint::getValue)

        val selected = profile.strategy.select(available, request, profile.minimumSpacing)
        require(selected.size == minOf(request.count, available.size)) {
            "Placement strategy '${profile.strategy.id}' returned ${selected.size} points for ${request.count} requested"
        }
        require(selected.distinct().size == selected.size && selected.all(valuesByPoint::containsKey)) {
            "Placement strategy '${profile.strategy.id}' returned duplicate or foreign points"
        }
        return selected.map(valuesByPoint::getValue)
    }

    private fun <T> valuesByPoint(
        candidates: Collection<T>,
        positionOf: (T) -> WorksitePlacementPoint,
    ): LinkedHashMap<WorksitePlacementPoint, T> = linkedMapOf<WorksitePlacementPoint, T>().also { values ->
        candidates.distinct().forEach { value ->
            val point = positionOf(value)
            require(values.put(point, value) == null) {
                "Placement candidates contain duplicate point $point"
            }
        }
    }

    internal val POINT_ORDER = compareBy<WorksitePlacementPoint>(
        WorksitePlacementPoint::world,
        WorksitePlacementPoint::y,
        WorksitePlacementPoint::x,
        WorksitePlacementPoint::z,
    )
}
