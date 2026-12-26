package ru.ruscrafting.farms.paper.farm.incident.tornado

import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import org.bukkit.util.Vector
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.particle.PaperViewerParticles
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.domain.FarmIncidentPlanner
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmTornadoEngine
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmNightShiftController
import ru.ruscrafting.farms.paper.block
import ru.ruscrafting.farms.paper.farm.FarmIncidentBedProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.placement.FarmSurfacePolicy
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import java.util.UUID
import java.util.logging.Level
import kotlin.math.abs
import kotlin.math.sqrt

/** Owns the warning, pursuit, harvest complication clock and complete transient scene lifecycle. */
internal class FarmTornadoIncident(
    plugin: Plugin,
    private val settings: () -> ArcFarmsConfig,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val state: WorksiteStatePort,
    private val beds: FarmIncidentBedProvider,
    private val transitions: FarmTransitionSink,
    ledger: FarmBlockLedger,
    private val atmosphere: FarmNightShiftController,
    private val displays: PaperPacketDisplays,
    private val viewerParticles: PaperViewerParticles,
) {
    private data class Session(
        val sequence: Long,
        val placement: Long,
        val center: Location,
        var ticks: Int = 0,
        val lastHits: MutableMap<UUID, Int> = mutableMapOf(),
    )

    private val sessions = mutableMapOf<String, Session>()
    private val scene = FarmTornadoScene(plugin,
        displays = displays,
        viewerParticles = viewerParticles,
    )
    private val terrain = FarmTornadoTerrain(plugin, ledger, beds)

    fun initialize(runtime: FarmRuntime): Boolean {
        if (!FarmTornadoEngine.active(runtime.state)) return false
        if (runtime.state.tornado?.points?.isNotEmpty() == true) return true
        val candidates = beds.discover(runtime).filter { position ->
            val soil = position.block() ?: return@filter false
            runtime.region.contains(soil.location.add(0.5, 1.0, 0.5)) && FarmSurfacePolicy.isOutdoorBed(soil) &&
                soil.y + 1 + runtime.settings.specialIncidents.tornado.height + 2 < soil.world.maxHeight
        }
        val chosen = FarmIncidentPlanner.centralDispersedCenters(
            candidates, minOf(32, candidates.size).coerceAtLeast(1), minimumSpacing = 3.0, selectionIndex = runtime.state.placementSequence,
        )
        if (chosen.isEmpty()) {
            state.log(Level.WARNING, "Could not plan farm tornado: zone=${runtime.settings.id} sequence=${runtime.state.sequence} " +
                "attempted=TORNADO candidates=${candidates.size} rejection=no_loaded_outdoor_beds_with_height")
            return false
        }
        val result = FarmTornadoEngine.initialize(runtime.state, chosen.map {
            FarmPointPosition(it.world, it.x + 0.5, it.y + 1.0, it.z + 0.5)
        }, runtime.settings.specialIncidents.tornado.durationSeconds)
        if (result.accepted) {
            runtime.state = result.state
            state.persistAsync()
        }
        return result.accepted
    }

    /** Called by the existing supervised visual tick, once per server tick. */
    fun update(runtime: FarmRuntime) {
        val zone = runtime.settings.id
        if (!FarmTornadoEngine.active(runtime.state)) {
            clear(runtime)
            return
        }
        val options = runtime.settings.specialIncidents.tornado
        val players = audience.players(runtime.region)
        if (players.any(access::isAdminEditing)) {
            clear(runtime)
            return
        }
        val participants = players.filter {
            it.isOnline && !it.isDead && runtime.region.contains(it.location) && it.gameMode != GameMode.SPECTATOR &&
                access.hasAccess(it, runtime.settings.permission)
        }
        if (participants.isEmpty()) {
            clear(runtime)
            return
        }
        if (runtime.state.tornado?.points.isNullOrEmpty() && !initialize(runtime)) {
            runtime.state = runtime.state.copy(tornado = null)
            clear(runtime)
            state.persistAsync()
            return
        }
        val validAnchors = runtime.state.tornado?.points.orEmpty().mapNotNull { point ->
            if (point.world != runtime.region.world.name) return@mapNotNull null
            Location(runtime.region.world, point.x, point.y, point.z).takeIf(runtime.region::contains)
        }
        val anchors = validAnchors.filter {
            it.world.isChunkLoaded(it.blockX shr 4, it.blockZ shr 4)
        }
        if (anchors.isEmpty()) {
            clear(runtime)
            if (validAnchors.isNotEmpty()) return
            runtime.state = runtime.state.copy(tornado = runtime.state.tornado?.copy(points = emptyList()))
            if (!initialize(runtime)) runtime.state = runtime.state.copy(tornado = null)
            state.persistAsync()
            return
        }
        var session = sessions[zone]
        if (session == null || session.sequence != runtime.state.sequence || session.placement != runtime.state.placementSequence) {
            clear(runtime)
            val start = anchors.minBy { anchor -> abs(sqrt(participants.minOf { it.location.distanceSquared(anchor) }) - 14.0) }
            session = Session(runtime.state.sequence, runtime.state.placementSequence, start.clone())
            sessions[zone] = session
        }
        val active = session
        if (!active.center.world.isChunkLoaded(active.center.blockX shr 4, active.center.blockZ shr 4)) {
            clear(runtime)
            return
        }
        active.ticks++
        atmosphere.syncFixedAmbientTime(atmosphereOwner(zone), players, STORM_EVENING_TIME, 3)
        atmosphere.syncAmbientWeather(atmosphereOwner(zone), players, downfall = true)
        terrain.update(runtime, active.center, active.ticks, pursuing = active.ticks > options.warningSeconds * 20)
        active.lastHits.keys.retainAll(participants.mapTo(mutableSetOf(), Player::getUniqueId))
        val warningTicks = options.warningSeconds * 20
        val pursuing = active.ticks > warningTicks
        if (pursuing) {
            val target = participants.minBy { it.location.distanceSquared(active.center) }
            val waypoint = anchors.minBy { it.distanceSquared(target.location) }
            val offset = Vector(target.location.x, waypoint.y, target.location.z).subtract(active.center.toVector())
            val distance = offset.length()
            if (distance > 0.01) {
                val next = active.center.clone().add(offset.multiply(minOf(options.speed / 20, distance) / distance))
                if (next.world.isChunkLoaded(next.blockX shr 4, next.blockZ shr 4) && runtime.region.contains(next)) {
                    active.center.set(next.x, next.y, next.z)
                }
            }
            participants.forEach { player -> affect(player, active, options.hitDamage) }
        }
        val storm = runtime.state.tornado ?: return
        val partialSecond = if (pursuing) ((active.ticks - warningTicks - 1) % 20 + 1) / 20.0 else 0.0
        val fade = ((storm.durationSeconds - storm.elapsedSeconds - partialSecond) / 4.0).coerceIn(0.15, 1.0)
        val strength = if (pursuing) fade else (active.ticks.toDouble() / warningTicks).coerceAtLeast(0.15)
        scene.render(runtime, active.center, active.ticks, strength, players, settings().particles)
        if (settings().sounds && (active.ticks == 1 || active.ticks % 10 == 0)) {
            participants.forEach { player -> wind(player, active.center, active.ticks) }
        }
        if (pursuing && (active.ticks - warningTicks) % 20 == 0) {
            val result = FarmTornadoEngine.second(runtime.state, participants.mapTo(mutableSetOf(), Player::getUniqueId))
            if (result.accepted) {
                transitions.apply(runtime, result, null)
                if (!FarmTornadoEngine.active(runtime.state)) clear(runtime)
                state.persistAsync()
            }
        }
    }

    /** Keep the bearing audible beyond native attenuation. A second gust warns before the pull starts. */
    internal fun wind(player: Player, center: Location, tick: Int) {
        val ear = player.eyeLocation
        if (ear.world !== center.world) return
        val wind = center.toVector().subtract(ear.toVector()).setY(0.0)
        val distance = wind.length()
        if (distance > 42.0) return
        val near = ((42.0 - distance) / 37.0).coerceIn(0.0, 1.0).toFloat()
        val at = ear.add(wind.multiply(4.0 / distance.coerceAtLeast(4.0)))
        if (tick == 1 || tick % 20 == 0) {
            player.playSound(at, Sound.ENTITY_BREEZE_WHIRL, SoundCategory.WEATHER,
                0.20f + near * 0.85f, 0.58f + near * 0.45f)
        }
        if (distance <= 12.0 && (tick == 1 || tick % 20 == 10)) {
            player.playSound(at, Sound.ENTITY_BREEZE_SLIDE, SoundCategory.WEATHER,
                0.48f + near * 0.47f, 0.9f + near * 0.30f)
        }
    }

    private fun affect(player: Player, session: Session, damage: Double) {
        val location = player.location
        val elevation = location.y - session.center.y
        if (elevation < -3.0 || elevation > LIFT_HEIGHT + 3.0) return
        val dx = location.x - session.center.x
        val dz = location.z - session.center.z
        val distance = sqrt(dx * dx + dz * dz)
        if (distance > PULL_RADIUS) return
        val nx = if (distance > 0.01) dx / distance else 1.0
        val nz = if (distance > 0.01) dz / distance else 0.0
        if (distance <= LIFT_RADIUS) {
            val last = session.lastHits[player.uniqueId]
            if (last == null || session.ticks - last >= 20) {
                session.lastHits[player.uniqueId] = session.ticks
                if (damage > 0 && player.gameMode != GameMode.CREATIVE) player.damage(damage)
            }
            if (elevation < LIFT_HEIGHT) {
                player.velocity = Vector(-nx * 0.18 - nz * 0.5, 1.1, -nz * 0.18 + nx * 0.5)
            } else {
                player.velocity = Vector(nx * 1.2 - nz * 0.3, 0.65, nz * 1.2 + nx * 0.3)
            }
        } else if (session.ticks % 4 == 0) {
            val velocity = player.velocity
            // Gentle inward wind; sprinting outwards remains faster than the pursuit and pull.
            player.velocity = velocity.add(Vector(-nx * 0.10 - nz * 0.05, 0.08, -nz * 0.10 + nx * 0.05))
        }
    }

    fun owns(entity: Entity): Boolean = scene.owns(entity) || terrain.owns(entity)

    fun clear(runtime: FarmRuntime) {
        sessions.remove(runtime.settings.id)
        scene.clear(runtime.settings.id)
        terrain.clear(runtime.settings.id)
        atmosphere.clearAmbientTime(atmosphereOwner(runtime.settings.id))
        atmosphere.clearAmbientWeather(atmosphereOwner(runtime.settings.id))
    }

    fun cleanup() {
        sessions.keys.toList().forEach { zone ->
            atmosphere.clearAmbientTime(atmosphereOwner(zone))
            atmosphere.clearAmbientWeather(atmosphereOwner(zone))
        }
        sessions.clear()
        scene.cleanup()
        terrain.cleanup()
    }

    private fun atmosphereOwner(zone: String) = "tornado:$zone"

    companion object {
        const val PULL_RADIUS = 5.0
        const val LIFT_RADIUS = 2.8
        private const val STORM_EVENING_TIME = 13_000L
        private const val LIFT_HEIGHT = 10.0
    }
}
