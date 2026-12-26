package ru.ruscrafting.farms.domain

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import ru.ruscrafting.farms.domain.placement.WorksitePlacementPlanner
import kotlin.math.hypot

class FarmIncidentPlannerTest : FunSpec({
    val field = (0 until 60).flatMap { x ->
        (0 until 20).map { z -> FarmPlotPosition("world", x, 64, z) }
    }

    test("incident centers rotate and stay dispersed across the whole field") {
        val first = FarmIncidentPlanner.dispersedCenters(field, count = 3, selectionIndex = 1)
        val second = FarmIncidentPlanner.dispersedCenters(field, count = 3, selectionIndex = 2)

        first.size shouldBe 3
        second.size shouldBe 3
        (first.toSet() == second.toSet()) shouldBe false
        (first.minOf { a -> first.filterNot { it == a }.minOf { b -> distance(a, b) } } >= 300L) shouldBe true
    }

    test("incident centers use the middle ring without collapsing into the field center") {
        val selected = FarmIncidentPlanner.centralDispersedCenters(
            field,
            count = 3,
            minimumSpacing = 16.0,
            selectionIndex = 17L,
        )

        selected.size shouldBe 3
        selected.none { normalizedRadius(it, field) < 0.30 } shouldBe true
        selected.count { normalizedRadius(it, field) <= 0.90 } shouldBe 3
        (selected.minOf { a -> selected.filterNot { it == a }.minOf { b -> distance(a, b) } } >= 256L) shouldBe true
    }

    test("bounded seed selection preserves the order for repeated, small and large candidate pools") {
        for (n in listOf(0, 1, 7, 8, 11, field.size)) {
            val plots = field.take(n).reversed() + field.take(n)
            val full = WorksitePlacementPlanner.seededOrder(plots, 77L, FarmPlotPosition::toWorksitePlacementPoint)
            WorksitePlacementPlanner.seededPrefix(plots, 77L, 8, FarmPlotPosition::toWorksitePlacementPoint) shouldBe
                full.take(8)
        }
    }

    test("drought, disease and nests stay on one of two distant fields, including a new wave") {
        val split = field + field.map { it.copy(x = it.x + 180) }
        for (seed in 0L..6L) {
            val a = FarmIncidentPlanner.compactCenters(split, 3, 16.0, seed)
            a.size shouldBe 3
            a shouldBe FarmIncidentPlanner.compactCenters(split.reversed(), 3, 16.0, seed)
            a.all { p -> a.all { q -> distance(p, q) <= 2500L } } shouldBe true
            val dry = FarmIncidentPlanner.droughtPatches(split, 10, 3, seed).flatten()
            dry.size shouldBe 10
            dry.all { p -> dry.all { q -> distance(p, q) <= 2500L } } shouldBe true
            val next = FarmIncidentPlanner.growDroughtPatches(split - dry.toSet(), emptyList(), 8, 3, seed, dry)
            next.size shouldBe 8
            next.all { p -> dry.minOf { q -> distance(p, q) } < 9L } shouldBe true
        }
    }

    test("drought planner creates one bounded non-overlapping group per requested patch") {
        val patches = FarmIncidentPlanner.droughtPatches(field, targetSize = 40, patchCount = 3, selectionIndex = 17)

        patches.size shouldBe 3
        patches.sumOf(List<FarmPlotPosition>::size) shouldBe 40
        patches.flatten().distinct().size shouldBe 40
        patches.all { it.isNotEmpty() } shouldBe true
    }

    test("drought grows outward from its existing patches without replacing them") {
        val initial = FarmIncidentPlanner.droughtPatches(field, targetSize = 9, patchCount = 3, selectionIndex = 17).flatten().toSet()
        val grown = FarmIncidentPlanner.growDroughtPatches(field, initial, targetSize = 18, patchCount = 3, selectionIndex = 17)

        grown.size shouldBe 18
        grown.containsAll(initial) shouldBe true
        (grown.maxOf { candidate -> initial.minOf { selected -> distance(candidate, selected) } } <= 1L) shouldBe true
    }

    test("drought spawn limit expands by bounded timed steps") {
        FarmIncidentPlanner.droughtSpawnLimit(40, 10, 5, 3_000, 1_000, 1_000) shouldBe 10
        FarmIncidentPlanner.droughtSpawnLimit(40, 10, 5, 3_000, 1_000, 7_100) shouldBe 20
        FarmIncidentPlanner.droughtSpawnLimit(40, 10, 5, 3_000, 1_000, 100_000) shouldBe 40
    }

    test("order plan uses distinct special incidents and at most one field disaster") {
        val configured = FarmIncidentType.entries

        (3..5).forEach { count ->
            val plan = FarmIncidentPlanner.sequence(
                configured,
                count,
                selectionIndex = 41,
                orderVersion = FarmIncidentOrderVersion.SHUFFLED_SPECIALS,
            )
            plan.size shouldBe count
            plan.distinct().size shouldBe count
            plan.count { it == FarmIncidentType.PESTS || it == FarmIncidentType.DROUGHT } shouldBe if (count == 5) 1 else 0
            (FarmIncidentType.FOOD_DELIVERY in plan) shouldBe false
        }
    }

    test("existing shifts keep the order used before shuffling was introduced") {
        FarmIncidentPlanner.sequence(
            FarmIncidentType.entries,
            count = 5,
            selectionIndex = 41,
            orderVersion = FarmIncidentOrderVersion.LEGACY,
        ) shouldBe listOf(
            FarmIncidentType.HELL_GREENHOUSE,
            FarmIncidentType.BIRDS,
            FarmIncidentType.GIANT_CROP,
            FarmIncidentType.CHANNELS,
            FarmIncidentType.DROUGHT,
        )
        FarmIncidentPlanner.sequence(
            FarmIncidentType.entries,
            count = 5,
            selectionIndex = 41,
            orderVersion = FarmIncidentOrderVersion.SHUFFLED_SPECIALS,
        ) shouldBe listOf(
            FarmIncidentType.GIANT_CROP,
            FarmIncidentType.BIRDS,
            FarmIncidentType.HELL_GREENHOUSE,
            FarmIncidentType.CHANNELS,
            FarmIncidentType.DROUGHT,
        )
    }

    test("shuffling preserves the selected types and field slots for every supported incident count") {
        val fieldTypes = listOf(FarmIncidentType.PESTS, FarmIncidentType.DROUGHT)
        val pools = listOf(
            FarmIncidentType.entries,
            fieldTypes + FarmIncidentType.NIGHT_SHIFT + FarmIncidentType.FOOD_DELIVERY,
            fieldTypes,
        )
        for (pool in pools) for (shift in 0L..63L) for (count in 1..8) {
            val legacy = FarmIncidentPlanner.sequence(pool, count, shift, FarmIncidentOrderVersion.LEGACY)
            val shuffled = FarmIncidentPlanner.sequence(pool, count, shift, FarmIncidentOrderVersion.SHUFFLED_SPECIALS)

            shuffled.size shouldBe legacy.size
            shuffled.toSet() shouldBe legacy.toSet()
            shuffled.withIndex().filter { it.value in fieldTypes } shouldBe
                legacy.withIndex().filter { it.value in fieldTypes }
            (FarmIncidentType.FOOD_DELIVERY in shuffled) shouldBe false
            FarmIncidentPlanner.sequence(pool, count, shift, FarmIncidentOrderVersion.SHUFFLED_SPECIALS) shouldBe shuffled
        }
    }
})

private fun distance(first: FarmPlotPosition, second: FarmPlotPosition): Long {
    val dx = first.x.toLong() - second.x
    val dz = first.z.toLong() - second.z
    return dx * dx + dz * dz
}

private fun normalizedRadius(position: FarmPlotPosition, field: Collection<FarmPlotPosition>): Double {
    val centerX = (field.minOf(FarmPlotPosition::x) + field.maxOf(FarmPlotPosition::x)) / 2.0
    val centerZ = (field.minOf(FarmPlotPosition::z) + field.maxOf(FarmPlotPosition::z)) / 2.0
    val halfWidth = ((field.maxOf(FarmPlotPosition::x) - field.minOf(FarmPlotPosition::x)) / 2.0).coerceAtLeast(1.0)
    val halfDepth = ((field.maxOf(FarmPlotPosition::z) - field.minOf(FarmPlotPosition::z)) / 2.0).coerceAtLeast(1.0)
    return hypot((position.x - centerX) / halfWidth, (position.z - centerZ) / halfDepth)
}
