package ru.ruscrafting.farms.paper.farm.incident.fire

import org.bukkit.Chunk
import org.bukkit.Particle
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmFieldPoiVisibility
import ru.ruscrafting.farms.paper.platform.FarmBlockPassability
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import java.util.UUID

/** One renewable, packet-only stream per shooter. It never schedules a second hit. */
internal class FarmFireHoseVisual(
    private val displays: PaperPacketDisplays,
    private val access: WorksiteAccessPort,
    private val passability: FarmBlockPassability,
) {
    private val collision = FarmWaterCollision(passability)
    private val streams = mutableMapOf<UUID, Jet>()

    fun fire(runtime: FarmRuntime, player: Player, spray: FarmWaterSpray, viewers: List<Player>, tick: Int, terminal: Boolean) {
        val previous = streams[player.uniqueId]
        if (spray.length < .04 || previous != null && (previous.runtime !== runtime || previous.player !== player)) {
            streams.remove(player.uniqueId)?.close()
            if (spray.length < .04) return
        }
        val jet = streams.getOrPut(player.uniqueId) { Jet(runtime, player, spray, tick) }
        try {
            jet.renew(spray, viewers, tick, terminal)
        } catch (failure: Exception) {
            streams.remove(player.uniqueId)?.close()
            throw failure
        }
    }

    fun update(runtimes: Collection<FarmRuntime>, tick: Int) = removeIf { jet ->
        runtimes.none { it === jet.runtime } || !jet.advance(tick)
    }

    fun beforeChunkUnload(chunk: Chunk) = removeIf { it.uses(chunk) }

    fun clear(zoneId: String, keepFinishingShot: Boolean = false) = removeIf {
        it.runtime.settings.id == zoneId && (!keepFinishingShot || !it.terminal)
    }

    fun cleanup() = removeIf { true }

    private fun removeIf(condition: (Jet) -> Boolean) {
        streams.entries.removeIf { (_, jet) -> condition(jet).also { if (it) jet.close() } }
    }

    private inner class Jet(
        val runtime: FarmRuntime,
        val player: Player,
        private var spray: FarmWaterSpray,
        private val started: Int,
    ) {
        private val origin = spray.path.first().clone().apply { yaw = 0f; pitch = 0f }
        private val group = displays.createAudienceGroup { viewer ->
            runtime.region.contains(viewer.location) && access.hasAccess(viewer, runtime.settings.permission)
        }
        private val body = mutableListOf<PacketBlockDisplay>()
        private val foam = mutableListOf<PacketBlockDisplay>()
        private var model = FarmFireHoseModel(spray, origin)
        private var equipment: ItemStack? = null
        private var viewers = emptyList<Player>()
        private var renewed = started
        private var eye = player.eyeLocation
        var terminal = false
            private set

        fun renew(next: FarmWaterSpray, nearby: List<Player>, now: Int, finishing: Boolean) {
            renewed = now
            terminal = finishing
            equipment = if (terminal) null else player.inventory.itemInMainHand.clone()
            viewers = nearby
            eye = player.eyeLocation
            setPath(next)
            draw(foam, model.foam(now - started), snap = true)
            splash(now - started)
        }

        fun advance(now: Int): Boolean {
            val elapsed = now - renewed
            val pressure = if (terminal) 0 else PRESSURE
            if (elapsed < 0 || elapsed >= pressure + DRAIN || !player.isOnline || player.isDead ||
                !runtime.region.contains(player.location) || !access.hasAccess(player, runtime.settings.permission)
            ) return false
            if (!terminal && (runtime.state.phase != FarmPhase.INCIDENT || runtime.state.incidentType != FarmIncidentType.BARN_FIRE ||
                    equipment?.isSimilar(player.inventory.itemInMainHand) != true)
            ) return false
            if (elapsed == 0) return true
            val current = player.eyeLocation
            if (current.world !== origin.world || current.distanceSquared(eye) > 9.0) return false
            val released = ((elapsed - pressure).toDouble() / DRAIN).coerceAtLeast(0.0)
            val moved = current.distanceSquared(eye) > .0004 || current.direction.dot(eye.direction) < .99999
            if (released == 0.0 && moved) {
                // A hose in motion follows the live reticle. Only the next accepted input can award hits.
                val next = FarmWaterSpray.cast(
                    FarmWaterSpray.start(current), current.direction, player.mainHand, emptyList(), runtime.settings.barnFire, passability,
                )
                if (next.length < .04) return false
                eye = current
                setPath(next)
            } else if (!spray.clear(collision)) return false
            if (released > 0) draw(body, model.body(released), snap = true)
            draw(foam, model.foam(now - started, released), snap = moved || released > 0)
            if (elapsed % 2 == 0) splash(now - started, released)
            return true
        }

        private fun setPath(next: FarmWaterSpray) {
            val nozzle = next.path.first()
            if (origin.distanceSquared(nozzle) > 4.0 || (origin.blockX shr 4) != (nozzle.blockX shr 4) ||
                (origin.blockZ shr 4) != (nozzle.blockZ shr 4)
            ) {
                origin.x = nozzle.x
                origin.y = nozzle.y
                origin.z = nozzle.z
                body.forEach { it.teleport(origin) }
                foam.forEach { it.teleport(origin) }
            }
            spray = next
            model = FarmFireHoseModel(spray, origin)
            draw(body, model.body(), snap = true)
        }

        private fun draw(handles: MutableList<PacketBlockDisplay>, parts: List<FarmFireHoseModel.Part>, snap: Boolean) {
            while (handles.size > parts.size) handles.removeAt(handles.lastIndex).remove()
            for ((index, part) in parts.withIndex()) {
                val existing = handles.getOrNull(index)
                val display = existing ?: displays.spawnBlock(origin, part.material.createBlockData()).also {
                    handles += it
                    it.audienceGroup = group
                    it.viewRange = FarmFieldPoiVisibility.nearby(48f)
                    it.brightness = LIGHT
                }
                // A new aim or a wrapped glint must not interpolate backwards or sweep through a wall.
                display.interpolationDuration = if (existing != null && !snap && part.interpolate) 1 else 0
                display.transformation = part.pose
            }
        }

        private fun splash(age: Int, released: Double = 0.0) {
            if (viewers.isEmpty()) return
            val config = runtime.settings.barnFire
            val drops = (5 + config.waterSideStreams).coerceAtMost(12)
            val tip = spray.path.last()
            val rebound = spray.at(maxOf(released, 1.0 - minOf(.23, .14 / spray.length)))
            val distance = (age * .83 + config.particleStep) % spray.length
            val ripple = spray.at(released + (1.0 - released) * (distance / spray.length))
            for (viewer in viewers) {
                if (!viewer.isOnline || viewer.world !== origin.world) continue
                val at = viewer.location
                if (!runtime.region.contains(at) || at.distanceSquared(origin) > 48.0 * 48.0 ||
                    !access.hasAccess(viewer, runtime.settings.permission)
                ) continue
                viewer.spawnParticle(Particle.SPLASH, ripple, 4, .105, .105, .105, .027)
                if (spray.impact) {
                    viewer.spawnParticle(Particle.SPLASH, tip, drops, .22, .23, .22, .095)
                    if (age % 4 == 0) {
                        viewer.spawnParticle(Particle.SPLASH, rebound, 6, .25, .26, .25, .052)
                        viewer.spawnParticle(Particle.CLOUD, rebound, 2, .115, .12, .115, .014)
                    }
                }
            }
        }

        fun uses(chunk: Chunk): Boolean = chunk.world === origin.world && spray.path.any {
            it.blockX shr 4 == chunk.x && it.blockZ shr 4 == chunk.z
        }

        fun close() {
            body.forEach { it.remove() }
            foam.forEach { it.remove() }
            group.close()
        }
    }

    private companion object {
        const val PRESSURE = 18
        const val DRAIN = 6
        val LIGHT = Display.Brightness(15, 15)
    }
}
