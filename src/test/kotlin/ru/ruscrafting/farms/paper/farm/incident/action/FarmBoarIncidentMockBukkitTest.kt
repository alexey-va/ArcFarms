package ru.ruscrafting.farms.paper.farm.incident.action

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.entity.Entity
import org.bukkit.entity.Hoglin
import org.bukkit.entity.memory.MemoryKey
import org.bukkit.event.Event
import org.bukkit.event.block.Action
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.HoglinMock
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.farm.admin.FarmWorldAdminService
import ru.ruscrafting.farms.paper.farm.incident.farmEventRouter
import ru.ruscrafting.farms.paper.farm.protection.FarmPlayerProtection
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmBoarIncidentMockBukkitTest : FunSpec({
    test("a charge across 100000 beds probes the same local cells without traversing the field") {
        scenario {
            val source = (0 until 400).flatMapTo(hashSetOf()) { x -> (0 until 250).map { z ->
                FarmPlotPosition(fixture.world.name, x, 64, z)
            } }
            var enumerations = 0
            var probes = 0
            val indexed = object : Set<FarmPlotPosition> by source {
                override fun iterator(): Iterator<FarmPlotPosition> = source.iterator().also { enumerations++ }
                override fun contains(element: FarmPlotPosition): Boolean = source.contains(element).also { probes++ }
            }
            val herd = (16..18).map { x -> Location(fixture.world, x + 0.5, 64.9375, 16.5) }
            val radius = 1.35
            var visits = 0
            val expected = herd.map { at ->
                indexed.filter { plot ->
                    visits++
                    val dx = plot.x + 0.5 - at.x
                    val dz = plot.z + 0.5 - at.z
                    dx * dx + dz * dz <= radius * radius
                }.toSet()
            }
            enumerations shouldBe 3
            visits shouldBe 300_000

            enumerations = 0
            herd.map { FarmBoarField.nearby(it, radius, indexed).toSet() } shouldBe expected
            enumerations shouldBe 0
            probes shouldBe 45
        }
    }

    for (mode in listOf(GameMode.SURVIVAL, GameMode.CREATIVE)) for (hand in listOf(EquipmentSlot.HAND, EquipmentSlot.OFF_HAND)) {
        test("a raised service shield in $hand in $mode repels a boar exactly once") {
            scenario {
                defender.gameMode = mode
                moveShield(hand)
                use(hand).isCancelled shouldBe false
                controller.update(runtime)
                runtime.state.incidentProgress shouldBe 0

                raiseShield(hand)
                controller.update(runtime)
                boar.isValid shouldBe false
                runtime.state.incidentProgress shouldBe 1
                runtime.state.contributors shouldBe mapOf(defender.uniqueId to 1)
                defender.velocity.z shouldBe (-runtime.settings.boarBreakout.shieldKnockbackHorizontal plusOrMinus 1.0e-9)
                defender.velocity.y shouldBe runtime.settings.boarBreakout.shieldKnockbackVertical
                lowerShield()
                controller.update(runtime)
                fixture.transitions.size shouldBe 1
            }
        }
    }

    @Suppress("DEPRECATION")
    test("ordinary and sneaking clicks or reaching receiving cannot advance or pacify a boar") {
        scenario {
            for (sneaking in listOf(false, true)) {
                defender.isSneaking = sneaking
                use(EquipmentSlot.HAND).isCancelled shouldBe false
                val hit = EntityDamageByEntityEvent(defender, boar, EntityDamageEvent.DamageCause.ENTITY_ATTACK, 1.0)
                router.onEntityDamage(hit)
                hit.isCancelled shouldBe true
                controller.update(runtime)
                runtime.state.incidentProgress shouldBe 0
            }
            moveShield(EquipmentSlot.OFF_HAND)
            defender.inventory.setItemInMainHand(ItemStack(Material.CRIMSON_FUNGUS))
            use(EquipmentSlot.HAND).isCancelled shouldBe true
            use(EquipmentSlot.OFF_HAND, veto = true).isCancelled shouldBe true
            defender.teleport(receiving)
            boar.teleport(receiving)
            controller.update(runtime)
            boar.getMemory(MemoryKey.PACIFIED) shouldBe null
            boar.target?.uniqueId shouldBe defender.uniqueId
            fixture.transitions.size shouldBe 0
            verify(exactly = 0) { fixture.displays.spawnItem(any(), any()) }

            val attack = EntityDamageByEntityEvent(boar, defender, EntityDamageEvent.DamageCause.ENTITY_ATTACK, 3.0)
            controller.onDamage(attack) shouldBe false
            attack.isCancelled shouldBe false
        }
    }

    test("a berry bush blocks harvesting but preserves shield use and an earlier item veto") {
        scenario {
            val bush = defender.location.block.getRelative(BlockFace.SOUTH).also { it.type = Material.SWEET_BERRY_BUSH }
            for (hand in listOf(EquipmentSlot.HAND, EquipmentSlot.OFF_HAND)) {
                moveShield(hand)
                for (veto in listOf(Event.Result.DEFAULT, Event.Result.DENY)) {
                    val click = PlayerInteractEvent(defender, Action.RIGHT_CLICK_BLOCK, defender.inventory.getItem(hand),
                        bush, BlockFace.NORTH, hand)
                    click.setUseItemInHand(veto)
                    router.onInteractLowest(click)
                    router.onInteract(click) shouldBe true
                    click.useInteractedBlock() shouldBe Event.Result.DENY
                    click.useItemInHand() shouldBe veto
                }
            }
            runtime.state.incidentProgress shouldBe 0
            bush.type shouldBe Material.SWEET_BERRY_BUSH
        }
    }

    test("service shield interception requires the raised service item, facing and reach") {
        scenario {
            val radius = runtime.settings.boarBreakout.interceptRadius
            defender.teleport(boar.location.add(0.0, 0.0, -(radius + 0.01)))
            raiseShield(EquipmentSlot.HAND)
            controller.update(runtime)
            runtime.state.incidentProgress shouldBe 0
            defender.teleport(boar.location.add(0.0, 0.0, -2.0).apply { yaw = 180f })
            raiseShield(EquipmentSlot.HAND)
            controller.update(runtime)
            runtime.state.incidentProgress shouldBe 0

            defender.teleport(boar.location.add(0.0, 0.0, -2.0).apply { yaw = 0f })
            lowerShield()
            moveShield(EquipmentSlot.OFF_HAND)
            defender.inventory.setItemInMainHand(ItemStack(Material.SHIELD))
            raiseShield(EquipmentSlot.HAND)
            controller.update(runtime)
            runtime.state.incidentProgress shouldBe 0

            raiseShield(EquipmentSlot.OFF_HAND)
            controller.update(runtime)
            runtime.state.incidentProgress shouldBe 1
        }
    }

    test("a solid wall prevents shield deflection until it is removed") {
        scenario {
            val wall = fixture.world.getBlockAt(16, 66, 15)
            wall.type = Material.STONE
            defender.sightBarrier = wall
            raiseShield(EquipmentSlot.HAND)
            controller.update(runtime)
            runtime.state.incidentProgress shouldBe 0
            boar.isValid shouldBe true

            wall.type = Material.AIR
            controller.update(runtime)
            runtime.state.incidentProgress shouldBe 1
            boar.isValid shouldBe false
        }
    }

    test("only an eligible participant inside the farm can deflect with its shield") {
        scenario {
            raiseShield(EquipmentSlot.HAND)
            every { fixture.port.hasAccess(defender, any()) } returns false
            controller.update(runtime)
            every { fixture.port.hasAccess(defender, any()) } returns true
            every { fixture.port.isAdminEditing(defender) } returns true
            controller.update(runtime)
            every { fixture.port.isAdminEditing(defender) } returns false
            defender.gameMode = GameMode.SPECTATOR
            controller.update(runtime)
            defender.gameMode = GameMode.SURVIVAL
            boar.teleport(Location(fixture.world, 62.5, 65.0, 16.5))
            defender.teleport(Location(fixture.world, 64.5, 65.0, 16.5, 90f, 0f))
            raiseShield(EquipmentSlot.HAND)
            controller.update(runtime)
            fixture.transitions.size shouldBe 0
            defender.teleport(Location(fixture.world, 60.5, 65.0, 16.5, -90f, 0f))
            raiseShield(EquipmentSlot.HAND)
            controller.update(runtime)
            runtime.state.incidentProgress shouldBe 1
        }
    }

    test("leaving the farm removes its shield and returning issues one replacement") {
        scenario {
            moveShield(EquipmentSlot.OFF_HAND)
            val serviceShield = defender.inventory.itemInOffHand.clone()
            val personalShield = ItemStack(Material.SHIELD)
            defender.inventory.setItemInMainHand(personalShield)
            val start = defender.location
            moveTo(Location(fixture.world, 64.5, 65.0, 16.5))
            defender.inventory.itemInOffHand.type.isAir shouldBe true
            defender.inventory.itemInMainHand shouldBe personalShield
            controller.update(runtime)
            defender.inventory.contents.count { it?.type == Material.SHIELD } shouldBe 1
            fixture.transitions.size shouldBe 0

            moveTo(start)
            repeat(2) { controller.ensure(runtime) }
            defender.inventory.contents.count { it == serviceShield } shouldBe 1
            defender.inventory.contents.count { it?.type == Material.SHIELD } shouldBe 2
            defender.inventory.itemInMainHand shouldBe personalShield
            controller.clear(runtime, "test")
            defender.inventory.contents.count { it?.type == Material.SHIELD } shouldBe 1
        }
    }

    test("a superseded herd retires its boar and shield, and its old shield cannot grant progress") {
        scenario {
            val oldShield = defender.inventory.itemInMainHand.clone()
            runtime.state = runtime.state.copy(placementSequence = runtime.state.placementSequence + 1)
            controller.ensure(runtime)
            boar.isValid shouldBe false
            defender.inventory.contents.none { it == oldShield } shouldBe true
            val current = fixture.world.entities.filterIsInstance<Hoglin>().single(controller::owns)
            moveShield(EquipmentSlot.OFF_HAND)
            defender.inventory.setItemInMainHand(oldShield)
            raiseShield(EquipmentSlot.HAND)
            controller.update(runtime)
            current.isValid shouldBe true
            fixture.transitions.size shouldBe 0
            raiseShield(EquipmentSlot.OFF_HAND)
            controller.update(runtime)
            runtime.state.incidentProgress shouldBe 1
        }
    }

    test("two boars at the last slot resume harvesting and award only one contribution") {
        scenario {
            runtime.state = runtime.state.copy(incidentRequired = 1)
            runtime.settings = runtime.settings.copy(boarBreakout = runtime.settings.boarBreakout.copy(activeBoars = 2))
            controller.ensure(runtime)
            val animals = fixture.world.entities.filterIsInstance<Hoglin>().filter(controller::owns)
            animals.size shouldBe 2
            raiseShield(EquipmentSlot.HAND)
            controller.update(runtime)
            runtime.state.phase shouldBe FarmPhase.HARVESTING
            runtime.state.contributors shouldBe mapOf(defender.uniqueId to 1)
            fixture.transitions.size shouldBe 1
            controller.ensure(runtime)
            animals.all { !it.isValid } shouldBe true
            defender.inventory.itemInMainHand.type.isAir shouldBe true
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
    private val receivingPoint = FarmPointPosition(world.name, 36.5, 65.0, 16.5)
    val receiving = fixture.location(receivingPoint)
    val runtime = fixture.runtime(
        FarmShiftState(
            phase = FarmPhase.INCIDENT, sequence = 32, placementSequence = 5, orderId = "bakery_supply",
            incidentType = FarmIncidentType.BOAR_BREAKOUT, incidentRequired = 2,
            specialIncident = FarmSpecialIncidentState(
                points = listOf(point), plots = listOf(FarmPlotPosition(world.name, 16, 64, 16)),
            ),
        ),
    ).apply { settings = settings.copy(boarBreakout = settings.boarBreakout.copy(activeBoars = 1)) }
    val controller = fixture.actions(runtime, emptySet(), receivingPoint, receivingPoint)
    val defender = ShieldPlayer(fixture.paper.server).apply {
        fixture.paper.server.addPlayer(this)
        teleport(fixture.location(point).add(0.0, 0.0, -2.0))
    }
    private val admin = mockk<FarmWorldAdminService>(relaxed = true)
    val router = farmEventRouter(fixture, runtime, worldAdmin = admin, actionIncidents = controller)
    private val protection = FarmPlayerProtection({ listOf(runtime) }, admin)
    val boar: Hoglin
    init {
        controller.ensure(runtime)
        boar = world.entities.filterIsInstance<Hoglin>().single(controller::owns)
    }

    fun moveShield(hand: EquipmentSlot) {
        defender.inventory.itemInMainHand.type shouldBe Material.SHIELD
        if (hand == EquipmentSlot.OFF_HAND) {
            defender.inventory.setItemInOffHand(defender.inventory.itemInMainHand)
            defender.inventory.setItemInMainHand(ItemStack(Material.AIR))
        }
    }

    fun raiseShield(hand: EquipmentSlot) = defender.raiseShield(hand)

    fun lowerShield() = defender.lowerShield()

    fun use(hand: EquipmentSlot, veto: Boolean = false): PlayerInteractEntityEvent =
        PlayerInteractEntityEvent(defender, boar, hand).apply {
            isCancelled = veto
            protection.onUseEntity(this)
            router.onInteractEntityLowest(this)
            router.onInteractEntity(this)
        }

    fun moveTo(destination: Location) {
        val from = defender.location
        defender.teleport(destination)
        router.onMove(PlayerMoveEvent(defender, from, destination))
    }
}

/** MockBukkit's startUsingItem reads mob equipment instead of the player's inventory. */
private class ShieldPlayer(server: ServerMock) : PlayerMock(server, "BoarDefender") {
    private var raisedItem = ItemStack(Material.AIR)
    private var raisedHand = EquipmentSlot.HAND
    // The pinned MockBukkit does not trace visibility. The fixture supplies the intervening solid cell.
    var sightBarrier: Block? = null

    override fun hasLineOfSight(other: Entity): Boolean = sightBarrier?.type?.isOccluding != true

    override fun getActiveItem(): ItemStack = raisedItem.clone()

    override fun getActiveItemHand(): EquipmentSlot = raisedHand

    fun raiseShield(hand: EquipmentSlot) {
        raisedHand = hand
        raisedItem = inventory.getItem(hand).clone()
        isBlocking = true
    }

    fun lowerShield() {
        raisedItem = ItemStack(Material.AIR)
        isBlocking = false
    }
}
