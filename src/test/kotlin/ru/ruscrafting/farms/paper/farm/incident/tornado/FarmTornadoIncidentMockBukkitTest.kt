package ru.ruscrafting.farms.paper.farm.incident.tornado

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.clearMocks
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.display.PacketBlockDisplay
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.entity.Player
import org.bukkit.block.data.BlockData
import kotlin.math.hypot
import kotlin.math.round
import org.bukkit.WeatherType
import ru.ruscrafting.farms.config.FarmTornadoSettings
import ru.ruscrafting.farms.domain.FarmTornadoState
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.farm.FarmIncidentBedProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.FarmBlockLedger

class FarmTornadoIncidentMockBukkitTest : FunSpec({
    test("the approaching wind gets louder in the storm direction and adds a gust before the pull") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val controller = FarmTornadoIncident(
                fixture.plugin, { fixture.settings }, fixture.port, fixture.port, fixture.port,
                FarmIncidentBedProvider { emptySet() },
                FarmTransitionSink { _, _, _ -> },
                FarmBlockLedger(fixture.plugin), fixture.night, fixture.displays, mockk(relaxed = true),
            )
            val listener = mockk<Player>(relaxUnitFun = true) {
                every { eyeLocation } answers { Location(fixture.world, 4.5, 66.62, 8.5) }
            }
            val volumes = mutableListOf<Float>()
            every {
                listener.playSound(any<Location>(), Sound.ENTITY_BREEZE_WHIRL,
                    SoundCategory.WEATHER, capture(volumes), any<Float>())
            } returns Unit
            fun wind(distance: Double, tick: Int) =
                controller.wind(listener, Location(fixture.world, 4.5 + distance, 65.0, 8.5), tick)
            wind(48.0, 1)
            wind(30.0, 20)
            wind(30.0, 30)
            wind(6.0, 40)
            wind(6.0, 50)
            volumes.size shouldBe 2
            (volumes.last() > volumes.first()) shouldBe true
            verify(exactly = 1) {
                listener.playSound(match<Location> { it.x > 4.5 && it.z == 8.5 },
                    Sound.ENTITY_BREEZE_SLIDE, SoundCategory.WEATHER, any<Float>(), any<Float>())
            }
            controller.cleanup()
        }
    }

    test("warning is harmless, debris stays bounded, empty farm pauses and resumed survival finishes with cleanup") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val displays = mockk<PaperPacketDisplays>(relaxed = true)
            every { displays.spawnBlock(any(), any()) } answers {
                mockk<PacketBlockDisplay>(relaxed = true) { every { isValid } returns true }
            }
            val runtime = fixture.runtime(FarmShiftState(
                phase = FarmPhase.HARVESTING, tornado = FarmTornadoState(),
                sequence = 7, placementSequence = 2, orderId = "bakery_supply",
            ))
            runtime.settings = runtime.settings.copy(specialIncidents = runtime.settings.specialIncidents.copy(
                tornado = FarmTornadoSettings(warningSeconds = 3, durationSeconds = 10, debrisCount = 8),
            ))
            val plot = FarmPlotPosition(fixture.world.name, 24, 64, 24)
            fixture.world.getBlockAt(24, 64, 24).type = Material.FARMLAND
            val controller = FarmTornadoIncident(
                fixture.plugin, { fixture.settings }, fixture.port, fixture.port, fixture.port,
                FarmIncidentBedProvider { setOf(plot) },
                FarmTransitionSink { target, result, _ -> target.state = result.state },
                FarmBlockLedger(fixture.plugin), fixture.night,
                displays = displays,
                viewerParticles = io.mockk.mockk(relaxed = true),
            )
            controller.initialize(runtime) shouldBe true
            val player = fixture.paper.addPlayer("StormRunner")
            player.gameMode = GameMode.SURVIVAL
            player.teleport(Location(fixture.world, 24.5, 65.0, 24.5))
            val initialHealth = player.health
            repeat(60) { controller.update(runtime) }
            player.health shouldBe initialHealth
            runtime.state.tornado!!.elapsedSeconds shouldBe 0
            player.playerTime shouldBe 13_000L
            player.playerWeather shouldBe WeatherType.DOWNFALL
            verify(exactly = 8) { displays.spawnBlock(any(), any()) }
            fixture.world.entities.count(controller::owns) shouldBe 0
            controller.update(runtime)
            (player.health < initialHealth) shouldBe true
            player.velocity.y shouldBe 1.1
            (player.velocity.lengthSquared() > 0.0) shouldBe true
            val elevated = fixture.paper.addPlayer("ElevatedStormRunner")
            elevated.gameMode = GameMode.SURVIVAL
            elevated.teleport(Location(fixture.world, 24.5, 75.0, 24.5))
            controller.update(runtime)
            elevated.velocity.y shouldBe 0.65
            (elevated.velocity.clone().setY(0).length() > 1.0) shouldBe true
            player.teleport(Location(fixture.world, 50.5, 65.0, 50.5))
            repeat(39) { controller.update(runtime) }
            runtime.state.tornado!!.elapsedSeconds shouldBe 2
            every { fixture.port.players(any()) } returns emptyList()
            repeat(100) { controller.update(runtime) }
            runtime.state.tornado!!.elapsedSeconds shouldBe 2
            fixture.world.entities.count(controller::owns) shouldBe 0
            player.playerWeather shouldBe null
            repeat(60) { fixture.night.updatePlayerTimes() }
            player.playerTime shouldBe fixture.world.time

            every { fixture.port.players(any()) } returns listOf(player)
            val saved = runtime.state.copy()
            controller.cleanup()
            runtime.state = saved
            repeat(60 + 8 * 20) { controller.update(runtime) }
            runtime.state.phase shouldBe FarmPhase.HARVESTING
            runtime.state.tornado shouldBe null
            runtime.state.contributors shouldBe emptyMap()
            controller.update(runtime)
            fixture.world.entities.count(controller::owns) shouldBe 0
            fixture.world.getBlockAt(24, 64, 24).type shouldBe Material.FARMLAND
            controller.cleanup()
            controller.cleanup()
        }
    }

    test("roofed beds reject placement while creative participates and spectator or admin editing pauses") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val displays = mockk<PaperPacketDisplays>(relaxed = true)
            every { displays.spawnBlock(any(), any()) } answers {
                mockk<PacketBlockDisplay>(relaxed = true) { every { isValid } returns true }
            }
            val runtime = fixture.runtime(FarmShiftState(
                phase = FarmPhase.HARVESTING, tornado = FarmTornadoState(),
                sequence = 8, placementSequence = 3,
            ))
            val plot = FarmPlotPosition(fixture.world.name, 24, 64, 24)
            fixture.world.getBlockAt(24, 64, 24).type = Material.FARMLAND
            fixture.world.getBlockAt(24, 70, 24).type = Material.STONE
            val controller = FarmTornadoIncident(
                fixture.plugin, { fixture.settings }, fixture.port, fixture.port, fixture.port,
                FarmIncidentBedProvider { setOf(plot) },
                FarmTransitionSink { target, result, _ -> target.state = result.state },
                FarmBlockLedger(fixture.plugin), fixture.night,
                displays = displays,
                viewerParticles = io.mockk.mockk(relaxed = true),
            )
            controller.initialize(runtime) shouldBe false
            fixture.world.getBlockAt(24, 70, 24).type = Material.AIR
            controller.initialize(runtime) shouldBe true
            val player = fixture.paper.addPlayer("Observer")
            player.gameMode = GameMode.CREATIVE
            player.teleport(Location(fixture.world, 24.5, 65.0, 24.5))
            repeat(200) { controller.update(runtime) }
            (runtime.state.tornado!!.elapsedSeconds > 0) shouldBe true
            player.velocity.y shouldBe 1.1
            player.health shouldBe 20.0
            val creativeProgress = runtime.state.tornado!!.elapsedSeconds
            player.gameMode = GameMode.SPECTATOR
            repeat(200) { controller.update(runtime) }
            runtime.state.tornado!!.elapsedSeconds shouldBe creativeProgress
            // A persisted incident that was interrupted before planning heals on the next visual tick.
            runtime.state = runtime.state.copy(tornado = runtime.state.tornado!!.copy(points = emptyList()))
            player.gameMode = GameMode.SURVIVAL
            repeat(6) { controller.update(runtime) }
            verify(atLeast = 1) { displays.spawnBlock(any(), any()) }
            every { fixture.port.isAdminEditing(player) } returns true
            controller.update(runtime)
            fixture.world.entities.count(controller::owns) shouldBe 0
            controller.cleanup()
            clearMocks(displays, answers = false)
            val scene = FarmTornadoScene(fixture.plugin,
                displays = displays,
                viewerParticles = io.mockk.mockk(relaxed = true),
            )
            val center = Location(fixture.world, 24.5, 65.0, 24.5)
            runtime.settings = runtime.settings.copy(specialIncidents = runtime.settings.specialIncidents.copy(
                tornado = FarmTornadoSettings(debrisCount = 8),
            ))
            scene.render(runtime, center, 3, 1.0, listOf(player), false)
            verify(exactly = 8) { displays.spawnBlock(any(), any()) }
            fixture.world.entities.count(scene::owns) shouldBe 0
            scene.render(runtime, center, 6, 1.0, emptyList(), false)
            fixture.world.entities.count(scene::owns) shouldBe 0
            scene.cleanup()
        }
    }

    test("funnel stays visible without particles, marks both active radii during fade, reuses parts and destroys every handle") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val runtime = fixture.runtime(FarmShiftState(phase = FarmPhase.HARVESTING, tornado = FarmTornadoState()))
            val center = Location(fixture.world, 24.5, 65.0, 24.5)
            val viewer = mockk<Player>(relaxed = true)
            every { viewer.world } returns fixture.world
            every { viewer.location } returns center
            val rings = mutableListOf<Pair<Int, Int>>()
            every { viewer.spawnParticle(Particle.DUST, any<Location>(), 1, 0.0, 0.0, 0.0, 0.0, any<Particle.DustOptions>()) } answers {
                val point = secondArg<Location>()
                val radius = hypot(point.x - center.x, point.z - center.z)
                rings += round(radius * 10).toInt() to lastArg<Particle.DustOptions>().color.asRGB()
            }
            val handles = mutableListOf<PacketBlockDisplay>()
            val materials = mutableListOf<Material>()
            val displays = fixture.displays
            every { displays.spawnBlock(any(), any()) } answers {
                val at = firstArg<Location>().clone()
                materials += secondArg<BlockData>().material
                mockk<PacketBlockDisplay>(relaxed = true) {
                    every { isValid } returns true
                    every { location } returns at
                }.also(handles::add)
            }
            val scene = FarmTornadoScene(fixture.plugin, displays, mockk(relaxed = true))
            scene.render(runtime, center, 120, 1.0, listOf(viewer), false)
            handles.size shouldBe runtime.settings.specialIncidents.tornado.debrisCount
            materials.contains(Material.GRAY_STAINED_GLASS) shouldBe true
            materials.contains(Material.HAY_BLOCK) shouldBe true
            rings.size shouldBe 0
            scene.render(runtime, center, 123, 1.0, listOf(viewer), true)
            scene.render(runtime, center, 126, 0.25, listOf(viewer), true)
            handles.size shouldBe runtime.settings.specialIncidents.tornado.debrisCount
            rings.count { it == (50 to 0xffc353) } shouldBe 64
            rings.count { it == (28 to 0xff5b30) } shouldBe 40
            scene.render(runtime, center, 129, 1.0, emptyList(), true)
            scene.cleanup()
            handles.forEach { handle -> verify(exactly = 1) { handle.remove() } }
        }
    }

    test("persisted tornado anchors survive while their chunks are unloaded") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val displays = mockk<PaperPacketDisplays>(relaxed = true)
            every { displays.spawnBlock(any(), any()) } answers {
                mockk<PacketBlockDisplay>(relaxed = true) { every { isValid } returns true }
            }
            val point = ru.ruscrafting.farms.domain.FarmPointPosition(fixture.world.name, 40.5, 65.0, 40.5)
            val runtime = fixture.runtime(FarmShiftState(
                phase = FarmPhase.HARVESTING,
                tornado = FarmTornadoState(points = listOf(point), durationSeconds = 10),
                sequence = 9,
            ))
            val controller = FarmTornadoIncident(
                fixture.plugin, { fixture.settings }, fixture.port, fixture.port, fixture.port,
                FarmIncidentBedProvider { emptySet() },
                FarmTransitionSink { target, result, _ -> target.state = result.state },
                FarmBlockLedger(fixture.plugin), fixture.night,
                displays = displays,
                viewerParticles = io.mockk.mockk(relaxed = true),
            )
            val player = fixture.paper.addPlayer("StormWitness")
            player.teleport(Location(fixture.world, 2.5, 65.0, 2.5))
            fixture.world.getChunkAt(point.x.toInt() shr 4, point.z.toInt() shr 4).unload()

            controller.update(runtime)

            runtime.state.tornado?.points shouldBe listOf(point)
        }
    }
})
