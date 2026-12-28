package ru.ruscrafting.farms.paper.mine.lift

import org.bukkit.Material
import org.bukkit.block.BlockFace
import kotlin.math.roundToInt

/** The configured X/Z are the intact wall face; Y is the landing's floor height. */
internal data class MineLiftCallButton(val panel: LiftPoint) {
    val facing: BlockFace = when (Math.floorMod((panel.yaw / 90f).roundToInt(), 4)) {
        0 -> BlockFace.SOUTH
        1 -> BlockFace.WEST
        2 -> BlockFace.NORTH
        else -> BlockFace.EAST
    }
    val yaw: Float = when (facing) {
        BlockFace.SOUTH -> 0f
        BlockFace.WEST -> 90f
        BlockFace.NORTH -> 180f
        else -> -90f
    }
    data class Layer(val material: Material, val origin: LiftPoint, val sx: Double, val sy: Double, val sz: Double)

    // Dimensions and distances from the wall are in sixteenths of a block.
    // All three faces share the label's centreline and one click target.
    val layers = listOf(
        layer(Material.IRON_BLOCK, 7.0, 5.5, back = 0.0, front = .7),
        layer(Material.POLISHED_BLACKSTONE, 6.0, 4.5, back = .7, front = 1.05),
        layer(MineLiftTheme.MINE.panelMaterial, 5.0, 3.5, back = 1.05, front = 2.15),
    )
    val interaction = offset(.14, 1.3)
    val label = offset(.035, 2.0).copy(yaw = yaw)

    private fun layer(material: Material, width: Double, height: Double, back: Double, front: Double): Layer {
        val depth = front - back
        val sx = (if (facing.modX == 0) width else depth) / 16
        val sy = height / 16
        val sz = (if (facing.modZ == 0) width else depth) / 16
        val center = offset(.002 + (back + front) / 32, BUTTON_HEIGHT)
        // Full block displays start at their minimum corner and keep zero yaw on every wall.
        val origin = LiftPoint(center.x - sx / 2, center.y - sy / 2, center.z - sz / 2)
        return Layer(material, origin, sx, sy, sz)
    }

    private fun offset(normal: Double, height: Double) = LiftPoint(
        panel.x + facing.modX * normal,
        panel.y + height,
        panel.z + facing.modZ * normal,
    )

    companion object {
        private const val BUTTON_HEIGHT = 1.5
        const val INTERACTION_WIDTH = .45f
        const val INTERACTION_HEIGHT = .4f
        const val LABEL_SCALE = .65f
    }
}
