package ru.ruscrafting.farms.paper.mine.presentation

import org.bukkit.Location
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetStatus
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.expedition.MineExpeditionPortalPolicy
import ru.ruscrafting.farms.paper.mine.floorwork.MineFloorActivities
import ru.ruscrafting.farms.paper.mine.lift.MineLiftAccess
import ru.ruscrafting.farms.paper.mine.point.galleryTurn

/** Choose a safe landing and face the first action once, before the travel teleport. */
internal class MineShiftArrival(
    private val lift: MineLiftAccess?,
    private val ores: MineOrderOreGuidance,
    private val machines: MineFloorActivities,
) {
    fun location(runtime: MineRuntime, default: Location): Location {
        val floor = runtime.shiftFloor ?: return default
        val exit = lift?.floors()?.firstOrNull { it.id == floor.id }?.exit ?: return default
        if (!runtime.region.contains(exit) || !floor.contains(exit.blockY) ||
            !MineExpeditionPortalPolicy.safeArrival(exit)) return default
        val landing = exit.clone()
        val focus = focus(runtime, landing)
        val target = runtime.galleryTurn(landing, focus) ?: focus ?: return landing
        if (target.world !== landing.world || !floor.contains(target.blockY)) return landing
        val direction = target.toVector().subtract(landing.toVector()).setY(0)
        if (direction.lengthSquared() > 0) landing.direction = direction
        return landing
    }

    private fun focus(runtime: MineRuntime, at: Location): Location? {
        val incident = runtime.state.incident ?: return ores.targetsAt(runtime, at).firstOrNull()?.position
        if (incident.type in MineFloorActivities.TYPES) return machines.anchor(runtime, incident.type)
        fun WorksitePosition.center() = Location(at.world, x + .5, y + .5, z + .5)
        // The lift already faces the expedition portal. Never aim at an off-site objective.
        incident.working?.placement?.entrance?.let { return it.center() }
        return runtime.state.objective?.targets.orEmpty().asSequence()
            .filter { it.status == ObjectiveTargetStatus.AVAILABLE && it.position.world == at.world.name }
            .map { it.position.center() }
            .minByOrNull { it.distanceSquared(at) }
    }
}
