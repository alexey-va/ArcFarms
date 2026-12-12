package ru.ruscrafting.farms.paper.mine.presentation

import org.bukkit.Location
import ru.ruscrafting.farms.paper.worksite.WorksiteGuidanceTarget
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Bearings are relative to the player's view. A target directly above/below has no forward bearing. */
internal data class MineTargetBearing(val arrow: String, val distance: Int, val elevation: Int) {
    companion object {
        private val arrows = listOf("↑", "↑→", "→", "↓→", "↓", "↓←", "←", "↑←")

        fun nearest(from: Location, targets: List<WorksiteGuidanceTarget>): MineTargetBearing? {
            val position = targets.asSequence().filter {
                it.loaded && it.position.world === from.world && it.role.value != "destination"
            }.minByOrNull { it.position.distanceSquared(from) }?.position ?: return null
            val dx = position.x - from.x
            val dz = position.z - from.z
            val yaw = Math.toDegrees(atan2(-dx, dz)) - from.yaw
            val arrow = if (dx * dx + dz * dz < 1.0) "" else arrows[floor((yaw + 22.5) / 45.0).toInt().mod(8)]
            return MineTargetBearing(arrow, sqrt(position.distanceSquared(from)).roundToInt(), position.blockY - from.blockY)
        }
    }
}
