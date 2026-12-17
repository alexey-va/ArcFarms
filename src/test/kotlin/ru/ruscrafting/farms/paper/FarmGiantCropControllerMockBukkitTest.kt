package ru.ruscrafting.farms.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.data.BlockData
import org.bukkit.entity.BlockDisplay
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import org.mockbukkit.mockbukkit.world.WorldMock
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.domain.FarmGiantCropBlueprint
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmRules
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort

private class CropOutline(val block: BlockData, val handle: PacketBlockDisplay)

class FarmGiantCropControllerMockBukkitTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    lateinit var world: WorldMock
    lateinit var plugin: Plugin
    lateinit var controller: FarmGiantCropController
    lateinit var displays: PaperPacketDisplays
    lateinit var access: WorksiteAccessPort
    lateinit var runtime: FarmRuntime
    val audiences = linkedMapOf<PacketDisplayAudienceGroup, (Player) -> Boolean>()
    val outlines = linkedMapOf<FarmPlotPosition, CropOutline>()

    beforeEach {
        paper = MockBukkitTestRuntime.open()
        world = paper.server.addSimpleWorld("farm")
        world.getChunkAt(0, 0).load()
        plugin = paper.createSimplePlugin("GiantCropSurfaceTest")
        access = mockk()
        every { access.isAdminEditing(any()) } returns false
        every { access.hasAccess(any(), "farm.use") } returns true
        runtime = FarmRuntime(
            settings = mockk { every { id } returns "farm"; every { permission } returns "farm.use" },
            region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 0, 0, 31, 128, 15)),
            orders = emptyMap(), orderList = emptyList(), rules = FarmRules(listOf(50), 1, 1000),
            state = FarmShiftState(
                phase = FarmPhase.INCIDENT, sequence = 73, incidentType = FarmIncidentType.GIANT_CROP,
                specialIncident = FarmSpecialIncidentState(crop = "PUMPKIN"),
            ),
        )
        outlines.clear()
        audiences.clear()
        displays = mockk()
        every { displays.createAudienceGroup(any()) } answers {
            val group = mockk<PacketDisplayAudienceGroup>()
            audiences[group] = firstArg<(Player) -> Boolean>()
            every { group.close() } answers { check(audiences.remove(group) != null) }
            group
        }
        every { displays.spawnBlock(any(), any()) } answers {
            val position = firstArg<Location>().toFarmPlotPosition()
            val handle = mockk<PacketBlockDisplay>(relaxUnitFun = true)
            check(outlines.put(position, CropOutline(secondArg<BlockData>().clone(), handle)) == null)
            every { handle.transformation } answers { Transformation(Vector3f(), Quaternionf(), Vector3f(1f), Quaternionf()) }
            every { handle.isValid } answers { outlines[position]?.handle === handle }
            every { handle.remove() } answers { check(outlines.remove(position)?.handle === handle) }
            handle
        }
        controller = FarmGiantCropController(plugin, displays, access) { listOf(runtime) }
    }

    afterEach { paper.close() }

    fun ensure(crop: String = "PUMPKIN", x: Int = 8, progress: Int = 0) = controller.ensure(
        "farm", 73, runtime.region,
        world.getBlockAt(x, 65, 8), crop, setOf(crop), progress,
    )

    fun targets() = controller.targets(world.name, "farm", 73).toSet()

    test("one live field gate restricts every outline across border crossings, access changes and reload") {
        requiredMockBukkitScenario {
            runtime.region = CuboidActivityRegion(world, "farm", CuboidBounds(5, 0, 5, 11, 128, 11))
            val player = paper.addPlayer("Harvester")
            val inside = Location(world, 8.5, 65.0, 8.5)
            val outside = Location(world, 12.5, 65.0, 8.5)
            ensure() shouldBe FarmGiantCropSync(85, 0)
            val (group, visible) = audiences.entries.single()
            outlines.values.forEach { outline -> verify(exactly = 1) { outline.handle.audienceGroup = group } }
            player.teleport(inside)
            visible(player) shouldBe true
            player.teleport(outside)
            visible(player) shouldBe false
            player.teleport(inside)
            visible(player) shouldBe true
            every { access.isAdminEditing(player) } returns true
            visible(player) shouldBe false
            every { access.isAdminEditing(player) } returns false
            every { access.hasAccess(player, "farm.use") } returns false
            visible(player) shouldBe false
            every { access.hasAccess(player, "farm.use") } returns true
            runtime = runtime.copy(region = CuboidActivityRegion(world, "farm", CuboidBounds(9, 0, 5, 11, 128, 11)))
            visible(player) shouldBe false
            player.teleport(Location(world, 9.5, 65.0, 8.5))
            visible(player) shouldBe true
            runtime.state = runtime.state.copy(sequence = 74)
            visible(player) shouldBe false
            verify(exactly = 1) { displays.createAudienceGroup(any()) }
            controller.restoreLoadedAll("reload")
            audiences.size shouldBe 0
            verify(exactly = 1) { group.close() }
        }
    }

    test("each giant crop outlines its physical blocks including leaves and stems without creating world entities") {
        requiredMockBukkitScenario {
            val ordinary = world.getBlockAt(4, 65, 8).apply { type = Material.PUMPKIN }
            val anchor = world.getBlockAt(8, 65, 8)
            for (crop in listOf("PUMPKIN", "MELON", "WHEAT", "CARROTS", "POTATOES", "BEETROOTS")) {
                anchor.type = Material.valueOf(crop)
                val original = anchor.blockData.asString
                val voxels = FarmGiantCropBlueprint.voxels(crop)
                ensure(crop) shouldBe FarmGiantCropSync(voxels.size, 0)
                val initial = outlines.toMap()
                initial.size shouldBe voxels.size
                world.entities.filterIsInstance<BlockDisplay>().size shouldBe 0
                targets() shouldBe initial.keys
                voxels.forEach { voxel ->
                    val block = world.getBlockAt(8 + voxel.dx, 65 + voxel.dy, 8 + voxel.dz)
                    val display = initial.getValue(block.toFarmPlotPosition())
                    display.block.asString shouldBe block.blockData.asString
                    display.block.material.name shouldBe voxel.material
                }
                controller.breakBlock(ordinary, "farm", 73) shouldBe false
                ensure(crop) shouldBe FarmGiantCropSync(voxels.size, 0)
                outlines shouldBe initial
                val sample = initial.values.first().handle
                verify(exactly = 1) {
                    sample.isGlowing = true
                    sample.glowColorOverride = Color.fromRGB(255, 194, 84)
                    sample.brightness = match<Display.Brightness> { it.blockLight == 15 && it.skyLight == 15 }
                    sample.viewRange = 8f
                    sample.pauseWhenNotObserved = false
                    sample.transformation = match { it.scale == Vector3f(1.002f) && it.translation == Vector3f(-0.001f) }
                }
                controller.restoreZoneNow(world, "farm")
                audiences.size shouldBe 0
                outlines.size shouldBe 0
                targets().size shouldBe 0
                anchor.blockData.asString shouldBe original
                ordinary.type shouldBe Material.PUMPKIN
            }
        }
    }

    test("a hit removes just that outline and resumed journals never relight the hole or duplicate the scene") {
        requiredMockBukkitScenario {
            val chunk = world.getChunkAt(0, 0)
            val foreign = world.spawn(world.getBlockAt(3, 65, 3).location, BlockDisplay::class.java)
            ensure() shouldBe FarmGiantCropSync(85, 0)
            val hit = world.getBlockAt(10, 67, 8)
            val remaining = outlines - hit.toFarmPlotPosition()
            controller.breakBlock(hit, "farm", 73) shouldBe true
            controller.breakBlock(hit, "farm", 73) shouldBe false
            outlines.size shouldBe 84
            outlines shouldBe remaining
            targets() shouldBe remaining.keys
            controller.targets("other", "farm", 73) shouldBe emptyList()
            controller.targets(world.name, "other", 73) shouldBe emptyList()
            controller.targets(world.name, "farm", 74) shouldBe emptyList()
            controller.clearHighlights(world, "farm", 73)
            audiences.size shouldBe 0
            outlines.size shouldBe 0
            controller = FarmGiantCropController(plugin, displays, access) { listOf(runtime) }
            controller.onChunkLoad(chunk)
            ensure() shouldBe FarmGiantCropSync(85, 1)
            outlines.keys shouldBe remaining.keys
            targets() shouldBe remaining.keys
            hit.type shouldBe Material.AIR
            runtime.state = runtime.state.copy(phase = FarmPhase.HARVESTING)
            controller.onChunkLoad(chunk)
            audiences.size shouldBe 0
            outlines.size shouldBe 0
            foreign.isValid shouldBe true
        }
    }

    test("the last stem loses its outline on hit before the first restoration batch") {
        requiredMockBukkitScenario {
            ensure(progress = 84) shouldBe FarmGiantCropSync(85, 84)
            val stem = requireNotNull(targets().single().block())
            stem.type shouldBe Material.OAK_FENCE
            controller.breakBlock(stem, "farm", 73) shouldBe true
            audiences.size shouldBe 0
            outlines.size shouldBe 0
            targets().size shouldBe 0
            ensure() shouldBe FarmGiantCropSync(85, 85)
            outlines.size shouldBe 0
            controller.beginRestore(world, "farm", 73)
            controller.processRestores(85)
            ensure("WHEAT") shouldBe FarmGiantCropSync(37, 0)
            controller.beginRestore(world, "farm", 73)
            outlines.size shouldBe 0
            controller.restoreLoadedAll("shutdown")
            stem.type shouldBe Material.AIR
        }
    }

    test("unloading one chunk keeps the other outlines stable and never forces a reload") {
        requiredMockBukkitScenario {
            val east = world.getChunkAt(1, 0)
            ensure(x = 15) shouldBe FarmGiantCropSync(85, 0)
            val hit = world.getBlockAt(17, 66, 8)
            controller.breakBlock(hit, "farm", 73) shouldBe true
            val west = outlines.filterKeys { it.x < 16 }
            val group = audiences.keys.single()
            controller.beforeChunkUnload(east)
            world.unloadChunk(1, 0, true) shouldBe true
            ensure(x = 15) shouldBe null
            world.isChunkLoaded(1, 0) shouldBe false
            outlines shouldBe west
            targets() shouldBe west.keys
            controller.onChunkLoad(world.getChunkAt(1, 0))
            outlines.size shouldBe 84
            audiences.keys.single() shouldBe group
            outlines.containsKey(hit.toFarmPlotPosition()) shouldBe false
            outlines.filterKeys { it.x < 16 } shouldBe west
            targets() shouldBe outlines.keys
            controller.restoreLoadedAll("reload")
            audiences.size shouldBe 0
            outlines.size shouldBe 0
            targets().size shouldBe 0
        }
    }

    test("giant crop rejects terrain above any sculpture column") {
        val anchor = world.getBlockAt(8, 65, 8).apply { type = Material.WHEAT }
        val region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 0, 0, 15, 128, 15))

        controller.placementIssue(region, anchor, "WHEAT", setOf("WHEAT")) shouldBe null

        for (x in 6..10) for (z in 6..10) world.getBlockAt(x, 75, z).type = Material.STONE
        controller.placementIssue(region, anchor, "WHEAT", setOf("WHEAT")) shouldBe "covered_target"
    }
})
