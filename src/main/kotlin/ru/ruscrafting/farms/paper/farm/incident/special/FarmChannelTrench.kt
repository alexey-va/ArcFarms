package ru.ruscrafting.farms.paper.farm.incident.special

import org.bukkit.Chunk
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.block.Block
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmSpecialIncidentEngine
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.field.channelSoil
import ru.ruscrafting.farms.paper.farm.field.isChannelBed
import ru.ruscrafting.farms.paper.toFarmPlotPosition
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteBlockGlow
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort

/** A shovel removes one outline immediately. Only connected, already dug cells can carry water. */
internal class FarmChannelTrench(
    private val displays: PaperPacketDisplays,
    private val settings: () -> ArcFarmsConfig,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val state: WorksiteStatePort,
    private val tasks: WorksiteTaskPort,
    private val transitions: FarmTransitionSink,
    private val runtimes: () -> Collection<FarmRuntime>,
) {
    private val zones = mutableMapOf<String, Trench>()

    private inner class Trench(val runtime: FarmRuntime) {
        val sequence = runtime.state.sequence
        val placement = runtime.state.placementSequence
        val earth = mutableMapOf<FarmPlotPosition, PacketBlockDisplay>()
        val viewers = displays.createAudienceGroup { player ->
            current() && runtime.region.contains(player.location) && !access.isAdminEditing(player) &&
                access.hasAccess(player, runtime.settings.permission)
        }
        var pending = false

        fun current() = zones[runtime.settings.id] === this && runtime.state.sequence == sequence &&
            runtime.state.placementSequence == placement && runtime.state.phase == FarmPhase.INCIDENT &&
            runtime.state.incidentType == FarmIncidentType.CHANNELS && runtimes().any { it === runtime }

        fun removeIf(predicate: (FarmPlotPosition) -> Boolean) {
            earth.entries.removeIf { (plot, display) ->
                if (!predicate(plot) && display.isValid) return@removeIf false
                display.remove()
                true
            }
        }

        fun schedule() {
            if (pending || !current()) return
            val special = runtime.state.specialIncident ?: return
            val next = FarmSpecialIncidentEngine.channelFlowProgress(special.active, special.points.size)
            val full = next == special.points.size
            if (!full && next !in special.solution) return
            val config = runtime.settings.specialIncidents
            val delay = if (full) config.channelCompletionDelayTicks else config.channelFlowIntervalTicks
            pending = tasks.runLater(delay.toLong()) {
                pending = false
                if (!current()) return@runLater
                if (full) {
                    val result = FarmSpecialIncidentEngine.completeChannels(runtime.state)
                    if (result.accepted) transitions.apply(runtime, result, null)
                } else flow()
            }
        }

        private fun flow() {
            val special = runtime.state.specialIncident ?: return
            // A player can dig from the far end. Drain that backlog in a few bounded steps
            // without playing one sound or writing one snapshot per block.
            val limit = if (special.solution.size == special.points.size) FINISH_BATCH else 1
            var front: Block? = null
            val world = runtime.region.world
            val next = FarmSpecialIncidentEngine.channelFlowProgress(special.active, special.points.size)
            for (index in next until minOf(next + limit, special.points.size)) {
                val plot = special.points[index].channelSoil()
                if (plot.world != world.name || !world.isChunkLoaded(plot.x shr 4, plot.z shr 4) ||
                    runtime.state.specialDamagedCrops.none { it.position == plot }) break
                val result = FarmSpecialIncidentEngine.advanceChannelFlow(runtime.state)
                if (!result.accepted) break
                val soil = world.getBlockAt(plot.x, plot.y, plot.z)
                if (!runtime.region.contains(soil.location) || !soil.isChannelBed() ||
                    (!soil.type.isAir && soil.type != Material.WATER)) break
                soil.setType(Material.WATER, false)
                runtime.state = result.state
                front = soil
            }
            val soil = front ?: return // Loaded cells are reconciled on the next ordinary ensure.
            if (settings().particles) {
                world.spawnParticle(Particle.SPLASH, soil.location.toCenterLocation().add(0.0, 0.35, 0.0),
                    14, 0.35, 0.08, 0.35, 0.08)
            }
            if (settings().sounds) audience.players(runtime.region).forEach { player ->
                player.playSound(soil.location, Sound.ITEM_BUCKET_EMPTY, 0.55f, 1.2f)
            }
            state.persistAsync()
            schedule()
        }
    }

    fun sync(runtime: FarmRuntime, dirt: Map<FarmPlotPosition, Block>) {
        val id = runtime.settings.id
        val trench = zones[id]?.takeIf { it.runtime === runtime && it.current() } ?: run {
            clear(id)
            Trench(runtime).also { zones[id] = it }
        }
        trench.removeIf { it !in dirt }
        trench.schedule()
        for ((position, block) in dirt) {
            if (position in trench.earth) continue
            val display = displays.spawnBlock(block.location, block.blockData)
            try {
                display.audienceGroup = trench.viewers
                WorksiteBlockGlow.apply(display, WorksiteBlockGlow.AMBER)
                // Leave air between silhouettes so adjacent earth blocks don't become a single glowing ribbon.
                display.transformation = Transformation(Vector3f(.065f, .002f, .065f), Quaternionf(),
                    Vector3f(.87f, 1f, .87f), Quaternionf())
                trench.earth[position] = display
            } catch (failure: Exception) {
                display.remove()
                throw failure
            }
        }
    }

    fun dug(runtime: FarmRuntime, block: Block) {
        val trench = zones[runtime.settings.id]?.takeIf { it.runtime === runtime && it.current() } ?: return
        trench.earth.remove(block.toFarmPlotPosition())?.remove()
        trench.schedule()
    }

    fun unload(chunk: Chunk) {
        zones.values.forEach { trench ->
            trench.removeIf { it.world == chunk.world.name && it.x shr 4 == chunk.x && it.z shr 4 == chunk.z }
        }
    }

    fun clear(zoneId: String) {
        val trench = zones.remove(zoneId) ?: return
        trench.removeIf { true }
        trench.viewers.close()
    }

    fun clearAll() = zones.keys.toList().forEach(::clear)

    private companion object {
        const val FINISH_BATCH = 16
    }
}
