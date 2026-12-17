package ru.ruscrafting.farms.paper.farm.presentation

import org.bukkit.Location
import org.bukkit.block.data.Ageable
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.paper.FarmHarvestCropIndex
import ru.ruscrafting.farms.paper.FarmRuntime

/** The market accepts every managed ripe bed, not just its initial sample of at most 128. */
internal class FarmMarketGuidance(private val index: FarmHarvestCropIndex) {
    private class Search(val sequence: Long, val placement: Long, val crop: String) {
        var beds: Set<FarmPlotPosition>? = null
        var patch: List<FarmPlotPosition>? = null
        var patchSet = emptySet<FarmPlotPosition>()
        val selected = linkedSetOf<FarmPlotPosition>()
        var cursor: Iterator<FarmPlotPosition>? = null
        val known = linkedSetOf<FarmPlotPosition>()
        var issuedAt = Long.MIN_VALUE
        var progress = -1
        var visible = emptyList<Location>()
    }

    private val searches = mutableMapOf<String, Search>()
    fun clear() = searches.clear()

    fun clearInactive(runtime: FarmRuntime) {
        val state = runtime.state
        if (state.phase != FarmPhase.INCIDENT || state.incidentType != FarmIncidentType.MARKET ||
            state.specialIncident?.marketAccepted != true) searches.remove(runtime.settings.id)
    }

    /** Keep the chosen beds while the scan rotates, until they are actually picked or unloaded. */
    fun remember(runtime: FarmRuntime, target: Location) {
        val search = searches[runtime.settings.id] ?: return
        if (search.selected.size < 128) {
            search.selected += FarmPlotPosition(target.world.name, target.blockX, target.blockY - 1, target.blockZ)
        }
    }

    fun targets(runtime: FarmRuntime): List<Location> {
        val state = runtime.state
        val event = state.specialIncident ?: return emptyList()
        val wanted = event.crop ?: return emptyList()
        if (state.phase != FarmPhase.INCIDENT || state.incidentType != FarmIncidentType.MARKET ||
            !event.marketAccepted || state.incidentProgress >= state.incidentRequired) return emptyList()
        val id = runtime.settings.id
        val search = searches[id]?.takeIf { it.sequence == state.sequence &&
            it.placement == state.placementSequence && it.crop == wanted }
            ?: Search(state.sequence, state.placementSequence, wanted).also { searches[id] = it }
        val world = runtime.region.world
        val now = world.gameTime
        if (search.issuedAt == now && search.progress == state.incidentProgress) return search.visible

        val beds = index.beds(id)
        val patch = state.preparationPatch
        if (search.patch !== patch) search.patchSet = patch.toHashSet()
        if (search.beds !== beds || search.patch !== patch || search.cursor?.hasNext() != true) {
            search.beds = beds
            search.patch = patch
            search.cursor = (beds.asSequence() + patch.asSequence()).iterator()
        }
        // Keep the loaded sample, then walk a bounded part of the immutable index on each HUD pulse.
        val sample = LinkedHashSet(search.selected)
        search.selected.clear()
        sample.addAll(search.known)
        sample.addAll(event.plots.take(128))
        val cursor = requireNotNull(search.cursor)
        repeat(256) { if (cursor.hasNext()) sample.add(cursor.next()) }
        val visible = mutableListOf<Location>()
        search.known.clear()
        for (pos in sample) {
            if (pos.world != world.name || (pos !in beds && pos !in search.patchSet) ||
                !world.isChunkLoaded(pos.x shr 4, pos.z shr 4)) continue
            val crop = world.getBlockAt(pos.x, pos.y + 1, pos.z)
            if (crop.type.name != wanted) continue
            val age = crop.blockData as? Ageable ?: continue
            if (age.age != age.maximumAge) continue
            val at = crop.location.toCenterLocation()
            if (!runtime.region.contains(at)) continue
            visible += at
            if (search.known.size < 128) search.known += pos
        }
        search.issuedAt = now
        search.progress = state.incidentProgress
        search.visible = visible
        return visible
    }
}
