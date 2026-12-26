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
import kotlin.math.cos
import kotlin.math.sin

/** One route per horse. It cannot change a block, the stage, speed, or anyone's contribution. */
internal class FarmSeederGuidance {
    private var driver: UUID? = null
    private var stage: FarmSeederStage? = null
    private var previous: Location? = null
    private var misses = 0
    private var mark: FarmPlotPosition? = null
    private var manual = false
    private var expires = 0L
    private val passes = ArrayDeque<List<FarmPlotPosition>>()
    private var marks: Marks? = null

    data class Marks(val stage: FarmSeederStage, val pending: Set<FarmPlotPosition>, val fresh: Set<FarmPlotPosition>)

    fun marks(id: UUID): Marks? = marks?.takeIf { driver == id }

    fun reset() {
        driver = null
        previous = null
        misses = 0
        mark = null
        manual = false
        passes.clear()
        marks = null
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
    fun sample(
        runtime: FarmRuntime, id: UUID, at: Location, now: Long, credited: Int,
        pending: List<FarmPlotPosition>, processed: Collection<FarmPlotPosition> = emptyList(),
    ): Boolean {
        val current = runtime.state.seederStage() ?: return false
        follow(id, current)
        val from = previous
        previous = at
        val done = completed(runtime.state, current)
        mark?.let { if (now >= expires || it in done || !usable(runtime, it)) mark = null }
        val visible = representatives(runtime, pending, done, at)
        if (mark == null) {
            // Lead into the next pass while there is unworked soil in front of the plough.
            val lead = runtime.settings.seederWorkingRadius + 3.0
            val yaw = Math.toRadians(at.yaw.toDouble())
            val aim = at.clone().add(-sin(yaw) * lead, 0.0, cos(yaw) * lead)
            val ahead = visible.minByOrNull { distance(it, aim) }
            if (ahead != null) {
                mark = ahead
                manual = false
                expires = now + 20_000L
            } else if (pending.isNotEmpty()) {
                // A tile's central bed may be obstructed, especially in the final few rows.
                point(runtime, pending.filterNot(done::contains), aim, now, byHelper = false)
            }
        }
        mark?.let(visible::add)
        if (passes.size == TRACE_PULSES) passes.removeFirst()
        val stride = (processed.size + 3) / 4
        passes.addLast(if (stride == 0) emptyList() else processed.filterIndexed { index, plot ->
            index % stride == 0 && plot in done
        })
        marks = Marks(current, visible, passes.flatten().toSet())
        if (credited > 0 || from == null || from.world != at.world || manual || mark == null ||
            (at.x - from.x) * (at.x - from.x) + (at.z - from.z) * (at.z - from.z) < .01) {
            misses = 0
            return false
        }
        // Keep the delayed action bar separate from the always-visible route.
        return ++misses == 12
    }

    /** At most one real remaining bed per eight-block square. No world scan and no chunk loads. */
    private fun representatives(
        runtime: FarmRuntime, pending: List<FarmPlotPosition>, done: Set<FarmPlotPosition>, at: Location,
    ): MutableSet<FarmPlotPosition> {
        val world = runtime.region.world.name
        val centers = mutableMapOf<Pair<Int, Int>, FarmPlotPosition>()
        fun offset(plot: FarmPlotPosition): Int {
            val x = (plot.x and 7) * 2 - 7
            val z = (plot.z and 7) * 2 - 7
            return x * x + z * z
        }
        for (plot in pending) {
            if (plot.world != world || plot in done) continue
            val cell = (plot.x shr 3) to (plot.z shr 3)
            val old = centers[cell]
            if (old == null || offset(plot) < offset(old)) centers[cell] = plot
        }
        return centers.values.sortedBy { distance(it, at) }.take(MAX_MARKS)
            .filterTo(linkedSetOf()) { usable(runtime, it) }
    }

    private fun distance(plot: FarmPlotPosition, at: Location): Double {
        val dx = plot.x + .5 - at.x
        val dz = plot.z + .5 - at.z
        return dx * dx + dz * dz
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
        val nearby = pending.asSequence().filter { it.world == worldName }.sortedBy { distance(it, at) }
            .take(16).filter { usable(runtime, it) }.toList()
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
        private const val TRACE_PULSES = 4
        private const val MAX_MARKS = 24

        fun remaining(state: FarmShiftState, stage: FarmSeederStage): List<FarmPlotPosition> {
            val plots = if (stage == FarmSeederStage.TILLING) state.preparationPatch else state.tilledPlots
            return plots.filterNot(completed(state, stage)::contains)
        }

        private fun completed(state: FarmShiftState, stage: FarmSeederStage) =
            if (stage == FarmSeederStage.TILLING) state.tilledPlots else state.plantedPlots
    }
}
