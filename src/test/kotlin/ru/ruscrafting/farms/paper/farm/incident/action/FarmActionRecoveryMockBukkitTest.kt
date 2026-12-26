package ru.ruscrafting.farms.paper.farm.incident.action

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.verify
import java.util.logging.Level
import org.bukkit.Material
import org.bukkit.entity.Hoglin
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario
import ru.ruscrafting.farms.paper.preparationChunksLoaded

class FarmActionRecoveryMockBukkitTest : FunSpec({
    for (type in listOf(FarmIncidentType.BOAR_BREAKOUT, FarmIncidentType.RIVAL_RAID)) {
        test("restored $type waits for its last chunk then skips an unavailable incident exactly once") {
            restored(type) {
                runtime.preparationChunksLoaded() shouldBe false
                repeat(2) { controller.ensure(runtime) }
                runtime.state shouldBe initial
                fixture.transitions.size shouldBe 0

                fixture.world.getChunkAt(4, 0).load()
                runtime.preparationChunksLoaded() shouldBe true
                repeat(3) { controller.ensure(runtime) }

                runtime.state.phase shouldBe FarmPhase.HARVESTING
                runtime.state.incidentType shouldBe null
                runtime.state.incidentsResolved shouldBe 1
                runtime.state.contributors.isEmpty() shouldBe true
                val skipped = fixture.transitions.single()
                skipped.actor shouldBe null
                skipped.result.accepted shouldBe true
                skipped.result.events.isEmpty() shouldBe true
                skipped.result.contribution shouldBe 0
                verify(exactly = 1) { fixture.port.log(Level.WARNING, any()) }
                verify(exactly = 1) { fixture.port.persistAsync() }
            }
        }
    }

    test("restored raid retries after chunk load and keeps the same successfully started fallback herd") {
        restored(FarmIncidentType.RIVAL_RAID) {
            controller.ensure(runtime)
            runtime.state shouldBe initial
            fixture.world.getChunkAt(4, 0).load()
            runtime.preparationChunksLoaded() shouldBe true
            beds.forEach { plot ->
                fixture.world.getBlockAt(plot.x, plot.y, plot.z).type = Material.FARMLAND
                fixture.world.getBlockAt(plot.x, plot.y + 1, plot.z).type = Material.WHEAT
            }
            controller.ensure(runtime)
            runtime.state.incidentType shouldBe FarmIncidentType.BOAR_BREAKOUT
            fun herd() = fixture.world.entities.filterIsInstance<Hoglin>().filter(controller::owns).map { it.uniqueId }.toSet()
            val first = herd()
            first.size shouldBe runtime.settings.boarBreakout.activeBoars
            repeat(3) { controller.ensure(runtime) }
            herd() shouldBe first
            fixture.transitions.size shouldBe 0
            verify(exactly = 0) { fixture.port.log(Level.WARNING, any()) }
            verify(exactly = 1) { fixture.port.persistAsync() }
        }
    }

    test("a chunk loaded after the crop sample gets a fresh attempt before the shift can advance") {
        restored(FarmIncidentType.BOAR_BREAKOUT) {
            val deferred = fixture.deferCompute()
            controller.ensure(runtime)
            deferred.removeFirst().invoke()
            fixture.world.getChunkAt(4, 0).load()
            deferred.removeFirst().invoke()
            runtime.state shouldBe initial
            fixture.transitions.size shouldBe 0
            verify(exactly = 0) { fixture.port.log(Level.WARNING, any()) }

            controller.ensure(runtime)
            repeat(2) { deferred.removeFirst().invoke() }
            runtime.state.phase shouldBe FarmPhase.HARVESTING
            fixture.transitions.size shouldBe 1
        }
    }

    test("a rejected plan cannot skip a replacement objective after asynchronous capture") {
        restored(FarmIncidentType.BOAR_BREAKOUT) {
            fixture.world.getChunkAt(4, 0).load()
            val deferred = fixture.deferCompute()
            for (replacement in listOf(
                initial.copy(sequence = initial.sequence + 1),
                initial.copy(placementSequence = initial.placementSequence + 1),
                initial.copy(incidentType = FarmIncidentType.RIVAL_RAID),
                initial.copy(phase = FarmPhase.HARVESTING, incidentType = null),
            )) {
                runtime.state = initial
                repeat(2) { controller.ensure(runtime) }
                deferred.size shouldBe 1
                runtime.state = replacement
                deferred.removeFirst().invoke()
                runtime.state shouldBe replacement
                fixture.transitions.size shouldBe 0
            }
            verify(exactly = 0) { fixture.port.persistAsync() }
        }
    }
})

private fun restored(type: FarmIncidentType, body: RestoredAction.() -> Unit) {
    requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { RestoredAction(it, type).body() } }
}

private class RestoredAction(val fixture: FarmIncidentScenarioFixture, type: FarmIncidentType) {
    val beds = (65..78).mapTo(linkedSetOf()) { FarmPlotPosition(fixture.world.name, it, 64, 8) }
    val initial = FarmShiftState(
        phase = FarmPhase.INCIDENT, sequence = 42, placementSequence = 10, orderId = "bakery_supply",
        incidentType = type, preparationPatch = beds.toList(),
    )
    val runtime = fixture.runtime(initial, CuboidBounds(0, 0, 0, 79, 128, 63))
    val controller = fixture.actions(
        runtime, beds,
        FarmPointPosition(fixture.world.name, 8.5, 65.0, 20.5),
        FarmPointPosition("other_world", 45.5, 65.0, 45.5),
    )
}
