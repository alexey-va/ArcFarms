package ru.ruscrafting.farms.paper.farm.incident.special

import org.bukkit.Color
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmSpecialIncidentEngine
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.toFarmPlotPosition
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort

/** Sneak up to a glow over the crop. No crop, drops, inventory or patrol light is changed. */
internal class FarmNightFireflies(
    private val displays: PaperPacketDisplays,
    private val access: WorksiteAccessPort,
    private val transitions: FarmTransitionSink,
) {
    private class Swarm(val sequence: Long, val placement: Long, val audience: PacketDisplayAudienceGroup) {
        val flies = mutableMapOf<FarmPlotPosition, Firefly>()
        var raised = false
    }

    private class Firefly(val at: Location, val parts: List<PacketBlockDisplay>) {
        fun remove() = parts.forEach { it.remove() }
    }

    private val swarms = mutableMapOf<String, Swarm>()

    /** Reconcile nearby, loaded targets once per second. Never create an entity or a chunk ticket. */
    fun sync(runtime: FarmRuntime, event: FarmSpecialIncidentState, players: Collection<Player>) {
        val zone = runtime.settings.id
        val viewers = players.filter { eligible(runtime, it) }.map { it.location }
        if (viewers.isEmpty()) return clear(zone)
        val current = swarms[zone]
        if (current != null && (current.sequence != runtime.state.sequence || current.placement != runtime.state.placementSequence)) {
            clear(zone)
        }
        val swarm = swarms.getOrPut(zone) {
            Swarm(runtime.state.sequence, runtime.state.placementSequence, displays.createAudienceGroup { eligible(runtime, it) })
        }
        val desired = FarmNightShiftEffects.targets(runtime, event).mapNotNull { crop ->
            val distance = viewers.minOf { it.distanceSquared(crop) }
            if (distance > 32.0 * 32.0) return@mapNotNull null
            val plot = crop.toFarmPlotPosition().copy(y = crop.blockY - 1)
            plot to (distance to crop.add(0.0, FarmNightShiftEffects.GLOW_HEIGHT, 0.0))
        }.toMap()
        swarm.flies.entries.removeIf { (plot, fly) ->
            (plot !in desired || fly.parts.any { !it.isValid }).also { if (it) fly.remove() }
        }
        desired.entries.asSequence().filter { it.key !in swarm.flies }.sortedBy { it.value.first }
            .take(8).forEach { (plot, target) -> swarm.flies[plot] = spawn(target.second, swarm.audience) }
    }

    /** Existing 5-tick patrol cadence. Only wings close enough to see actually move. */
    fun update(runtime: FarmRuntime, players: Collection<Player>, settings: ArcFarmsConfig) {
        val zone = runtime.settings.id
        val swarm = swarms[zone] ?: return
        if (runtime.state.phase != FarmPhase.INCIDENT || runtime.state.incidentType != FarmIncidentType.NIGHT_SHIFT ||
            runtime.state.sequence != swarm.sequence || runtime.state.placementSequence != swarm.placement
        ) return clear(zone)
        val viewers = players.filter { eligible(runtime, it) }
        if (viewers.isEmpty()) return clear(zone)
        val nearby = mutableSetOf<Firefly>()
        for (player in viewers) {
            val feet = player.location
            val chest = feet.add(0.0, 1.15, 0.0)
            var distance = 1.65 * 1.65
            var nearest: FarmPlotPosition? = null
            for ((plot, fly) in swarm.flies) {
                val d = chest.distanceSquared(fly.at)
                if (d <= 10.0 * 10.0) nearby += fly
                if (d < distance) {
                    nearest = plot
                    distance = d
                }
            }
            val plot = nearest ?: continue
            if (!player.isSneaking) continue
            val special = runtime.state.specialIncident ?: return clear(zone)
            if (FarmNightShiftEffects.target(runtime, special, plot) == null) continue
            val result = FarmSpecialIncidentEngine.catchFirefly(runtime.state, plot, player.uniqueId)
            if (!result.accepted) continue
            val fly = swarm.flies.remove(plot) ?: continue
            nearby.remove(fly)
            fly.remove()
            transitions.apply(runtime, result, player)
            if (settings.particles) player.spawnParticle(Particle.TRAIL, fly.at, 1, Particle.Trail(chest, GLOW, 6))
            if (settings.sounds) player.playSound(fly.at, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.75f, 1.36f)
            if (swarms[zone] !== swarm) return
            if (runtime.state.incidentType != FarmIncidentType.NIGHT_SHIFT) return clear(zone)
        }
        swarm.raised = !swarm.raised
        for (fly in nearby) {
            for (wing in 1..2) {
                val display = fly.parts[wing]
                display.transformation = wingPose(wing, swarm.raised)
                display.interpolationDelay = 0
            }
        }
    }

    fun clear(zone: String) {
        val swarm = swarms.remove(zone) ?: return
        swarm.flies.values.forEach(Firefly::remove)
        swarm.audience.close()
    }

    fun cleanup() = swarms.keys.toList().forEach(::clear)

    private fun eligible(runtime: FarmRuntime, player: Player): Boolean =
        player.isOnline && !player.isDead && player.gameMode != GameMode.SPECTATOR &&
            player.world === runtime.region.world && runtime.region.contains(player.location) &&
            !access.isAdminEditing(player) && access.hasAccess(player, runtime.settings.permission)

    private fun spawn(at: Location, audience: PacketDisplayAudienceGroup): Firefly {
        val parts = mutableListOf<PacketBlockDisplay>()
        try {
            for (part in 0..2) {
                val material = if (part == 0) Material.YELLOW_CONCRETE else Material.WHITE_STAINED_GLASS
                val display = displays.spawnBlock(at, material.createBlockData())
                parts += display
                display.audienceGroup = audience
                display.billboard = Display.Billboard.VERTICAL
                display.viewRange = 0.6f
                display.brightness = Display.Brightness(15, 15)
                if (part == 0) {
                    display.transformation = Transformation(Vector3f(-.09f, -.125f, -.09f),
                        Quaternionf(), Vector3f(.18f, .25f, .18f), Quaternionf())
                    display.glowColorOverride = GLOW
                    display.isGlowing = true
                } else {
                    display.transformation = wingPose(part, raised = false)
                    display.interpolationDuration = 5
                }
            }
            return Firefly(at, parts)
        } catch (failure: RuntimeException) {
            parts.forEach { it.remove() }
            throw failure
        }
    }

    private companion object {
        val GLOW: Color = Color.fromRGB(0xE2FF82)

        fun wingPose(wing: Int, raised: Boolean): Transformation {
            val side = if (wing == 1) -1f else 1f
            val rotation = Quaternionf().rotateZ(side * if (raised) 1.05f else .24f)
            val corner = rotation.transform(Vector3f(if (wing == 1) -.24f else 0f, -.05f, -.025f))
                .add(side * .06f, .065f, 0f)
            return Transformation(corner, rotation, Vector3f(.24f, .10f, .05f), Quaternionf())
        }
    }
}
