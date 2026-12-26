package ru.ruscrafting.farms.paper.farm.care

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Location
import org.bukkit.Material
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.config.FarmMoleBurrowSettings
import ru.ruscrafting.farms.config.FarmCareVisualSettings
import ru.ruscrafting.farms.config.FarmItemDisplayTransform
import ru.ruscrafting.farms.domain.FarmCareTarget
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmDeliveryPosition
import ru.ruscrafting.farms.domain.FarmLocationOverrides
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmOrder
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmRules
import ru.ruscrafting.farms.domain.FarmShiftEngine
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.nextPlacementSequence
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.care.mole.FarmMoleBurrowWorld
import ru.ruscrafting.farms.paper.farm.care.mole.FarmMoleBurrowPreview
import ru.ruscrafting.farms.paper.farm.placement.FarmPlacementService
import ru.ruscrafting.farms.paper.fixtures.FarmAsyncHarness
import java.util.random.RandomGenerator
import kotlin.math.abs
import java.util.concurrent.CompletableFuture
import java.util.logging.Level

class FarmCarePlanServiceMockBukkitTest : FunSpec({
    test("async mole placement rejection remains diagnosable with debug disabled") {
        FarmAsyncHarness("MolePlanningDiagnostics").use { h ->
            val world = h.paper.server.addSimpleWorld("sp11")
            world.getChunkAt(0, 0).load()
            val bed = FarmPlotPosition(world.name, 4, 64, 4)
            world.getBlockAt(bed.x, bed.y, bed.z).type = Material.FARMLAND
            val rules = FarmMoleBurrowSettings(cells = 8, minDepth = 10, maxDepth = 56, tunnelHeight = 3,
                blocksPerTick = 48, candidateAttempts = 4, lightSpacing = 5, lightLevel = 11,
                lairVisual = FarmCareVisualSettings("RABBIT_HIDE", 0, FarmItemDisplayTransform.FIXED, 1.6f, .6))
            val settings = mockk<FarmZoneSettings> {
                every { id } returns "communal_farm"
                every { moleBurrow } returns rules
            }
            val order = FarmOrder("mole_order", mapOf("WHEAT" to 64))
            val runtime = FarmRuntime(settings, CuboidActivityRegion(world, "farm", CuboidBounds(0, 60, 0, 15, 70, 15)),
                mapOf(order.id to order), listOf(order), FarmRules(listOf(50), 1, 1_000),
                FarmShiftState(phase = FarmPhase.HARVESTING, sequence = 5, placementSequence = 8,
                    orderId = order.id, preparationPatch = listOf(bed)))
            val warnings = mutableListOf<String>()
            val service = FarmCarePlanService(ArcFarmsDebug({ false }) {},
                mockk<FarmBlockRegistry> { every { beds("communal_farm") } returns setOf(bed) },
                mockk(relaxed = true), FarmPointProvider { _, _ -> error("No fixed point expected for moles") }, { FarmLocationOverrides() }, java.util.Random(41L),
                mockk<FarmMoleBurrowWorld> {
                    every { previewDetailedAsync(runtime, any(), any(), any()) } returns CompletableFuture.completedFuture(
                        FarmMoleBurrowPreview(null, 64, mapOf("journal_occupied" to 64)))
                }, { 1 }, { level, message -> if (level == Level.WARNING) warnings += message }, h.tasks)
            val result = service.selectAsync(runtime, FarmCareType.MOLES, null)
            h.until { result.isDone }
            result.join() shouldBe null
            warnings.size shouldBe 1
            listOf("zone=communal_farm", "sequence=5", "activity=MOLES", "world=sp11", "placement=9",
                "candidates=1", "tested=1", "requested=1", "selected=0", "depth=10-56", "journal_occupied:64")
                .forEach { (it in warnings.single()) shouldBe true }
        }
    }

    test("apple harvest uses orchard leaves when the crop patch is covered by their canopy") {
        FarmAsyncHarness("OrchardCanopyTest").use { h ->
            val world = h.paper.server.addSimpleWorld("sp11")
            world.getChunkAt(0, 0).load()
            val bed = FarmPlotPosition(world.name, 4, 64, 4)
            world.getBlockAt(bed.x, bed.y, bed.z).type = Material.FARMLAND
            val leaves = listOf(4, 8, 12).mapTo(linkedSetOf()) { x ->
                world.getBlockAt(x, 68, 4).type = Material.OAK_LEAVES
                FarmPlotPosition(world.name, x, 68, 4)
            }
            val settings = mockk<FarmZoneSettings> {
                every { id } returns "communal_farm"
                every { careTargetsPerPlayer } returns 3
                every { careTargetsMax } returns 6
                every { appleTargetCount } returns 3
                every { applePlacementCount } returns 10
                every { appleMinSpacing } returns 2.0
            }
            val order = mockk<FarmOrder> {
                every { careTypes } returns listOf(FarmCareType.APPLE_HARVEST)
            }
            val runtime = FarmRuntime(settings,
                CuboidActivityRegion(world, "farm", CuboidBounds(0, 60, 0, 16, 80, 16)),
                mapOf("orchard" to order), listOf(order), FarmRules(listOf(50), 1, 1_000),
                FarmShiftState(phase = FarmPhase.HARVESTING, orderId = "orchard", preparationPatch = listOf(bed)),
            )
            val service = FarmCarePlanService(
                debug = ArcFarmsDebug({ false }) {},
                registry = mockk<FarmBlockRegistry> {
                    every { beds("communal_farm") } returns setOf(bed)
                    every { orchardLeaves("communal_farm") } returns leaves
                },
                placement = mockk<FarmPlacementService>(relaxed = true),
                points = FarmPointProvider { _, _ -> error("No crop-bed fixture needed for apples") },
                overrides = { FarmLocationOverrides() }, random = java.util.Random(41L),
                moleBurrow = mockk<FarmMoleBurrowWorld>(relaxed = true), participantCount = { 1 },
                log = { _, _ -> }, tasks = h.tasks,
            )

            service.targets(runtime, FarmCareType.APPLE_HARVEST, null)?.size shouldBe 3
            val planned = service.selectAsync(runtime, FarmCareType.APPLE_HARVEST, null)
            h.until { planned.isDone }
            planned.join()?.targets?.size shouldBe 3
            planned.join()?.goal shouldBe 3
        }
    }

    test("barn return and ditch rescue remain separate animal activities") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val world = paper.server.addSimpleWorld("sp11")
            world.getChunkAt(0, 0).load()
            val bed = FarmPlotPosition(world.name, 4, 64, 4)
            world.getBlockAt(bed.x, bed.y, bed.z).type = Material.FARMLAND
            var indexedBeds = setOf(bed)
            val registry = mockk<FarmBlockRegistry> {
                every { beds("communal_farm") } answers { indexedBeds }
            }
            val settings = mockk<FarmZoneSettings> {
                every { id } returns "communal_farm"
                every { careTargetsPerPlayer } returns 3
                every { careTargetsMax } returns 6
                every { careRadius } returns 8
                every { placementSearchRadius } returns 32
                every { placementMinObjectiveDistance } returns 0
                every { animalRescueTargetCount } returns 2
                every { animalRescueMinSpacing } returns 2.0
                every { animalRescueMaxPlayerDistance } returns 28
            }
            val runtime = FarmRuntime(
                settings = settings,
                region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 60, 0, 16, 72, 16)),
                orders = emptyMap(),
                orderList = emptyList(),
                rules = FarmRules(listOf(50), 1, 1_000),
                state = FarmShiftState(
                    phase = FarmPhase.HARVESTING,
                    sequence = 9,
                    preparationPatch = listOf(bed),
                ),
            )
            val placement = mockk<FarmPlacementService> {
                every { sources(runtime, null) } returns listOf(Location(world, 4.5, 65.0, 4.5))
                every { bedCandidates(runtime, any(), 8) } returns listOf(
                    FarmDeliveryPosition(world.name, 7.5, 65.05, 7.5),
                    FarmDeliveryPosition(world.name, 10.5, 65.05, 7.5),
                )
                every { bedCandidates(runtime, any(), 32) } returns listOf(
                    FarmDeliveryPosition(world.name, 7.5, 65.05, 7.5),
                    FarmDeliveryPosition(world.name, 10.5, 65.05, 7.5),
                )
            }
            var overrides = FarmLocationOverrides()
            val service = FarmCarePlanService(
                debug = ArcFarmsDebug({ false }) {},
                registry = registry,
                placement = placement,
                points = FarmPointProvider { _, kind ->
                    if (kind == FarmPointKind.RECEIVING) FarmPointPosition(world.name, 14.5, 65.0, 14.5)
                    else error("No derived point expected")
                },
                overrides = { overrides },
                random = mockk<RandomGenerator>(relaxed = true),
                moleBurrow = mockk<FarmMoleBurrowWorld>(relaxed = true),
                participantCount = { 1 },
                log = { _, _ -> },
            )

            val barnTargets = requireNotNull(service.targets(runtime, FarmCareType.ANIMAL_RESCUE, null))
            barnTargets.size shouldBe 2
            barnTargets.all { it.role == FarmCareRole.ANIMAL } shouldBe true
            service.targets(runtime, FarmCareType.DITCH_RESCUE, null) shouldBe null

            val ditchCenterX = 8
            val ditchCenterZ = 8
            val proceduralBeds = FarmDitchLayout.cells(runtime.state.nextPlacementSequence()).mapTo(mutableSetOf()) { offset ->
                val x = ditchCenterX + offset.x
                val z = ditchCenterZ + offset.z
                    world.getBlockAt(x, 64, z).type = Material.FARMLAND
                FarmPlotPosition(world.name, x, 64, z)
            }
            indexedBeds = indexedBeds + proceduralBeds
            val procedural = requireNotNull(service.targets(runtime, FarmCareType.DITCH_RESCUE, null))
            procedural.size shouldBe 2
            procedural.first().position shouldBe FarmPointPosition(world.name, 8.5, 64.0, 8.5)

            for (x in 13..15) for (z in 13..15) world.getBlockAt(x, 64, z).type = Material.STONE

            overrides = FarmLocationOverrides(
                zones = mapOf(
                    runtime.settings.id to mapOf(
                        FarmPointKind.DITCH to FarmPointPosition(world.name, 14.5, 65.0, 14.5),
                    ),
                ),
            )
            val targets = requireNotNull(service.targets(runtime, FarmCareType.DITCH_RESCUE, null))
            targets.size shouldBe 2
            targets.all { it.role == FarmCareRole.ANIMAL } shouldBe true
            targets.none { it.position.x in 13.5..15.5 && it.position.z in 13.5..15.5 } shouldBe true
        } finally {
            paper.close()
        }
    }

    test("successive procedural ditch plans choose a new footprint") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val world = paper.server.addSimpleWorld("sp11")
            for (chunkX in 0..2) for (chunkZ in 0..2) world.getChunkAt(chunkX, chunkZ).load()
            val beds = (2..30).flatMapTo(linkedSetOf()) { x ->
                (2..30).map { z ->
                    world.getBlockAt(x, 64, z).type = Material.FARMLAND
                    FarmPlotPosition(world.name, x, 64, z)
                }
            }
            val registry = mockk<FarmBlockRegistry> {
                every { beds("communal_farm") } returns beds
            }
            val settings = mockk<FarmZoneSettings> {
                every { id } returns "communal_farm"
                every { careTargetsPerPlayer } returns 3
                every { careTargetsMax } returns 6
                every { animalRescueTargetCount } returns 4
            }
            val runtime = FarmRuntime(
                settings = settings,
                region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 60, 0, 34, 72, 34)),
                orders = emptyMap(),
                orderList = emptyList(),
                rules = FarmRules(listOf(50), 1, 1_000),
                state = FarmShiftState(
                    phase = FarmPhase.HARVESTING,
                    sequence = 9,
                    placementSequence = 12,
                    preparationPatch = beds.take(12),
                ),
            )
            val service = FarmCarePlanService(
                debug = ArcFarmsDebug({ false }) {},
                registry = registry,
                placement = mockk<FarmPlacementService>(relaxed = true),
                points = FarmPointProvider { _, _ -> error("No fixed point expected") },
                overrides = { FarmLocationOverrides() },
                random = java.util.Random(91L),
                moleBurrow = mockk<FarmMoleBurrowWorld>(relaxed = true),
                participantCount = { 1 },
                log = { _, _ -> },
            )

            val first = requireNotNull(service.targets(runtime, FarmCareType.DITCH_RESCUE, null))
                .map { it.position }.toSet()
            val second = requireNotNull(service.targets(runtime, FarmCareType.DITCH_RESCUE, null))
                .map { it.position }.toSet()

            (first != second) shouldBe true
        } finally {
            paper.close()
        }
    }

    test("ditch planning accepts uneven beds but rejects stale farmland and cliffs") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val world = paper.server.addSimpleWorld("sp11")
            for (chunkX in 0..2) for (chunkZ in 0..2) world.getChunkAt(chunkX, chunkZ).load()
            val beds = (2..30).flatMapTo(linkedSetOf()) { x ->
                (2..30).map { z ->
                    val y = 64 + ((x + z) and 1)
                    world.getBlockAt(x, y, z).type = Material.FARMLAND
                    FarmPlotPosition(world.name, x, y, z)
                }
            }
            val runtime = FarmRuntime(
                settings = mockk<FarmZoneSettings> {
                    every { id } returns "communal_farm"
                    every { careTargetsPerPlayer } returns 3
                    every { careTargetsMax } returns 6
                    every { animalRescueTargetCount } returns 6
                },
                region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 60, 0, 34, 72, 34)),
                orders = emptyMap(),
                orderList = emptyList(),
                rules = FarmRules(listOf(50), 1, 1_000),
                state = FarmShiftState(
                    phase = FarmPhase.HARVESTING,
                    sequence = 9,
                    placementSequence = 12,
                    preparationPatch = beds.take(12),
                ),
            )
            val service = FarmCarePlanService(
                debug = ArcFarmsDebug({ false }) {},
                registry = mockk<FarmBlockRegistry> { every { beds("communal_farm") } returns beds },
                placement = mockk<FarmPlacementService>(relaxed = true),
                points = FarmPointProvider { _, _ -> error("No fixed point expected") },
                overrides = { FarmLocationOverrides() },
                random = java.util.Random(17L),
                moleBurrow = mockk<FarmMoleBurrowWorld>(relaxed = true),
                participantCount = { 1 },
                log = { _, _ -> },
            )

            val targets = requireNotNull(service.targets(runtime, FarmCareType.DITCH_RESCUE, null))

            targets.map { it.position.y }.toSet() shouldBe setOf(64.0, 65.0)

            // Every possible footprint straddles both halves of this checkerboard.
            val raised = beds.filter { it.y == 65 }
            raised.forEach { world.getBlockAt(it.x, it.y, it.z).type = Material.STONE }
            service.targets(runtime, FarmCareType.DITCH_RESCUE, null) shouldBe null

            beds.removeAll(raised.toSet())
            for (plot in raised) {
                val cliff = plot.copy(y = 67)
                world.getBlockAt(cliff.x, cliff.y, cliff.z).type = Material.FARMLAND
                beds.add(cliff)
            }
            runtime.state = runtime.state.copy(preparationPatch = beds.take(12))
            service.targets(runtime, FarmCareType.DITCH_RESCUE, null) shouldBe null
        } finally {
            paper.close()
        }
    }

    test("moving a guide keeps the old solo and group quotas after a worker leaves") {
        for ((type, role) in listOf(
            FarmCareType.IRRIGATION to FarmCareRole.VALVE,
            FarmCareType.STORM_COVERS to FarmCareRole.COVER_ANCHOR,
        )) for (goal in listOf(15, 16)) {
            val targets = List(goal) { i ->
                FarmCareTarget(i, role, FarmPointPosition("sp11", i + .5, 65.0, 4.5), progress = if (i == 0) 1 else 0)
            }
            val saved = FarmShiftState(phase = FarmPhase.CARE, careType = type, careTargets = targets, careGoal = goal)
            val zone = mockk<FarmZoneSettings> { every { id } returns "communal_farm" }
            val runtime = mockk<FarmRuntime> { every { state } returns saved; every { settings } returns zone }
            val kind = if (type == FarmCareType.IRRIGATION) FarmPointKind.IRRIGATION else FarmPointKind.COVERS
            val guide = FarmLocationOverrides(zones = mapOf("communal_farm" to mapOf(kind to targets.last().position)))
            val plans = FarmCarePlanService(
                ArcFarmsDebug({ false }) {}, mockk(), mockk(), FarmPointProvider { _, _ -> error("Only existing targets should be used") },
                { guide }, java.util.Random(1L), mockk(), { 1 }, { _, _ -> },
            )
            val updated = requireNotNull(plans.targets(runtime, type, null))
            updated.size shouldBe goal
            updated.first().position shouldBe targets.last().position
            updated.associate { it.position to it.progress } shouldBe targets.associate { it.position to it.progress }
        }
    }

    test("scarecrow duty fixes three solo deliveries or the full group quota on spaced field beds") {
        FarmAsyncHarness("ScarecrowPlanning").use { h ->
            val world = h.paper.server.addSimpleWorld("sp11")
            for (chunkX in 0..6) world.getChunkAt(chunkX, 0).load()
            val beds = (0..96 step 4).map { x ->
                world.getBlockAt(x, 64, 4).type = Material.FARMLAND
                FarmPlotPosition(world.name, x, 64, 4)
            }
            val registry = mockk<FarmBlockRegistry> {
                every { beds("communal_farm") } returns beds.toSet()
            }
            val settings = mockk<FarmZoneSettings> {
                every { id } returns "communal_farm"
                every { careTargetsPerPlayer } returns 15
                every { careTargetsMax } returns 45
                every { scarecrowTargetCount } returns 5
                every { scarecrowMinSpacing } returns 12.0
            }
            val order = FarmOrder("bakery_supply", mapOf("WHEAT" to 64), careTypes = listOf(FarmCareType.SCARECROWS))
            val runtime = FarmRuntime(
                settings = settings,
                region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 60, 0, 100, 70, 8)),
                orders = mapOf(order.id to order),
                orderList = listOf(order),
                rules = FarmRules(listOf(50), 1, 1_000),
                state = FarmShiftState(
                    phase = FarmPhase.HARVESTING,
                    orderId = order.id,
                    sequence = 7,
                    placementSequence = 11,
                    preparationPatch = beds.take(3),
                ),
            )
            var workers = 1
            val service = FarmCarePlanService(
                debug = ArcFarmsDebug({ false }) {},
                registry = registry,
                placement = mockk<FarmPlacementService>(relaxed = true),
                points = FarmPointProvider { _, _ -> error("No explicit point expected") },
                overrides = { FarmLocationOverrides() },
                random = mockk<RandomGenerator>(relaxed = true),
                moleBurrow = mockk<FarmMoleBurrowWorld>(relaxed = true),
                participantCount = { workers },
                log = { _, _ -> },
                tasks = h.tasks,
            )

            val farmer = h.paper.server.addPlayer("Farmer").uniqueId
            val initial = runtime.state
            for ((count, goal) in listOf(1 to 3, 2 to 5)) {
                workers = count
                runtime.state = initial
                val forced = requireNotNull(service.select(runtime, FarmCareType.SCARECROWS, null))
                forced.goal shouldBe goal
                val planning = service.selectAsync(runtime, null, null)
                workers = if (count == 1) 2 else 1
                h.until { planning.isDone }
                val plan = requireNotNull(planning.join())
                plan.goal shouldBe goal
                plan.targets.size shouldBe goal
                plan.targets.distinctBy { it.position }.size shouldBe goal
                runtime.state = FarmShiftEngine.startCare(initial, plan.type, plan.targets, plan.goal).state
                plan.targets.forEachIndexed { index, target ->
                    runtime.state = FarmShiftEngine.advanceCare(runtime.state, target.id, farmer).state
                    runtime.state.phase shouldBe if (index + 1 == goal) FarmPhase.HARVESTING else FarmPhase.CARE
                    if (index == 0) {
                        // Refreshing the guide point must keep existing placements even after a join or departure.
                        service.targets(runtime, plan.type, null) shouldBe runtime.state.careTargets
                    }
                }
                runtime.state.contributors[farmer] shouldBe goal
            }

            val targets = runtime.state.careTargets
            targets.size shouldBe 5
            targets.all { it.role == FarmCareRole.SCARECROW } shouldBe true
            val xs = targets.map { it.position.x.toInt() }
            targets.any { target -> beds.take(3).none { it.x == target.position.x.toInt() } } shouldBe true
            xs.none { it in 40..56 } shouldBe true
            (xs.count { it in 8..88 } >= 4) shouldBe true
            xs.indices.all { first ->
                (first + 1 until xs.size).all { second -> abs(xs[first] - xs[second]) >= 12 }
            } shouldBe true
        }
    }
})
