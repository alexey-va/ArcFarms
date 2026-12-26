package ru.ruscrafting.farms.paper.farm.incident.action

import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import kotlin.math.ceil
import kotlin.math.floor
import org.bukkit.Location
import ru.ruscrafting.farms.domain.FarmIncidentPlanner
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.domain.placement.WorksitePlacementPlanner
import ru.ruscrafting.farms.domain.toWorksitePlacementPoint
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.field.FarmIncidentCropIndex
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort

/** Reuse the full field for tramples. Only a small spread of planted beds is needed to choose routes. */
internal object FarmBoarField {
    const val SAMPLE_SIZE = 128

    fun plan(
        runtime: FarmRuntime,
        field: FarmIncidentCropIndex,
        seed: Long,
        tasks: WorksiteTaskPort,
        isCurrent: () -> Boolean,
    ): CompletableFuture<FarmActionIncidentPlanAttempt> {
        val token = tasks.lifecycleToken()
        val count = runtime.settings.boarBreakout.activeBoars
        val wanted = (count * 16).coerceIn(16, 64)
        val candidates = ArrayList<FarmPlotPosition>(SAMPLE_SIZE)
        return tasks.compute {
            WorksitePlacementPlanner.seededOrder(field.positions, seed, FarmPlotPosition::toWorksitePlacementPoint)
        }.thenCompose { ordered ->
            tasks.callSync(token) {
                val iterator = ordered.iterator()
                // Count accepted crops, not probes. A sparse field may need the very last indexed bed.
                tasks.capture(token, isCurrent) {
                    if (!iterator.hasNext()) return@capture true
                    val position = iterator.next()
                    if (field.planted(runtime, position)) candidates += position
                    candidates.size == SAMPLE_SIZE || !iterator.hasNext()
                }
            }.thenCompose { it }
        }.thenCompose {
            tasks.compute {
                FarmIncidentPlanner.centralDispersedCenters(candidates, wanted, minimumSpacing = 6.0, selectionIndex = seed)
            }
        }.thenCompose { selected ->
            tasks.callSync(token) {
                if (!isCurrent()) throw CancellationException("Boar route was replaced")
                val valid = selected.filter { field.planted(runtime, it) }
                if (valid.size < count) {
                    FarmActionIncidentPlanAttempt(null, candidates.size,
                        if (candidates.isEmpty()) "no_eligible_crops" else "insufficient_spaced_plots")
                } else {
                    FarmActionIncidentPlanAttempt(
                        FarmSpecialIncidentState(
                            points = valid.map { FarmPointPosition(it.world, it.x + 0.5, it.y + 1.0, it.z + 0.5) },
                            plots = valid,
                        ),
                        candidates.size,
                        boarField = field,
                    )
                }
            }
        }
    }

    /** A hoof reaches the current soil level and the single step on either side, never a separate field below. */
    fun nearby(at: Location, radius: Double, indexed: Set<FarmPlotPosition>): List<FarmPlotPosition> {
        val world = at.world.name
        val y = floor(at.y - 0.125).toInt()
        val radiusSquared = radius * radius
        val plots = ArrayList<FarmPlotPosition>()
        for (x in ceil(at.x - 0.5 - radius).toInt()..floor(at.x - 0.5 + radius).toInt()) {
            for (z in ceil(at.z - 0.5 - radius).toInt()..floor(at.z - 0.5 + radius).toInt()) {
                val dx = x + 0.5 - at.x
                val dz = z + 0.5 - at.z
                if (dx * dx + dz * dz > radiusSquared) continue
                for (soilY in y - 1..y + 1) {
                    val plot = FarmPlotPosition(world, x, soilY, z)
                    if (plot in indexed) plots += plot
                }
            }
        }
        return plots.sortedBy { plot ->
            val dx = plot.x + 0.5 - at.x
            val dz = plot.z + 0.5 - at.z
            dx * dx + dz * dz
        }
    }
}
