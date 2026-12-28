package ru.ruscrafting.farms.paper.mine.incident

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.BlockFace
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.index.MineAnchorRole
import ru.ruscrafting.farms.paper.mine.index.MineBlockIndex
import kotlin.math.abs

internal val MineRuntime.incidentHeights: IntRange?
    get() = shiftFloor?.let { it.minY..it.maxY }

internal fun MineRuntime.isLocalIncidentPosition(position: WorksitePosition): Boolean =
    position.world == region.world.name && onShiftFloor(position.y)

internal fun MineRuntime.isLocalIncidentTarget(type: MineIncidentType, position: WorksitePosition): Boolean =
    isLocalIncidentPosition(position) && when (type) {
        MineIncidentType.GAS_LEAK, MineIncidentType.LOST_MINER ->
            onShiftFloor(position.y + 1)
        else -> true
    }

/** Keeps generated incident scenes on the mine's structural stone and ores, never on authored decor. */
internal fun MineRuntime.isIncidentSurface(position: WorksitePosition): Boolean =
    position.blockType() in caveCeilingMaterials

internal fun WorksitePosition.blockType(): Material? = Bukkit.getWorld(world)
    ?.takeIf { it.isChunkLoaded(x shr 4, z shr 4) }
    ?.getBlockAt(x, y, z)
    ?.type

internal fun MineRuntime.canFloodFrom(anchor: WorksitePosition, index: MineBlockIndex): Boolean {
    if (!isLocalIncidentPosition(anchor) || !index.isLiveTarget(settings.id, anchor, MineAnchorRole.NEST, railMaterials) ||
        !isIncidentSurface(anchor)) return false
    val cells = floodFootprint(anchor)
    return cells.size >= 20 && cells.all { index.allowsEvent(it) && it.blockType() == Material.AIR }
}

private val FLOOD_DIRECTIONS = arrayOf(BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST)
private const val FLOOD_RADIUS = 5
private const val FLOOD_WIDTH = FLOOD_RADIUS * 2 + 1

/** A bounded lake that starts at an exposed wall breach and follows the actual walkable stone floor. */
internal fun MineRuntime.floodFootprint(anchor: WorksitePosition, limit: Int = 30): List<WorksitePosition> {
    require(limit in 1..64) { "Flood footprint limit is invalid" }
    if (!isLocalIncidentPosition(anchor)) return emptyList()
    val world = region.world
    if (!world.isChunkLoaded(anchor.x shr 4, anchor.z shr 4)) return emptyList()
    // Prefer a wall opening. Old floor indexes use the air block above the anchor.
    var originX = anchor.x
    var originY = anchor.y + 1
    var originZ = anchor.z
    for (face in FLOOD_DIRECTIONS) {
        val x = anchor.x + face.modX
        val z = anchor.z + face.modZ
        if (anchor.y <= world.minHeight || !world.isChunkLoaded(x shr 4, z shr 4)) continue
        val type = world.getBlockAt(x, anchor.y, z).type
        if ((type == Material.AIR || type == Material.WATER) && world.getBlockAt(x, anchor.y - 1, z).type.isSolid) {
            originX = x
            originY = anchor.y
            originZ = z
            break
        }
    }

    if (!onShiftFloor(originY) || originY !in (world.minHeight + 1) until world.maxHeight) return emptyList()

    // Queue relative cells once. Every reachable cell is within this fixed grid.
    val queue = IntArray(FLOOD_WIDTH * FLOOD_WIDTH)
    val visited = BooleanArray(queue.size)
    var head = 0
    var tail = 0
    fun enqueue(dx: Int, dz: Int) {
        if (abs(dx) + abs(dz) > FLOOD_RADIUS) return
        val cell = (dx + FLOOD_RADIUS) * FLOOD_WIDTH + dz + FLOOD_RADIUS
        if (visited[cell]) return
        visited[cell] = true
        queue[tail++] = cell
    }

    enqueue(0, 0)
    val result = ArrayList<WorksitePosition>(limit)
    val location = Location(world, 0.0, 0.0, 0.0)
    val offset = ((state.sequence xor anchor.x.toLong() xor anchor.z.toLong()) and 3L).toInt()
    while (head < tail && result.size < limit) {
        val cell = queue[head++]
        val dx = cell / FLOOD_WIDTH - FLOOD_RADIUS
        val dz = cell % FLOOD_WIDTH - FLOOD_RADIUS
        val x = originX + dx
        val z = originZ + dz
        if (!world.isChunkLoaded(x shr 4, z shr 4)) continue
        val water = world.getBlockAt(x, originY, z)
        val type = water.type
        if (type != Material.AIR && type != Material.WATER) continue
        water.getLocation(location)
        if (!region.contains(location) || !world.getBlockAt(x, originY - 1, z).type.isSolid) continue
        result += WorksitePosition(anchor.world, x, originY, z)
        for (index in FLOOD_DIRECTIONS.indices) {
            val face = FLOOD_DIRECTIONS[(index + offset) and 3]
            enqueue(dx + face.modX, dz + face.modZ)
        }
    }
    return result
}
