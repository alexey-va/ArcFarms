package ru.ruscrafting.farms.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Interaction
import org.bukkit.entity.ItemDisplay
import org.bukkit.inventory.ItemStack
import org.mockbukkit.mockbukkit.world.WorldMock
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.domain.FarmPointPosition

class FarmEntityLifecycleMockBukkitTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    lateinit var world: WorldMock

    beforeEach {
        paper = MockBukkitTestRuntime.open()
        world = paper.server.addSimpleWorld("farm")
        world.getChunkAt(0, 0).load()
    }

    afterEach { paper.close() }

    test("night patrol reconciliation scans once per incident sequence") {
        val lookup = CountingFarmEntityLookup()
        val controller = FarmNightShiftController(paper.createSimplePlugin("NightLifecycleTest"), lookup)
        val region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 0, 0, 31, 128, 31))

        repeat(20) {
            controller.sync(
                "farm",
                7L,
                region,
                emptyList(),
                13_000L,
                emptyList(),
                FarmPointPosition("farm", 15.5, 64.0, 15.5),
                mockk(relaxed = true),
                false,
            )
        }

        lookup.worldScans shouldBe 1
        lookup.globalScans shouldBe 0
    }

    test("food delivery ambient time remains fixed while the world clock changes") {
        val controller = FarmNightShiftController(paper.createSimplePlugin("FixedDeliveryTimeTest"))
        val player = paper.addPlayer("Driver")
        player.teleport(Location(world, 8.5, 65.0, 8.5))
        world.time = 6_000L

        controller.syncFixedAmbientTime("food:farm", listOf(player), 18_000L, 18)
        player.playerTime shouldBe 18_000L

        world.time = 12_000L
        repeat(40) { controller.updatePlayerTimes() }
        player.playerTime shouldBe 18_000L
    }

    test("food delivery ambient time eases into night before holding the target") {
        val controller = FarmNightShiftController(paper.createSimplePlugin("GradualDeliveryTimeTest"))
        val player = paper.addPlayer("Driver")
        player.teleport(Location(world, 8.5, 65.0, 8.5))
        world.time = 6_000L
        player.resetPlayerTime()
        val startingTime = player.playerTime

        controller.syncAmbientTime("food:farm", listOf(player), 18_000L, 18)
        player.playerTime shouldBe startingTime

        controller.updatePlayerTimes()
        (player.playerTime != startingTime && player.playerTime != 18_000L) shouldBe true
        repeat(400) { controller.updatePlayerTimes() }
        player.playerTime shouldBe 18_000L

        world.time = 12_000L
        repeat(40) { controller.updatePlayerTimes() }
        player.playerTime shouldBe 18_000L
    }

    test("reloaded channel blockage keeps one transient display and hitbox and inactive clears stay scan free") {
        val lookup = CountingFarmEntityLookup()
        val plugin = paper.createSimplePlugin("SpecialSceneLifecycleTest")
        val manager = FarmSpecialIncidentSceneManager(plugin, ArcFarmsDebug({ false }) {}, lookup)
        val spec = FarmSpecialSceneSpec(
            zoneId = "farm",
            sequence = 4L,
            viewRange = 1f,
            objects = listOf(
                FarmSpecialSceneObject(
                    role = FarmSpecialSceneRole.CHANNEL_BLOCKAGE,
                    index = 0,
                    location = Location(world, 4.5, 65.0, 4.5),
                    item = ItemStack(Material.LEVER),
                ),
                FarmSpecialSceneObject(
                    role = FarmSpecialSceneRole.CHANNEL_BLOCKAGE_HITBOX,
                    index = 0,
                    location = Location(world, 4.5, 65.0, 4.5),
                ),
            ),
        )

        repeat(20) { manager.ensure(spec) }
        val parts = world.entities.filter(manager::owns)
        parts.size shouldBe 2
        parts.filterIsInstance<ItemDisplay>().single().itemStack.type shouldBe Material.LEVER
        parts.filterIsInstance<Interaction>().single().isResponsive shouldBe true
        parts.forEach {
            it.isPersistent shouldBe false
            it.isPersistent = true // Simulate an older instance restored from a chunk.
        }
        manager.onChunkLoad(world.getChunkAt(0, 0))
        val restored = world.entities.filter(manager::owns)
        restored.map { it.uniqueId }.toSet() shouldBe parts.map { it.uniqueId }.toSet()
        restored.forEach { it.isPersistent shouldBe false }
        lookup.worldScans shouldBe 0
        lookup.globalScans shouldBe 0

        manager.clearZone("farm", "test")
        repeat(20) { manager.clearZone("farm", "inactive") }
        world.entities.count(manager::owns) shouldBe 0
        lookup.globalScans shouldBe 0
    }
})
