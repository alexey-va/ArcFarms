package ru.ruscrafting.farms.paper.farm.incident.frost

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.WeatherType
import org.bukkit.block.data.Ageable
import org.bukkit.entity.Interaction
import org.bukkit.entity.ItemDisplay
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.mockbukkit.mockbukkit.world.WorldMock
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.FarmFrostSettings
import ru.ruscrafting.farms.config.FarmSpecialIncidentSettings
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmNightShiftController
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.WorksiteRuntimePort
import ru.ruscrafting.farms.paper.farm.FarmIncidentBedProvider
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import java.util.concurrent.CompletableFuture

class FarmFrostIncidentMockBukkitTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    lateinit var world: WorldMock

    beforeEach {
        paper = MockBukkitTestRuntime.open()
        world = paper.server.addSimpleWorld("farm")
        world.getChunkAt(0, 0).load()
    }

    afterEach { paper.close() }

    test("indexed mature crop becomes a campfire and clear restores its exact growth state") {
        val fixture = frostFixture(paper, world)

        fixture.controller.initialize(fixture.runtime) shouldBe true

        fixture.runtime.state.frost!!.campfires shouldHaveSize 1
        fixture.runtime.state.specialDamagedCrops shouldHaveSize 1
        fixture.crop.type shouldBe Material.CAMPFIRE
        fixture.controller.protects(fixture.crop.location) shouldBe true

        fixture.controller.clear(fixture.runtime, "test")

        fixture.crop.type shouldBe Material.WHEAT
        (fixture.crop.blockData as Ageable).age shouldBe (fixture.crop.blockData as Ageable).maximumAge
        fixture.runtime.state.specialDamagedCrops shouldHaveSize 0
        world.entities.filterIsInstance<ItemDisplay>() shouldBe emptyList()
    }

    test("immature indexed crops are never replaced by frost campfires") {
        val fixture = frostFixture(paper, world, mature = false)

        fixture.controller.initialize(fixture.runtime) shouldBe false

        fixture.crop.type shouldBe Material.WHEAT
        (fixture.crop.blockData as Ageable).age shouldBe (fixture.crop.blockData as Ageable).maximumAge - 1
        fixture.runtime.state.frost shouldBe null
        fixture.runtime.state.specialDamagedCrops shouldBe emptyList()
    }

    test("mature crops outside the durable bed index are ignored") {
        val fixture = frostFixture(paper, world, indexed = false)

        fixture.controller.initialize(fixture.runtime) shouldBe false

        fixture.crop.type shouldBe Material.WHEAT
        fixture.runtime.state.frost shouldBe null
    }

    test("frost does not start without an explicitly configured firewood point") {
        val fixture = frostFixture(paper, world, firewoodConfigured = false)

        fixture.controller.initialize(fixture.runtime) shouldBe false

        fixture.crop.type shouldBe Material.WHEAT
        fixture.runtime.state.frost shouldBe null
    }

    test("woodpile is upright and grounded then proximity carry fuels the campfire") {
        val fixture = frostFixture(paper, world, woodpileScale = 3f, woodpileYOffset = 0.375)
        val player = paper.addPlayer("Farmer")
        every { fixture.port.players(any()) } returns listOf(player)
        every { fixture.port.hasAccess(player, "arcfarms.farm") } returns true
        every { fixture.port.allowInteraction(any(), any()) } returns true

        fixture.controller.initialize(fixture.runtime) shouldBe true
        fixture.controller.ensure(fixture.runtime)

        val display = world.entities.filterIsInstance<ItemDisplay>().single { it.itemStack.type == Material.OAK_LOG }
        val marker = world.entities.filterIsInstance<ItemDisplay>().single { it.itemStack.type == Material.SOUL_LANTERN }
        world.entities.filterIsInstance<Interaction>() shouldHaveSize 1
        display.itemDisplayTransform shouldBe ItemDisplay.ItemDisplayTransform.GROUND
        display.location.y shouldBe 65.375
        display.location.pitch shouldBe 0f
        display.location.yaw shouldBe 37f
        display.transformation.scale shouldBe org.joml.Vector3f(3f, 3f, 3f)
        marker.isGlowing shouldBe true
        marker.glowColorOverride shouldBe org.bukkit.Color.fromRGB(0x8b, 0xd3, 0xff)
        marker.location.y shouldBe 67.6

        player.teleport(Location(world, 5.5, 65.0, 5.5))
        fixture.controller.onMove(player, fixture.runtime) shouldBe true
        player.inventory.contents.count(fixture.controller::isServiceItem) shouldBe 1
        val carried = fixture.logs.single()
        verify(exactly = 1) { carried.attachTo(player) }
        world.entities.filterIsInstance<ItemDisplay>().count { it.itemStack.type == Material.OAK_LOG } shouldBe 1
        val initial = fixture.poses.single()
        initial.translation.z.toDouble() shouldBe (-0.36 plusOrMinus 0.0001)
        initial.translation.y + player.height shouldBe (1.0 plusOrMinus 0.0001)

        player.teleport(Location(world, 3.5, 65.0, 3.5))
        fixture.controller.onMove(player, fixture.runtime) shouldBe false
        fixture.controller.updateVisuals(fixture.runtime, 1)
        fixture.poses shouldHaveSize 1
        player.teleport(Location(world, 3.5, 65.0, 3.5, 90f, -85f))
        fixture.controller.updateVisuals(fixture.runtime, 2)
        fixture.poses shouldHaveSize 2
        fixture.poses.last().translation.x.toDouble() shouldBe (0.36 plusOrMinus 0.0001)
        fixture.poses.last().translation.z.toDouble() shouldBe (0.0 plusOrMinus 0.0001)
        fixture.poses.last().translation.y shouldBe initial.translation.y
        verify(exactly = 0) { carried.teleport(any()) }
        verify(exactly = 1) { carried.attachTo(player) }

        player.teleport(Location(world, 1.5, 65.0, 1.5))
        fixture.controller.onMove(player, fixture.runtime) shouldBe true

        player.inventory.contents.count(fixture.controller::isServiceItem) shouldBe 0
        fixture.runtime.state.frost!!.campfires.single().fuelUntil shouldBe 31_000
        fixture.runtime.state.contributors[player.uniqueId] shouldBe 1
        fixture.crop.type shouldBe Material.CAMPFIRE
        verify(exactly = 1) { carried.remove() }
    }

    test("a Creative carrier can click twice then leave without losing an existing passenger") {
        val fixture = frostFixture(paper, world)
        val player = paper.addPlayer("WoodCarrier")
        player.gameMode = GameMode.CREATIVE
        every { fixture.port.hasAccess(player, "arcfarms.farm") } returns true
        every { fixture.port.allowInteraction(any(), any()) } returns true

        fixture.controller.initialize(fixture.runtime) shouldBe true
        fixture.controller.ensure(fixture.runtime)
        val interaction = world.entities.filterIsInstance<Interaction>().single()
        val woodpile = world.entities.filterIsInstance<ItemDisplay>().single { it.itemStack.type == Material.OAK_LOG }
        player.teleport(interaction.location.clone().add(4.0, 0.0, 0.0))

        val distantEvent = PlayerInteractEntityEvent(player, interaction, EquipmentSlot.HAND)
        fixture.controller.interact(distantEvent, listOf(fixture.runtime)) shouldBe true
        distantEvent.isCancelled shouldBe true
        player.inventory.contents.count(fixture.controller::isServiceItem) shouldBe 0

        player.teleport(woodpile.location)
        val passenger = world.spawn(player.location, ItemDisplay::class.java)
        player.addPassenger(passenger) shouldBe true

        val event = PlayerInteractEntityEvent(player, interaction, EquipmentSlot.HAND)
        fixture.controller.interact(event, listOf(fixture.runtime)) shouldBe true

        event.isCancelled shouldBe true
        player.inventory.contents.count(fixture.controller::isServiceItem) shouldBe 1
        val carried = fixture.logs.single()
        verify(exactly = 1) { carried.attachTo(player) }
        player.passengers shouldBe listOf(passenger)

        fixture.controller.interact(
            PlayerInteractEntityEvent(player, interaction, EquipmentSlot.HAND),
            listOf(fixture.runtime),
        ) shouldBe true
        player.inventory.contents.count(fixture.controller::isServiceItem) shouldBe 1
        fixture.logs shouldHaveSize 1
        fixture.controller.clearPlayer(player, "left_zone")
        fixture.controller.cleanup("shutdown")
        verify(exactly = 1) { carried.remove() }
        player.passengers shouldBe listOf(passenger)
        player.inventory.contents.count(fixture.controller::isServiceItem) shouldBe 0
    }

    test("moving the configured firewood point refreshes only the woodpile during active frost") {
        val fixture = frostFixture(paper, world)

        fixture.controller.initialize(fixture.runtime) shouldBe true
        fixture.controller.ensure(fixture.runtime)
        fixture.points.firewood = FarmPointPosition(world.name, 9.5, 65.0, 8.5, yaw = 90f)

        fixture.controller.refresh(fixture.runtime, "admin_point_saved")

        val woodpile = world.entities.filterIsInstance<ItemDisplay>().single { it.itemStack.type == Material.OAK_LOG }
        woodpile.location.x shouldBe 9.5
        woodpile.location.z shouldBe 8.5
        fixture.crop.type shouldBe Material.CAMPFIRE
        world.entities.filterIsInstance<ItemDisplay>().count { it.itemStack.type == Material.SOUL_LANTERN } shouldBe 1
    }

    test("frost ramps below damage, thaws at a fueled campfire and restores the player's prior state on exit") {
        val fixture = frostFixture(paper, world)
        val player = paper.addPlayer("IcyFarmer")
        player.gameMode = GameMode.SURVIVAL
        player.teleport(Location(world, 1.5, 65.0, 1.5))
        player.freezeTicks = 4
        every { fixture.port.players(any()) } returns listOf(player)
        every { fixture.port.hasAccess(player, any()) } returns true
        every { fixture.port.allowInteraction(any(), any()) } returns true
        val incident = fixture.controller
        val runtime = fixture.runtime
        incident.ensure(runtime)
        incident.updateVisuals(runtime, 4)
        player.freezeTicks shouldBe 10
        incident.updateVisuals(runtime, 5)
        player.freezeTicks shouldBe 10
        // Vanilla thaw must not reset the ramp between two visual updates.
        player.freezeTicks = 2
        incident.updateVisuals(runtime, 8)
        player.freezeTicks shouldBe 16
        repeat(30) { incident.updateVisuals(runtime, 12 + it * 4) }
        player.freezeTicks shouldBe (player.maxFreezeTicks * 0.8).toInt()
        player.isFrozen shouldBe false
        player.teleport(Location(world, 5.5, 65.0, 5.5))
        incident.onMove(player, runtime) shouldBe true
        player.teleport(Location(world, 1.5, 65.0, 1.5))
        incident.onMove(player, runtime) shouldBe true
        val marker = world.entities.filterIsInstance<ItemDisplay>().single { it.itemStack.type == Material.SOUL_LANTERN }
        marker.glowColorOverride shouldBe org.bukkit.Color.fromRGB(0xff, 0xb0, 0x44)
        val cold = player.freezeTicks
        incident.updateVisuals(runtime, 136)
        (player.freezeTicks in 5 until cold) shouldBe true
        repeat(10) { incident.updateVisuals(runtime, 140 + it * 4) }
        player.freezeTicks shouldBe 4

        player.teleport(Location(world, 1.5, 65.0, 3.76))
        player.gameMode = GameMode.CREATIVE
        incident.updateVisuals(runtime, 180)
        player.freezeTicks shouldBe 10
        incident.clearPlayer(player, "left_zone")
        player.freezeTicks shouldBe 4
        player.isFreezeTickingLocked shouldBe false
        incident.updateVisuals(runtime, 184)
        player.freezeTicks shouldBe 10
        incident.cleanup("shutdown")
        player.freezeTicks shouldBe 4
    }

    test("spectators and a locked freeze effect stay untouched") {
        val fixture = frostFixture(paper, world)
        val player = paper.addPlayer("ColdSpectator")
        player.teleport(Location(world, 4.0, 65.0, 2.0))
        every { fixture.port.players(any()) } returns listOf(player)
        every { fixture.port.hasAccess(player, any()) } returns true
        fixture.controller.ensure(fixture.runtime)
        player.gameMode = GameMode.SPECTATOR
        fixture.controller.updateVisuals(fixture.runtime, 4)
        player.freezeTicks shouldBe 0
        player.gameMode = GameMode.SURVIVAL
        player.freezeTicks = 24
        player.lockFreezeTicks(true)
        fixture.controller.updateVisuals(fixture.runtime, 8)
        fixture.controller.clear(fixture.runtime, "complete")
        player.freezeTicks shouldBe 24
        player.isFreezeTickingLocked shouldBe true
    }

    test("frost eases players into evening and applies client-side downfall") {
        val fixture = frostFixture(paper, world)
        val player = paper.addPlayer("ColdFarmer")
        world.time = 6_000L
        player.setPlayerTime(6_000L, false)
        every { fixture.port.players(any()) } returns listOf(player)

        fixture.controller.initialize(fixture.runtime) shouldBe true
        fixture.controller.ensure(fixture.runtime)
        fixture.night.updatePlayerTimes()

        player.playerTime shouldBe 6_050L
        player.playerWeather shouldBe WeatherType.DOWNFALL

        fixture.controller.clear(fixture.runtime, "test")
        player.playerWeather shouldBe null
    }
})

private data class FrostFixture(
    val runtime: FarmRuntime,
    val controller: FarmFrostIncident,
    val port: WorksiteRuntimePort,
    val crop: org.bukkit.block.Block,
    val points: MutableFirewoodPointProvider,
    val night: FarmNightShiftController,
    val logs: List<PacketItemDisplay>,
    val poses: List<Transformation>,
)

private class MutableFirewoodPointProvider(
    var firewood: FarmPointPosition,
    private val configured: Boolean,
) : FarmPointProvider {
    override fun resolve(runtime: FarmRuntime, kind: FarmPointKind) = firewood

    override fun configured(runtime: FarmRuntime, kind: FarmPointKind) =
        firewood.takeIf { configured && kind == FarmPointKind.FIREWOOD }
}

private fun frostFixture(
    paper: MockBukkitTestRuntime,
    world: WorldMock,
    woodpileScale: Float = 1f,
    woodpileYOffset: Double = 0.0,
    mature: Boolean = true,
    indexed: Boolean = true,
    firewoodConfigured: Boolean = true,
): FrostFixture {
    val soil = world.getBlockAt(1, 64, 1)
    soil.type = Material.FARMLAND
    val crop = soil.getRelative(org.bukkit.block.BlockFace.UP)
    crop.setBlockData(Material.WHEAT.createBlockData().also { data ->
        data as Ageable
        data.age = if (mature) data.maximumAge else data.maximumAge - 1
    })
    val frost = FarmFrostSettings(
        campfireMinCount = 1,
        campfireMaxCount = 1,
        bedsPerCampfire = 16,
        targetTemperature = 4,
        heatPerSecondPerFire = 2,
        coolingSecondsPerDegree = 10,
        fuelSeconds = 30,
        pickupRadius = 1.75,
        deliveryRadius = 2.25,
        fuelMaterial = "OAK_LOG",
        woodpileMaterial = "OAK_LOG",
        woodpileCustomModelData = 0,
        woodpileDisplayTransform = "GROUND",
        woodpileScale = woodpileScale,
        woodpileYOffset = woodpileYOffset,
        woodpileYawOffset = 0f,
        woodpileViewRange = 3f,
        carriedScale = 1.5f,
        carriedYOffset = 1.0,
        carriedForwardOffset = 0.36,
        carriedViewRange = 2f,
        campfireMarkerMaterial = "SOUL_LANTERN",
        campfireMarkerCustomModelData = 0,
        campfireMarkerScale = 0.8f,
        campfireMarkerYOffset = 2.6,
        campfireMarkerViewRange = 3f,
        campfireMarkerParticleHeight = 4.0,
        campfireMarkerParticleSpacing = 0.65,
        playerTime = 13_000L,
        timeTransitionSeconds = 12,
        downfall = true,
    )
    val special = mockk<FarmSpecialIncidentSettings>(relaxed = true) { every { this@mockk.frost } returns frost }
    val zone = mockk<FarmZoneSettings>(relaxed = true) {
        every { id } returns "communal_farm"
        every { permission } returns "arcfarms.farm"
        every { crops } returns setOf("WHEAT")
        every { specialIncidents } returns special
    }
    val runtime = FarmRuntime(
        zone,
        CuboidActivityRegion(world, "farm", CuboidBounds(0, 0, 0, 15, 128, 15)),
        emptyMap(),
        emptyList(),
        mockk(relaxed = true),
        FarmShiftState(
            phase = FarmPhase.INCIDENT,
            sequence = 7,
            placementSequence = 11,
            incidentCrop = "WHEAT",
            incidentType = FarmIncidentType.FROST,
            incidentRequired = 1,
        ),
    )
    val port = mockk<WorksiteRuntimePort>(relaxed = true) {
        every { persistAsync() } returns CompletableFuture.completedFuture(Unit)
    }
    val plugin = paper.createSimplePlugin("FrostIncidentTest")
    val locale = mockk<ArcFarmsLocale>(relaxed = true) {
        every { render(any(), any(), any()) } returns Component.text("Campfire log")
    }
    val points = MutableFirewoodPointProvider(
        FarmPointPosition(world.name, 5.5, 65.0, 5.5, yaw = 37f),
        firewoodConfigured,
    )
    val night = FarmNightShiftController(plugin)
    val logs = mutableListOf<PacketItemDisplay>()
    val poses = mutableListOf<Transformation>()
    val displays = mockk<PaperPacketDisplays>()
    every { displays.spawnItem(any(), any()) } answers {
        secondArg<ItemStack>().type shouldBe Material.OAK_LOG
        mockk<PacketItemDisplay>(relaxed = true) {
            every { isValid } returns true
            every { transformation = capture(poses) } returns Unit
        }.also(logs::add)
    }
    val controller = FarmFrostIncident(
        plugin = plugin,
        settings = { mockk<ArcFarmsConfig>(relaxed = true) },
        locale = locale,
        debug = ArcFarmsDebug({ false }) {},
        access = port,
        audience = port,
        state = port,
        ledger = FarmBlockLedger(plugin),
        beds = FarmIncidentBedProvider {
            if (indexed) setOf(FarmPlotPosition(world.name, 1, 64, 1)) else emptySet()
        },
        points = points,
        transitions = FarmTransitionSink { target, result, _ -> if (result.accepted) target.state = result.state },
        runtimes = { listOf(runtime) },
        clock = { 1_000L },
        night = night,
        // LivingEntityMock.getBodyYaw is unimplemented. Use the horizontal test pose only.
        carriedWood = FarmCarriedFirewood(displays, FarmCarrierHeading { it.location.yaw }),
    )
    return FrostFixture(runtime, controller, port, crop, points, night, logs, poses)
}
