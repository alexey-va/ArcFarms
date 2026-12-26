package ru.ruscrafting.farms.paper.farm.incident.pest

import org.bukkit.entity.Interaction
import org.bukkit.entity.ItemDisplay
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.paper.farm.FarmFieldPoiVisibility

/** The visible root ball and its interaction box share the same ground plane and dimensions. */
internal object FarmPestNestScene {
    fun apply(display: ItemDisplay, hitbox: Interaction, settings: FarmZoneSettings, health: Int) {
        val pose = pose(settings.pestNestDisplayScale, settings.pestNestHealth, health)
        // NONE preserves the block's unit cube. Scale towards the soil, never towards the centre in midair.
        display.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
        display.transformation = pose
        display.viewRange = FarmFieldPoiVisibility.fullField(settings.displayViewRange)
        display.isGlowing = true
        hitbox.interactionWidth = pose.scale.x
        hitbox.interactionHeight = pose.scale.y
        hitbox.isResponsive = true
    }

    fun pose(scale: Float, maxHealth: Int, health: Int): Transformation {
        val remaining = (health.toFloat() / maxHealth.coerceAtLeast(1)).coerceIn(0f, 1f)
        val width = scale * (0.25f + 0.75f * remaining)
        // Keep the last clickable face at crop height, even among fully grown wheat.
        val height = scale * 0.25f + width * 0.5f
        return Transformation(
            Vector3f(0f, height / 2f, 0f), Quaternionf(), Vector3f(width, height, width), Quaternionf(),
        )
    }
}
