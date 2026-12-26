package ru.ruscrafting.farms.paper.farm.incident.pest

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Interaction
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.LivingEntity
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPestNest
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.farm.FarmIncidentBedProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.incident.farmEventRouter
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.MockBukkitFarmBlockPassability
import ru.ruscrafting.farms.paper.fixtures.MockBukkitFarmMobDespawns
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario
import ru.ruscrafting.farms.paper.worksite.ServiceItemIdentity
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerReleaseReason
import ru.ruscrafting.farms.paper.worksite.WorksiteServiceItemController
import ru.ruscrafting.farms.paper.worksite.WorksiteServiceItemOwner
import java.util.Random
import java.util.UUID

class FarmPestInteractionMockBukkitTest : FunSpec({
    for (mode in listOf(GameMode.CREATIVE, GameMode.SURVIVAL)) {
        test("both mouse buttons shrink one live nest, keep its base and count only its last hit in $mode") {
            pestScenario(mode) {
                val hitbox = world.entities.filterIsInstance<Interaction>().single(controller::ownsNest)
                val display = world.entities.filterIsInstance<ItemDisplay>().single(controller::ownsNest)
                fun remaining(health: Int, width: Float) {
                    runtime.state.pestNests.single().health shouldBe health
                    hitbox.interactionWidth shouldBe width
                    display.transformation.scale.x shouldBe width
                    display.transformation.scale.y shouldBe hitbox.interactionHeight
                    display.transformation.translation.y shouldBe hitbox.interactionHeight / 2f
                    display.location.y shouldBe 64.9375
                }
                remaining(3, 2f)
                val attack = PrePlayerAttackEntityEvent(worker, hitbox, true)
                router.onSeederAttack(attack) shouldBe true
                attack.isCancelled shouldBe true
                remaining(2, 1.5f)
                router.onInteractEntity(PlayerInteractEntityEvent(worker, hitbox, EquipmentSlot.OFF_HAND))
                remaining(2, 1.5f)
                val click = PlayerInteractEntityEvent(worker, hitbox, EquipmentSlot.HAND)
                router.onInteractEntity(click)
                click.isCancelled shouldBe true
                controller.ensure(runtime)
                remaining(1, 1f)
                runtime.state.incidentProgress shouldBe 0
                router.onSeederAttack(PrePlayerAttackEntityEvent(worker, hitbox, true))
                router.onInteractEntity(click)
                runtime.state.incidentProgress shouldBe 1
                runtime.state.contributors shouldBe mapOf(worker.uniqueId to 1)
                runtime.state.pestNests.isEmpty() shouldBe true
                world.entities.none(controller::ownsNest) shouldBe true
            }
        }

        @Suppress("DEPRECATION")
        test("a direct sword hit is lethal only on an authorized live pest and cleanup keeps personal gear in $mode") {
            pestScenario(mode) {
                repeat(2) { controller.ensure(runtime) }
                val sword = worker.inventory.itemInMainHand
                sword.type shouldBe Material.IRON_SWORD
                val identity = requireNotNull(items.identity(sword))
                items.identities(worker) shouldBe listOf(identity)
                val pest = world.entities.filterIsInstance<LivingEntity>().single(controller::ownsPest)
                controller.locations(runtime) shouldBe listOf(pest.location)
                fun hit() = EntityDamageByEntityEvent(worker, pest, EntityDamageEvent.DamageCause.ENTITY_ATTACK, 0.5)
                    .also { router.onEntityDamage(it) }
                hit().damage shouldBe pest.health
                every { fixture.port.hasAccess(worker, any()) } returns false
                hit().isCancelled shouldBe true
                every { fixture.port.hasAccess(worker, any()) } returns true
                worker.inventory.setItem(3, ItemStack(Material.IRON_SWORD))
                worker.inventory.heldItemSlot = 4
                hit().damage shouldBe 0.5
                worker.inventory.heldItemSlot = 3
                hit().damage shouldBe pest.health
                controller.leaveZone(worker, runtime)
                items.identities(worker).isEmpty() shouldBe true
                worker.inventory.itemInMainHand.type shouldBe Material.IRON_SWORD
                controller.ensure(runtime)
                items.identities(worker) shouldBe listOf(identity)
                runtime.state = runtime.state.copy(phase = FarmPhase.HARVESTING, incidentType = null)
                controller.ensure(runtime)
                items.identities(worker).isEmpty() shouldBe true
                worker.inventory.contents.count { it?.type == Material.IRON_SWORD } shouldBe 1
                controller.locations(runtime).isEmpty() shouldBe true
            }
        }
    }

    test("old, duplicate, cancelled and unauthorized nest clicks cannot advance the objective") {
        pestScenario(GameMode.SURVIVAL) {
            val hitbox = world.entities.filterIsInstance<Interaction>().single(controller::ownsNest)
            val veto = PrePlayerAttackEntityEvent(worker, hitbox, true).apply { isCancelled = true }
            router.onSeederAttack(veto)
            every { fixture.port.allowInteraction(any(), any()) } returns false
            router.onInteractEntity(PlayerInteractEntityEvent(worker, hitbox, EquipmentSlot.HAND))
            every { fixture.port.allowInteraction(any(), any()) } returns true
            every { fixture.port.hasAccess(worker, any()) } returns false
            controller.hitNest(hitbox, worker, listOf(runtime))
            every { fixture.port.hasAccess(worker, any()) } returns true
            runtime.state = runtime.state.copy(sequence = runtime.state.sequence + 1)
            controller.hitNest(hitbox, worker, listOf(runtime))
            runtime.state.pestNests.single().health shouldBe 3
        }
    }
})

private fun pestScenario(mode: GameMode, body: PestField.() -> Unit) {
    requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { PestField(it, mode).body() } }
}

private class PestField(val fixture: FarmIncidentScenarioFixture, mode: GameMode) {
    val world = fixture.world
    val worker = fixture.paper.addPlayer("NestGuard").apply {
        gameMode = mode
        teleport(Location(fixture.world, 8.5, 65.0, 6.5))
    }
    private val plot = FarmPlotPosition(world.name, 8, 64, 8)
    val runtime = fixture.runtime(FarmShiftState(
        phase = FarmPhase.INCIDENT, sequence = 2L, placementSequence = 5L, orderId = "bakery_supply",
        incidentType = FarmIncidentType.PESTS, incidentRequired = 2, pestAlive = 1, pestNestsInitialized = true,
        pestNests = listOf(FarmPestNest(plot, health = 3, spawned = 1)),
    )).apply { settings = settings.copy(pestSpawnRadius = 0, pestMaxAlive = 1, pestSpawnsPerNest = 1) }
    val items = WorksiteServiceItemController(fixture.plugin, object : WorksiteServiceItemOwner {
        override fun isActive(identity: ServiceItemIdentity) = controller.isServiceItemActive(identity, listOf(runtime))
        override fun release(playerId: UUID, identity: ServiceItemIdentity, reason: WorksitePlayerReleaseReason) = Unit
    })
    private val config = mockk<ArcFarmsConfig>(relaxed = true)
    val controller: FarmPestIncident = FarmPestIncident(
        fixture.plugin, { config }, fixture.locale,
        ArcFarmsDebug({ false }) {}, fixture.port, fixture.port, fixture.port, fixture.port,
        mockk<FarmBlockLedger>(relaxed = true), mockk<FarmBlockRegistry>(relaxed = true),
        FarmIncidentBedProvider { emptySet() },
        FarmTransitionSink { target, result, _ -> if (result.accepted) target.state = result.state },
        Random(1L), items, MockBukkitFarmMobDespawns, MockBukkitFarmBlockPassability,
    )
    val router = farmEventRouter(fixture, runtime, pests = controller)

    init {
        world.getBlockAt(plot.x, plot.y, plot.z).type = Material.FARMLAND
        controller.ensure(runtime)
    }
}
