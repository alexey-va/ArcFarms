package ru.ruscrafting.farms.paper.farm.harvest.workers

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.data.Ageable
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.placement.WorksitePlacementPlanner
import ru.ruscrafting.farms.domain.placement.WorksitePlacementPoint
import ru.ruscrafting.farms.domain.worksite.WorksiteDeterministicSeed
import ru.ruscrafting.farms.paper.FarmHarvestCropIndex
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.platform.FarmBlockPassability
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class WorkerLanding(val stand: Location, val focus: Location)
internal data class WorkerBed(
    val soil: FarmPlotPosition,
    val crop: Material,
    val spot: WorkerLanding,
    val patchIndex: Int?,
)

/** Sample the same two sources as field maintenance, sharing one budget even when the index is incomplete. */
internal class FarmHarvestWorkerField(
    private val index: FarmHarvestCropIndex,
    private val points: FarmPointProvider,
    private val passability: FarmBlockPassability,
) {
    private var root: Set<FarmPlotPosition>? = null
    private var cursor: Iterator<FarmPlotPosition>? = null
    private var patchRoot: List<FarmPlotPosition>? = null
    private var patchOffset = 0
    private var selection = 0L

    fun nextBed(runtime: FarmRuntime, home: Location, reserved: FarmPlotPosition?, last: FarmPlotPosition?): WorkerBed? {
        val beds = index.beds(runtime.settings.id)
        val patch = runtime.state.preparationPatch
        if (beds.isEmpty() && patch.isEmpty()) return null
        if (patch !== patchRoot || patchOffset >= patch.size) {
            patchRoot = patch
            patchOffset = 0
        }
        if (beds !== root || cursor?.hasNext() != true) {
            root = beds
            cursor = beds.iterator()
        }
        val remaining = requireNotNull(cursor)
        val candidates = LinkedHashMap<FarmPlotPosition, Int?>(SAMPLE)
        for (scanned in 0 until SCAN) {
            if (candidates.size == SAMPLE || patchOffset >= patch.size && !remaining.hasNext()) break
            // Alternate while both sources have entries. Keep the saved list offset for O(1) contact checks.
            val fromPatch = patchOffset < patch.size && (scanned % 2 == 0 || !remaining.hasNext())
            val patchIndex = if (fromPatch) patchOffset++ else null
            val p = if (patchIndex != null) patch[patchIndex] else remaining.next()
            if (p.world != home.world.name || p == reserved || abs(p.y + 1 - home.y) > 5.0) continue
            val dx = p.x + 0.5 - home.x
            val dz = p.z + 0.5 - home.z
            if (dx * dx + dz * dz !in MIN_DISTANCE_SQUARED..MAX_DISTANCE_SQUARED) continue
            if (reserved != null && abs(p.x - reserved.x) + abs(p.z - reserved.z) < 3) continue
            if (patchIndex != null || p !in candidates) candidates[p] = patchIndex
        }
        val seed = WorksiteDeterministicSeed.derive(runtime.state.placementSequence, ++selection)
        val ordered = WorksitePlacementPlanner.seededOrder(candidates.keys, seed) {
            WorksitePlacementPoint(it.world, it.x + 0.5, it.y.toDouble(), it.z + 0.5)
        }
        var previous: WorkerBed? = null
        for (p in ordered) {
            val crop = mature(runtime, p) ?: continue
            val focus = Location(home.world, p.x + 0.5, p.y + 1.45, p.z + 0.5)
            val stand = CARDINALS.mapNotNull { (dx, dz) -> stand(runtime, p.x + dx, p.y, p.z + dz) }
                .minByOrNull { it.distanceSquared(home) } ?: continue
            val bed = WorkerBed(p, crop, WorkerLanding(stand, focus), candidates[p])
            if (p != last) return bed
            previous = bed
        }
        return previous
    }

    /** Recheck after the walk and again on contact. The player always keeps the actual crop. */
    fun stillRipe(runtime: FarmRuntime, bed: WorkerBed): Boolean {
        val inPatch = bed.patchIndex?.let { runtime.state.preparationPatch.getOrNull(it) } == bed.soil
        return (inPatch || bed.soil in index.beds(runtime.settings.id)) && mature(runtime, bed.soil) == bed.crop
    }

    fun landing(runtime: FarmRuntime, slot: Int, blocked: Location? = null): WorkerLanding? {
        val world = runtime.region.world
        val destinations = if (blocked == null) listOf(FarmPointKind.CART, FarmPointKind.RECEIVING)
            else listOf(FarmPointKind.RECEIVING, FarmPointKind.CART)
        for (kind in destinations) {
            val p = points.resolve(runtime, kind)
            if (p.world != world.name) continue
            val focus = Location(world, p.x, p.y, p.z)
            if (!runtime.region.contains(focus) || !focus.isChunkLoaded) continue
            // Leave the cart and its interaction hitbox clear, approaching from opposite sides.
            for (i in SIDES.indices) {
                val (dx, dz) = SIDES[(i + 2 * slot) % SIDES.size]
                val x = focus.blockX + dx
                val z = focus.blockZ + dz
                val floor = p.y.roundToInt() - 1
                val stand = stand(runtime, x, floor, z) ?: stand(runtime, x, floor - 1, z)
                    ?: stand(runtime, x, floor + 1, z) ?: continue
                if (blocked != null && blocked.distanceSquared(stand) < 1.0) continue
                return WorkerLanding(stand, focus.clone().add(0.0, 0.85, 0.0))
            }
        }
        return null
    }

    private fun mature(runtime: FarmRuntime, p: FarmPlotPosition): Material? {
        val world = runtime.region.world
        if (p.world != world.name || p.y !in world.minHeight until world.maxHeight - 2 ||
            !world.isChunkLoaded(p.x shr 4, p.z shr 4)
        ) return null
        val soil = world.getBlockAt(p.x, p.y, p.z)
        if (soil.type != Material.FARMLAND || !runtime.region.contains(soil.location)) return null
        val crop = world.getBlockAt(p.x, p.y + 1, p.z)
        if (crop.type.name !in runtime.settings.crops || !MaterialRules.isPlantableCrop(crop.type) ||
            !runtime.region.contains(crop.location)
        ) return null
        val age = crop.blockData as? Ageable ?: return null
        return crop.type.takeIf { age.age == age.maximumAge }
    }

    private fun stand(runtime: FarmRuntime, x: Int, floor: Int, z: Int): Location? {
        val world = runtime.region.world
        if (floor !in world.minHeight until world.maxHeight - 2 || !world.isChunkLoaded(x shr 4, z shr 4)) return null
        val support = world.getBlockAt(x, floor, z).type
        val height = when (support) {
            Material.FARMLAND, Material.DIRT_PATH -> 0.9375
            else -> if (support.isOccluding && support.isSolid) 1.0 else return null
        }
        val at = Location(world, x + 0.5, floor + height, z + 0.5)
        if (!runtime.region.contains(at)) return null
        val feet = world.getBlockAt(x, floor + 1, z)
        if (!feet.type.isAir && (!MaterialRules.isPlantableCrop(feet.type) || feet.type == Material.SWEET_BERRY_BUSH)) return null
        if (!passability.isPassable(feet) || !world.getBlockAt(x, floor + 2, z).type.isAir) return null
        return at
    }

    private companion object {
        const val SCAN = 192
        const val SAMPLE = 16
        const val MIN_DISTANCE_SQUARED = 16.0
        const val MAX_DISTANCE_SQUARED = 24.0 * 24.0
        val CARDINALS = listOf(1 to 0, 0 to 1, -1 to 0, 0 to -1)
        val SIDES = CARDINALS.map { (x, z) -> x * 2 to z * 2 }
    }
}
