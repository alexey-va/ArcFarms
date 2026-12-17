package ru.ruscrafting.farms.paper.farm.harvest.workers

import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.entity.Villager
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmHarvestCropIndex
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.platform.FarmBlockPassability
import ru.ruscrafting.farms.paper.platform.FarmMobDespawnPolicy
import ru.ruscrafting.farms.paper.platform.FarmMobNavigation
import java.util.UUID

/** Two ambient field hands. No access to crop commits, inventory transfers or shift transitions. */
internal class FarmHarvestWorkers(
    plugin: Plugin,
    private val index: FarmHarvestCropIndex,
    private val points: FarmPointProvider,
    private val mobNavigation: FarmMobNavigation,
    private val mobDespawns: FarmMobDespawnPolicy,
    private val passability: FarmBlockPassability,
    private val settings: () -> ArcFarmsConfig,
    private val debug: ArcFarmsDebug,
    private val control: FarmHarvestWorkerControl = PaperFarmHarvestWorkerControl,
) {
    private enum class Stage { REST, SETTLING, TO_BED, CUT, GATHER, LIFT, TO_CART, UNLOAD }

    private class Hand(val slot: Int, var due: Long) {
        var id: UUID? = null
        var stage = Stage.REST
        var bed: WorkerBed? = null
        var home: WorkerLanding? = null
        var lastBed: FarmPlotPosition? = null
        var steps: Location? = null
        var movedAt = 0L
        var started = 0L
        var retried = false
        var rerouted = false
        var emptyProbes = 0
        var failedFieldTrips = 0
        var deliveries = 0
        var reason = "waiting"
        val tool get() = if (slot == 0) Material.WOODEN_HOE else Material.IRON_HOE

        fun pose(stage: Stage, due: Long) {
            this.stage = stage
            this.due = due
            reason = "ok"
        }

        fun villager(): Villager? = id?.let(Bukkit::getEntity) as? Villager
    }

    private class Crew(val sequence: Long, val field: FarmHarvestWorkerField, now: Long) {
        val hands = listOf(Hand(0, now), Hand(1, now + 1_500L))
    }

    private val zoneKey = NamespacedKey(plugin, "harvest_worker_zone")
    private val crews = mutableMapOf<String, Crew>()
    private var requestingPath: UUID? = null

    fun owns(entity: Entity): Boolean = entity is Villager &&
        entity.persistentDataContainer.has(zoneKey, PersistentDataType.STRING)

    /** Paper fires EntityPathfindEvent synchronously. Reject unscripted villager work and wandering. */
    fun allowsPath(entity: Entity): Boolean = !owns(entity) || requestingPath == entity.uniqueId

    fun tick(runtime: FarmRuntime, players: List<Player>, now: Long) {
        val zone = runtime.settings.id
        val state = runtime.state
        if (state.phase != FarmPhase.HARVESTING || state.tornado != null || state.orderId !in runtime.orders ||
            players.isEmpty()
        ) return clear(zone)
        if (crews[zone]?.sequence != state.sequence) clear(zone)
        val crew = crews.getOrPut(zone) {
            Crew(state.sequence, FarmHarvestWorkerField(index, points, passability), now)
        }
        for (hand in crew.hands) {
            val mob = hand.villager()
            if (hand.id != null && (mob == null || !mob.isValid || !owns(mob) ||
                    !runtime.region.contains(mob.location) || !mob.location.isChunkLoaded)
            ) {
                retire(hand, now, "missing_or_outside")
                continue
            }
            if (now < hand.due) continue
            if (hand.stage == Stage.REST) {
                start(runtime, crew, hand, mob, players, now)
            } else if (mob != null) {
                advance(runtime, crew, hand, mob, now)
            }
        }
    }

    private fun start(runtime: FarmRuntime, crew: Crew, hand: Hand, existing: Villager?, players: List<Player>, now: Long) {
        val home = crew.field.landing(runtime, hand.slot)
            ?: return retire(hand, now, "no_landing")
        if (players.none { it.world == home.stand.world && it.location.distanceSquared(home.stand) <= VIEW_RANGE_SQUARED }) {
            return retire(hand, now, "out_of_view")
        }
        val other = crew.hands[1 - hand.slot]
        val bed = crew.field.nextBed(runtime, home.stand, other.bed?.soil, hand.lastBed)
        if (bed == null) {
            if (existing != null && ++hand.emptyProbes >= 8) return retire(hand, now, "no_ripe_beds")
            hand.due = now + 500L
            hand.reason = "seeking_ripe_bed"
            return
        }
        hand.emptyProbes = 0
        val mob = existing ?: spawn(runtime, hand, home.stand)
        hand.home = home
        hand.bed = bed
        hand.lastBed = bed.soil
        // GroundPathNavigation rejects a just-spawned entity until its first physics tick.
        // Leave movement enabled while it settles, or onGround may never become true.
        if (!mob.isOnGround) {
            mob.setAI(true)
            hand.started = now
            hand.pose(Stage.SETTLING, now + 250L)
        } else headToBed(hand, mob, now)
    }

    private fun headToBed(hand: Hand, mob: Villager, now: Long) {
        if (!depart(hand, mob, Stage.TO_BED, requireNotNull(hand.bed).spot, now)) {
            failedFieldTrip(hand, mob, now, "no_field_path")
        }
    }

    private fun spawn(runtime: FarmRuntime, hand: Hand, stand: Location): Villager {
        val mob = stand.world.spawn(stand, Villager::class.java) {
            it.persistentDataContainer.set(zoneKey, PersistentDataType.STRING, runtime.settings.id)
            it.isPersistent = false
            mobDespawns.setRemoveWhenFarAway(it, false)
            it.isInvulnerable = true
            it.isCollidable = false
            it.isSilent = true
            it.setAdult()
            it.setBreed(false)
            it.villagerType = if (hand.slot == 0) Villager.Type.PLAINS else Villager.Type.SAVANNA
            it.profession = Villager.Profession.FARMER
            it.villagerExperience = 1 // Keep the profession without assigning or claiming a workstation.
            it.recipes = emptyList()
            control.prepare(it)
            it.equipment.itemInMainHandDropChance = 0.0f
            hold(it, hand.tool)
        }
        hand.id = mob.uniqueId
        return mob
    }

    private fun advance(runtime: FarmRuntime, crew: Crew, hand: Hand, mob: Villager, now: Long) {
        val bed = requireNotNull(hand.bed)
        val home = requireNotNull(hand.home)
        if (!home.stand.isChunkLoaded || !home.focus.isChunkLoaded) return retire(hand, now, "landing_unloaded")
        if (hand.stage in AT_FIELD && !crew.field.stillRipe(runtime, bed)) {
            return rest(hand, mob, now, "picked_by_player")
        }
        when (hand.stage) {
            Stage.SETTLING -> {
                if (mob.isOnGround) headToBed(hand, mob, now)
                else if (now - hand.started >= STALL_MS) retire(hand, now, "no_footing")
            }
            Stage.TO_BED, Stage.TO_CART -> walk(runtime, crew, hand, mob, now)
            Stage.CUT -> {
                face(mob, bed.spot.focus, 18f)
                hand.pose(Stage.GATHER, now + 650L)
            }
            Stage.GATHER -> {
                face(mob, bed.spot.focus, 54f)
                mob.swingMainHand()
                val cargo = MaterialRules.harvestItemForCrop(bed.crop)
                hold(mob, cargo)
                contact(bed.spot.focus, cargo, Sound.BLOCK_CROP_BREAK)
                hand.pose(Stage.LIFT, now + 650L)
            }
            Stage.LIFT -> {
                face(mob, home.focus, 5f)
                if (!depart(hand, mob, Stage.TO_CART, home, now)) reroute(runtime, crew, hand, mob, now)
            }
            Stage.UNLOAD -> {
                mob.swingMainHand()
                contact(home.focus, MaterialRules.harvestItemForCrop(bed.crop), Sound.ITEM_BUNDLE_INSERT)
                hand.deliveries++
                debug.event("farm_worker_unloaded", "zone" to runtime.settings.id, "slot" to hand.slot, "crop" to bed.crop)
                rest(hand, mob, now, "delivered")
            }
            Stage.REST -> Unit
        }
    }

    private fun walk(runtime: FarmRuntime, crew: Crew, hand: Hand, mob: Villager, now: Long) {
        val carrying = hand.stage == Stage.TO_CART
        val bed = requireNotNull(hand.bed)
        val stop = if (carrying) requireNotNull(hand.home) else bed.spot
        val at = mob.location
        if (!stop.stand.isChunkLoaded) return retire(hand, now, "route_unloaded")
        hold(mob, if (carrying) MaterialRules.harvestItemForCrop(bed.crop) else hand.tool)
        if (mob.isOnGround && at.distanceSquared(stop.stand) <= REACHED_SQUARED) {
            if (!carrying) hand.failedFieldTrips = 0
            halt(mob)
            face(mob, stop.focus, if (carrying) 23f else 51f)
            mob.swingMainHand()
            hand.pose(if (carrying) Stage.UNLOAD else Stage.CUT, now + 750L)
            return
        }
        if (at.distanceSquared(requireNotNull(hand.steps)) >= 0.09) {
            hand.movedAt = now
            hand.steps = at
            hand.retried = false
        }
        val stalled = now - hand.movedAt
        if (now - hand.started >= MAX_LEG_MS || stalled >= STALL_MS) {
            if (carrying) reroute(runtime, crew, hand, mob, now)
            else failedFieldTrip(hand, mob, now, "bed_unreachable")
        } else if (stalled >= 1_000L && !hand.retried) {
            hand.retried = true
            navigate(mob, stop.stand)
        }
    }

    private fun failedFieldTrip(hand: Hand, mob: Villager, now: Long, reason: String) {
        // Finding a ripe bed or getting a path from Paper says nothing about actual arrival.
        if (++hand.failedFieldTrips >= MAX_FAILED_FIELD_TRIPS) {
            retire(hand, now, "${reason}_paused", FIELD_BACKOFF_MS)
        } else rest(hand, mob, now, reason)
    }

    private fun reroute(runtime: FarmRuntime, crew: Crew, hand: Hand, mob: Villager, now: Long) {
        if (hand.rerouted) return retire(hand, now, "cart_unreachable")
        val alternative = crew.field.landing(runtime, hand.slot, blocked = hand.home?.stand)
        if (alternative == null || !depart(hand, mob, Stage.TO_CART, alternative, now)) {
            return retire(hand, now, "cart_unreachable")
        }
        hand.home = alternative
        hand.rerouted = true
    }

    private fun depart(hand: Hand, mob: Villager, stage: Stage, stop: WorkerLanding, now: Long): Boolean {
        if (!mob.isValid || !stop.stand.isChunkLoaded) return false
        mob.setAI(true)
        if (!navigate(mob, stop.stand)) return false
        hand.steps = mob.location
        hand.retried = false
        hand.started = now
        hand.movedAt = now
        hand.pose(stage, now)
        return true
    }

    private fun navigate(mob: Villager, to: Location): Boolean {
        requestingPath = mob.uniqueId
        return try {
            mobNavigation.moveTo(mob, to, 0.68)
        } finally {
            requestingPath = null
        }
    }

    private fun halt(mob: Villager) {
        control.stop(mob)
        mob.setAI(false)
    }

    private fun face(mob: Villager, focus: Location, pitch: Float) {
        val towards = focus.toVector().subtract(mob.location.toVector()).setY(0.0)
        if (towards.lengthSquared() > 0.001) mob.setRotation(mob.location.setDirection(towards).yaw, pitch)
    }

    private fun hold(mob: Villager, item: Material) {
        // Vanilla ShowTradesToPlayer can empty the crossed hands when a visitor stands close.
        if (mob.equipment.itemInMainHand.type != item) mob.equipment.setItemInMainHand(ItemStack(item), true)
    }

    private fun contact(at: Location, crop: Material, sound: Sound) {
        val config = settings()
        if (config.particles) at.world.spawnParticle(Particle.ITEM, at, 5, 0.17, 0.12, 0.17, 0.04, ItemStack(crop))
        if (config.sounds) at.world.playSound(at, sound, 0.32f, 1.1f)
    }

    private fun rest(hand: Hand, mob: Villager, now: Long, reason: String) {
        halt(mob)
        hold(mob, hand.tool)
        mob.setRotation(mob.location.yaw, 0f)
        hand.bed = null
        hand.rerouted = false
        hand.pose(Stage.REST, now + if (reason == "delivered") 3_000L + hand.slot * 500L else 1_500L)
        hand.reason = reason
    }

    private fun retire(hand: Hand, now: Long?, reason: String, backoffMs: Long = 3_000L) {
        hand.villager()?.takeIf(::owns)?.remove()
        hand.id = null
        hand.home = null
        hand.bed = null
        hand.rerouted = false
        hand.failedFieldTrips = 0
        hand.pose(Stage.REST, now?.plus(backoffMs) ?: 0L)
        hand.reason = reason
    }

    fun clear(zoneId: String) {
        crews.remove(zoneId)?.hands?.forEach { it.villager()?.takeIf(::owns)?.remove() }
    }

    fun cleanup() {
        crews.clear()
        Bukkit.getWorlds().forEach { world -> world.entities.filter(::owns).forEach(Entity::remove) }
    }

    fun onChunkLoad(chunk: Chunk) {
        if (chunk.isEntitiesLoaded) removeOrphans(chunk.entities.asList())
    }

    fun removeOrphans(entities: List<Entity>) {
        entities.filter(::owns).forEach { entity ->
            val zone = entity.persistentDataContainer.get(zoneKey, PersistentDataType.STRING)
            if (crews[zone]?.hands?.any { it.id == entity.uniqueId } != true) entity.remove()
        }
    }

    fun onChunkUnload(chunk: Chunk) {
        for (crew in crews.values) for (hand in crew.hands) {
            val at = hand.villager()?.location ?: continue
            if (at.world == chunk.world && at.blockX shr 4 == chunk.x && at.blockZ shr 4 == chunk.z) {
                retire(hand, null, "chunk_unloaded")
            }
        }
    }

    fun diagnostics(zoneId: String): String = crews[zoneId]?.hands?.joinToString(",") { hand ->
        "w${hand.slot + 1}=${hand.stage}/${hand.reason}/${hand.deliveries}"
    } ?: "inactive"

    private companion object {
        val AT_FIELD = setOf(Stage.SETTLING, Stage.TO_BED, Stage.CUT, Stage.GATHER)
        const val VIEW_RANGE_SQUARED = 48.0 * 48.0
        const val REACHED_SQUARED = 0.85 * 0.85
        const val MAX_FAILED_FIELD_TRIPS = 3
        const val FIELD_BACKOFF_MS = 15_000L
        const val STALL_MS = 3_500L
        const val MAX_LEG_MS = 22_000L
    }
}

/** Native path and pickup controls absent from the pinned MockBukkit villager. */
internal interface FarmHarvestWorkerControl {
    fun prepare(mob: Villager)
    fun stop(mob: Villager)
}

internal object PaperFarmHarvestWorkerControl : FarmHarvestWorkerControl {
    override fun prepare(mob: Villager) {
        mob.canPickupItems = false
        mob.pathfinder.setCanOpenDoors(false)
    }

    override fun stop(mob: Villager) = mob.pathfinder.stopPathfinding()
}
