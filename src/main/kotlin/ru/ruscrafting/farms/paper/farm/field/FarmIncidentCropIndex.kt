package ru.ruscrafting.farms.paper.farm.field

import org.bukkit.Location
import org.bukkit.block.BlockFace
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.paper.FarmBlockPolicy
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.block
import ru.ruscrafting.farms.paper.farm.placement.FarmSurfacePolicy

/** Coordinates are safe for worker-side planning. Live eligibility must be checked on the Paper thread. */
internal class FarmIncidentCropIndex(
    val positions: Set<FarmPlotPosition>,
    private val operationPoints: List<FarmPointPosition>,
) {
    fun available(runtime: FarmRuntime, position: FarmPlotPosition, plantedOnly: Boolean): Boolean {
        if (position !in positions) return false
        val soil = position.block() ?: return false
        if (soil.type !in FARM_SOIL_TYPES || !runtime.region.contains(soil.location) ||
            isNearOperationPoint(soil.location, operationPoints) || !FarmSurfacePolicy.isOutdoorBed(soil)
        ) return false
        val crop = soil.getRelative(BlockFace.UP).type
        return (!plantedOnly || !crop.isAir) && FarmBlockPolicy.isOpenBedContent(crop, runtime.settings.crops)
    }

    fun planted(runtime: FarmRuntime, position: FarmPlotPosition) = available(runtime, position, plantedOnly = true)
}

internal fun isNearOperationPoint(location: Location, operationPoints: Collection<FarmPointPosition>): Boolean =
    operationPoints.any { point ->
        point.world == location.world.name && kotlin.math.abs(point.y - location.y) <= 3.0 &&
            (point.x - location.x) * (point.x - location.x) + (point.z - location.z) * (point.z - location.z) <= 9.0
    }
