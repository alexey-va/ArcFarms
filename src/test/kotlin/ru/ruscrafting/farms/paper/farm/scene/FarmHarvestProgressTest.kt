package ru.ruscrafting.farms.paper.farm.scene

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Display
import ru.arc.paper.display.PacketTextDisplay
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.domain.FarmLocationOverrides
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.point.FarmPointService
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.mockFarmPacketTextDisplay
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario
import ru.ruscrafting.farms.paper.platform.PaperFarmTextDisplayRenderer
import ru.ruscrafting.farms.persistence.FarmLocationRepository

class FarmHarvestProgressTest : FunSpec({
    test("the private meter uses the central arrival square above the cart, without loading a chunk") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val world = fixture.world
            val bounds = CuboidBounds(109, -64, 363, 298, 139, 575)
            val runtime = fixture.runtime(FarmShiftState(phase = FarmPhase.HARVESTING, orderId = "bakery_supply"), bounds)
            val travel = FarmPointPosition(world.name, 201.69, 49.0, 454.51)
            val repository = mockk<FarmLocationRepository> {
                every { load() } returns FarmLocationOverrides(zones = mapOf(fixture.zone.id to mapOf(
                    FarmPointKind.TRAVEL to travel,
                    FarmPointKind.PEN to FarmPointPosition(world.name, 172.0, 46.94, 516.85),
                    FarmPointKind.CART to FarmPointPosition(world.name, 203.6, 49.0, 456.58),
                )))
            }
            val points = FarmPointService({ fixture.settings }, repository).apply { load() }
            val captions = mutableListOf<PacketTextDisplay>()
            every { fixture.displays.spawnText(any(), any()) } answers {
                mockFarmPacketTextDisplay(firstArg()).also(captions::add)
            }
            val meter = FarmHarvestProgress(fixture.displays, PaperFarmTextDisplayRenderer, fixture.locale,
                FarmPointProvider(points::resolveBase))
            world.getChunkAt(12, 29).load()
            // The centre of the sp11 WorldGuard box is inside a building.
            for (y in 49..53) world.getBlockAt(204, y, 469).type = Material.TERRACOTTA
            val player = fixture.paper.addPlayer("Harvester")
            player.teleport(Location(world, 205.5, 49.0, 466.5))
            val distant = fixture.paper.addPlayer("Distant")
            distant.teleport(Location(world, 250.5, 49.0, 469.5))
            val players = listOf(player, distant)
            meter.update(runtime, players)
            captions.size shouldBe 0
            world.isChunkLoaded(12, 28) shouldBe false
            world.getChunkAt(12, 28).load()
            for (y in 49..55) world.getBlockAt(201, y, 454).type = Material.AIR
            repeat(2) { meter.update(runtime, players) }
            val caption = captions.single()
            caption.location shouldBe Location(world, travel.x, 54.75, travel.z)
            verify(exactly = 1) {
                caption.isVisibleByDefault = false
                caption.showTo(player)
                caption.brightness = Display.Brightness(15, 15)
                caption.transformation = match { it.scale.x == 1.5f }
            }
            verify(exactly = 0) { caption.showTo(distant) }

            runtime.state = runtime.state.copy(phase = FarmPhase.DELIVERY,
                progress = runtime.orders.getValue("bakery_supply").required)
            meter.update(runtime, players)
            captions.size shouldBe 1
            verify(exactly = 1) {
                caption.text(match { PlainTextComponentSerializer.plainText().serialize(it).contains("100%") })
            }
            runtime.region = fixture.runtime(runtime.state).region
            runtime.settings = runtime.settings.copy(delivery = runtime.settings.delivery.copy(y = 65.0))
            player.teleport(Location(world, 25.5, 65.0, 32.5))
            meter.update(runtime, players)
            verify(exactly = 1) { caption.teleport(Location(world, 32.0, 70.75, 32.0)) }
            world.getBlockAt(32, 71, 32).type = Material.STONE
            meter.update(runtime, players)
            verify(exactly = 1) { caption.remove() }
            meter.update(runtime, listOf(distant))
            meter.cleanup()
            verify(exactly = 1) { caption.remove() }
        } }
    }
})
