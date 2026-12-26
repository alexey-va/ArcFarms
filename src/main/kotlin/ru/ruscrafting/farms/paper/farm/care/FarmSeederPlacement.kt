package ru.ruscrafting.farms.paper.farm.care

import org.bukkit.Location
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.placement.FarmSurfacePolicy

/** Retry on the existing care tick. Never request a chunk or scan a whole field looking for a horse. */
internal class FarmSeederPlacement {
    private var offset = 0
    private var checked = 0
    private var unloaded = 0
    private var outside = 0
    private var obstructed = 0
    private var reported = false

    fun diagnostics() = "plots_checked=$checked unloaded=$unloaded outside=$outside obstructed=$obstructed"

    fun find(
        runtime: FarmRuntime,
        anchor: Location,
        warn: (String) -> Unit,
        surface: (Location) -> Boolean = { FarmSurfacePolicy.isSurfaceSpawn(it) },
    ): Location? {
        val world = runtime.region.world
        fun usable(at: Location): Boolean {
            when {
                at.world != world || !runtime.region.contains(at) -> outside++
                !world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4) -> unloaded++
                !surface(at) -> obstructed++
                else -> return true
            }
            return false
        }
        runtime.settings.seederStart?.takeIf { it.world == world.name }?.let { point ->
            val start = Location(world, point.x, point.y, point.z, point.yaw, 0f)
            if (usable(start)) return start
        }
        if (usable(anchor)) return anchor
        val patch = runtime.state.preparationPatch
        // Samples are spread across all beds even on the first attempt. Advance by one
        // row of the interleaved index on each retry to cover the tail of uneven beds.
        val stride = (patch.size + BUDGET - 1) / BUDGET
        if (offset >= stride) offset = 0
        var index = offset++
        while (index < patch.size) {
            val plot: FarmPlotPosition = patch[index]
            checked++
            if (plot.world == world.name) {
                val at = Location(world, plot.x + 0.5, plot.y + 1.05, plot.z + 0.5)
                if (usable(at)) return at
            } else outside++
            index += stride
        }
        if (offset >= stride && !reported) {
            reported = true
            warn("Farm seeder placement deferred: zone=${runtime.settings.id} sequence=${runtime.state.sequence} " +
                "plots=$checked unloaded=$unloaded outside=$outside obstructed=$obstructed")
        }
        return null
    }

    private companion object {
        const val BUDGET = 32
    }
}
