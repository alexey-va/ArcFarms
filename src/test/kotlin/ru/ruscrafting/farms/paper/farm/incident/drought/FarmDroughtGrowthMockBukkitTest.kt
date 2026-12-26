package ru.ruscrafting.farms.paper.farm.incident.drought

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.farm.FarmIncidentBedProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.field.FarmFieldMaintenance
import ru.ruscrafting.farms.paper.farm.recovery.FarmIncidentRecoveryController
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture

class FarmDroughtGrowthMockBukkitTest : FunSpec({
    for (covered in listOf(false, true)) {
        val scenario = if (covered) "replaces a built-over bed nearby" else "resumes an unloaded bed"
        test("the last drought wave $scenario and finishes exactly once at 30 of 30") {
            FarmIncidentScenarioFixture.open().use { f ->
                val world = f.world
                val player = f.paper.addPlayer("Waterer")
                player.teleport(Location(world, 14.5, 65.0, 8.5))
                player.inventory.setItemInMainHand(ItemStack(Material.WATER_BUCKET))
                val runtime = f.runtime(FarmShiftState(
                    phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.DROUGHT,
                    orderId = "bakery_supply", incidentRequired = 30,
                ))
                runtime.settings = runtime.settings.copy(
                    droughtInitialBeds = 10, droughtGrowthBeds = 10, droughtGrowthSeconds = 2,
                )
                val last = FarmPlotPosition(world.name, 16, 64, 8)
                val beds = (0 until 29).mapTo(linkedSetOf()) {
                    FarmPlotPosition(world.name, 20 + it % 6, 64, 6 + it / 6)
                }
                beds += last
                fun soil(plot: FarmPlotPosition) = world.getBlockAt(plot.x, plot.y, plot.z)
                fun plant(plot: FarmPlotPosition) {
                    soil(plot).type = Material.FARMLAND
                    soil(plot).getRelative(BlockFace.UP).type = Material.WHEAT
                }
                beds.forEach(::plant)
                val ledger = FarmBlockLedger(f.plugin)
                val registry = mockk<FarmBlockRegistry>(relaxed = true) {
                    every { this@mockk.beds(any()) } returns setOf(last)
                }
                var now = 1_000L
                var credits = 0
                val drought = FarmDroughtIncident(
                    { f.settings }, ArcFarmsDebug({ false }) {}, f.port, f.port, f.port, f.port,
                    ledger, registry, FarmIncidentBedProvider { beds },
                    FarmTransitionSink { target, result, _ ->
                        credits += result.contribution
                        target.state = result.state
                    },
                    { now },
                )
                fun pour(plot: FarmPlotPosition) {
                    val event = PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK, player.inventory.itemInMainHand,
                        soil(plot), BlockFace.UP, EquipmentSlot.HAND)
                    drought.handleInteraction(event, runtime) shouldBe true
                }
                drought.ensure(runtime)
                runtime.state.droughtPlots.size shouldBe 10
                now += 4_000L
                drought.ensure(runtime)
                runtime.state.droughtPlots shouldBe beds
                runtime.state = runtime.state.copy(
                    incidentProgress = 29, droughtPlots = setOf(last), contributors = mapOf(player.uniqueId to 29),
                )
                val saved = runtime.state
                val nearby = last.copy(x = 17)
                val finishAt = if (covered) {
                    val far = last.copy(x = 4)
                    beds += far
                    beds += nearby
                    plant(far)
                    plant(nearby)
                    val above = soil(last).getRelative(BlockFace.UP)
                    above.type = Material.GLASS
                    FarmFieldMaintenance(ledger, registry, f.port, f.port, f.port).maintain(runtime, false, emptySet())
                    above.type shouldBe Material.GLASS
                    drought.ensure(runtime)
                    above.type shouldBe Material.GLASS
                    nearby
                } else {
                    world.unloadChunk(1, 0, true) shouldBe true
                    repeat(2) { drought.ensure(runtime) }
                    // A bucket just across the chunk boundary must not credit an unobserved bed.
                    pour(last.copy(x = 15))
                    runtime.state shouldBe saved
                    world.isChunkLoaded(1, 0) shouldBe false
                    world.getChunkAt(1, 0).load()
                    // MockBukkit does not have a region file to restore the saved dirt from.
                    soil(last).type = Material.DIRT
                    last
                }
                repeat(2) { drought.ensure(runtime) }
                runtime.state.incidentProgress shouldBe 29
                runtime.state.droughtPlots shouldBe setOf(finishAt)
                credits shouldBe 0
                pour(finishAt)
                runtime.state.phase shouldBe FarmPhase.HARVESTING
                runtime.state.contributors shouldBe mapOf(player.uniqueId to 30)
                credits shouldBe 1
                drought.clearZone(runtime.settings.id, "test")
                if (covered) {
                    val recovery = FarmIncidentRecoveryController(ledger, f.port, f.port)
                    recovery.restore(runtime)
                    recovery.pending(runtime) shouldBe false
                    soil(last).getRelative(BlockFace.UP).type shouldBe Material.GLASS
                    (ledger.record(soil(last)) != null) shouldBe true
                }
            }
        }
    }
})
