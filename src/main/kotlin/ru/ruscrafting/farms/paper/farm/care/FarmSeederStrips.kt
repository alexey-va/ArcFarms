package ru.ruscrafting.farms.paper.farm.care

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmSeederStage
import java.util.UUID

/** Sparse driver-only ground markers stay on the soil as the horse turns. */
internal class FarmSeederStrips(private val displays: PaperPacketDisplays) {
    private val gaps = mutableMapOf<FarmPlotPosition, PacketBlockDisplay>()
    private val trace = mutableMapOf<FarmPlotPosition, PacketBlockDisplay>()
    private var viewer: UUID? = null
    private var last: FarmSeederGuidance.Marks? = null

    fun show(driver: Player, marks: FarmSeederGuidance.Marks?) {
        if (viewer != driver.uniqueId || last?.stage != marks?.stage) clear()
        if (marks == null || last === marks) return
        viewer = driver.uniqueId
        val tilling = marks.stage == FarmSeederStage.TILLING
        sync(driver, gaps, marks.pending, if (tilling) Material.YELLOW_CONCRETE else Material.LIME_CONCRETE,
            if (tilling) FarmCarePresentation.TILL_COLOR else Color.fromRGB(180, 246, 78))
        sync(driver, trace, marks.fresh, Material.CYAN_CONCRETE, null)
        last = marks
    }

    private fun sync(
        driver: Player, active: MutableMap<FarmPlotPosition, PacketBlockDisplay>, wanted: Set<FarmPlotPosition>,
        material: Material, outline: Color?,
    ) {
        active.entries.removeIf { (plot, display) ->
            if (plot in wanted && display.isValid) return@removeIf false
            display.remove()
            true
        }
        for (plot in wanted) {
            if (plot in active || driver.world.name != plot.world) continue
            val top = if (material == Material.YELLOW_CONCRETE) 1.0 else .9375
            val at = Location(driver.world, plot.x + .5, plot.y + top + .014, plot.z + .5)
            val display = displays.spawnBlock(at, material.createBlockData())
            active[plot] = display
            display.isVisibleByDefault = false
            display.showTo(driver)
            display.transformation = if (outline != null) GAP else TRACE
            display.brightness = Display.Brightness(15, 15)
            if (outline != null) {
                display.isGlowing = true
                display.glowColorOverride = outline
                display.pauseWhenNotObserved = false
            }
        }
    }

    fun clear() {
        gaps.values.forEach { it.remove() }
        trace.values.forEach { it.remove() }
        gaps.clear()
        trace.clear()
        viewer = null
        last = null
    }

    private companion object {
        val GAP = Transformation(Vector3f(-.39f, 0f, -.39f), Quaternionf(), Vector3f(.78f, .055f, .78f), Quaternionf())
        val TRACE = Transformation(Vector3f(-.26f, 0f, -.26f), Quaternionf(), Vector3f(.52f, .024f, .52f), Quaternionf())
    }
}
