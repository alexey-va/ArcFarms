package ru.ruscrafting.farms.paper.farm.care

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Horse
import org.bukkit.entity.Interaction
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmMachinePosition
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmSeederStage
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.FarmMachineBlockProcessor
import ru.ruscrafting.farms.paper.FarmMachineBlockResult
import ru.ruscrafting.farms.paper.FarmSeederRig
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.presentation.FarmSeederInstruction
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import java.util.UUID

class FarmSeederWorkTest : FunSpec({
    test("a distant saved bed gives a bearing without loading it and is rechecked on approach") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val world = fixture.world
            val bed = FarmPlotPosition(world.name, 100, 64, 104)
            val state = FarmShiftState(phase = FarmPhase.CARE, sequence = 115, careType = FarmCareType.SEEDER,
                preparationPatch = listOf(bed), preparationRequired = 1)
            val runtime = fixture.runtime(state, CuboidBounds(0, 0, 0, 127, 128, 127))
            val guide = FarmSeederGuidance()
            val driver = UUID(1, 2)
            fun pulse(i: Int) = guide.sample(runtime, driver, Location(world, 8.0 + i * .3, 65.0, 3.0),
                i * 250L, 0, listOf(bed))
            world.isChunkLoaded(6, 6) shouldBe false
            pulse(0) shouldBe false
            guide.destination(runtime, driver, 0) shouldBe Location(world, 100.5, 65.12, 104.5)
            repeat(11) { pulse(it + 1) shouldBe false }
            pulse(12) shouldBe true
            guide.diagnostics(runtime, driver, 3_000) shouldBe "missed_passes=12 route=automatic route_plot=100,64,104"
            world.isChunkLoaded(6, 6) shouldBe false
            world.getChunkAt(6, 6).load()
            world.getBlockAt(100, 65, 104).type = Material.STONE
            pulse(13) shouldBe false
            guide.destination(runtime, driver, 3_250) shouldBe null
            guide.reset()
            guide.diagnostics(runtime, driver, 3_250) shouldBe "missed_passes=0 route=none route_plot=none"
        } }
    }

    test("the route stays visible during work while only a moving horse gets the three second reminder") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val world = fixture.world
            world.getChunkAt(0, 0).load()
            val rows = (10..14).map { FarmPlotPosition(world.name, it, 64, 12) }
            rows.forEach { world.getBlockAt(it.x, it.y, it.z).type = Material.DIRT }
            world.getBlockAt(11, 65, 12).type = Material.STONE
            val state = FarmShiftState(phase = FarmPhase.CARE, sequence = 115, careType = FarmCareType.SEEDER,
                preparationPatch = rows, preparationRequired = 5, tilledPlots = setOf(rows.first()))
            val runtime = fixture.runtime(state)
            val guide = FarmSeederGuidance()
            val driver = UUID(1, 2)
            val pending = FarmSeederGuidance.remaining(state, FarmSeederStage.TILLING)
            var now = 0L
            fun pulse(x: Double, gain: Int = 0): Boolean {
                now += 250
                return guide.sample(runtime, driver, Location(world, x, 65.0, 3.0), now, gain, pending)
            }
            repeat(20) { pulse(.5) shouldBe false }
            repeat(11) { pulse(1.0 + it * .25) shouldBe false }
            pulse(4.0, 1) shouldBe false
            repeat(11) { pulse(4.25 + it * .25) shouldBe false }
            pulse(7.0) shouldBe true
            guide.destination(runtime, driver, now) shouldBe Location(world, 13.5, 65.12, 12.5)
            guide.destination(runtime, UUID(1, 3), now) shouldBe null
            pulse(7.5) shouldBe false
            pulse(8.0, 1) shouldBe false
            guide.destination(runtime, driver, now) shouldBe Location(world, 13.5, 65.12, 12.5)
            runtime.state shouldBe state
        } }
    }

    test("the next pass leads forward, then returns for an isolated miss and clears the short trace") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val world = fixture.world
            val behind = FarmPlotPosition(world.name, 12, 64, 3)
            val ahead = FarmPlotPosition(world.name, 12, 64, 22)
            val plots = listOf(behind, ahead)
            val state = FarmShiftState(phase = FarmPhase.CARE, sequence = 115, careType = FarmCareType.SEEDER,
                preparationPatch = plots, preparationRequired = 2)
            val runtime = fixture.runtime(state)
            val driver = UUID(1, 2)
            val guide = FarmSeederGuidance()
            val at = Location(world, 12.5, 65.0, 11.5)
            guide.sample(runtime, driver, at, 0, 0, plots)
            guide.destination(runtime, driver, 0)?.blockZ shouldBe ahead.z
            guide.marks(driver)?.pending shouldBe plots.toSet()
            guide.marks(UUID(3, 4)) shouldBe null
            runtime.state = state.copy(tilledPlots = setOf(ahead), preparationProgress = 1)
            guide.sample(runtime, driver, at, 250, 1, plots, setOf(ahead))
            guide.destination(runtime, driver, 250)?.blockZ shouldBe behind.z
            guide.marks(driver)?.pending shouldBe setOf(behind)
            guide.marks(driver)?.fresh shouldBe setOf(ahead)
            repeat(4) { guide.sample(runtime, driver, at, 500L + it * 250L, 0, listOf(behind)) }
            guide.marks(driver)?.fresh shouldBe emptySet()
            runtime.state = state.copy(tilledPlots = plots.toSet(), seederStage = FarmSeederStage.PLANTING,
                plantedPlots = setOf(behind))
            guide.sample(runtime, driver, at, 1_500, 0, listOf(ahead))
            guide.marks(driver) shouldBe FarmSeederGuidance.Marks(FarmSeederStage.PLANTING, setOf(ahead), emptySet())
            guide.reset()
            guide.marks(driver) shouldBe null
        } }
    }

    test("an optional bench mark cannot work a plot or change the credited count at the last pass") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val world = fixture.world
            world.getChunkAt(0, 0).load()
            val rows = (5..9).map { FarmPlotPosition(world.name, it, 64, 8) }
            rows.forEach { world.getBlockAt(it.x, it.y, it.z).type = Material.DIRT }
            val state = FarmShiftState(phase = FarmPhase.CARE, sequence = 115, careType = FarmCareType.SEEDER,
                preparationPatch = rows, preparationRequired = 3, preparationProgress = 1,
                tilledPlots = setOf(rows.first()), preparationReleased = true)
            val runtime = fixture.runtime(state)
            val at = Location(world, 7.5, 65.0, 8.5)
            val driver = fixture.paper.addPlayer("Driver").also { it.teleport(at); it.gameMode = GameMode.SURVIVAL }
            val helper = fixture.paper.addPlayer("Helper").also { it.teleport(at); it.gameMode = GameMode.CREATIVE }
            val horse = mockk<Horse> {
                every { passengers } returns listOf(driver)
                every { location } returns at
            }
            val seat = mockk<Interaction> {
                every { isValid } returns true
                every { passengers } returns listOf(helper)
            }
            val rig = FarmSeederRig(horse, mapOf(0 to seat), Component.empty())
            val machine = mockk<FarmMachineBlockProcessor>()
            val processed = rows.drop(1).toSet()
            every { machine.till(any(), processed, any()) } returns FarmMachineBlockResult(processed)
            val presentation = mockk<FarmCarePresentation>(relaxed = true)
            val access = mockk<WorksiteAccessPort>(relaxed = true) {
                every { hasAccess(any(), any()) } returns true
                every { allowInteraction(any(), any()) } returnsMany listOf(true, false)
            }
            val audience = mockk<WorksiteAudiencePort>(relaxed = true)
            var applied = 0
            val work = FarmSeederWork(machine, presentation, fixture.locale, access, audience,
                FarmTransitionSink { farm, result, _ -> applied++; farm.state = result.state })
            val missed = world.getBlockAt(9, 64, 8)
            work.mark(runtime, rig, driver, missed, 0) shouldBe false
            work.mark(runtime, rig, helper, missed, 1) shouldBe true
            work.mark(runtime, rig, helper, null, 2) shouldBe true
            rig.guidance.destination(runtime, driver.uniqueId, 3)?.blockX shouldBe 9
            rig.guidance.destination(runtime, driver.uniqueId, 20_001) shouldBe null
            verify(exactly = 1) { audience.sendActionBar(driver, MessageKey.FARM_CARE_SEEDER_MARKED, any()) }
            verify(exactly = 0) { machine.till(any(), any(), any()) }
            runtime.state shouldBe state
            applied shouldBe 0
            val sections = listOf(FarmMachinePosition(world.name, at.x, at.y, at.z))
            work.pass(runtime, rig, driver, sections, 250)
            applied shouldBe 1
            runtime.state.seederStage shouldBe FarmSeederStage.PLANTING
            rig.guidance.destination(runtime, driver.uniqueId, 251) shouldBe null
            val credits = mapOf(driver.uniqueId to 2, helper.uniqueId to 2)
            runtime.state.contributors shouldBe credits
            verify(exactly = 1) { presentation.machineSwath(runtime, processed.take(2), FarmSeederStage.TILLING) }
            verify(exactly = 2) { audience.sendActionBar(any(), any(), mapOf("count" to fixture.locale.text(2))) }
            // Repeat from the same field snapshot without using the optional input.
            runtime.state = state
            rig.guidance.reset()
            work.pass(runtime, rig, driver, sections, 500)
            runtime.state.contributors shouldBe credits
            applied shouldBe 2
        } }
    }

    test("the gain uses the player's bed plural including English 21 and Russian teens") {
        val one = MessageKey.FARM_CARE_SEEDER_GAIN_ONE
        val few = MessageKey.FARM_CARE_SEEDER_GAIN_FEW
        val many = MessageKey.FARM_CARE_SEEDER_GAIN_MANY
        val counts = listOf(1, 2, 5, 11, 14, 21, 24, 101, 111)
        counts.map { FarmSeederInstruction.gain(it, "ru-RU") } shouldBe listOf(one, few, many, many, many, one, few, one, many)
        counts.map { FarmSeederInstruction.gain(it, "en-US") } shouldBe listOf(one) + List(counts.size - 1) { many }
    }
})
