package ru.ruscrafting.farms.paper.farm.care

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.GameMode
import org.bukkit.Location
import ru.arc.paper.display.PacketBlockDisplay
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmSeederStage
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmSeederStripsTest : FunSpec({
    test("only the current driver sees world-fixed gaps and the short trace on newly processed soil") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val driver = fixture.paper.addPlayer("Driver").also {
                it.teleport(Location(fixture.world, 4.5, 65.0, 3.5))
                it.gameMode = GameMode.CREATIVE
            }
            val plots = listOf(4, 12).map { FarmPlotPosition(fixture.world.name, it, 64, 9) }
            val spawned = mutableListOf<PacketBlockDisplay>()
            every { fixture.displays.spawnBlock(any(), any()) } answers {
                mockk<PacketBlockDisplay>(relaxed = true) { every { isValid } returns true }.also(spawned::add)
            }
            val strips = FarmSeederStrips(fixture.displays)
            val initial = FarmSeederGuidance.Marks(FarmSeederStage.TILLING, plots.toSet(), emptySet())
            strips.show(driver, initial)
            strips.show(driver, initial.copy())
            spawned.size shouldBe 2
            val passed = initial.copy(pending = setOf(plots.last()), fresh = setOf(plots.first()))
            strips.show(driver, passed)
            spawned.size shouldBe 3
            val (old, pending, trace) = spawned
            verify(exactly = 1) { old.remove() }
            verify(exactly = 0) { pending.remove() }
            verify(exactly = 1) { pending.isGlowing = true }
            verify(exactly = 0) { trace.isGlowing = true }
            strips.clear()
            spawned.forEach { display ->
                verify(exactly = 1) { display.isVisibleByDefault = false }
                verify(exactly = 1) { display.showTo(driver) }
                verify(exactly = 1) { display.remove() }
            }
        } }
    }
})
