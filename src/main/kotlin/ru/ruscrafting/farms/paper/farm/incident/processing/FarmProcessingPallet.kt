package ru.ruscrafting.farms.paper.farm.incident.processing

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmProcessingLayout

/** All slats share the saved, level pallet anchor. Their top is the first package's contact plane. */
internal object FarmProcessingPallet {
    const val DECK_HEIGHT = .25
    const val LAYER_HEIGHT = .8

    data class Board(val material: Material, val pose: Transformation)

    fun boards(at: Location, material: String, active: Boolean): List<FarmProcessingSceneObject> = buildList {
        // Old profiles used a complete stack of barrels as an ItemDisplay. Never put it under the cargo.
        val planks = Material.matchMaterial(material)?.takeIf { it.name.endsWith("_PLANKS") }
            ?: Material.OAK_PLANKS
        fun board(type: Material, x: Float, y: Float, z: Float, width: Float, height: Float, depth: Float) {
            val pose = Transformation(Vector3f(x - width / 2, y, z - depth / 2), Quaternionf(),
                Vector3f(width, height, depth), Quaternionf())
            add(FarmProcessingSceneObject(FarmProcessingSceneRole.OUTPUT_PALLET, size, at,
                glowing = active, board = Board(type, pose)))
        }
        for (row in -1..1) board(Material.SPRUCE_PLANKS, 0f, 0f, row * .78f, 2.06f, .15f, .18f)
        for (column in -2..2) board(planks, column * .44f, .15f, 0f, .4f, DECK_HEIGHT.toFloat() - .15f, 1.94f)
    }

    /** Source slot identity stays in the shift. Fill the deck from the bottom even for out-of-order deliveries. */
    fun slot(base: FarmPointPosition, index: Int): FarmPointPosition {
        require(index in 0..15)
        return FarmProcessingLayout.offset(base, index % 2 - .5, (index / 2 % 2 - .5) * .9,
            DECK_HEIGHT + index / 4 * LAYER_HEIGHT)
    }
}
