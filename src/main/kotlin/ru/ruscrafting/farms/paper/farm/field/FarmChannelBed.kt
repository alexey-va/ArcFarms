package ru.ruscrafting.farms.paper.farm.field

import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ManagedFarmBlockRecord
import ru.ruscrafting.farms.paper.MaterialRules
import kotlin.math.floor

internal fun FarmPointPosition.channelSoil() =
    FarmPlotPosition(world, floor(x).toInt(), floor(y).toInt() - 1, floor(z).toInt())

internal fun FarmShiftState.intersectsChannel(contains: (FarmPlotPosition) -> Boolean): Boolean =
    phase == FarmPhase.INCIDENT && incidentType == FarmIncidentType.CHANNELS &&
        specialIncident?.points.orEmpty().any { contains(it.channelSoil()) }

/** Never infer a missing crop from the order or the original plot. It may have been replanted. */
internal fun ManagedFarmBlockRecord.activePlant() = activeCropData
    ?.let { runCatching { org.bukkit.Bukkit.createBlockData(it) }.getOrNull() }
    ?.takeIf { MaterialRules.isPlantableCrop(it.material) }

/** A journal identifies the cell. Recheck both layers before writing either one after a pause. */
internal fun Block.isChannelBed(originalCrop: String? = null): Boolean {
    if (type != Material.FARMLAND && type != Material.DIRT && type != Material.WATER && !type.isAir) return false
    val above = getRelative(BlockFace.UP).type
    return above.isAir || (above.name == originalCrop && MaterialRules.isPlantableCrop(above))
}
