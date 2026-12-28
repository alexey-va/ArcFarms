package ru.ruscrafting.farms.paper.mine.working

import ru.ruscrafting.farms.config.MineShiftFloor
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MineWorkingPlacement
import ru.ruscrafting.farms.paper.mine.MineRuntime

/** A reserve belongs to one incident slot. The runtime itself is mutable across shifts. */
internal class MineWorkingAttempt(private val owner: MineRuntime) {
    val sequence = owner.state.sequence
    val cursor = owner.state.incidentCursor
    val floor = owner.shiftFloor
    private val order = owner.state.orderId
    private val region = owner.region
    private val settings = owner.settings
    private val objective = owner.state.incident?.objectiveNonce

    fun current(runtime: MineRuntime): Boolean =
        owner === runtime && runtime.region === region && runtime.settings === settings && runtime.state.sequence == sequence &&
            runtime.state.incidentCursor == cursor && runtime.state.orderId == order &&
            runtime.shiftFloor == floor && runtime.state.incident?.objectiveNonce == objective

    fun accepts(placement: MineWorkingPlacement): Boolean = floor == null ||
        (floor.id == placement.floorId && floor.contains(placement.entrance.y) && floor.contains(placement.entrance.y + 1))
}

/** Recovery must never create a new room for an old entrance on a different shift floor. */
internal fun MineRuntime.allowsWorking(type: MineIncidentType, placement: MineWorkingPlacement): Boolean {
    val floor = shiftFloor ?: return true
    val entry = placement.entrance
    return allowsOrderIncident(type) && entry.world == region.world.name &&
        region.bounds.contains(entry.x, entry.y, entry.z) && floor.fits(type, placement)
}

internal fun MineShiftFloor.fits(type: MineIncidentType, placement: MineWorkingPlacement): Boolean =
    id == placement.floorId && contains(placement.entrance.y) &&
        contains(placement.entrance.y + MineWorkingLayout.maxHeight(type, placement))
