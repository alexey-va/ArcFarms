package ru.ruscrafting.farms.paper.mine.working

import org.bukkit.Color
import org.bukkit.Location
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.paper.worksite.WorksiteGuidanceTarget
import kotlin.math.abs

/** The boarding instruction is useful only when the player can reach the same hitbox the rig spawns. */
internal enum class MineDriveBoarding(val key: String, val width: Float, val height: Float) {
    RAIL("rail-board", 1.45f, 1.35f),
    DRILL("drive-board", 2.5f, 2.1f);

    fun target(cart: Location, heading: Float, floor: Int, eye: Location): WorksiteGuidanceTarget {
        val dx = (abs(eye.x - cart.x) - width / 2).coerceAtLeast(0.0)
        val dz = (abs(eye.z - cart.z) - width / 2).coerceAtLeast(0.0)
        val dy = eye.y - eye.y.coerceIn(cart.y, cart.y + height)
        val role = if (dx * dx + dy * dy + dz * dz <= 3.0 * 3.0) ObjectiveTargetRole("working") else APPROACH
        // At the doorway the roof beam occludes the cab. The rear panel stays below the beam.
        val facing = cart.clone().apply { yaw = heading; pitch = 0f }.direction
        val behind = cart.toVector().subtract(eye.toVector()).dot(facing)
        val tip = cart.clone().apply {
            if (behind > 2.3) {
                subtract(facing.multiply(1.75))
                y = floor + 2.2
            } else {
                y = floor + 3.55
            }
        }
        return WorksiteGuidanceTarget("working_$key", role, cart.clone().add(0.0, .7, 0.0),
            Color.fromRGB(255, 183, 65), arrowTip = tip, arrowScale = .62f)
    }

    companion object {
        val APPROACH = ObjectiveTargetRole("working_approach")
    }
}
