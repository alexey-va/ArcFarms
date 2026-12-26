package ru.ruscrafting.farms.paper.farm.incident.route

import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.entity.Horse
import org.bukkit.entity.Interaction
import org.bukkit.entity.Mob
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.platform.FarmEntityRayTrace
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import java.util.UUID

/** Cooperative cart seat, temporary rifle and bounded hitscan visuals. */
internal class FarmFoodDeliveryGunner(
    plugin: Plugin,
    private val locale: ArcFarmsLocale,
    private val settings: () -> ArcFarmsConfig,
    private val debug: ArcFarmsDebug,
    private val audience: WorksiteAudiencePort,
    private val tasks: WorksiteTaskPort,
    private val entityRayTrace: FarmEntityRayTrace,
) {
    private val gear = FarmFoodDeliveryGear(plugin, locale, debug)
    private val inventoryWarningAt = mutableMapOf<UUID, Long>()
    private val pendingRemounts = mutableSetOf<UUID>()

    fun owns(item: ItemStack?): Boolean = gear.owns(item)

    fun remove(player: Player, reason: String) = gear.remove(player, reason = reason)

    fun armDriver(player: Player, runtime: FarmRuntime, session: FarmFoodDeliverySession) {
        equip(player, runtime, session)
    }

    fun armEscort(player: Player, runtime: FarmRuntime, session: FarmFoodDeliverySession): Boolean =
        equip(player, runtime, session)

    /** Keeps any dismounted crew member in the route session as an armed walking escort. */
    fun transitionToEscort(player: Player, runtime: FarmRuntime, session: FarmFoodDeliverySession): Boolean {
        session.transitionToEscort(player.uniqueId)
        pendingRemounts.remove(player.uniqueId)
        return equip(player, runtime, session)
    }

    fun mount(
        player: Player,
        runtime: FarmRuntime,
        session: FarmFoodDeliverySession,
        seat: Interaction,
        horse: Horse,
    ): Boolean {
        val driver = horse.passengers.filterIsInstance<Player>().firstOrNull()
        if (driver == null || session.brokenDown) {
            audience.sendActionBar(player, if (session.brokenDown) MessageKey.FARM_ROUTE_BROKEN else MessageKey.FARM_ROUTE_GUNNER_NEEDS_DRIVER)
            return true
        }
        if (driver.uniqueId == player.uniqueId) return true
        val current = seat.passengers.filterIsInstance<Player>().firstOrNull()
        if (current != null && current.uniqueId != player.uniqueId) {
            audience.sendActionBar(player, MessageKey.FARM_ROUTE_GUNNER_OCCUPIED)
            return true
        }
        if (!equip(player, runtime, session)) return true
        if (current == null && !seat.addPassenger(player)) {
            gear.remove(player, runtime.settings.id, session.sequence, "mount_failed")
            return true
        }
        session.gunnerId = player.uniqueId
        session.registerParticipant(player.uniqueId)
        session.ambushCrewIds.remove(player.uniqueId)
        session.escortIds.remove(player.uniqueId)
        audience.sendActionBar(player, MessageKey.FARM_ROUTE_GUNNER_MOUNTED)
        player.playSound(player.location, Sound.ITEM_ARMOR_EQUIP_LEATHER, 0.75f, 1.15f)
        debug.event(
            "farm_food_gunner_mounted", "zone" to runtime.settings.id,
            "sequence" to session.sequence, "player" to player.name,
        )
        return true
    }

    fun reconcile(runtime: FarmRuntime, session: FarmFoodDeliverySession, horse: Horse) {
        val seat = session.gunnerSeatId?.let(Bukkit::getEntity) as? Interaction
        val mountedDriver = horse.passengers.filterIsInstance<Player>().firstOrNull()
        val mountedGunner = seat?.passengers?.filterIsInstance<Player>()?.firstOrNull()
        val previous = setOfNotNull(session.riderId, session.gunnerId)
        val current = setOfNotNull(mountedDriver?.uniqueId, mountedGunner?.uniqueId)
        (previous - current - session.ambushCrewIds).forEach { playerId ->
            val player = Bukkit.getPlayer(playerId)
            if (player?.isOnline == true) {
                transitionToEscort(player, runtime, session)
            } else {
                session.releaseParticipant(playerId)
                clearTracking(playerId)
            }
        }
        current.forEach { playerId ->
            session.registerParticipant(playerId)
            session.ambushCrewIds.remove(playerId)
            session.escortIds.remove(playerId)
        }
        session.riderId = mountedDriver?.uniqueId ?: session.riderId?.takeIf(session.ambushCrewIds::contains)
        session.gunnerId = mountedGunner?.uniqueId ?: session.gunnerId?.takeIf(session.ambushCrewIds::contains)
        mountedDriver?.let { equip(it, runtime, session) }
        // Keep the participant mounted when a replacement rifle cannot fit. The
        // next reconcile will retry after the player frees a slot.
        mountedGunner?.let { equip(it, runtime, session) }
        session.ambushCrewIds.mapNotNull(Bukkit::getPlayer).filter(Player::isOnline).forEach { equip(it, runtime, session) }
        session.escortIds.mapNotNull(Bukkit::getPlayer).filter(Player::isOnline).forEach { equip(it, runtime, session) }
    }

    fun interact(event: PlayerInteractEvent, runtime: FarmRuntime?, session: FarmFoodDeliverySession?): Boolean {
        if (event.hand != EquipmentSlot.HAND || event.action !in setOf(Action.RIGHT_CLICK_AIR, Action.RIGHT_CLICK_BLOCK)) return false
        val player = event.player
        if (!gear.owns(player.inventory.itemInMainHand)) return false
        event.setUseInteractedBlock(Event.Result.DENY)
        event.setUseItemInHand(Event.Result.DENY)
        event.isCancelled = true
        val participant = session?.isParticipant(player.uniqueId) == true
        if (runtime == null || session == null || !participant || !gear.owns(
                player.inventory.itemInMainHand,
                runtime.settings.id,
                session.sequence,
                player.uniqueId,
            )
        ) {
            gear.remove(player, reason = "orphaned_rifle")
            return true
        }
        val leftDriverSeat = session.riderId == player.uniqueId &&
            (session.horseId?.let(Bukkit::getEntity) as? Horse)?.passengers
                ?.filterIsInstance<Player>()?.none { it.uniqueId == player.uniqueId } != false
        val leftGunnerSeat = session.gunnerId == player.uniqueId &&
            (session.gunnerSeatId?.let(Bukkit::getEntity) as? Interaction)?.passengers
                ?.filterIsInstance<Player>()?.none { it.uniqueId == player.uniqueId } != false
        if (leftDriverSeat || leftGunnerSeat) {
            transitionToEscort(player, runtime, session)
        }
        fire(player, runtime, session)
        return true
    }

    fun render(runtime: FarmRuntime, session: FarmFoodDeliverySession, cart: Location) {
        val tick = cart.world.gameTime
        for ((id, rifle) in session.rifles) {
            if (!rifle.animating) continue
            val player = Bukkit.getPlayer(id) ?: continue
            if (player.world === cart.world) present(player, runtime, session, rifle, tick)
        }
        if (!settings().particles || tick % TRAIL_INTERVAL_TICKS != 0L) return
        val gunner = session.gunnerId?.let(Bukkit::getPlayer)
        if (gunner == null || !gear.isHolding(gunner, runtime.settings.id, session.sequence)) {
            session.gunnerTrail.clear()
            return
        }
        val limit = runtime.settings.routeDelivery.gunnerTrailLength
        if (limit <= 0) return
        if (session.gunnerTrail.peekLast()?.distanceSquared(cart) ?: Double.MAX_VALUE >= TRAIL_POINT_DISTANCE_SQUARED) {
            session.gunnerTrail.addLast(cart.clone().add(0.0, 0.35, 0.0))
        }
        while (session.gunnerTrail.size > limit) session.gunnerTrail.removeFirst()
        session.gunnerTrail.forEachIndexed { index, point ->
            val alpha = (index + 1).toDouble() / session.gunnerTrail.size.coerceAtLeast(1)
            point.world.spawnParticle(
                Particle.DUST,
                point,
                1,
                0.02,
                0.02,
                0.02,
                0.0,
                Particle.DustOptions(
                    Color.fromRGB(
                        (130 + 80 * alpha).toInt(),
                        (80 + 80 * alpha).toInt(),
                        (45 + 35 * alpha).toInt(),
                    ),
                    0.8f,
                ),
            )
        }
    }

    /** Keeps the gunner mounted while the synthetic cart seat follows the moving horse. */
    fun moveSeat(
        runtime: FarmRuntime,
        session: FarmFoodDeliverySession,
        seat: Interaction,
        destination: Location,
    ) {
        val passenger = seat.passengers.filterIsInstance<Player>().firstOrNull()
        // Paper 1.21.10+ retains passengers by default. Verify the relationship
        // because a client dismount racing this synthetic seat can still desync.
        val moved = seat.teleport(destination, PlayerTeleportEvent.TeleportCause.PLUGIN)
        if (!moved || passenger == null || passenger.vehicle === seat) return
        if (!passenger.isOnline) return
        if (seat.addPassenger(passenger)) return
        if (!pendingRemounts.add(passenger.uniqueId)) return
        tasks.runLater(1L) {
            try {
                if (!seat.isValid || !passenger.isOnline || session.gunnerId != passenger.uniqueId) return@runLater
                if (passenger.vehicle === seat || (passenger.vehicle == null && seat.addPassenger(passenger))) return@runLater
                debug.event(
                    "farm_food_gunner_remount_failed", "zone" to runtime.settings.id,
                    "sequence" to session.sequence, "player" to passenger.name,
                )
            } finally {
                pendingRemounts.remove(passenger.uniqueId)
            }
        }
    }

    fun release(player: Player, zoneId: String, session: FarmFoodDeliverySession, reason: String) {
        val wasCrew = session.releaseParticipant(player.uniqueId)
        if (wasCrew) {
            gear.remove(player, zoneId, session.sequence, reason)
        }
        clearTracking(player.uniqueId)
    }

    fun clear(zoneId: String, session: FarmFoodDeliverySession, reason: String) {
        session.participantIds().forEach { playerId ->
            Bukkit.getPlayer(playerId)?.let { gear.remove(it, zoneId, session.sequence, reason) }
            clearTracking(playerId)
        }
        session.riderId = null
        session.gunnerId = null
        session.crewIds.clear()
        session.escortIds.clear()
        session.ambushCrewIds.clear()
        session.gunnerTrail.clear()
        session.rifles.clear()
    }

    fun cleanup(reason: String) {
        Bukkit.getOnlinePlayers().forEach { gear.remove(it, reason = reason) }
        inventoryWarningAt.clear()
        pendingRemounts.clear()
    }

    private fun equip(player: Player, runtime: FarmRuntime, session: FarmFoodDeliverySession): Boolean {
        val pose = session.rifles[player.uniqueId]?.model ?: FarmDeliveryRifle.HIP
        if (gear.give(player, runtime.settings.id, session.sequence, runtime.settings.routeDelivery, pose)) {
            inventoryWarningAt.remove(player.uniqueId)
            return true
        }
        val now = player.world.gameTime
        val previous = inventoryWarningAt[player.uniqueId]
        if (previous == null || now - previous >= INVENTORY_WARNING_INTERVAL_TICKS) {
            inventoryWarningAt[player.uniqueId] = now
            audience.sendChat(player, MessageKey.FARM_ROUTE_GUNNER_INVENTORY_FULL)
        }
        return false
    }

    private fun clearTracking(playerId: UUID) {
        inventoryWarningAt.remove(playerId)
        pendingRemounts.remove(playerId)
    }

    private fun fire(player: Player, runtime: FarmRuntime, session: FarmFoodDeliverySession) {
        val config = runtime.settings.routeDelivery
        val nowTick = player.world.gameTime
        val rifle = session.rifles.getOrPut(player.uniqueId, ::FarmDeliveryRifle)
        if (!rifle.shoot(nowTick, config.rifleCooldownTicks)) return
        present(player, runtime, session, rifle, nowTick)
        val start = player.eyeLocation.clone().add(player.eyeLocation.direction.multiply(0.55))
        val direction = player.eyeLocation.direction.normalize()
        val hit = entityRayTrace.trace(start, direction, config.rifleRange, config.rifleRaySize) { entity ->
            entity.uniqueId in session.monsterIds && entity.isValid && !entity.isDead
        }
        val end = hit?.hitPosition?.toLocation(player.world) ?: start.clone().add(direction.clone().multiply(config.rifleRange))
        val effects = settings()
        FarmDeliveryRifleEffects.shot(player, end, effects)
        val target = hit?.hitEntity as? Mob ?: return
        val before = target.health + target.absorptionAmount
        target.damage(config.rifleDamage, player)
        if (!target.isDead && target.health + target.absorptionAmount >= before) return
        if (effects.particles) target.world.spawnParticle(Particle.CRIT, end, 6, .08, .08, .08, .08)
        if (effects.sounds) player.playSound(player.location, Sound.ENTITY_ARROW_HIT_PLAYER, .75f, 1.25f)
    }

    private fun present(
        player: Player,
        runtime: FarmRuntime,
        session: FarmFoodDeliverySession,
        rifle: FarmDeliveryRifle,
        tick: Long,
    ) {
        val frame = rifle.sample(tick) ?: return
        val zoneId = runtime.settings.id
        if (!gear.isHolding(player, zoneId, session.sequence)) return
        if (runtime.settings.routeDelivery.rifleItemModel == FarmDeliveryRifle.HIP) {
            gear.pose(player, zoneId, session.sequence, frame.model)
        }
        if (frame.accent != null && settings().sounds) FarmDeliveryRifleEffects.accent(player, frame.accent)
        if (frame.showCount) {
            audience.sendActionBar(player, MessageKey.FARM_ROUTE_RIFLE_AMMO, mapOf(
                "done" to locale.text(rifle.loaded), "total" to locale.text(FarmDeliveryRifle.CAPACITY),
            ))
        } else if (frame.reloadStep != null) {
            audience.sendActionBar(player, MessageKey.FARM_ROUTE_RIFLE_RELOADING, mapOf(
                "progress" to locale.text("■".repeat(frame.reloadStep)),
                "remaining" to locale.text("■".repeat(FarmDeliveryRifle.CAPACITY - frame.reloadStep)),
            ))
        }
    }

    private companion object {
        const val INVENTORY_WARNING_INTERVAL_TICKS = 60L
        const val TRAIL_POINT_DISTANCE_SQUARED = 0.16
        const val TRAIL_INTERVAL_TICKS = 2L
    }
}
