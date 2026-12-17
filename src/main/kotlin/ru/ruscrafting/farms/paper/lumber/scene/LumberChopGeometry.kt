package ru.ruscrafting.farms.paper.lumber.scene

import org.joml.Quaternionf
import org.joml.Vector3f
import ru.ruscrafting.farms.domain.lumber.LumberAction
import ru.ruscrafting.farms.domain.lumber.LumberInput
import ru.ruscrafting.farms.domain.lumber.LumberTreeSnapshot
import ru.ruscrafting.farms.domain.lumber.LumberVisualView
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/** Accepted-hit response shares the durable hit count and a transient, post-commit clock with the export. */
internal object LumberChopGeometry {
    const val HIT_TICKS = 14

    /** One exact native box per continuous column. A shorter crown never leaves an invisible target. */
    fun targets(tree: LumberTreeSnapshot): List<LumberSceneGeometry.Part> = buildList {
        val root = tree.root
        val logs = tree.logs.mapTo(hashSetOf()) { it.position }
        val width = tree.trunkWidth
        for (x in root.x until root.x + width) for (z in root.z until root.z + width) {
            var top = root.y
            while (root.copy(x = x, y = top, z = z) in logs) top++
            if (top == root.y) continue
            val height = (top - root.y).toFloat()
            add(LumberSceneGeometry.Part("trunk-$x-$z", Vector3f(x + .5f, root.y + height / 2, z + .5f),
                Vector3f(1f, height, 1f), action = LumberInput(LumberAction.CHOP_TREE)))
        }
    }

    fun tree(view: LumberVisualView): List<LumberSceneGeometry.Part> = buildList {
        val tree = view.state.tree ?: return@buildList
        val root = tree.root
        val width = tree.trunkWidth
        val cutMaterial = cutMaterial(view)
        val ratio = (view.state.chopHits.toDouble() / view.requiredChopHits.coerceAtLeast(1)).coerceIn(0.0, 1.0)
        val age = view.chopHitAgeTicks.toDouble()
        val angle = if (age in 0.0..HIT_TICKS.toDouble())
            (.004 + ratio * .014) * sin(age * PI / 3.5) * exp(-age / 4.0) else 0.0
        val rotation = Quaternionf().rotationAxis(angle.toFloat(), tree.fallZ.toFloat(), 0f, -tree.fallX.toFloat())
        val hinge = Vector3f(root.x + width * .5f, root.y + 2f, root.z + width * .5f)
        for ((index, block) in tree.blocks.withIndex()) {
            val point = block.position
            val center = Vector3f(point.x + .5f, point.y + .5f, point.z + .5f)
            if (view.state.chopHits > 0 && point.y == root.y + 1 &&
                point.x - root.x in 0 until width && point.z - root.z in 0 until width) {
                // Each corner of a broad trunk exposes two faces. Leave the two inner seams intact.
                val faceX = if (width == 1) tree.fallX else if (point.x == root.x) -1 else 1
                val faceZ = if (width == 1) tree.fallZ else if (point.z == root.z) -1 else 1
                fun piece(id: String, at: Vector3f, size: Vector3f, material: String = block.blockData) {
                    add(LumberSceneGeometry.Part("standing-$index-$id", at, size, block = material, highlight = true))
                }
                piece("lower", Vector3f(center.x, point.y + .29f, center.z), Vector3f(1f, .58f, 1f))
                piece("upper", Vector3f(center.x, point.y + .94f, center.z), Vector3f(1f, .12f, 1f))
                val maximumDepth = (.10 + .34 * ratio).toFloat()
                for (slice in 0..5) {
                    val depth = maximumDepth * (1 - abs((slice + .5f) / 3 - 1))
                    val at = Vector3f(center.x - faceX * depth / 2, point.y + .605f + slice * .05f,
                        center.z - faceZ * depth / 2)
                    val size = Vector3f(1 - abs(faceX) * depth, .05f, 1 - abs(faceZ) * depth)
                    piece("notch-$slice", at, size)
                    if (faceX != 0) piece("cut-x-$slice", Vector3f(center.x + faceX * (.502f - depth), at.y, at.z),
                        Vector3f(.008f, .05f, size.z), cutMaterial)
                    if (faceZ != 0) piece("cut-z-$slice", Vector3f(at.x, at.y, center.z + faceZ * (.502f - depth)),
                        Vector3f(size.x, .05f, .008f), cutMaterial)
                }
            } else {
                val upper = point.y >= root.y + 2
                if (upper) center.sub(hinge).rotate(rotation).add(hinge)
                add(LumberSceneGeometry.Part("standing-$index", center, Vector3f(1f),
                    if (upper) Quaternionf(rotation) else Quaternionf(), block = block.blockData, highlight = true, treeBlockIndex = index))
            }
        }
    }

    fun chips(view: LumberVisualView): List<LumberSceneGeometry.Part> = buildList {
        val tree = view.state.tree ?: return@buildList
        val age = view.chopHitAgeTicks
        if (view.state.chopHits == 0 || age !in 0 until HIT_TICKS) return@buildList
        val t = age.toFloat()
        val half = tree.trunkWidth * .5f
        val material = cutMaterial(view)
        for (index in 0..(if (half == 1f) 7 else 6)) {
            val side = (index - 3) / 3f
            val fan = side * (PI * .75).toFloat()
            val directionX = tree.fallX * cos(fan) + tree.fallZ * sin(fan)
            val directionZ = tree.fallZ * cos(fan) - tree.fallX * sin(fan)
            // A broad burst clears the square stem and reads from the approach side too.
            val outward = (half + .09f) / maxOf(abs(directionX), abs(directionZ)) + t * (.035f + (index % 3) * .012f)
            val at = Vector3f(tree.root.x + half + directionX * outward,
                tree.root.y + 1.73f + t * (.035f + (index % 2) * .01f) - t * t * .006f,
                tree.root.z + half + directionZ * outward)
            val scale = (.045f + index % 3 * .012f) * (1 - t / HIT_TICKS)
            add(LumberSceneGeometry.Part("chop-chip-$index", at, Vector3f(scale * 1.8f, scale * .6f, scale),
                Quaternionf().rotationXYZ(t * .25f + index, t * .31f, side), material))
        }
    }

    private fun cutMaterial(view: LumberVisualView): String = view.state.tree?.let { tree ->
        tree.logs.firstOrNull { it.position == tree.root }?.blockData?.substringBefore('[')
            ?.replace("minecraft:", "minecraft:stripped_")?.plus("[axis=y]")
    } ?: "minecraft:stripped_oak_log[axis=y]"
}
