package ru.ruscrafting.farms.paper.farm.incident.action

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.random.RandomGenerator
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.attribute.Attribute
import org.bukkit.entity.Entity
import org.bukkit.entity.Hoglin
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import org.bukkit.util.Vector
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.FarmBoarShieldPolicy
import ru.ruscrafting.farms.domain.FarmCropDamage
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmSpecialIncidentEngine
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.domain.worksite.WorksiteDeterministicSeed
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.block
import ru.ruscrafting.farms.paper.farm.FarmIncidentBedProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.field.FarmIncidentCropIndex
import ru.ruscrafting.farms.paper.platform.FarmMobDespawnPolicy
import ru.ruscrafting.farms.paper.platform.FarmMobNavigation
import ru.ruscrafting.farms.paper.worksite.ServiceItemIdentity
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerReleaseReason
import ru.ruscrafting.farms.paper.worksite.WorksiteServiceItems
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort

/** The persisted incident owns its quota and crop journal. A live herd owns its animals and temporary shield identity. */
internal class FarmBoarIncident(
    plugin: Plugin,
    private val settings: () -> ArcFarmsConfig,
    private val locale: ArcFarmsLocale,
    private val debug: ArcFarmsDebug,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val state: WorksiteStatePort,
    private val tasks: WorksiteTaskPort,
    private val serviceItems: WorksiteServiceItems,
    private val ledger: FarmBlockLedger,
    private val beds: FarmIncidentBedProvider,
    private val transitions: FarmTransitionSink,
    private val runtimes: () -> Collection<FarmRuntime>,
    private val mobDespawns: FarmMobDespawnPolicy,
    private val mobNavigation: FarmMobNavigation,
    private val random: RandomGenerator,
    private val displays: PaperPacketDisplays,
) {
    private val zoneKey = NamespacedKey(plugin, "farm_action_zone")
    private val roleKey = NamespacedKey(plugin, "farm_action_role")
    private val targetKey = NamespacedKey(plugin, "farm_action_target")
    private val herds = mutableMapOf<String, Herd>()

    private class Herd(val shield: ServiceItemIdentity, var field: FarmIncidentCropIndex? = null) {
        val animals = linkedMapOf<UUID, FarmBoarTracks>()
        var loadingField = false

        fun current(runtime: FarmRuntime) = runtime.state.sequence == shield.sequence &&
            runtime.state.placementSequence == shield.objectiveNonce && runtime.state.phase == FarmPhase.INCIDENT &&
            runtime.state.incidentType == FarmIncidentType.BOAR_BREAKOUT && runtime.state.specialIncident != null

        fun remove(id: UUID) {
            animals.remove(id)?.clear()
            Bukkit.getEntity(id)?.remove()
        }

        fun close() = animals.keys.toList().forEach(::remove)
    }

    fun diagnostics(runtime: FarmRuntime): String {
        val herd = herds[runtime.settings.id]?.takeIf { it.current(runtime) }
        return "boars=${herd?.animals?.size ?: 0}"
    }

    fun owns(entity: Entity) = role(entity) == ROLE_BOAR

    fun allowsShieldUse(event: PlayerInteractEntityEvent): Boolean =
        event.rightClicked is Hoglin && owns(event.rightClicked) &&
            event.player.inventory.getItem(event.hand).type == Material.SHIELD

    fun interact(event: PlayerInteractEntityEvent): Boolean {
        if (!owns(event.rightClicked)) return false
        if (!allowsShieldUse(event)) event.isCancelled = true
        return true
    }

    fun onDamage(event: EntityDamageEvent): Boolean {
        if (!owns(event.entity)) return false
        event.isCancelled = true
        return true
    }

    fun onDeath(event: EntityDeathEvent): Boolean {
        if (!owns(event.entity)) return false
        event.drops.clear()
        event.droppedExp = 0
        val zone = event.entity.persistentDataContainer.get(zoneKey, PersistentDataType.STRING)
        herds[zone]?.animals?.remove(event.entity.uniqueId)?.clear()
        return true
    }

    private fun eligible(player: Player, runtime: FarmRuntime) =
        player.isOnline && !player.isDead && player.gameMode != GameMode.SPECTATOR &&
            runtime.region.contains(player.location) && !access.isAdminEditing(player) &&
            access.hasAccess(player, runtime.settings.permission)

    fun leaveZone(player: Player, runtime: FarmRuntime) {
        val shield = herds[runtime.settings.id]?.shield ?: return
        while (serviceItems.consume(player, shield)) Unit
    }

    fun uses(identity: ServiceItemIdentity) = identity.itemId == BOAR_SHIELD_ID

    fun isActive(identity: ServiceItemIdentity): Boolean {
        if (identity.activity != ActivityKind.FARM) return false
        val runtime = runtimes().firstOrNull { it.settings.id == identity.zoneId } ?: return false
        return runtime.state.phase == FarmPhase.INCIDENT && runtime.state.incidentType == FarmIncidentType.BOAR_BREAKOUT &&
            runtime.state.specialIncident != null && identity == shieldIdentity(runtime)
    }

    fun release(playerId: UUID, identity: ServiceItemIdentity, reason: WorksitePlayerReleaseReason) {
        if (identity.activity != ActivityKind.FARM) return
        debug.event("farm_action_service_item_released", "zone" to identity.zoneId, "item" to identity.itemId,
            "player" to playerId, "reason" to reason)
    }

    fun clear(zoneId: String) {
        val herd = herds.remove(zoneId) ?: return
        herd.close()
        Bukkit.getOnlinePlayers().forEach { player -> while (serviceItems.consume(player, herd.shield)) Unit }
    }

    fun cleanup() {
        herds.keys.toList().forEach(::clear)
        Bukkit.getWorlds().asSequence().flatMap { it.entities.asSequence() }.filter(::owns).forEach(Entity::remove)
    }

    fun planAsync(runtime: FarmRuntime, current: () -> Boolean): CompletableFuture<FarmActionIncidentPlanAttempt> {
        val seed = WorksiteDeterministicSeed.derive(runtime.state.placementSequence, random.nextLong())
        return beds.cropIndexAsync(runtime, current).thenCompose { field ->
            FarmBoarField.plan(runtime, field, seed, tasks, current).thenApply { attempt ->
                debug.event(
                    "farm_boar_candidates",
                    "zone" to runtime.settings.id,
                    "indexed" to field.positions.size,
                    "candidates" to attempt.candidates,
                    "selected" to (attempt.plan?.plots?.size ?: 0),
                )
                attempt
            }
        }
    }

    fun start(runtime: FarmRuntime, field: FarmIncidentCropIndex) {
        clear(runtime.settings.id)
        herds[runtime.settings.id] = Herd(shieldIdentity(runtime), field)
    }

    fun invalidateFields() {
        herds.values.forEach { herd ->
            herd.loadingField = false
            herd.field = null
        }
    }

    /** Persisted routes can respawn immediately. Restore their field index once, before the next trample. */
    private fun restoreField(runtime: FarmRuntime, herd: Herd) {
        if (herd.field != null || herd.loadingField) return
        val zone = runtime.settings.id
        val token = tasks.lifecycleToken()
        fun current() = herds[zone] === herd && herd.current(runtime)
        herd.loadingField = true
        beds.cropIndexAsync(runtime, ::current).whenComplete { field, failure ->
            tasks.callSync(token) {
                if (!current()) return@callSync
                herd.loadingField = false
                if (failure == null) herd.field = field
                else if (access.allowInteraction("farm-boar-field:$zone", 10_000L)) {
                    state.log(java.util.logging.Level.WARNING, "Could not restore boar trample field: zone=$zone", failure)
                }
            }
        }
    }

    private fun participants(runtime: FarmRuntime) = audience.players(runtime.region).filter { eligible(it, runtime) }

    fun ensure(runtime: FarmRuntime, players: List<Player> = participants(runtime)) {
        val special = runtime.state.specialIncident ?: return
        if (special.points.isEmpty() || special.plots.isEmpty()) return
        val zone = runtime.settings.id
        val herd = herds[zone]?.takeIf { it.current(runtime) } ?: run {
            clear(zone)
            Herd(shieldIdentity(runtime)).also { herds[zone] = it }
        }
        restoreField(runtime, herd)
        players.forEach { player ->
            issueTool(
                player,
                herd.shield,
                MaterialRules.material(runtime.settings.boarBreakout.shieldMaterial),
                MessageKey.FARM_BOAR_BREAKOUT_SHIELD,
            )
        }
        val active = herd.animals
        active.keys.toList().forEach { id ->
            val boar = Bukkit.getEntity(id) as? Hoglin
            if (boar == null || !boar.isValid || !runtime.region.contains(boar.location)) herd.remove(id)
        }
        while (active.size < runtime.settings.boarBreakout.activeBoars) {
            val targetIndex = Math.floorMod(active.size + runtime.state.incidentProgress, special.plots.size)
            val spawnIndex = Math.floorMod(targetIndex + special.points.size / 2, special.points.size)
            val spawn = special.points.indices.firstNotNullOfOrNull { offset ->
                special.points[(spawnIndex + offset) % special.points.size].location()
                    ?.takeIf { it.isChunkLoaded && runtime.region.contains(it) }
            } ?: break
            val hoglin = spawn.world.spawn(spawn, Hoglin::class.java) { entity ->
                entity.isPersistent = false
                mobDespawns.setRemoveWhenFarAway(entity, false)
                entity.isImmuneToZombification = true
                entity.isGlowing = true
                entity.getAttribute(Attribute.MOVEMENT_SPEED)?.baseValue = runtime.settings.boarBreakout.movementSpeed
                entity.getAttribute(Attribute.FOLLOW_RANGE)?.baseValue = runtime.settings.boarBreakout.aggroRadius
                mark(entity, runtime, ROLE_BOAR, targetIndex)
            }
            active[hoglin.uniqueId] = FarmBoarTracks(displays, spawn)
            debug.event("farm_boar_spawned", "zone" to zone, "target" to targetIndex)
        }
    }

    fun update(runtime: FarmRuntime) {
        val players = participants(runtime)
        ensure(runtime, players)
        val herd = herds[runtime.settings.id] ?: return
        val special = runtime.state.specialIncident ?: return
        val config = runtime.settings.boarBreakout
        val aggroSquared = config.aggroRadius * config.aggroRadius
        var cropsChanged = false
        for (id in herd.animals.keys.toList()) {
            if (!herd.current(runtime)) break
            val trail = herd.animals[id] ?: continue
            val boar = Bukkit.getEntity(id) as? Hoglin ?: continue
            val at = boar.location
            val index = boar.persistentDataContainer.get(targetKey, PersistentDataType.INTEGER) ?: 0
            val target = special.plots.getOrNull(index) ?: continue
            val blocker = players.firstOrNull { player ->
                if (!player.isBlocking) return@firstOrNull false
                val from = player.location
                val direction = player.eyeLocation.direction
                FarmBoarShieldPolicy.canDeflect(
                    true, hasShield(player, herd.shield), from.distanceSquared(at), config.interceptRadius,
                    config.facingDot, direction.x, direction.z, at.x - from.x, at.z - from.z,
                ) && player.hasLineOfSight(boar)
            }
            if (blocker != null) {
                val result = FarmSpecialIncidentEngine.advanceAction(runtime.state, FarmIncidentType.BOAR_BREAKOUT, blocker.uniqueId)
                if (!result.accepted) continue
                // Retire one owned UUID before the transition can synchronously close/re-enter the incident.
                herd.remove(id)
                val knockback = FarmBoarShieldPolicy.knockback(
                    at.x, at.z, blocker.location.x, blocker.location.z, -at.direction.x, -at.direction.z,
                    config.shieldKnockbackHorizontal, config.shieldKnockbackVertical,
                )
                blocker.velocity = Vector(knockback.x, knockback.y, knockback.z)
                if (settings().particles) at.world.spawnParticle(Particle.CRIT, at.add(0.0, 1.0, 0.0), 14, 0.4, 0.3, 0.4, 0.08)
                if (settings().sounds) blocker.playSound(blocker.location, Sound.ITEM_SHIELD_BLOCK, 1.0f, 0.85f)
                debug.event("farm_boar_deflected", "zone" to runtime.settings.id, "boar" to id, "player" to blocker.uniqueId)
                transitions.apply(runtime, result, blocker)
                continue
            }
            val targetPlayer = players.asSequence().filter { it.location.distanceSquared(at) <= aggroSquared }
                .minByOrNull { it.location.distanceSquared(at) }
            if (targetPlayer != null) {
                boar.target = targetPlayer
                mobNavigation.moveTo(boar, targetPlayer, 1.25)
            } else {
                val targetLocation = target.cropLocation()
                if (targetLocation == null || !runtime.region.contains(targetLocation)) {
                    boar.persistentDataContainer.set(targetKey, PersistentDataType.INTEGER, nextBoarTarget(runtime, index))
                } else if (at.distanceSquared(targetLocation) <= config.cropReachRadius * config.cropReachRadius) {
                    if (herd.field?.planted(runtime, target) == true) {
                        cropsChanged = damageCrop(runtime, target) || cropsChanged
                    }
                    boar.persistentDataContainer.set(targetKey, PersistentDataType.INTEGER, nextBoarTarget(runtime, index))
                } else {
                    boar.target = null
                    mobNavigation.moveTo(boar, targetLocation, 1.25)
                }
            }
            emitBoarChargeParticles(runtime, boar)
            herd.field?.let { cropsChanged = trampleAround(runtime, boar, it) || cropsChanged }
            trail.step(boar, runtime, players)
        }
        if (cropsChanged) state.persistAsync()
    }

    private fun nextBoarTarget(runtime: FarmRuntime, current: Int): Int {
        val size = runtime.state.specialIncident?.plots?.size ?: return current
        return Math.floorMod(current + 1 + runtime.state.incidentProgress, size)
    }

    private fun trampleAround(runtime: FarmRuntime, boar: Hoglin, field: FarmIncidentCropIndex): Boolean {
        val config = runtime.settings.boarBreakout
        if (runtime.state.specialDamagedCrops.size >= config.cropDamageMaximum) return false
        var changed = false
        FarmBoarField.nearby(boar.location, config.trampleRadius, field.positions).asSequence()
            .filter { field.available(runtime, it, plantedOnly = false) }
            .take(config.trampleCropsPerUpdate)
            .forEach { plot -> changed = damageCrop(runtime, plot) || changed }
        return changed
    }

    private fun emitBoarChargeParticles(runtime: FarmRuntime, boar: Hoglin) {
        if (!settings().particles || runtime.settings.boarBreakout.trampleParticleCount <= 0) return
        val ground = boar.location.subtract(0.0, 0.125, 0.0).block
        boar.world.spawnParticle(
            Particle.DUST_PLUME,
            boar.location.clone().add(0.0, 0.15, 0.0),
            runtime.settings.boarBreakout.trampleParticleCount,
            0.55,
            0.08,
            0.55,
            0.025,
        )
        if (!ground.type.isAir) boar.world.spawnParticle(
            Particle.BLOCK_CRUMBLE,
            boar.location.clone().add(0.0, 0.1, 0.0),
            runtime.settings.boarBreakout.trampleParticleCount,
            0.5,
            0.12,
            0.5,
            ground.blockData,
        )
    }

    private fun damageCrop(runtime: FarmRuntime, position: FarmPlotPosition): Boolean {
        if (runtime.state.specialDamagedCrops.any { it.position == position }) return false
        if (runtime.state.specialDamagedCrops.size >= runtime.settings.boarBreakout.cropDamageMaximum) return false
        val soil = position.block() ?: return false
        if (!runtime.region.contains(soil.location)) return false
        val crop = soil.getRelative(org.bukkit.block.BlockFace.UP)
        if (crop.type.isAir || crop.type.name !in runtime.settings.crops) return false
        ledger.captureActiveCrop(soil, runtime.settings.id)
        val damage = FarmCropDamage(position, crop.type.name)
        if (settings().particles) crop.world.spawnParticle(Particle.BLOCK, crop.location.toCenterLocation(), 10, 0.3, 0.25, 0.3, crop.blockData)
        crop.setType(Material.AIR, false)
        soil.setType(Material.DIRT, false)
        runtime.state = runtime.state.copy(specialDamagedCrops = runtime.state.specialDamagedCrops + damage)
        return true
    }

    private fun issueTool(player: Player, identity: ServiceItemIdentity, material: Material, key: MessageKey) {
        if (serviceItems.has(player, identity)) return
        if (serviceItems.issueTool(player, identity, material, locale.render(key, player)) == null &&
            access.allowInteraction("farm-equipment-full:${player.uniqueId}", 3_000L)
        ) {
            audience.sendChat(player, MessageKey.FARM_ACTION_INVENTORY_FULL)
        }
    }

    private fun shieldIdentity(runtime: FarmRuntime) = ServiceItemIdentity(
        ActivityKind.FARM,
        runtime.settings.id,
        runtime.state.sequence,
        runtime.state.placementSequence,
        ObjectiveTargetRole("farm_action"),
        BOAR_SHIELD_ID,
    )

    private fun hasShield(player: Player, expected: ServiceItemIdentity): Boolean {
        val active = player.activeItem
        return active.type == Material.SHIELD && serviceItems.identity(active) == expected &&
            serviceItems.identity(player.inventory.getItem(player.activeItemHand)) == expected
    }

    private fun mark(entity: Entity, runtime: FarmRuntime, role: String, target: Int) {
        entity.persistentDataContainer.set(zoneKey, PersistentDataType.STRING, runtime.settings.id)
        entity.persistentDataContainer.set(roleKey, PersistentDataType.STRING, role)
        entity.persistentDataContainer.set(targetKey, PersistentDataType.INTEGER, target)
    }

    private fun role(entity: Entity): String? = entity.persistentDataContainer.get(roleKey, PersistentDataType.STRING)

    private fun FarmPointPosition.location(): Location? = Bukkit.getWorld(world)?.let { Location(it, x, y, z, yaw, pitch) }

    private fun FarmPlotPosition.cropLocation(): Location? = block()?.getRelative(org.bukkit.block.BlockFace.UP)?.location?.toCenterLocation()

    private companion object {
        const val ROLE_BOAR = "boar"
        const val BOAR_SHIELD_ID = "boar_shield"
    }
}
