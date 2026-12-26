package ru.ruscrafting.farms.paper.farm.incident.special

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.data.Ageable
import org.bukkit.entity.Entity
import org.bukkit.entity.Interaction
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.EquipmentSlot
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.domain.FarmCropDamage
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentEngine
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.incident.farmEventRouter
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmNightFirefliesTest : FunSpec({
    test("walking without sneak shares each catch once without breaking the crop") {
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
            runtime.state.incidentProgress shouldBe 1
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
            every { f.port.hasAccess(survival, any()) } returns false
            scene.update(runtime, players, settings)
            runtime.state.incidentProgress shouldBe 1
            every { f.port.hasAccess(survival, any()) } returns true
            every { f.port.isAdminInspecting(survival) } returns true
            scene.update(runtime, players, settings)
            runtime.state.incidentProgress shouldBe 1
            every { f.port.isAdminInspecting(survival) } returns false
            scene.update(runtime, players, settings)
            runtime.state.phase shouldBe FarmPhase.HARVESTING
            runtime.state.contributors shouldBe mapOf(creative.uniqueId to 1, survival.uniqueId to 1)
            runtime.state.specialDamagedCrops shouldBe emptyList()
            crops.map { it.type } shouldBe listOf(Material.WHEAT, Material.WHEAT)
            scene.cleanup()
            f.world.entities.filterIsInstance<Interaction>() shouldBe emptyList()
        } }
    }

    for (mode in listOf(GameMode.CREATIVE, GameMode.SURVIVAL)) {
        test("night hitboxes accept left and right once, reject stale input, and clear the surplus in $mode") {
            requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
                val plots = plantNightField(f).take(4)
                val runtime = f.runtime(FarmShiftState(
                    phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.NIGHT_SHIFT,
                    specialIncident = FarmSpecialIncidentState(plots = plots),
                    incidentRequired = 3, orderId = "bakery_supply",
                ))
                val player = FireflyPlayer(f.paper.server).apply {
                    f.paper.server.addPlayer(this)
                    gameMode = mode
                }
                fun approach(i: Int, distance: Double = 2.5) {
                    val plot = plots[i]
                    player.teleport(Location(f.world, plot.x + 0.5, 65.0, plot.z + 0.5 - distance))
                }
                approach(0)
                val controller = f.channels(runtime, plots, f.barnPoint)
                val router = farmEventRouter(f, runtime, special = controller)
                controller.ensure(runtime)
                fun targets() = f.world.entities.filterIsInstance<Interaction>().sortedBy { it.location.blockX }
                val hits = targets()
                hits.size shouldBe 4
                hits.all { it.isResponsive && !it.isPersistent } shouldBe true
                fun click(i: Int, hand: EquipmentSlot = EquipmentSlot.HAND, veto: Boolean = false) =
                    PlayerInteractEntityEvent(player, hits[i], hand).apply {
                        isCancelled = veto
                        router.onInteractEntityLowest(this)
                        router.onInteractEntity(this)
                    }
                click(0, EquipmentSlot.OFF_HAND)
                click(0, veto = true)
                click(3)
                player.obstructed = true
                click(0)
                player.obstructed = false
                every { f.port.hasAccess(player, any()) } returns false
                click(0)
                every { f.port.hasAccess(player, any()) } returns true
                router.onSeederAttack(PrePlayerAttackEntityEvent(player, hits[0], true).apply { isCancelled = true })
                router.onSeederAttack(PrePlayerAttackEntityEvent(player, hits[0], false))
                controller.updateLights(runtime)
                runtime.state.incidentProgress shouldBe 0
                val attack = PrePlayerAttackEntityEvent(player, hits[0], true)
                router.onSeederAttack(attack) shouldBe true
                attack.isCancelled shouldBe true
                click(0)
                approach(0, 0.0)
                controller.updateLights(runtime)
                runtime.state.incidentProgress shouldBe 1
                targets().size shouldBe 3
                approach(1)
                click(1).isCancelled shouldBe true
                click(1)
                runtime.state.incidentProgress shouldBe 2
                approach(2)
                runtime.state = runtime.state.copy(placementSequence = runtime.state.placementSequence + 1)
                click(2)
                runtime.state.incidentProgress shouldBe 2
                controller.ensure(runtime)
                click(2)
                runtime.state.incidentProgress shouldBe 2
                approach(2, 0.0)
                controller.updateLights(runtime)
                runtime.state.phase shouldBe FarmPhase.HARVESTING
                targets().size shouldBe 0
                runtime.state.contributors shouldBe mapOf(player.uniqueId to 3)
                f.transitions.size shouldBe 3
                plots.all { f.world.getBlockAt(it.x, 65, it.z).type == Material.WHEAT } shouldBe true
            } }
        }
    }

    test("the night starts with 12 solo or 24 in a group, capped by the field and fixed on resume") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val plots = plantNightField(f)
            fun start(field: List<FarmPlotPosition>) = f.runtime(FarmShiftState(
                phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.NIGHT_SHIFT, orderId = "bakery_supply",
            )).also { runtime ->
                f.channels(runtime, field, f.barnPoint).initialize(runtime, FarmIncidentType.NIGHT_SHIFT) shouldBe
                    FarmIncidentType.NIGHT_SHIFT
            }
            val worker = f.paper.addPlayer("Solo")
            val friend = f.paper.addPlayer("Visitor")
            listOf(worker, friend).forEach { it.teleport(Location(f.world, 6.5, 65.0, 5.5)) }
            friend.gameMode = GameMode.SPECTATOR
            val solo = start(plots)
            solo.state.incidentRequired shouldBe 12
            solo.state.specialIncident!!.plots.size shouldBe plots.size
            start(plots.take(5)).state.incidentRequired shouldBe 5
            friend.gameMode = GameMode.SURVIVAL
            every { f.port.isAdminEditing(friend) } returns true
            start(plots).state.incidentRequired shouldBe 12
            every { f.port.isAdminEditing(friend) } returns false
            every { f.port.isAdminInspecting(friend) } returns true
            start(plots).state.incidentRequired shouldBe 12
            every { f.port.isAdminInspecting(friend) } returns false
            val group = start(plots)
            group.state.incidentRequired shouldBe 24
            val caught = solo.state.specialIncident!!.plots.first()
            solo.state = FarmSpecialIncidentEngine.catchFirefly(solo.state, caught, worker.uniqueId).state
            val saved = f.persistAndReload(solo)
            f.channels(saved, plots, f.barnPoint).initialize(saved, FarmIncidentType.NIGHT_SHIFT)
            saved.state.incidentRequired shouldBe 12
            saved.state.incidentProgress shouldBe 1
            FarmSpecialIncidentEngine.catchFirefly(saved.state, caught, friend.uniqueId).accepted shouldBe false
            friend.gameMode = GameMode.SPECTATOR
            val team = f.persistAndReload(group)
            f.channels(team, plots, f.barnPoint).initialize(team, FarmIncidentType.NIGHT_SHIFT)
            team.state.incidentRequired shouldBe 24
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

private fun plantNightField(f: FarmIncidentScenarioFixture) = List(25) { i ->
    val plot = FarmPlotPosition(f.world.name, 5 + 7 * (i % 5), 64, 8 + 7 * (i / 5))
    f.world.getBlockAt(plot.x, plot.y, plot.z).type = Material.FARMLAND
    f.world.getBlockAt(plot.x, 65, plot.z).apply {
        type = Material.WHEAT
        blockData = (blockData as Ageable).apply { age = maximumAge }
    }
    plot
}

/** The pinned MockBukkit does not trace entity sight. */
private class FireflyPlayer(server: ServerMock) : PlayerMock(server, "GlowCatcher") {
    var obstructed = false
    override fun hasLineOfSight(other: Entity): Boolean = !obstructed
}
