package ru.ruscrafting.farms.paper.worksite

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Display
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sqrt

/** One vertical billboard pivot at the tip. The raised shaft keeps the joins free of coplanar faces. */
internal object WorksiteGuidanceArrow {
    fun parts(scale: Float = 1f): List<Transformation> = buildList {
        fun beam(x: Float, y: Float, width: Float, height: Float, depth: Float, tilt: Float) {
            val rotation = Quaternionf().rotateZ(tilt)
            val size = Vector3f(width, height, depth).mul(scale)
            val corner = rotation.transform(Vector3f(size).mul(-.5f)).add(x * scale, y * scale, 0f)
            add(Transformation(corner, rotation, size, Quaternionf()))
        }
        beam(0f, .575f, .22f, 1.15f, .20f, 0f)
        for (side in listOf(-1f, 1f)) {
            beam(side * .25f, .25f, .39f * sqrt(2f), .11f * sqrt(2f), .16f, side * (PI / 4).toFloat())
        }
    }
}

/** An anchor shared by teammates has a single three-part packet scene and an explicit private audience. */
internal class WorksiteGuidanceArrows(private val displays: PaperPacketDisplays) {
    data class Anchor(val at: Location, val color: Color, val range: Float, val scale: Float = 1.25f)
    private class Arrow(val parts: List<PacketBlockDisplay>, var viewers: Set<UUID> = emptySet()) {
        fun remove() = parts.forEach { it.remove() }
    }

    private val active = mutableMapOf<Anchor, Arrow>()

    fun reconcile(desired: Map<Anchor, Set<UUID>>) {
        active.entries.removeIf { (_, arrow) ->
            arrow.parts.any { !it.isValid }.also { if (it) arrow.remove() }
        }
        for ((anchor, viewers) in desired) {
            val arrow = active.getOrPut(anchor) {
                // Keep all three entity IDs while an animal moves or a patch loses its centre cell.
                val previous = active.keys.asSequence().filter {
                    it !in desired && it.color == anchor.color && it.range == anchor.range && it.scale == anchor.scale &&
                        it.at.world === anchor.at.world && it.at.distanceSquared(anchor.at) <= 9.0
                }.minByOrNull { it.at.distanceSquared(anchor.at) }
                previous?.let { active.remove(it) }?.also { moving ->
                    moving.parts.forEach { it.teleport(anchor.at) }
                } ?: spawn(anchor)
            }
            if (viewers == arrow.viewers) continue
            for (id in arrow.viewers - viewers) arrow.parts.forEach { it.hideFrom(id) }
            for (id in viewers - arrow.viewers) arrow.parts.forEach { it.showTo(id) }
            arrow.viewers = viewers
        }
        active.entries.removeIf { (anchor, arrow) ->
            (anchor !in desired).also { if (it) arrow.remove() }
        }
    }

    fun releasePlayer(playerId: UUID) {
        active.entries.removeIf { (_, arrow) ->
            if (playerId !in arrow.viewers) return@removeIf false
            arrow.viewers = arrow.viewers - playerId
            if (arrow.viewers.isEmpty()) arrow.remove() else arrow.parts.forEach { it.hideFrom(playerId) }
            arrow.viewers.isEmpty()
        }
    }

    fun clear() {
        active.values.forEach(Arrow::remove)
        active.clear()
    }

    private fun spawn(anchor: Anchor): Arrow {
        val parts = mutableListOf<PacketBlockDisplay>()
        val block = material(anchor.color).createBlockData()
        try {
            for (pose in WorksiteGuidanceArrow.parts(anchor.scale)) {
                val part = displays.spawnBlock(anchor.at, block)
                parts += part
                part.isVisibleByDefault = false
                part.billboard = Display.Billboard.VERTICAL
                part.transformation = pose
                part.teleportDuration = 4
                part.viewRange = anchor.range
                part.brightness = Display.Brightness(15, 15)
                part.glowColorOverride = anchor.color
                part.isGlowing = true
                part.pauseWhenNotObserved = false
            }
        } catch (failure: Exception) {
            parts.forEach { it.remove() }
            throw failure
        }
        return Arrow(parts)
    }

    private fun material(color: Color): Material = when {
        color.green > color.red && color.green >= color.blue -> Material.LIME_CONCRETE
        color.blue > color.red && color.red > 130 -> Material.PURPLE_CONCRETE
        color.blue > color.red -> Material.LIGHT_BLUE_CONCRETE
        color.green < 110 && color.red > 210 -> Material.RED_CONCRETE
        color.green < 180 -> Material.ORANGE_CONCRETE
        else -> Material.YELLOW_CONCRETE
    }
}
