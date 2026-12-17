package ru.ruscrafting.farms.paper.farm.care

import net.kyori.adventure.text.Component
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.entity.Display
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.domain.FarmSeederStage

/** The only physical objects are the horse and its clickable seats. All parts share a level yaw pivot. */
internal class FarmImplementScene(private val displays: PaperPacketDisplays) {
    private val parts = mutableListOf<PacketBlockDisplay>()
    private var label: PacketTextDisplay? = null
    private var shape: Shape? = null
    private var last: Location? = null

    fun sync(
        at: Location, stage: FarmSeederStage, lead: Double, spacing: Double, count: Int,
        name: Component, showLabel: Boolean = true,
    ) {
        val pivot = at.clone().also { it.pitch = 0f }
        val wanted = Shape(stage, lead, spacing, count)
        val rebuild = shape != wanted || label?.isValid != true || parts.any { !it.isValid }
        if (rebuild) {
            clear()
            try {
                for (part in FarmImplementModel.parts(stage, lead, spacing, count)) {
                    val display = displays.spawnBlock(pivot, part.material.createBlockData())
                    parts += display
                    display.transformation = part.transform
                    display.teleportDuration = 1
                    display.viewRange = 1.0f
                }
                label = displays.spawnText(caption(pivot), name)
                label?.apply {
                    billboard = Display.Billboard.VERTICAL
                    backgroundColor = Color.fromARGB(128, 16, 16, 16)
                    isShadowed = true
                    viewRange = 0.7f
                    teleportDuration = 1
                }
                shape = wanted
            } catch (failure: Exception) {
                clear()
                throw failure
            }
        } else if (pivot != last) {
            // Fixed displays need the horse's yaw as well as its position. A passenger link
            // would suppress world teleports and place the pivot at the rider's seat.
            parts.forEach { it.teleport(pivot) }
            label?.teleport(caption(pivot))
        }
        label?.isVisibleByDefault = showLabel
        last = pivot
    }

    private fun caption(pivot: Location) = pivot.clone().add(0.0, 2.25, 0.0)

    fun clear() {
        parts.forEach { it.remove() }
        parts.clear()
        label?.remove()
        label = null
        last = null
        shape = null
    }

    private data class Shape(val stage: FarmSeederStage, val lead: Double, val spacing: Double, val count: Int)
}
