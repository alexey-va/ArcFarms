package ru.ruscrafting.farms.paper.farm.harvest

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import net.kyori.adventure.text.Component
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.block.data.Ageable
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockDropItemEvent
import org.bukkit.inventory.ItemStack
import org.mockbukkit.mockbukkit.world.WorldMock
import ru.arc.core.BukkitTaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.FarmCropBreakEffectsSettings
import ru.ruscrafting.farms.config.FarmSpecialIncidentSettings
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.domain.EngineResult
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmOrder
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmRules
import ru.ruscrafting.farms.domain.FarmShiftEvent
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.farm.field.FarmFieldMaintenance
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.WorksiteRuntimePort
import ru.ruscrafting.farms.paper.farm.FarmShiftStarter
import ru.ruscrafting.farms.paper.farm.FarmTaskHintSink
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.incident.drought.FarmDroughtIncident
import ru.ruscrafting.farms.paper.farm.placement.FarmPlacementService
import ru.ruscrafting.farms.paper.farm.recovery.FarmFixedCropRecoveryController
import ru.ruscrafting.farms.paper.farm.recovery.FarmIncidentRecoveryController

class FarmHarvestControllerMockBukkitTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    lateinit var world: WorldMock

    beforeEach {
        paper = MockBukkitTestRuntime.open()
        world = paper.server.addSimpleWorld("farm")
        world.getChunkAt(0, 0).load()
    }

    afterEach {
        paper.close()
    }

    test("wheat harvest credits once and preserves carrots received on both sides of the replant tick") {
        with(WheatScenario(paper, world)) {
            val harvest = BlockBreakEvent(block, player)
            controller.onBreak(harvest, runtime)
            harvest.isCancelled shouldBe false
            harvest.isDropItems shouldBe false
            harvest.expToDrop shouldBe 0
            block.type = Material.AIR // Paper breaks the block after the event.

            val carrots = ItemStack(Material.CARROT, 2).apply { editMeta { it.displayName(Component.text("Gift")) } }
            val earlyDrop = world.dropItem(block.location.toCenterLocation(), carrots.clone())
            player.inventory.setItem(0, carrots.clone())
            paper.performTicks(1)

            val lateDrop = world.dropItem(block.location.toCenterLocation(), carrots.clone())
            player.inventory.setItem(1, carrots.clone())
            paper.performTicks(2)

            earlyDrop.isValid shouldBe true
            lateDrop.isValid shouldBe true
            earlyDrop.itemStack shouldBe carrots
            lateDrop.itemStack shouldBe carrots
            player.inventory.getItem(0) shouldBe carrots
            player.inventory.getItem(1) shouldBe carrots
            block.type shouldBe Material.WHEAT
            (block.blockData as Ageable).age shouldBe 0
            runtime.state.progress shouldBe mapOf(Material.WHEAT.name to 1)
            runtime.state.contributors shouldBe mapOf(player.uniqueId to 1)
            verify(exactly = 1) { transitions.apply(runtime, any(), player) }

            val wheat = mockk<Item> { every { itemStack } returns ItemStack(Material.WHEAT) }
            val other = mockk<Item> { every { itemStack } returns ItemStack(Material.STICK) }
            val dropEvent = BlockDropItemEvent(block, wheatState, player, mutableListOf(wheat, other))
            controller.onBlockDrop(dropEvent, runtime)
            dropEvent.items shouldBe listOf(other)
            earlyDrop.isValid shouldBe true
            lateDrop.isValid shouldBe true
        }
    }

    test("periodic repair waits for a pending replant, then normal repair resumes") {
        with(WheatScenario(paper, world)) {
            val soil = block.getRelative(org.bukkit.block.BlockFace.DOWN)
            soil.type = Material.FARMLAND
            val bed = FarmPlotPosition(world.name, soil.x, soil.y, soil.z)
            runtime.state = runtime.state.copy(preparationPatch = listOf(bed), preparationReleased = true,
                preparationCrop = "WHEAT", plantedPlots = setOf(bed), tilledPlots = setOf(bed))
            val index = mockk<FarmBlockRegistry> { every { beds("communal_farm") } returns emptySet() }
            val repair = FarmFieldMaintenance(FarmBlockLedger(plugin), index, port, port, port)
            block.blockData = (block.blockData as Ageable).also { it.age = it.maximumAge }
            val second = BlockBreakEvent(block, player)
            controller.onBreak(second, runtime)
            second.isCancelled shouldBe false
            val duplicate = BlockBreakEvent(block, player)
            controller.onBreak(duplicate, runtime)
            duplicate.isCancelled shouldBe true
            block.type = Material.AIR
            repair.maintain(runtime, false, emptySet())
            paper.performTicks(2)
            runtime.state.progress["WHEAT"] shouldBe 1
            (block.blockData as Ageable).age shouldBe 0
            verify(exactly = 1) { transitions.apply(runtime, any(), player) }

            // After the one-tick handoff an unrelated missing plant on this bed is still repaired.
            block.type = Material.AIR
            repair.maintain(runtime, false, emptySet())
            block.type shouldBe Material.WHEAT
            runtime.state.progress["WHEAT"] shouldBe 1

            // A late veto keeps the crop and releases the bed without credit.
            block.blockData = (block.blockData as Ageable).also { it.age = it.maximumAge }
            val veto = BlockBreakEvent(block, player)
            controller.onBreak(veto, runtime)
            veto.isCancelled = true
            paper.performTicks(2)
            runtime.pendingReplants.isEmpty() shouldBe true
            runtime.state.progress["WHEAT"] shouldBe 1
        }
    }

    test("two simultaneous harvests at 191 of 1280 leave the uncredited wheat ripe across the event boundary") {
        with(WheatScenario(paper, world)) {
            val (neighbour, _) = simultaneousHarvest(191)
            runtime.state.phase shouldBe FarmPhase.INCIDENT
            runtime.state.progress["WHEAT"] shouldBe 192
            runtime.state.contributors shouldBe mapOf(player.uniqueId to 1)
            (block.blockData as Ageable).age shouldBe 0
            (neighbour.blockData as Ageable).let { it.age shouldBe it.maximumAge }
            runtime.pendingReplants.isEmpty() shouldBe true
        }
    }

    test("two simultaneous harvests before the boundary credit both workers once") {
        with(WheatScenario(paper, world)) {
            val (neighbour, otherPlayer) = simultaneousHarvest(190)
            runtime.state.phase shouldBe FarmPhase.INCIDENT
            runtime.state.progress["WHEAT"] shouldBe 192
            runtime.state.contributors shouldBe mapOf(player.uniqueId to 1, otherPlayer.uniqueId to 1)
            (block.blockData as Ageable).age shouldBe 0
            (neighbour.blockData as Ageable).age shouldBe 0
            runtime.pendingReplants.isEmpty() shouldBe true
        }
    }

    test("a rejected replant task keeps the plant and releases its reservation") {
        with(WheatScenario(paper, world)) {
            every { port.runLater(any(), any()) } returns false
            val retired = BlockBreakEvent(block, player)
            controller.onBreak(retired, runtime)
            retired.isCancelled shouldBe true
            runtime.pendingReplants.isEmpty() shouldBe true
            runtime.state.progress.isEmpty() shouldBe true
        }
    }

    test("first fixed crop hit commits durable recovery without waiting for block break") {
        val plugin = paper.createSimplePlugin("FarmHarvestTest")
        val player = paper.addPlayer("Worker")
        val block = world.getBlockAt(5, 64, 5).apply { type = Material.MELON }
        val order = FarmOrder("test_order", mapOf(Material.MELON.name to 10))
        val incidentSettings = mockk<FarmSpecialIncidentSettings> {
            every { channelAutomaticEnabled } returns false
        }
        val runtime = FarmRuntime(
            settings = mockk<FarmZoneSettings> {
                every { id } returns "communal_farm"
                every { permission } returns "arcfarms.farm"
                every { crops } returns setOf(Material.MELON.name)
                every { cropEffects } returns FarmCropBreakEffectsSettings()
                every { specialIncidents } returns incidentSettings
            },
            region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 0, 0, 31, 128, 31)),
            orders = mapOf(order.id to order),
            orderList = listOf(order),
            rules = FarmRules(listOf(50), 1, 1_000L),
            state = FarmShiftState(phase = FarmPhase.HARVESTING, orderId = order.id, sequence = 7L),
        )
        val port = mockk<WorksiteRuntimePort>(relaxed = true) {
            every { hasAccess(player, "arcfarms.farm") } returns true
        }
        val committed = slot<(FarmRuntime, Player, String) -> Unit>()
        val fixedCrops = mockk<FarmFixedCropRecoveryController>(relaxed = true) {
            every { prepareHarvest(runtime, player, block, any(), capture(committed)) } returns true
        }
        val incidentRecovery = mockk<FarmIncidentRecoveryController>(relaxed = true) {
            every { pending(runtime) } returns false
        }
        val controller = FarmHarvestController(
            settings = {
                mockk<ArcFarmsConfig>(relaxed = true) {
                    every { particles } returns true
                    every { sounds } returns false
                }
            },
            locale = mockk<ArcFarmsLocale>(relaxed = true),
            debug = ArcFarmsDebug({ false }) {},
            access = port,
            audience = port,
            tasks = port,
            ledger = FarmBlockLedger(plugin),
            fixedCrops = fixedCrops,
            incidentRecovery = incidentRecovery,
            drought = mockk<FarmDroughtIncident>(relaxed = true),
            placement = mockk<FarmPlacementService>(relaxed = true),
            transitions = mockk<FarmTransitionSink>(relaxed = true),
            shiftStarter = mockk<FarmShiftStarter>(relaxed = true),
            taskHints = mockk<FarmTaskHintSink>(relaxed = true),
            runtimes = { listOf(runtime) },
            clock = { 1_000L },
        )
        controller.plannedIncident(
            runtime,
            FarmOrder(
                "channels_disabled",
                mapOf(Material.MELON.name to 10),
                incidentTypes = listOf(FarmIncidentType.CHANNELS, FarmIncidentType.PESTS),
            ),
        ) shouldBe FarmIncidentType.PESTS
        controller.onFixedCropHit(runtime, player, block) shouldBe true

        block.type shouldBe Material.MELON
        verify(exactly = 1) { fixedCrops.prepareHarvest(runtime, player, block, 1_000L, any()) }

        block.type = Material.AIR
        committed.captured(runtime, player, Material.MELON.name)

        world.spawnedParticles.map { it.particle }.toSet() shouldBe setOf(
            Particle.BLOCK,
            Particle.DUST_COLOR_TRANSITION,
            Particle.COMPOSTER,
            Particle.POOF,
        )
    }
})

private class WheatScenario(val paper: MockBukkitTestRuntime, val world: WorldMock) {
    val plugin = paper.createSimplePlugin("FarmWheatHarvest")
    val scheduler = BukkitTaskScheduler(plugin)
    val player = paper.addPlayer("Worker")
    val block = world.getBlockAt(5, 64, 5).apply {
        type = Material.WHEAT
        blockData = (blockData as Ageable).also { it.age = it.maximumAge }
    }
    val wheatState = block.state
    val order = FarmOrder("test_order", mapOf(Material.WHEAT.name to 10))
    val runtime = FarmRuntime(
        settings = mockk<FarmZoneSettings>(relaxed = true) {
            every { id } returns "communal_farm"
            every { permission } returns "arcfarms.farm"
            every { crops } returns setOf(Material.WHEAT.name)
        },
        region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 0, 0, 31, 128, 31)),
        orders = mapOf(order.id to order),
        orderList = listOf(order),
        rules = FarmRules(listOf(50), 1, 1_000L),
        state = FarmShiftState(phase = FarmPhase.HARVESTING, orderId = order.id, sequence = 7L),
    )
    val port = mockk<WorksiteRuntimePort>(relaxed = true) {
        every { hasAccess(player, "arcfarms.farm") } returns true
        every { isOperational() } returns true
        every { runLater(any(), any()) } answers {
            val callback = secondArg<() -> Unit>()
            scheduler.runLater(firstArg(), Runnable { callback() })
            true
        }
    }
    val transitions = mockk<FarmTransitionSink> {
        every { apply(runtime, any(), player) } answers {
            runtime.state = secondArg<EngineResult<FarmShiftState, FarmShiftEvent>>().state
        }
    }
    val controller = FarmHarvestController(
        settings = { mockk<ArcFarmsConfig>(relaxed = true) },
        locale = mockk<ArcFarmsLocale>(relaxed = true),
        debug = ArcFarmsDebug({ false }) {},
        access = port,
        audience = port,
        tasks = port,
        ledger = FarmBlockLedger(plugin),
        fixedCrops = mockk<FarmFixedCropRecoveryController>(relaxed = true),
        incidentRecovery = mockk<FarmIncidentRecoveryController>(relaxed = true),
        drought = mockk<FarmDroughtIncident>(relaxed = true),
        placement = mockk<FarmPlacementService>(relaxed = true),
        transitions = transitions,
        shiftStarter = mockk<FarmShiftStarter>(relaxed = true),
        taskHints = mockk<FarmTaskHintSink>(relaxed = true),
        runtimes = { listOf(runtime) },
        clock = { 1_000L },
    )

    fun simultaneousHarvest(initial: Int): Pair<org.bukkit.block.Block, Player> {
        block.getRelative(org.bukkit.block.BlockFace.DOWN).type = Material.FARMLAND
        val neighbour = world.getBlockAt(6, 64, 5)
        neighbour.getRelative(org.bukkit.block.BlockFace.DOWN).type = Material.FARMLAND
        val otherPlayer = paper.addPlayer("Neighbour")
        every { port.hasAccess(otherPlayer, "arcfarms.farm") } returns true
        every { transitions.apply(runtime, any(), otherPlayer) } answers {
            runtime.state = secondArg<EngineResult<FarmShiftState, FarmShiftEvent>>().state
        }
        val large = order.copy(required = mapOf("WHEAT" to 1280), incidentTypes = listOf(FarmIncidentType.PESTS))
        runtime.orders = mapOf(large.id to large)
        runtime.rules = FarmRules(listOf(15), 1, 1_000L)
        runtime.state = runtime.state.copy(progress = mapOf("WHEAT" to initial), contributors = emptyMap())
        for ((target, worker) in listOf(block to player, neighbour to otherPlayer)) {
            target.type = Material.WHEAT
            target.blockData = (target.blockData as Ageable).also { it.age = it.maximumAge }
            val hit = BlockBreakEvent(target, worker)
            controller.onBreak(hit, runtime)
            hit.isCancelled shouldBe false
            target.type = Material.AIR
        }
        paper.performTicks(2)
        return neighbour to otherPlayer
    }
}
