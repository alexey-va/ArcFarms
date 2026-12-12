package ru.ruscrafting.farms.paper.mine.expedition

import org.bukkit.Material
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.domain.mine.expedition.ExpeditionPoint
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionPlan

/** V4 lift. The copper pedestal, lantern posts and headframe are real, journalled blocks. */
internal class MineLiftPanel(plugin: Plugin, private val plan: MineExpeditionPlan) : AutoCloseable {
    private val renderer = PaperPacketDisplays(plugin, "mine-lift")
    private val displays = parts.map { part -> PartDisplay(part) }
    private var anchor: ExpeditionPoint? = null

    fun move(scene: MineExpeditionScene, center: ExpeditionPoint) {
        if (center == anchor) return
        val at = scene.at(center)
        val stop = nearestStop(plan, center.y)
        for (binding in displays) {
            val part = binding.part
            val material = if (part.stop == stop) Material.SEA_LANTERN else part.material
            val previous = binding.display
            val display = previous ?: renderer.spawnBlock(at, material.createBlockData()).apply {
                viewRange = 1.5f
                teleportDuration = 1
                interpolationDuration = 1
                binding.display = this
            }
            if (previous != null) display.teleport(at)
            if (binding.material != material) {
                if (previous != null) display.blockData = material.createBlockData()
                display.brightness = MineDisplayLighting.brightness(material)
                binding.material = material
            }
            if (previous == null || part.cable) {
                val height = if (part.cable) cableLength(plan, center.y) else part.height
                display.interpolationDelay = 0
                display.transformation = Transformation(
                    Vector3f(part.x - part.width / 2, part.base, part.z - part.depth / 2),
                    Quaternionf(), Vector3f(part.width, height, part.depth), Quaternionf())
            }
        }
        anchor = center
    }

    override fun close() = renderer.close()

    private class PartDisplay(val part: Part) {
        var display: ru.arc.paper.display.PacketBlockDisplay? = null
        var material: Material? = null
    }

    internal data class Part(val material: Material, val x: Float, val base: Float, val z: Float,
        val width: Float, val height: Float, val depth: Float, val stop: Int? = null, val cable: Boolean = false)

    companion object {
        private val stops = listOf("lift_top", "lift_middle", "lift_bottom")
        private const val SHOE_TOP = 2.12f
        fun nearestStop(plan: MineExpeditionPlan, y: Int) =
            stops.indices.minBy { kotlin.math.abs(plan.stations.getValue(stops[it]).y - y) }

        fun cableLength(plan: MineExpeditionPlan, y: Int) =
            (plan.stations.getValue("lift_top").y + 6 - y - SHOE_TOP).coerceAtLeast(.1f)

        val parts = buildList {
            // A shallow instrument box on the existing chiseled copper block, facing the +Z entry.
            add(Part(Material.POLISHED_BLACKSTONE, 0f, 1f, -2f, 1.44f, .08f, .58f))
            add(Part(Material.CUT_COPPER, 0f, 1.08f, -2f, 1.084f, .34f, .42f))
            add(Part(Material.POLISHED_BLACKSTONE, 0f, 1.11f, -1.765f, 1.05f, .28f, .05f))
            // Three descending bars correspond to the three landings. Only the nearest one lights up.
            repeat(3) { index ->
                add(Part(Material.WEATHERED_CUT_COPPER, (index - 1) * .32f, 1.14f, -1.72f,
                    .22f, .22f - index * .05f, .04f, stop = index))
            }
            for (side in listOf(-1f, 1f)) {
                add(Part(Material.EXPOSED_CUT_COPPER, side * .607f, 1.08f, -2f, .13f, .37f, .49f))
                // Shoes sit on the outer corners of the logs, leaving both lanterns unobstructed.
                add(Part(Material.CUT_COPPER, side * 3.37f, 2f, -2.37f, .23f, .12f, .23f))
                add(Part(Material.IRON_CHAIN, side * 3.37f, SHOE_TOP, -2.37f, .65f, 1f, .65f, cable = true))
            }
        }
    }
}
