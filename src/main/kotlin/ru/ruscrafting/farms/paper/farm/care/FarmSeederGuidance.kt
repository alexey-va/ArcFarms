package ru.ruscrafting.farms.paper.farm.care

import org.bukkit.Location
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.entity.Player
import ru.ruscrafting.farms.domain.FarmPlotGeometry
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmSeederStage
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.seederStage
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.MaterialRules
import java.util.UUID

/** One route per horse. It cannot change a block, the stage, speed, or anyone's contribution. */
internal class FarmSeederGuidance {
    private var driver: UUID? = null
    private var stage: FarmSeederStage? = null
    private var previous: Location? = null
    private var misses = 0
    private var mark: FarmPlotPosition? = null
    private var manual = false
    private var expires = 0L

    fun reset() {
        driver = null
        previous = null
        misses = 0
        mark = null
    }

    private fun follow(id: UUID, current: FarmSeederStage) {
        if (driver == id && stage == current) return
        reset()
        driver = id
        stage = current
    }

    fun destination(runtime: FarmRuntime, id: UUID, now: Long): Location? {
        val target = mark ?: return null
        val current = runtime.state.seederStage() ?: return null
        if (driver != id || current != stage || now >= expires || target in completed(runtime.state, current)) return null
        return Location(runtime.region.world, target.x + .5, target.y + 1.12, target.z + .5)
    }

    fun diagnostics(runtime: FarmRuntime, id: UUID?, now: Long): String {
        val at = id?.let { destination(runtime, it, now) }
        val source = if (at == null) "none" else if (manual) "helper" else "automatic"
        val target = if (at == null) "none" else "${at.blockX},${at.blockY - 1},${at.blockZ}"
        return "missed_passes=$misses route=$source route_plot=$target"
    }

    /** Sampled only on the existing five-tick work pulse, including a pass outside the working edge. */
    fun sample(runtime: FarmRuntime, id: UUID, at: Location, now: Long, credited: Int, pending: List<FarmPlotPosition>): Boolean {
        val current = runtime.state.seederStage() ?: return false
        follow(id, current)
        val from = previous
        previous = at
        mark?.let { if (now >= expires || it in completed(runtime.state, current) || !usable(runtime, it)) mark = null }
        if (credited > 0) {
            misses = 0
            if (!manual) mark = null
            return false
        }
        if (from == null || from.world != at.world ||
            (at.x - from.x) * (at.x - from.x) + (at.z - from.z) * (at.z - from.z) < .01 ||
            mark != null) {
            misses = 0
            return false
        }
        if (++misses < 12) return false
        misses = 0
        return point(runtime, pending, at, now, byHelper = false)
    }

    /** A real clicked bed wins. From the bench, aim across already-worked ground towards the next gap. */
    fun suggest(runtime: FarmRuntime, id: UUID, helper: Player, clicked: Block?, now: Long): Boolean {
        val current = runtime.state.seederStage() ?: return false
        follow(id, current)
        val pending = remaining(runtime.state, current)
        val eye = helper.eyeLocation
        val aim = clicked?.location?.toCenterLocation() ?: run {
            val direction = eye.direction
            val level = pending.firstOrNull()?.y?.plus(1.0) ?: return false
            val distance = if (direction.y < -.01) ((level - eye.y) / direction.y).coerceIn(0.0, 32.0) else 16.0
            eye.add(direction.multiply(distance))
        }
        return point(runtime, pending, aim, now, byHelper = true)
    }

    private fun point(
        runtime: FarmRuntime, pending: List<FarmPlotPosition>, at: Location, now: Long, byHelper: Boolean,
    ): Boolean {
        val worldName = runtime.region.world.name
        // Rank the bounded, already-indexed patch. Inspect at most sixteen blocks and never load a chunk.
        val nearby = pending.asSequence().filter { it.world == worldName }.sortedBy {
            val dx = it.x + .5 - at.x
            val dz = it.z + .5 - at.z
            dx * dx + dz * dz
        }.take(16).filter { usable(runtime, it) }.toList()
        val first = nearby.firstOrNull() ?: return false
        val target = if (byHelper && first.x == at.blockX && first.z == at.blockZ) first else {
            val radius = runtime.settings.seederWorkingRadius
            FarmPlotGeometry.center(nearby.filter {
                it.y == first.y && FarmPlotGeometry.horizontalDistanceSquared(first, it) <= radius * radius
            }) ?: return false
        }
        mark = target
        manual = byHelper
        expires = now + 20_000L
        return true
    }

    private fun usable(runtime: FarmRuntime, plot: FarmPlotPosition): Boolean {
        val world = runtime.region.world
        if (!runtime.region.contains(Location(world, plot.x + .5, plot.y + 1.12, plot.z + .5))) return false
        // A far plot can be the last one. Guide from the saved patch and revalidate on approach.
        if (!world.isChunkLoaded(plot.x shr 4, plot.z shr 4)) return true
        val crop = world.getBlockAt(plot.x, plot.y, plot.z).getRelative(BlockFace.UP).type
        return crop.isAir || (stage == FarmSeederStage.PLANTING && MaterialRules.isPlantableCrop(crop))
    }

    companion object {
        fun remaining(state: FarmShiftState, stage: FarmSeederStage): List<FarmPlotPosition> {
            val plots = if (stage == FarmSeederStage.TILLING) state.preparationPatch else state.tilledPlots
            return plots.filterNot(completed(state, stage)::contains)
        }

        private fun completed(state: FarmShiftState, stage: FarmSeederStage) =
            if (stage == FarmSeederStage.TILLING) state.tilledPlots else state.plantedPlots
    }
}
