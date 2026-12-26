package ru.ruscrafting.farms.paper.farm.presentation

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.data.Ageable
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.paper.FarmHarvestCropIndex
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.MaterialRules

internal data class FarmHarvestGuidanceTarget(
    val crop: Material,
    val position: FarmPlotPosition,
    val color: Color,
) {
    fun location(runtime: FarmRuntime) = Location(
        runtime.region.world, position.x + .5, position.y + (if (MaterialRules.isFixedBlockCrop(crop)) .5 else 1.5),
        position.z + .5,
    )
}

/** A bounded pass over the durable crop indexes serves both the map and every viewer's compass. */
internal class FarmHarvestGuidance(private val index: FarmHarvestCropIndex) {
    val market = FarmMarketGuidance(index)
    private class Search {
        var beds: Set<FarmPlotPosition>? = null
        var fixed: Set<FarmPlotPosition>? = null
        var bedCursor: Iterator<FarmPlotPosition>? = null
        var fixedCursor: Iterator<FarmPlotPosition>? = null
        var known = emptyList<FarmHarvestGuidanceTarget>()
        val selected = linkedSetOf<FarmPlotPosition>()
        var tick = Long.MIN_VALUE
        var sample = emptyList<FarmHarvestGuidanceTarget>()
        var progress = emptyMap<String, Int>()
        var orderId: String? = null
    }
    private val searches = mutableMapOf<String, Search>()

    fun clear() {
        market.clear()
        searches.clear()
    }

    fun clearInactive(runtime: FarmRuntime) {
        market.clearInactive(runtime)
        if (runtime.state.phase != FarmPhase.HARVESTING) searches.remove(runtime.settings.id)
    }

    fun targets(runtime: FarmRuntime, origin: Location): List<FarmHarvestGuidanceTarget> =
        sample(runtime).groupBy { it.crop }.entries.sortedBy { it.key.name }.map { (_, candidates) ->
            candidates.minWith(compareBy<FarmHarvestGuidanceTarget> { origin.distanceSquared(it.location(runtime)) }
                .thenBy { it.position.y }.thenBy { it.position.x }.thenBy { it.position.z })
        }

    /** Recheck a player's nearest target on the next pass, even when the cursor has moved fields. */
    fun remember(runtime: FarmRuntime, at: Location) {
        val search = searches[runtime.settings.id] ?: return
        val block = FarmPlotPosition(at.world.name, at.blockX, at.blockY, at.blockZ)
        val position = if (search.fixed?.contains(block) == true) block else block.copy(y = block.y - 1)
        if (position in search.selected) return
        if (search.selected.size >= 128) search.selected.remove(search.selected.first())
        search.selected += position
    }

    fun sample(runtime: FarmRuntime): List<FarmHarvestGuidanceTarget> {
        val state = runtime.state
        if (state.phase != FarmPhase.HARVESTING) return emptyList()
        val order = state.orderId?.let(runtime.orders::get) ?: return emptyList()
        val id = runtime.settings.id
        val world = runtime.region.world
        val search = searches.getOrPut(id) { Search() }
        val beds = index.beds(id)
        val fixed = index.fixedCrops(id)
        val now = world.gameTime
        if (search.tick == now && search.orderId == order.id && search.progress == state.progress &&
            search.beds === beds && search.fixed === fixed) return search.sample

        val required = order.required.filter { (crop, quota) -> (state.progress[crop] ?: 0) < quota }
            .keys.mapTo(mutableSetOf(), MaterialRules::material)
        if (required.isEmpty()) return emptyList()
        if (search.beds !== beds || search.bedCursor?.hasNext() != true) search.bedCursor = beds.iterator()
        if (search.fixed !== fixed || search.fixedCursor?.hasNext() != true) search.fixedCursor = fixed.iterator()
        search.beds = beds
        search.fixed = fixed
        val candidates = linkedSetOf<FarmPlotPosition>()
        for (old in search.known) {
            if (old.position in beds || old.position in fixed) candidates += old.position
        }
        for (pos in search.selected) if (pos in beds || pos in fixed) candidates += pos
        fun scan(cursor: Iterator<FarmPlotPosition>) {
            repeat(256) {
                if (!cursor.hasNext()) return
                candidates += cursor.next()
            }
        }
        scan(requireNotNull(search.bedCursor))
        scan(requireNotNull(search.fixedCursor))
        val visible = mutableListOf<FarmHarvestGuidanceTarget>()
        for (pos in candidates) {
            if (pos.world != world.name || !world.isChunkLoaded(pos.x shr 4, pos.z shr 4)) continue
            val fixedCrop = pos in fixed
            val block = world.getBlockAt(pos.x, pos.y + if (fixedCrop) 0 else 1, pos.z)
            val crop = block.type
            if (crop !in required || MaterialRules.isFixedBlockCrop(crop) != fixedCrop) continue
            if (!fixedCrop) {
                val age = block.blockData as? Ageable ?: continue
                if (age.age != age.maximumAge) continue
            }
            if (runtime.region.contains(block.location)) visible += FarmHarvestGuidanceTarget(crop, pos, color(crop))
        }
        // Keep a representative selection from each field, even when the rotating cursor is far away.
        search.known = visible.distinctBy { Triple(it.crop, it.position.x shr 3, it.position.z shr 3) }.take(128)
        search.tick = now
        search.orderId = order.id
        search.progress = state.progress
        search.sample = visible
        return visible
    }

    private fun color(crop: Material): Color = when (crop) {
        Material.WHEAT -> Color.fromRGB(255, 213, 79)
        Material.CARROTS -> Color.fromRGB(255, 143, 48)
        Material.POTATOES -> Color.fromRGB(183, 139, 91)
        Material.BEETROOTS -> Color.fromRGB(220, 67, 89)
        Material.SWEET_BERRY_BUSH -> Color.fromRGB(210, 70, 170)
        Material.MELON -> Color.fromRGB(103, 194, 92)
        Material.PUMPKIN -> Color.fromRGB(245, 116, 32)
        else -> error("Unsupported indexed farm crop: $crop")
    }
}
