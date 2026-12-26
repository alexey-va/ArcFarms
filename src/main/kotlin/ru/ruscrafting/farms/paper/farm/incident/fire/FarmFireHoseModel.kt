package ru.ruscrafting.farms.paper.farm.incident.fire

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.sin

/** The blue core and translucent skin share every joint. Only the foam travels on a steady jet. */
internal class FarmFireHoseModel(private val spray: FarmWaterSpray, private val origin: Location) {
    data class Part(val material: Material, val pose: Transformation, val interpolate: Boolean = false)

    private val travelTicks = ceil(spray.length / .84).toInt().coerceIn(5, 36)
    private val streaks = ceil(spray.length / 1.35).toInt().coerceIn(2, 6)

    fun body(released: Double = 0.0): List<Part> = buildList {
        val path = spray.path
        var distance = 0.0
        for (i in 1..path.lastIndex) {
            val a = path[i - 1]
            val b = path[i]
            val start = distance
            distance += a.distance(b)
            if (distance <= released * spray.length + .001) continue
            val from = if (start < released * spray.length) spray.at(released) else a
            val fraction = (i - 1).toDouble() / (path.lastIndex - 1).coerceAtLeast(1)
            val width = width(fraction) * (1.0 - released * .63).toFloat()
            val overlap = if (i == path.lastIndex) 0f else .012f
            add(Part(Material.ICE, beam(from, b, width * .66f, .09f * i, inset = .006f)))
            add(Part(Material.LIGHT_BLUE_STAINED_GLASS, beam(from, b, width, (.54 + .23 * sin(1.8 * i)).toFloat(), overlap)))
        }
    }

    fun foam(tick: Int, released: Double = 0.0): List<Part> = buildList {
        if (spray.length < .18) return@buildList
        repeat(streaks) { index ->
            val phase = Math.floorMod(tick + index * travelTicks / streaks, travelTicks)
            val front = (phase + 1.0) / travelTicks
            val back = maxOf(released, front - min(.22, (.28 + .15 * (index % 4)) / spray.length))
            if (front - back < .001) return@repeat
            val radius = width(front) * (1.0 - released * .63).toFloat()
            val a = spray.at(back)
            val b = spray.at(front)
            // A broken white crest rolls along the outside of the water instead of blinking in place.
            val roll = (index * 2.40 + .72 * sin(phase * .58 + index * 2.2)).toFloat()
            val size = radius * (.20f + .07f * (index % 3))
            add(Part(Material.SNOW_BLOCK, beam(a, b, size, roll, lift = radius * .54f), phase != 0))
        }
    }

    // A close wall stops the stream before the spray can spread to its full diameter.
    private fun width(fraction: Double): Float = (.14 + min(.23, .125 * spray.length) * fraction).toFloat()

    private fun beam(
        a: Location, b: Location, width: Float, roll: Float,
        overlap: Float = 0f, lift: Float = 0f, inset: Float = 0f,
    ): Transformation {
        val line = Vector3f((b.x - a.x).toFloat(), (b.y - a.y).toFloat(), (b.z - a.z).toFloat())
        // Keep the translucent cap and the inner stream on different planes.
        val trim = min(inset, line.length() * .15f)
        val size = Vector3f(width, width, line.length() + overlap - trim * 2)
        val rotation = Quaternionf().rotationTo(Vector3f(0f, 0f, 1f), line.normalize()).rotateZ(roll)
        val corner = rotation.transform(Vector3f(-width * .5f, lift - width * .5f, trim))
            .add((a.x - origin.x).toFloat(), (a.y - origin.y).toFloat(), (a.z - origin.z).toFloat())
        return Transformation(corner, rotation, size, Quaternionf())
    }
}
