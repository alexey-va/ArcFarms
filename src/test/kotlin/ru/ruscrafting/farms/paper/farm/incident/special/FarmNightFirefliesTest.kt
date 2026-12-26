package ru.ruscrafting.farms.paper.farm.incident.special

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.data.Ageable
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.domain.FarmCropDamage
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentEngine
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmNightFirefliesTest : FunSpec({
    test("a crouching Creative and Survival player share each catch once without breaking the crop") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val plots = listOf(5, 11).map { FarmPlotPosition(f.world.name, it, 64, 8) }
            val crops = plots.map { plot ->
                f.world.getBlockAt(plot.x, plot.y, plot.z).type = Material.FARMLAND
                f.world.getBlockAt(plot.x, 65, plot.z).apply {
                    type = Material.WHEAT
                    blockData = (blockData as Ageable).apply { age = maximumAge }
                }
            }
            val special = FarmSpecialIncidentState(plots = plots, crop = "WHEAT")
            val runtime = f.runtime(FarmShiftState(
                phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.NIGHT_SHIFT,
                specialIncident = special, incidentRequired = 2, orderId = "bakery_supply",
            ))
            val creative = f.paper.addPlayer("Sneaky")
            val survival = f.paper.addPlayer("Quiet")
            creative.gameMode = GameMode.CREATIVE
            survival.gameMode = GameMode.SURVIVAL
            val players = listOf(creative, survival)
            players.forEach { it.teleport(Location(f.world, 5.5, 65.0, 8.5)) }
            val settings = mockk<ArcFarmsConfig> {
                every { particles } returns false
                every { sounds } returns false
            }
            val scene = FarmNightFireflies(f.displays, f.port, FarmTransitionSink { target, result, _ ->
                result.accepted shouldBe true
                target.state = result.state
            })
            scene.sync(runtime, special, players)
            verify(exactly = 6) { f.displays.spawnBlock(any(), any()) }
            scene.update(runtime, players, settings)
            runtime.state.incidentProgress shouldBe 0
            players.forEach { it.isSneaking = true }
            scene.update(runtime, players, settings)
            runtime.state.incidentProgress shouldBe 1
            runtime.state.contributors shouldBe mapOf(creative.uniqueId to 1)
            runtime.state.specialIncident!!.plots shouldBe listOf(plots.last())
            scene.sync(runtime, runtime.state.specialIncident!!, players)
            scene.update(runtime, players, settings)
            verify(exactly = 6) { f.displays.spawnBlock(any(), any()) }

            survival.teleport(Location(f.world, 11.5, 65.0, 8.5))
            survival.gameMode = GameMode.SPECTATOR
            scene.update(runtime, players, settings)
            runtime.state.incidentProgress shouldBe 1
            survival.gameMode = GameMode.SURVIVAL
            survival.isSneaking = true
            every { f.port.hasAccess(survival, any()) } returns false
            scene.update(runtime, players, settings)
            runtime.state.incidentProgress shouldBe 1
            every { f.port.hasAccess(survival, any()) } returns true
            scene.update(runtime, players, settings)
            runtime.state.phase shouldBe FarmPhase.HARVESTING
            runtime.state.contributors shouldBe mapOf(creative.uniqueId to 1, survival.uniqueId to 1)
            runtime.state.specialDamagedCrops shouldBe emptyList()
            crops.map { it.type } shouldBe listOf(Material.WHEAT, Material.WHEAT)
            scene.cleanup()
        } }
    }

    test("upgrading a partly harvested night preserves old damage for recovery and prevents a second credit") {
        val plots = listOf(2, 8, 14).map { FarmPlotPosition("world", it, 64, 8) }
        val saved = FarmShiftState(
            phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.NIGHT_SHIFT,
            specialIncident = FarmSpecialIncidentState(plots = plots, crop = "WHEAT"),
            incidentRequired = 3, incidentProgress = 1,
            specialDamagedCrops = listOf(FarmCropDamage(plots.first(), "WHEAT")),
        )
        val player = java.util.UUID.randomUUID()
        FarmSpecialIncidentEngine.catchFirefly(saved, plots.first(), player).accepted shouldBe false
        FarmSpecialIncidentEngine.harvestSpecialCrop(
            saved, FarmIncidentType.NIGHT_SHIFT, FarmCropDamage(plots[1], "WHEAT"), player,
        ).accepted shouldBe false
        val second = FarmSpecialIncidentEngine.catchFirefly(saved, plots[1], player)
        second.state.incidentProgress shouldBe 2
        FarmSpecialIncidentEngine.catchFirefly(second.state, plots[1], player).accepted shouldBe false
        val complete = FarmSpecialIncidentEngine.catchFirefly(second.state, plots.last(), player)
        complete.state.phase shouldBe FarmPhase.HARVESTING
        complete.state.specialDamagedCrops shouldBe saved.specialDamagedCrops
        complete.state.contributors shouldBe mapOf(player to 2)
        complete.state.rewardMoneyBonusPercent shouldBe saved.rewardMoneyBonusPercent
    }

    test("night starts in two seconds even without patrol anchors and restores the player's own time") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val runtime = f.runtime(FarmShiftState())
            f.world.time = 6_000L
            val player = f.paper.addPlayer("EarlyBird")
            player.teleport(Location(f.world, 8.5, 65.0, 8.5))
            player.resetPlayerTime()
            val normalTime = player.playerTime
            player.setPlayerTime(6_000L, false)
            f.night.sync(runtime.settings.id, 12, runtime.region, listOf(player), 18_000L,
                emptyList(), f.barnPoint, runtime.settings.specialIncidents.copy(nightTimeTransitionSeconds = 2),
                particles = false)
            repeat(40) { f.night.updatePlayerTimes() }
            player.playerTime shouldBe 18_000L
            f.world.time shouldBe 6_000L
            f.night.clearZone(runtime.settings.id)
            repeat(40) { f.night.updatePlayerTimes() }
            player.playerTime shouldBe normalTime
        } }
    }
})
