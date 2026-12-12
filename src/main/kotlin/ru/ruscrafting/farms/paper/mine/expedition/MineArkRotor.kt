package ru.ruscrafting.farms.paper.mine.expedition

import org.bukkit.Material
import org.joml.Vector3f
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionStage
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionState
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Authored in the crawler's deck frame. Its nose is the +Z face at z=7.5. */
internal object MineArkRotor {
    const val MODEL = "ark_rotor"
    private const val CUTTER = "ark_cutter"
    private const val BEARING = "ark_bearing"
    private const val HEADLIGHT = "ark_headlight"
    private const val ORE = "ark_sample_"

    val parts: List<MineDisplayBlueprints.Part> = buildList {
        val pivot = Vector3f(0f, 1.5f, 7.5f)
        fun box(material: Material, x: Float, y: Float, z: Float, w: Float, h: Float, d: Float,
            motion: String = "fixed", angle: Float = 0f) {
            add(MineDisplayBlueprints.Part(material, Vector3f(x, y, z), Vector3f(w, h, d),
                angle, motion == CUTTER, pivot, motion, idleHidden = motion.startsWith(ORE)))
        }

        // All eight cutters share the axle. Their swept radius stays inside the three-block nose.
        for (height in listOf(.48f, 2.52f)) {
            box(Material.DEEPSLATE_TILES, 0f, height, 7.56f, 2.96f, .92f, .12f)
        }
        box(Material.DEEPSLATE_TILES, 0f, 1.5f, 7.56f, 2.96f, 1.12f, .12f, BEARING)
        box(Material.POLISHED_BLACKSTONE, 0f, 1.5f, 7.71f, 1.14f, 1.14f, .18f, CUTTER)
        repeat(8) { blade ->
            val angle = blade * PI.toFloat() / 4f
            val x = cos(angle)
            val y = sin(angle)
            box(Material.POLISHED_ANDESITE, x, 1.5f + y, 7.71f, .24f, .71f, .18f, BEARING, angle)
            box(Material.CUT_COPPER, .76f * x, 1.5f + .76f * y, 7.91f, .72f, .29f, .22f, CUTTER, angle)
            box(if (blade % 2 == 0) Material.IRON_BLOCK else Material.YELLOW_CONCRETE,
                1.16f * x, 1.5f + 1.16f * y, 8.16f, .32f, .49f, .28f, CUTTER, angle + .22f)
        }
        box(Material.CHISELED_COPPER, 0f, 1.5f, 7.95f, .54f, .54f, .30f, CUTTER)
        box(Material.IRON_BLOCK, 0f, 1.5f, 8.23f, .42f, .42f, .26f, CUTTER)

        // Recessed pilot lamps flank the breakable row. The same signal faces the driver at the stern.
        for (side in listOf(-1f, 1f)) {
            box(Material.POLISHED_BLACKSTONE, side * 2f, 1.5f, 6.78f, .78f, 2.64f, .56f)
            box(Material.CUT_COPPER, side * 2f, 1.5f, 7.14f, .67f, 1.82f, .16f)
            box(Material.SEA_LANTERN, side * 2f, 1.9f, 7.28f, .46f, .61f, .12f, HEADLIGHT)
            box(Material.SEA_LANTERN, side, 1.42f, -3.58f, .61f, .39f, .16f, HEADLIGHT)
        }
        // The narrow assay tray rests on the boiler. A sample appears only after it has been handed in.
        box(Material.POLISHED_BLACKSTONE, 0f, 2.12f, -1.35f, 2.88f, .24f, .96f)
        repeat(3) { i ->
            box(Material.CUT_COPPER, (i - 1) * .94f, 2.32f, -1.35f, .82f, .16f, .82f)
            box(Material.AMETHYST_BLOCK, (i - 1) * .94f, 2.69f, -1.35f, .58f, .58f, .58f, ORE + i)
        }
    }

    /** The three genuine breakable blocks occupy the cutter sweep. Leave the entire face clear. */
    fun visible(part: MineDisplayBlueprints.Part, state: MineExpeditionState): Boolean = when {
        part.motion == CUTTER || part.motion == BEARING -> state.stage != MineExpeditionStage.ARK_JAM
        part.motion.startsWith(ORE) -> state.stage == MineExpeditionStage.ARK_HOME ||
            state.stage == MineExpeditionStage.ARK_CORES && part.motion.last().digitToInt() in state.completed
        else -> true
    }

    fun lamp(part: MineDisplayBlueprints.Part) = part.motion == HEADLIGHT

    fun signal(state: MineExpeditionState): Material = when (state.stage) {
        MineExpeditionStage.ARK_FUEL -> if (state.completed.isEmpty()) Material.GRAY_CONCRETE else Material.ORANGE_CONCRETE
        MineExpeditionStage.ARK_JAM -> Material.RED_CONCRETE
        MineExpeditionStage.ARK_COOLANT -> if (state.completed.isEmpty()) Material.ORANGE_CONCRETE else Material.LIGHT_BLUE_CONCRETE
        MineExpeditionStage.ARK_CORES, MineExpeditionStage.ARK_HOME -> Material.AMETHYST_BLOCK
        else -> Material.SEA_LANTERN
    }
}
