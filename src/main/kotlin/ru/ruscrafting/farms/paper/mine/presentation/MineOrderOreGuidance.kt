package ru.ruscrafting.farms.paper.mine.presentation

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.block.BlockFace
import org.bukkit.entity.Player
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.MineResource
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.index.MineAnchorRole
import ru.ruscrafting.farms.paper.mine.index.MineBlockIndex
import ru.ruscrafting.farms.paper.worksite.WorksiteGuidanceTarget

/** Each four-block square is a landmark, never a request to mine a selected block. */
internal class MineOrderOreGuidance(private val index: MineBlockIndex) {
    fun targets(runtime: MineRuntime, player: Player): List<WorksiteGuidanceTarget> {
        if (!runtime.settings.miningOnly || runtime.state.phase != MinePhase.MINING) return emptyList()
        return targetsAt(runtime, player.location)
    }

    fun targetsAt(runtime: MineRuntime, at: Location): List<WorksiteGuidanceTarget> {
        if (at.world !== runtime.region.world || !runtime.onShiftFloor(at.blockY)) return emptyList()
        val needed = when (runtime.state.phase) {
            MinePhase.IDLE, MinePhase.COOLDOWN -> runtime.nextOrder().requestedResources
            MinePhase.MINING -> runtime.remainingResources()
            else -> return emptyList()
        }
        if (needed.isEmpty()) return emptyList()
        val areas = index.nearbyTargets(runtime.settings.id, MineAnchorRole.MINEABLE, at, RADIUS)
            .asSequence().filter { runtime.onShiftFloor(it.y) }
            .groupBy { Area(it.x shr 2, it.z shr 2) }
        var budget = MAX_INSPECTIONS
        for ((area, points) in areas.entries.sortedBy { it.key.distanceSquared(at) }) {
            if (points.size < 2) continue
            var count = 0
            var height = 0
            for (point in points) {
                if (--budget < 0) return emptyList()
                val material = at.world.getBlockAt(point.x, point.y, point.z).type
                if (material !in runtime.mineableMaterials || MineResource.fromMaterial(material.name) !in needed ||
                    !exposed(runtime, point)) continue
                height += point.y
                if (++count == 2) break
            }
            if (count < 2) continue
            // The marker is stationary across replacements. Its coordinates are between block centres.
            val centre = Location(at.world, area.x, height.toDouble() / count + .5, area.z)
            return listOf(WorksiteGuidanceTarget("ore_area:${area.cellX}:${area.cellZ}",
                ObjectiveTargetRole("ore_area"), centre, AMBER, arrowTip = centre.clone().add(0.0, 2.4, 0.0)))
        }
        return emptyList()
    }

    private fun exposed(runtime: MineRuntime, point: WorksitePosition): Boolean {
        val world = runtime.region.world
        return FACES.any { face ->
            val x = point.x + face.modX
            val y = point.y + face.modY
            val z = point.z + face.modZ
            y in world.minHeight until world.maxHeight && world.isChunkLoaded(x shr 4, z shr 4) &&
                world.getBlockAt(x, y, z).type.isAir
        }
    }

    private data class Area(val cellX: Int, val cellZ: Int) {
        val x get() = cellX * 4 + 2.0
        val z get() = cellZ * 4 + 2.0
        fun distanceSquared(at: Location): Double = (at.x - x) * (at.x - x) + (at.z - z) * (at.z - z)
    }

    private companion object {
        const val RADIUS = 32
        const val MAX_INSPECTIONS = 192
        val AMBER = Color.fromRGB(255, 200, 87)
        val FACES = listOf(BlockFace.UP, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.WEST, BlockFace.EAST, BlockFace.DOWN)
    }
}

internal fun MineRuntime.remainingResources(): Set<String> {
    val order = currentOrder() ?: return emptySet()
    return order.requestedResources.filterTo(linkedSetOf()) { resource ->
        order.normalizedRequirements[resource]?.let { (state.minedByMaterial[resource] ?: 0) < it } ?: true
    }
}
