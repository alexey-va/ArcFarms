package ru.ruscrafting.farms.domain

/** Decides which managed crop beds may advance a crop-based special incident. */
object FarmSpecialCropPolicy {
    fun isEligible(
        type: FarmIncidentType,
        position: FarmPlotPosition,
        managedPlots: Collection<FarmPlotPosition>,
    ): Boolean = when (type) {
        FarmIncidentType.MARKET -> position in managedPlots
        else -> false
    }
}
