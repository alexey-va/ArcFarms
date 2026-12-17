package ru.ruscrafting.farms.paper.farm.presentation

import net.kyori.adventure.text.Component
import org.bukkit.entity.Player
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.config.SCREEN_TITLE_SUBTITLES
import ru.ruscrafting.farms.domain.FarmEventTypeRegistry
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmProcessingStage
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.seederStage
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.care.FarmCareController
import ru.ruscrafting.farms.paper.farm.care.FarmSeederRole
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import java.util.UUID

/** An announcement covers one visit to one objective, including its progress and stage changes. */
internal class FarmActivityTitles(
    private val locale: ArcFarmsLocale,
    private val audience: WorksiteAudiencePort,
    private val debug: ArcFarmsDebug,
    private val special: FarmSpecialIncidentController,
    private val care: FarmCareController,
) {
    private data class SeederHint(val role: FarmSeederRole, val subtitle: Component)
    private data class Visit(
        val zone: String, val shift: Long, val placement: Long, var lastSeen: Long, var seederHint: SeederHint?,
    )
    private val visits = mutableMapOf<UUID, Visit>()

    fun announced(player: Player, runtime: FarmRuntime, now: Long) = remember(player, runtime, now, null)

    private fun remember(player: Player, runtime: FarmRuntime, now: Long, hint: SeederHint?) {
        visits[player.uniqueId] = Visit(runtime.settings.id, runtime.state.sequence, runtime.state.placementSequence, now, hint)
    }

    fun reconcileSeederHint(player: Player, role: FarmSeederRole) {
        val visit = visits[player.uniqueId] ?: return
        val hint = visit.seederHint ?: return
        if (hint.role == role) return
        visit.seederHint = null
        if (audience.isScreenTitleActive(player, hint.subtitle)) audience.clearScreenTitle(player)
    }

    fun expireAbsent(now: Long, graceMillis: Long) {
        visits.values.removeIf { now - it.lastSeen >= graceMillis }
    }

    fun disconnect(player: Player) {
        visits.remove(player.uniqueId)
        audience.forgetScreenTitle(player)
    }

    fun enter(player: Player, runtime: FarmRuntime, now: Long) {
        val state = runtime.state
        val visit = visits[player.uniqueId]
        if (visit != null && visit.zone == runtime.settings.id && visit.shift == state.sequence &&
            visit.placement == state.placementSequence) {
            visit.lastSeen = now
            return
        }
        // Retry on the next HUD update, re-reading the current stage instead of queuing stale text.
        if (audience.isScreenTitleActive(player)) return
        if (state.phase == FarmPhase.CARE) {
            showCare(player, runtime, now)
            return
        }
        val type = state.activeIncident() ?: return
        val event = FarmEventTypeRegistry.definition(type)
        val incident = state.specialIncident
        val values = mapOf("total" to locale.text(state.incidentRequired))
        when (type) {
            FarmIncidentType.GIANT_CROP -> {
                val crop = incident?.crop ?: return
                show(player, event.titlePath, event.subtitlePath, values + ("crop" to locale.renderPath("crop.${crop.lowercase()}", player)))
            }
            FarmIncidentType.PROCESSING -> {
                val title = processingTitle(state.processing?.stage ?: return)
                show(player, title.path, SCREEN_TITLE_SUBTITLES.getValue(title).path, values)
            }
            FarmIncidentType.MARKET -> {
                if (incident?.crop == null) return
                if (incident.marketAccepted) {
                    show(player, "incident.market.name", "farm.entry-market-active", special.marketValues(runtime, incident, player))
                } else show(player, event.titlePath, event.subtitlePath, values)
            }
            FarmIncidentType.FOOD_DELIVERY -> show(player, event.titlePath, MessageKey.FARM_ENTRY_ROUTE.path, values)
            FarmIncidentType.HELL_GREENHOUSE -> {
                val room = state.hellGreenhouse ?: return
                if (room.entrance == null || player.location.let { room.containsRoom(it.world.name, it.x, it.y, it.z) }) return
                show(player, event.titlePath, MessageKey.FARM_ENTRY_HELL_GREENHOUSE.path, values)
            }
            FarmIncidentType.PESTS -> {
                val cleared = state.pestNestsInitialized && state.pestNests.isEmpty()
                show(player, event.titlePath, if (cleared) MessageKey.FARM_ENTRY_PESTS.path else event.subtitlePath, values)
            }
            else -> show(player, event.titlePath, event.subtitlePath, values)
        }
        announced(player, runtime, now)
    }

    fun showCare(player: Player, runtime: FarmRuntime, now: Long, plantingStarted: Boolean = false) {
        val state = runtime.state
        val type = state.careType ?: return
        val stage = state.seederStage()
        if (stage != null) {
            val role = care.seederRole(runtime, player)
            if (role == FarmSeederRole.WAITING) return
            val title = if (plantingStarted) MessageKey.FARM_CARE_SEEDER_PLANTING_STARTED.path
                else "care.seeder.stage.${stage.name.lowercase()}"
            val subtitle = show(player, title, FarmSeederInstruction.path(stage, role), emptyMap())
            remember(player, runtime, now, SeederHint(role, subtitle))
        } else {
            val root = "care.${type.name.lowercase()}"
            show(player, "$root.name", "$root.instruction", mapOf("total" to locale.text(state.careRequired())))
            announced(player, runtime, now)
        }
    }

    private fun show(player: Player, titlePath: String, subtitlePath: String, values: Map<String, Component>): Component {
        val title = locale.renderPath(titlePath, player, values)
        val subtitle = locale.renderPath(subtitlePath, player, values)
        audience.showScreenTitle(player, title, subtitle)
        debug.message("title", "local", titlePath, player, title)
        debug.message("subtitle", "local", subtitlePath, player, subtitle)
        return subtitle
    }
}

internal fun FarmShiftState.activeIncident(): FarmIncidentType? = when (phase) {
    FarmPhase.INCIDENT -> incidentType
    FarmPhase.HARVESTING -> if (tornado != null) FarmIncidentType.TORNADO else null
    else -> null
}

internal fun processingTitle(stage: FarmProcessingStage): MessageKey = when (stage) {
    FarmProcessingStage.LOADING -> MessageKey.FARM_PROCESSING_LOADING_TITLE
    FarmProcessingStage.OPERATING -> MessageKey.FARM_PROCESSING_OPERATING_TITLE
    FarmProcessingStage.PACKING -> MessageKey.FARM_PROCESSING_PACKING_TITLE
}
