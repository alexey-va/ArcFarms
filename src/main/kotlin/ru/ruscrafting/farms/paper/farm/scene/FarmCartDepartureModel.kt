package ru.ruscrafting.farms.paper.farm.scene

import org.bukkit.Material
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f

/** Local +Z points along the shafts. The pivot stays on the road, including during the exit. */
internal object FarmCartDepartureModel {
    const val HALF_WIDTH = .95
    const val REAR = .92
    const val FRONT = 1.56
    const val CONTACT = .32
    const val WHEEL_X = .78
    const val STEP = 2
    const val END = 38

    data class Pose(val advance: Float, val size: Float)
    data class Part(
        val material: Material,
        val center: Vector3f,
        val dimensions: Vector3f,
        val rolling: Boolean = false,
        val pitch: Float = 0f,
    ) {
        fun transform(pose: Pose): Transformation {
            val rotation = Quaternionf().rotateX(pitch)
            val pivot = Vector3f(center)
            if (rolling) {
                // A fixed stepped tyre retains its contact patch. The wood face and copper spoke roll.
                rotation.rotateX(pose.advance / .5f)
                rotation.transform(pivot.sub(0f, .5f, 0f)).add(0f, .5f, 0f)
            }
            val scale = Vector3f(dimensions).mul(pose.size)
            val corner = rotation.transform(Vector3f(scale).mul(-.5f))
                .add(pivot.mul(pose.size)).add(0f, 0f, pose.advance)
            return Transformation(corner, rotation, scale, Quaternionf())
        }
    }

    /** Brief hold on all four parcels, accelerating travel, then a soft close down to the road. */
    fun pose(age: Int, distance: Double): Pose {
        val t = ((age - 4f) / (END - 4f)).coerceIn(0f, 1f)
        val exit = ((age - END + 8f) / 8f).coerceIn(0f, 1f)
        return Pose(distance.toFloat() * t * (.52f + .48f * t), 1f - .98f * exit * exit * (3f - 2f * exit))
    }

    fun parts(load: Material, count: Int): List<Part> = buildList {
        fun box(material: Material, x: Float, y: Float, z: Float, w: Float, h: Float, d: Float, rolls: Boolean = false) {
            add(Part(material, Vector3f(x, y, z), Vector3f(w, h, d), rolls))
        }

        box(Material.DARK_OAK_PLANKS, 0f, .5f, 0f, 1.78f, .2f, .2f)
        box(Material.SPRUCE_PLANKS, 0f, .67f, 0f, 1.32f, .14f, 1.8f)
        for (side in listOf(-1f, 1f)) {
            box(Material.MANGROVE_PLANKS, side * .6f, .92f, 0f, .12f, .36f, 1.78f)
            box(Material.ACACIA_PLANKS, 0f, .9f, side * .83f, 1.08f, .32f, .12f)
            add(Part(Material.DARK_OAK_PLANKS, Vector3f(side * .42f, .83f, 1.14f),
                Vector3f(.125f, .14f, .81f), pitch = -.42f))
            box(Material.CUT_COPPER, side * .42f, .97f, 1.47f, .155f, .16f, .16f)
            val x = side * WHEEL_X.toFloat()
            box(Material.POLISHED_BLACKSTONE, x, .5f, 0f, .18f, 1f, 2f * CONTACT.toFloat())
            box(Material.POLISHED_BLACKSTONE, x, .5f, 0f, .19f, .64f, 1f)
            box(Material.SPRUCE_PLANKS, x, .5f, 0f, .216f, .60f, .60f, rolls = true)
            box(Material.CUT_COPPER, x, .60f, 0f, .27f, .43f, .13f, rolls = true)
        }

        val grain = load == Material.WHEAT || load == Material.HAY_BLOCK
        val strap = when (load) {
            Material.CARROT -> Material.ORANGE_WOOL
            Material.POTATO -> Material.YELLOW_WOOL
            Material.BAKED_POTATO -> Material.BROWN_WOOL
            else -> Material.RED_WOOL
        }
        repeat(count.coerceIn(0, 4)) { i ->
            val x = if (i % 2 == 0) -.27f else .27f
            val z = if (i < 2) -.38f else .38f
            val h = if (i == 0 || i == 3) .72f else .59f
            box(if (grain) Material.HAY_BLOCK else Material.BARREL, x, .74f + h / 2f, z, .51f, h, .72f)
            if (!grain) box(strap, x, .75f + h / 2f, z, .095f, h, .74f)
        }
    }
}
