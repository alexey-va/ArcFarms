package ru.ruscrafting.farms.paper.farm.incident.fire

import io.papermc.paper.event.entity.EntityLoadCrossbowEvent
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.block.Action
import org.bukkit.event.entity.EntityShootBowEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftEngine
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.platform.FarmBlockPassability

internal data class FireKey(val zoneId: String, val index: Int)

/** Real fire hotspots whose spread and block damage are suppressed by [FarmEventRouter]. */
internal class FarmBarnFireIncident(
    private val settings: () -> ArcFarmsConfig,
    private val debug: ArcFarmsDebug,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val state: WorksiteStatePort,
    private val points: FarmPointProvider,
    private val transitions: FarmTransitionSink,
    private val blockPassability: FarmBlockPassability,
    displays: PaperPacketDisplays,
) {
    private val flames = FarmBarnFlames(displays, access)
    private val hose = FarmFireHoseVisual(displays, access, blockPassability)
    private val blocks = mutableMapOf<FireKey, FarmPointPosition>()
    private val nextSpreadAt = mutableMapOf<String, Long>()
    private val retiring = mutableMapOf<String, List<FarmPointPosition>>()
    private val unavailableSequences = mutableMapOf<String, Long>()

    fun initialize(runtime: FarmRuntime): Boolean {
        if (!active(runtime)) return false
        val anchor = points.resolve(runtime, FarmPointKind.PEN)
        val interior = FarmBarnInterior(runtime, anchor, blockPassability)
        val previous = runtime.state.specialIncident
        val zone = runtime.settings.id
        if (previous != null) {
            val ignited = runtime.state.incidentProgress + previous.active.size
            if (zone !in retiring && previous.points.indices.all { index ->
                    (index < ignited && index !in previous.active) || interior.usable(previous.points[index], index in previous.active)
                }) return true
            // Do not extinguish, forget or relocate any old flame until every affected chunk is present.
            val old = retiring.getOrPut(zone) { previous.active.map { previous.points[it] } }
            if (interior.pending || !retireSaved(runtime, old)) return false
            clear(zone, "interior_migration")
        } else if (interior.pending) return false
        val required = previous?.points?.size ?: runtime.settings.barnFire.hotspotCount
        val hotspots = interior.plan(required)
        if (hotspots.isEmpty() || (previous != null && hotspots.size != required)) {
            logUnavailable(runtime, anchor, "insufficient_interior_supports candidates=${hotspots.size} required=$required")
            return false
        }
        if (previous != null) {
            // The order of the new list is immaterial. Completed indices and credits are unchanged.
            runtime.state = runtime.state.copy(specialIncident = previous.copy(points = hotspots))
            state.persistAsync()
            return true
        }
        val result = FarmShiftEngine.initializeBarnFire(
            runtime.state,
            hotspots,
            runtime.settings.barnFire.initialHotspotCount.coerceAtMost(hotspots.size),
        )
        if (!result.accepted) return false
        runtime.state = result.state
        state.persistAsync()
        debug.event(
            "farm_barn_fire_initialized",
            "zone" to runtime.settings.id,
            "sequence" to runtime.state.sequence,
            "hotspots" to hotspots.size,
            "initial_hotspots" to runtime.state.specialIncident?.active?.size,
            "anchor" to "${anchor.x},${anchor.y},${anchor.z}",
        )
        return true
    }

    private fun retireSaved(runtime: FarmRuntime, old: List<FarmPointPosition>): Boolean {
        val positions = old.mapNotNull { it.location() }
        if (positions.size != old.size || positions.any {
                it.world !== runtime.region.world || !runtime.region.contains(it) || !it.isChunkLoaded
            }) return false
        for (at in positions) {
            val block = at.block
            if (block.type == Material.FIRE) block.setType(Material.AIR, false)
            if (block.type == Material.FIRE) return false
        }
        return true
    }

    fun initializationPending(runtime: FarmRuntime): Boolean {
        if (runtime.settings.id in retiring) return true
        val anchor = points.resolve(runtime, FarmPointKind.PEN)
        return FarmBarnInterior(runtime, anchor, blockPassability).pending
    }

    fun ensure(runtime: FarmRuntime) {
        if (!active(runtime)) {
            clear(runtime.settings.id, "inactive")
            return
        }
        if (!initialize(runtime)) {
            if (!initializationPending(runtime)) {
                clear(runtime.settings.id, "no_supported_interior")
                transitions.apply(runtime, FarmShiftEngine.skipUnavailableIncident(runtime.state, FarmIncidentType.BARN_FIRE), null)
            }
            return
        }
        val incident = runtime.state.specialIncident ?: return
        blocks.keys.filter { it.zoneId == runtime.settings.id && it.index !in incident.active }
            .toList().forEach { remove(it, "extinguished") }
        val interior = FarmBarnInterior(runtime, points.resolve(runtime, FarmPointKind.PEN), blockPassability)
        var spawnBudget = runtime.settings.barnFire.spawnPerTick
        incident.active.sorted().forEach { index ->
            val point = incident.points.getOrNull(index) ?: return@forEach
            val key = FireKey(runtime.settings.id, index)
            val location = point.location() ?: return@forEach
            if (!location.world.isChunkLoaded(location.blockX shr 4, location.blockZ shr 4)) return@forEach
            val block = location.block
            if (block.type == Material.FIRE && blocks[key] == point && flames.contains(key)) return@forEach
            if (blocks.containsKey(key) && (block.type != Material.FIRE || blocks[key] != point)) remove(key, "lost_fire")
            if (spawnBudget == 0 && block.type != Material.FIRE) return@forEach
            if ((block.type != Material.AIR && block.type != Material.FIRE) || !interior.supported(location)) {
                logUnavailable(runtime, point, "blocked_interior_support index=$index block=${block.type.name}")
                return@forEach
            }
            if (block.type == Material.AIR) interior.ignite(location)
            if (block.type == Material.FIRE) {
                blocks[key] = point
                // Adopt all existing fires for protection immediately, rebuilding visuals in bounded batches.
                if (spawnBudget > 0) {
                    flames.show(runtime, key, location)
                    spawnBudget--
                }
            }
        }
    }

    fun update(runtimes: Collection<FarmRuntime>, tick: Long) {
        hose.update(runtimes, tick.toInt())
        runtimes.forEach { runtime ->
            if (!active(runtime)) {
                if (runtime.settings.id in nextSpreadAt) clear(runtime.settings.id, "inactive")
                return@forEach
            }
            if (runtime.settings.id in retiring) {
                if (tick % 10L == 0L) ensure(runtime)
                return@forEach
            }
            spread(runtime, tick)
            val activeCount = runtime.state.specialIncident?.active?.size ?: 0
            val materializedCount = blocks.keys.count { it.zoneId == runtime.settings.id && flames.contains(it) }
            if (materializedCount < activeCount || tick % 10L == 0L) ensure(runtime)
            if (!settings().particles || tick % runtime.settings.barnFire.flameParticleIntervalTicks != 0L) return@forEach
            val viewers = audience.players(runtime.region)
            if (viewers.isEmpty()) return@forEach
            particleHotspots(runtime, tick).forEach plume@ { index ->
                val base = runtime.state.specialIncident?.points?.getOrNull(index)?.location() ?: return@plume
                if (!base.world.isChunkLoaded(base.blockX shr 4, base.blockZ shr 4) || base.block.type != Material.FIRE) return@plume
                val smoke = base.clone().add(0.0, 0.95, 0.0)
                val plume = base.clone().add(0.12, 1.8, 0.0)
                viewers.forEach { viewer ->
                    if (viewer.location.distanceSquared(base) <= 48.0 * 48.0) {
                        viewer.spawnParticle(Particle.LARGE_SMOKE, smoke, 2, 0.13, 0.16, 0.13, 0.02)
                        viewer.spawnParticle(Particle.LARGE_SMOKE, plume, 1, 0.22, 0.22, 0.22, 0.012)
                    }
                }
            }
        }
    }

    fun spray(event: PlayerInteractEvent, runtime: FarmRuntime): Boolean {
        if (!active(runtime) || event.hand != EquipmentSlot.HAND ||
            event.action !in setOf(Action.RIGHT_CLICK_AIR, Action.RIGHT_CLICK_BLOCK)
        ) return false
        event.setUseInteractedBlock(Event.Result.DENY)
        event.setUseItemInHand(Event.Result.DENY)
        event.isCancelled = true
        return spray(event.player, runtime)
    }

    /** Late fallback if a modeled CROSSBOW reaches Paper's load event. */
    fun spray(event: EntityLoadCrossbowEvent, runtime: FarmRuntime): Boolean {
        val player = event.entity as? Player ?: return false
        if (!active(runtime)) return false
        event.isCancelled = true
        event.setConsumeItem(false)
        return spray(player, runtime)
    }

    /** A previously charged service item still cannot release a vanilla projectile. */
    fun spray(event: EntityShootBowEvent, runtime: FarmRuntime): Boolean {
        val player = event.entity as? Player ?: return false
        if (!active(runtime)) return false
        event.isCancelled = true
        return spray(player, runtime)
    }

    private fun spray(player: Player, runtime: FarmRuntime): Boolean {
        if (!runtime.region.contains(player.location) || !access.hasAccess(player, runtime.settings.permission)) {
            audience.sendChat(player, MessageKey.ZONE_LOCKED)
            return true
        }
        if (runtime.settings.id in retiring) return true
        val config = runtime.settings.barnFire
        if (!access.allowInteraction(
                "farm-barn-fire:${runtime.settings.id}:${player.uniqueId}",
                config.sprayCooldownTicks * 50L,
            )
        ) return true
        val eye = player.eyeLocation
        val direction = eye.direction.normalize()
        val start = FarmWaterSpray.start(eye)
        val targets = runtime.state.specialIncident?.active.orEmpty().mapNotNull { index ->
            val at = blocks[FireKey(runtime.settings.id, index)]?.location() ?: return@mapNotNull null
            if (at.world !== start.world || !at.isChunkLoaded || at.block.type != Material.FIRE) return@mapNotNull null
            index to at.add(0.0, 0.55, 0.0)
        }
        val spray = FarmWaterSpray.cast(start, direction, player.mainHand, targets, config, blockPassability)
        val hits = spray.hits
        val viewers = if (settings().particles) audience.players(runtime.region).filter {
            it.world === start.world && it.location.distanceSquared(start) <= 48.0 * 48.0
        } else emptyList()
        val tick = Bukkit.getCurrentTick()
        if (hits.isEmpty()) {
            hose.fire(runtime, player, spray, viewers, tick, terminal = false)
            audience.sendActionBar(player, MessageKey.FARM_BARN_FIRE_AIM_HINT)
            if (settings().sounds) player.playSound(player.location, Sound.ITEM_BUCKET_EMPTY, 0.35f, 1.35f)
            return true
        }
        hits.forEachIndexed { index, hit ->
            val location = runtime.state.specialIncident?.points?.getOrNull(hit)?.location() ?: return@forEachIndexed
            remove(FireKey(runtime.settings.id, hit), "sprayed")
            if (index < MAX_IMPACTS || hit == hits.last()) {
                val at = location.clone().add(0.0, 0.55, 0.0)
                viewers.forEach { viewer ->
                    viewer.spawnParticle(Particle.SPLASH, at, 10, 0.36, 0.34, 0.36, 0.09)
                    viewer.spawnParticle(Particle.CLOUD, at, 3, 0.25, 0.22, 0.25, 0.025)
                }
            }
            if (settings().sounds) location.world.playSound(location, Sound.BLOCK_FIRE_EXTINGUISH, 1.1f, 0.9f)
            transitions.apply(runtime, FarmShiftEngine.extinguishBarnFire(runtime.state, hit, player.uniqueId), player)
        }
        // Applying the final hit clears the incident synchronously. Keep its brief water tail visible.
        hose.fire(runtime, player, spray, viewers, tick, terminal = !active(runtime))
        if (settings().sounds) player.playSound(player.location, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.55f, 1.35f)
        debug.event(
            "farm_barn_fire_extinguished",
            "zone" to runtime.settings.id,
            "sequence" to runtime.state.sequence,
            "hotspots" to hits.joinToString(","),
            "count" to hits.size,
            "player" to player.name,
        )
        return true
    }

    fun anchor(runtime: FarmRuntime): Location? = points.resolve(runtime, FarmPointKind.PEN).location()

    /** The shift retains the indices. A cancelled unload and a later reload both use normal ensure. */
    fun beforeChunkUnload(chunk: Chunk) {
        hose.beforeChunkUnload(chunk)
        blocks.filterValues { point ->
            point.world == chunk.world.name && (point.x.toIntFloor() shr 4) == chunk.x &&
                (point.z.toIntFloor() shr 4) == chunk.z
        }.keys.forEach { remove(it, "chunk_unload") }
    }

    fun clear(zoneId: String, reason: String) {
        blocks.keys.filter { it.zoneId == zoneId }.toList().forEach { remove(it, reason) }
        flames.clear(zoneId)
        hose.clear(zoneId, keepFinishingShot = reason == "inactive")
        retiring.remove(zoneId)
        nextSpreadAt.remove(zoneId)
    }

    fun cleanup(reason: String) {
        val removed = blocks.keys.toList().count { key -> remove(key, reason) }
        flames.cleanup()
        hose.cleanup()
        retiring.clear()
        nextSpreadAt.clear()
        unavailableSequences.clear()
        if (removed > 0) debug.event("farm_barn_fire_cleanup", "reason" to reason, "removed" to removed)
    }

    fun protects(location: Location): Boolean = blocks.values.any { it.sameBlock(location) } ||
        retiring.values.any { points -> points.any { it.sameBlock(location) } }

    private fun FarmPointPosition.sameBlock(location: Location): Boolean =
        world == location.world.name && x.toIntFloor() == location.blockX &&
            y.toIntFloor() == location.blockY && z.toIntFloor() == location.blockZ

    private fun spread(runtime: FarmRuntime, tick: Long) {
        val zoneId = runtime.settings.id
        val config = runtime.settings.barnFire
        val next = nextSpreadAt.getOrPut(zoneId) { tick + config.spreadIntervalTicks }
        if (tick < next) return
        nextSpreadAt[zoneId] = tick + config.spreadIntervalTicks
        val result = FarmShiftEngine.spreadBarnFire(runtime.state, config.spreadHotspotsPerPulse)
        if (!result.accepted) return
        runtime.state = result.state
        state.persistAsync()
        debug.event(
            "farm_barn_fire_spread",
            "zone" to zoneId,
            "sequence" to runtime.state.sequence,
            "active_hotspots" to runtime.state.specialIncident?.active?.size,
            "hotspot_cap" to runtime.state.incidentRequired,
        )
    }

    private fun particleHotspots(runtime: FarmRuntime, tick: Long): List<Int> {
        val limit = runtime.settings.barnFire.particleHotspotLimit
        if (limit <= 0) return emptyList()
        val active = runtime.state.specialIncident?.active.orEmpty().asSequence()
            .filter { FireKey(runtime.settings.id, it) in blocks }
            .sorted()
            .toList()
        if (active.size <= limit) return active
        val start = Math.floorMod(
            tick / runtime.settings.barnFire.flameParticleIntervalTicks,
            active.size.toLong(),
        ).toInt()
        return List(limit) { offset -> active[(start + offset) % active.size] }
    }

    private fun remove(key: FireKey, reason: String): Boolean {
        val point = blocks.remove(key) ?: return false
        flames.remove(key)
        val location = point.location()
        if (location?.block?.type == Material.FIRE) location.block.setType(Material.AIR, false)
        debug.event("farm_barn_fire_removed", "zone" to key.zoneId, "hotspot" to key.index, "reason" to reason)
        return true
    }

    private fun logUnavailable(runtime: FarmRuntime, anchor: FarmPointPosition, reason: String) {
        if (unavailableSequences.put(runtime.settings.id, runtime.state.placementSequence) == runtime.state.placementSequence) return
        state.log(
            java.util.logging.Level.WARNING,
            "ArcFarms barn fire could not start: zone=${runtime.settings.id} sequence=${runtime.state.placementSequence} " +
                "reason=$reason anchor=${anchor.world}:${anchor.x},${anchor.y},${anchor.z}",
        )
        debug.event("farm_barn_fire_unavailable", "zone" to runtime.settings.id, "sequence" to runtime.state.placementSequence, "reason" to reason)
    }

    private fun FarmPointPosition.location(): Location? = Bukkit.getWorld(world)?.let { Location(it, x, y, z, yaw, pitch) }

    private fun Double.toIntFloor(): Int = kotlin.math.floor(this).toInt()

    private fun active(runtime: FarmRuntime): Boolean = runtime.state.phase == FarmPhase.INCIDENT &&
        runtime.state.incidentType == FarmIncidentType.BARN_FIRE

    private companion object {
        const val MAX_IMPACTS = 8
    }
}
