package ru.ruscrafting.farms.paper.farm

import ru.ruscrafting.farms.domain.FarmCareType

import ru.ruscrafting.farms.paper.farm.incident.greenhouse.FarmHellGreenhouseIncident

import io.papermc.paper.event.entity.EntityLoadCrossbowEvent
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.event.Event
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockDropItemEvent
import org.bukkit.event.block.BlockBurnEvent
import org.bukkit.event.block.BlockIgniteEvent
import org.bukkit.event.block.BlockFadeEvent
import org.bukkit.event.block.BlockFromToEvent
import org.bukkit.event.block.BlockGrowEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.block.BlockSpreadEvent
import org.bukkit.event.block.MoistureChangeEvent
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityTargetLivingEntityEvent
import org.bukkit.event.entity.EntityDismountEvent
import org.bukkit.event.entity.EntityShootBowEvent
import org.bukkit.event.entity.ProjectileHitEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerFishEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.vehicle.VehicleEnterEvent
import org.bukkit.inventory.EquipmentSlot
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.FarmAdminEdit
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmShiftEngine
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.FarmGroundSpreadPolicy
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.FarmServiceInventoryPolicy
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerReleaseReason
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.WorldEditToolGuard
import ru.ruscrafting.farms.paper.farm.admin.FarmWorldAdminService
import ru.ruscrafting.farms.paper.farm.admin.FarmRouteAdminService
import ru.ruscrafting.farms.paper.farm.care.FarmCareController
import ru.ruscrafting.farms.paper.farm.protection.protectsFarmTerrain
import ru.ruscrafting.farms.paper.farm.delivery.FarmDeliveryController
import ru.ruscrafting.farms.paper.farm.enterprise.FarmEnterprisePort
import ru.ruscrafting.farms.paper.farm.field.FarmFieldController
import ru.ruscrafting.farms.paper.farm.field.intersectsChannel
import ru.ruscrafting.farms.paper.farm.harvest.FarmHarvestController
import ru.ruscrafting.farms.paper.farm.incident.drought.FarmDroughtIncident
import ru.ruscrafting.farms.paper.farm.incident.bird.FarmBirdIncident
import ru.ruscrafting.farms.paper.farm.incident.pest.FarmPestIncident
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController
import ru.ruscrafting.farms.paper.farm.incident.route.FarmFoodDeliveryIncident
import ru.ruscrafting.farms.paper.farm.incident.processing.FarmProcessingIncident
import ru.ruscrafting.farms.paper.farm.incident.fire.FarmBarnFireIncident
import ru.ruscrafting.farms.paper.farm.incident.frost.FarmFrostIncident
import ru.ruscrafting.farms.paper.farm.incident.action.FarmActionIncidentController
import ru.ruscrafting.farms.paper.farm.presentation.FarmHudController
import ru.ruscrafting.farms.paper.farm.perk.FarmPerkController
import ru.ruscrafting.farms.paper.farm.recovery.FarmFixedCropRecoveryController
import ru.ruscrafting.farms.paper.farm.scene.FarmContractSceneController
import ru.ruscrafting.farms.paper.farm.supply.FarmSupplyController
import ru.ruscrafting.farms.paper.farm.supply.FarmSupplyKind
import ru.ruscrafting.farms.paper.toFarmPlotPosition
import java.util.concurrent.CompletableFuture

/** Thin, capability-oriented Paper listener router for farm-owned interactions. */
internal class FarmEventRouter(
    private val locale: ArcFarmsLocale,
    private val debug: ArcFarmsDebug,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val state: WorksiteStatePort,
    private val runtimes: () -> Collection<FarmRuntime>,
    private val worldAdmin: FarmWorldAdminService,
    private val ledger: FarmBlockLedger,
    private val registry: FarmBlockRegistry,
    private val fixedCrops: FarmFixedCropRecoveryController,
    private val field: FarmFieldController,
    private val care: FarmCareController,
    private val drought: FarmDroughtIncident,
    private val pests: FarmPestIncident,
    private val birds: FarmBirdIncident,
    private val foodDelivery: FarmFoodDeliveryIncident,
    private val routeAdmin: FarmRouteAdminService,
    private val perks: FarmPerkController,
    private val special: FarmSpecialIncidentController,
    private val processing: FarmProcessingIncident,
    private val barnFire: FarmBarnFireIncident,
    private val frost: FarmFrostIncident,
    private val greenhouse: FarmHellGreenhouseIncident,
    private val actionIncidents: FarmActionIncidentController,
    private val delivery: FarmDeliveryController,
    private val enterprise: FarmEnterprisePort,
    private val supplies: FarmSupplyController,
    private val scene: FarmContractSceneController,
    private val harvest: FarmHarvestController,
    private val hud: FarmHudController,
    private val transitions: FarmTransitionSink,
    private val shiftStartPending: (String) -> Boolean,
    private val persistAsync: () -> CompletableFuture<Unit>,
    private val clock: () -> Long,
) {
    fun onBreakLowest(event: BlockBreakEvent) {
        if (farmAt(event.block.location) != null && WorldEditToolGuard.ownsInteraction(event.player, event.player.inventory.itemInMainHand)) {
            event.isCancelled = true
            return
        }
        if (worldAdmin.isInspecting(event.player)) {
            event.isCancelled = true
            worldAdmin.inspect(event.player, event.block)
            return
        }
        if (worldAdmin.isEditing(event.player)) return
        if (farmAt(event.block.location) != null) event.isCancelled = true
    }

    fun onBreakHigh(event: BlockBreakEvent): Boolean {
        if (farmAt(event.block.location) != null && WorldEditToolGuard.ownsInteraction(event.player, event.player.inventory.itemInMainHand)) {
            event.isCancelled = true
            return true
        }
        if (worldAdmin.isInspecting(event.player)) {
            event.isCancelled = true
            return true
        }
        if (worldAdmin.isEditing(event.player)) {
            if (farmAt(event.block.location) == null) return false
            if (!event.isCancelled) handleAdminBreak(event)
            return true
        }
        farmAt(event.block.location)?.let { runtime ->
            if (!inside(runtime, event.player)) {
                event.isCancelled = true
                return true
            }
            if (shiftStartPending(runtime.settings.id)) {
                event.isCancelled = true
                worldAdmin.remindEdit(event.player)
                return true
            }
            state.traceBlockBreak(event, ActivityKind.FARM, runtime.settings.id)
            event.isCancelled = true
            if (!special.handleChannelBreak(runtime, event.player, event.block) &&
                !special.handleCropBreak(runtime, event.player, event.block)
            ) {
                harvest.onBreak(event, runtime)
                // Accepted harvests suppress drops, including cancelled durable fixed-crop commits.
                if (event.isCancelled && event.isDropItems) worldAdmin.remindEdit(event.player)
            }
            return true
        }
        return false
    }

    fun onBlockDrop(event: BlockDropItemEvent) {
        farmAt(event.blockState.location)?.takeUnless { shiftStartPending(it.settings.id) }
            ?.let { harvest.onBlockDrop(event, it) }
    }

    // A berry bush must not consume the block action or suppress a raised shield.
    // Preserve any item veto from a different listener.
    private fun shieldUse(event: PlayerInteractEvent, runtime: FarmRuntime): Boolean {
        if (runtime.state.incidentType != FarmIncidentType.BOAR_BREAKOUT || runtime.state.phase != FarmPhase.INCIDENT ||
            event.action != Action.RIGHT_CLICK_BLOCK || event.item?.type != Material.SHIELD
        ) return false
        event.setUseInteractedBlock(Event.Result.DENY)
        return true
    }

    fun onInteractLowest(event: PlayerInteractEvent) {
        if (WorldEditToolGuard.ownsInteraction(event.player, event.item)) return
        if (worldAdmin.isInspecting(event.player)) {
            val clicked = event.clickedBlock ?: return
            if (event.action != Action.PHYSICAL && (event.hand == null || event.hand == EquipmentSlot.HAND)) {
                deny(event)
                worldAdmin.inspect(event.player, clicked)
            }
            return
        }
        if (worldAdmin.isEditing(event.player)) return
        val clicked = event.clickedBlock ?: return
        val runtime = farmAt(clicked.location) ?: return
        if (shiftStartPending(runtime.settings.id)) {
            deny(event)
            return
        }
        if (shieldUse(event, runtime)) return
        if (event.action == Action.PHYSICAL && clicked.type == Material.FARMLAND) {
            deny(event)
            return
        }
        if (event.hand != EquipmentSlot.HAND || event.action != Action.RIGHT_CLICK_BLOCK) return
        val item = event.player.inventory.itemInMainHand
        val owned = (clicked.type == Material.SWEET_BERRY_BUSH && clicked.type.name in runtime.settings.crops) ||
            supplies.isServiceItem(item) ||
            foodDelivery.ownsServiceItem(item) ||
            frost.isServiceItem(item) || frost.protects(clicked.location) ||
            (runtime.state.phase == FarmPhase.PREPARATION && MaterialRules.isHoe(item)) ||
            (runtime.state.phase == FarmPhase.PLANTING && MaterialRules.cropForSeed(item) != null) ||
            drought.ownsInteraction(runtime, item.type)
        if (owned) deny(event)
    }

    // A seated player can swing without targeting a block. Both paths share the same mark cooldown.
    fun onSwing(event: org.bukkit.event.player.PlayerAnimationEvent): Boolean {
        val player = event.player
        if (event.isCancelled || event.animationType != org.bukkit.event.player.PlayerAnimationType.ARM_SWING ||
            player.vehicle !is org.bukkit.entity.Interaction || worldAdmin.isInspecting(player) || worldAdmin.isEditing(player) ||
            WorldEditToolGuard.ownsInteraction(player, player.inventory.itemInMainHand)
        ) return false
        return care.markSeederPlot(player, null)
    }

    fun onInteract(event: PlayerInteractEvent): Boolean {
        if (WorldEditToolGuard.ownsInteraction(event.player, event.item)) return true
        if (worldAdmin.isInspecting(event.player)) {
            if (event.clickedBlock != null && event.action != Action.PHYSICAL) deny(event)
            return true
        }
        if (worldAdmin.isEditing(event.player)) {
            return event.clickedBlock?.location?.let(::farmAt) != null
        }
        val clickedFarm = event.clickedBlock?.location?.let(::farmAt)
        if (clickedFarm != null && !inside(clickedFarm, event.player)) {
            deny(event)
            return true
        }
        if (clickedFarm != null && shieldUse(event, clickedFarm)) return true
        if (event.hand == EquipmentSlot.HAND && event.action != Action.PHYSICAL &&
            care.markSeederPlot(event.player, event.clickedBlock)
        ) {
            deny(event)
            return true
        }
        if (event.hand == EquipmentSlot.HAND && event.action == Action.LEFT_CLICK_BLOCK) {
            val clicked = event.clickedBlock ?: return false
            val runtime = clickedFarm ?: return false
            if (shiftStartPending(runtime.settings.id)) {
                deny(event)
                return true
            }
            if (special.handleGiantCropHit(runtime, event.player, clicked)) {
                deny(event)
                return true
            }
            if (harvest.onFixedCropHit(runtime, event.player, clicked)) {
                deny(event)
                return true
            }
        }
        if (actionIncidents.interact(event)) return true
        if (foodDelivery.onInteract(event, runtimes())) return true
        supplies.serviceItemZone(event.player.inventory.itemInMainHand, FarmSupplyKind.FIRE)?.let { zoneId ->
            val runtime = runtimes().firstOrNull { it.settings.id == zoneId }
            if (runtime != null && barnFire.spray(event, runtime)) return true
            event.isCancelled = true
            runtime?.let { hud.taskHint(event.player, it, "service_item_wrong_phase") }
            return true
        }
        if (event.action == Action.PHYSICAL) {
            val clicked = event.clickedBlock ?: return false
            val handled = clicked.type == Material.FARMLAND && farmAt(clicked.location) != null
            if (handled) event.isCancelled = true
            return handled
        }
        if (event.hand != EquipmentSlot.HAND || event.action != Action.RIGHT_CLICK_BLOCK) return false
        val clicked = event.clickedBlock ?: return false
        val player = event.player
        clickedFarm?.let { runtime ->
            if (shiftStartPending(runtime.settings.id)) {
                deny(event)
                return true
            }
            if (special.handleGiantCropHit(runtime, player, clicked)) {
                deny(event)
                return true
            }
            if (drought.handleInteraction(event, runtime) || field.handleInteraction(event, runtime, clicked, player)) return true
        }
        clickedFarm?.takeIf {
            clicked.type == Material.SWEET_BERRY_BUSH && clicked.type.name in it.settings.crops
        }?.let { runtime ->
            event.isCancelled = true
            if (!special.handleCropBreak(runtime, player, clicked)) harvest.onInteract(event, runtime, clicked)
            return true
        }
        clickedFarm?.takeIf { supplies.isServiceItem(player.inventory.itemInMainHand) }?.let { runtime ->
            event.isCancelled = true
            hud.taskHint(player, runtime, "service_item_wrong_phase")
            return true
        }
        return false
    }

    fun onBlockFromTo(event: BlockFromToEvent) {
        val source = farmAt(event.block.location)
        if (source != null && drought.ownsFlow(source, event.block)) {
            drought.onFlow(event, source)
        } else if (protected(event.block.location) || protected(event.toBlock.location)) event.isCancelled = true
    }

    // A fractional step can cross the illuminated threshold without changing block.
    fun onPortalStep(event: PlayerMoveEvent): Boolean {
        if (worldAdmin.isEditing(event.player)) return false
        return actionIncidents.enterPortal(event.player, event.to, event.from) ||
            foodDelivery.enterPortal(event.player, event.to, event.from)
    }

    fun onMove(event: PlayerMoveEvent): Boolean {
        routeAdmin.onMove(event)
        care.onMove(event)
        val destination = event.to
        if (event.from.world == destination.world && event.from.blockX == destination.blockX &&
            event.from.blockY == destination.blockY && event.from.blockZ == destination.blockZ
        ) return false
        val player = event.player
        if (onPortalStep(event)) return true
        val from = farmAt(event.from)
        val to = farmAt(destination)
        val routeRuntime = foodDelivery.participantRuntime(player, runtimes()) ?: actionIncidents.participantRuntime(player)
        if (from != null && from !== to) {
            if (!greenhouse.contains(from, destination)) greenhouse.releasePlayer(player.uniqueId, listOf(from))
            supplies.removeServiceItems(player, from.settings.id, "left_zone")
            frost.clearPlayer(player, "left_zone")
            care.releasePlayer(player, "left_zone")
            special.leaveZone(player, from)
            actionIncidents.leaveZone(player, from)
            pests.leaveZone(player, from)
            if (routeRuntime == null) hud.removePlayer(player, "left_zone")
        }
        if (to != null && from !== to) hud.enter(player, to)
        if (from !== to) hud.syncMusic(player, to ?: routeRuntime, clock())
        delivery.moveCarried(runtimes(), player, destination)
        frost.onMove(player, to)
        return from != null || to != null || routeRuntime != null
    }

    fun retainOnTeleport(player: Player, destination: org.bukkit.Location): Boolean =
        care.isAuthorizedTeleport(player, destination) || greenhouse.retains(player) ||
            foodDelivery.participantRuntime(player, runtimes()) != null || actionIncidents.participantRuntime(player) != null

    fun onQuit(player: Player, releaseReason: WorksitePlayerReleaseReason = WorksitePlayerReleaseReason.QUIT) {
        val reason = "worksite_${releaseReason.name.lowercase()}"
        routeAdmin.release(player)
        greenhouse.quit(player)
        greenhouse.releasePlayer(player.uniqueId, runtimes())
        foodDelivery.onQuit(player)
        actionIncidents.onQuit(player)
        hud.stopMusic(player, reason)
        special.onQuit(player)
        hud.removePlayer(player, reason, releaseReason)
        delivery.releasePlayer(runtimes(), player, reason)
        processing.releasePlayer(runtimes(), player, reason)
        frost.clearPlayer(player, reason)
        supplies.removeServiceItems(player, reason = reason)
        care.releasePlayer(player, reason)
        access.resetInteractionsContaining(player.uniqueId.toString())
        if (releaseReason !in setOf(WorksitePlayerReleaseReason.TELEPORT_OUT,
                WorksitePlayerReleaseReason.PORTAL_OUT, WorksitePlayerReleaseReason.ZONE_EXIT,
                WorksitePlayerReleaseReason.OBJECTIVE_REPLACED)) worldAdmin.release(player)
    }

    fun onJoin(player: Player) {
        greenhouse.recoverPlayer(player)
        foodDelivery.removeServiceItems(player, "player_join")
        frost.clearPlayer(player, "player_join")
    }

    fun onInteractEntityLowest(event: PlayerInteractEntityEvent) {
        val target = event.rightClicked
        if (target is org.bukkit.entity.Horse && care.identity(target)?.role == ru.ruscrafting.farms.domain.FarmCareRole.SEEDER_HORSE) {
            // Even editors must not shear a saddle that the rig would automatically replace.
            event.isCancelled = true
            return
        }
        if (worldAdmin.isInspecting(event.player)) {
            event.isCancelled = true
            return
        }
        if (worldAdmin.isEditing(event.player)) return
        if (care.owns(event.rightClicked) || supplies.owns(event.rightClicked) || delivery.owns(event.rightClicked) ||
            foodDelivery.owns(event.rightClicked) || perks.owns(event.rightClicked) ||
            scene.owns(event.rightClicked) || special.ownsScene(event.rightClicked) || processing.owns(event.rightClicked) ||
            greenhouse.owns(event.rightClicked) || frost.owns(event.rightClicked) ||
            (actionIncidents.owns(event.rightClicked) && !actionIncidents.allowsShieldUse(event))
        ) event.isCancelled = true
    }

    fun onInteractEntity(event: PlayerInteractEntityEvent) {
        if (worldAdmin.isInspecting(event.player)) {
            event.isCancelled = true
            return
        }
        if (worldAdmin.isEditing(event.player) || event.hand != EquipmentSlot.HAND) return
        if (!event.isCancelled && clickFirefly(event.player, event.rightClicked)) {
            event.isCancelled = true
            return
        }
        if (pests.ownsNest(event.rightClicked)) {
            event.isCancelled = true
            pests.hitNest(event.rightClicked, event.player, runtimes())
            return
        }
        if (greenhouse.interact(event, runtimes())) return
        if (foodDelivery.interact(event, runtimes())) return
        if (actionIncidents.interact(event)) return
        farmAt(event.rightClicked.location)?.let { if (!inside(it, event.player)) return }
        if (perks.interact(event)) return
        if (processing.interact(event, runtimes())) return
        if (frost.interact(event, runtimes())) return
        if (special.ownsScene(event.rightClicked)) {
            event.isCancelled = true
            special.interactScene(event.player, event.rightClicked)
            return
        }
        if (scene.owns(event.rightClicked)) {
            event.isCancelled = true
            scene.interact(event.player, event.rightClicked)
            return
        }
        if (care.owns(event.rightClicked)) {
            event.isCancelled = true
            care.interact(event.player, event.rightClicked)
            return
        }
        supplies.interaction(event.rightClicked)?.let { identity ->
            event.isCancelled = true
            val runtime = runtimes().firstOrNull { it.settings.id == identity.zoneId } ?: return
            if (!access.hasAccess(event.player, runtime.settings.permission)) {
                audience.sendChat(event.player, MessageKey.ZONE_LOCKED)
                return
            }
            if (access.allowInteraction(
                    "farm-supply:${identity.zoneId}:${identity.kind}:${event.player.uniqueId}",
                    runtime.settings.inputCooldowns.supplyMillis,
                )) {
                supplies.give(runtime, identity.kind, event.player)
            }
            return
        }
        val identity = delivery.identity(event.rightClicked) ?: return
        if (!delivery.isGroundInteraction(event.rightClicked)) return
        event.isCancelled = true
        val runtime = runtimes().firstOrNull { it.settings.id == identity.zoneId } ?: return
        if (!access.hasAccess(event.player, runtime.settings.permission)) {
            audience.sendChat(event.player, MessageKey.ZONE_LOCKED)
            return
        }
        if (access.allowInteraction(
                "farm-delivery:${identity.zoneId}:${identity.index}:${event.player.uniqueId}",
                runtime.settings.inputCooldowns.deliveryMillis,
            )) {
            delivery.pickup(runtime, identity, event.player)
        }
    }

    private fun clickFirefly(player: Player, target: org.bukkit.entity.Entity): Boolean {
        if (target !is org.bukkit.entity.Interaction) return false
        val runtime = farmAt(target.location) ?: return false
        return runtime.state.incidentType == FarmIncidentType.NIGHT_SHIFT &&
            !shiftStartPending(runtime.settings.id) && special.clickFirefly(runtime, player, target)
    }

    fun onSeederAttack(event: io.papermc.paper.event.player.PrePlayerAttackEntityEvent): Boolean {
        if (event.isCancelled && event.willAttack()) return false
        val target = event.attacked
        if (!event.isCancelled && target is org.bukkit.entity.Interaction && !worldAdmin.isInspecting(event.player) &&
            !worldAdmin.isEditing(event.player) && clickFirefly(event.player, target)
        ) {
            event.isCancelled = true
            return true
        }
        if (pests.ownsNest(target)) {
            event.isCancelled = true
            if (!worldAdmin.isInspecting(event.player) && !worldAdmin.isEditing(event.player)) {
                pests.hitNest(target, event.player, runtimes())
            }
            return true
        }
        if (target is org.bukkit.entity.Interaction && care.ownsMoleMarker(target)) {
            event.isCancelled = true
            if (!worldAdmin.isInspecting(event.player) && !worldAdmin.isEditing(event.player)) {
                care.clickMoleMarker(event.player, target)
            }
            return true
        }
        if (target !is org.bukkit.entity.Horse && target !is org.bukkit.entity.Interaction) return false
        if (care.identity(target)?.role != ru.ruscrafting.farms.domain.FarmCareRole.SEEDER_HORSE) return false
        event.isCancelled = true
        if (!worldAdmin.isInspecting(event.player) && !worldAdmin.isEditing(event.player)) care.interact(event.player, target)
        return true
    }

    fun onVehicleEnter(event: VehicleEnterEvent) = care.onVehicleEnter(event)

    fun onDismount(event: EntityDismountEvent) = actionIncidents.onDismount(event)

    fun onEntityDamage(event: EntityDamageEvent) {
        if (greenhouse.owns(event.entity)) { event.isCancelled = true; return }
        val inspecting = (event as? EntityDamageByEntityEvent)?.playerDamager()?.takeIf(worldAdmin::isInspecting)
        if (inspecting != null) {
            event.isCancelled = true
            return
        }
        if (special.handleNightDamage(event)) return
        if (perks.owns(event.entity)) {
            event.isCancelled = true
            return
        }
        if (foodDelivery.onDamage(event, runtimes())) return
        if (actionIncidents.onDamage(event)) return
        if (birds.onDamage(event, runtimes())) return
        if (scene.owns(event.entity) || special.ownsScene(event.entity)) {
            event.isCancelled = true
            return
        }
        if (processing.owns(event.entity)) {
            event.isCancelled = true
            return
        }
        if (frost.owns(event.entity)) {
            event.isCancelled = true
            return
        }
        if (event.cause == EntityDamageEvent.DamageCause.FREEZE && event.entity is Player &&
            runtimes().any { runtime -> runtime.region.contains(event.entity.location) &&
                runtime.state.phase == FarmPhase.INCIDENT && runtime.state.incidentType == FarmIncidentType.FROST }
        ) {
            event.isCancelled = true
            return
        }
        if (care.onDamage(event)) return
        if (pests.ownsNest(event.entity)) {
            event.isCancelled = true
            return
        }
        if (delivery.owns(event.entity) || supplies.owns(event.entity) || scene.owns(event.entity)) {
            event.isCancelled = true
            return
        }
        if (pests.handlePestDamage(event, runtimes())) return
        if (event.entity is org.bukkit.entity.Animals && protected(event.entity.location) &&
            (event as? EntityDamageByEntityEvent)?.playerDamager()?.let(worldAdmin::isEditing) != true
        ) event.isCancelled = true
    }

    fun onProjectileHitLowest(event: ProjectileHitEvent) {
        care.onProjectileHit(event)
    }

    fun onProjectileHit(event: ProjectileHitEvent) {
        if (actionIncidents.onProjectileHit(event)) return
        birds.onProjectileHit(event, runtimes())
    }

    fun onEntityTarget(event: EntityTargetLivingEntityEvent) {
        actionIncidents.onTarget(event)
    }

    fun onLoadCrossbow(event: EntityLoadCrossbowEvent): Boolean {
        val player = event.entity as? Player ?: return false
        val zoneId = supplies.serviceItemZone(event.crossbow, FarmSupplyKind.FIRE) ?: return false
        event.isCancelled = true
        event.setConsumeItem(false)
        val runtime = runtimes().firstOrNull { it.settings.id == zoneId }
        if (runtime != null && barnFire.spray(event, runtime)) return true
        runtime?.let { hud.taskHint(player, it, "service_item_wrong_phase") }
        return true
    }

    fun onShootBow(event: EntityShootBowEvent): Boolean {
        val player = event.entity as? Player ?: return false
        val zoneId = supplies.serviceItemZone(event.bow, FarmSupplyKind.FIRE) ?: return false
        event.isCancelled = true
        val runtime = runtimes().firstOrNull { it.settings.id == zoneId }
        if (runtime != null && barnFire.spray(event, runtime)) return true
        runtime?.let { hud.taskHint(player, it, "service_item_wrong_phase") }
        return true
    }

    fun onMoistureChange(event: MoistureChangeEvent) {
        farmAt(event.block.location)?.let { runtime ->
            if (!care.onMoistureChange(event, runtime)) drought.onMoistureChange(event, runtime)
            return
        }
        if (protected(event.block.location)) event.isCancelled = true
    }

    fun onDrop(event: PlayerDropItemEvent) {
        if (supplies.discardDroppedFireEquipment(event.player, event.itemDrop)) return
        if (supplies.isServiceItem(event.itemDrop.itemStack) || foodDelivery.ownsServiceItem(event.itemDrop.itemStack) ||
            frost.isServiceItem(event.itemDrop.itemStack)
        ) {
            event.isCancelled = true
        }
    }

    fun onFish(event: PlayerFishEvent) {
        care.onFish(event)
    }

    fun onDeath(event: PlayerDeathEvent) {
        greenhouse.releasePlayer(event.entity.uniqueId, runtimes())
        care.onPlayerDeath(event.entity)
        event.drops.removeIf { supplies.isServiceItem(it) || foodDelivery.ownsServiceItem(it) || frost.isServiceItem(it) }
        foodDelivery.removeServiceItems(event.entity, "player_death")
        supplies.removeServiceItems(event.entity, reason = "player_death")
        frost.clearPlayer(event.entity, "player_death")
    }

    private fun isSeederInventory(inventory: org.bukkit.inventory.Inventory): Boolean {
        val horse = inventory.holder as? org.bukkit.entity.Horse ?: return false
        return care.identity(horse)?.role == ru.ruscrafting.farms.domain.FarmCareRole.SEEDER_HORSE
    }

    fun onInventoryClick(event: InventoryClickEvent) {
        if (isSeederInventory(event.view.topInventory)) {
            event.isCancelled = true
            return
        }
        val player = event.whoClicked as? Player ?: return
        if (perks.handleClick(event)) return
        if (special.handleInventoryClick(event)) return
        val hotbar = if (event.click == ClickType.SWAP_OFFHAND) player.inventory.itemInOffHand
        else event.hotbarButton.takeIf { it >= 0 }?.let(player.inventory::getItem)
        if (FarmServiceInventoryPolicy.cancelClick(
                playerCraftingView = event.view.topInventory.type == InventoryType.CRAFTING,
                rawSlot = event.rawSlot,
                topSize = event.view.topInventory.size,
                shiftClick = event.isShiftClick,
                currentTagged = supplies.isServiceItem(event.currentItem) || foodDelivery.ownsServiceItem(event.currentItem) ||
                    frost.isServiceItem(event.currentItem),
                cursorTagged = supplies.isServiceItem(event.cursor) || foodDelivery.ownsServiceItem(event.cursor) ||
                    frost.isServiceItem(event.cursor),
                hotbarTagged = supplies.isServiceItem(hotbar) || foodDelivery.ownsServiceItem(hotbar) ||
                    frost.isServiceItem(hotbar),
            )
        ) event.isCancelled = true
    }

    fun onInventoryDrag(event: InventoryDragEvent) {
        if (isSeederInventory(event.view.topInventory)) {
            event.isCancelled = true
            return
        }
        if (perks.handleDrag(event)) return
        if (special.handleInventoryDrag(event)) return
        if (FarmServiceInventoryPolicy.cancelDrag(
                supplies.isServiceItem(event.oldCursor) || foodDelivery.ownsServiceItem(event.oldCursor) ||
                    frost.isServiceItem(event.oldCursor),
                event.rawSlots,
                event.view.topInventory.size,
            )
        ) {
            event.isCancelled = true
        }
    }

    fun onEntityDeath(event: EntityDeathEvent) {
        if (!actionIncidents.onDeath(event) && !foodDelivery.onDeath(event, runtimes()) &&
            !care.onDeath(event) && !birds.onDeath(event, runtimes())
        ) {
            pests.onDeath(event, runtimes())
        }
    }

    fun onEntityChangeBlock(event: EntityChangeBlockEvent) {
        if (pests.ownsPest(event.entity) || birds.owns(event.entity) || care.owns(event.entity) || special.ownsNightEntity(event.entity)) {
            event.isCancelled = true
            return
        }
        if (protected(event.block.location)) {
            if (event.entity !is Player || !worldAdmin.isEditing(event.entity as Player)) event.isCancelled = true
        }
    }

    fun onBlockFade(event: BlockFadeEvent) {
        if (
            (event.block.type == Material.FARMLAND && protected(event.block.location)) ||
            (event.block.type == Material.FIRE && barnFire.protects(event.block.location)) ||
            (event.block.type == Material.CAMPFIRE && frost.protects(event.block.location))
        ) event.isCancelled = true
    }

    fun onBlockBurn(event: BlockBurnEvent) {
        if (!protected(event.block.location)) return
        event.isCancelled = true
        debug.event("farm_block_burn_cancelled", "world" to event.block.world.name, "x" to event.block.x, "y" to event.block.y, "z" to event.block.z)
    }

    fun onBlockIgnite(event: BlockIgniteEvent) {
        if (!protected(event.block.location) && event.ignitingBlock?.location?.let(::protected) != true) return
        event.isCancelled = true
        debug.event("farm_block_ignite_cancelled", "cause" to event.cause, "world" to event.block.world.name, "x" to event.block.x, "y" to event.block.y, "z" to event.block.z)
    }

    fun onBlockSpread(event: BlockSpreadEvent) {
        if (event.source.type == Material.FIRE &&
            (protected(event.block.location) || protected(event.source.location))
        ) {
            event.isCancelled = true
            return
        }
        if (!FarmGroundSpreadPolicy.blocks(farmAt(event.block.location) != null, event.source.type, event.newState.type)) return
        event.isCancelled = true
        debug.event(
            "farm_soil_spread_cancelled", "source" to event.source.type, "result" to event.newState.type,
            "x" to event.block.x, "y" to event.block.y, "z" to event.block.z,
        )
    }

    fun onBlockGrow(event: BlockGrowEvent) {
        if (!MaterialRules.isFixedBlockCrop(event.newState.type)) return
        val runtime = farmAt(event.block.location) ?: return
        event.isCancelled = true
        debug.event(
            "farm_fixed_crop_natural_growth_cancelled", "zone" to runtime.settings.id, "crop" to event.newState.type,
            "x" to event.block.x, "y" to event.block.y, "z" to event.block.z,
        )
    }

    fun onBlockPlace(event: BlockPlaceEvent) {
        if (worldAdmin.isEditing(event.player)) {
            if (!event.isCancelled && event.canBuild() && farmAt(event.blockPlaced.location) != null) {
                ledger.removeFixedCrop(event.blockPlaced)
                if (fixedCrops.contains(event.blockPlaced.location)) fixedCrops.retire(event.blockPlaced.location, "admin_edit_place")
            }
            return
        }
        val runtime = farmAt(event.blockPlaced.location) ?: return
        if (frost.isServiceItem(event.itemInHand)) {
            event.isCancelled = true
            return
        }
        event.isCancelled = true
        audience.sendActionBar(event.player, MessageKey.FARM_PATCH_PROTECTED)
        debug.event(
            "farm_block_place_rejected", "player" to event.player.name, "zone" to runtime.settings.id,
            "block" to event.blockPlaced.type, "x" to event.blockPlaced.x, "y" to event.blockPlaced.y, "z" to event.blockPlaced.z,
        )
    }

    private fun handleAdminBreak(event: BlockBreakEvent) {
        ledger.fixedCropRecord(event.block)?.let { record ->
            event.isCancelled = true
            val type = event.block.type
            val removed = ledger.removeFixedCrop(event.block)
            if (fixedCrops.contains(event.block.location)) fixedCrops.retire(event.block.location, "admin_edit_break")
            event.block.setType(Material.AIR, false)
            debug.event(
                "farm_admin_edit_fixed_crop_removed", "player" to event.player.name, "zone" to record.zoneId,
                "block" to type, "managed_record_removed" to removed,
                "x" to event.block.x, "y" to event.block.y, "z" to event.block.z,
            )
            audience.sendActionBar(event.player, MessageKey.ADMIN_EDIT_BLOCK_REMOVED)
            return
        }
        val soil = when {
            farmAt(event.block.location) != null && event.block.type in FARM_SOIL_TYPES -> event.block
            farmAt(event.block.location) != null && event.block.getRelative(org.bukkit.block.BlockFace.DOWN).type in FARM_SOIL_TYPES ->
                event.block.getRelative(org.bukkit.block.BlockFace.DOWN)
            else -> null
        }
        val runtime = soil?.let { farmAt(it.location) }
        if (soil == null || runtime == null) return
        event.isCancelled = true
        val position = soil.toFarmPlotPosition()
        val previous = runtime.state
        if (previous.intersectsChannel { it == position }) {
            audience.sendActionBar(event.player, MessageKey.ADMIN_EDIT_ACTIVE_SHIFT)
            return
        }
        val removal = FarmAdminEdit.removePlot(previous, position, runtime.settings.fieldCompletionPercent)
        if (previous.careType == FarmCareType.DITCH_RESCUE &&
            (removal.shiftRetired || removal.state.careTargets != previous.careTargets) &&
            !care.clear(runtime, "admin_plot_removed")) return
        runtime.state = removal.state
        if (removal.shiftRetired) enterprise.orderCancelled(runtime.settings.id, previous.sequence)
        persistAsync()
        val type = event.block.type
        val removed = ledger.remove(soil)
        registry.removeBeds(runtime.settings.id, listOf(position))
        removal.careTargetIds.forEach { care.removeTarget(runtime.settings.id, it, "admin_plot_removed") }
        if (removal.pestNestRemoved) pests.removeNestAt(runtime, position, "admin_plot_removed")
        if (event.block == soil) soil.getRelative(org.bukkit.block.BlockFace.UP).setType(Material.AIR, false)
        event.block.setType(Material.AIR, false)
        if (removal.shiftRetired) {
            care.clear(runtime, "admin_plot_removed")
            pests.clear(runtime, "admin_plot_removed")
            delivery.clear(runtime, "admin_plot_removed")
        } else if (runtime.state.phase == FarmPhase.INCIDENT &&
            (runtime.state.incidentType ?: FarmIncidentType.PESTS) == FarmIncidentType.PESTS &&
            runtime.state.pestNests.isEmpty() && runtime.state.pestAlive == 0 && currentOrder(runtime) != null
        ) {
            transitions.apply(runtime, FarmShiftEngine.finishPestIncidentIfClear(runtime.state), null)
        }
        debug.event(
            "farm_admin_edit_break", "player" to event.player.name, "zone" to runtime.settings.id,
            "block" to type, "managed_record_removed" to removed,
            "x" to event.block.x, "y" to event.block.y, "z" to event.block.z,
        )
        audience.sendActionBar(event.player, MessageKey.ADMIN_EDIT_BLOCK_REMOVED)
    }

    private fun EntityDamageByEntityEvent.playerDamager(): Player? = when (val source = damager) {
        is Player -> source
        is Projectile -> source.shooter as? Player
        else -> null
    }

    private fun deny(event: PlayerInteractEvent) {
        event.setUseInteractedBlock(Event.Result.DENY)
        event.setUseItemInHand(Event.Result.DENY)
        event.isCancelled = true
    }

    private fun inside(runtime: FarmRuntime, player: Player) =
        runtime.region.contains(player.location) || greenhouse.inside(runtime, player)

    private fun protected(location: org.bukkit.Location) = runtimes().any { it.protectsFarmTerrain(location) }

    private fun farmAt(location: org.bukkit.Location): FarmRuntime? = runtimes().firstOrNull { it.region.contains(location) || greenhouse.protects(it, location) }
    private fun currentOrder(runtime: FarmRuntime) = runtime.state.orderId?.let(runtime.orders::get)

    private companion object {
        val FARM_SOIL_TYPES = setOf(
            Material.DIRT, Material.FARMLAND, Material.GRASS_BLOCK, Material.DIRT_PATH,
            Material.COARSE_DIRT, Material.ROOTED_DIRT, Material.PODZOL, Material.MYCELIUM,
        )
    }
}
