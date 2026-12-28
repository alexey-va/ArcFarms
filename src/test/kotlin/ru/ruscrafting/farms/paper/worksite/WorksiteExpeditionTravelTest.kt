package ru.ruscrafting.farms.paper.worksite

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import ru.arc.core.TestTaskScheduler
import ru.ruscrafting.farms.paper.RuntimeTaskSupervisor
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario
import ru.ruscrafting.farms.persistence.FarmBurrowReturn
import ru.ruscrafting.farms.persistence.FarmBurrowReturnRepository
import org.bukkit.Location
import java.nio.file.Path

class WorksiteExpeditionTravelTest : FunSpec({
    test("entry rejection does not create a return or move the player") {
        requiredMockBukkitScenario {
            FarmIncidentScenarioFixture.open().use { scenario ->
                val player = scenario.paper.addPlayer("RejectedExpedition")
                val surface = Location(scenario.world, 12.5, 65.0, 12.5)
                player.teleport(surface.clone().add(40.0, 0.0, 0.0))
                val travel = travel(scenario)
                var entered = false
                travel.enter(request(player, surface, scenario.world.spawnLocation), onEntered = { entered = true }) { true }
                entered shouldBe false
                player.location.distanceSquared(surface) shouldBe 1_600.0
                FarmBurrowReturnRepository(scenario.plugin.dataFolder.toPath(), DIR).load(player.uniqueId) shouldBe null
            }
        }
    }

    test("a runner stays registered inside the working while the entrance write is pending") {
        requiredMockBukkitScenario {
            FarmIncidentScenarioFixture.open().use { scenario ->
                val player = scenario.paper.addPlayer("RunningMiner")
                val surface = Location(scenario.world, 12.5, 65.0, 12.5)
                val inside = surface.clone().add(7.0, 0.0, 0.0)
                player.teleport(surface)
                every { scenario.port.runSync(any(), any()) } answers { secondArg<() -> Unit>()(); true }
                val queued = scenario.deferCompute()
                val travel = travel(scenario)
                travel.enterOnFoot(request(player, surface, inside)) { player.location.x in 12.0..40.0 }
                player.teleport(inside)
                queued.removeAt(0)()
                travel.record(player)?.sequence shouldBe 4
                player.location shouldBe inside
                travel.quit(player)
                travel.recover(player)
                queued.removeAt(0)()
                player.location shouldBe surface
                queued.removeAt(0)()
                travel.retains(player) shouldBe false
                FarmBurrowReturnRepository(scenario.plugin.dataFolder.toPath(), DIR).load(player.uniqueId) shouldBe null
            }
        }
    }

    test("repeated entry is rejected while the first session is retained") {
        requiredMockBukkitScenario {
            FarmIncidentScenarioFixture.open().use { scenario ->
                val player = scenario.paper.addPlayer("RepeatedExpedition")
                val surface = Location(scenario.world, 12.5, 65.0, 12.5)
                player.teleport(surface)
                every { scenario.port.runSync(any(), any()) } answers { secondArg<() -> Unit>()(); true }
                val travel = travel(scenario)
                travel.enter(request(player, surface, scenario.world.spawnLocation)) { true }
                val before = travel.record(player)
                before?.sequence shouldBe 4
                travel.enter(request(player, surface, scenario.world.spawnLocation)) { true }
                travel.record(player) shouldBe before
            }
        }
    }

    test("entry acknowledgement happens only after the durable return and successful teleport") {
        requiredMockBukkitScenario {
            FarmIncidentScenarioFixture.open().use { scenario ->
                val player = scenario.paper.addPlayer("EnteredExpedition")
                every { scenario.port.runSync(any(), any()) } answers { secondArg<() -> Unit>()(); true }
                val asyncTasks = scenario.deferCompute()
                val surface = Location(scenario.world, 12.5, 65.0, 12.5)
                val destination = Location(scenario.world, 44.5, 65.0, 44.5)
                player.teleport(surface)
                val travel = travel(scenario)
                var acknowledged = false
                travel.enter(request(player, surface, destination), onEntered = {
                    player.location shouldBe destination
                    travel.retains(player) shouldBe true
                    FarmBurrowReturnRepository(scenario.plugin.dataFolder.toPath(), DIR).load(player.uniqueId)?.zoneId shouldBe "mine"
                    acknowledged = true
                }) { true }
                acknowledged shouldBe false
                player.location shouldBe surface
                FarmBurrowReturnRepository(scenario.plugin.dataFolder.toPath(), DIR).load(player.uniqueId) shouldBe null
                asyncTasks.size shouldBe 1
                asyncTasks.removeAt(0)()
                acknowledged shouldBe true
            }
        }
    }

    test("denied return keeps the durable escrow for recovery") {
        requiredMockBukkitScenario {
            FarmIncidentScenarioFixture.open().use { scenario ->
                val player = scenario.paper.addPlayer("DeniedReturn")
                val record = FarmBurrowReturn(player.uniqueId, "mine", 4, "missing_world", 1.0, 64.0, 1.0, 0f, 0f, 1L)
                val repository = FarmBurrowReturnRepository(scenario.plugin.dataFolder.toPath(), DIR)
                repository.commit(record)
                val travel = travel(scenario)
                travel.returnToSurface(player, record) shouldBe false
                repository.load(player.uniqueId) shouldBe record
            }
        }
    }

    test("stale sync callback clears pending but leaves durable escrow") {
        requiredMockBukkitScenario {
            FarmIncidentScenarioFixture.open().use { scenario ->
                val token = RuntimeTaskSupervisor(TestTaskScheduler()).apply { activate() }.token()
                every { scenario.port.lifecycleToken() } returns token
                every { scenario.port.runSync(any(), any()) } returns false
                val player = scenario.paper.addPlayer("StaleExpedition")
                val surface = Location(scenario.world, 12.5, 65.0, 12.5)
                player.teleport(surface)
                val travel = travel(scenario)
                travel.enter(request(player, surface, scenario.world.spawnLocation)) { true }
                travel.retains(player) shouldBe false
                FarmBurrowReturnRepository(scenario.plugin.dataFolder.toPath(), DIR).load(player.uniqueId)?.zoneId shouldBe "mine"
            }
        }
    }

    test("a recovery in flight blocks a new entry and preserves its old return") {
        requiredMockBukkitScenario {
            FarmIncidentScenarioFixture.open().use { scenario ->
                val player = scenario.paper.addPlayer("RecoveryEntryRace")
                val surface = Location(scenario.world, 12.5, 65.0, 12.5)
                player.teleport(surface)
                val old = FarmBurrowReturn(player.uniqueId, "mine", 3, scenario.world.name, 4.5, 64.0, 4.5, 0f, 0f, 1L)
                val repository = FarmBurrowReturnRepository(scenario.plugin.dataFolder.toPath(), DIR)
                repository.commit(old)
                val asyncTasks = scenario.deferCompute()
                every { scenario.port.runSync(any(), any()) } answers {
                    secondArg<() -> Unit>()()
                    true
                }
                val travel = travel(scenario)

                travel.recover(player)
                travel.recover(player)
                travel.busy(player) shouldBe true
                travel.retains(player) shouldBe false
                asyncTasks.size shouldBe 1
                travel.enter(request(player, surface, scenario.world.spawnLocation)) { true }
                asyncTasks.first()()

                travel.record(player) shouldBe null
                travel.retains(player) shouldBe false
                travel.busy(player) shouldBe false
                repository.load(player.uniqueId) shouldBe old
            }
        }
    }

    test("quit fences delayed recovery without losing the durable return") {
        requiredMockBukkitScenario {
            FarmIncidentScenarioFixture.open().use { scenario ->
                val player = scenario.paper.addPlayer("RecoveryQuitRace")
                val old = FarmBurrowReturn(player.uniqueId, "mine", 3, scenario.world.name, 4.5, 64.0, 4.5, 0f, 0f, 1L)
                val repository = FarmBurrowReturnRepository(scenario.plugin.dataFolder.toPath(), DIR)
                repository.commit(old)
                val asyncTasks = scenario.deferCompute()
                every { scenario.port.runSync(any(), any()) } answers {
                    secondArg<() -> Unit>()()
                    true
                }
                val travel = travel(scenario)

                travel.recover(player)
                travel.quit(player)
                asyncTasks.single()()

                travel.retains(player) shouldBe false
                travel.record(player) shouldBe null
                repository.load(player.uniqueId) shouldBe old
            }
        }
    }
}) {
    companion object {
        private val DIR = Path.of("data/recovery/test-expedition-returns")

        private fun travel(fixture: FarmIncidentScenarioFixture) = WorksiteExpeditionTravel(
            fixture.plugin, fixture.port, fixture.port, fixture.port, DIR,
        )

        private fun request(player: org.bukkit.entity.Player, surface: Location, destination: Location) =
            WorksiteExpeditionTravel.EntryRequest(player, "mine", 4, "arcfarms.mine", surface, destination)
    }
}
