package ru.ruscrafting.farms.paper.farm.incident

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.block.data.Ageable
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.ruscrafting.farms.domain.FARM_CHANNEL_ROUTE_NAME
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.farm.field.FarmFieldMaintenance
import ru.ruscrafting.farms.paper.farm.field.channelSoil
import ru.ruscrafting.farms.paper.farm.recovery.FarmIncidentRecoveryController
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmChannelRecoveryTest : FunSpec({
    test("a restart between saving the route and the damage list recovers buried crops from the owning chunk") {
        channelScenario { fixture, beds, initial ->
            val runtime = fixture.runtime(initial)
            val player = fixture.paper.addPlayer("Digger")
            val source = initial.specialIncident!!.points.first()
            val original = beds.map { fixture.soil(it).getRelative(BlockFace.UP).blockData.asString }
            val controller = fixture.channels(runtime, beds, source)
            controller.ensure(runtime)
            val plug = fixture.soil(beds[1])
            plug.type shouldBe Material.DIRT
            controller.clearZone(runtime, "reload")
            runtime.state = runtime.state.copy(specialDamagedCrops = runtime.state.specialDamagedCrops.filterNot { it.position == beds[1] })
            val resumed = fixture.persistAndReload(runtime)
            val restored = fixture.channels(resumed, beds, source)
            restored.ensure(resumed)
            restored.ensure(resumed)
            resumed.state.specialDamagedCrops.count { it.position == beds[1] && it.crop == "WHEAT" } shouldBe 1
            val ledger = FarmBlockLedger(fixture.plugin)
            ledger.record(plug)?.activeCropData shouldBe original[1]
            beds.drop(1).forEach {
                val soil = fixture.soil(it)
                restored.handleChannelBreak(resumed, player, soil) shouldBe true
                soil.type shouldBe Material.AIR
            }
            resumed.state.incidentProgress shouldBe resumed.state.incidentRequired
            val pending = fixture.persistAndReload(resumed)
            pending.state.specialIncident shouldBe resumed.state.specialIncident
            restored.clearZone(resumed, "reload")
            val flowing = fixture.channels(pending, beds, source)
            flowing.ensure(pending)
            repeat(2) { fixture.runDelayedTasks() }
            pending.state.phase shouldBe FarmPhase.HARVESTING
            flowing.clearZone(pending, "complete")
            val recovery = FarmIncidentRecoveryController(ledger, fixture.port, fixture.port)
            recovery.restore(pending) shouldBe beds.size
            pending.state.specialDamagedCrops shouldBe emptyList()
            beds.forEachIndexed { index, bed ->
                val soil = fixture.soil(bed)
                soil.type shouldBe Material.FARMLAND
                soil.getRelative(BlockFace.UP).blockData.asString shouldBe original[index]
                ledger.record(soil) shouldBe null
            }
        }
    }

    test("legacy gates skip an empty field and select nearby planted beds before migration") {
        channelScenario { fixture, beds, initial ->
            fixture.soil(beds[1]).getRelative(BlockFace.UP).type = Material.AIR
            val legacy = initial.specialIncident!!.let { it.copy(routeName = "drainage-v2", points = it.points.take(3)) }
            val runtime = fixture.runtime(initial.copy(specialIncident = legacy, incidentRequired = 3))
            val controller = fixture.channels(runtime, beds, legacy.points.first())
            controller.ensure(runtime)
            val migrated = requireNotNull(runtime.state.specialIncident)
            migrated.routeName shouldBe FARM_CHANNEL_ROUTE_NAME
            migrated.points.map { it.channelSoil() }.toSet() shouldBe beds.toSet() - beds[1]
            runtime.state.specialDamagedCrops.size shouldBe 3
            fixture.soil(beds[1]).type shouldBe Material.FARMLAND
            fixture.soil(beds.last()).type shouldBe Material.DIRT
        }
    }

    test("empty cells with missing or foreign crop history never become owned plugs") {
        channelScenario { fixture, beds, initial ->
            val ledger = FarmBlockLedger(fixture.plugin)
            val foreign = fixture.soil(beds[1])
            val foreignRecord = ledger.captureActiveCrop(foreign, "other")
            for (bed in beds.drop(1)) {
                val soil = fixture.soil(bed)
                soil.getRelative(BlockFace.UP).type = Material.AIR
                soil.type = Material.DIRT
            }
            val empty = fixture.soil(beds.last())
            ledger.captureActiveCrop(empty, fixture.zone.id)
            val runtime = fixture.runtime(initial)
            fixture.channels(runtime, beds, initial.specialIncident!!.points.first()).ensure(runtime)
            runtime.state.specialDamagedCrops.map { it.position } shouldBe beds.take(1)
            ledger.record(foreign) shouldBe foreignRecord
            ledger.record(empty)?.activeCropData shouldBe null
            beds.drop(1).forEach { fixture.soil(it).type shouldBe Material.DIRT }
        }
    }

    test("a pending wave and field maintenance leave cells alone when their damage journal disappears") {
        channelScenario { fixture, beds, initial ->
            val runtime = fixture.runtime(initial)
            val player = fixture.paper.addPlayer("Digger")
            val controller = fixture.channels(runtime, beds, initial.specialIncident!!.points.first())
            controller.ensure(runtime)
            val dug = fixture.soil(beds[1])
            controller.handleChannelBreak(runtime, player, dug) shouldBe true
            runtime.state = runtime.state.copy(specialDamagedCrops = emptyList())
            val source = fixture.soil(beds.first())
            source.type = Material.AIR
            fixture.runDelayedTasks().size shouldBe 1
            runtime.state.specialIncident?.active shouldBe setOf(0)
            val ledger = FarmBlockLedger(fixture.plugin)
            val registry = FarmBlockRegistry(fixture.plugin, ledger)
            registry.addBeds(runtime.settings.id, beds)
            FarmFieldMaintenance(ledger, registry, fixture.port, fixture.port, fixture.port).maintain(runtime, false, emptySet())
            dug.type shouldBe Material.AIR
            source.type shouldBe Material.AIR
        }
    }
})

private fun FarmIncidentScenarioFixture.soil(plot: FarmPlotPosition) = world.getBlockAt(plot.x, plot.y, plot.z)

private fun channelScenario(test: (FarmIncidentScenarioFixture, List<FarmPlotPosition>, FarmShiftState) -> Unit) {
    requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
        every { fixture.displays.spawnBlock(any(), any()) } answers {
            mockk<PacketBlockDisplay>(relaxed = true) {
                every { isValid } returns true
                every { transformation } answers { Transformation(Vector3f(), Quaternionf(), Vector3f(1f), Quaternionf()) }
            }
        }
        val beds = (10..13).map { FarmPlotPosition(fixture.world.name, it, 64, 8) }
        beds.forEachIndexed { index, plot ->
            val soil = fixture.soil(plot)
            soil.type = Material.FARMLAND
            val above = soil.getRelative(BlockFace.UP)
            above.type = Material.WHEAT
            above.blockData = (above.blockData as Ageable).apply { age = index + 2 }
        }
        val points = beds.map { FarmPointPosition(it.world, it.x + .5, it.y + 1.05, it.z + .5) }
        test(fixture, beds, FarmShiftState(
            phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.CHANNELS,
            orderId = "bakery_supply", startedAt = 1,
            sequence = 8, placementSequence = 1, incidentProgress = 1, incidentRequired = beds.size,
            specialIncident = FarmSpecialIncidentState(points = points, routeName = FARM_CHANNEL_ROUTE_NAME,
                solution = setOf(0), active = setOf(0)),
        ))
    } }
}
