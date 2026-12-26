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
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.block.data.Ageable
import org.bukkit.entity.Monster
import org.bukkit.entity.Player
import ru.ruscrafting.farms.domain.FarmCropDamage
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmNightShiftEffectsTest : FunSpec({
    test("only mature, open, loaded night plants attract the compass and glints, never a harvested bed") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val world = f.world
            val plots = (5..9).map { FarmPlotPosition(world.name, it, 64, 8) }
            for (plot in plots) {
                world.getBlockAt(plot.x, plot.y, plot.z).type = Material.FARMLAND
                val crop = world.getBlockAt(plot.x, 65, plot.z)
                crop.type = if (plot.x == 9) Material.CARROTS else Material.WHEAT
                crop.blockData = (crop.blockData as Ageable).apply { age = if (plot.x == 7) 0 else maximumAge }
            }
            world.getBlockAt(8, 67, 8).type = Material.STONE
            val unloaded = FarmPlotPosition(world.name, 96, 64, 8)
            val event = FarmSpecialIncidentState(plots = plots + unloaded, crop = "WHEAT")
            val runtime = f.runtime(FarmShiftState(
                phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.NIGHT_SHIFT, specialIncident = event,
                specialDamagedCrops = listOf(FarmCropDamage(plots.first(), "WHEAT")),
            ))
            FarmNightShiftEffects.targets(runtime, event) shouldBe listOf(Location(world, 6.5, 65.5, 8.5))
            world.isChunkLoaded(6, 0) shouldBe false
            world.getBlockAt(6, 65, 8).type = Material.AIR
            FarmNightShiftEffects.targets(runtime, event).size shouldBe 0

            // The incident planner can also choose a mature berry bush on ordinary soil.
            world.getBlockAt(6, 64, 8).type = Material.DIRT
            val bush = world.getBlockAt(6, 65, 8)
            bush.type = Material.SWEET_BERRY_BUSH
            bush.blockData = (bush.blockData as Ageable).apply { age = maximumAge }
            FarmNightShiftEffects.targets(runtime, event.copy(crop = "SWEET_BERRY_BUSH")) shouldBe
                listOf(Location(world, 6.5, 65.5, 8.5))
        } }
    }

    test("short glints converge on the catchable model and do not leave wandering fireflies") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val world = f.world
            val player = mockk<Player>(relaxUnitFun = true) {
                every { location } answers { Location(world, 8.5, 65.0, 8.5) }
                every { gameMode } returns GameMode.CREATIVE
                every { isDead } returns false
            }
            val near = Location(world, 9.5, 65.5, 8.5)
            val other = Location(world, 8.5, 66.5, 8.5)
            val far = Location(world, 56.5, 65.5, 8.5)
            world.gameTime = 0L
            FarmNightShiftEffects.fireflies(player, listOf(near, other, far))
            FarmNightShiftEffects.fireflies(player, emptyList())
            verify(exactly = 2) {
                player.spawnParticle(Particle.TRAIL, any<Location>(), 1, match<Particle.Trail> {
                    it.duration < 10 && it.target.x == near.x && it.target.y == near.y + FarmNightShiftEffects.GLOW_HEIGHT
                })
            }
            verify(exactly = 0) {
                player.spawnParticle(Particle.FIREFLY, near.x, near.y + 1.0, near.z, 1, 0.25, 0.1, 0.25, 0.0)
            }
            verify(exactly = 0) {
                player.spawnParticle(Particle.END_ROD, far.x, any<Double>(), far.z, 1, 0.08, 0.09, 0.08, 0.0)
            }
            world.gameTime = 10L
            FarmNightShiftEffects.fireflies(player, listOf(other))
            verify(exactly = 2) {
                player.spawnParticle(Particle.TRAIL, any<Location>(), 1, match<Particle.Trail> { it.target.x == other.x })
            }
            near.y shouldBe 65.5
        } }
    }

    test("a turning patrol carries its flame at the hand and only nearby players receive it") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val patrol = mockk<Monster> {
                every { location } answers { Location(f.world, 8.0, 65.0, 8.0) }
                every { bodyYaw } returnsMany listOf(0f, 90f)
                every { isLeftHanded } returns false
            }
            val near = mockk<Player>(relaxUnitFun = true) {
                every { world } returns f.world
                every { location } returns Location(f.world, 8.0, 65.0, 10.0)
            }
            val far = mockk<Player>(relaxUnitFun = true) {
                every { world } returns f.world
                every { location } returns Location(f.world, 50.0, 65.0, 10.0)
            }
            FarmNightShiftEffects.lantern(patrol, listOf(near, far), "LANTERN")
            FarmNightShiftEffects.lantern(patrol, listOf(near, far), "SOUL_LANTERN")
            verify(exactly = 1) {
                near.spawnParticle(Particle.SMALL_FLAME, match<Location> { it.x < 8 && it.z > 8 }, 1, 0.03, 0.04, 0.03, 0.0)
                near.spawnParticle(Particle.SOUL_FIRE_FLAME, match<Location> { it.x < 8 && it.z < 8 }, 1, 0.03, 0.04, 0.03, 0.0)
            }
            verify(exactly = 0) { far.spawnParticle(Particle.TRAIL, any<Location>(), 1, any<Particle.Trail>()) }
        } }
    }

    test("a single quiet ambient channel respects permissions, editing and repeated reconciliation") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val player = f.paper.addPlayer("NightListener")
            val other = f.paper.addPlayer("OtherListener")
            every { f.port.allowInteraction("farm-night-ambience:${player.uniqueId}", 12_000L) } returnsMany listOf(true, false)
            every { f.port.hasAccess(other, "farm.use") } returns false
            repeat(2) { FarmNightShiftEffects.ambience(listOf(player, other), f.port, "farm.use") }
            every { f.port.isAdminEditing(player) } returns true
            FarmNightShiftEffects.ambience(listOf(player), f.port, "farm.use")
            val heard = player.heardSounds.single { it.category == SoundCategory.AMBIENT }
            heard.sound shouldBe Sound.BLOCK_FIREFLY_BUSH_IDLE.key().value()
            (heard.volume < 0.35f) shouldBe true
            other.heardSounds.none { it.category == SoundCategory.AMBIENT } shouldBe true
        } }
    }
})
