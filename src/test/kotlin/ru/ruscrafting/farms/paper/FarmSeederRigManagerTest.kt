package ru.ruscrafting.farms.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Display
import org.bukkit.entity.Horse
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmSeederFormation
import ru.ruscrafting.farms.domain.FarmSeederStage
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.farm.care.FarmCareEntityKey
import ru.ruscrafting.farms.paper.farm.care.FarmImplementModel
import ru.ruscrafting.farms.paper.farm.care.FarmImplementScene
import ru.ruscrafting.farms.paper.farm.care.FarmSeederPlacement
import ru.ruscrafting.farms.paper.farm.care.FarmSeederRole
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.MockBukkitFarmMobDespawns
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmSeederRigManagerTest : FunSpec({
    test("seeder rig waits until the field release batch is complete") {
        shouldSpawnSeederRig(preparationReleased = false) shouldBe false
        shouldSpawnSeederRig(preparationReleased = true) shouldBe true
    }

    test("a clear entry lawn takes priority over the nearest bed and preserves the facing of the whole rig") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val world = fixture.world
            world.getChunkAt(0, 0).load()
            val runtime = fixture.runtime(FarmShiftState(), CuboidBounds(0, 0, 0, 127, 128, 127))
            val lawn = FarmPointPosition(world.name, 3.5, 65.0, 6.5, -90f, 20f)
            val bed = Location(world, 12.5, 65.05, 12.5)
            runtime.settings = runtime.settings.copy(seederStart = lawn)
            world.getBlockAt(3, 64, 6).type = Material.ROOTED_DIRT
            FarmSeederPlacement().find(runtime, bed, { error(it) }) shouldBe
                Location(world, lawn.x, lawn.y, lawn.z, lawn.yaw, 0f)
            FarmSeederPlacement().find(runtime, bed, { error(it) }) { it == bed } shouldBe bed
            runtime.settings = runtime.settings.copy(seederStart = lawn.copy(x = 100.5, z = 100.5))
            FarmSeederPlacement().find(runtime, bed, { error(it) }) { true } shouldBe bed
            world.isChunkLoaded(6, 6) shouldBe false
        } }
    }

    test("covered or unloaded anchor uses a loaded bed without resetting 1040 of 1272") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val world = fixture.world
            world.getChunkAt(0, 0).load()
            val bed = FarmPlotPosition(world.name, 8, 64, 8)
            val state = FarmShiftState(phase = FarmPhase.CARE, sequence = 115, careType = FarmCareType.SEEDER,
                preparationProgress = 1040, preparationRequired = 1272, preparationPatch = listOf(bed))
            val runtime = fixture.runtime(state, CuboidBounds(0, 0, 0, 127, 128, 127))
            val fallback = Location(world, 8.5, 65.05, 8.5)
            val blocked = Location(world, 2.5, 64.05, 2.5)
            val unloaded = Location(world, 100.5, 64.05, 100.5)
            world.isChunkLoaded(6, 6) shouldBe false
            listOf(blocked, unloaded, Location(world, -3.0, 65.0, 5.0)).forEach { anchor ->
                FarmSeederPlacement().find(runtime, anchor, { error(it) }) { at ->
                    world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4) shouldBe true
                    at == fallback
                } shouldBe fallback
            }
            world.isChunkLoaded(6, 6) shouldBe false
            FarmSeederPlacement().find(runtime, blocked, { error(it) }) { true } shouldBe blocked
            runtime.state shouldBe state
        } }
    }

    test("a bounded search covers the last available plot, retries and warns once for a blocked shift") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val world = fixture.world
            world.getChunkAt(0, 0).load()
            val patch = List(144) { FarmPlotPosition(world.name, it % 12, 63, it / 12) }
            val runtime = fixture.runtime(FarmShiftState(phase = FarmPhase.CARE, sequence = 117,
                careType = FarmCareType.SEEDER, preparationPatch = patch))
            runtime.settings = runtime.settings.copy(seederStart = null)
            val anchor = Location(world, 14.5, 64.05, 14.5)
            val search = FarmSeederPlacement()
            val warnings = mutableListOf<String>()
            repeat(10) {
                var checks = 0
                search.find(runtime, anchor, warnings::add) { checks++; false } shouldBe null
                (checks <= 33) shouldBe true
            }
            warnings.size shouldBe 1
            warnings.single().contains("sequence=117") shouldBe true
            val last = Location(world, 11.5, 64.05, 11.5)
            (1..5).firstNotNullOfOrNull { search.find(runtime, anchor, warnings::add) { it == last } } shouldBe last
        } }
    }

    test("the bench accepts helpers without stealing the driver seat or double counting a rider") {
        val horse = mockk<Horse>()
        val seat = mockk<Interaction>()
        val driver = mockk<Player>()
        val helper = mockk<Player>()
        val third = mockk<Player>()
        val rig = FarmSeederRig(horse, mapOf(0 to seat), Component.empty())
        every { seat.isValid } returns true
        every { seat.passengers } returns emptyList()
        every { horse.passengers } returns emptyList()
        rig.role(driver) shouldBe FarmSeederRole.BOARD
        every { horse.passengers } returns listOf(driver)
        rig.role(driver) shouldBe FarmSeederRole.DRIVE
        rig.role(helper) shouldBe FarmSeederRole.JOIN_HELPER
        every { seat.passengers } returns listOf(helper)
        rig.role(helper) shouldBe FarmSeederRole.HELP
        rig.role(third) shouldBe FarmSeederRole.FULL
        rig.riders() shouldBe setOf(driver, helper)
        every { horse.passengers } returns emptyList()
        rig.role(third) shouldBe FarmSeederRole.BOARD
        rig.driver shouldBe null
    }

    test("only the current passenger movement retains the HUD, even when moving a seat fails") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val seat = mockk<Interaction>()
            val helper = fixture.paper.addPlayer("Helper")
            val visitor = fixture.paper.addPlayer("Visitor")
            val at = Location(fixture.world, 4.0, 65.2, 4.0)
            val region = fixture.runtime(FarmShiftState()).region
            val transport = FarmSeederSeatTransport()
            every { seat.passengers } returns listOf(helper)
            every { seat.teleport(at) } answers {
                transport.owns(helper, at.clone().add(0.0, 0.2, 0.0)) shouldBe true
                transport.owns(visitor, at) shouldBe false
                transport.owns(helper, at.clone().add(4.0, 0.0, 0.0)) shouldBe false
                false
            }
            transport.owns(helper, at) shouldBe false
            transport.move(seat, at, region) shouldBe false
            transport.owns(helper, at) shouldBe false
        } }
    }

    test("packet parts move together at hoof level and swap only at the planting transition") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val parts = mutableListOf<PacketBlockDisplay>()
            val captions = mutableListOf<PacketTextDisplay>()
            every { fixture.displays.spawnBlock(any(), any()) } answers {
                mockk<PacketBlockDisplay>(relaxed = true) { every { isValid } returns true }.also(parts::add)
            }
            every { fixture.displays.spawnText(any(), any()) } answers {
                mockk<PacketTextDisplay>(relaxed = true) { every { isValid } returns true }.also(captions::add)
            }
            val scene = FarmImplementScene(fixture.displays)
            val start = Location(fixture.world, 8.5, 64.0, 8.5)
            fun sync(at: Location, stage: FarmSeederStage) = scene.sync(at, stage, 2.5, 1.4, 3, Component.empty())
            sync(start, FarmSeederStage.TILLING)
            val plow = parts.toList()
            plow.size shouldBe FarmImplementModel.parts(FarmSeederStage.TILLING, 2.5, 1.4, 3).size
            val turn = Location(fixture.world, 6.0, 64.0, 9.0, 90f, -23f)
            sync(turn, FarmSeederStage.TILLING)
            sync(turn, FarmSeederStage.TILLING)
            parts.size shouldBe plow.size
            val level = turn.clone().also { it.pitch = 0f }
            plow.forEach { display -> verify(exactly = 1) { display.teleport(level) } }
            val driver = fixture.paper.addPlayer("Driver")
            repeat(2) { scene.showSwath(driver, 8.0, 7) }
            val privateParts = parts.drop(plow.size)
            privateParts.size shouldBe 3
            privateParts.forEach { display ->
                verify(exactly = 1) { display.isVisibleByDefault = false }
                verify(exactly = 1) { display.showTo(driver) }
            }
            scene.hideSwath()
            sync(turn, FarmSeederStage.PLANTING)
            parts.size shouldBe plow.size + privateParts.size + FarmImplementModel.parts(FarmSeederStage.PLANTING, 2.5, 1.4, 3).size
            scene.clear()
            scene.clear()
            parts.forEach { display -> verify(exactly = 1) { display.remove() } }
            captions.size shouldBe 2
            captions.forEach { caption ->
                verify(exactly = 1) { caption.brightness = Display.Brightness(15, 15) }
                verify(exactly = 1) { caption.remove() }
            }
        } }
    }

    test("repairing the rig neither duplicates a good horse nor throws off a rider for a lost seat") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val world = fixture.world
            world.getChunkAt(0, 0).load()
            val patch = listOf(FarmPlotPosition(world.name, 8, 64, 8))
            val target = FarmSeederFormation.horse(patch, 8.0, 8.0).copy(progress = 1)
            world.getBlockAt(8, 64, 8).type = Material.DIRT
            val runtime = fixture.runtime(FarmShiftState(phase = FarmPhase.CARE, sequence = 117,
                careType = FarmCareType.SEEDER, preparationReleased = true, preparationPatch = patch,
                careTargets = listOf(target)))
            val manager = FarmSeederRigManager(fixture.plugin, fixture.displays, MockBukkitFarmMobDespawns)
            val key = FarmCareEntityKey(runtime.settings.id, target.id)
            var spawns = 0
            fun ensure(rig: FarmSeederRig? = null) = requireNotNull(manager.ensure(runtime, target,
                rig?.entities.orEmpty().filter { it.isValid }, Component.empty(), {}, { error(it) }, { spawns++ }))
            manager.diagnostics(runtime).contains("blocker=no_scene") shouldBe true
            val original = ensure()
            manager.diagnostics(runtime).contains("rig=ready") shouldBe true
            original.seats.size shouldBe 3
            val driver = fixture.paper.addPlayer("Driver")
            manager.mount(original, original.horse, driver) shouldBe FarmSeederMountResult.MOUNTED
            val helper = fixture.paper.addPlayer("Helper")
            manager.mount(original, original.seats.getValue(1), helper) shouldBe FarmSeederMountResult.MOUNTED
            original.seats.getValue(0).remove()
            val repaired = ensure(original)
            repaired.horse shouldBe original.horse
            repaired.guidance shouldBe original.guidance
            repaired.seats.size shouldBe 3
            repaired.riders() shouldBe setOf(driver, helper)
            spawns shouldBe 1
            repaired.horse.remove()
            manager.current(runtime, key) shouldBe null
            manager.diagnostics(runtime).contains("blocker=horse_missing") shouldBe true
            spawns shouldBe 1
            val replaced = ensure(repaired)
            (replaced.guidance !== repaired.guidance) shouldBe true
            manager.diagnostics(runtime).contains("rig=recovered") shouldBe true
            spawns shouldBe 2
            manager.current(runtime, key) shouldBe replaced
            runtime.state.careTargets.single().complete shouldBe true
            manager.clear(key)
            manager.current(runtime, key) shouldBe null
        } }
    }
})
