package ru.ruscrafting.farms.paper.farm.incident

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.Chest
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.ruscrafting.farms.domain.FARM_CHANNEL_ROUTE_NAME
import ru.ruscrafting.farms.domain.FarmCropDamage
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.field.FarmFieldMaintenance
import ru.ruscrafting.farms.paper.farm.recovery.FarmIncidentRecoveryController
import ru.ruscrafting.farms.paper.farm.incident.special.FarmChannelTrench
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmChannelTrenchTest : FunSpec({
    test("a replacement chest in either layer survives resume, maintenance, clearing and recovery") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val world = fixture.world
            val beds = (10..13).map { FarmPlotPosition(world.name, it, 64, 8) }
            val points = beds.map { FarmPointPosition(it.world, it.x + .5, it.y + 1.05, it.z + .5) }
            val runtime = fixture.runtime(FarmShiftState(
                phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.CHANNELS,
                sequence = 8, placementSequence = 1, incidentProgress = 1, incidentRequired = 4,
                preparationPatch = beds, preparationReleased = true, tilledPlots = beds.toSet(),
                plantedPlots = beds.toSet(), preparationCrop = "WHEAT",
                specialDamagedCrops = beds.map { FarmCropDamage(it, "WHEAT") },
                specialIncident = FarmSpecialIncidentState(points = points, routeName = FARM_CHANNEL_ROUTE_NAME,
                    solution = setOf(0), active = setOf(0)),
            ))
            beds.forEach { world.getBlockAt(it.x, it.y, it.z).type = Material.DIRT }
            val lower = world.getBlockAt(10, 64, 8)
            val upper = world.getBlockAt(11, 65, 8)
            fun replace(block: Block) {
                block.type = Material.CHEST
                (block.state as Chest).blockInventory.setItem(0, ItemStack(Material.DIAMOND, 3))
            }
            replace(lower)
            replace(upper)
            fun preserved() {
                listOf(lower, upper).forEach {
                    it.type shouldBe Material.CHEST
                    (it.state as Chest).blockInventory.getItem(0)?.amount shouldBe 3
                }
                world.getBlockAt(11, 64, 8).type shouldBe Material.DIRT
            }
            preserved()
            val controller = fixture.channels(runtime, beds, points.first())
            every { fixture.displays.spawnBlock(any(), any()) } answers {
                mockk<PacketBlockDisplay>(relaxed = true) {
                    every { isValid } returns true
                    every { transformation } answers { Transformation(Vector3f(), Quaternionf(), Vector3f(1f), Quaternionf()) }
                }
            }
            controller.ensure(runtime)
            preserved()
            val ledger = FarmBlockLedger(fixture.plugin)
            val registry = FarmBlockRegistry(fixture.plugin, ledger)
            registry.addBeds(runtime.settings.id, beds)
            val maintenance = FarmFieldMaintenance(ledger, registry, fixture.port, fixture.port, fixture.port)
            maintenance.maintain(runtime, false, emptySet())
            preserved()
            controller.clearZone(runtime, "cancel")
            preserved()
            runtime.state = runtime.state.copy(phase = FarmPhase.HARVESTING, specialIncident = null, incidentType = null)
            val recovery = FarmIncidentRecoveryController(ledger, fixture.port, fixture.port)
            recovery.restore(runtime) shouldBe 2
            runtime.state.specialDamagedCrops.map { it.position } shouldBe beds.take(2)
            maintenance.maintain(runtime, false, emptySet())
            preserved()
            lower.type = Material.AIR
            upper.type = Material.AIR
            recovery.restore(runtime) shouldBe 2
            runtime.state.specialDamagedCrops shouldBe emptyList()
            beds.forEach {
                world.getBlockAt(it.x, it.y, it.z).type shouldBe Material.FARMLAND
                world.getBlockAt(it.x, it.y + 1, it.z).type shouldBe Material.WHEAT
            }
        } }
    }

    test("a pending wave cannot enter a replacement trench in the same shift or survive cancellation") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val world = fixture.world
            val points = (10..13).map { FarmPointPosition(world.name, it + .5, 65.05, 8.5) }
            world.getBlockAt(10, 64, 8).type = Material.WATER
            world.getBlockAt(11, 64, 8).type = Material.AIR
            world.getBlockAt(12, 64, 8).type = Material.AIR
            val runtime = fixture.runtime(FarmShiftState(
                phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.CHANNELS,
                sequence = 8, placementSequence = 1, incidentProgress = 3, incidentRequired = 4,
                specialDamagedCrops = (10..13).map { FarmCropDamage(FarmPlotPosition(world.name, it, 64, 8), "WHEAT") },
                specialIncident = FarmSpecialIncidentState(points = points, solution = setOf(0, 1, 2), active = setOf(0)),
            ))
            val trench = FarmChannelTrench(fixture.displays, { fixture.settings }, fixture.port, fixture.port,
                fixture.port, fixture.port, FarmTransitionSink { _, _, _ -> error("Channel still has an intact cell") },
                { listOf(runtime) })
            trench.sync(runtime, emptyMap())
            runtime.state = runtime.state.copy(placementSequence = 2)
            trench.sync(runtime, emptyMap())
            fixture.runDelayedTasks().size shouldBe 2
            runtime.state.specialIncident?.active shouldBe setOf(0, 1)
            world.getBlockAt(11, 64, 8).type shouldBe Material.WATER
            world.getBlockAt(12, 64, 8).type shouldBe Material.AIR
            trench.clearAll()
            fixture.runDelayedTasks().size shouldBe 1
            runtime.state.specialIncident?.active shouldBe setOf(0, 1)
            world.getBlockAt(12, 64, 8).type shouldBe Material.AIR
            fixture.runDelayedTasks() shouldBe emptyList()
        } }
    }
})
