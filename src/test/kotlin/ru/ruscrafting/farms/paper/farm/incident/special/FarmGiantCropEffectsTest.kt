package ru.ruscrafting.farms.paper.farm.incident.special

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.World
import org.bukkit.block.data.BlockData
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.FarmCropBreakEffectsSettings
import ru.ruscrafting.farms.domain.FarmGiantCropBlueprint
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.farm.incident.special.FarmGiantCropEffects.Stage
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmGiantCropEffectsTest : FunSpec({
    test("each sculpture splits by thirds and collapses only on its own final hit") {
        for (crop in listOf("MELON", "PUMPKIN", "WHEAT", "CARROTS", "POTATOES", "BEETROOTS")) {
            val total = FarmGiantCropBlueprint.voxels(crop).size
            val stages = (1..total).map { FarmGiantCropEffects.stage(it, total) }
            stages.distinct() shouldBe listOf(Stage.CHIP, Stage.SPLIT, Stage.CRUMBLE, Stage.COLLAPSE)
            stages.indexOf(Stage.SPLIT) shouldBe (total - 1) / 3
            stages.indexOf(Stage.CRUMBLE) shouldBe (2 * total - 1) / 3
            stages.indexOf(Stage.COLLAPSE) shouldBe total - 1
        }
    }

    test("recovered fruit, last stem and repeated input keep progress, fragments and restoration together") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val world = f.world
            val point = FarmPointPosition(world.name, 8.5, 65.0, 8.5)
            val anchor = world.getBlockAt(8, 65, 8).apply { type = Material.MELON }
            val runtime = f.runtime(FarmShiftState(
                phase = FarmPhase.INCIDENT, sequence = 41, incidentType = FarmIncidentType.GIANT_CROP,
                incidentProgress = 83, incidentRequired = 85,
                specialIncident = FarmSpecialIncidentState(crop = "MELON", points = listOf(point)),
            ))
            val special = f.channels(runtime, emptyList(), point)
            every { f.displays.spawnBlock(any(), any()) } answers {
                mockk<PacketBlockDisplay>(relaxUnitFun = true) {
                    every { isValid } returns true
                    every { transformation } answers { Transformation(Vector3f(), Quaternionf(), Vector3f(1f), Quaternionf()) }
                }
            }
            val player = f.paper.addPlayer("FruitBreaker")
            player.teleport(Location(world, 8.5, 65.0, 8.5))
            player.gameMode = GameMode.SURVIVAL
            special.ensure(runtime)
            val remaining = special.giantTargets(runtime)
            remaining.size shouldBe 2
            val stem = world.getBlockAt(8, 69, 8)
            val fruit = remaining.single { it.y < 69 }.let { world.getBlockAt(it.x, it.y, it.z) }
            world.clearSpawnedParticles()
            every { f.port.allowInteraction(any(), any()) } returns false
            special.handleGiantCropHit(runtime, player, fruit) shouldBe true
            fruit.type shouldBe Material.MELON
            every { f.port.allowInteraction(any(), any()) } returns true
            fruit.type = Material.AIR
            special.handleGiantCropHit(runtime, player, fruit) shouldBe true
            runtime.state.incidentProgress shouldBe 83
            world.spawnedParticles.size shouldBe 0
            special.ensure(runtime)
            fruit.type shouldBe Material.MELON
            special.handleGiantCropHit(runtime, player, fruit) shouldBe true
            special.handleGiantCropHit(runtime, player, fruit) shouldBe false
            runtime.state.incidentProgress shouldBe 84
            special.giantTargets(runtime).single().y shouldBe 69
            val crumbs = world.spawnedParticles.single { it.particle == Particle.BLOCK_CRUMBLE }
            (crumbs.data as BlockData).material shouldBe Material.MELON
            world.spawnedParticles.none { it.particle == Particle.POOF } shouldBe true

            world.clearSpawnedParticles()
            player.gameMode = GameMode.CREATIVE
            special.handleGiantCropHit(runtime, player, stem) shouldBe true
            special.handleGiantCropHit(runtime, player, stem) shouldBe false
            runtime.state.phase shouldBe FarmPhase.HARVESTING
            runtime.state.contributors[player.uniqueId] shouldBe 2
            special.giantTargets(runtime).size shouldBe 0
            val chips = world.spawnedParticles.filter { it.particle == Particle.ITEM }
            chips.size shouldBe 8
            chips.all { it.count == 0 && (it.data as ItemStack).type == Material.OAK_FENCE } shouldBe true
            chips.any { it.offsetX < -0.2 } shouldBe true
            chips.any { it.offsetX > 0.2 } shouldBe true
            world.spawnedParticles.count { it.particle == Particle.POOF } shouldBe 1
            special.beginRestore(runtime)
            special.processRestores(85)
            anchor.type shouldBe Material.MELON
            stem.type shouldBe Material.AIR
            world.spawnedParticles.count { it.particle == Particle.POOF } shouldBe 1
        } }
    }

    test("the final hit launches eight stem chips with their full upward velocity") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val world = mockk<World>(relaxUnitFun = true)
            val center = Location(world, 8.5, 69.5, 8.5)
            FarmGiantCropEffects.emit(
                center, center.clone().add(0.0, -2.0, 0.0), Material.OAK_FENCE.createBlockData(),
                FarmShiftState(incidentProgress = 84, incidentRequired = 85), f.settings,
                FarmCropBreakEffectsSettings(8, 0, 0, 0),
            )
            // Check Bukkit's speed multiplier before the platform maps it to per-axis speeds.
            verify(exactly = 8) {
                world.spawnParticle(
                    Particle.ITEM, center, 0, any<Double>(), more(0.0), any<Double>(), 1.0,
                    match<ItemStack> { it.type == Material.OAK_FENCE },
                )
            }
        } }
    }

    test("root chips use real terracotta, respect the block budget and leave zero layers silent") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val center = Location(f.world, 4.5, 65.5, 4.5)
            val eye = center.clone().add(0.0, 0.8, 2.0)
            val data = Material.ORANGE_TERRACOTTA.createBlockData()
            val before = FarmShiftState(incidentProgress = 19, incidentRequired = 41,
                specialIncident = FarmSpecialIncidentState(crop = "CARROTS"))
            val budget = FarmCropBreakEffectsSettings(2, 0, 0, 0)
            val off = mockk<ArcFarmsConfig> { every { particles } returns false; every { sounds } returns false }
            FarmGiantCropEffects.emit(center, eye, data, before, off, budget)
            FarmGiantCropEffects.emit(center, eye, data, before, f.settings, budget.copy(blockParticleCount = 0))
            f.world.spawnedParticles.size shouldBe 0
            FarmGiantCropEffects.emit(center, eye, data, before, f.settings, budget)
            f.world.spawnedParticles.size shouldBe 2
            f.world.spawnedParticles.all { (it.data as ItemStack).type == Material.ORANGE_TERRACOTTA } shouldBe true
        } }
    }
})
