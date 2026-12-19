package ru.ruscrafting.farms.paper.platform

import net.kyori.adventure.text.Component
import org.bukkit.Color
import org.bukkit.entity.Display
import org.bukkit.entity.TextDisplay
import ru.arc.paper.display.PacketTextDisplay

internal val FARM_LABEL_LIGHT = Display.Brightness(15, 15)

internal data class FarmTextDisplayStyle(
    val billboard: Display.Billboard = Display.Billboard.VERTICAL,
    val alignment: TextDisplay.TextAlignment = TextDisplay.TextAlignment.CENTER,
    val lineWidth: Int = 180,
    val backgroundColor: Color = Color.fromARGB(0, 0, 0, 0),
    val shadowed: Boolean = true,
    val viewRange: Float,
    val persistent: Boolean = false,
    val brightness: Display.Brightness? = FARM_LABEL_LIGHT,
)

/** Applies the complete visual contract of one farm TextDisplay. */
internal fun interface FarmTextDisplayRenderer {
    fun render(entity: TextDisplay, text: Component, style: FarmTextDisplayStyle)

    fun renderPacket(entity: PacketTextDisplay, text: Component, style: FarmTextDisplayStyle) {
        entity.text(text)
        entity.billboard = style.billboard
        entity.alignment = style.alignment
        entity.lineWidth = style.lineWidth
        entity.backgroundColor = style.backgroundColor
        entity.isShadowed = style.shadowed
        entity.brightness = style.brightness
        entity.viewRange = style.viewRange
    }
}

internal object PaperFarmTextDisplayRenderer : FarmTextDisplayRenderer {
    override fun render(entity: TextDisplay, text: Component, style: FarmTextDisplayStyle) {
        entity.text(text)
        entity.billboard = style.billboard
        entity.alignment = style.alignment
        entity.lineWidth = style.lineWidth
        entity.backgroundColor = style.backgroundColor
        entity.isShadowed = style.shadowed
        entity.brightness = style.brightness
        entity.viewRange = style.viewRange
        entity.isPersistent = style.persistent
    }
}
