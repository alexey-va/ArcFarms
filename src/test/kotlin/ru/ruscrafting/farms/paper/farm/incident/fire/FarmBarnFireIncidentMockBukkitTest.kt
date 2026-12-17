package ru.ruscrafting.farms.paper.farm.incident.fire

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.papermc.paper.event.entity.EntityLoadCrossbowEvent
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.entity.Player
import org.bukkit.inventory.MainHand
import org.bukkit.util.Vector
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import io.kotest.matchers.doubles.plusOrMinus
import org.bukkit.block.BlockFace
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.FarmBarnFireSettings
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.WorksiteRuntimePort
import ru.ruscrafting.farms.paper.fixtures.MockBukkitFarmBlockPassability
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink

class FarmBarnFireIncidentMockBukkitTest : FunSpec({
    test("the water jet starts below the crosshair, reaches the struck fire and stays inside its particle budget") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val start = Location(fixture.world, 16.0, 66.6, 8.0)
            val direction = Vector(0.0, 0.0, 1.0)
            val hit = Location(fixture.world, 17.0, 65.0, 12.0)
            val viewer = mockk<Player>(relaxed = true)
            every { viewer.world } returns fixture.world
            val samples = mutableListOf<Location>()
            var splashes = 0
            every { viewer.spawnParticle(Particle.SPLASH, any<Location>(), any(), any(), any(), any(), any<Double>()) } answers {
                splashes += thirdArg<Int>()
            }
            every {
                viewer.spawnParticle(Particle.DUST_COLOR_TRANSITION, any<Location>(), 1, 0.0, 0.0, 0.0, 0.0, any<Particle.DustTransition>())
            } answers { samples += secondArg<Location>().clone() }
            val config = fixture.zone.barnFire.copy(sprayRange = 32.0, particleStep = 0.2, waterSideStreams = 8)
            FarmFireHoseVisual.render(start, direction, MainHand.RIGHT, hit, config, listOf(viewer))
            (samples.first().x < start.x && samples.first().y < start.y) shouldBe true
            samples.zipWithNext().all { (a, b) -> b.z > a.z } shouldBe true
            samples.last().distance(hit.clone().add(0.0, 0.55, 0.0)) shouldBe (0.0 plusOrMinus 1e-8)
            (splashes in 1..144) shouldBe true
            samples.clear()
            splashes = 0
            FarmFireHoseVisual.render(start, direction, MainHand.LEFT, null, config, listOf(viewer))
            (samples.first().x > start.x) shouldBe true
            samples.last().z shouldBe (40.0 plusOrMinus 1e-8)
            samples.size shouldBe 36
            (splashes in 1..144) shouldBe true
            start shouldBe Location(fixture.world, 16.0, 66.6, 8.0)
            direction shouldBe Vector(0.0, 0.0, 1.0)
        }
    }

    test("smoke only rises from materialized active fire within its configured pulse limit") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val fire = fixture.barnFire()
            val runtime = fixture.runtime(FarmShiftState(
                phase = FarmPhase.INCIDENT, sequence = 4, placementSequence = 1, incidentType = FarmIncidentType.BARN_FIRE,
            ))
            runtime.settings = runtime.settings.copy(barnFire = runtime.settings.barnFire.copy(
                initialHotspotCount = 1, particleHotspotLimit = 1, flameParticleIntervalTicks = 1,
            ))
            val viewer = mockk<Player>(relaxed = true)
            every { viewer.location } returns fixture.barnPoint.location(fixture.world)
            every { fixture.port.players(any()) } returns listOf(viewer)
            val smoke = mutableListOf<Location>()
            every {
                viewer.spawnParticle(Particle.LARGE_SMOKE, any<Location>(), any(), any(), any(), any(), any<Double>())
            } answers { smoke += secondArg<Location>().clone() }
            fire.initialize(runtime) shouldBe true
            fire.ensure(runtime)
            fire.update(listOf(runtime), 1)
            val active = runtime.state.specialIncident!!.points.first().location(fixture.world)
            smoke.map { it.y - active.y }.map { kotlin.math.round(it * 100).toInt() } shouldBe listOf(95, 180)
            active.block.type = Material.AIR
            fire.update(listOf(runtime), 2)
            smoke.size shouldBe 2
            fire.cleanup("test")
        }
    }

    test("barn fire uses real protected fire blocks and the water cone extinguishes nearby hotspots") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val world = paper.server.addSimpleWorld("farm")
            world.getChunkAt(0, 0).load()
            for (x in 1..15) for (z in 1..15) world.getBlockAt(x, 64, z).type = Material.STONE
            for (x in 6..10) for (z in 6..10) if (x != 8) world.getBlockAt(x, 64, z).type = Material.OAK_PLANKS
            val anchor = FarmPointPosition(world.name, 8.5, 65.0, 8.5)
            val fire = FarmBarnFireSettings(
                hotspotCount = 3,
                initialHotspotCount = 3,
                spreadIntervalTicks = 20,
                spreadHotspotsPerPulse = 1,
                spawnPerTick = 3,
                placementRadius = 4,
                minSpacing = 1.0,
                verticalSearch = 2,
                sprayRange = 18.0,
                sprayHitRadius = 4.0,
                sprayCooldownTicks = 1,
                particleStep = 0.5,
                flameParticleIntervalTicks = 5,
                particleHotspotLimit = 3,
            )
            val zone = mockk<FarmZoneSettings> {
                every { id } returns "communal_farm"
                every { permission } returns "arcfarms.farm"
                every { barnFire } returns fire
            }
            val runtime = FarmRuntime(
                settings = zone,
                region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 0, 0, 31, 128, 31)),
                orders = emptyMap(),
                orderList = emptyList(),
                rules = mockk(relaxed = true),
                state = FarmShiftState(
                    phase = FarmPhase.INCIDENT,
                    sequence = 3,
                    placementSequence = 9,
                    orderId = "test_order",
                    incidentType = FarmIncidentType.BARN_FIRE,
                ),
            )
            val port = mockk<WorksiteRuntimePort>(relaxed = true) {
                every { hasAccess(any(), any()) } returns true
                every { allowInteraction(any(), any()) } returns true
            }
            val controller = FarmBarnFireIncident(
                settings = {
                    mockk<ArcFarmsConfig> {
                        every { particles } returns false
                        every { sounds } returns false
                    }
                },
                debug = ArcFarmsDebug({ false }) {},
                access = port,
                audience = port,
                state = port,
                points = FarmPointProvider { _, kind ->
                    kind shouldBe FarmPointKind.PEN
                    anchor
                },
                transitions = FarmTransitionSink { target, result, _ -> target.state = result.state },
                blockPassability = MockBukkitFarmBlockPassability,
            )

            controller.initialize(runtime) shouldBe true
            controller.ensure(runtime)
            world.entities.size shouldBe 0
            val hotspots = runtime.state.specialIncident!!.points.map { it.location(world) }
            hotspots.size shouldBe 3
            hotspots.map { it.blockX to it.blockZ }.distinct().size shouldBe 3
            hotspots.forEachIndexed { index, hotspot ->
                hotspots.drop(index + 1).all { it.distanceSquared(hotspot) >= 4.0 } shouldBe true
            }
            hotspots.forEach { hotspot ->
                hotspot.block.type shouldBe Material.FIRE
                hotspot.block.getRelative(BlockFace.DOWN).type shouldBe Material.OAK_PLANKS
                controller.protects(hotspot) shouldBe true
            }

            val player = paper.addPlayer("Firefighter")
            player.inventory.setItemInMainHand(ItemStack(Material.SPYGLASS))
            player.teleport(Location(world, 8.5, 65.0, 2.5))
            val aimed = player.location.clone().setDirection(
                anchor.location(world).toVector().subtract(player.eyeLocation.toVector()).normalize(),
            )
            player.teleport(aimed)
            val event = PlayerInteractEvent(
                player,
                Action.RIGHT_CLICK_AIR,
                player.inventory.itemInMainHand,
                null,
                BlockFace.SELF,
                EquipmentSlot.HAND,
            )

            controller.spray(event, runtime) shouldBe true
            event.isCancelled shouldBe true
            runtime.state.phase shouldBe FarmPhase.HARVESTING
            hotspots.forEach { hotspot ->
                hotspot.block.type shouldBe Material.AIR
                controller.protects(hotspot) shouldBe false
            }
        } finally {
            paper.close()
        }
    }

    test("loading the modeled crossbow is intercepted and fires the water jet at range") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val world = paper.server.addSimpleWorld("farm")
            for (chunkX in -2..1) for (chunkZ in -2..1) world.getChunkAt(chunkX, chunkZ).load()
            for (x in -32..31) for (z in -32..31) world.getBlockAt(x, 64, z).type = Material.STONE
            val anchor = FarmPointPosition(world.name, 8.5, 65.0, 8.5)
            val fire = FarmBarnFireSettings(
                hotspotCount = 1,
                initialHotspotCount = 1,
                spreadIntervalTicks = 20,
                spreadHotspotsPerPulse = 1,
                spawnPerTick = 1,
                placementRadius = 1,
                minSpacing = 1.0,
                verticalSearch = 2,
                sprayRange = 32.0,
                sprayHitRadius = 3.2,
                sprayCooldownTicks = 1,
                particleStep = 0.5,
                flameParticleIntervalTicks = 5,
                particleHotspotLimit = 1,
            )
            val zone = mockk<FarmZoneSettings> {
                every { id } returns "communal_farm"
                every { permission } returns "arcfarms.farm"
                every { barnFire } returns fire
            }
            val runtime = FarmRuntime(
                settings = zone,
                region = CuboidActivityRegion(world, "farm", CuboidBounds(-64, 0, -64, 64, 128, 64)),
                orders = emptyMap(),
                orderList = emptyList(),
                rules = mockk(relaxed = true),
                state = FarmShiftState(
                    phase = FarmPhase.INCIDENT,
                    sequence = 3,
                    placementSequence = 9,
                    orderId = "test_order",
                    incidentType = FarmIncidentType.BARN_FIRE,
                ),
            )
            val port = mockk<WorksiteRuntimePort>(relaxed = true) {
                every { hasAccess(any(), any()) } returns true
                every { allowInteraction(any(), any()) } returns true
            }
            val controller = FarmBarnFireIncident(
                settings = {
                    mockk<ArcFarmsConfig> {
                        every { particles } returns false
                        every { sounds } returns false
                    }
                },
                debug = ArcFarmsDebug({ false }) {},
                access = port,
                audience = port,
                state = port,
                points = FarmPointProvider { _, kind ->
                    kind shouldBe FarmPointKind.PEN
                    anchor
                },
                transitions = FarmTransitionSink { target, result, _ -> target.state = result.state },
                blockPassability = MockBukkitFarmBlockPassability,
            )
            controller.initialize(runtime) shouldBe true
            controller.ensure(runtime)
            val hotspot = runtime.state.specialIncident!!.points.single().location(world)

            val player = paper.addPlayer("Firefighter")
            val crossbow = ItemStack(Material.CROSSBOW)
            player.inventory.setItemInMainHand(crossbow)
            val origin = hotspot.clone().subtract(0.0, 0.0, 25.0)
            player.teleport(origin.setDirection(hotspot.toVector().subtract(origin.toVector()).normalize()))
            val event = EntityLoadCrossbowEvent(player, crossbow, EquipmentSlot.HAND)

            controller.spray(event, runtime) shouldBe true
            event.isCancelled shouldBe true
            event.shouldConsumeItem() shouldBe false
            runtime.state.phase shouldBe FarmPhase.HARVESTING
            hotspot.block.type shouldBe Material.AIR
        } finally {
            paper.close()
        }
    }


    test("barn fire grows gradually and never exceeds its configured hotspot cap") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val world = paper.server.addSimpleWorld("farm")
            world.getChunkAt(0, 0).load()
            for (x in 1..15) for (z in 1..15) world.getBlockAt(x, 64, z).type = Material.STONE
            val anchor = FarmPointPosition(world.name, 8.5, 65.0, 8.5)
            val fire = FarmBarnFireSettings(
                hotspotCount = 3,
                initialHotspotCount = 1,
                spreadIntervalTicks = 20,
                spreadHotspotsPerPulse = 1,
                spawnPerTick = 3,
                placementRadius = 2,
                minSpacing = 1.0,
                verticalSearch = 2,
                sprayRange = 18.0,
                sprayHitRadius = 4.0,
                sprayCooldownTicks = 1,
                particleStep = 0.5,
                flameParticleIntervalTicks = 5,
                particleHotspotLimit = 3,
            )
            val zone = mockk<FarmZoneSettings> {
                every { id } returns "communal_farm"
                every { permission } returns "arcfarms.farm"
                every { barnFire } returns fire
            }
            val runtime = FarmRuntime(
                settings = zone,
                region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 0, 0, 31, 128, 31)),
                orders = emptyMap(),
                orderList = emptyList(),
                rules = mockk(relaxed = true),
                state = FarmShiftState(
                    phase = FarmPhase.INCIDENT,
                    sequence = 4,
                    placementSequence = 10,
                    orderId = "test_order",
                    incidentType = FarmIncidentType.BARN_FIRE,
                ),
            )
            val port = mockk<WorksiteRuntimePort>(relaxed = true)
            val controller = FarmBarnFireIncident(
                settings = {
                    mockk<ArcFarmsConfig> {
                        every { particles } returns false
                        every { sounds } returns false
                    }
                },
                debug = ArcFarmsDebug({ false }) {},
                access = port,
                audience = port,
                state = port,
                points = FarmPointProvider { _, _ -> anchor },
                transitions = FarmTransitionSink { target, result, _ -> target.state = result.state },
                blockPassability = MockBukkitFarmBlockPassability,
            )

            controller.initialize(runtime) shouldBe true
            controller.ensure(runtime)
            val hotspots = runtime.state.specialIncident!!.points.map { it.location(world) }
            hotspots.drop(1).forEachIndexed { index, hotspot ->
                hotspots.take(index + 1).any { previous ->
                    kotlin.math.abs(previous.x - hotspot.x) <= 1.0 &&
                        kotlin.math.abs(previous.z - hotspot.z) <= 1.0
                } shouldBe true
            }
            hotspots.count { it.block.type == Material.FIRE } shouldBe 1

            controller.update(listOf(runtime), 0L)
            controller.update(listOf(runtime), 19L)
            hotspots.count { it.block.type == Material.FIRE } shouldBe 1
            controller.update(listOf(runtime), 20L)
            hotspots.count { it.block.type == Material.FIRE } shouldBe 2
            controller.update(listOf(runtime), 40L)
            hotspots.count { it.block.type == Material.FIRE } shouldBe 3
            controller.update(listOf(runtime), 60L)
            hotspots.count { it.block.type == Material.FIRE } shouldBe 3
            runtime.state.specialIncident!!.active.size shouldBe 3
        } finally {
            paper.close()
        }
    }
    test("fire alternates between wooden and hay fronts without filling the stone road") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val world = paper.server.addSimpleWorld("farm")
            world.getChunkAt(0, 0).load()
            for (x in 1..15) for (z in 1..15) world.getBlockAt(x, 64, z).type = Material.STONE
            for (x in 3..5) for (z in 6..8) world.getBlockAt(x, 64, z).type = Material.OAK_PLANKS
            for (x in 11..13) for (z in 6..8) world.getBlockAt(x, 66, z).type = Material.HAY_BLOCK
            val config = FarmBarnFireSettings(
                hotspotCount = 8, initialHotspotCount = 2, spreadIntervalTicks = 20,
                spreadHotspotsPerPulse = 1, spawnPerTick = 8, placementRadius = 7,
                minSpacing = 1.0, verticalSearch = 4, sprayRange = 18.0, sprayHitRadius = 3.0,
                sprayCooldownTicks = 1, particleStep = 0.5, flameParticleIntervalTicks = 5,
                particleHotspotLimit = 8,
            )
            val zone = mockk<FarmZoneSettings> {
                every { id } returns "communal_farm"
                every { barnFire } returns config
            }
            val runtime = FarmRuntime(
                settings = zone,
                region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 0, 0, 31, 128, 31)),
                orders = emptyMap(), orderList = emptyList(), rules = mockk(relaxed = true),
                state = FarmShiftState(phase = FarmPhase.INCIDENT, sequence = 3, placementSequence = 9,
                    orderId = "test_order", incidentType = FarmIncidentType.BARN_FIRE),
            )
            val port = mockk<WorksiteRuntimePort>(relaxed = true)
            val controller = FarmBarnFireIncident(
                settings = { mockk<ArcFarmsConfig> { every { particles } returns false } },
                debug = ArcFarmsDebug({ false }) {}, access = port, audience = port, state = port,
                points = FarmPointProvider { _, _ -> FarmPointPosition(world.name, 8.5, 65.0, 7.5) },
                transitions = FarmTransitionSink { target, result, _ -> target.state = result.state },
                blockPassability = MockBukkitFarmBlockPassability,
            )
            controller.initialize(runtime) shouldBe true
            val planned = runtime.state.specialIncident!!.points
            planned.size shouldBe 8
            planned.forEach { point ->
                (point.location(world).block.getRelative(BlockFace.DOWN).type in setOf(Material.OAK_PLANKS, Material.HAY_BLOCK)) shouldBe true
            }
            planned.chunked(2).forEach { pair -> pair.map { it.x < 8 }.toSet() shouldBe setOf(true, false) }
            controller.update(listOf(runtime), 0)
            controller.update(listOf(runtime), 20)
            controller.update(listOf(runtime), 40)
            val active = runtime.state.specialIncident!!.active.map { runtime.state.specialIncident!!.points[it] }
            active.count { it.x < 8 } shouldBe 2
            active.count { it.x > 8 } shouldBe 2
            for (x in 6..10) for (z in 1..15) (world.getBlockAt(x, 65, z).type == Material.FIRE) shouldBe false
        } finally {
            paper.close()
        }
    }

})

private fun FarmPointPosition.location(world: org.bukkit.World): Location = Location(world, x, y, z, yaw, pitch)
