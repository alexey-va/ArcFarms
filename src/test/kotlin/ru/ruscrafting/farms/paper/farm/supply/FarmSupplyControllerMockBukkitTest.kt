package ru.ruscrafting.farms.paper.farm.supply

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PacketTextDisplay
import org.bukkit.Location
import net.kyori.adventure.text.Component
import org.bukkit.Material
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mockbukkit.mockbukkit.world.WorldMock
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.FarmSupplySettings
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.CountingFarmEntityLookup
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmFieldPoiVisibility
import ru.arc.paper.testing.MockBukkitTestRuntime

class FarmSupplyControllerMockBukkitTest : FunSpec({
    lateinit var server: ServerMock
    lateinit var world: WorldMock
    lateinit var player: PlayerMock
    lateinit var paper: MockBukkitTestRuntime
    lateinit var plugin: Plugin

    beforeEach {
        paper = MockBukkitTestRuntime.open()
        server = paper.server
        plugin = paper.createSimplePlugin("FarmSupplyTest")
        world = server.addSimpleWorld("farm")
        world.getChunkAt(0, 0).load()
        player = server.addPlayer("Worker")
        player.teleport(world.spawnLocation)
    }

    afterEach {
        paper.close()
    }

    test("service item is replaced instead of duplicated and is removed at the farm boundary") {
        val controller = controller(plugin)
        val runtime = runtime(world)

        controller.give(runtime, FarmSupplyKind.TOOL, player) shouldBe true
        controller.give(runtime, FarmSupplyKind.TOOL, player) shouldBe true

        player.inventory.storageContents.filterNotNull().filter(controller::isServiceItem) shouldHaveSize 1
        controller.removeServiceItems(player, runtime.settings.id, "left_zone")
        player.inventory.storageContents.filterNotNull().filter(controller::isServiceItem) shouldHaveSize 0
    }

    test("required supply leaves the selected slot and held item alone") {
        val controller = controller(plugin)
        val runtime = runtime(world)
        player.inventory.heldItemSlot = 4
        player.inventory.setItem(4, ItemStack(Material.DIAMOND, 3))

        controller.give(runtime, FarmSupplyKind.TOOL, player) shouldBe true

        controller.isServiceItem(player.inventory.getItem(0), FarmSupplyKind.TOOL) shouldBe true
        player.inventory.heldItemSlot shouldBe 4
        player.inventory.getItem(4) shouldBe ItemStack(Material.DIAMOND, 3)
    }

    test("required supply leaves a full inventory unchanged") {
        val controller = controller(plugin)
        val runtime = runtime(world)
        player.inventory.heldItemSlot = 4
        repeat(player.inventory.storageContents.size) { slot ->
            player.inventory.setItem(slot, ItemStack(Material.COBBLESTONE, slot + 1))
        }
        val before = player.inventory.storageContents.map { it?.clone() }

        controller.give(runtime, FarmSupplyKind.TOOL, player) shouldBe false

        player.inventory.storageContents.toList() shouldBe before
    }

    test("required equipment retries after a full inventory and never duplicates a complete loadout") {
        val controller = controller(plugin)
        val runtime = runtime(world)
        runtime.state = runtime.state.copy(phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.BIRDS)
        repeat(player.inventory.storageContents.size) { player.inventory.setItem(it, ItemStack(Material.STONE)) }
        controller.ensureRequired(runtime, player) shouldBe false
        player.inventory.setItem(9, null)
        player.inventory.setItem(10, null)
        controller.ensureRequired(runtime, player) shouldBe true
        val supplied = player.inventory.storageContents.map { it?.clone() }
        controller.ensureRequired(runtime, player) shouldBe true
        player.inventory.storageContents.toList() shouldBe supplied
        player.inventory.storageContents.forEachIndexed { slot, item ->
            if (item?.type == Material.ARROW) player.inventory.setItem(slot, null)
        }
        controller.ensureRequired(runtime, player) shouldBe true
        player.inventory.storageContents.filterNotNull().count { it.type == Material.BOW } shouldBe 1
        player.inventory.storageContents.filterNotNull().count { it.type == Material.ARROW } shouldBe 1
        runtime.state = runtime.state.copy(phase = FarmPhase.HARVESTING)
        controller.removeServiceItems(player, reason = "test")
        controller.ensureRequired(runtime, player) shouldBe true
        player.inventory.storageContents.filterNotNull().any(controller::isServiceItem) shouldBe false
    }

    test("reconcile removes obsolete equipment when the required supply changes") {
        val controller = controller(plugin)
        val runtime = runtime(world)
        runtime.state = runtime.state.copy(phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.DROUGHT)
        controller.give(runtime, FarmSupplyKind.WATER, player) shouldBe true
        controller.isServiceItem(player.inventory.itemInMainHand, runtime.settings.id, FarmSupplyKind.WATER) shouldBe true

        runtime.state = runtime.state.copy(incidentType = FarmIncidentType.BIRDS)
        controller.ensureRequired(runtime, player) shouldBe true

        player.inventory.contents.filterNotNull().none {
            controller.isServiceItem(it, runtime.settings.id, FarmSupplyKind.WATER)
        } shouldBe true
        player.inventory.contents.filterNotNull().count {
            controller.isServiceItem(it, runtime.settings.id, FarmSupplyKind.ARCHERY)
        } shouldBe 2
    }

    test("water cannon is selected on issue only and a player can switch away in Creative or Survival") {
        val controller = controller(plugin)
        val runtime = runtime(world)
        runtime.state = runtime.state.copy(phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.BARN_FIRE)
        val supplies = runtime.settings.supplies
        every { supplies.fireEquipmentMaterial } returns "PAPER"
        every { supplies.fireEquipmentCustomModelData } returns 2_100_007
        val model = "arc:event_sights/vepr_12_hip"
        every { supplies.fireEquipmentItemModel } returns model
        for (mode in listOf(org.bukkit.GameMode.CREATIVE, org.bukkit.GameMode.SURVIVAL)) {
            player.gameMode = mode
            player.inventory.heldItemSlot = 4
            player.inventory.setItem(4, ItemStack(Material.DIAMOND, 3))
            controller.ensureRequired(runtime, player) shouldBe true
            val cannon = player.inventory.itemInMainHand
            controller.isServiceItem(cannon, FarmSupplyKind.FIRE) shouldBe true
            cannon.itemMeta.customModelData shouldBe 2_100_007
            cannon.itemMeta.itemModel.toString() shouldBe model
            player.inventory.getItem(4) shouldBe ItemStack(Material.DIAMOND, 3)
            player.inventory.heldItemSlot = 4
            controller.ensureRequired(runtime, player) shouldBe true
            player.inventory.heldItemSlot shouldBe 4
            cannon.editMeta { it.setCustomModelData(2_100_009) }
            player.inventory.setItem(0, cannon)
            controller.ensureRequired(runtime, player) shouldBe true
            player.inventory.itemInMainHand.itemMeta.customModelData shouldBe 2_100_007
            player.inventory.storageContents.count { controller.isServiceItem(it) } shouldBe 1
            controller.removeServiceItems(player, runtime.settings.id, "left_zone")
            player.inventory.storageContents.none { controller.isServiceItem(it) } shouldBe true
            player.inventory.getItem(4) shouldBe ItemStack(Material.DIAMOND, 3)
        }
    }

    test("a full bag retries the cannon when one storage slot opens without deleting personal gear") {
        val controller = controller(plugin)
        val runtime = runtime(world)
        runtime.state = runtime.state.copy(phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.BARN_FIRE)
        player.inventory.heldItemSlot = 4
        repeat(player.inventory.storageContents.size) { player.inventory.setItem(it, ItemStack(Material.STONE, it + 1)) }
        val before = player.inventory.storageContents.map { it?.clone() }
        controller.ensureRequired(runtime, player) shouldBe false
        player.inventory.storageContents.toList() shouldBe before
        player.inventory.setItem(13, null)
        controller.ensureRequired(runtime, player) shouldBe true
        controller.isServiceItem(player.inventory.itemInMainHand, FarmSupplyKind.FIRE) shouldBe true
        player.inventory.getItem(13) shouldBe before[4]
        runtime.state = runtime.state.copy(phase = FarmPhase.HARVESTING, incidentType = null)
        controller.ensureRequired(runtime, player) shouldBe true
        player.inventory.itemInMainHand.type shouldBe Material.AIR
        player.inventory.storageContents.filterNotNull().map { it.amount }.sorted() shouldBe
            before.filterIndexed { index, _ -> index != 13 }.map { it!!.amount }
    }

    test("reconcile removes obsolete farm equipment from storage, offhand, cursor, and open top inventory") {
        val controller = controller(plugin)
        val runtime = runtime(world)
        runtime.state = runtime.state.copy(phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.BARN_FIRE)
        controller.give(runtime, FarmSupplyKind.FIRE, player) shouldBe true
        val equipment = requireNotNull(player.inventory.storageContents.first { controller.isServiceItem(it, FarmSupplyKind.FIRE) })
        player.inventory.setItem(2, equipment.clone())
        player.inventory.setItem(0, null)
        val top = server.createInventory(null, 9, Component.text("Test inventory"))
        player.openInventory(top)
        player.inventory.setItemInOffHand(equipment.clone())
        player.setItemOnCursor(equipment.clone())
        player.openInventory.topInventory.setItem(0, equipment.clone())
        player.inventory.setItem(1, ItemStack(Material.DIAMOND))

        runtime.state = runtime.state.copy(phase = FarmPhase.HARVESTING, incidentType = null)
        controller.ensureRequired(runtime, player) shouldBe true

        player.inventory.contents.filterNotNull().none { controller.isServiceItem(it) } shouldBe true
        player.itemOnCursor.type shouldBe Material.AIR
        player.openInventory.topInventory.contents.filterNotNull().none { controller.isServiceItem(it) } shouldBe true
        player.inventory.getItem(1) shouldBe ItemStack(Material.DIAMOND)
    }

    test("hiding optional supply points removes existing scenes and survives controller restart") {
        val runtime = runtime(world)
        val controller = controller(plugin)
        controller.ensure(runtime, supplyPoints(world)::getValue)
        world.entities.filter(controller::owns) shouldHaveSize 5
        every { runtime.settings.supplyPointsVisible } returns false
        val restarted = controller(plugin)
        restarted.ensure(runtime, supplyPoints(world)::getValue)
        world.entities.filter(restarted::owns) shouldHaveSize 0
        restarted.ensure(runtime, supplyPoints(world)::getValue)
        world.entities.filter(restarted::owns) shouldHaveSize 0
    }

    test("loaded supply scene converges after controller restart without duplicate entities") {
        val runtime = runtime(world)
        val points = supplyPoints(world)
        val first = controller(plugin)

        first.ensure(runtime, points::getValue)
        val firstOwned = world.entities.filter(first::owns)
        firstOwned shouldHaveSize 5
        firstOwned.map { it.uniqueId }.distinct() shouldHaveSize 5

        val afterRestart = controller(plugin)
        afterRestart.ensure(runtime, points::getValue)
        val reconciled = world.entities.filter(afterRestart::owns)
        reconciled shouldHaveSize 5
        reconciled.map { it.uniqueId }.distinct() shouldHaveSize 5
        reconciled.count { afterRestart.interaction(it)?.zoneId == runtime.settings.id } shouldBe 5
    }

    test("supply scene promotes only the currently required point to full-field visibility") {
        val handles = mutableListOf<PacketItemDisplay>()
        val labels = mutableListOf<PacketTextDisplay>()
        val displays = mockk<PaperPacketDisplays>(relaxed = true)
        every { displays.spawnItem(any(), any()) } answers {
            val at = firstArg<Location>().clone()
            mockk<PacketItemDisplay>(relaxed = true) {
                every { isValid } returns true
                every { location } returns at
            }.also(handles::add)
        }
        every { displays.spawnText(any(), any()) } answers {
            val at = firstArg<Location>().clone()
            mockk<PacketTextDisplay>(relaxed = true) {
                every { isValid } returns true
                every { location } returns at
            }.also(labels::add)
        }
        val controller = controller(plugin, displays = displays)
        val runtime = runtime(world)
        controller.ensure(runtime, supplyPoints(world)::getValue)
        handles shouldHaveSize FarmSupplyKind.entries.size
        labels shouldHaveSize FarmSupplyKind.entries.size
        labels.forEach { label -> verify(exactly = 1) { label.brightness = Display.Brightness(15, 15) } }
        handles.forEach { handle ->
            verify { handle.viewRange = FarmFieldPoiVisibility.nearby(30.0f) }
        }
        val interactionIds = world.entities.filter(controller::owns).map { it.uniqueId }.toSet()
        runtime.state = runtime.state.copy(phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.BIRDS)
        controller.ensure(runtime, supplyPoints(world)::getValue)
        handles shouldHaveSize FarmSupplyKind.entries.size
        world.entities.filter(controller::owns).map { it.uniqueId }.toSet() shouldBe interactionIds
        FarmSupplyKind.entries.forEachIndexed { index, kind ->
            val handle = handles[index]
            if (kind == FarmSupplyKind.ARCHERY) verify { handle.viewRange = 3.0f }
            else verify(exactly = 2) { handle.viewRange = FarmFieldPoiVisibility.nearby(30.0f) }
        }
    }

    test("fire equipment is bound to the farm that issued it") {
        val controller = controller(plugin)
        val runtime = runtime(world)

        controller.give(runtime, FarmSupplyKind.FIRE, player) shouldBe true
        val equipment = player.inventory.storageContents.filterNotNull().single(controller::isServiceItem)

        controller.isServiceItem(equipment, FarmSupplyKind.FIRE) shouldBe true
        controller.isServiceItem(equipment, runtime.settings.id, FarmSupplyKind.FIRE) shouldBe true
        controller.isServiceItem(equipment, "another_farm", FarmSupplyKind.FIRE) shouldBe false
    }

    test("dropping fire equipment consumes it instead of leaving a pickup") {
        val controller = controller(plugin)
        val runtime = runtime(world)
        controller.give(runtime, FarmSupplyKind.FIRE, player) shouldBe true
        val equipment = player.inventory.storageContents.filterNotNull().single(controller::isServiceItem)
        player.inventory.removeItem(equipment)
        val dropped = world.dropItem(player.location, equipment)

        controller.discardDroppedFireEquipment(player, dropped) shouldBe true

        dropped.isValid shouldBe false
        player.inventory.storageContents.filterNotNull().none(controller::isServiceItem) shouldBe true
    }

    test("cleanup removes every loaded supply entity and every online tagged item") {
        val controller = controller(plugin)
        val runtime = runtime(world)
        controller.ensure(runtime, supplyPoints(world)::getValue)
        controller.give(runtime, FarmSupplyKind.WATER, player)
        world.entities.count(controller::owns) shouldBeGreaterThan 0

        controller.cleanup("reload")

        world.entities.count(controller::owns) shouldBe 0
        player.inventory.storageContents.filterNotNull().count(controller::isServiceItem) shouldBe 0
    }

    test("supply scene scans existing entities once and then uses tracked UUIDs") {
        val lookup = CountingFarmEntityLookup()
        val controller = controller(plugin, lookup)
        val runtime = runtime(world)

        repeat(20) { controller.ensure(runtime, supplyPoints(world)::getValue) }

        lookup.worldScans shouldBe 1
        lookup.globalScans shouldBe 0
    }
})

private fun controller(
    plugin: Plugin,
    entityLookup: CountingFarmEntityLookup = CountingFarmEntityLookup(),
    displays: PaperPacketDisplays = mockk(relaxed = true),
): FarmSupplyController {
    val config = mockk<ArcFarmsConfig> { every { sounds } returns false }
    val locale = mockk<ArcFarmsLocale>(relaxed = true) {
        every { render(any(), any(), any()) } answers { Component.text(firstArg<MessageKey>().path) }
    }
    return FarmSupplyController(
        plugin = plugin,
        locale = locale,
        debug = ArcFarmsDebug({ false }) {},
        settings = { config },
        entityLookup = entityLookup,
        displays = displays,
    )
}

private fun runtime(world: WorldMock): FarmRuntime {
    val supplies = mockk<FarmSupplySettings> {
        every { toolMaterial } returns "IRON_HOE"
        every { seedAmount } returns 16
        every { bowMaterial } returns "BOW"
        every { arrowMaterial } returns "ARROW"
        every { arrowAmount } returns 32
        every { fireEquipmentMaterial } returns "SPYGLASS"
        every { fireEquipmentCustomModelData } returns 0
        every { fireEquipmentItemModel } returns null
        every { itemScale } returns 1.35f
    }
    val settings = mockk<FarmZoneSettings> {
        every { id } returns "communal_farm"
        every { this@mockk.supplies } returns supplies
        every { supplyPointsVisible } returns true
        every { supplyNearbyViewDistance } returns 30.0f
        every { displayViewRange } returns 1.0f
    }
    return FarmRuntime(
        settings = settings,
        region = CuboidActivityRegion(world, "farm", CuboidBounds(-32, 0, -32, 32, 128, 32)),
        orders = emptyMap(),
        orderList = emptyList(),
        rules = mockk(relaxed = true),
        state = FarmShiftState(preparationCrop = Material.WHEAT.name),
    )
}

private fun supplyPoints(world: WorldMock): Map<FarmSupplyKind, FarmPointPosition> = mapOf(
    FarmSupplyKind.TOOL to FarmPointPosition(world.name, 1.5, 65.0, 1.5),
    FarmSupplyKind.SEEDS to FarmPointPosition(world.name, 4.5, 65.0, 1.5),
    FarmSupplyKind.WATER to FarmPointPosition(world.name, 7.5, 65.0, 1.5),
    FarmSupplyKind.ARCHERY to FarmPointPosition(world.name, 10.5, 65.0, 1.5),
    FarmSupplyKind.FIRE to FarmPointPosition(world.name, 13.5, 65.0, 1.5),
)
