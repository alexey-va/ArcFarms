package ru.ruscrafting.farms.paper.farm.care

import org.bukkit.block.Block
import org.bukkit.entity.Player
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmMachinePlanner
import ru.ruscrafting.farms.domain.FarmMachinePosition
import ru.ruscrafting.farms.domain.FarmSeederStage
import ru.ruscrafting.farms.domain.FarmShiftEngine
import ru.ruscrafting.farms.domain.seederStage
import ru.ruscrafting.farms.paper.FarmMachineBlockProcessor
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.FarmSeederRig
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.presentation.FarmSeederInstruction
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort

/** A helper's optional suggestion never enters the field mutation or contribution path. */
internal class FarmSeederWork(
    private val machine: FarmMachineBlockProcessor,
    private val presentation: FarmCarePresentation,
    private val locale: ArcFarmsLocale,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val transitions: FarmTransitionSink,
) {
    fun eligible(runtime: FarmRuntime, player: Player) = player.isOnline && !access.isAdminEditing(player) &&
        access.hasAccess(player, runtime.settings.permission) && runtime.region.contains(player.location)

    fun mark(runtime: FarmRuntime, rig: FarmSeederRig, player: Player, clicked: Block?, now: Long): Boolean {
        if (rig.role(player) != FarmSeederRole.HELP || !eligible(runtime, player) ||
            (clicked != null && !runtime.region.contains(clicked.location))) return false
        val actor = rig.driver?.takeIf { eligible(runtime, it) } ?: return true
        if (!access.allowInteraction("farm-seeder-mark:${runtime.settings.id}:${runtime.state.sequence}", 1_500L)) return true
        if (rig.guidance.suggest(runtime, actor.uniqueId, player, clicked, now)) {
            audience.sendActionBar(actor, MessageKey.FARM_CARE_SEEDER_MARKED)
            audience.sendActionBar(player, MessageKey.FARM_CARE_SEEDER_MARKED)
        }
        return true
    }

    fun pass(runtime: FarmRuntime, rig: FarmSeederRig, actor: Player, sections: List<FarmMachinePosition>, now: Long) {
        val stage = runtime.state.seederStage() ?: return
        val participants = rig.riders().filter { eligible(runtime, it) }
        if (actor !in participants || actor != rig.driver) return
        val candidates = FarmSeederGuidance.remaining(runtime.state, stage)
        val zone = runtime.settings
        val reachable = if (sections.isEmpty()) emptySet()
            else FarmMachinePlanner.plotsInWorkingRadius(candidates, sections, zone.seederWorkingRadius)
        val processed = if (reachable.isEmpty()) emptySet() else when (stage) {
            FarmSeederStage.TILLING -> machine.till(zone.id, reachable, zone.seederBlocksPerUpdate)
            FarmSeederStage.PLANTING -> machine.restoreRecordedCrops(zone.id, reachable, zone.seederBlocksPerUpdate,
                runtime.state.preparationCrop?.let(MaterialRules::material))
        }.processed
        val result = if (processed.isEmpty()) null else
            FarmShiftEngine.workSeeder(runtime.state, processed, participants.mapTo(linkedSetOf(), Player::getUniqueId))
        val gain = result?.contribution ?: 0
        if (result != null && result.accepted && gain > 0) transitions.apply(runtime, result, actor)
        // Reconcile after credit so a finished row never survives as the next route.
        if (runtime.state.seederStage() != stage) rig.guidance.reset()
        else if (rig.guidance.sample(runtime, actor.uniqueId, rig.horse.location, now, gain, candidates, processed)) {
            audience.sendActionBar(actor, MessageKey.FARM_CARE_SEEDER_BLOCKED)
        }
        if (result == null || !result.accepted || gain <= 0) return
        // The last physical batch can be larger than the outstanding quota. Never count automatic repairs.
        presentation.machineSwath(runtime, processed.take(gain), stage)
        val values = mapOf("count" to locale.text(gain))
        participants.forEach { audience.sendActionBar(it, FarmSeederInstruction.gain(gain, locale.localeTag(it)), values) }
    }
}
