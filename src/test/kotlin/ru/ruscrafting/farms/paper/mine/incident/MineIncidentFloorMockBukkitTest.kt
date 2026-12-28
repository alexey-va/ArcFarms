package ru.ruscrafting.farms.paper.mine.incident

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.MineShiftFloor
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.MineShiftEngine
import ru.ruscrafting.farms.domain.MineShiftState
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetCandidate
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetPool
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.domain.worksite.WorksiteObjectiveKey
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.CuboidRegionGateway
import ru.ruscrafting.farms.paper.mine.ImmediateMineJournal
import ru.ruscrafting.farms.paper.mine.immediateMinePort
import ru.ruscrafting.farms.paper.mine.incident.rescue.MineLostMinerCaveBlocks
import ru.ruscrafting.farms.paper.mine.incident.rescue.MineLostMinerIncident
import ru.ruscrafting.farms.paper.mine.incident.rescue.MineLostMinerMazeEnsureResult
import ru.ruscrafting.farms.paper.mine.incident.rescue.MineLostMinerMazeJournalCodec
import ru.ruscrafting.farms.paper.mine.incident.rescue.MineLostMinerMazeJournalRecord
import ru.ruscrafting.farms.paper.mine.incident.rescue.MineLostMinerMazeMarker
import ru.ruscrafting.farms.paper.mine.incident.rescue.MineLostMinerMazeWorld
import ru.ruscrafting.farms.paper.mine.index.MineAnchorRole
import ru.ruscrafting.farms.paper.mine.index.MineBlockIndex
import ru.ruscrafting.farms.paper.mine.index.MineIndexDefinition
import ru.ruscrafting.farms.paper.mine.index.MineIndexedTarget
import ru.ruscrafting.farms.paper.mine.mineV2Settings
import ru.ruscrafting.farms.paper.mine.prewarmIncidentCandidates
import ru.ruscrafting.farms.paper.mine.testMineComponentGraph

class MineIncidentFloorMockBukkitTest : FunSpec({
    test("disk-backed stock and diagnostics change floors before a new preparation pass") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("world")
            val chunk = world.getChunkAt(0, 0).also { it.load() }
            val graph = paper.floorGraph()
            val runtime = graph.registry.byId("old_shafts")!!
            val lower = (6..9).map { x -> WorksitePosition(world.name, x, 60, 7) }
            val upper = (6..9).map { x -> WorksitePosition(world.name, x, 75, 7) }
            val aboveFloor = WorksitePosition(world.name, 5, 90, 8)
            val positions = lower + upper + aboveFloor
            positions.forEach { point ->
                world.getBlockAt(point.x, point.y, point.z).type = Material.STONE
                world.getBlockAt(point.x, point.y + 1, point.z).type = Material.AIR
            }
            val definition = MineIndexDefinition(runtime.settings.id, runtime.region, setOf(Material.STONE))
            graph.index.replaceZone(definition, listOf(chunk), positions.map { MineIndexedTarget(it, setOf(MineAnchorRole.SUPPORT)) })
            graph.index.flushChunk(chunk)
            graph.index.clear()
            graph.index.reconcileChunk(definition, chunk)
            val gas = MineIncidentType.GAS_LEAK
            val diagnostics = MineIncidentPlacementDiagnostics(graph.index, graph.candidateStock)

            graph.prewarmIncidentCandidates(runtime)
            graph.candidateStock.candidates(runtime, gas).toSet() shouldBe lower.toSet()
            diagnostics.report(runtime, gas, required = 2).let { report ->
                report.required shouldBe 4
                report.usable shouldBe 4
                report.considered shouldBe 4
            }

            runtime.state = runtime.state.copy(sequence = 2, orderId = "upper")
            graph.candidateStock.candidates(runtime, gas) shouldBe emptyList()
            diagnostics.report(runtime, gas, required = 2).considered shouldBe 0
            graph.gasLeak.start(runtime, required = 2, now = 1_001L) shouldBe false
            graph.prewarmIncidentCandidates(runtime, now = 1_002L)
            graph.candidateStock.candidates(runtime, gas).toSet() shouldBe upper.toSet()
            graph.gasLeak.start(runtime, required = 2, now = 1_003L) shouldBe true
            runtime.state.objective!!.targets.map { it.position }.toSet() shouldBe upper.toSet()

            val started = runtime.state
            graph.incidentSet.forceAdmin(runtime, MineIncidentType.CREATURE_NEST, 1_004L) shouldBe false
            graph.incidentSet.forceAdminAsync(runtime, MineIncidentType.CREATURE_NEST, 1_004L).join() shouldBe false
            runtime.state shouldBe started
        }
    }

    test("each preparation slice uses an eligible lane and a new order cannot see the previous stock") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("world")
            world.getChunkAt(0, 0).load()
            val runtime = paper.floorGraph().registry.byId("old_shafts")!!
            val gas = MineIncidentType.GAS_LEAK
            val flood = MineIncidentType.FLOODING
            val floor = runtime.shiftFloor!!
            val lower = runtime.settings.orders.first().copy(incidentTypes = listOf(gas))
            val upper = runtime.settings.orders.last().copy(shiftFloor = floor, incidentTypes = listOf(flood))
            runtime.settings = runtime.settings.copy(orders = listOf(lower, upper), incidentCountMin = 1, incidentCountMax = 1)
            val point = WorksitePosition(world.name, 7, 60, 7)
            world.getBlockAt(point.x, point.y, point.z).type = Material.STONE
            world.getBlockAt(point.x, point.y + 1, point.z).type = Material.AIR
            val index = mockk<MineBlockIndex> {
                every { incidentTargets("old_shafts", MineAnchorRole.SUPPORT, false, 50..69) } answers { listOf(point).iterator() }
                every { incidentTargets("old_shafts", MineAnchorRole.NEST, true, 50..69) } answers { emptyList<WorksitePosition>().iterator() }
                every { isLiveTarget("old_shafts", point, MineAnchorRole.SUPPORT, any()) } returns true
                every { allowsEvent(point) } returns true
            }
            val stock = MineIncidentCandidateStock(index)
            stock.prewarm(runtime, 1_000L)
            verify(exactly = 1) { index.incidentTargets("old_shafts", MineAnchorRole.SUPPORT, false, 50..69) }
            verify(exactly = 0) { index.incidentTargets("old_shafts", MineAnchorRole.NEST, true, 50..69) }
            repeat(100) { stock.prewarm(runtime, 1_000L) }
            stock.candidates(runtime, gas) shouldBe listOf(point)

            runtime.state = runtime.state.copy(orderId = "upper")
            stock.candidates(runtime, gas) shouldBe emptyList()
            stock.report(runtime, gas, required = 2).rejected shouldBe mapOf("incident_not_on_shift_floor" to 1)
            stock.prewarm(runtime, 1_001L)
            verify(exactly = 1) { index.incidentTargets("old_shafts", MineAnchorRole.NEST, true, 50..69) }
        }
    }

    test("an excluded rescue retires its unused preparation once and leaves an active rescue alone") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("world")
            val graph = paper.floorGraph()
            val runtime = graph.registry.byId("old_shafts")!!
            val rescue = MineIncidentType.LOST_MINER
            val (lower, upper) = runtime.settings.orders
            runtime.settings = runtime.settings.copy(orders = listOf(
                lower.copy(incidentTypes = lower.incidentTypes + rescue), upper.copy(shiftFloor = lower.shiftFloor),
            ))
            val entrance = WorksitePosition(world.name, 7, 60, 7)
            val record = MineLostMinerMazeJournalRecord(world.name, runtime.settings.id, runtime.state.sequence,
                33, 60, 0, "minecraft:stone", "minecraft:cobblestone", MineLostMinerMazeMarker.NONE, 1)
            var recordActive: Boolean? = null
            val maze = mockk<MineLostMinerMazeWorld>(relaxUnitFun = true) {
                every { isRestoring(runtime) } returns false
                every { ensure(runtime, entrance) } returns (MineLostMinerMazeEnsureResult.BUILDING to null)
                every { process(any(), any()) } answers {
                    recordActive = secondArg<(MineLostMinerMazeJournalRecord) -> Boolean>().invoke(record)
                    1
                }
            }
            val stock = mockk<MineIncidentCandidateStock> {
                every { candidates(runtime, rescue) } returns listOf(entrance)
            }
            val lostMiner = MineLostMinerIncident(graph.registry, graph.index, mockk(), mockk(), maze,
                mockk(), mockk(), mockk(), candidateStock = stock)
            val original = runtime.state
            lostMiner.prewarm(runtime, 1_000L)
            verify(exactly = 1) { maze.ensure(runtime, entrance) }

            val excluded = original.copy(orderId = upper.id)
            runtime.state = excluded
            lostMiner.process() shouldBe 1
            recordActive shouldBe false

            runtime.state = MineShiftEngine.startIncident(excluded, rescue, 1, 2_000L).state
            lostMiner.prewarm(runtime, 2_000L)
            verify(exactly = 0) { maze.beginRestore(any(), any(), any()) }
            lostMiner.process() shouldBe 1
            recordActive shouldBe true

            runtime.state = excluded
            repeat(3) { lostMiner.prewarm(runtime, 3_000L + it * 1_000L) }
            verify(exactly = 1) { maze.beginRestore(world, runtime.settings.id, original.sequence) }
            verify(exactly = 1) { stock.candidates(runtime, rescue) }
            verify(exactly = 1) { maze.ensure(runtime, entrance) }
            lostMiner.process() shouldBe 1
        }
    }

    test("an excluded same-sequence maze journal restores on startup and on late chunk load") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("world")
            val plugin = paper.createSimplePlugin("MineRescueJournalRecovery")
            val graph = paper.floorGraph(plugin)
            val runtime = graph.registry.byId("old_shafts")!!
            val key = NamespacedKey(plugin, "mine_lost_miner_maze_v1")
            val bytes = PersistentDataType.BYTE_ARRAY
            fun stagedBlock(x: Int): org.bukkit.block.Block {
                val chunk = world.getChunkAt(x shr 4, 0).also { it.load() }
                val block = world.getBlockAt(x, 60, 0)
                block.type = Material.COBBLESTONE
                val record = MineLostMinerMazeJournalRecord(world.name, runtime.settings.id, runtime.state.sequence,
                    x, 60, 0, "minecraft:stone", "minecraft:cobblestone", MineLostMinerMazeMarker.NONE,
                    1, MineLostMinerCaveBlocks.GEOMETRY_VERSION)
                chunk.persistentDataContainer.set(key, bytes, MineLostMinerMazeJournalCodec.encode(
                    listOf(record), world.name, chunk.x, chunk.z, world.minHeight, world.maxHeight,
                ))
                return block
            }

            val loaded = stagedBlock(33)
            graph.lostMiner.activateLoadedState()
            graph.lostMiner.process() shouldBe 1
            loaded.type shouldBe Material.STONE
            loaded.chunk.persistentDataContainer.has(key, bytes) shouldBe false

            val late = stagedBlock(49)
            graph.lostMiner.onChunkLoad(late.chunk)
            graph.lostMiner.process() shouldBe 1
            late.type shouldBe Material.STONE
            late.chunk.persistentDataContainer.has(key, bytes) shouldBe false

            val (lower, upper) = runtime.settings.orders
            runtime.settings = runtime.settings.copy(orders = listOf(
                lower.copy(incidentTypes = lower.incidentTypes + MineIncidentType.LOST_MINER), upper,
            ))
            val reusable = stagedBlock(65)
            graph.lostMiner.onChunkLoad(reusable.chunk)
            graph.lostMiner.process() shouldBe 0
            reusable.type shouldBe Material.COBBLESTONE
            reusable.chunk.persistentDataContainer.has(key, bytes) shouldBe true
        }
    }

    test("flood cannot create water outside the selected floor and restores old water after an incompatible load") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("world")
            val chunk = world.getChunkAt(0, 0).also { it.load() }
            val graph = paper.floorGraph()
            val runtime = graph.registry.byId("old_shafts")!!
            for (x in 2..12) for (z in 2..12) for (y in listOf(60, 69)) {
                world.getBlockAt(x, y, z).type = Material.STONE
                world.getBlockAt(x, y + 1, z).type = Material.AIR
                world.getBlockAt(x, y + 2, z).type = Material.AIR
            }
            val normal = WorksitePosition(world.name, 7, 60, 7)
            val floorEdge = normal.copy(y = 69)
            runtime.floodFootprint(floorEdge) shouldBe emptyList()
            val definition = MineIndexDefinition(runtime.settings.id, runtime.region, setOf(Material.STONE))
            graph.index.replaceZone(definition, listOf(chunk), listOf(normal, floorEdge).map { MineIndexedTarget(it, setOf(MineAnchorRole.NEST)) })
            graph.prewarmIncidentCandidates(runtime)
            graph.flooding.start(runtime, required = 1, now = 1_000L) shouldBe true
            val water = graph.flooding.waterPositions(runtime)
            (water.size >= 20) shouldBe true
            water.all { it.y in 50..69 } shouldBe true
            water.first().blockType() shouldBe Material.WATER

            runtime.state = runtime.state.copy(orderId = "upper")
            graph.incidentSet.reconcileChunk(runtime, chunk)
            runtime.state.phase shouldBe MinePhase.MINING
            runtime.state.incident shouldBe null
            graph.flooding.waterPositions(runtime) shouldBe emptyList()
            water.all { it.blockType() == Material.AIR } shouldBe true
        }
    }

    test("a persisted reserve offers an on-floor replacement or leaves the active target unchanged") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("world")
            val chunk = world.getChunkAt(0, 0).also { it.load() }
            val graph = paper.floorGraph()
            val runtime = graph.registry.byId("old_shafts")!!
            val type = MineIncidentType.TRACK_DAMAGE
            val started = MineShiftEngine.startIncident(runtime.state, type, 1, 1_000L).state
            fun target(id: String, x: Int, y: Int, score: Long) = ObjectiveTargetCandidate(
                id, WorksitePosition(world.name, x, y, 7), ObjectiveTargetRole("track_kit"), score,
            )
            val active = target("active", 5, 60, 1)
            val inactive = target("second", 6, 60, 2)
            val wrongFloor = target("wrong_floor", 7, 75, 3)
            val sameFloor = target("same_floor", 8, 60, 4)
            world.getBlockAt(8, 60, 7).type = Material.STONE
            world.getBlockAt(8, 61, 7).type = Material.AIR
            world.getBlockAt(8, 62, 7).type = Material.AIR
            val definition = MineIndexDefinition(runtime.settings.id, runtime.region, setOf(Material.STONE))
            graph.index.replaceZone(definition, listOf(chunk), listOf(MineIndexedTarget(sameFloor.position, setOf(MineAnchorRole.RAIL))))
            val objective = ObjectiveTargetPool.plan(WorksiteObjectiveKey(runtime.settings.id, "track", started.sequence),
                1, listOf(active, inactive, wrongFloor))
            runtime.state = started.copy(objective = objective)
            graph.trackDamage.reconcile(runtime) shouldBe 2
            runtime.state.objective shouldBe objective

            runtime.state = started.copy(objective = objective.copy(reserve = listOf(wrongFloor, sameFloor)))
            graph.trackDamage.reconcile(runtime) shouldBe 2
            runtime.state.objective!!.targets.map { it.id } shouldBe listOf(sameFloor.id, inactive.id)
        }
    }
})

private fun MockBukkitTestRuntime.floorGraph(plugin: Plugin = createSimplePlugin("MineIncidentFloor")) = testMineComponentGraph(
    plugin, CuboidRegionGateway(), immediateMinePort(),
    clock = { 1_000L }, journal = ImmediateMineJournal(),
).also { graph ->
    val source = mineV2Settings()
    val order = source.orders.single()
    val settings = source.copy(
        miningOnly = true,
        orders = listOf(
            order.copy(id = "lower", shiftFloor = MineShiftFloor("lower", 50, 69)),
            order.copy(id = "upper", shiftFloor = MineShiftFloor("upper", 70, 90)),
        ),
    )
    graph.module.rebuild(listOf(settings), mapOf(settings.id to MineShiftState(
        engineVersion = 2, phase = MinePhase.MINING, sequence = 1, orderId = "lower",
    )), 5_000L)
}
