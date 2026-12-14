package ru.ruscrafting.farms.paper.mine.index

import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace

internal enum class MineAnchorRole {
    MINEABLE, PROSPECT, SUPPORT, RAIL, VENT, PUMP, LAMP, CRYSTAL, NEST, POWER, MINER,
}

/** Only reads loaded neighbours, including the second block above a walking surface. */
internal object MineAnchorClassifier {
    private val otherFaces = listOf(BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST)

    fun hasUnloadedHorizontalNeighbor(block: Block): Boolean {
        val world = block.world
        val chunkX = block.x shr 4
        val chunkZ = block.z shr 4
        return (block.x and 15 == 0 && !world.isChunkLoaded(chunkX - 1, chunkZ)) ||
            (block.x and 15 == 15 && !world.isChunkLoaded(chunkX + 1, chunkZ)) ||
            (block.z and 15 == 0 && !world.isChunkLoaded(chunkX, chunkZ - 1)) ||
            (block.z and 15 == 15 && !world.isChunkLoaded(chunkX, chunkZ + 1))
    }

    private fun nonSolid(block: Block, face: BlockFace, distance: Int = 1): Boolean {
        val x = block.x + face.modX * distance
        val y = block.y + face.modY * distance
        val z = block.z + face.modZ * distance
        val world = block.world
        if (y !in world.minHeight until world.maxHeight || !world.isChunkLoaded(x shr 4, z shr 4)) return false
        return !world.getBlockAt(x, y, z).type.isSolid
    }

    private fun walkableFloor(block: Block, clearAbove: Boolean): Boolean =
        clearAbove && nonSolid(block, BlockFace.UP, 2)

    /** Incident checks only need the indexed role. Keep rechecking the live blocks each time. */
    fun matchesLiveRole(block: Block, role: MineAnchorRole, railMaterials: Set<Material>): Boolean {
        if (role != MineAnchorRole.NEST && role != MineAnchorRole.MINER && role != MineAnchorRole.RAIL) {
            return role in classify(block, emptySet(), railMaterials)
        }
        val material = block.type
        if (material.isAir || !material.isSolid) return false
        if (role == MineAnchorRole.RAIL && railMaterials.isNotEmpty() && material !in railMaterials) return false
        return walkableFloor(block, nonSolid(block, BlockFace.UP))
    }

    fun classify(
        block: Block,
        mineable: Set<Material>,
        railMaterials: Set<Material> = emptySet(),
    ): Set<MineAnchorRole> = buildSet {
        val material = block.type
        if (material.isAir) return@buildSet
        val solid = material.isSolid
        val clearAbove = solid && nonSolid(block, BlockFace.UP)
        val exposed = clearAbove || (solid && otherFaces.any { nonSolid(block, it) })
        if (material in mineable) {
            add(MineAnchorRole.MINEABLE)
            if (exposed) add(MineAnchorRole.PROSPECT)
        }
        if (exposed) {
            add(MineAnchorRole.SUPPORT)
            add(MineAnchorRole.LAMP)
            add(MineAnchorRole.POWER)
        }
        if (walkableFloor(block, clearAbove)) {
            if (railMaterials.isEmpty() || material in railMaterials) add(MineAnchorRole.RAIL)
            add(MineAnchorRole.NEST)
            add(MineAnchorRole.MINER)
        }
        if (material.name.endsWith("_GRATE") || material == Material.IRON_BARS) add(MineAnchorRole.VENT)
        if (material == Material.WATER || material == Material.WATER_CAULDRON) add(MineAnchorRole.PUMP)
        if (material == Material.AMETHYST_BLOCK || material.name.endsWith("AMETHYST_BUD") ||
            material.name.endsWith("AMETHYST_CLUSTER")) add(MineAnchorRole.CRYSTAL)
    }
}
