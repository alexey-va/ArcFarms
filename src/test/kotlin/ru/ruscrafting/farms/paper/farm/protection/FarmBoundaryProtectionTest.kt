package ru.ruscrafting.farms.paper.farm.protection

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.ExplosionResult
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.TreeType
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.Directional
import org.bukkit.entity.EntityType
import org.bukkit.event.block.BlockDispenseEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockFadeEvent
import org.bukkit.event.block.BlockFertilizeEvent
import org.bukkit.event.block.BlockFormEvent
import org.bukkit.event.block.BlockFromToEvent
import org.bukkit.event.block.BlockGrowEvent
import org.bukkit.event.block.BlockMultiPlaceEvent
import org.bukkit.event.block.BlockPistonExtendEvent
import org.bukkit.event.block.BlockPistonRetractEvent
import org.bukkit.event.block.BlockSpreadEvent
import org.bukkit.event.block.EntityBlockFormEvent
import org.bukkit.event.block.LeavesDecayEvent
import org.bukkit.event.block.SpongeAbsorbEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketFillEvent
import org.bukkit.event.world.PortalCreateEvent
import org.bukkit.event.world.StructureGrowEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Vector
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.farm.admin.FarmWorldAdminService
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmBoundaryProtectionTest : FunSpec({
    test("both explosions remove only affected farm blocks including the two inclusive corners") {
        boundaryScenario {
            val outside = listOf(at(9), at(13), at(10, 63), at(10, 67), at(10, 64, 9), at(10, 64, 13))
            val affected = outside + listOf(at(10), at(12, 66, 12))
            val source = outside.first()
            val block = BlockExplodeEvent(source, source.state, affected.toMutableList(), 0.5f, ExplosionResult.DESTROY)
            paper.callEvent(block).blockList() shouldBe outside
            block.isCancelled shouldBe false
            val tnt = fixture.world.spawnEntity(source.location, EntityType.TNT)
            val entity = EntityExplodeEvent(tnt, source.location, affected.toMutableList(), 1f, ExplosionResult.DESTROY)
            paper.callEvent(entity).blockList() shouldBe outside
            entity.isCancelled shouldBe false
        }
    }

    test("extension and sticky retraction guard the base, head, moved blocks and their actual destinations") {
        boundaryScenario {
            val east = BlockFace.EAST
            val west = BlockFace.WEST
            val base = at(8).facing(Material.STICKY_PISTON, east)
            paper.callEvent(BlockPistonExtendEvent(base, listOf(at(9)), east)).isCancelled shouldBe true
            paper.callEvent(BlockPistonRetractEvent(base, listOf(at(10)), west)).isCancelled shouldBe true
            paper.callEvent(BlockPistonExtendEvent(at(10), emptyList(), west)).isCancelled shouldBe true

            val edge = at(9).facing(Material.PISTON, east)
            paper.callEvent(BlockPistonExtendEvent(edge, emptyList(), east)).isCancelled shouldBe true
            paper.callEvent(BlockPistonRetractEvent(edge, emptyList(), east)).isCancelled shouldBe true
            edge.x shouldBe 9
            edge.facing(Material.PISTON, west)
            paper.callEvent(BlockPistonRetractEvent(edge, emptyList(), west)).isCancelled shouldBe false
            paper.callEvent(BlockPistonExtendEvent(edge, listOf(at(8)), west)).isCancelled shouldBe false

            // The head is outside. A side block attached to slime would be pulled into the farm.
            val side = at(11, 64, 9).facing(Material.STICKY_PISTON, west)
            val slime = at(9, 64, 9)
            paper.callEvent(BlockPistonRetractEvent(side, listOf(slime), east)).isCancelled shouldBe false
            paper.callEvent(BlockPistonRetractEvent(side, listOf(slime, at(9)), east)).isCancelled shouldBe true
        }
    }

    test("dispensers and multi-block effects are checked across the boundary even when their origin is outside") {
        boundaryScenario {
            val edge = at(9).facing(Material.DISPENSER, BlockFace.EAST)
            fun dispense() = BlockDispenseEvent(edge, ItemStack(Material.WATER_BUCKET), Vector())
            paper.callEvent(dispense()).isCancelled shouldBe true
            edge.x shouldBe 9
            edge.facing(Material.DISPENSER, BlockFace.WEST)
            paper.callEvent(dispense()).isCancelled shouldBe false
            val player = paper.addPlayer("Gardener")
            for (inside in listOf(false, true)) {
                val changes = listOf(at(8).state, at(if (inside) 10 else 9).state)
                paper.callEvent(BlockFertilizeEvent(edge, player, changes)).isCancelled shouldBe inside
                paper.callEvent(StructureGrowEvent(edge.location, TreeType.TREE, false, null, changes)).isCancelled shouldBe inside
                paper.callEvent(SpongeAbsorbEvent(edge, changes)).isCancelled shouldBe inside
                val portal = PortalCreateEvent(changes, fixture.world, PortalCreateEvent.CreateReason.FIRE)
                paper.callEvent(portal).isCancelled shouldBe inside
            }
            every { admin.isEditing(player) } returns true
            paper.callEvent(BlockFertilizeEvent(edge, player, listOf(at(10).state))).isCancelled shouldBe false
            paper.callEvent(BlockFertilizeEvent(edge, null, listOf(at(10).state))).isCancelled shouldBe true
        }
    }

    test("bucket target and second placement cell are guarded in both modes and hands until explicit editing") {
        boundaryScenario {
            val player = paper.addPlayer("Builder")
            player.isOp = true
            val outside = at(9)
            val inside = at(10)
            for (mode in listOf(GameMode.SURVIVAL, GameMode.CREATIVE)) {
                player.gameMode = mode
                for (hand in listOf(EquipmentSlot.HAND, EquipmentSlot.OFF_HAND)) {
                    fun empty(target: Block) = PlayerBucketEmptyEvent(player, target, outside, BlockFace.EAST,
                        Material.WATER_BUCKET, ItemStack(Material.BUCKET), hand)
                    fun fill(target: Block) = PlayerBucketFillEvent(player, target, outside, BlockFace.EAST,
                        Material.BUCKET, ItemStack(Material.WATER_BUCKET), hand)
                    fun place(target: Block) = BlockMultiPlaceEvent(listOf(outside.state, target.state), at(8),
                        ItemStack(Material.RED_BED), player, true, hand)

                    every { admin.isEditing(player) } returns false
                    paper.callEvent(empty(inside)).isCancelled shouldBe true
                    paper.callEvent(fill(inside)).isCancelled shouldBe true
                    paper.callEvent(place(inside)).isCancelled shouldBe true
                    paper.callEvent(empty(at(8))).isCancelled shouldBe false
                    paper.callEvent(fill(at(8))).isCancelled shouldBe false
                    paper.callEvent(place(at(8))).isCancelled shouldBe false

                    every { admin.isEditing(player) } returns true
                    paper.callEvent(empty(inside)).isCancelled shouldBe false
                    paper.callEvent(fill(inside)).isCancelled shouldBe false
                    paper.callEvent(place(inside)).isCancelled shouldBe false
                    paper.callEvent(empty(inside).also { it.isCancelled = true }).isCancelled shouldBe true
                    paper.callEvent(place(inside).also { it.isCancelled = true }).isCancelled shouldBe true
                }
            }
        }
    }

    test("formation, invasive growth and decay are guarded without suppressing ordinary crops, fire or drought flow") {
        boundaryScenario {
            val walker = paper.addPlayer("Walker")
            for (inside in listOf(false, true)) {
                val target = at(if (inside) 10 else 9)
                val ice = target.state.also { it.type = Material.ICE }
                paper.callEvent(BlockFormEvent(target, ice)).isCancelled shouldBe inside
                paper.callEvent(EntityBlockFormEvent(walker, target, ice)).isCancelled shouldBe inside
                val vine = target.state.also { it.type = Material.VINE }
                paper.callEvent(BlockSpreadEvent(target, at(8), vine)).isCancelled shouldBe inside
                target.type = Material.OAK_LEAVES
                paper.callEvent(LeavesDecayEvent(target)).isCancelled shouldBe inside
                target.type = Material.ICE
                paper.callEvent(BlockFadeEvent(target, target.state.also { it.type = Material.WATER })).isCancelled shouldBe inside
                target.type = Material.FIRE
                paper.callEvent(BlockFadeEvent(target, target.state.also { it.type = Material.AIR })).isCancelled shouldBe false
                target.type = Material.WHEAT
                paper.callEvent(BlockGrowEvent(target, target.state)).isCancelled shouldBe false
                paper.callEvent(BlockFromToEvent(at(11), target)).isCancelled shouldBe false
            }
        }
    }

    test("world protection reaches distant terrain in the farm world only and keeps the activity bounds unchanged") {
        boundaryScenario {
            val distant = fixture.world.getBlockAt(900, 75, -850)
            val other = paper.addSimpleWorld("other").getBlockAt(distant.x, distant.y, distant.z)
            fun absorb(block: Block) = paper.callEvent(SpongeAbsorbEvent(block, listOf(block.state))).isCancelled
            absorb(distant) shouldBe false
            runtime = runtime.copy(settings = runtime.settings.copy(protectWorld = true))
            absorb(distant) shouldBe true
            absorb(other) shouldBe false
            runtime.region.contains(distant.location) shouldBe false
            runtime.region.contains(at(10).location) shouldBe true
        }
    }
})

private fun boundaryScenario(test: BoundaryScenario.() -> Unit) {
    requiredMockBukkitScenario {
        FarmIncidentScenarioFixture.open().use { BoundaryScenario(it).test() }
    }
}

private class BoundaryScenario(val fixture: FarmIncidentScenarioFixture) {
    val paper = fixture.paper
    val admin = mockk<FarmWorldAdminService>(relaxed = true)
    var runtime = fixture.runtime(FarmShiftState(), CuboidBounds(10, 64, 10, 12, 66, 12)).also {
        it.settings = it.settings.copy(protectWorld = false)
    }

    init {
        paper.server.pluginManager.registerEvents(FarmBoundaryProtection({ listOf(runtime) }, admin), fixture.plugin)
    }

    fun at(x: Int, y: Int = 64, z: Int = 10): Block = fixture.world.getBlockAt(x, y, z)

    fun Block.facing(material: Material, direction: BlockFace) = apply {
        type = material
        blockData = (blockData as Directional).apply { facing = direction }
    }
}
