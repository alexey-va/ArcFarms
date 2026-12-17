package ru.ruscrafting.farms.paper.farm.incident.action

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Hoglin
import org.bukkit.entity.Player
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmFieldPoiVisibility
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/** One alternating, split hoof per real stride. Six slots are recycled by the existing five-tick animal pass. */
internal class FarmBoarTracks(
    private val displays: PaperPacketDisplays,
    private var last: Location,
) {
    var leader: UUID? = null
        set(value) {
            field = value
            resetRoute()
        }
    private var routeAnchor: Location? = null
    private var stationaryUpdates = 0
    private var rejectedPaths = 0
    private val prints = arrayOfNulls<Pair<PacketBlockDisplay, PacketBlockDisplay>>(6)
    private var cursor = 0
    private var side = 1

    private fun resetRoute() {
        routeAnchor = null
        stationaryUpdates = 0
        rejectedPaths = 0
    }

    /** The pathfinder can accept a partial path that ends against a fence. Jumping there is not progress. */
    fun lostRoute(at: Location, waiting: Boolean, routed: Boolean): Boolean {
        if (waiting) {
            resetRoute()
            return false
        }
        rejectedPaths = if (routed) 0 else rejectedPaths + 1
        val anchor = routeAnchor ?: at.also { routeAnchor = it }
        val dx = at.x - anchor.x
        val dz = at.z - anchor.z
        if (dx * dx + dz * dz >= 0.25) {
            routeAnchor = at
            stationaryUpdates = 0
        } else stationaryUpdates++
        // Four observations per second. Allow detours and transient path failures.
        return rejectedPaths >= 8 || stationaryUpdates >= 24
    }

    fun step(boar: Hoglin, runtime: FarmRuntime, players: List<Player>) {
        val slot = cursor
        cursor = (cursor + 1) % prints.size
        val at = boar.location
        val dx = at.x - last.x
        val dz = at.z - last.z
        val distance = sqrt(dx * dx + dz * dz)
        if (distance >= 0.8) last = at.clone()
        if (!boar.isOnGround || distance !in 0.8..4.0 || players.none { it.location.distanceSquared(at) <= 24.0 * 24.0 }) {
            remove(slot)
            return
        }
        // Ground both halves on the same loaded, flat cell. Skip steps and unsupported surfaces.
        val foot = at.add(side * 0.22 * dz / distance, -0.125, -side * 0.22 * dx / distance)
        if (!foot.isChunkLoaded || !runtime.region.contains(foot)) {
            remove(slot)
            return
        }
        val soil = foot.block
        val height = when {
            soil.type == Material.FARMLAND || soil.type == Material.DIRT_PATH -> 0.9375
            soil.type.isOccluding -> 1.0
            else -> null
        }
        if (height == null || abs(soil.y + height - boar.location.y) > 0.1) {
            remove(slot)
            return
        }
        // The rotated footprint fits within a quarter block of its centre, even on a diagonal.
        foot.x = foot.x.coerceIn(soil.x + 0.25, soil.x + 0.75)
        foot.z = foot.z.coerceIn(soil.z + 0.25, soil.z + 0.75)
        foot.y = soil.y + height + 0.006
        foot.yaw = 0f
        foot.pitch = 0f
        side = -side
        val angle = atan2(dx, dz).toFloat()
        val previous = prints[slot]
        prints[slot] = toe(previous?.first, foot, angle, -1) to toe(previous?.second, foot, angle, 1)
    }

    private fun toe(old: PacketBlockDisplay?, foot: Location, angle: Float, sign: Int): PacketBlockDisplay {
        val display = old ?: displays.spawnBlock(foot, Material.BLACK_TERRACOTTA.createBlockData()).also {
            it.viewRange = FarmFieldPoiVisibility.nearby(24f)
        }
        if (old != null) display.teleport(foot)
        display.transformation = toeTransform(angle, sign)
        return display
    }

    private fun remove(slot: Int) {
        val mark = prints[slot] ?: return
        mark.first.remove()
        mark.second.remove()
        prints[slot] = null
    }

    fun clear() = prints.indices.forEach(::remove)

    companion object {
        internal fun toeTransform(angle: Float, sign: Int): Transformation {
            val rotation = Quaternionf().rotationY(angle - sign * 0.16f)
            val position = Vector3f(-0.066f, 0f, -0.15f).rotate(rotation)
                .add(Vector3f(sign * 0.102f, 0f, 0f).rotateY(angle))
            return Transformation(position, rotation, Vector3f(0.132f, 0.013f, 0.30f), Quaternionf())
        }
    }
}
