package ru.ruscrafting.farms.paper.farm.care

import org.bukkit.Material
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.ruscrafting.farms.domain.FarmCareTarget
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.math.sin

/** One continuous pitched roof. Its ridge follows the longer dimension of the saved field. */
internal class FarmStormCoverModel(
    targets: List<FarmCareTarget>,
    field: FarmStormFootprint = FarmStormFootprint.fit(targets, emptyList()),
) {
    data class Part(val key: String, val material: Material, val transform: Transformation, val glowing: Boolean)
    private data class Peg(val id: Int, val foot: Vector3f, val fixed: Boolean) {
        val head get() = Vector3f(foot).add(0f, 1.01f, 0f)
    }

    val x = field.x
    val y = floor(targets.maxOf { it.position.y }) - 1.0 / 16.0
    val z = field.z
    private val basis = Quaternionf().rotateY(field.yaw.toFloat())
    private val halfWidth = field.halfWidth
    private val halfLength = field.halfLength
    private val pegs = targets.map {
        val dx = it.position.x - x
        val dz = it.position.z - z
        val cross = cos(field.yaw) * dx - sin(field.yaw) * dz
        val along = sin(field.yaw) * dx + cos(field.yaw) * dz
        val foot = Vector3f(cross.toFloat(), (floor(it.position.y) - floor(y + .0625)).toFloat(), along.toFloat())
        Peg(it.id, foot, it.complete)
    }.sortedBy { atan2(it.foot.z, it.foot.x) }

    fun parts(): List<Part> = buildList {
        fun box(key: String, material: Material, center: Vector3f, size: Vector3f,
                rotation: Quaternionf = Quaternionf(), glow: Boolean = false) {
            val orientation = Quaternionf(basis).mul(rotation)
            val corner = orientation.transform(Vector3f(size).mul(-.5f)).add(basis.transform(Vector3f(center)))
            add(Part(key, material, Transformation(corner, orientation, size, Quaternionf()), glow))
        }
        fun line(key: String, material: Material, a: Vector3f, b: Vector3f, thickness: Float) {
            val delta = Vector3f(b).sub(a)
            val length = delta.length()
            if (length < .01f) return
            box(key, material, Vector3f(a).add(b).mul(.5f), Vector3f(thickness, thickness, length),
                Quaternionf().rotationTo(Vector3f(0f, 0f, 1f), delta.normalize()))
        }
        val wood = Material.SPRUCE_PLANKS
        val cord = Material.STRIPPED_BIRCH_WOOD
        val rise = (halfWidth * .30f).coerceIn(.40f, 3.2f)
        val peak = 2.85f + rise
        val fraction = pegs.count { it.fixed }.toFloat() / pegs.size
        val opened = .12f + (halfWidth - .12f) * fraction
        val drop = rise * opened / halfWidth
        val pitch = atan2(rise, halfWidth)
        val span = hypot(opened, drop)
        val sides = listOf(-1f, 1f)
        // Tapered fields can have the same nearest stake for two corners. Share only on tiny patches.
        val supports = mutableSetOf<Int>()
        for (end in sides) {
            val tip = Vector3f(0f, peak - .13f, end * halfLength)
            for (side in sides) {
                val corner = Vector3f(side * halfWidth, 0f, end * halfLength)
                val peg = pegs.filterNot { it.id in supports }.ifEmpty { pegs }.minWith(
                    compareBy<Peg> { it.foot.x * side < 0f || it.foot.z * end < 0f }
                        .thenBy { it.foot.distanceSquared(corner) },
                )
                supports += peg.id
                val foot = Vector3f(peg.foot).add(-side * .26f, 0f, -end * .26f)
                val top = Vector3f(foot).apply { y = peak - .13f - rise * abs(x) / halfWidth }
                line("post:$side:$end", wood, foot, top, .17f)
                line("rafter:$side:$end", wood, top, tip, .15f)
            }
        }
        box("ridge", Material.STRIPPED_OAK_WOOD, Vector3f(0f, peak - .07f, 0f),
            Vector3f(.22f, .22f, 2 * halfLength + .16f))
        val panels = ceil(halfLength * 2 / 3.5f).toInt().coerceIn(2, 12)
        val depth = 2 * halfLength / panels
        for (side in sides) {
            val slope = Quaternionf().rotateZ(-side * pitch)
            for (i in 0 until panels) {
                val cloth = if (i % 3 == 1) Material.CYAN_WOOL else Material.BLUE_WOOL
                box("panel:$side:$i", cloth, Vector3f(side * opened / 2, peak - drop / 2, (i + .5f) * depth - halfLength),
                    Vector3f(span, .09f, depth), slope)
            }
            box("hem:$side", Material.LIGHT_BLUE_WOOL, Vector3f(side * opened, peak - drop, 0f),
                Vector3f(.16f, .18f, 2 * halfLength + .02f), slope)
        }
        for ((index, peg) in pegs.withIndex()) {
            val height = if (peg.fixed) 1.12f else 1.48f
            box("stake:${peg.id}", Material.STRIPPED_OAK_WOOD, Vector3f(peg.foot).add(0f, height / 2, 0f),
                Vector3f(.24f, height, .24f), glow = !peg.fixed)
            if (!peg.fixed) continue
            val side = if (peg.foot.x < 0f) -1f else 1f
            val end = abs(peg.foot.z) / halfLength > abs(peg.foot.x) / halfWidth
            val rimX = if (end) peg.foot.x.coerceIn(-opened, opened) else side * opened
            val rimZ = if (end) sign(peg.foot.z) * halfLength else peg.foot.z
            val rim = Vector3f(rimX, peak - rise * abs(rimX) / halfWidth, rimZ)
            line("tie:${peg.id}", cord, peg.head, rim, .067f)
            val next = pegs[(index + 1) % pegs.size]
            if (next.fixed && (pegs.size > 2 || index == 0)) {
                line("edge:${peg.id}", cord, peg.head, next.head, .055f)
            }
        }
    }
}
