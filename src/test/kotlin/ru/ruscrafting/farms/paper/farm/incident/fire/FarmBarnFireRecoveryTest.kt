package ru.ruscrafting.farms.paper.farm.incident.fire

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftEngine
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture

class FarmBarnFireRecoveryTest : FunSpec({
    fun incident() = FarmShiftState(
        phase = FarmPhase.INCIDENT, sequence = 4, placementSequence = 1, incidentType = FarmIncidentType.BARN_FIRE,
    )

    test("old roof fires in an unloaded chunk retain their coordinates and protection until cleanup succeeds") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val fire = fixture.barnFire()
            val old = listOf(8.5, 24.5).map { FarmPointPosition(fixture.world.name, it, 75.02, 8.5) }
            val saved = FarmShiftEngine.initializeBarnFire(incident(), old).state
            val runtime = fixture.runtime(saved)
            val positions = old.map(fixture::location)
            positions.forEach { it.block.type = Material.FIRE }
            fixture.world.unloadChunk(0, 0, true) shouldBe true
            fire.ensure(runtime)
            fire.update(listOf(runtime), 40L)
            fire.initializationPending(runtime) shouldBe true
            fixture.world.isChunkLoaded(0, 0) shouldBe false
            runtime.state shouldBe saved
            positions.forEach { fire.protects(it) shouldBe true }
            positions.last().block.type shouldBe Material.FIRE

            fixture.world.getChunkAt(0, 0).load()
            // Emulate the saved block read back from disk, even on a world double with no region files.
            positions.first().block.type = Material.FIRE
            fire.update(listOf(runtime), 50L)
            fire.initializationPending(runtime) shouldBe false
            positions.forEach {
                it.block.type shouldBe Material.AIR
                fire.protects(it) shouldBe false
            }
            runtime.state.specialIncident!!.active shouldBe setOf(0, 1)
            runtime.state.specialIncident!!.points.forEach { (fixture.location(it).blockY in 66..68) shouldBe true }
            runtime.state.contributors.isEmpty() shouldBe true
            fire.cleanup("test")
        }
    }

    test("a lost timber wall relocates the last active fire, a covered fire never erases a replacement block") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val fire = fixture.barnFire()
            val runtime = fixture.runtime(incident())
            runtime.settings = runtime.settings.copy(barnFire = runtime.settings.barnFire.copy(
                hotspotCount = 1, initialHotspotCount = 1,
            ))
            fire.ensure(runtime)
            fun active() = fixture.location(runtime.state.specialIncident!!.points.single())
            val first = active()
            first.block.getRelative(requireNotNull(FarmBarnInterior.attachment(first))).type = Material.POLISHED_BLACKSTONE_BRICK_SLAB
            fire.ensure(runtime)
            first.block.type shouldBe Material.AIR
            val second = active()
            second.block.type shouldBe Material.FIRE
            second.block.type = Material.GLASS
            fire.ensure(runtime)
            second.block.type shouldBe Material.GLASS
            active().block.type shouldBe Material.FIRE
            runtime.state.incidentProgress shouldBe 0
            runtime.state.contributors.isEmpty() shouldBe true
            fixture.sprayFire(fire, runtime, fixture.paper.addPlayer("Firefighter"), 0)
            runtime.state.phase shouldBe FarmPhase.HARVESTING
            runtime.state.contributors.values.sum() shouldBe 1
            fire.cleanup("test")
        }
    }

    test("a barn too small for a saved incident retires every old fire before skipping without credit") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val fire = fixture.barnFire()
            val previous = listOf(8.5, 9.5).map { FarmPointPosition(fixture.world.name, it, 65.02, 8.5) }
            val runtime = fixture.runtime(FarmShiftEngine.initializeBarnFire(incident(), previous).state)
            runtime.settings = runtime.settings.copy(barnFire = runtime.settings.barnFire.copy(
                interior = CuboidBounds(40, 68, 40, 40, 68, 40),
            ))
            previous.forEach { fixture.location(it).block.type = Material.FIRE }
            fire.ensure(runtime)
            previous.forEach { fixture.location(it).block.type shouldBe Material.AIR }
            runtime.state.phase shouldBe FarmPhase.HARVESTING
            runtime.state.specialIncident shouldBe null
            runtime.state.contributors.isEmpty() shouldBe true
            fixture.transitions.size shouldBe 1
            fixture.transitions.single().result.contribution shouldBe 0
            fire.ensure(runtime)
            fixture.transitions.size shouldBe 1
        }
    }

    test("when chunk unload is cancelled the next update restores the flame without resetting the objective") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val fire = fixture.barnFire()
            val runtime = fixture.runtime(incident())
            runtime.settings = runtime.settings.copy(barnFire = runtime.settings.barnFire.copy(
                hotspotCount = 1, initialHotspotCount = 1,
            ))
            fire.ensure(runtime)
            val saved = runtime.state
            val at = fixture.location(saved.specialIncident!!.points.single())
            fire.beforeChunkUnload(at.chunk)
            at.block.type shouldBe Material.AIR
            fire.protects(at) shouldBe false
            fire.update(listOf(runtime), 1L)
            runtime.state shouldBe saved
            at.block.type shouldBe Material.FIRE
            fire.protects(at) shouldBe true
            fire.cleanup("test")
        }
    }
})
