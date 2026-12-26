package ru.ruscrafting.farms.paper.farm.incident.fire

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.MultipleFacing
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.placement.WorksitePlacementPlanner
import ru.ruscrafting.farms.domain.placement.WorksitePlacementPoint
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.platform.FarmBlockPassability
import kotlin.math.abs
import kotlin.math.floor

/** Only vertical surfaces visible from the central aisle. No upward-facing support is eligible. */
internal class FarmBarnInterior(
    private val runtime: FarmRuntime,
    private val pen: FarmPointPosition,
    private val passability: FarmBlockPassability,
) {
    private val world = runtime.region.world
    private val config = runtime.settings.barnFire
    private val bounds = config.interior ?: legacyInterior()
    val pending: Boolean get() = ((bounds.minX shr 4)..(bounds.maxX shr 4)).any { cx ->
        ((bounds.minZ shr 4)..(bounds.maxZ shr 4)).any { cz -> !world.isChunkLoaded(cx, cz) }
    }

    fun usable(point: FarmPointPosition, active: Boolean): Boolean {
        if (point.world != world.name) return false
        val at = Location(world, point.x, point.y, point.z)
        if (!bounds.contains(at.blockX, at.blockY, at.blockZ) || !runtime.region.contains(at) || attachment(at) == null) return false
        // A missing chunk is deferred, not evidence that the underlying wall was altered.
        if (!at.isChunkLoaded) return true
        return supported(at) && (at.block.type == Material.AIR || active && at.block.type == Material.FIRE)
    }

    fun supported(at: Location): Boolean {
        if (at.world !== world || !runtime.region.contains(at) || at.blockY !in (world.minHeight + 1)..(world.maxHeight - 2)) return false
        val face = attachment(at) ?: return false
        val x = at.blockX + face.modX
        val z = at.blockZ + face.modZ
        if (!bounds.contains(x, at.blockY, z) || !world.isChunkLoaded(x shr 4, z shr 4)) return false
        return fuel(world.getBlockAt(x, at.blockY, z)) != null && passability.isPassable(at.block.getRelative(BlockFace.UP))
    }

    fun ignite(at: Location) {
        val data = Material.FIRE.createBlockData()
        if (data is MultipleFacing) data.setFace(requireNotNull(attachment(at)), true)
        at.block.setBlockData(data, false)
    }

    fun plan(count: Int): List<FarmPointPosition> {
        if (pen.world != world.name || pending) return emptyList()
        val candidates = mutableMapOf<Block, Surface>()
        val mid = bounds.minZ + (bounds.maxZ - bounds.minZ) / 2
        fun add(block: Block, face: BlockFace) {
            val kind = fuel(block) ?: return
            val air = block.getRelative(face.oppositeFace)
            if (!bounds.contains(air.x, air.y, air.z) || air.type != Material.AIR || !runtime.region.contains(air.location) ||
                !passability.isPassable(air.getRelative(BlockFace.UP))
            ) return
            val point = FarmPointPosition(world.name, air.x + 0.5 + face.modX * OFFSET, air.y + 0.02, air.z + 0.5 + face.modZ * OFFSET)
            candidates.putIfAbsent(air, Surface(point, kind))
        }
        for (y in maxOf(bounds.minY, world.minHeight + 1)..minOf(bounds.maxY, world.maxHeight - 2)) {
            for (x in bounds.minX..bounds.maxX) {
                for (face in listOf(BlockFace.NORTH, BlockFace.SOUTH)) {
                    val row = if (face == BlockFace.NORTH) mid downTo bounds.minZ else (mid + 1)..bounds.maxZ
                    for (z in row) {
                        val block = world.getBlockAt(x, y, z)
                        if (block.type.isAir) continue
                        // Stop at the first fixture. Never place flames behind a partition, lantern or wall.
                        add(block, face)
                        break
                    }
                }
            }
            // The western wall faces down the aisle. At the opposite end only the gateposts face it.
            for (z in bounds.minZ..bounds.maxZ) {
                val x = bounds.minX
                if (bounds.maxX - x >= 3 && (1..3).all { world.getBlockAt(x + it, y, z).type.isAir }) {
                    add(world.getBlockAt(x, y, z), BlockFace.WEST)
                }
            }
        }
        val ordered = WorksitePlacementPlanner.seededOrder(candidates.values, runtime.state.placementSequence) {
            with(it.point) { WorksitePlacementPoint(world, x, y, z) }
        }
        return spread(ordered, count)
    }

    private fun fuel(block: Block): Fuel? = when {
        block.type == Material.HAY_BLOCK -> Fuel.HAY
        block.type == Material.BARREL -> Fuel.BARRELS
        !Tag.PLANKS.isTagged(block.type) && !Tag.LOGS.isTagged(block.type) -> null
        block.x == bounds.maxX -> Fuel.ENTRANCE
        block.x == bounds.minX || block.z == bounds.minZ || block.z == bounds.maxZ -> Fuel.WALL
        else -> Fuel.TIMBER
    }

    /** Give the entrance, far wall and stored goods their own starting points, then grow adjacent fronts. */
    private fun spread(ordered: List<Surface>, count: Int): List<FarmPointPosition> {
        val remaining = ordered.toMutableSet()
        val groups = mutableListOf<List<Surface>>()
        while (remaining.isNotEmpty()) {
            val group = mutableListOf(remaining.first())
            remaining.remove(group.first())
            var i = 0
            while (i < group.size) {
                val point = group[i++].point
                remaining.removeAll { other -> point.neighbours(other.point) && group.add(other) }
            }
            groups += group
        }
        groups.sortByDescending { it.size }
        val starts = mutableListOf<FarmPointPosition>()
        val limit = minOf(config.initialHotspotCount, count)
        for (kind in Fuel.entries) {
            if (starts.size == limit) break
            val group = groups.firstOrNull { it.any { surface -> surface.fuel == kind } } ?: continue
            starts += group.first { it.fuel == kind }.point
            groups.remove(group)
        }
        starts += groups.take(limit - starts.size).map { it.first().point }
        val available = ordered.map { it.point }.filterNot { it in starts }.toMutableList()
        while (starts.size < limit && available.isNotEmpty()) {
            val next = available.maxBy { candidate -> starts.minOf { it.distanceSquared(candidate) } }
            available.remove(next)
            starts += next
        }
        val fronts = starts.map { mutableListOf(it) }
        while (starts.size < count) {
            val before = starts.size
            for (front in fronts) {
                if (starts.size == count) break
                val next = available.firstOrNull { candidate ->
                    front.any { it.neighbours(candidate) } && starts.none { it.distanceSquared(candidate) < config.minSpacing * config.minSpacing }
                } ?: continue
                available.remove(next)
                starts += next
                front += next
            }
            if (starts.size == before) break
        }
        return starts
    }

    // Older maps may only specify PEN. Probe a small band of vertical faces above floor level.
    private fun legacyInterior(): CuboidBounds {
        val x = floor(pen.x).toInt()
        val y = floor(pen.y).toInt()
        val z = floor(pen.z).toInt()
        val radius = config.placementRadius.coerceAtMost(7)
        return CuboidBounds(x - radius, y + 1, z - radius, x + radius, y + minOf(4, config.verticalSearch), z + radius)
    }

    private enum class Fuel { ENTRANCE, HAY, BARRELS, WALL, TIMBER }
    private data class Surface(val point: FarmPointPosition, val fuel: Fuel)

    companion object {
        // The persisted aim point sits 18 cm off the surface, and identifies the face after a restart.
        private const val OFFSET = 0.32
        fun attachment(at: Location): BlockFace? = BlockFace.entries.firstOrNull { face ->
            face.isCartesian && face.modY == 0 &&
                abs(at.x - at.blockX - 0.5 - face.modX * OFFSET) < 0.001 &&
                abs(at.z - at.blockZ - 0.5 - face.modZ * OFFSET) < 0.001
        }
    }
}

private fun FarmPointPosition.neighbours(other: FarmPointPosition): Boolean =
    abs(y - other.y) <= 2.0 && abs(x - other.x) <= 1.0 && abs(z - other.z) <= 1.0

private fun FarmPointPosition.distanceSquared(other: FarmPointPosition): Double {
    val dx = x - other.x
    val dy = y - other.y
    val dz = z - other.z
    return dx * dx + dy * dy + dz * dz
}
