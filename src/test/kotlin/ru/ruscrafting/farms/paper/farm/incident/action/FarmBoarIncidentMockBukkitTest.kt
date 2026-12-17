package ru.ruscrafting.farms.paper.farm.incident.action

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.verify
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Hoglin
import org.bukkit.entity.Player
import org.bukkit.entity.memory.MemoryKey
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.EquipmentSlot
import org.mockbukkit.mockbukkit.entity.HoglinMock
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmBoarIncidentMockBukkitTest : FunSpec({
    for (mode in listOf(GameMode.SURVIVAL, GameMode.CREATIVE)) for (left in listOf(false, true)) {
        test("sneak ${if (left) "attack" else "use"} in $mode leads a real boar and only its arrival counts") {
            scenario {
                guide.gameMode = mode
                val contents = guide.inventory.contents.map { it?.clone() }
                controller.boarDestination(runtime, guide) shouldBe boar.location
                guide.isSneaking = true
                click(guide, left)
                click(guide, !left)
                guide.isSneaking = false
                guide.inventory.contents.toList() shouldBe contents
                boar.getMemory(MemoryKey.PACIFIED) shouldBe true
                controller.boarDestination(runtime, guide) shouldBe pen
                verify(exactly = 1) { fixture.port.sendActionBar(guide, MessageKey.FARM_BOAR_BREAKOUT_LURED, any()) }

                guide.teleport(pen)
                controller.update(runtime)
                fixture.raidNavigationMoves.last() shouldBe Triple(boar.uniqueId, pen, runtime.settings.careAnimalFollowSpeed)
                boar.target shouldBe null
                runtime.state.incidentProgress shouldBe 0
                val boundary = pen.clone().add(runtime.settings.animalDeliveryRadius, 0.0, 0.0)
                boar.teleport(boundary.clone().add(0.01, 0.0, 0.0))
                controller.update(runtime)
                runtime.state.incidentProgress shouldBe 0
                boar.teleport(boundary)
                controller.update(runtime)
                boar.isValid shouldBe false
                runtime.state.incidentProgress shouldBe 1
                runtime.state.contributors shouldBe mapOf(guide.uniqueId to 1)
                controller.update(runtime)
                fixture.transitions.size shouldBe 1
                controller.clear(runtime, "test")
                controller.boarDestination(runtime, guide) shouldBe null
            }
        }
    }

    test("a free boar at the gate and a remote, offhand, ordinary or unauthorized click cannot deliver") {
        scenario {
            boar.teleport(pen)
            controller.update(runtime)
            runtime.state.incidentProgress shouldBe 0
            guide.isSneaking = true
            click(guide, true)
            guide.teleport(pen.clone().add(0.0, 0.0, -2.0))
            controller.interact(PlayerInteractEntityEvent(guide, boar, EquipmentSlot.OFF_HAND)) shouldBe true
            guide.isSneaking = false
            click(guide, false)
            guide.isSneaking = true
            every { fixture.port.hasAccess(guide, any()) } returns false
            click(guide, true)
            every { fixture.port.hasAccess(guide, any()) } returns true
            every { fixture.port.isAdminEditing(guide) } returns true
            click(guide, false)
            every { fixture.port.isAdminEditing(guide) } returns false
            controller.update(runtime)
            boar.getMemory(MemoryKey.PACIFIED) shouldBe null
            runtime.state.incidentProgress shouldBe 0
            fixture.transitions.size shouldBe 0
        }
    }

    test("the first guide keeps the boar, leaving releases it and a superseded herd never credits") {
        scenario {
            val other = fixture.paper.addPlayer("SecondGuide")
            other.teleport(guide.location)
            guide.isSneaking = true
            other.isSneaking = true
            click(guide, true)
            click(other, false)
            controller.boarDestination(runtime, guide) shouldBe pen
            controller.boarDestination(runtime, other) shouldBe null
            controller.leaveZone(guide, runtime)
            boar.getMemory(MemoryKey.PACIFIED) shouldBe null
            controller.boarDestination(runtime, other) shouldBe boar.location
            click(other, false)
            controller.onQuit(other)
            boar.getMemory(MemoryKey.PACIFIED) shouldBe null
            click(guide, false)
            runtime.state = runtime.state.copy(placementSequence = runtime.state.placementSequence + 1)
            boar.teleport(pen)
            controller.update(runtime)
            boar.isValid shouldBe false
            fixture.transitions.size shouldBe 0
        }
    }

    test("a facing service shield and pen entry on the same update use one quota slot") {
        scenario {
            val blocker = fixture.paper.addPlayer("BoarShield")
            blocker.teleport(pen.clone().add(0.0, 0.0, -2.0))
            controller.ensure(runtime)
            blocker.inventory.itemInMainHand.type shouldBe Material.SHIELD
            blocker.isBlocking = true
            guide.isSneaking = true
            click(guide, false)
            guide.teleport(pen)
            boar.teleport(pen)
            controller.update(runtime)
            runtime.state.contributors shouldBe mapOf(blocker.uniqueId to 1)
            fixture.transitions.size shouldBe 1
            (blocker.velocity.z < 0.0) shouldBe true
            boar.isValid shouldBe false
        }
    }

    test("two guided arrivals at the last slot resume harvesting and award only one contribution") {
        scenario {
            runtime.state = runtime.state.copy(incidentRequired = 1)
            runtime.settings = runtime.settings.copy(boarBreakout = runtime.settings.boarBreakout.copy(activeBoars = 2))
            controller.ensure(runtime)
            val animals = fixture.world.entities.filterIsInstance<Hoglin>().filter(controller::owns)
            animals.size shouldBe 2
            guide.isSneaking = true
            for (animal in animals) {
                controller.interact(PlayerInteractEntityEvent(guide, animal, EquipmentSlot.HAND)) shouldBe true
                animal.getMemory(MemoryKey.PACIFIED) shouldBe true
                animal.teleport(pen)
            }
            guide.teleport(pen)
            controller.update(runtime)
            runtime.state.phase shouldBe FarmPhase.HARVESTING
            runtime.state.contributors shouldBe mapOf(guide.uniqueId to 1)
            fixture.transitions.size shouldBe 1
            controller.ensure(runtime)
            animals.all { !it.isValid } shouldBe true
            controller.boarDestination(runtime, guide) shouldBe null
        }
    }

    @Suppress("DEPRECATION")
    test("a guided hoglin cannot land its pending native attack and disengages when the guide leaves") {
        scenario {
            guide.isSneaking = true
            click(guide, false)
            val attack = EntityDamageByEntityEvent(boar, guide, EntityDamageEvent.DamageCause.ENTITY_ATTACK, 3.0)
            controller.onDamage(attack) shouldBe true
            attack.isCancelled shouldBe true
            guide.teleport(Location(fixture.world, 64.5, 65.0, 16.5))
            controller.update(runtime)
            boar.getMemory(MemoryKey.PACIFIED) shouldBe null
            controller.boarDestination(runtime, guide) shouldBe null
            fixture.transitions.size shouldBe 0
        }
    }

    test("a successful path with no movement releases at six seconds, restores the compass and permits another guide") {
        scenario {
            guide.isSneaking = true
            click(guide, true)
            guide.teleport(pen)
            repeat(23) { controller.update(runtime) }
            controller.boarDestination(runtime, guide) shouldBe pen
            controller.update(runtime)
            boar.getMemory(MemoryKey.PACIFIED) shouldBe null
            controller.boarDestination(runtime, guide) shouldBe boar.location
            fixture.transitions.size shouldBe 0
            verify(exactly = 1) { fixture.port.sendActionBar(guide, MessageKey.FARM_BOAR_BREAKOUT_REQUIRED, any()) }

            val other = fixture.paper.addPlayer("Rescuer")
            other.teleport(boar.location.add(0.0, 0.0, -2.0))
            other.isSneaking = true
            click(other, false)
            controller.boarDestination(runtime, other) shouldBe pen
            other.teleport(pen)
            boar.teleport(pen)
            controller.update(runtime)
            runtime.state.contributors shouldBe mapOf(other.uniqueId to 1)
        }
    }

    test("a route is lost only after eight consecutive rejections and a fresh guide gets a fresh budget") {
        scenario {
            val trail = FarmBoarTracks(fixture.displays, boar.location)
            trail.leader = guide.uniqueId
            repeat(7) { trail.lostRoute(boar.location, waiting = false, routed = false) shouldBe false }
            trail.lostRoute(boar.location, waiting = false, routed = true) shouldBe false
            repeat(7) { trail.lostRoute(boar.location, waiting = false, routed = false) shouldBe false }
            trail.lostRoute(boar.location, waiting = false, routed = false) shouldBe true
            trail.leader = null
            trail.leader = guide.uniqueId
            trail.lostRoute(boar.location, waiting = false, routed = false) shouldBe false
        }
    }

    test("waiting beside a guide and covering ground both keep the lead, even on a long detour") {
        scenario {
            guide.isSneaking = true
            click(guide, false)
            guide.teleport(boar.location.add(0.0, 0.0, -1.0))
            repeat(30) { controller.update(runtime) }
            controller.boarDestination(runtime, guide) shouldBe pen
            guide.teleport(pen)
            repeat(3) {
                repeat(20) { controller.update(runtime) }
                boar.teleport(boar.location.add(0.6, 0.0, 0.0))
            }
            controller.boarDestination(runtime, guide) shouldBe pen
            fixture.transitions.size shouldBe 0
        }
    }

    test("an unloaded pen gives a bearing without loading it and cannot accept a delivery") {
        scenario {
            val chunk = pen.chunk
            chunk.unload() shouldBe true
            guide.isSneaking = true
            click(guide, false)
            controller.update(runtime)
            controller.boarDestination(runtime, guide) shouldBe pen
            pen.isChunkLoaded shouldBe false
            fixture.raidNavigationMoves.last().second shouldBe guide.location
            fixture.transitions.size shouldBe 0
        }
    }

    test("moving hooves leave paired tracks with a fixed budget and standing still adds none") {
        scenario {
            (boar as HoglinMock).setOnGround(true)
            repeat(8) { i ->
                boar.teleport(Location(fixture.world, 17.5 + i, 65.0, 16.5))
                controller.update(runtime)
            }
            repeat(8) { controller.update(runtime) }
            verify(exactly = 12) { fixture.displays.spawnBlock(any(), any()) }
            fixture.world.getBlockAt(18, 64, 16).type shouldBe Material.STONE
            fixture.transitions.size shouldBe 0
        }
    }
})

private fun scenario(body: BoarField.() -> Unit) {
    requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { BoarField(it).body() } }
}

private class BoarField(val fixture: FarmIncidentScenarioFixture) {
    private val world = fixture.world
    private val point = FarmPointPosition(world.name, 16.5, 65.0, 16.5)
    private val gate = FarmPointPosition(world.name, 36.5, 65.0, 16.5)
    val pen = fixture.location(gate)
    val runtime = fixture.runtime(
        FarmShiftState(
            phase = FarmPhase.INCIDENT, sequence = 32, placementSequence = 5, orderId = "bakery_supply",
            incidentType = FarmIncidentType.BOAR_BREAKOUT, incidentRequired = 2,
            specialIncident = FarmSpecialIncidentState(
                points = listOf(point), plots = listOf(FarmPlotPosition(world.name, 16, 64, 16)),
            ),
        ),
    ).apply { settings = settings.copy(boarBreakout = settings.boarBreakout.copy(activeBoars = 1)) }
    val controller = fixture.actions(runtime, emptySet(), gate, gate)
    val guide = fixture.paper.addPlayer("BoarGuide").apply { teleport(fixture.location(point).add(0.0, 0.0, -2.0)) }
    val boar: Hoglin

    init {
        controller.ensure(runtime)
        boar = world.entities.filterIsInstance<Hoglin>().single(controller::owns)
    }

    @Suppress("DEPRECATION")
    fun click(player: Player, left: Boolean) {
        if (left) {
            val hit = EntityDamageByEntityEvent(player, boar, EntityDamageEvent.DamageCause.ENTITY_ATTACK, 1.0)
            controller.onDamage(hit) shouldBe true
            hit.isCancelled shouldBe true
        } else {
            val use = PlayerInteractEntityEvent(player, boar, EquipmentSlot.HAND).apply { isCancelled = true }
            controller.interact(use) shouldBe true
            use.isCancelled shouldBe true
        }
    }
}
