package ru.ruscrafting.farms.paper.mine.presentation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.BlockFace
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.MineShiftState
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.CuboidRegionGateway
import ru.ruscrafting.farms.paper.mine.MineRuntimeFactory
import ru.ruscrafting.farms.paper.mine.index.MineAnchorRole
import ru.ruscrafting.farms.paper.mine.index.MineBlockIndex
import ru.ruscrafting.farms.paper.mine.index.MineIndexDefinition
import ru.ruscrafting.farms.paper.mine.index.MineIndexedTarget
import ru.ruscrafting.farms.paper.mine.mineV2Settings

class MineOrderOreGuidanceTest : FunSpec({
    test("one steady area arrow ignores individual blocks, stale entries and completed resources") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("world")
            world.getChunkAt(0, 0).load()
            val settings = mineV2Settings().let {
                it.copy(miningOnly = true, materialWeights = linkedMapOf("STONE" to 1, "IRON_ORE" to 1, "COAL_ORE" to 1),
                    orders = listOf(it.orders.single().copy(miningMaterials = setOf("IRON_ORE", "COAL_ORE"),
                        resourceRequirements = mapOf("IRON" to 2, "COAL" to 2))))
            }
            val runtime = MineRuntimeFactory.build(listOf(settings), emptyMap(), 5_000L, CuboidRegionGateway()).single()
            runtime.state = MineShiftState(engineVersion = 2, phase = MinePhase.MINING, orderId = "ore_run", sequence = 1,
                minedByMaterial = mapOf("COAL" to 2))
            val player = paper.server.addPlayer("OreSeeker")
            player.teleport(Location(world, 2.5, 64.0, 2.5))
            val ores = (1..11).associateWith { x -> world.getBlockAt(x, 64, 2).also { block ->
                block.type = when (x) {
                    1, 2 -> Material.COAL_ORE
                    3, 4 -> Material.AIR
                    else -> Material.IRON_ORE
                }
            } }
            val index = MineBlockIndex(paper.createSimplePlugin("OreGuidance"))
            index.replaceZone(MineIndexDefinition("old_shafts", runtime.region, runtime.mineableMaterials), world.loadedChunks.toList(),
                ores.values.map { MineIndexedTarget(WorksitePosition("world", it.x, it.y, it.z), setOf(MineAnchorRole.MINEABLE)) })
            val guidance = MineOrderOreGuidance(index)
            val first = guidance.targets(runtime, player).single()
            first.role.value shouldBe "ore_area"
            first.position shouldBe Location(world, 6.0, 64.5, 2.0)
            first.arrowTip shouldBe Location(world, 6.0, 66.9, 2.0)
            first.bright shouldBe false
            runtime.state.objective shouldBe null
            runtime.remainingResources() shouldBe setOf("IRON")
            ores.getValue(5).type = Material.AIR
            guidance.targets(runtime, player).single() shouldBe first
            ores.getValue(6).type = Material.AIR
            guidance.targets(runtime, player).single().position.x shouldBe 10.0
            // A single exposed block and a buried pair must not create a false landmark.
            for (x in 8..10) {
                val block = ores.getValue(x)
                for (face in listOf(BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH)) {
                    block.getRelative(face).type = Material.STONE
                }
            }
            guidance.targets(runtime, player) shouldBe emptyList()
            ores.getValue(9).getRelative(BlockFace.UP).type = Material.AIR
            guidance.targets(runtime, player).single().position.x shouldBe 10.0
            runtime.state = runtime.state.copy(minedByMaterial = mapOf("COAL" to 2, "IRON" to 2))
            guidance.targets(runtime, player) shouldBe emptyList()
            runtime.state = runtime.state.copy(phase = MinePhase.COOLDOWN, minedByMaterial = emptyMap())
            guidance.targets(runtime, player) shouldBe emptyList()
        }
    }
})
