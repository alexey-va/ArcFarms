package ru.ruscrafting.farms.paper.mine.incident

import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.MineRuntimeRegistry
import ru.ruscrafting.farms.paper.mine.incident.cavein.MineCaveInIncident
import ru.ruscrafting.farms.paper.mine.incident.creature.MineCreatureNestIncident
import ru.ruscrafting.farms.paper.mine.incident.crystal.MineCrystalResonanceIncident
import ru.ruscrafting.farms.paper.mine.incident.flood.MineFloodingIncident
import ru.ruscrafting.farms.paper.mine.incident.gas.MineGasLeakIncident
import ru.ruscrafting.farms.paper.mine.incident.power.MinePowerFailureIncident
import ru.ruscrafting.farms.paper.mine.incident.rescue.MineLostMinerIncident
import ru.ruscrafting.farms.paper.mine.incident.entity.MineObjectiveMarkerScene
import ru.ruscrafting.farms.paper.mine.incident.entity.MineIncidentEntityKind
import ru.ruscrafting.farms.paper.mine.incident.entity.isObjectiveMarkerHitbox
import ru.ruscrafting.farms.paper.mine.incident.track.MineTrackDamageIncident
import ru.ruscrafting.farms.paper.mine.recovery.MineIncidentBlockJournal
import ru.ruscrafting.farms.paper.worksite.ServiceItemIdentity
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerReleaseReason
import java.util.UUID

/** Owns incident routing, reconciliation, service-item release and cleanup for one mine module. */
internal class MineIncidentSet(
    private val registry: MineRuntimeRegistry,
    private val caveIn: MineCaveInIncident,
    private val trackDamage: MineTrackDamageIncident,
    private val gasLeak: MineGasLeakIncident,
    private val crystalResonance: MineCrystalResonanceIncident,
    private val flooding: MineFloodingIncident,
    private val powerFailure: MinePowerFailureIncident,
    private val creatureNest: MineCreatureNestIncident,
    private val lostMiner: MineLostMinerIncident,
    private val objectiveMarkers: MineObjectiveMarkerScene,
    private val coordinator: MineIncidentCoordinator,
    private val scheduler: MineIncidentScheduler,
    private val journal: MineIncidentBlockJournal,
    private val workings: ru.ruscrafting.farms.paper.mine.working.MineWorkingController,
    private val workshop: ru.ruscrafting.farms.paper.mine.workshop.MineOreWorkshopController,
    private val access: WorksiteAccessPort,
    private val expeditions: ru.ruscrafting.farms.paper.mine.expedition.MineExpeditionController? = null,
    private val candidateStock: MineIncidentCandidateStock? = null,
    private val floorActivities: ru.ruscrafting.farms.paper.mine.floorwork.MineFloorActivities? = null,
) {
    /** Farm-style admin switch: retire the current scene before forcing the requested incident. */
    fun forceAdmin(runtime: MineRuntime, type: ru.ruscrafting.farms.domain.MineIncidentType, now: Long): Boolean {
        if (type !in MineIncidentScheduler.SUPPORTED_TYPES || !runtime.allowsOrderIncident(type)) return false
        if (type == ru.ruscrafting.farms.domain.MineIncidentType.CRYSTAL_RESONANCE &&
            !crystalResonance.canStart(runtime, now, scheduler.replacementBlocker(runtime, type))) {
            scheduler.reportPreparationFailure(runtime, type)
            return false
        }
        workings.cancelPending(runtime.settings.id)
        workings.forceCleanup(runtime)
        lostMiner.forceCleanup(runtime)
        if (type != ru.ruscrafting.farms.domain.MineIncidentType.CAVE_IN) {
            caveIn.cancelPending(runtime.settings.id)
        }
        if (runtime.state.phase == ru.ruscrafting.farms.domain.MinePhase.INCIDENT || runtime.state.incident != null) {
            clearActive(runtime)
            if (!coordinator.abort(runtime)) return false
        }
        if (type == ru.ruscrafting.farms.domain.MineIncidentType.LOST_MINER && lostMiner.isRestoring(runtime)) {
            return false
        }
        return scheduler.force(runtime, type, now)
    }

    fun forceAdminAsync(runtime: MineRuntime, type: ru.ruscrafting.farms.domain.MineIncidentType, now: Long): java.util.concurrent.CompletableFuture<Boolean> {
        if (type !in MineIncidentScheduler.SUPPORTED_TYPES || !runtime.allowsOrderIncident(type)) {
            return java.util.concurrent.CompletableFuture.completedFuture(false)
        }
        if (type == ru.ruscrafting.farms.domain.MineIncidentType.CRYSTAL_RESONANCE &&
            !crystalResonance.canStart(runtime, now, scheduler.replacementBlocker(runtime, type))) {
            scheduler.reportPreparationFailure(runtime, type)
            return java.util.concurrent.CompletableFuture.completedFuture(false)
        }
        workings.cancelPending(runtime.settings.id)
        workings.forceCleanup(runtime)
        lostMiner.forceCleanup(runtime)
        if (type != ru.ruscrafting.farms.domain.MineIncidentType.CAVE_IN) {
            caveIn.cancelPending(runtime.settings.id)
        }
        if (runtime.state.phase == ru.ruscrafting.farms.domain.MinePhase.INCIDENT || runtime.state.incident != null) {
            clearActive(runtime)
            if (!coordinator.abort(runtime)) return java.util.concurrent.CompletableFuture.completedFuture(false)
        }
        if (type == ru.ruscrafting.farms.domain.MineIncidentType.LOST_MINER && lostMiner.isRestoring(runtime)) {
            return java.util.concurrent.CompletableFuture.completedFuture(false)
        }
        return scheduler.forceAsync(runtime, type, now)
    }

    fun tick(runtime: MineRuntime, now: Long, participants: Collection<Player>) {
        if (abortIncompatibleObjective(runtime)) return
        scheduler.tick(runtime, now, participants.size)
        workings.tick(runtime, now)
        lostMiner.tick(runtime, now)
        workshop.tick(runtime, participants, now)
        expeditions?.tick(runtime, now)
        gasLeak.tick(runtime, participants, now)
        crystalResonance.tick(runtime, participants, now)
        caveIn.reconcile(runtime)
        trackDamage.reconcile(runtime)
        participants.forEach { trackDamage.ensureKit(runtime, it); flooding.ensureKit(runtime, it) }
        flooding.reconcile(runtime)
        powerFailure.reconcile(runtime)
        reconcileObjectiveMarkers(runtime)
        creatureNest.reconcileMissing(runtime)
        creatureNest.tick(runtime, participants, now)
        lostMiner.reconcileMissing(runtime)
    }

    val expeditionGates: ru.ruscrafting.farms.paper.navigation.MineExpeditionGates? get() = expeditions
    fun editExpeditionFurnishings(player: Player, action: String?) = expeditions?.editFurnishings(player,action)
    fun expeditionStock() = expeditions?.stockStatus().orEmpty()
    fun rebuildExpeditionStock(kind: ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind?) = expeditions?.rebuildStock(kind) ?: 0
    fun configureFactoryExperiments(zoneId: String, preset: String): Boolean =
        expeditions?.configureFactoryExperiments(zoneId, preset) == true

    private var lastPreparationAt = 0L

    fun process(): Int {
        val current = System.currentTimeMillis()
        if (current - lastPreparationAt < 50L) return 0
        lastPreparationAt = current
        registry.snapshot().forEach { runtime ->
            candidateStock?.prewarm(runtime, current)
            if (runtime.allowsOrderIncident(MineIncidentType.CRYSTAL_RESONANCE)) crystalResonance.prewarm(runtime, current)
            if (runtime.allowsOrderIncident(MineIncidentType.CAVE_IN)) caveIn.prewarm(runtime, current)
            workings.prewarm(runtime, current)
            lostMiner.prewarm(runtime, current)
        }
        return lostMiner.process() + workings.process() + (expeditions?.process() ?: 0)
    }

    fun blocksOreSupply(runtime: MineRuntime): Boolean = workings.blocksOreSupply(runtime)

    fun protectsTemporaryBlock(location: Location): Boolean = expeditions?.protects(location) == true ||
        flooding.protects(location) || crystalResonance.protects(location) || workings.protects(location) || lostMiner.protects(location)

    fun retainOnTeleport(player: Player, destination: Location): Boolean =
        expeditions?.retains(player, destination) == true || workings.retains(player, destination) || lostMiner.retainOnTeleport(player, destination)

    fun onInteract(event: PlayerInteractEvent): Boolean {
        if (expeditions?.onInteract(event) == true) return true
        val clicked = event.clickedBlock
        val runtime = clicked?.location?.let(registry::at)
        if (runtime != null && !canUseMineBlock(event.player, runtime)) {
            event.isCancelled = true
            return true
        }
        val handled = workshop.onInteract(event, registry.snapshot()) || workings.onInteract(event) || trackDamage.onInteract(event) || gasLeak.onInteract(event) ||
            crystalResonance.onInteract(event) || flooding.onInteract(event) || powerFailure.onInteract(event)
        if (handled) clicked?.location?.let(registry::at)?.let { runtime ->
            if (runtime.state.phase == ru.ruscrafting.farms.domain.MinePhase.INCIDENT) objectiveMarkers.reconcile(runtime)
            else objectiveMarkers.cleanup(runtime)
        }
        return handled
    }

    fun allowsTemporaryFlow(from: Location, to: Location) = flooding.allowsFlow(from, to)

    fun onBucketFill(event: org.bukkit.event.player.PlayerBucketFillEvent): Boolean = flooding.onBucketFill(event)

    fun onBreak(event: BlockBreakEvent): Boolean {
        if (expeditions?.onBreak(event) == true) return true
        val runtime = registry.at(event.block.location)
        if (runtime != null && !canUseMineBlock(event.player, runtime)) {
            event.isCancelled = true
            return true
        }
        return workings.onBreak(event) || caveIn.onBreak(event)
    }

    fun canMine(player: Player, block: org.bukkit.block.Block): Boolean {
        if (expeditions?.canMine(player, block) == true) return true
        val runtime = registry.at(block.location)
        if (runtime != null && !canUseMineBlock(player, runtime)) return false
        return workings.canMine(player, block) || caveIn.canMine(player, block)
    }

    fun onMove(to: Location, player: Player): Boolean = lostMiner.onMove(to, player)

    fun onInteractEntity(event: PlayerInteractEntityEvent): Boolean {
        if (expeditions?.onInteractEntity(event) == true) return true
        if (floorActivities?.onInteract(event, registry.snapshot(), System.currentTimeMillis()) == true) return true
        if (workshop.onInteractEntity(event, registry.snapshot()) || workings.onInteractEntity(event)) return true
        val identity = objectiveMarkers.identity(event.rightClicked)
        if (identity == null || !identity.kind.isObjectiveMarkerHitbox) return lostMiner.onInteractEntity(event)
        val runtime = registry.byId(identity.zoneId)
        if (runtime == null || runtime.state.sequence != identity.sequence ||
            event.hand != org.bukkit.inventory.EquipmentSlot.HAND ||
            event.player.world !== event.rightClicked.world ||
            event.player.location.distanceSquared(event.rightClicked.location) > 25.0 ||
            !canUseMineBlock(event.player, runtime)) {
            event.isCancelled = true
            return true
        }
        event.isCancelled = true
        when (identity.kind) {
            MineIncidentEntityKind.GAS_MARKER_HITBOX -> gasLeak.onInteractEntity(runtime, identity.targetId, event.player)
            MineIncidentEntityKind.CRYSTAL_MARKER_HITBOX -> crystalResonance.onInteractEntity(runtime, identity.targetId, event.player)
            MineIncidentEntityKind.FLOOD_MARKER_HITBOX -> flooding.onInteractEntity(runtime, identity.targetId, event.player)
            MineIncidentEntityKind.POWER_MARKER_HITBOX -> powerFailure.onInteractEntity(runtime, identity.targetId, event.player)
            else -> error("unreachable objective marker kind ${identity.kind}")
        }
        if (runtime.state.phase == ru.ruscrafting.farms.domain.MinePhase.INCIDENT) objectiveMarkers.reconcile(runtime)
        else objectiveMarkers.cleanup(runtime)
        return true
    }

    private fun canUseMineBlock(player: Player, runtime: MineRuntime): Boolean =
        player.gameMode != org.bukkit.GameMode.SPECTATOR &&
            !access.isAdminEditing(player) &&
            player.world === runtime.region.world &&
            access.hasAccess(player, runtime.settings.permission)

    fun onEntityDeath(event: EntityDeathEvent): Boolean = lostMiner.onDeath(event) || creatureNest.onDeath(event)

    fun onEntityDamage(event: EntityDamageEvent): Boolean {
        if (expeditions?.protects(event.entity) == true) { event.isCancelled = true; return true }
        return lostMiner.onDamage(event) || creatureNest.onDamage(event)
    }

    fun releasePlayer(player: Player, reason: WorksitePlayerReleaseReason) {
        workshop.releasePlayer(player, reason)
        floorActivities?.releasePlayer(player)
        trackDamage.releasePlayer(player.uniqueId)
        lostMiner.releasePlayer(player, reason)
        workings.releasePlayer(player, reason)
        expeditions?.releasePlayer(player, reason)
    }

    fun isActive(identity: ServiceItemIdentity): Boolean =
        trackDamage.isActive(identity) || flooding.isActive(identity) || workings.isActive(identity)

    fun release(playerId: UUID, identity: ServiceItemIdentity, reason: WorksitePlayerReleaseReason) {
        trackDamage.release(playerId, identity, reason)
        workings.release(playerId, identity, reason)
    }

    fun reconcileChunk(runtime: MineRuntime, chunk: Chunk) {
        crystalResonance.invalidate(runtime)
        if (abortIncompatibleObjective(runtime, inspectJournal = true)) return
        caveIn.reconcile(runtime)
        flooding.reconcile(runtime)
        powerFailure.reconcile(runtime)
        creatureNest.reconcileChunk(runtime, chunk)
        lostMiner.reconcileChunk(runtime, chunk)
        if (!abortBlockedObjective(runtime)) objectiveMarkers.reconcileChunk(runtime, chunk)
    }

    fun onEntitiesLoad(runtime: MineRuntime, chunk: Chunk, entities: List<org.bukkit.entity.Entity>) =
        objectiveMarkers.onEntitiesLoad(runtime, chunk, entities)

    fun reconcileRecovery(chunk: Chunk? = null): Int {
        if (chunk == null) {
            floorActivities?.cleanupAll()
            registry.snapshot().forEach { abortIncompatibleObjective(it, inspectJournal = true) }
            lostMiner.activateLoadedState()
            workings.reconcileLoaded()
            expeditions?.reconcileLoaded()
            registry.snapshot().forEach { runtime ->
                caveIn.reconcile(runtime)
                flooding.reconcile(runtime)
                powerFailure.reconcile(runtime)
                reconcileObjectiveMarkers(runtime)
            }
        } else { lostMiner.onChunkLoad(chunk); workings.onChunkLoad(chunk); expeditions?.onChunkLoad(chunk) }
        return journal.restoreOrphans(registry.snapshot(), chunk)
    }

    fun beforeReload() {
        scheduler.cleanup()
        candidateStock?.clear()
        workings.beforeReload()
        workshop.cleanup()
        floorActivities?.cleanupAll()
        crystalResonance.cleanupAll()
        expeditions?.beforeReload()
    }

    fun cleanup(shutdown: Boolean = false) {
        registry.snapshot().forEach { runtime ->
            runtime.state.incident?.serviceLeases?.values?.toSet().orEmpty().forEach(trackDamage::releasePlayer)
        }
        scheduler.cleanup()
        candidateStock?.clear()
        registry.snapshot().forEach { runtime ->
            caveIn.cleanup(runtime)
            creatureNest.cleanup(runtime)
            lostMiner.cleanup(runtime)
            objectiveMarkers.cleanup(runtime)
        }
        lostMiner.clearQueues()
        workings.cleanup()
        workshop.cleanup()
        floorActivities?.cleanupAll()
        crystalResonance.cleanupAll()
        expeditions?.cleanup(shutdown)
    }

    fun guardMovement(event: org.bukkit.event.player.PlayerMoveEvent): Boolean {
        workshop.guardMovement(event, registry.snapshot())
        return workings.guardMovement(event)
    }
    fun updateVisuals(now: Long) {
        process()
        expeditions?.updateVisuals(now)
        workings.updateDrive(now)
        registry.snapshot().forEach { runtime ->
            floorActivities?.update(runtime, runtime.region.world.players, now)
            crystalResonance.updateVisuals(runtime, runtime.region.world.players, now)
            if (runtime.state.incident?.type == ru.ruscrafting.farms.domain.MineIncidentType.ORE_WORKSHOP) {
                workshop.tick(runtime, runtime.region.world.players, now)
            }
        }
    }
    fun recoverPlayer(player: Player) { workings.recover(player); lostMiner.recover(player); expeditions?.recover(player) }

    private fun clearActive(runtime: MineRuntime) {
        expeditions?.retire(runtime)
        floorActivities?.cleanup(runtime)
        crystalResonance.cleanup(runtime)
        if (runtime.state.incident?.type == ru.ruscrafting.farms.domain.MineIncidentType.ORE_WORKSHOP) workshop.cleanup(runtime)
        if (runtime.state.incident?.working != null) workings.retire(runtime)
        runtime.state.incident?.serviceLeases?.values?.toSet().orEmpty().forEach(trackDamage::releasePlayer)
        runtime.state.incident?.type?.name?.lowercase()?.let { journal.restore(runtime, it) }
        caveIn.cleanup(runtime)
        creatureNest.cleanup(runtime)
        lostMiner.cleanup(runtime)
        objectiveMarkers.cleanup(runtime)
    }

    private fun reconcileObjectiveMarkers(runtime: MineRuntime) {
        if (!abortBlockedObjective(runtime)) objectiveMarkers.reconcile(runtime)
    }

    private fun abortBlockedObjective(runtime: MineRuntime): Boolean {
        if (!objectiveMarkers.hasBlockedTarget(runtime)) return false
        clearActive(runtime)
        coordinator.abort(runtime)
        return true
    }

    /** Retire persisted objectives whose geometry or placement no longer matches the mine. */
    private fun abortIncompatibleObjective(runtime: MineRuntime, inspectJournal: Boolean = false): Boolean {
        val incident = runtime.state.incident ?: return false
        val objective = runtime.state.objective
        val footprint = if (inspectJournal && runtime.shiftFloor != null && incident.scenarioPlacement == null &&
            incident.type in LOCAL_BLOCK_INCIDENTS) journal.positions(runtime, incident.type.name.lowercase()) else emptyList()
        val incompatible = !runtime.allowsOrderIncident(incident.type) || coordinator.hasExcludedTargets(runtime, footprint) || when (incident.type) {
            ru.ruscrafting.farms.domain.MineIncidentType.POWER_FAILURE -> true
            ru.ruscrafting.farms.domain.MineIncidentType.ORE_WORKSHOP ->
                incident.working?.placement?.floorId?.startsWith("authored-") != true
            ru.ruscrafting.farms.domain.MineIncidentType.TUNNEL_DRIVE,
            ru.ruscrafting.farms.domain.MineIncidentType.RAIL_EXTENSION,
            ru.ruscrafting.farms.domain.MineIncidentType.TRACK_DAMAGE ->
                workings.incompatible(runtime)
            ru.ruscrafting.farms.domain.MineIncidentType.FLOODING ->
                incident.required != 1 || objective?.targets?.size != 1
            ru.ruscrafting.farms.domain.MineIncidentType.CRYSTAL_RESONANCE ->
                objective == null || objective.targets.any {
                    val material = it.position.blockType()
                    it.status != ru.ruscrafting.farms.domain.worksite.ObjectiveTargetStatus.COMPLETED &&
                        material != null && material != Material.AMETHYST_CLUSTER
                }
            else -> false
        }
        if (!incompatible) return false
        clearActive(runtime)
        coordinator.retireIncompatible(runtime)
        return true
    }

    private companion object {
        val LOCAL_BLOCK_INCIDENTS = setOf(
            ru.ruscrafting.farms.domain.MineIncidentType.CAVE_IN,
            ru.ruscrafting.farms.domain.MineIncidentType.FLOODING,
            ru.ruscrafting.farms.domain.MineIncidentType.CRYSTAL_RESONANCE,
            ru.ruscrafting.farms.domain.MineIncidentType.CREATURE_NEST,
        )
    }
}
