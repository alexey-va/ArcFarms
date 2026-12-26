package ru.ruscrafting.farms.paper.farm.care

import net.kyori.adventure.text.Component
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.domain.FarmSeederStage
import ru.ruscrafting.farms.paper.platform.FARM_LABEL_LIGHT
import java.util.UUID

/** The only physical objects are the horse and its clickable seats. All parts share a level yaw pivot. */
internal class FarmImplementScene(private val displays: PaperPacketDisplays) {
    private val parts = mutableListOf<PacketBlockDisplay>()
    private val wheels = mutableListOf<Pair<FarmImplementPart, PacketBlockDisplay>>()
    private var travel = FarmWheelTravel()
    private val guides = mutableListOf<PacketBlockDisplay>()
    private val strips = FarmSeederStrips(displays)
    private var preview: Preview? = null
    private var label: PacketTextDisplay? = null
    private var shape: Shape? = null
    private var last: Location? = null

    val viewer: UUID? get() = preview?.driver
    val activeSections: Int get() = preview?.active?.countOneBits() ?: 0

    fun sync(
        at: Location, stage: FarmSeederStage, lead: Double, spacing: Double, count: Int,
        name: Component, showLabel: Boolean = true,
    ) {
        val pivot = at.clone().also { it.pitch = 0f }
        val wanted = Shape(stage, lead, spacing, count)
        val rebuild = shape != wanted || label?.isValid != true || parts.any { !it.isValid }
        if (rebuild) {
            val previousTravel = travel
            clear()
            travel = previousTravel
            try {
                for (part in FarmImplementModel.parts(stage, lead, spacing, count)) {
                    val display = displays.spawnBlock(pivot, part.material.createBlockData())
                    parts += display
                    if (part.axleX != null) {
                        wheels += part to display
                        display.interpolationDuration = 1
                        display.transformation = part.rolling(travel.angle(part.axleX), lead)
                    } else display.transformation = part.transform
                    display.teleportDuration = 1
                    display.viewRange = 1.0f
                }
                label = displays.spawnText(caption(pivot), name)
                label?.apply {
                    billboard = Display.Billboard.VERTICAL
                    brightness = FARM_LABEL_LIGHT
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
            guides.forEach { it.teleport(pivot) }
            val previous = requireNotNull(last)
            if (previous.x != pivot.x || previous.z != pivot.z || previous.yaw != pivot.yaw) {
                travel.move(pivot.x - previous.x, pivot.z - previous.z, previous.yaw, pivot.yaw)
                for ((part, display) in wheels) {
                    display.interpolationDelay = 0
                    display.transformation = part.rolling(travel.angle(requireNotNull(part.axleX)), lead)
                }
            }
            label?.teleport(caption(pivot))
        }
        label?.isVisibleByDefault = showLabel
        last = pivot
    }

    private fun caption(pivot: Location) = pivot.clone().add(0.0, 2.25, 0.0)

    fun showSwath(driver: Player, radius: Double, active: Int) {
        val wanted = Preview(driver.uniqueId, radius, active)
        if (wanted == preview && guides.all { it.isValid }) return
        hideSwath()
        val shape = shape ?: return
        val at = last ?: return
        try {
            for (part in FarmImplementModel.swath(shape.stage, shape.spacing, shape.count, radius, active)) {
                val display = displays.spawnBlock(at, part.material.createBlockData())
                guides += display
                display.isVisibleByDefault = false
                display.showTo(driver)
                display.transformation = part.transform
                display.teleportDuration = 1
                display.brightness = Display.Brightness(14, 14)
            }
            preview = wanted
        } catch (failure: Exception) {
            hideSwath()
            throw failure
        }
    }

    fun hideSwath() {
        guides.forEach { it.remove() }
        guides.clear()
        preview = null
    }

    fun showPlots(driver: Player, guidance: FarmSeederGuidance) = strips.show(driver, guidance.marks(driver.uniqueId))

    fun park() {
        strips.clear()
        if (preview != null) hideSwath()
        label?.isVisibleByDefault = true
    }

    fun clear() {
        strips.clear()
        hideSwath()
        wheels.clear()
        travel = FarmWheelTravel()
        parts.forEach { it.remove() }
        parts.clear()
        label?.remove()
        label = null
        last = null
        shape = null
    }

    private data class Shape(val stage: FarmSeederStage, val lead: Double, val spacing: Double, val count: Int)
    private data class Preview(val driver: UUID, val radius: Double, val active: Int)
}
