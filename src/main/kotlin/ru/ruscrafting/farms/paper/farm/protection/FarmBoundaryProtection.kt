package ru.ruscrafting.farms.paper.farm.protection

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.BlockState
import org.bukkit.block.data.Directional
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockDispenseEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockFadeEvent
import org.bukkit.event.block.BlockFertilizeEvent
import org.bukkit.event.block.BlockFormEvent
import org.bukkit.event.block.BlockMultiPlaceEvent
import org.bukkit.event.block.BlockPistonExtendEvent
import org.bukkit.event.block.BlockPistonRetractEvent
import org.bukkit.event.block.BlockSpreadEvent
import org.bukkit.event.block.LeavesDecayEvent
import org.bukkit.event.block.SpongeAbsorbEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketFillEvent
import org.bukkit.event.world.PortalCreateEvent
import org.bukkit.event.world.StructureGrowEvent
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.farm.admin.FarmWorldAdminService

/** Guards external terrain changes. Worksite actions and their managed water stay with their owners. */
internal class FarmBoundaryProtection(
    private val runtimes: () -> Collection<FarmRuntime>,
    private val worldAdmin: FarmWorldAdminService,
) : Listener {
    private fun protects(location: Location) = runtimes().any { it.protectsFarmTerrain(location) }

    private fun protects(block: Block) = protects(block.location)

    // Check the destination without mutating the source location or fetching a neighbouring chunk.
    private fun protects(block: Block, face: BlockFace) = protects(
        Location(block.world, (block.x + face.modX).toDouble(), (block.y + face.modY).toDouble(), (block.z + face.modZ).toDouble()),
    )

    private fun intersects(changes: List<BlockState>) = changes.any { protects(it.location) }

    private fun editing(player: Player?) = player != null && worldAdmin.isEditing(player)

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onBlockExplosion(event: BlockExplodeEvent) {
        event.blockList().removeIf(::protects)
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onEntityExplosion(event: EntityExplodeEvent) {
        event.blockList().removeIf(::protects)
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onExtend(event: BlockPistonExtendEvent) {
        if (protects(event.block) || protects(event.block, event.direction) || movesProtected(event.blocks, event.direction)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onRetract(event: BlockPistonRetractEvent) {
        // Paper can report facing on an empty retract and movement on a sticky pull.
        val head = (event.block.blockData as? Directional)?.facing
            ?: if (event.blocks.isEmpty()) event.direction else event.direction.oppositeFace
        if (protects(event.block) || protects(event.block, head) || movesProtected(event.blocks, head.oppositeFace)) {
            event.isCancelled = true
        }
    }

    private fun movesProtected(blocks: List<Block>, movement: BlockFace) =
        blocks.any { protects(it) || protects(it, movement) }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDispense(event: BlockDispenseEvent) {
        val face = (event.block.blockData as? Directional)?.facing
        if (protects(event.block) || (face != null && protects(event.block, face))) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onBucketEmpty(event: PlayerBucketEmptyEvent) {
        if (protects(event.block) && !editing(event.player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onBucketFill(event: PlayerBucketFillEvent) {
        if (protects(event.block) && !editing(event.player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onMultiPlace(event: BlockMultiPlaceEvent) {
        if (intersects(event.replacedBlockStates) && !editing(event.player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onFertilize(event: BlockFertilizeEvent) {
        if ((protects(event.block) || intersects(event.blocks)) && !editing(event.player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onStructureGrow(event: StructureGrowEvent) {
        if ((protects(event.location) || intersects(event.blocks)) && !editing(event.player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onPortalCreate(event: PortalCreateEvent) {
        if (intersects(event.blocks) && !editing(event.entity as? Player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onAbsorb(event: SpongeAbsorbEvent) {
        if (protects(event.block) || intersects(event.blocks)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onForm(event: BlockFormEvent) {
        if (protects(event.block)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onLeavesDecay(event: LeavesDecayEvent) {
        if (protects(event.block)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onSpread(event: BlockSpreadEvent) {
        val result = event.newState.type
        if (result == Material.FIRE || result == Material.SOUL_FIRE || MaterialRules.isPlantableCrop(result)) return
        if (protects(event.block)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onFade(event: BlockFadeEvent) {
        when (event.block.type) {
            Material.ICE, Material.SNOW, Material.SNOW_BLOCK, Material.GRASS_BLOCK, Material.MYCELIUM, Material.DIRT_PATH ->
                if (protects(event.block)) event.isCancelled = true
            else -> Unit
        }
    }
}
