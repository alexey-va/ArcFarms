package ru.ruscrafting.farms.paper.mine.expedition

import org.bukkit.Material
import org.joml.Vector3f
import kotlin.math.PI

/**
 * A two-sided mine headframe. The cyan chevron points down into the expedition;
 * the amber chevron points back up. Only the client animates the portal texture.
 * No portal blocks are placed and the interaction remains the travel owner's.
 */
internal object MineExpeditionPortalModel {
    const val WIDTH = 2.7f
    const val HEIGHT = 3f
    private const val BEVEL = (PI / 4).toFloat()

    private val preparing = frame(Material.GRAY_STAINED_GLASS, Material.YELLOW_TERRACOTTA, false)
    private val entrance = frame(Material.NETHER_PORTAL, Material.SEA_LANTERN, false)
    private val exit = frame(Material.NETHER_PORTAL, Material.OCHRE_FROGLIGHT, true)

    fun parts(returning: Boolean, ready: Boolean): List<MineDisplayBlueprints.Part> = when {
        returning -> exit
        ready -> entrance
        else -> preparing
    }

    fun illuminated(material: Material) = material == Material.SEA_LANTERN ||
        material == Material.OCHRE_FROGLIGHT || material == Material.NETHER_PORTAL

    /** Preparation swaps only materials. Geometry and display identities remain stable. */
    private fun frame(field: Material, lamp: Material, returning: Boolean) = buildList {
        fun box(material: Material, x: Float, y: Float, width: Float, height: Float, depth: Float, angle: Float = 0f) {
            add(MineDisplayBlueprints.Part(material, Vector3f(x, y, 0f), Vector3f(width, height, depth), angle))
        }

        // Recess the animated field behind the rim. All solid trim clears a two-block-tall player.
        box(field, 0f, 1.33f, 1.8f, 2.48f, .32f)
        box(Material.POLISHED_BLACKSTONE, 0f, .055f, 1.66f, .11f, .48f)
        box(lamp, 0f, .105f, 1.69f, .045f, .515f)
        for (side in listOf(-1f, 1f)) {
            val x = side * 1.09f
            box(Material.CHISELED_DEEPSLATE, x, .18f, .52f, .36f, .76f)
            box(Material.POLISHED_BLACKSTONE_BRICKS, x, 1.30f, .34f, 1.88f, .49f)
            box(Material.CUT_COPPER, x, .43f, .43f, .18f, .62f)
            box(Material.CHISELED_COPPER, x, 2.02f, .48f, .33f, .65f)
            box(Material.CUT_COPPER, side * .82f, 2.45f, .91f, .35f, .54f, -side * BEVEL)
            box(lamp, side * .895f, 1.15f, .085f, 2.06f, .29f)
            box(lamp, side * .6875f, 2.2975f, .54f, .085f, .30f, -side * BEVEL)
        }
        box(Material.POLISHED_BLACKSTONE_BRICKS, 0f, 2.735f, 1.27f, .36f, .58f)
        box(lamp, 0f, 2.525f, 1.03f, .075f, .31f)
        box(Material.CHISELED_COPPER, 0f, 2.64f, .50f, .50f, .68f, BEVEL)
        val slope = if (returning) -BEVEL else BEVEL
        box(lamp, -.1f, 2.64f, .28f, .082f, .72f, -slope)
        box(lamp, .1f, 2.64f, .28f, .082f, .732f, slope)
    }
}
