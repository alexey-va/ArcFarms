package ru.ruscrafting.farms.paper.worksite

import org.bukkit.Color
import org.bukkit.block.data.BlockData
import org.bukkit.entity.BlockDisplay
import org.bukkit.entity.Display
import org.bukkit.util.Transformation
import ru.arc.paper.display.PacketBlockDisplay

/** Copies the real block shape, including directional buds, rails and fences. */
internal object WorksiteBlockGlow {
    val AMBER: Color = Color.fromRGB(255, 194, 84)
    private val LIGHT = Display.Brightness(15, 15)
    private const val RANGE = 8f

    fun apply(display: BlockDisplay, data: BlockData, color: Color) = with(display) {
        block = data.clone()
        isPersistent = false
        isGlowing = true
        glowColorOverride = color
        brightness = LIGHT
        viewRange = RANGE
        transformation = outline(transformation)
    }

    fun apply(display: PacketBlockDisplay, color: Color) = with(display) {
        isGlowing = true
        glowColorOverride = color
        brightness = LIGHT
        viewRange = RANGE
        transformation = outline(transformation)
        pauseWhenNotObserved = false
    }

    private fun outline(transform: Transformation) = transform.also {
        it.translation.set(-0.001f, -0.001f, -0.001f)
        it.scale.set(1.002f)
    }
}
