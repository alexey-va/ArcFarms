package ru.ruscrafting.farms.paper

import net.kyori.adventure.text.Component
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.attribute.Attribute
import org.bukkit.entity.Entity
import org.bukkit.entity.Horse
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.domain.FarmCareTarget
import ru.ruscrafting.farms.domain.FarmMachinePosition
import ru.ruscrafting.farms.domain.FarmSeederFormation
import ru.ruscrafting.farms.domain.seederStage
import ru.ruscrafting.farms.paper.farm.care.FarmCareEntityKey
import ru.ruscrafting.farms.paper.farm.care.FarmImplementModel
import ru.ruscrafting.farms.paper.farm.care.FarmImplementScene
import ru.ruscrafting.farms.paper.farm.care.FarmSeederGuidance
import ru.ruscrafting.farms.paper.farm.care.FarmSeederPlacement
import ru.ruscrafting.farms.paper.farm.care.FarmSeederRole
import ru.ruscrafting.farms.paper.farm.placement.FarmSurfacePolicy
import ru.ruscrafting.farms.paper.platform.FarmMobDespawnPolicy
import ru.ruscrafting.farms.paper.platform.PaperFarmMobDespawnPolicy

internal class FarmSeederRig(
    val horse: Horse,
    val seats: Map<Int, Interaction>,
    val label: Component,
    val guidance: FarmSeederGuidance = FarmSeederGuidance(),
) {
    val entities: List<Entity> get() = listOf(horse) + seats.values
    val driver: Player? get() = horse.passengers.filterIsInstance<Player>().singleOrNull()
    fun riders(): Set<Player> = buildSet {
        driver?.let(::add)
        seats.values.filter { it.isValid }.forEach { seat -> seat.passengers.filterIsInstance<Player>().forEach(::add) }
    }

    fun role(player: Player): FarmSeederRole = when {
        driver == player -> FarmSeederRole.DRIVE
        seats.values.any { it.isValid && player in it.passengers } -> FarmSeederRole.HELP
        driver == null -> FarmSeederRole.BOARD
        seats.values.any { it.isValid && it.passengers.isEmpty() } -> FarmSeederRole.JOIN_HELPER
        else -> FarmSeederRole.FULL
    }
}

internal enum class FarmSeederMountResult { MOUNTED, OCCUPIED, RIDER_BUSY, FAILED }

/** Physical ownership stays with care. Replacement of a seat or a visual never recreates a healthy horse. */
internal class FarmSeederRigManager(
    plugin: Plugin,
    private val displays: PaperPacketDisplays,
    private val despawns: FarmMobDespawnPolicy = PaperFarmMobDespawnPolicy,
) {
    private val seatIndex = NamespacedKey(plugin, "farm_seeder_seat")
    private val transport = FarmSeederSeatTransport()

    fun movingPassenger(player: Player, destination: Location) = transport.owns(player, destination)
    private val rigs = mutableMapOf<FarmCareEntityKey, Scene>()

    private class Scene(val sequence: Long, val visual: FarmImplementScene) {
        var placement = FarmSeederPlacement()
        var spawns = 0
        var lastSpawn = 0L
        var failure: String? = null
        var failureAt = 0L
        fun failed(code: String): Nothing? {
            failure = code
            failureAt = System.nanoTime()
            return null
        }
        var rig: FarmSeederRig? = null
        var lastPosition: Location? = null
    }

    fun current(runtime: FarmRuntime, key: FarmCareEntityKey): FarmSeederRig? =
        rigs[key]?.takeIf { it.sequence == runtime.state.sequence }?.rig?.takeIf { it.horse.isValid }

    fun diagnostics(runtime: FarmRuntime): String {
        if (runtime.state.seederStage() == null) return "rig=idle"
        if (!runtime.state.preparationReleased) return "rig=waiting blocker=field_release retry=after_release"
        val target = runtime.state.careTargets.firstOrNull { it.role == ru.ruscrafting.farms.domain.FarmCareRole.SEEDER_HORSE }
            ?: return "rig=failed blocker=no_horse_target source=shift"
        val key = FarmCareEntityKey(runtime.settings.id, target.id)
        val scene = rigs[key]?.takeIf { it.sequence == runtime.state.sequence }
            ?: return "rig=waiting blocker=no_scene retry=next_care_pass"
        val rig = current(runtime, key)
        val seats = rig?.seats?.values?.count { it.isValid } ?: 0
        val expected = runtime.settings.seederPigCount
        val status = when {
            rig == null -> "waiting blocker=" + (scene.failure?.takeIf { scene.failureAt > scene.lastSpawn } ?: "horse_missing")
            seats < expected -> "partial blocker=seat_missing"
            scene.spawns > 1 || scene.failure != null -> "recovered"
            else -> "ready"
        }
        fun age(time: Long) = if (time == 0L) "unknown" else ((System.nanoTime() - time) / 1_000_000L).toString()
        val guidance = rig?.guidance?.diagnostics(runtime, rig.driver?.uniqueId, System.currentTimeMillis()) ?: "route=none"
        return "rig=$status horse_valid=${rig != null} driver=${rig?.driver != null} seats=$seats/$expected " +
            "swath_sections=${scene.visual.activeSections} work_radius=${runtime.settings.seederWorkingRadius} $guidance " +
            "spawns=${scene.spawns} spawn_age_ms=${age(scene.lastSpawn)} source=seeder " +
            "last_failure=${scene.failure ?: "none"} failure_age_ms=${age(scene.failureAt)} " +
            "retry=${if (rig == null || seats < expected) "next_care_pass" else "none"} ${scene.placement.diagnostics()}"
    }

    fun clear(key: FarmCareEntityKey) { rigs.remove(key)?.visual?.clear() }

    fun clearAll() {
        rigs.values.forEach { it.visual.clear() }
        rigs.clear()
    }

    fun ensure(
        runtime: FarmRuntime,
        target: FarmCareTarget,
        active: List<Entity>,
        label: Component,
        mark: (Entity) -> Unit,
        warn: (String) -> Unit,
        spawned: (Location) -> Unit,
    ): FarmSeederRig? {
        val key = FarmCareEntityKey(runtime.settings.id, target.id)
        if (rigs[key]?.sequence != runtime.state.sequence) clear(key)
        val scene = rigs.getOrPut(key) { Scene(runtime.state.sequence, FarmImplementScene(displays)) }
        val horse = active.filterIsInstance<Horse>().firstOrNull { it.isValid && usableHorse(runtime, it) }
        val at = horse?.location ?: run {
            scene.rig = null
            scene.visual.clear()
            val anchor = target.position
            val world = runtime.region.world
            if (anchor.world != world.name) return scene.failed("anchor_world")
            scene.placement.find(runtime, Location(world, anchor.x, anchor.y, anchor.z), warn)
                ?: return scene.failed("no_loaded_surface")
        }
        val added = mutableListOf<Entity>()
        try {
            val mount = horse ?: at.world.spawn(at, Horse::class.java) {
                it.setAdult()
                it.isPersistent = false
                despawns.setRemoveWhenFarAway(it, false)
                it.isInvulnerable = true
                it.isCollidable = false
                it.isGlowing = true
                it.isAware = false
                it.isTamed = true
                it.inventory.saddle = ItemStack(Material.SADDLE)
                it.getAttribute(Attribute.MOVEMENT_SPEED)?.baseValue = runtime.settings.seederHorseSpeed
                mark(it)
            }.also { added += it }
            if (!mount.isValid) {
                added.forEach(Entity::remove)
                return scene.failed("spawn_invalid")
            }
            if (mount.inventory.saddle?.type != Material.SADDLE) mount.inventory.saddle = ItemStack(Material.SADDLE)
            if (!mount.isGlowing) mount.isGlowing = true
            val existing = active.filterIsInstance<Interaction>().associateBy {
                it.persistentDataContainer.get(seatIndex, PersistentDataType.INTEGER)
            }
            val seats = mutableMapOf<Int, Interaction>()
            positions(runtime, at).forEachIndexed { index, position ->
                val destination = seatLocation(runtime, position, at.yaw) ?: return@forEachIndexed
                val seat = existing[index]?.takeIf { horse != null && it.isValid && it.world == at.world }
                    ?: at.world.spawn(destination, Interaction::class.java) {
                        it.interactionWidth = minOf(1.1f, runtime.settings.seederPigSpacing.toFloat())
                        it.interactionHeight = SEAT_HEIGHT
                        it.isResponsive = true
                        it.isPersistent = false
                        it.setGravity(false)
                        it.persistentDataContainer.set(seatIndex, PersistentDataType.INTEGER, index)
                        mark(it)
                    }.also { added += it }
                seats[index] = seat
            }
            val guidance = scene.rig?.takeIf { it.horse == mount }?.guidance ?: FarmSeederGuidance()
            val rig = FarmSeederRig(mount, seats, label, guidance)
            scene.rig = rig
            scene.lastPosition = null
            sync(runtime, scene, rig, mount.location)
            if (horse == null) {
                scene.placement = FarmSeederPlacement()
                scene.lastSpawn = System.nanoTime()
                scene.spawns++
                spawned(at)
            }
            return rig
        } catch (failure: Exception) {
            added.forEach(Entity::remove)
            scene.rig = null
            scene.visual.clear()
            scene.failed("scene_update")
            throw failure
        }
    }

    private fun usableHorse(runtime: FarmRuntime, horse: Horse): Boolean {
        val at = horse.location
        if (!runtime.region.contains(at)) return false
        // A rider may be jumping or crossing a ditch. Check the resting surface only when parked.
        if (horse.passengers.isNotEmpty()) return true
        // A farmland block carries a horse one sixteenth below the integer Y.
        return FarmSurfacePolicy.isSurfaceSpawn(at.add(0.0, 0.1, 0.0))
    }

    fun mount(rig: FarmSeederRig, clicked: Entity, player: Player): FarmSeederMountResult {
        if (!clicked.isValid || (clicked != rig.horse && clicked !in rig.seats.values)) return FarmSeederMountResult.FAILED
        if (player in clicked.passengers) return FarmSeederMountResult.MOUNTED
        if (clicked.passengers.isNotEmpty()) return FarmSeederMountResult.OCCUPIED
        if (player.isInsideVehicle) return FarmSeederMountResult.RIDER_BUSY
        if (clicked is Horse) {
            clicked.isTamed = true
            clicked.owner = player
            clicked.isAware = true
        }
        return if (clicked.addPassenger(player)) FarmSeederMountResult.MOUNTED else FarmSeederMountResult.FAILED
    }

    fun park(key: FarmCareEntityKey) {
        val scene = rigs[key] ?: return
        scene.rig?.guidance?.reset()
        scene.visual.park()
    }

    fun releaseDriver(player: Player) {
        rigs.forEach { (key, scene) -> if (scene.visual.viewer == player.uniqueId) park(key) }
    }

    fun update(runtime: FarmRuntime, key: FarmCareEntityKey, rig: FarmSeederRig, driver: Player): List<FarmMachinePosition> {
        val scene = rigs[key] ?: return emptyList()
        val at = rig.horse.location
        var active = 0
        val working = sync(runtime, scene, rig, at).filterIndexed { index, section ->
            val inside = runtime.region.contains(Location(at.world, section.x, section.y, section.z))
            if (inside) active = active or (1 shl index)
            inside
        }
        scene.visual.showSwath(driver, runtime.settings.seederWorkingRadius, active)
        scene.visual.showPlots(driver, rig.guidance)
        return working
    }

    private fun sync(runtime: FarmRuntime, scene: Scene, rig: FarmSeederRig, at: Location): List<FarmMachinePosition> {
        val settings = runtime.settings
        val stage = runtime.state.seederStage() ?: return emptyList()
        scene.visual.sync(at, stage, distance(runtime), settings.seederPigSpacing, settings.seederPigCount, rig.label, showLabel = rig.driver == null)
        val sections = positions(runtime, at)
        if (scene.lastPosition != at) {
            rig.seats.forEach { (index, seat) ->
                if (!seat.isValid) return@forEach
                val destination = seatLocation(runtime, sections[index], at.yaw)
                if (destination == null || (seat.location != destination && !transport.move(seat, destination, runtime.region))) {
                    // Never drag a helper through terrain or credit them on a detached seat.
                    if (seat.passengers.isNotEmpty()) seat.eject()
                    seat.remove()
                }
            }
            scene.lastPosition = at
        }
        return sections
    }

    private fun seatLocation(runtime: FarmRuntime, section: FarmMachinePosition, yaw: Float): Location? {
        val y = section.y + FarmImplementModel.SEAT_HEIGHT - SEAT_HEIGHT
        val at = Location(runtime.region.world, section.x, y, section.z, yaw, 0f)
        if (!runtime.region.contains(at) || !at.world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4)) return null
        val feet = at.block
        if (!feet.isPassable || !feet.getRelative(org.bukkit.block.BlockFace.UP).isPassable) return null
        return at
    }

    private fun distance(runtime: FarmRuntime) = runtime.settings.seederPigLeadDistance.coerceAtLeast(1.85)

    private fun positions(runtime: FarmRuntime, at: Location): List<FarmMachinePosition> {
        val direction = at.clone().also { it.pitch = 0f }.direction
        return FarmSeederFormation.implementPositions(
            at.world.name, at.x, at.y, at.z, direction.x, direction.z, runtime.settings.seederPigCount,
            distance(runtime), runtime.settings.seederPigSpacing,
        )
    }

    private companion object {
        const val SEAT_HEIGHT = 0.8f
    }
}

internal fun shouldSpawnSeederRig(preparationReleased: Boolean): Boolean = preparationReleased
