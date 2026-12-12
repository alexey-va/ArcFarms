package ru.ruscrafting.farms.paper.mine.expedition

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.entity.Interaction
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionGenerator
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionMotion
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionPlacement
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionStage
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionState
import ru.ruscrafting.farms.paper.worksite.scene.WorksitePreparedScene
import java.util.concurrent.CompletableFuture

class MineExpeditionDriversTest : FunSpec({
    test("a click from shore never sends the crew away and losing the driver parks all passengers") {
        MockBukkitTestRuntime.open().use { paper ->
            val scene = paper.rideScene(MineExpeditionKind.DRILLING_ARK)
            val state = MineExpeditionState(scene.placement, MineExpeditionStage.ARK_FORK)
            val next = MineExpeditionMotion.advance(state, scene.plan).state
            val pending = CompletableFuture<Boolean>()
            var projects = 0
            val machine = MineExpeditionMachinery(paper.createSimplePlugin("RideGroup"), { _, _ ->
                if (++projects == 1) pending else CompletableFuture.completedFuture(true)
            })
            val drivers = MineExpeditionDrivers(machine)
            val scope = "mine:1:1"
            val deck = scene.station("ark_start")
            val driver = paper.server.addPlayer("Operator")
            val passenger = paper.server.addPlayer("Passenger")
            val group = listOf(driver, passenger)
            passenger.teleport(deck.clone().add(-3.0, 0.0, 0.0))
            driver.teleport(deck.clone().add(5.0, 0.0, 0.0))
            drivers.start(scope, scene, state, driver, 100L) shouldBe false
            machine.advance(scene, state, next, group, driver).getNow(null) shouldBe false
            projects shouldBe 0
            passenger.vehicle shouldBe null

            driver.teleport(deck.clone().add(3.0, 0.0, 0.0))
            drivers.start(scope, scene, state, driver, 200L) shouldBe true
            drivers.start(scope, scene, state, passenger, 201L) shouldBe false
            drivers[scope]?.playerId shouldBe driver.uniqueId
            val moving = machine.advance(scene, state, next, group, driver)
            moving.isDone shouldBe false
            group.forEach { machine.riding(scene, it) shouldBe true }
            drivers.release(driver)
            drivers[scope] shouldBe null
            group.forEach { it.vehicle shouldBe null }
            scene.world.entities.filterIsInstance<Interaction>() shouldBe emptyList()

            // Completing a stale projection must roll back. MockBukkit cannot move occupied seats.
            pending.complete(true)
            moving.getNow(null) shouldBe false
            projects shouldBe 2
            drivers.start(scope, scene, state, passenger, 300L) shouldBe true
            drivers.release(driver)
            drivers[scope]?.playerId shouldBe passenger.uniqueId
            drivers.release(passenger)
            machine.cleanup()
        }
    }

    test("a solo miner can take over a lift parked between stations on either journey") {
        MockBukkitTestRuntime.open().use { paper ->
            val scene = paper.rideScene(MineExpeditionKind.LAST_DESCENT)
            val player = paper.server.addPlayer("ReturnMiner")
            val machine = MineExpeditionMachinery(paper.createSimplePlugin("RideSolo"), { _, _ -> error("no projection") })
            val drivers = MineExpeditionDrivers(machine)
            val scope = "mine:1:1"
            for (stage in listOf(MineExpeditionStage.DESCENT_MIDDLE, MineExpeditionStage.DESCENT_BOTTOM,
                MineExpeditionStage.DESCENT_ENGINE)) {
                val state = MineExpeditionState(scene.placement, stage, motionStep = 12)
                val point = MineExpeditionPortalPolicy.descentArrival(scene.plan, state, driving = false)
                player.teleport(scene.at(point))
                drivers.start(scope, scene, state, player, 200L) shouldBe true
                drivers.release(player)
                drivers[scope] shouldBe null
            }
            machine.cleanup()
        }
    }
})

private fun MockBukkitTestRuntime.rideScene(kind: MineExpeditionKind): MineExpeditionScene {
    val world = server.addSimpleWorld("mine")
    val surface = Location(world, 0.5, 65.0, 0.5)
    val version = MineExpeditionGenerator.currentGeometryVersion(kind)
    val placement = MineExpeditionPlacement(world.name, 0, 60, 0, 71L, version)
    return MineExpeditionScene(MineExpeditionGenerator.plan(kind, 71L), placement, world, "mine", 1, 1, 1, surface,
        WorksitePreparedScene(world, "mine", 1, 1, surface, surface, surface, emptyList())
    ).also { it.refreshReady(building = false, complete = true) }
}
