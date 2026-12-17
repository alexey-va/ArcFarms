package ru.ruscrafting.farms.paper.farm.incident.action

import java.util.UUID
import java.util.random.RandomGenerator
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.attribute.Attribute
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.Hoglin
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.entity.memory.MemoryKey
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityTargetLivingEntityEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import org.bukkit.util.Vector
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.particle.PaperViewerParticles
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.FarmBoarShieldPolicy
import ru.ruscrafting.farms.domain.FarmCropDamage
import ru.ruscrafting.farms.domain.FarmIncidentPlanner
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmSpecialIncidentEngine
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.domain.worksite.WorksiteDeterministicSeed
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.block
import ru.ruscrafting.farms.paper.farm.FarmFieldPoiVisibility
import ru.ruscrafting.farms.paper.farm.FarmIncidentBedProvider
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.care.FarmCarePresentation
import ru.ruscrafting.farms.paper.platform.FarmMobDespawnPolicy
import ru.ruscrafting.farms.paper.platform.FarmMobNavigation
import ru.ruscrafting.farms.paper.worksite.ServiceItemIdentity
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerReleaseReason
import ru.ruscrafting.farms.paper.worksite.WorksiteServiceItems
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort

internal fun interface FarmBoarSight {
    fun visible(player: Player, boar: Hoglin): Boolean
}

internal object PaperFarmBoarSight : FarmBoarSight {
    override fun visible(player: Player, boar: Hoglin) = player.hasLineOfSight(boar)
}

/** The persisted incident owns its quota and crop journal. A live herd owns only its animals and their guides. */
internal class FarmBoarIncident(
    plugin: Plugin,
    private val settings: () -> ArcFarmsConfig,
    private val locale: ArcFarmsLocale,
    private val debug: ArcFarmsDebug,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val state: WorksiteStatePort,
    private val serviceItems: WorksiteServiceItems,
    private val ledger: FarmBlockLedger,
    private val beds: FarmIncidentBedProvider,
    private val points: FarmPointProvider,
    private val transitions: FarmTransitionSink,
    private val runtimes: () -> Collection<FarmRuntime>,
    private val mobDespawns: FarmMobDespawnPolicy,
    private val mobNavigation: FarmMobNavigation,
    private val random: RandomGenerator,
    private val displays: PaperPacketDisplays,
    private val viewerParticles: PaperViewerParticles,
    private val sight: FarmBoarSight,
) {
    private val zoneKey = NamespacedKey(plugin, "farm_action_zone")
    private val sequenceKey = NamespacedKey(plugin, "farm_action_sequence")
    private val roleKey = NamespacedKey(plugin, "farm_action_role")
    private val targetKey = NamespacedKey(plugin, "farm_action_target")
    private val herds = mutableMapOf<String, Herd>()

    private class Herd(val sequence: Long, val placement: Long) {
        val animals = linkedMapOf<UUID, FarmBoarTracks>()
        var gate: PacketItemDisplay? = null

        fun current(runtime: FarmRuntime) = runtime.state.sequence == sequence &&
            runtime.state.placementSequence == placement && runtime.state.phase == FarmPhase.INCIDENT &&
            runtime.state.incidentType == FarmIncidentType.BOAR_BREAKOUT && runtime.state.specialIncident != null

        fun remove(id: UUID) {
            animals.remove(id)?.clear()
            Bukkit.getEntity(id)?.remove()
        }

        fun close() {
            gate?.remove()
            animals.keys.toList().forEach(::remove)
        }
    }

    fun diagnostics(runtime: FarmRuntime): String {
        val herd = herds[runtime.settings.id]?.takeIf { it.current(runtime) }
        val pen = pen(runtime)
        return "boars=${herd?.animals?.size ?: 0} lured=${herd?.animals?.values?.count { it.leader != null } ?: 0} " +
            "pen=${pen?.let { "${it.blockX},${it.blockY},${it.blockZ}" } ?: "outside"} penLoaded=${pen?.isChunkLoaded == true}"
    }

    private fun pen(runtime: FarmRuntime): Location? {
        // Animal rescue also uses receiving when the farm has no authored pen.
        val point = points.configured(runtime, FarmPointKind.PEN) ?: points.resolve(runtime, FarmPointKind.RECEIVING)
        return point.location()?.takeIf(runtime.region::contains)
    }

    fun destination(runtime: FarmRuntime, player: Player): Location? {
        val herd = herds[runtime.settings.id]?.takeIf { it.current(runtime) } ?: return null
        if (!eligible(player, runtime)) return null
        val at = player.location
        var nearest: Location? = null
        for ((id, trail) in herd.animals) {
            val boar = Bukkit.getEntity(id) as? Hoglin ?: continue
            if (!boar.isValid || !runtime.region.contains(boar.location)) continue
            if (trail.leader == player.uniqueId) return pen(runtime)
            if (trail.leader == null && (nearest == null || at.distanceSquared(boar.location) < at.distanceSquared(nearest))) {
                nearest = boar.location
            }
        }
        return nearest
    }

    fun owns(entity: Entity) = role(entity) == ROLE_BOAR

    fun interact(event: PlayerInteractEntityEvent): Boolean {
        if (!owns(event.rightClicked)) return false
        event.isCancelled = true
        if (event.hand == EquipmentSlot.HAND) lure(event.player, event.rightClicked)
        return true
    }

    fun onDamage(event: EntityDamageEvent): Boolean {
        val hit = event as? EntityDamageByEntityEvent
        if (owns(event.entity)) {
            event.isCancelled = true
            val player = hit?.damager as? Player
            if (player != null && hit.cause == EntityDamageEvent.DamageCause.ENTITY_ATTACK) lure(player, event.entity)
            return true
        }
        // A hoglin may still have the previous attack in its native brain when it takes the bait.
        if (hit != null && guided(hit.damager)) {
            event.isCancelled = true
            return true
        }
        return false
    }

    fun onTarget(event: EntityTargetLivingEntityEvent): Boolean {
        if (event.target == null || !guided(event.entity)) return false
        event.isCancelled = true
        return true
    }

    private fun guided(entity: Entity): Boolean {
        if (entity !is Hoglin) return false
        val zone = entity.persistentDataContainer.get(zoneKey, PersistentDataType.STRING) ?: return false
        return herds[zone]?.animals?.get(entity.uniqueId)?.leader != null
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

    private fun lure(player: Player, entity: Entity) {
        if (!player.isSneaking || entity !is Hoglin || !entity.isValid) return
        val zone = entity.persistentDataContainer.get(zoneKey, PersistentDataType.STRING) ?: return
        val herd = herds[zone] ?: return
        val trail = herd.animals[entity.uniqueId] ?: return
        if (trail.leader != null) return
        val runtime = runtimes().firstOrNull { it.settings.id == zone } ?: return
        if (!herd.current(runtime) || !eligible(player, runtime) || !runtime.region.contains(entity.location) ||
            entity.persistentDataContainer.get(sequenceKey, PersistentDataType.LONG) != herd.sequence ||
            pen(runtime) == null
        ) return
        val reach = player.getAttribute(Attribute.ENTITY_INTERACTION_RANGE)?.value ?: 3.0
        val eye = player.eyeLocation
        val box = entity.boundingBox
        val dx = eye.x - eye.x.coerceIn(box.minX, box.maxX)
        val dy = eye.y - eye.y.coerceIn(box.minY, box.maxY)
        val dz = eye.z - eye.z.coerceIn(box.minZ, box.maxZ)
        if (dx * dx + dy * dy + dz * dz > reach * reach || !sight.visible(player, entity)) return

        trail.leader = player.uniqueId
        entity.target = null
        entity.setMemory(MemoryKey.PACIFIED, true)
        audience.sendActionBar(player, MessageKey.FARM_BOAR_BREAKOUT_LURED)
        if (settings().sounds) player.playSound(entity.location, Sound.ENTITY_GENERIC_EAT, 0.8f, 0.82f)
        if (settings().particles) {
            viewerParticles.emit(player, entity.eyeLocation, Particle.ITEM, 8, 0.2, 0.12, 0.2, 0.05, ItemStack(Material.CARROT))
        }
        debug.event("farm_boar_lured", "zone" to zone, "boar" to entity.uniqueId, "player" to player.uniqueId)
    }

    private fun releaseGuide(herd: Herd, playerId: UUID) {
        herd.animals.forEach { (id, trail) ->
            if (trail.leader == playerId) {
                trail.leader = null
                (Bukkit.getEntity(id) as? Hoglin)?.setMemory(MemoryKey.PACIFIED, null)
            }
        }
    }

    fun onQuit(player: Player) = herds.values.forEach { releaseGuide(it, player.uniqueId) }

    fun leaveZone(player: Player, runtime: FarmRuntime) {
        herds[runtime.settings.id]?.let { releaseGuide(it, player.uniqueId) }
        if (runtime.state.incidentType != FarmIncidentType.BOAR_BREAKOUT) return
        val shield = identity(runtime, BOAR_SHIELD_ID)
        while (serviceItems.consume(player, shield)) Unit
    }

    fun uses(identity: ServiceItemIdentity) = identity.itemId == BOAR_SHIELD_ID

    fun isActive(identity: ServiceItemIdentity): Boolean {
        if (identity.activity != ActivityKind.FARM) return false
        val runtime = runtimes().firstOrNull { it.settings.id == identity.zoneId } ?: return false
        return runtime.state.phase == FarmPhase.INCIDENT && runtime.state.incidentType == FarmIncidentType.BOAR_BREAKOUT &&
            runtime.state.specialIncident != null && runtime.state.sequence == identity.sequence &&
            runtime.state.placementSequence == identity.objectiveNonce
    }

    fun release(playerId: UUID, identity: ServiceItemIdentity, reason: WorksitePlayerReleaseReason) {
        if (identity.activity != ActivityKind.FARM) return
        debug.event("farm_action_service_item_released", "zone" to identity.zoneId, "item" to identity.itemId,
            "player" to playerId, "reason" to reason)
    }

    fun clear(zoneId: String) {
        herds.remove(zoneId)?.close()
        val runtime = runtimes().firstOrNull { it.settings.id == zoneId } ?: return
        val shield = identity(runtime, BOAR_SHIELD_ID)
        Bukkit.getOnlinePlayers().forEach { player -> while (serviceItems.consume(player, shield)) Unit }
    }

    fun cleanup() {
        herds.keys.toList().forEach(::clear)
        Bukkit.getWorlds().asSequence().flatMap { it.entities.asSequence() }.filter(::owns).forEach(Entity::remove)
    }

    fun plan(runtime: FarmRuntime): FarmActionIncidentPlanAttempt {
        val candidates = beds.discover(runtime).filter { plot ->
            val soil = plot.block() ?: return@filter false
            val crop = soil.getRelative(org.bukkit.block.BlockFace.UP)
            runtime.region.contains(soil.location) && crop.type.name in runtime.settings.crops && !crop.type.isAir
        }
        val wanted = (runtime.settings.boarBreakout.activeBoars * 16).coerceIn(16, 64).coerceAtMost(candidates.size)
        if (wanted == 0) return FarmActionIncidentPlanAttempt(null, 0, "no_eligible_crops")
        val selected = FarmIncidentPlanner.centralDispersedCenters(
            candidates,
            wanted,
            minimumSpacing = 6.0,
            selectionIndex = WorksiteDeterministicSeed.derive(runtime.state.placementSequence, random.nextLong()),
        )
        debug.event(
            "farm_boar_candidates",
            "zone" to runtime.settings.id,
            "candidates" to candidates.size,
            "requested" to wanted,
            "selected" to selected.size,
        )
        if (selected.size < runtime.settings.boarBreakout.activeBoars) {
            return FarmActionIncidentPlanAttempt(null, candidates.size, "insufficient_spaced_plots")
        }
        return FarmActionIncidentPlanAttempt(
            FarmSpecialIncidentState(
                points = selected.map { FarmPointPosition(it.world, it.x + 0.5, it.y + 1.0, it.z + 0.5) },
                plots = selected,
            ),
            candidates.size,
        )
    }

    private fun participants(runtime: FarmRuntime) = audience.players(runtime.region).filter { eligible(it, runtime) }

    fun ensure(runtime: FarmRuntime, players: List<Player> = participants(runtime)) {
        val special = runtime.state.specialIncident ?: return
        if (special.points.isEmpty() || special.plots.isEmpty()) return
        val zone = runtime.settings.id
        val herd = herds[zone]?.takeIf { it.current(runtime) } ?: run {
            herds.remove(zone)?.close()
            Herd(runtime.state.sequence, runtime.state.placementSequence).also { herds[zone] = it }
        }
        players.forEach { player ->
            issueTool(
                player,
                runtime,
                BOAR_SHIELD_ID,
                MaterialRules.material(runtime.settings.boarBreakout.shieldMaterial),
                MessageKey.FARM_BOAR_BREAKOUT_SHIELD,
            )
        }
        val destination = pen(runtime)?.takeIf { it.isChunkLoaded }
        if (destination == null) {
            herd.gate?.remove()
            herd.gate = null
        } else {
            val marker = destination.add(0.0, 1.65, 0.0)
            val gate = herd.gate
            if (gate == null || !gate.isValid) {
                herd.gate = displays.spawnItem(marker, ItemStack(Material.OAK_FENCE_GATE)).also {
                    it.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.GUI
                    it.billboard = Display.Billboard.VERTICAL
                    it.isGlowing = true
                    it.glowColorOverride = FarmCarePresentation.SUCCESS_COLOR
                    it.viewRange = FarmFieldPoiVisibility.fullField(runtime.settings.displayViewRange)
                }
            } else if (gate.location != marker) gate.teleport(marker)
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
        val pen = pen(runtime)?.takeIf { it.isChunkLoaded }
        val penRadiusSquared = runtime.settings.animalDeliveryRadius * runtime.settings.animalDeliveryRadius
        val fieldBeds = if (runtime.state.specialDamagedCrops.size < config.cropDamageMaximum) beds.discover(runtime) else emptySet()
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
                    true, hasShield(player, runtime), from.distanceSquared(at), config.interceptRadius,
                    config.facingDot, direction.x, direction.z, at.x - from.x, at.z - from.z,
                )
            }
            val guide = trail.leader?.let { leader ->
                players.firstOrNull { it.uniqueId == leader && it.location.distanceSquared(at) <= aggroSquared }
            }
            if (trail.leader != null && guide == null) {
                trail.leader = null
                boar.setMemory(MemoryKey.PACIFIED, null)
            }
            val delivered = guide != null && pen != null && at.distanceSquared(pen) <= penRadiusSquared
            if (blocker != null || delivered) {
                val actor = blocker ?: requireNotNull(guide)
                val result = FarmSpecialIncidentEngine.advanceAction(runtime.state, FarmIncidentType.BOAR_BREAKOUT, actor.uniqueId)
                if (!result.accepted) continue
                // Retire one owned UUID before the transition can synchronously close/re-enter the incident.
                herd.remove(id)
                if (blocker != null) {
                    val knockback = FarmBoarShieldPolicy.knockback(
                        at.x, at.z, blocker.location.x, blocker.location.z, -at.direction.x, -at.direction.z,
                        config.shieldKnockbackHorizontal, config.shieldKnockbackVertical,
                    )
                    blocker.velocity = Vector(knockback.x, knockback.y, knockback.z)
                    if (settings().particles) at.world.spawnParticle(Particle.CRIT, at.add(0.0, 1.0, 0.0), 14, 0.4, 0.3, 0.4, 0.08)
                    if (settings().sounds) blocker.playSound(blocker.location, Sound.ITEM_SHIELD_BLOCK, 1.0f, 0.85f)
                } else {
                    if (settings().particles) at.world.spawnParticle(Particle.HAPPY_VILLAGER, at, 12, 0.5, 0.35, 0.5, 0.02)
                    if (settings().sounds) actor.playSound(at, Sound.BLOCK_FENCE_GATE_CLOSE, 0.9f, 1.1f)
                    debug.event("farm_boar_penned", "zone" to runtime.settings.id, "boar" to id, "player" to actor.uniqueId)
                }
                transitions.apply(runtime, result, actor)
                continue
            }
            if (guide != null) {
                // Never force-load a distant pen. The player opens the route by walking ahead.
                val guideAt = guide.location
                val gate = pen?.takeIf { guideAt.distanceSquared(it) <= penRadiusSquared }
                val destination = gate ?: guideAt
                val followDistance = runtime.settings.careAnimalFollowDistance
                val waiting = gate == null && at.distanceSquared(guideAt) <= followDistance * followDistance
                val routed = !waiting && destination.isChunkLoaded && runtime.region.contains(destination) &&
                    mobNavigation.moveTo(boar, destination, runtime.settings.careAnimalFollowSpeed)
                if (trail.lostRoute(at, waiting, routed)) {
                    trail.leader = null
                    boar.setMemory(MemoryKey.PACIFIED, null)
                    audience.sendActionBar(guide, MessageKey.FARM_BOAR_BREAKOUT_REQUIRED)
                    debug.event("farm_boar_route_lost", "zone" to runtime.settings.id, "boar" to id, "player" to guide.uniqueId)
                }
            } else {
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
                        cropsChanged = damageCrop(runtime, target) || cropsChanged
                        boar.persistentDataContainer.set(targetKey, PersistentDataType.INTEGER, nextBoarTarget(runtime, index))
                    } else {
                        boar.target = null
                        mobNavigation.moveTo(boar, targetLocation, 1.25)
                    }
                }
                emitBoarChargeParticles(runtime, boar)
            }
            cropsChanged = trampleAround(runtime, boar, fieldBeds) || cropsChanged
            trail.step(boar, runtime, players)
        }
        if (cropsChanged) state.persistAsync()
    }

    private fun nextBoarTarget(runtime: FarmRuntime, current: Int): Int {
        val size = runtime.state.specialIncident?.plots?.size ?: return current
        return Math.floorMod(current + 1 + runtime.state.incidentProgress, size)
    }

    private fun trampleAround(runtime: FarmRuntime, boar: Hoglin, fieldBeds: Set<FarmPlotPosition>): Boolean {
        if (runtime.state.specialDamagedCrops.size >= runtime.settings.boarBreakout.cropDamageMaximum) return false
        val radiusSquared = runtime.settings.boarBreakout.trampleRadius * runtime.settings.boarBreakout.trampleRadius
        val at = boar.location
        var changed = false
        fieldBeds.asSequence()
            .filter { plot ->
                if (plot.world != boar.world.name) return@filter false
                val dx = plot.x + 0.5 - at.x
                val dz = plot.z + 0.5 - at.z
                dx * dx + dz * dz <= radiusSquared
            }
            .sortedBy { plot ->
                val dx = plot.x + 0.5 - at.x
                val dz = plot.z + 0.5 - at.z
                dx * dx + dz * dz
            }
            .take(runtime.settings.boarBreakout.trampleCropsPerUpdate)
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

    private fun issueTool(player: Player, runtime: FarmRuntime, itemId: String, material: Material, key: MessageKey) {
        val identity = identity(runtime, itemId)
        if (serviceItems.has(player, identity)) return
        if (serviceItems.issueTool(player, identity, material, locale.render(key, player)) == null &&
            access.allowInteraction("farm-equipment-full:${player.uniqueId}", 3_000L)
        ) {
            audience.sendChat(player, MessageKey.FARM_ACTION_INVENTORY_FULL)
        }
    }

    private fun identity(runtime: FarmRuntime, itemId: String) = ServiceItemIdentity(
        ActivityKind.FARM,
        runtime.settings.id,
        runtime.state.sequence,
        runtime.state.placementSequence,
        ObjectiveTargetRole("farm_action"),
        itemId,
    )

    private fun hasShield(player: Player, runtime: FarmRuntime): Boolean {
        val expected = identity(runtime, BOAR_SHIELD_ID)
        return serviceItems.identity(player.inventory.itemInMainHand) == expected ||
            serviceItems.identity(player.inventory.itemInOffHand) == expected
    }

    private fun mark(entity: Entity, runtime: FarmRuntime, role: String, target: Int) {
        entity.persistentDataContainer.set(zoneKey, PersistentDataType.STRING, runtime.settings.id)
        entity.persistentDataContainer.set(sequenceKey, PersistentDataType.LONG, runtime.state.sequence)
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
