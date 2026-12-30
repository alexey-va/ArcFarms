package ru.ruscrafting.farms.paper.farm.leaderboard

import org.joml.Quaternionf
import org.joml.Vector3f

/** Centred on the ground between the posts. The two reading faces are at z = ±0.13. */
internal object FarmBoardGeometry {
    data class Part(
        val id: String,
        val block: String,
        val center: Vector3f,
        val size: Vector3f,
        val rotation: Quaternionf = Quaternionf(),
    )

    val parts: List<Part> = buildList {
        fun block(
            id: String, material: String,
            x: Float, y: Float, z: Float,
            width: Float, height: Float, depth: Float,
            rotation: Quaternionf = Quaternionf(),
        ) {
            add(Part(id, "minecraft:$material", Vector3f(x, y, z), Vector3f(width, height, depth), rotation))
        }

        val beam = "stripped_dark_oak_log[axis=x]"
        val trim = "stripped_spruce_log[axis=x]"
        val copper = "waxed_cut_copper"
        block("panel", "black_terracotta", 0f, 2.41f, 0f, 4.5f, 3.18f, .26f)
        block("sill", beam, 0f, .71f, 0f, 5.28f, .22f, .52f)
        block("sill-edge", trim, 0f, .848f, 0f, 4.40f, .08f, .335f)
        block("lintel", beam, 0f, 4.105f, 0f, 5.82f, .21f, .68f)
        block("lintel-edge", trim, 0f, 3.972f, 0f, 4.39f, .084f, .337f)
        block("heading-rule", trim, 0f, 3.29f, 0f, 4.38f, .042f, .29f)
        block("footer-rule", trim, 0f, 1.415f, 0f, 4.38f, .035f, .29f)
        block("purlin", beam, 0f, 4.35f, 0f, 5.75f, .28f, .59f)
        block("ridge", copper, 0f, 4.59f, 0f, 5.89f, .2f, .21f)

        for (side in listOf(-1, 1)) {
            val x = side * 2.425f
            block("post-$side", "stripped_dark_oak_log[axis=y]", x, 2.14f, 0f, .31f, 3.52f, .455f)
            block("bead-$side", "stripped_spruce_log[axis=y]", side * 2.225f, 2.386f, 0f, .11f, 3.21f, .36f)
            block("foot-$side", "polished_tuff", x, .15f, 0f, .53f, .3f, .64f)
            block("shoe-$side", copper, x, .355f, 0f, .415f, .11f, .535f)
            block("brace-$side", beam, side * 2.042f, .427f, 0f, .77f, .127f, .355f,
                Quaternionf().rotationZ(-side * .7853982f))
            block("bolt-$side", copper, x, .71f, 0f, .137f, .137f, .575f, Quaternionf().rotationZ(.7853982f))
            block("collar-$side", copper, x, 3.835f, 0f, .39f, .1f, .535f)
            block("capital-$side", beam, x, 3.95f, 0f, .425f, .13f, .585f)
            // The hanging lantern's hook reaches the top of its model cube.
            block("lantern-$side", "lantern[hanging=true,waterlogged=false]", side * 2.79f, 3.6f, 0f, .8f, .8f, .8f)

            block("roof-$side", "deepslate_tiles", 0f, 4.388f, side * .344f, 5.87f, .14f, .69f,
                Quaternionf().rotationX(side * .5f))
            block("eave-$side", copper, 0f, 4.17f, side * .644f, 5.9f, .087f, .091f)

            // The inlaid ear of wheat goes through the panel, so both faces share its silhouette.
            block("straw-$side", "yellow_terracotta", side * 1.057f, 1.13f, 0f, 1.49f, .026f, .281f)
            for (tier in 0..1) {
                block("grain-$side-$tier", "yellow_concrete", side * .093f, 1.034f + tier * .138f, 0f,
                    .083f, .165f, .302f, Quaternionf().rotationZ(-side * .86f))
            }
        }
        block("stalk", "yellow_terracotta", 0f, 1.069f, 0f, .035f, .347f, .291f)
        block("tip", "yellow_concrete", 0f, 1.289f, 0f, .096f, .096f, .306f, Quaternionf().rotationZ(.7853982f))
    }
}
