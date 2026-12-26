package ru.ruscrafting.farms.paper.farm.care

import org.bukkit.Location
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.domain.FarmCareTarget
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmFieldPoiVisibility
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort

/** One packet scene per field. Rebuild directly at the saved tension after reload. */
internal class FarmStormCovers(
    private val displays: PaperPacketDisplays,
    private val tasks: WorksiteTaskPort?,
    private val access: WorksiteAccessPort,
) {
    private class Field(val runtime: FarmRuntime, val viewers: PacketDisplayAudienceGroup) {
        val footprint = FarmStormFootprint.fit(runtime.state.careTargets, runtime.state.preparationPatch)
        val sequence = runtime.state.sequence
        val placement = runtime.state.placementSequence
        val parts = mutableMapOf<String, Pair<FarmStormCoverModel.Part, PacketBlockDisplay>>()
        var targets = emptyList<FarmCareTarget>()
        var finishing = false
        fun matches(current: FarmRuntime) = current === runtime && current.state.sequence == sequence &&
            current.state.placementSequence == placement
    }

    private val fields = mutableMapOf<String, Field>()

    fun reconcile(runtime: FarmRuntime) {
        val id = runtime.settings.id
        val state = runtime.state
        val existing = fields[id]
        if (existing != null && !existing.matches(runtime)) clear(id)
        if (state.phase == FarmPhase.HARVESTING && fields[id]?.finishing == true) return
        if (state.careType != FarmCareType.STORM_COVERS ||
            (state.phase != FarmPhase.CARE && state.phase != FarmPhase.HARVESTING)) {
            clear(id)
            return
        }
        val targets = state.careTargets
        val world = runtime.region.world
        if (targets.isEmpty() || targets.any { it.position.world != world.name }) return clear(id)
        val current = fields[id]
        if (current != null && current.targets == targets && current.parts.values.all { it.second.isValid }) return
        if (tasks == null) render(runtime, targets)
        else tasks.guarded("farm_storm_cover:$id") { render(runtime, targets) }
    }

    private fun render(runtime: FarmRuntime, targets: List<FarmCareTarget>) {
        val id = runtime.settings.id
        val field = fields.getOrPut(id) {
            Field(runtime, displays.createAudienceGroup { player ->
                runtime.region.contains(player.location) && !access.isAdminEditing(player) &&
                    access.hasAccess(player, runtime.settings.permission)
            })
        }
        val model = FarmStormCoverModel(targets, field.footprint)
        val at = Location(runtime.region.world, model.x, model.y, model.z)
        val parts = model.parts().associateBy { it.key }
        try {
            field.parts.entries.removeIf { (key, previous) ->
                if (previous.second.isValid && previous.first.material == parts[key]?.material) return@removeIf false
                previous.second.remove()
                true
            }
            for ((key, part) in parts) {
                val previous = field.parts[key]
                if (previous?.first == part) continue
                val display = previous?.second ?: displays.spawnBlock(at, part.material.createBlockData())
                field.parts[key] = part to display
                if (previous == null) {
                    display.audienceGroup = field.viewers
                    display.viewRange = FarmFieldPoiVisibility.fullField(runtime.settings.displayViewRange)
                } else {
                    display.interpolationDelay = 0
                    display.interpolationDuration = 7
                }
                display.transformation = part.transform
                display.isGlowing = part.glowing
                if (part.glowing) display.glowColorOverride = FarmCarePresentation.AMBER_COLOR
            }
            field.targets = targets
        } catch (failure: Exception) {
            clear(id)
            throw failure
        }
    }

    /** The last click is credited immediately. Only the finished canvas remains for six seconds. */
    fun end(runtime: FarmRuntime) {
        val id = runtime.settings.id
        val field = fields[id] ?: return
        if (field.matches(runtime) && runtime.state.phase == FarmPhase.HARVESTING &&
            runtime.state.careType == FarmCareType.STORM_COVERS && field.targets.all { it.complete }) {
            if (field.finishing) return
            field.finishing = true
            if (tasks?.runLater(120L) { if (fields[id] === field) clear(id) } == true) return
        }
        clear(id)
    }

    private fun clear(id: String) {
        val field = fields.remove(id) ?: return
        field.parts.values.forEach { it.second.remove() }
        field.viewers.close()
    }

    fun clearAll() = fields.keys.toList().forEach(::clear)
}
