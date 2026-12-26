package ru.ruscrafting.farms.paper.farm.incident.pest

import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.Tag
import org.bukkit.attribute.Attribute
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.Interaction
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Mob
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.EngineResult
import ru.ruscrafting.farms.domain.FarmAsyncPlanGate
import ru.ruscrafting.farms.domain.FarmCropDamage
import ru.ruscrafting.farms.domain.FarmDamageBudget
import ru.ruscrafting.farms.domain.FarmIncidentPlanner
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPestNest
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmShiftEngine
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.BukkitFarmEntityLookup
import ru.ruscrafting.farms.paper.FarmEntityLookup
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.FarmPestDamagePolicy
import ru.ruscrafting.farms.paper.platform.FarmBlockPassability
import ru.ruscrafting.farms.paper.platform.FarmMobDespawnPolicy
import ru.ruscrafting.farms.paper.worksite.ServiceItemIdentity
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteServiceItems
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import ru.ruscrafting.farms.paper.block
import ru.ruscrafting.farms.paper.farm.FarmIncidentBedProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.placement.FarmSurfacePolicy
import ru.ruscrafting.farms.paper.location
import ru.ruscrafting.farms.paper.toFarmPlotPosition
import ru.ruscrafting.farms.paper.preparationChunksLoaded
import java.util.UUID
import java.util.random.RandomGenerator
import java.util.logging.Level

private data class PestNestKey(val zoneId: String, val position: FarmPlotPosition)

private enum class PestNestRole { DISPLAY, HITBOX }

/** Complete classic pest incident: nests, mobs, crop damage, recovery intent and interactions. */
internal class FarmPestIncident(
    private val plugin: Plugin,
    private val settings: () -> ArcFarmsConfig,
    private val locale: ArcFarmsLocale,
    private val debug: ArcFarmsDebug,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val state: WorksiteStatePort,
    private val tasks: WorksiteTaskPort,
    private val blockLedger: FarmBlockLedger,
    private val blockRegistry: FarmBlockRegistry,
    private val beds: FarmIncidentBedProvider,
    private val transitions: FarmTransitionSink,
    private val random: RandomGenerator,
    serviceItems: WorksiteServiceItems,
    private val mobDespawns: FarmMobDespawnPolicy,
    blockPassability: FarmBlockPassability,
    private val entityLookup: FarmEntityLookup = BukkitFarmEntityLookup,
) {
    private val pestZoneKey = NamespacedKey(plugin, "farm_pest_zone")
    private val pestSequenceKey = NamespacedKey(plugin, "farm_pest_sequence")
    private val nestZoneKey = NamespacedKey(plugin, "farm_pest_nest_zone")
    private val nestSequenceKey = NamespacedKey(plugin, "farm_pest_nest_sequence")
    private val nestXKey = NamespacedKey(plugin, "farm_pest_nest_x")
    private val nestYKey = NamespacedKey(plugin, "farm_pest_nest_y")
    private val nestZKey = NamespacedKey(plugin, "farm_pest_nest_z")
    private val nestRoleKey = NamespacedKey(plugin, "farm_pest_nest_role")
    private val pestIds = mutableMapOf<String, MutableSet<UUID>>()
    private val nestEntities = mutableMapOf<PestNestKey, MutableSet<UUID>>()
    private val reconciledSequences = mutableMapOf<String, Long>()
    private val pendingDamagePlans = FarmAsyncPlanGate()
    private val spawnLocator = FarmPestSpawnLocator(random, blockPassability)
    private val swords = FarmPestSwords(serviceItems, locale, access, audience)

    fun ownsPest(entity: Entity): Boolean = entity.persistentDataContainer.has(pestZoneKey, PersistentDataType.STRING)

    fun ownsNest(entity: Entity): Boolean = entity.persistentDataContainer.has(nestZoneKey, PersistentDataType.STRING)

    fun locations(runtime: FarmRuntime): List<Location> =
        if (active(runtime)) activePests(runtime).map { it.location } else emptyList()

    fun isServiceItemActive(identity: ServiceItemIdentity, runtimes: Collection<FarmRuntime>): Boolean =
        runtimes.any { it.settings.id == identity.zoneId && active(it) && identity == swords.identity(it) }

    fun leaveZone(player: Player, runtime: FarmRuntime) = swords.leave(player, runtime.settings.id)

    fun activeCount(runtime: FarmRuntime): Int = activePests(runtime).size

    fun handlePestDamage(event: EntityDamageEvent, runtimes: Collection<FarmRuntime>): Boolean {
        val entity = event.entity
        val zoneId = entity.persistentDataContainer.get(pestZoneKey, PersistentDataType.STRING) ?: return false
        event.isCancelled = true
        val sequence = entity.persistentDataContainer.get(pestSequenceKey, PersistentDataType.LONG) ?: return true
        val damage = event as? EntityDamageByEntityEvent ?: return true
        val attacker = when (val damager = damage.damager) {
            is Player -> damager
            is Projectile -> damager.shooter as? Player
            else -> null
        } ?: return true
        val runtime = runtimes.firstOrNull { it.settings.id == zoneId } ?: return true
        val allowed = FarmPestDamagePolicy.allows(
            hasAccess = !access.isAdminEditing(attacker) && attacker.gameMode != GameMode.SPECTATOR &&
                access.hasAccess(attacker, runtime.settings.permission),
            insideRegion = runtime.region.contains(entity.location) && runtime.region.contains(attacker.location),
            pestIncidentActive = active(runtime),
            sequenceMatches = runtime.state.sequence == sequence,
        )
        if (allowed) {
            if (entity is LivingEntity && damage.damager is Player &&
                event.cause == EntityDamageEvent.DamageCause.ENTITY_ATTACK &&
                Tag.ITEMS_SWORDS.isTagged(attacker.inventory.itemInMainHand.type)
            ) {
                // Keep the normal Paper death event, killer attribution and one contribution per mob.
                event.damage = maxOf(event.damage, entity.health + entity.absorptionAmount)
            }
            event.isCancelled = false
        }
        debug.event(
            if (allowed) "farm_pest_damage_allowed" else "farm_pest_damage_rejected",
            "zone" to zoneId,
            "player" to attacker.name,
            "entity" to entity.type,
        )
        return true
    }

    fun onDeath(event: EntityDeathEvent, runtimes: Collection<FarmRuntime>): Boolean {
        val entity = event.entity
        val zoneId = entity.persistentDataContainer.get(pestZoneKey, PersistentDataType.STRING) ?: return false
        val sequence = entity.persistentDataContainer.get(pestSequenceKey, PersistentDataType.LONG) ?: return false
        pestIds[zoneId]?.remove(entity.uniqueId)
        event.drops.clear()
        event.droppedExp = 0
        val runtime = runtimes.firstOrNull { it.settings.id == zoneId }
        val killer = entity.killer
        if (
            runtime == null || !active(runtime) || runtime.state.sequence != sequence || killer == null ||
            !access.hasAccess(killer, runtime.settings.permission) || !runtime.region.contains(entity.location) ||
            !runtime.region.contains(killer.location)
        ) {
            debug.event(
                "farm_pest_death_ignored",
                "zone" to zoneId,
                "sequence" to sequence,
                "killer" to killer?.name,
                "reason" to "inactive_or_environment",
            )
            return true
        }
        if (runtime.state.orderId !in runtime.orders) return true
        debug.event(
            "farm_pest_killed",
            "zone" to zoneId,
            "sequence" to sequence,
            "player" to killer.name,
            "entity" to entity.type,
        )
        transitions.apply(runtime, FarmShiftEngine.defeatPest(runtime.state, killer.uniqueId), killer)
        return true
    }

    fun hitNest(entity: Entity, attacker: Player, runtimes: Collection<FarmRuntime>): Boolean {
        val identity = nestIdentity(entity) ?: return false
        val runtime = runtimes.firstOrNull { it.settings.id == identity.first } ?: return true
        val position = identity.second
        val key = PestNestKey(runtime.settings.id, position)
        if (entity !is Interaction || !entity.isValid || entity.uniqueId !in nestEntities[key].orEmpty() ||
            identity.third != runtime.state.sequence || !active(runtime) || !runtime.region.contains(entity.location) ||
            !eligible(runtime, attacker) || runtime.state.orderId !in runtime.orders ||
            !access.allowInteraction("farm-pest-hit:${attacker.uniqueId}:${entity.uniqueId}", 90L)
        ) return true
        val result = FarmShiftEngine.damagePestNest(runtime.state, position, attacker.uniqueId)
        if (!result.accepted) return true
        val remainingHealth = result.state.pestNests.firstOrNull { it.position == position }?.health ?: 0
        val impact = entity.location.add(0.0, entity.interactionHeight.toDouble() * 0.6, 0.0)
        if (remainingHealth == 0) {
            removeNest(key, "destroyed")
            if (settings().sounds) attacker.playSound(impact, Sound.BLOCK_ROOTED_DIRT_BREAK, 0.9f, 0.75f)
        } else {
            nestEntities[key].orEmpty().firstNotNullOfOrNull { Bukkit.getEntity(it) as? ItemDisplay }?.let {
                FarmPestNestScene.apply(it, entity, runtime.settings, remainingHealth)
            }
            if (settings().sounds) attacker.playSound(impact, Sound.BLOCK_MANGROVE_ROOTS_HIT, 0.85f, 1.15f)
        }
        if (settings().particles) {
            attacker.spawnParticle(
                Particle.BLOCK,
                impact,
                if (remainingHealth == 0) 24 else 12,
                0.35,
                0.3,
                0.35,
                0.04,
                Material.MANGROVE_ROOTS.createBlockData(),
            )
        }
        audience.sendActionBar(
            attacker,
            if (remainingHealth == 0) MessageKey.FARM_PEST_NEST_DESTROYED else MessageKey.FARM_PEST_NEST_DAMAGED,
            mapOf("health" to locale.text(remainingHealth)),
        )
        debug.event(
            "farm_pest_nest_damaged",
            "zone" to runtime.settings.id,
            "player" to attacker.name,
            "health" to remainingHealth,
            "x" to position.x,
            "y" to position.y,
            "z" to position.z,
        )
        transitions.apply(runtime, result, attacker)
        return true
    }

    fun ensure(runtime: FarmRuntime) {
        if (!active(runtime)) {
            if (hasTrackedLifecycle(runtime.settings.id)) clear(runtime, "incident_inactive")
            return
        }
        reconcileLifecycle(runtime)
        ensureNests(runtime)
        if (!active(runtime)) return
        ensureNestEntities(runtime)
        val nearbyPlayers = audience.players(runtime.region).filter { eligible(runtime, it) }
        swords.ensure(runtime, nearbyPlayers)
        var pests = activePests(runtime).toMutableList()
        if (nearbyPlayers.isEmpty()) {
            pests.filterIsInstance<Mob>().forEach { pest ->
                pest.target = null
                pest.isAware = false
            }
            return
        }
        pests = pests.filter { pest ->
            (pest as? Mob)?.let { mob ->
                mob.isAware = true
                mob.target = nearbyPlayers.minByOrNull { it.location.distanceSquared(pest.location) }
            }
            if (!runtime.region.contains(pest.location)) {
                pestIds[runtime.settings.id]?.remove(pest.uniqueId)
                pest.remove()
                debug.event(
                    "farm_pest_replaced",
                    "zone" to runtime.settings.id,
                    "uuid" to pest.uniqueId,
                    "reason" to "outside_region",
                )
                false
            } else {
                true
            }
        }.toMutableList()
        if (pests.size > runtime.state.pestAlive) {
            removePests(runtime, pests.drop(runtime.state.pestAlive), "surplus")
            pests = pests.take(runtime.state.pestAlive).toMutableList()
        }
        repeat((runtime.state.pestAlive - pests.size).coerceAtLeast(0)) { index ->
            val nest = runtime.state.pestNests.getOrNull(index % runtime.state.pestNests.size.coerceAtLeast(1))
            val preferred = nest?.position?.location()?.add(0.5, 1.0, 0.5) ?: nearbyPlayers[index % nearbyPlayers.size].location
            spawnPest(runtime, preferred, nearbyPlayers[index % nearbyPlayers.size])?.let(pests::add)
        }
        if (!access.allowInteraction("farm-pest-nest-spawn:${runtime.settings.id}", runtime.settings.pestSpawnIntervalSeconds * 1_000L)) {
            return
        }
        if (pests.size >= runtime.settings.pestMaxAlive) return
        val nest = runtime.state.pestNests
            .filter { it.spawned < runtime.settings.pestSpawnsPerNest }
            .shuffled(kotlin.random.Random(runtime.state.sequence + runtime.state.incidentProgress + pests.size))
            .firstOrNull { random.nextInt(100) < runtime.settings.pestSpawnChancePercent }
            ?: return
        val target = nearbyPlayers.minByOrNull { player ->
            nest.position.location()?.distanceSquared(player.location) ?: Double.MAX_VALUE
        }
        val location = nest.position.location()?.add(0.5, 1.0, 0.5) ?: return
        if (spawnPest(runtime, location, target) != null) {
            val next = runtime.state.copy(
                pestAlive = runtime.state.pestAlive + 1,
                pestNests = runtime.state.pestNests.map {
                    if (it.position == nest.position) it.copy(spawned = it.spawned + 1) else it
                },
            )
            transitions.apply(runtime, EngineResult(next, accepted = true), null)
            debug.event(
                "farm_pest_spawned_from_nest",
                "zone" to runtime.settings.id,
                "x" to nest.position.x,
                "y" to nest.position.y,
                "z" to nest.position.z,
                "spawned" to nest.spawned + 1,
                "limit" to runtime.settings.pestSpawnsPerNest,
            )
        }
    }

    fun eatCrops(runtime: FarmRuntime) {
        val sequence = runtime.state.sequence
        val zoneId = runtime.settings.id
        if (!pendingDamagePlans.acquire(zoneId, sequence)) return
        val safety = runtime.settings.damageSafety
        val already = runtime.state.pestDamagedCrops.mapTo(hashSetOf(), FarmCropDamage::position)
        val indexed = blockRegistry.beds(zoneId)
        val remaining = FarmDamageBudget.remaining(
            indexed.size, already.size, safety.maximumPercent, safety.minimumRemaining, safety.pestMaximum,
        )
        val pestSnapshots = activePests(runtime).mapNotNull { pest ->
            if (!access.allowInteraction("farm-pest-eat:${pest.uniqueId}", runtime.settings.pestEatIntervalMillis)) null
            else Triple(pest.uniqueId, pest.location.blockX, pest.location.blockZ)
        }
        if (remaining == 0 || pestSnapshots.isEmpty()) {
            pendingDamagePlans.release(zoneId, sequence)
            return
        }
        val candidates = indexed.filterNot(already::contains)
        val radius = runtime.settings.pestEatRadius
        val perPest = runtime.settings.pestEatPerPulse
        val token = tasks.lifecycleToken()
        val scheduled = tasks.runAsync(token) {
            val plan = runCatching {
                FarmPestCropPlanner.candidates(pestSnapshots, candidates, radius)
            }.getOrElse { failure ->
                pendingDamagePlans.release(zoneId, sequence)
                state.log(Level.SEVERE, "Could not plan farm pest crop damage for $zoneId", failure)
                return@runAsync
            }
            val returned = tasks.runSync(token) {
                pendingDamagePlans.release(zoneId, sequence)
                if (!active(runtime) || runtime.state.sequence != sequence) return@runSync
                val currentDamages = runtime.state.pestDamagedCrops.toMutableList()
                val currentPositions = currentDamages.mapTo(hashSetOf(), FarmCropDamage::position)
                val currentRemaining = FarmDamageBudget.remaining(
                    blockRegistry.beds(runtime.settings.id).size,
                    currentDamages.size,
                    safety.maximumPercent,
                    safety.minimumRemaining,
                    safety.pestMaximum,
                )
                val eligible = plan.asSequence().flatMap { it.candidates.asSequence() }.distinct().mapNotNull { position ->
                    if (position in currentPositions) return@mapNotNull null
                    val soil = position.block() ?: return@mapNotNull null
                    val crop = soil.getRelative(org.bukkit.block.BlockFace.UP)
                    if (crop.type.name !in runtime.settings.crops || MaterialRules.isFixedBlockCrop(crop.type)) return@mapNotNull null
                    position to (soil to crop)
                }.toMap()
                val targets = FarmPestCropPlanner.select(
                    plans = plan,
                    eligible = eligible.keys,
                    alreadyDamaged = currentPositions,
                    totalLimit = currentRemaining,
                    perPestLimit = perPest,
                ).mapNotNull { (pestId, position) ->
                    val blocks = eligible[position] ?: return@mapNotNull null
                    Triple(pestId, blocks.first, blocks.second)
                }
                blockLedger.captureActiveCrops(targets.map { it.second }, runtime.settings.id)
                blockRegistry.addBeds(runtime.settings.id, targets.map { it.second.toFarmPlotPosition() })
                targets.forEach { (pestId, soil, crop) ->
                    val position = soil.toFarmPlotPosition()
                    val cropName = crop.type.name
                    currentDamages += FarmCropDamage(position, cropName)
                    currentPositions += position
                    val cropData = crop.blockData
                    crop.setType(Material.AIR, false)
                    if (settings().particles) runtime.region.world.spawnParticle(
                        Particle.BLOCK, crop.location.toCenterLocation().add(0.0, 0.65, 0.0),
                        4, 0.22, 0.3, 0.22, 0.03, cropData,
                    )
                    debug.event(
                        "farm_pest_ate_crop", "zone" to runtime.settings.id, "sequence" to sequence,
                        "pest" to pestId, "crop" to cropName, "x" to crop.x, "y" to crop.y, "z" to crop.z,
                    )
                }
                if (targets.isNotEmpty()) {
                    transitions.apply(
                        runtime,
                        EngineResult(runtime.state.copy(pestDamagedCrops = currentDamages), accepted = true),
                        null,
                    )
                }
            }
            if (!returned) pendingDamagePlans.release(zoneId, sequence)
        }
        if (!scheduled) pendingDamagePlans.release(zoneId, sequence)
    }

    fun removeNestAt(runtime: FarmRuntime, position: FarmPlotPosition, reason: String) {
        removeNest(PestNestKey(runtime.settings.id, position), reason)
    }

    fun clear(runtime: FarmRuntime, reason: String) {
        val zoneId = runtime.settings.id
        swords.clear(zoneId)
        removePests(runtime, activePests(runtime), reason)
        nestEntities.keys.filter { it.zoneId == runtime.settings.id }.toList().forEach { removeNest(it, reason) }
        reconciledSequences.remove(zoneId)
        pestIds.remove(zoneId)
        pendingDamagePlans.clearZone(zoneId)
    }

    fun cleanup(reason: String) {
        swords.cleanup()
        val owned = entityLookup.inAllWorlds().filter { ownsPest(it) || ownsNest(it) }
        owned.forEach(Entity::remove)
        pestIds.clear()
        nestEntities.clear()
        reconciledSequences.clear()
        pendingDamagePlans.clear()
        if (owned.isNotEmpty()) debug.event("farm_pest_cleanup", "count" to owned.size, "reason" to reason)
    }

    fun beforeReload() = pendingDamagePlans.clear()

    private fun ensureNests(runtime: FarmRuntime) {
        if (runtime.state.pestNestsInitialized) return
        val candidates = beds.discover(runtime).filter { position ->
            position.block()?.getRelative(org.bukkit.block.BlockFace.UP)?.type?.name?.let(runtime.settings.crops::contains) == true
        }
        val safety = runtime.settings.damageSafety
        val safeNestCount = minOf(
            runtime.settings.pestNestCount,
            FarmDamageBudget.remaining(
                blockRegistry.beds(runtime.settings.id).size,
                runtime.state.pestDamagedCrops.size,
                safety.maximumPercent,
                safety.minimumRemaining,
                safety.pestMaximum,
            ),
        )
        val centers = if (safeNestCount == 0) emptyList() else FarmIncidentPlanner.compactCenters(
            candidates,
            safeNestCount,
            minimumSpacing = runtime.settings.pestNestMinSpacing,
            selectionIndex = runtime.state.placementSequence * 53L + 11L,
        )
        if (centers.size < safeNestCount && !runtime.preparationChunksLoaded()) {
            return
        }
        val damages = runtime.state.pestDamagedCrops.toMutableList()
        val nestBlocks = centers.mapNotNull { position ->
            val soil = position.block() ?: return@mapNotNull null
            val crop = soil.getRelative(org.bukkit.block.BlockFace.UP)
            if (crop.type.name !in runtime.settings.crops) return@mapNotNull null
            Triple(position, soil, crop)
        }
        blockLedger.captureActiveCrops(nestBlocks.map { it.second }, runtime.settings.id)
        val nests = nestBlocks.map { (position, _, crop) ->
            if (damages.none { it.position == position }) damages += FarmCropDamage(position, crop.type.name)
            crop.setType(Material.AIR, false)
            FarmPestNest(position, runtime.settings.pestNestHealth)
        }
        var next = runtime.state.copy(
            pestNestsInitialized = true,
            pestNests = nests,
            pestDamagedCrops = damages,
            incidentRequired = nests.size + runtime.settings.pestSpawnsPerNest * nests.size,
        )
        transitions.apply(runtime, EngineResult(next, accepted = true), null)
        debug.event(
            "farm_pest_nests_created",
            "zone" to runtime.settings.id,
            "sequence" to runtime.state.sequence,
            "nests" to nests.size,
            "safety_limited" to (safeNestCount < runtime.settings.pestNestCount),
        )
        if (nests.isEmpty()) {
            if (runtime.state.orderId in runtime.orders) {
                transitions.apply(runtime, FarmShiftEngine.finishPestIncidentIfClear(runtime.state), null)
            }
            return
        }
        val players = audience.players(runtime.region).filter { eligible(runtime, it) }
        var spawnedState = runtime.state
        nests.take(runtime.settings.pestMaxAlive).forEachIndexed { index, nest ->
            val location = nest.position.location()?.add(0.5, 1.0, 0.5) ?: return@forEachIndexed
            if (spawnPest(runtime, location, players.getOrNull(index % players.size.coerceAtLeast(1))) != null) {
                spawnedState = spawnedState.copy(
                    pestAlive = spawnedState.pestAlive + 1,
                    pestNests = spawnedState.pestNests.map {
                        if (it.position == nest.position) it.copy(spawned = 1) else it
                    },
                )
            }
        }
        transitions.apply(runtime, EngineResult(spawnedState, accepted = true), null)
    }

    private fun ensureNestEntities(runtime: FarmRuntime) {
        val activeKeys = runtime.state.pestNests.mapTo(mutableSetOf()) { PestNestKey(runtime.settings.id, it.position) }
        nestEntities.keys.filter { it.zoneId == runtime.settings.id && it !in activeKeys }.toList().forEach {
            removeNest(it, "state_removed")
        }
        runtime.state.pestNests.forEach { nest ->
            val key = PestNestKey(runtime.settings.id, nest.position)
            val soil = nest.position.block()
            if (soil == null || !FarmSurfacePolicy.isOutdoorBed(soil)) {
                removeNest(key, "covered_or_missing_surface")
                return@forEach
            }
            val expected = Triple(runtime.settings.id, nest.position, runtime.state.sequence)
            val activeEntities = nestEntities[key].orEmpty().mapNotNull(Bukkit::getEntity)
                .distinctBy(Entity::getUniqueId)
                .filter { nestIdentity(it) == expected }
            nestEntities[key] = activeEntities.mapTo(mutableSetOf(), Entity::getUniqueId)
            val currentDisplay = activeEntities.filterIsInstance<ItemDisplay>().singleOrNull()
            val currentHitbox = activeEntities.filterIsInstance<Interaction>().singleOrNull()
            if (currentDisplay != null && currentHitbox != null && activeEntities.size == NEST_ENTITY_COUNT &&
                nestRole(currentDisplay) == PestNestRole.DISPLAY && nestRole(currentHitbox) == PestNestRole.HITBOX
            ) {
                FarmPestNestScene.apply(currentDisplay, currentHitbox, runtime.settings, nest.health)
                return@forEach
            }
            removeNest(key, "reconcile")
            val top = if (soil.type == Material.FARMLAND) 0.9375 else 1.0
            val base = soil.location.add(0.5, top, 0.5)
            val display = runtime.region.world.spawn(base, ItemDisplay::class.java) { entity ->
                entity.setItemStack(ItemStack(Material.MANGROVE_ROOTS))
                entity.isPersistent = false
                markNest(entity, runtime, nest.position, PestNestRole.DISPLAY)
            }
            val hitbox = runtime.region.world.spawn(base, Interaction::class.java) { entity ->
                entity.isPersistent = false
                entity.customName(locale.render(MessageKey.FARM_PEST_NEST_NAME))
                entity.isCustomNameVisible = true
                markNest(entity, runtime, nest.position, PestNestRole.HITBOX)
            }
            FarmPestNestScene.apply(display, hitbox, runtime.settings, nest.health)
            nestEntities[key] = mutableSetOf(display.uniqueId, hitbox.uniqueId)
        }
    }

    private fun activePests(runtime: FarmRuntime): List<LivingEntity> {
        val matching = pestIds[runtime.settings.id].orEmpty().asSequence().mapNotNull(Bukkit::getEntity)
            .filterIsInstance<LivingEntity>().filter { entity ->
            entity.isValid && entity.persistentDataContainer.get(pestZoneKey, PersistentDataType.STRING) == runtime.settings.id &&
                entity.persistentDataContainer.get(pestSequenceKey, PersistentDataType.LONG) == runtime.state.sequence
        }.sortedBy { it.uniqueId.toString() }.toList()
        pestIds[runtime.settings.id] = matching.mapTo(mutableSetOf(), LivingEntity::getUniqueId)
        return matching
    }

    private fun spawnPest(runtime: FarmRuntime, preferred: Location, target: Player?): LivingEntity? {
        val location = spawnLocator.find(runtime.region, preferred, runtime.settings.pestSpawnRadius) ?: run {
            debug.event("farm_pest_spawn_failed", "zone" to runtime.settings.id, "reason" to "no_safe_location")
            return null
        }
        val entity = runtime.region.world.spawnEntity(location, EntityType.valueOf(runtime.settings.pestEntity)) as? LivingEntity
            ?: return null
        entity.persistentDataContainer.set(pestZoneKey, PersistentDataType.STRING, runtime.settings.id)
        entity.persistentDataContainer.set(pestSequenceKey, PersistentDataType.LONG, runtime.state.sequence)
        entity.isPersistent = false
        mobDespawns.setRemoveWhenFarAway(entity, false)
        if (entity.type == EntityType.SILVERFISH) entity.getAttribute(Attribute.SCALE)?.baseValue = 2.0
        entity.isGlowing = true
        (entity as? Mob)?.target = target
        entity.customName(locale.render(MessageKey.FARM_PEST_NAME, target))
        entity.isCustomNameVisible = true
        pestIds.getOrPut(runtime.settings.id) { mutableSetOf() } += entity.uniqueId
        debug.event(
            "farm_pest_spawned",
            "zone" to runtime.settings.id,
            "sequence" to runtime.state.sequence,
            "entity" to entity.type,
            "uuid" to entity.uniqueId,
            "x" to location.blockX,
            "y" to location.blockY,
            "z" to location.blockZ,
        )
        return entity
    }

    private fun removePests(runtime: FarmRuntime, entities: Collection<LivingEntity>, reason: String) {
        entities.forEach { entity ->
            pestIds[runtime.settings.id]?.remove(entity.uniqueId)
            entity.remove()
        }
        if (entities.isNotEmpty()) {
            debug.event("farm_pests_removed", "zone" to runtime.settings.id, "count" to entities.size, "reason" to reason)
        }
    }

    private fun removeNest(key: PestNestKey, reason: String) {
        val tracked = nestEntities.remove(key).orEmpty()
        tracked.forEach { Bukkit.getEntity(it)?.remove() }
        if (tracked.isNotEmpty()) {
            debug.event(
                "farm_pest_nest_entities_removed",
                "zone" to key.zoneId,
                "count" to tracked.size,
                "reason" to reason,
            )
        }
    }

    private fun markNest(entity: Entity, runtime: FarmRuntime, position: FarmPlotPosition, role: PestNestRole) {
        entity.persistentDataContainer.set(nestZoneKey, PersistentDataType.STRING, runtime.settings.id)
        entity.persistentDataContainer.set(nestSequenceKey, PersistentDataType.LONG, runtime.state.sequence)
        entity.persistentDataContainer.set(nestXKey, PersistentDataType.INTEGER, position.x)
        entity.persistentDataContainer.set(nestYKey, PersistentDataType.INTEGER, position.y)
        entity.persistentDataContainer.set(nestZKey, PersistentDataType.INTEGER, position.z)
        entity.persistentDataContainer.set(nestRoleKey, PersistentDataType.STRING, role.name)
    }

    private fun nestIdentity(entity: Entity): Triple<String, FarmPlotPosition, Long>? {
        val data = entity.persistentDataContainer
        val zoneId = data.get(nestZoneKey, PersistentDataType.STRING) ?: return null
        val sequence = data.get(nestSequenceKey, PersistentDataType.LONG) ?: return null
        val x = data.get(nestXKey, PersistentDataType.INTEGER) ?: return null
        val y = data.get(nestYKey, PersistentDataType.INTEGER) ?: return null
        val z = data.get(nestZKey, PersistentDataType.INTEGER) ?: return null
        return Triple(zoneId, FarmPlotPosition(entity.world.name, x, y, z), sequence)
    }

    private fun nestRole(entity: Entity): PestNestRole? = entity.persistentDataContainer
        .get(nestRoleKey, PersistentDataType.STRING)
        ?.let { runCatching { PestNestRole.valueOf(it) }.getOrNull() }

    private fun reconcileLifecycle(runtime: FarmRuntime) {
        val zoneId = runtime.settings.id
        if (reconciledSequences[zoneId] == runtime.state.sequence) return
        pestIds.remove(zoneId)
        nestEntities.keys.removeIf { it.zoneId == zoneId }
        val loaded = entityLookup.inWorld(runtime.region.world).filter { entity ->
            entity.persistentDataContainer.get(pestZoneKey, PersistentDataType.STRING) == zoneId ||
                entity.persistentDataContainer.get(nestZoneKey, PersistentDataType.STRING) == zoneId
        }
        loaded.forEach { entity ->
            val pestSequence = entity.persistentDataContainer.get(pestSequenceKey, PersistentDataType.LONG)
            val nest = nestIdentity(entity)
            when {
                ownsPest(entity) && pestSequence == runtime.state.sequence && entity is LivingEntity ->
                    pestIds.getOrPut(zoneId, ::linkedSetOf) += entity.uniqueId
                nest != null && nest.first == zoneId && nest.third == runtime.state.sequence ->
                    nestEntities.getOrPut(PestNestKey(zoneId, nest.second), ::linkedSetOf) += entity.uniqueId
                else -> entity.remove()
            }
        }
        reconciledSequences[zoneId] = runtime.state.sequence
    }

    private fun hasTrackedLifecycle(zoneId: String): Boolean =
        zoneId in reconciledSequences || pestIds[zoneId].isNullOrEmpty().not() || nestEntities.keys.any { it.zoneId == zoneId }

    private fun active(runtime: FarmRuntime): Boolean =
        runtime.state.phase == FarmPhase.INCIDENT &&
            (runtime.state.incidentType ?: FarmIncidentType.PESTS) == FarmIncidentType.PESTS

    private fun eligible(runtime: FarmRuntime, player: Player) =
        player.isOnline && !player.isDead && player.gameMode != GameMode.SPECTATOR &&
            !access.isAdminEditing(player) && runtime.region.contains(player.location) &&
            access.hasAccess(player, runtime.settings.permission)

    private companion object {
        const val NEST_ENTITY_COUNT = 2
    }
}
