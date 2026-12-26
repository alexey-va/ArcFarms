package ru.ruscrafting.farms.paper.farm.incident.fire

import org.bukkit.Location
import org.bukkit.inventory.MainHand
import org.bukkit.util.Vector
import ru.ruscrafting.farms.config.FarmBarnFireSettings
import ru.ruscrafting.farms.paper.platform.FarmBlockPassability
import ru.ruscrafting.farms.paper.worksite.WorksiteWaterJet
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** These exact chords draw the water, stop it at a surface and determine every hit. */
internal class FarmWaterSpray private constructor(
    val path: List<Location>,
    val impact: Boolean,
    val hits: List<Int>,
) {
    private val distances = DoubleArray(path.size).apply {
        for (i in 1 until size) this[i] = this[i - 1] + path[i - 1].distance(path[i])
    }
    val length = distances.last()

    fun at(fraction: Double): Location {
        val distance = fraction.coerceIn(0.0, 1.0) * length
        val i = distances.indexOfFirst { it >= distance }
        if (i <= 0) return path.first().clone()
        val ratio = (distance - distances[i - 1]) / (distances[i] - distances[i - 1])
        return interpolate(path[i - 1], path[i], ratio)
    }

    fun clear(collision: FarmWaterCollision): Boolean =
        (1..path.lastIndex).all { collision.stop(path[it - 1], path[it]) == null }

    companion object {
        private const val FORWARD = .45

        fun start(eye: Location): Location = eye.clone().add(eye.direction.multiply(FORWARD))

        fun nozzle(start: Location, hand: MainHand): Location {
            val yaw = Math.toRadians(start.yaw.toDouble())
            val right = Vector(-cos(yaw), 0.0, -sin(yaw))
            val down = start.direction.crossProduct(right)
            return start.clone().add(right.multiply(if (hand == MainHand.RIGHT) .27 else -.27)).add(down.multiply(.24))
        }

        fun cast(
            start: Location,
            direction: Vector,
            hand: MainHand,
            targets: List<Pair<Int, Location>>,
            config: FarmBarnFireSettings,
            passability: FarmBlockPassability,
        ): FarmWaterSpray {
            val collision = FarmWaterCollision(passability)
            val forward = direction.clone().normalize()
            val nozzle = nozzle(start, hand)
            val eye = start.clone().subtract(forward.clone().multiply(FORWARD))
            if (collision.stop(eye, nozzle) != null) return FarmWaterSpray(listOf(eye), false, emptyList())
            // The crosshair selects the landing point. When aiming between fires, hit the visible wall.
            val aligned = WorksiteWaterJet.hitTargets(
                targets.map { it.second to it.second }, start, forward, config.sprayRange, config.sprayHitRadius,
            )
            val target = aligned.minByOrNull { point ->
                val relative = point.toVector().subtract(start.toVector())
                val along = relative.dot(forward)
                relative.lengthSquared() - along * along
            }
            val far = start.clone().add(forward.clone().multiply(config.sprayRange))
            val aim = target ?: collision.stop(start, far) ?: far
            val path = trace(nozzle, aim, collision)
            val hits = targets.mapNotNull { (index, point) ->
                if (point.world !== start.world || path.size < 2) return@mapNotNull null
                val along = point.toVector().subtract(start.toVector()).dot(forward)
                if (along !in 0.0..config.sprayRange) return@mapNotNull null
                var best = Double.POSITIVE_INFINITY
                var water = nozzle
                var order = 0.0
                for (i in 1..path.lastIndex) {
                    val a = path[i - 1]
                    val b = path[i]
                    val segment = b.toVector().subtract(a.toVector())
                    val t = (point.toVector().subtract(a.toVector()).dot(segment) / segment.lengthSquared()).coerceIn(0.0, 1.0)
                    val at = interpolate(a, b, t)
                    val squared = at.distanceSquared(point)
                    if (squared < best) {
                        best = squared
                        water = at
                        order = i - 1 + t
                    }
                }
                if (best > config.sprayHitRadius * config.sprayHitRadius || collision.stop(water, point) != null) null
                else index to order
            }.sortedBy { it.second }.map { it.first }
            return FarmWaterSpray(path, path.last() != far, hits)
        }

        private fun trace(from: Location, to: Location, collision: FarmWaterCollision): List<Location> {
            val dx = to.x - from.x
            val dz = to.z - from.z
            // Small upward nozzle bias plus gravitational drop, bounded at the longest ranges.
            val horizontal = sqrt(dx * dx + dz * dz)
            val rise = minOf(1.45, horizontal * .025 + horizontal * horizontal / 1100.0)
            val steps = ceil(sqrt(rise / .022)).toInt().coerceIn(4, 8)
            val path = arrayListOf(from)
            for (step in 1..steps) {
                val t = step.toDouble() / steps
                val next = if (step == steps) to else interpolate(from, to, t).add(0.0, 4 * rise * t * (1 - t), 0.0)
                val stop = collision.stop(path.last(), next)
                val end = stop ?: next
                if (path.last().distanceSquared(end) > 1e-8) path += end
                if (stop != null) break
            }
            return path
        }

        private fun interpolate(a: Location, b: Location, t: Double): Location =
            a.clone().add((b.x - a.x) * t, (b.y - a.y) * t, (b.z - a.z) * t)
    }
}
