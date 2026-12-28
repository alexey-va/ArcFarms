package ru.ruscrafting.farms.paper.mine.incident

import org.bukkit.Location
import org.bukkit.entity.Player
import ru.ruscrafting.farms.domain.EngineResult
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MineShiftEngine
import ru.ruscrafting.farms.domain.MineShiftEvent
import ru.ruscrafting.farms.domain.MineShiftState
import ru.ruscrafting.farms.domain.MineWorkingState
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.mine.lift.MineLiftAccess
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetCandidate
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetPool
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.domain.worksite.WorksiteObjectiveKey
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.MineTransitionCoordinator

/** Shared incident state transitions. Individual incidents still own all world semantics. */
internal class MineIncidentCoordinator(
    private val transitions: MineTransitionCoordinator,
    private val state: WorksiteStatePort,
    private val lift: MineLiftAccess? = null,
) {
    fun hasExcludedTargets(runtime: MineRuntime, footprint: List<WorksitePosition> = emptyList()): Boolean {
        val incident = runtime.state.incident ?: return false
        val local = incident.scenarioPlacement == null && isProcedural(incident.type, incident.working)
        return runtime.state.objective?.targets.orEmpty().any { !allowed(runtime, incident.type, local, it.position, it.role) } ||
            incident.crystal?.cuts.orEmpty().any { !allowed(runtime, incident.type, local, it.position) } ||
            footprint.any { !allowed(runtime, incident.type, local, it) }
    }

    private fun allowed(
        runtime: MineRuntime, type: MineIncidentType, local: Boolean, position: WorksitePosition, role: ObjectiveTargetRole? = null,
    ): Boolean {
        if (local && (!runtime.isLocalIncidentTarget(type, position) ||
                type == MineIncidentType.CREATURE_NEST && role?.value == "creature_nest" && !runtime.onShiftFloor(position.y + 1))) return false
        return position.world != runtime.region.world.name ||
            lift?.excludesEvent(Location(runtime.region.world, position.x + .5, position.y + 1.0, position.z + .5)) != true
    }

    private fun isProcedural(type: MineIncidentType, working: MineWorkingState?): Boolean =
        type in LOCAL_INCIDENTS || type == MineIncidentType.TRACK_DAMAGE && working == null

    fun start(
        runtime: MineRuntime,
        type: MineIncidentType,
        required: Int,
        now: Long,
        candidates: List<ObjectiveTargetCandidate> = emptyList(),
        working: MineWorkingState? = null,
    ): Boolean {
        val local = isProcedural(type, working)
        if (candidates.any { !allowed(runtime, type, local, it.position, it.role) }) return false
        val initial = MineShiftEngine.startIncident(runtime.state, type, required, now)
        val started = if (working == null) initial else initial.copy(state = initial.state.copy(
            incident = initial.state.incident?.copy(working = working),
        ))
        if (!started.accepted) return false
        val state = if (candidates.isEmpty()) started.state else started.state.copy(
            objective = ObjectiveTargetPool.plan(
                WorksiteObjectiveKey(runtime.settings.id, "incident_${type.name.lowercase()}", started.state.sequence),
                required,
                candidates,
            ),
        )
        transitions.apply(runtime, started.copy(state = state), null)
        return true
    }

    fun completeTarget(runtime: MineRuntime, targetId: String, player: Player): EngineResult<MineShiftState, MineShiftEvent> {
        val objective = runtime.state.objective ?: return EngineResult(runtime.state, false)
        val incident = runtime.state.incident ?: return EngineResult(runtime.state, false)
        val target = objective.target(targetId) ?: return EngineResult(runtime.state, false)
        val local = incident.scenarioPlacement == null && isProcedural(incident.type, incident.working)
        if (!allowed(runtime, incident.type, local, target.position, target.role)) return EngineResult(runtime.state, false)
        val completed = ObjectiveTargetPool.complete(objective, targetId, player.uniqueId)
        if (!completed.accepted) return EngineResult(runtime.state, false)
        return work(runtime, player, state = runtime.state.copy(objective = completed.state))
    }

    fun work(
        runtime: MineRuntime,
        player: Player,
        amount: Int = 1,
        state: MineShiftState = runtime.state,
    ): EngineResult<MineShiftState, MineShiftEvent> {
        val worked = MineShiftEngine.workIncident(state, player.uniqueId, amount)
        if (!worked.accepted) return worked
        val incident = worked.state.incident
        val result = if (incident != null && incident.progress >= incident.required) {
            endIncident(runtime, worked, player, aborted = false)
        } else worked
        if (incident == null || incident.progress < incident.required) transitions.apply(runtime, result, player)
        return result
    }

    /** A retired layout is not a completed job. Keep its scheduled slot pending for the new floor. */
    fun retireIncompatible(runtime: MineRuntime): Boolean {
        val previous = runtime.state
        if (runtime.shiftFloor == null || previous.incidentCursor >= previous.incidentSchedule.size) return abort(runtime)
        val ended = MineShiftEngine.abortIncident(previous)
        if (!ended.accepted) return false
        transitions.apply(runtime, ended.copy(state = ended.state.copy(incidentCursor = previous.incidentCursor)), null)
        return true
    }

    fun abort(runtime: MineRuntime): Boolean {
        val current = EngineResult<MineShiftState, MineShiftEvent>(runtime.state, accepted = true)
        val result = endIncident(runtime, current, null, aborted = true)
        return result.accepted
    }

    private fun endIncident(
        runtime: MineRuntime,
        source: EngineResult<MineShiftState, MineShiftEvent>,
        actor: Player?,
        aborted: Boolean,
    ): EngineResult<MineShiftState, MineShiftEvent> {
        val ended = if (aborted) MineShiftEngine.abortIncident(source.state) else MineShiftEngine.resolveIncident(source.state)
        if (!ended.accepted) return ended
        val result = ended.copy(
            contribution = source.contribution,
            events = source.events + ended.events,
        )
        transitions.apply(runtime, result, actor)
        return result
    }

    fun invalidate(runtime: MineRuntime, targetId: String, isLive: (WorksitePosition) -> Boolean): Boolean {
        val objective = runtime.state.objective ?: return false
        val incident = runtime.state.incident ?: return false
        val local = incident.scenarioPlacement == null && isProcedural(incident.type, incident.working)
        val replacement = objective.reserve.firstOrNull { candidate ->
            allowed(runtime, incident.type, local, candidate.position, candidate.role) && candidate.id != targetId &&
                objective.targets.none { it.id == candidate.id || it.position == candidate.position } && isLive(candidate.position)
        } ?: return false
        val invalidated = ObjectiveTargetPool.invalidate(objective, targetId, replacement)
        if (!invalidated.accepted) return false
        runtime.state = runtime.state.copy(objective = invalidated.state)
        state.persistAsync()
        return true
    }

    private companion object {
        val LOCAL_INCIDENTS = setOf(
            MineIncidentType.CAVE_IN, MineIncidentType.GAS_LEAK, MineIncidentType.FLOODING,
            MineIncidentType.CRYSTAL_RESONANCE, MineIncidentType.CREATURE_NEST, MineIncidentType.LOST_MINER,
        )
    }
}
