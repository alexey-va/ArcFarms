package ru.ruscrafting.farms.paper.farm.incident.fire

import org.bukkit.Location
import org.bukkit.Material
import ru.ruscrafting.farms.paper.platform.FarmBlockPassability
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sign

/** Walk every crossed cell, including narrow corners that a fixed-distance sample can skip. */
internal class FarmWaterCollision(private val passability: FarmBlockPassability) {
    /** First stop just before the obstructing face. Missing chunks and world edges are closed. */
    fun stop(from: Location, to: Location): Location? {
        val world = from.world
        val dx = to.x - from.x
        val dy = to.y - from.y
        val dz = to.z - from.z
        var x = from.blockX
        var y = from.blockY
        var z = from.blockZ
        val xStep = dx.sign.toInt()
        val yStep = dy.sign.toInt()
        val zStep = dz.sign.toInt()
        var tx = firstBoundary(from.x, x, dx)
        var ty = firstBoundary(from.y, y, dy)
        var tz = firstBoundary(from.z, z, dz)
        var entered = 0.0
        while (true) {
            if (y !in world.minHeight until world.maxHeight || !world.isChunkLoaded(x shr 4, z shr 4) ||
                world.getBlockAt(x, y, z).let { it.type != Material.FIRE && !passability.isPassable(it) }
            ) {
                val t = (entered - .02 / from.distance(to).coerceAtLeast(.02)).coerceAtLeast(0.0)
                return from.clone().add(dx * t, dy * t, dz * t)
            }
            if (x == to.blockX && y == to.blockY && z == to.blockZ) return null
            entered = min(tx, min(ty, tz))
            if (entered > 1.0) return null
            when (entered) {
                tx -> { x += xStep; tx += 1.0 / abs(dx) }
                ty -> { y += yStep; ty += 1.0 / abs(dy) }
                else -> { z += zStep; tz += 1.0 / abs(dz) }
            }
        }
    }

    private fun firstBoundary(origin: Double, cell: Int, delta: Double): Double = when {
        delta > 0.0 -> (cell + 1 - origin) / delta
        delta < 0.0 -> (cell - origin) / delta
        else -> Double.POSITIVE_INFINITY
    }
}
