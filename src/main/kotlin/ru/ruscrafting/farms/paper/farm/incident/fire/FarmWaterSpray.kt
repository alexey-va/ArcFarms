package ru.ruscrafting.farms.paper.farm.incident.fire

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.inventory.MainHand
import org.bukkit.util.Vector
import ru.ruscrafting.farms.config.FarmBarnFireSettings
import ru.ruscrafting.farms.paper.platform.FarmBlockPassability
import ru.ruscrafting.farms.paper.worksite.WorksiteWaterJet
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** A single world-clipped stream shared by hit testing and rendering, even with particles disabled. */
internal class FarmWaterSpray private constructor(
    private val path: List<Location>,
    val hits: List<Int>,
) {
    val length = (1..path.lastIndex).sumOf { path[it - 1].distance(path[it]) }

    fun at(fraction: Double): Location {
        val offset = fraction.coerceIn(0.0, 1.0) * path.lastIndex
        val index = offset.toInt()
        val point = path[index].clone()
        if (index != path.lastIndex) {
            val next = path[index + 1]
            val t = offset - index
            point.add((next.x - point.x) * t, (next.y - point.y) * t, (next.z - point.z) * t)
        }
        return point
    }

    companion object {
        fun cast(
            start: Location,
            direction: Vector,
            hand: MainHand,
            targets: List<Pair<Int, Location>>,
            config: FarmBarnFireSettings,
            passability: FarmBlockPassability,
        ): FarmWaterSpray {
            val forward = direction.clone().normalize()
            val yaw = Math.toRadians(start.yaw.toDouble())
            val side = if (hand == MainHand.RIGHT) -0.27 else 0.27
            val nozzle = start.clone().add(cos(yaw) * side, -0.24, sin(yaw) * side)
            // The crosshair only selects the landing point. A straight ray never awards a hit.
            val aligned = WorksiteWaterJet.hitTargets(
                targets.map { it.second to it.second }, start, forward, config.sprayRange, config.sprayHitRadius,
            )
            val aim = aligned.minByOrNull { point ->
                val relative = point.toVector().subtract(start.toVector())
                val along = relative.dot(forward)
                relative.lengthSquared() - along * along
            } ?: start.clone().add(forward.clone().multiply(config.sprayRange))
            val path = trace(nozzle, aim, passability)
            val hits = targets.mapNotNull { (index, point) ->
                if (point.world !== start.world) return@mapNotNull null
                val along = point.toVector().subtract(start.toVector()).dot(forward)
                if (along !in 0.0..config.sprayRange) return@mapNotNull null
                val nearest = path.indices.minBy { path[it].distanceSquared(point) }
                val water = path[nearest]
                if (water.distanceSquared(point) > config.sprayHitRadius * config.sprayHitRadius ||
                    !unobstructed(water, point, passability)
                ) null else index to nearest
            }.sortedBy { it.second }.map { it.first }
            return FarmWaterSpray(path, hits)
        }

        private fun trace(from: Location, to: Location, passability: FarmBlockPassability): List<Location> {
            val dx = to.x - from.x
            val dy = to.y - from.y
            val dz = to.z - from.z
            val rise = minOf(4.5, hypot(dx, dz) * 0.16)
            val steps = ceil((from.distance(to) + 4 * rise) / 0.22).toInt().coerceAtLeast(1)
            val path = ArrayList<Location>(steps + 1)
            path += from
            if (!open(from, passability)) return path
            for (step in 1..steps) {
                val t = step.toDouble() / steps
                val at = from.clone().add(dx * t, dy * t + 4 * rise * t * (1 - t), dz * t)
                if (!open(at, passability)) break
                path += at
            }
            return path
        }

        private fun unobstructed(from: Location, to: Location, passability: FarmBlockPassability): Boolean {
            val delta = to.toVector().subtract(from.toVector())
            val steps = ceil(delta.length() / 0.2).toInt().coerceAtLeast(1)
            val step = delta.multiply(1.0 / steps)
            val at = from.clone()
            return open(at, passability) && (1..steps).all { open(at.add(step), passability) }
        }

        private fun open(at: Location, passability: FarmBlockPassability): Boolean {
            if (at.blockY !in at.world.minHeight until at.world.maxHeight || !at.isChunkLoaded) return false
            val block = at.block
            return block.type == Material.FIRE || passability.isPassable(block)
        }
    }
}
