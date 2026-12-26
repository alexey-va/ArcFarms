package ru.ruscrafting.farms.paper.farm.incident.action

import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.logging.Level
import java.util.random.RandomGenerator
import org.bukkit.Location
import org.bukkit.Sound
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityDismountEvent
import org.bukkit.event.entity.EntityTargetLivingEntityEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.plugin.Plugin
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.particle.PaperViewerParticles
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmIncidentPlanner
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmSpecialIncidentEngine
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmNightShiftController
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.preparationChunksLoaded
import ru.ruscrafting.farms.paper.farm.FarmIncidentBedProvider
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.field.FarmIncidentCropIndex
import ru.ruscrafting.farms.paper.platform.FarmBlastDebrisVisuals
import ru.ruscrafting.farms.paper.platform.FarmEntityRayTrace
import ru.ruscrafting.farms.paper.platform.FarmMobDespawnPolicy
import ru.ruscrafting.farms.paper.platform.FarmMobNavigation
import ru.ruscrafting.farms.paper.platform.FarmRaidFlightSpace
import ru.ruscrafting.farms.paper.platform.FarmRaidRiderVisibility
import ru.ruscrafting.farms.paper.platform.FarmRivalRaidSeatMovement
import ru.ruscrafting.farms.paper.platform.FarmTextDisplayRenderer
import ru.ruscrafting.farms.paper.platform.PacketFarmBlastDebrisVisuals
import ru.ruscrafting.farms.paper.platform.PaperFarmRaidFlightSpace
import ru.ruscrafting.farms.paper.platform.PaperFarmRivalRaidSeatMovement
import ru.ruscrafting.farms.paper.worksite.ServiceItemIdentity
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerReleaseReason
import ru.ruscrafting.farms.paper.worksite.WorksiteServiceItems
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort

internal val ACTION_FARM_INCIDENT_TYPES = setOf(FarmIncidentType.BOAR_BREAKOUT, FarmIncidentType.RIVAL_RAID)

internal data class FarmActionIncidentPlanAttempt(
    val plan: FarmSpecialIncidentState?,
    val candidates: Int,
    val rejection: String? = null,
    val boarField: FarmIncidentCropIndex? = null,
)

/** Routes both field incidents through the same quota and transition owners. */
internal class FarmActionIncidentController(
    plugin: Plugin,
    settings: () -> ArcFarmsConfig,
    private val locale: ArcFarmsLocale,
    private val debug: ArcFarmsDebug,
    access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val state: WorksiteStatePort,
    private val tasks: WorksiteTaskPort,
    serviceItems: WorksiteServiceItems,
    ledger: FarmBlockLedger,
    beds: FarmIncidentBedProvider,
    points: FarmPointProvider,
    private val transitions: FarmTransitionSink,
    private val runtimes: () -> Collection<FarmRuntime>,
    entityRayTrace: FarmEntityRayTrace,
    mobDespawns: FarmMobDespawnPolicy,
    mobNavigation: FarmMobNavigation,
    riderVisibility: FarmRaidRiderVisibility,
    seatMovement: FarmRivalRaidSeatMovement = PaperFarmRivalRaidSeatMovement,
    flightSpace: FarmRaidFlightSpace = PaperFarmRaidFlightSpace,
    textDisplays: FarmTextDisplayRenderer,
    nightShift: FarmNightShiftController,
    random: RandomGenerator,
    debrisVisuals: FarmBlastDebrisVisuals =
        PacketFarmBlastDebrisVisuals(plugin),
    displays: PaperPacketDisplays,
    viewerParticles: PaperViewerParticles,
) {
    private val pending = mutableMapOf<String, CompletableFuture<FarmIncidentType?>>()
    private val boars = FarmBoarIncident(
        plugin, settings, locale, debug, access, audience, state, tasks, serviceItems, ledger, beds,
        transitions, runtimes, mobDespawns, mobNavigation, random, displays,
    )
    private val raid = FarmRivalRaidController(
        plugin,
        settings,
        locale,
        debug,
        access,
        audience,
        state,
        tasks,
        serviceItems,
        ledger,
        beds,
        points,
        transitions,
        runtimes,
        entityRayTrace,
        mobDespawns,
        mobNavigation,
        riderVisibility,
        seatMovement,
        flightSpace,
        textDisplays,
        nightShift,
        debrisVisuals,
        displays = displays,
        viewerParticles = viewerParticles,
    )

    fun initializeAsync(runtime: FarmRuntime, type: FarmIncidentType): CompletableFuture<FarmIncidentType?> {
        if (runtime.state.phase != FarmPhase.INCIDENT || runtime.state.incidentType != type ||
            runtime.state.specialIncident != null || type !in ACTION_FARM_INCIDENT_TYPES
        ) return CompletableFuture.completedFuture(null)
        val zone = runtime.settings.id
        pending[zone]?.let { return it }
        val rules = runtime.settings
        val source = runtime.state
        val readyAtStart = runtime.preparationChunksLoaded()
        val token = tasks.lifecycleToken()
        val result = CompletableFuture<FarmIncidentType?>()
        fun current() = pending[zone] === result && runtime.settings === rules &&
            runtime.state.sequence == source.sequence && runtime.state.placementSequence == source.placementSequence &&
            runtime.state.phase == FarmPhase.INCIDENT && runtime.state.incidentType == type && runtime.state.specialIncident == null
        fun checkCurrent() {
            if (!current() || runtimes().none { it === runtime }) throw CancellationException("Action incident changed")
        }
        val order = runtime.state.orderId?.let(runtime.orders::get)
        val configuredTypes = order?.incidentTypes.orEmpty().filter(ACTION_FARM_INCIDENT_TYPES::contains)
        val scheduledTypes = order?.let { configured ->
            FarmIncidentPlanner.sequence(
                configured.incidentTypes,
                runtime.rules.incidentTargetCount(runtime.state.sequence),
                runtime.state.sequence,
                orderVersion = runtime.state.incidentOrderVersion,
            )
        }.orEmpty()
        val candidates = (listOf(type) + configuredTypes.filterNot(scheduledTypes::contains) + configuredTypes).distinct()
        val attempts = mutableListOf<Pair<FarmIncidentType, FarmActionIncidentPlanAttempt>>()
        fun select(index: Int): CompletableFuture<FarmIncidentType?> {
            checkCurrent()
            val candidate = candidates.getOrNull(index) ?: run {
                // A failed sample taken while chunks were missing cannot rule out a plan after they load.
                if (!readyAtStart || !runtime.preparationChunksLoaded()) return CompletableFuture.completedFuture(null)
                val skipped = FarmSpecialIncidentEngine.skipUnavailable(runtime.state)
                if (!skipped.accepted) return CompletableFuture.completedFuture(null)
                state.log(
                    Level.WARNING,
                    "Could not plan farm action incident: zone=$zone sequence=${source.sequence} " +
                        "requested=$type attempts=${attempts.joinToString { (candidate, attempt) ->
                            "$candidate:${attempt.rejection ?: "unknown"}(candidates=${attempt.candidates})"
                        }}",
                )
                transitions.apply(runtime, skipped, null)
                state.persistAsync()
                return CompletableFuture.completedFuture(null)
            }
            val plan = when (candidate) {
                FarmIncidentType.BOAR_BREAKOUT -> boars.planAsync(runtime, ::current)
                FarmIncidentType.RIVAL_RAID -> CompletableFuture.completedFuture(raid.plan(runtime))
                else -> error("Unsupported action incident $candidate")
            }
            return plan.thenCompose { attempt ->
                checkCurrent()
                attempts += candidate to attempt
                if (attempt.plan == null) select(index + 1)
                else CompletableFuture.completedFuture(start(runtime, type, candidate, attempt))
            }
        }
        pending[zone] = result
        CompletableFuture.completedFuture(Unit).thenCompose { select(0) }.whenComplete { selected, failure ->
            if (failure == null) {
                pending.remove(zone, result)
                result.complete(selected)
            } else {
                tasks.callSync(token) {
                    if (pending.remove(zone, result) && failure !is CancellationException && failure.cause !is CancellationException) {
                        state.log(Level.WARNING, "Could not prepare farm action: zone=$zone type=$type", failure)
                    }
                    result.completeExceptionally(failure)
                }.whenComplete { _, stopped -> if (stopped != null) result.completeExceptionally(stopped) }
            }
        }
        return result
    }

    private fun start(
        runtime: FarmRuntime, type: FarmIncidentType, activeType: FarmIncidentType, attempt: FarmActionIncidentPlanAttempt,
    ): FarmIncidentType? {
        val plan = requireNotNull(attempt.plan)
        if (activeType != type) {
            val retargeted = FarmSpecialIncidentEngine.retargetUninitialized(runtime.state, activeType)
            if (!retargeted.accepted) return null
            runtime.state = retargeted.state
            debug.event(
                "farm_action_incident_retargeted",
                "zone" to runtime.settings.id,
                "requested_type" to type,
                "active_type" to activeType,
            )
        }
        val required = when (activeType) {
            FarmIncidentType.BOAR_BREAKOUT -> runtime.settings.boarBreakout.requiredDeflections
            FarmIncidentType.RIVAL_RAID -> runtime.settings.rivalRaid.requiredKills
            else -> return null
        }
        val initialized = FarmSpecialIncidentEngine.initialize(runtime.state, activeType, plan, required)
        if (!initialized.accepted) return null
        runtime.state = initialized.state
        if (activeType == FarmIncidentType.RIVAL_RAID) raid.start(runtime, plan)
        else boars.start(runtime, requireNotNull(attempt.boarField))
        debug.event(
            "farm_action_incident_initialized",
            "zone" to runtime.settings.id,
            "sequence" to runtime.state.sequence,
            "type" to activeType,
            "points" to plan.points.size,
            "plots" to plan.plots.size,
            "required" to required,
        )
        state.persistAsync()
        return activeType
    }

    fun ensure(runtime: FarmRuntime) {
        val type = runtime.state.incidentType
        if (runtime.state.phase != FarmPhase.INCIDENT || type !in ACTION_FARM_INCIDENT_TYPES) {
            clearZone(runtime.settings.id, "inactive")
            return
        }
        if (runtime.state.specialIncident == null) {
            if (runtime.settings.id !in pending) initializeAsync(runtime, requireNotNull(type)).thenAccept { selected ->
                if (selected != null) ensure(runtime)
            }
            return
        }
        when (type) {
            FarmIncidentType.BOAR_BREAKOUT -> boars.ensure(runtime)
            FarmIncidentType.RIVAL_RAID -> raid.ensure(runtime)
            else -> Unit
        }
    }

    fun announce(runtime: FarmRuntime) {
        val key = when (runtime.state.incidentType) {
            FarmIncidentType.BOAR_BREAKOUT -> MessageKey.FARM_BOAR_BREAKOUT_STARTED
            FarmIncidentType.RIVAL_RAID -> MessageKey.FARM_RIVAL_RAID_STARTED
            else -> return
        }
        audience.broadcast(
            listOf(runtime.region),
            key,
            mapOf("total" to locale.text(runtime.state.incidentRequired)),
            if (runtime.state.incidentType == FarmIncidentType.BOAR_BREAKOUT) Sound.ENTITY_HOGLIN_ANGRY else Sound.ENTITY_GHAST_AMBIENT,
            title = true,
        )
    }

    fun update(runtime: FarmRuntime) {
        when (runtime.state.incidentType) {
            FarmIncidentType.BOAR_BREAKOUT -> boars.update(runtime)
            FarmIncidentType.RIVAL_RAID -> raid.updateAmbient(runtime)
            else -> Unit
        }
    }

    fun updateRaidMotion(runtime: FarmRuntime) = raid.updateMotion(runtime)

    fun boarDiagnostics(runtime: FarmRuntime): String = boars.diagnostics(runtime)

    fun allowsShieldUse(event: PlayerInteractEntityEvent): Boolean = boars.allowsShieldUse(event)

    fun interact(event: PlayerInteractEntityEvent): Boolean = boars.interact(event) || raid.interact(event)

    fun interact(event: PlayerInteractEvent): Boolean = raid.interact(event)

    fun onDamage(event: EntityDamageEvent): Boolean = boars.onDamage(event) || raid.onDamage(event)

    fun onDeath(event: EntityDeathEvent): Boolean = boars.onDeath(event) || raid.onDeath(event)

    fun onTarget(event: EntityTargetLivingEntityEvent): Boolean = raid.onTarget(event)

    fun onDismount(event: EntityDismountEvent): Boolean = raid.onDismount(event)

    fun onProjectileHit(event: org.bukkit.event.entity.ProjectileHitEvent): Boolean = raid.onProjectileHit(event)

    fun owns(entity: Entity): Boolean = boars.owns(entity) || raid.owns(entity)

    fun participantRuntime(player: Player): FarmRuntime? = raid.participantRuntime(player)

    fun participants(runtime: FarmRuntime): List<Player> = raid.participants(runtime)

    fun enterPortal(player: Player, destination: Location, from: Location? = null): Boolean =
        raid.enterPortal(player, destination, from)

    fun onQuit(player: Player) = raid.onQuit(player)

    fun leaveZone(player: Player, runtime: FarmRuntime) = boars.leaveZone(player, runtime)

    fun isActive(identity: ServiceItemIdentity): Boolean =
        if (boars.uses(identity)) boars.isActive(identity) else raid.isActive(identity)

    fun release(playerId: UUID, identity: ServiceItemIdentity, reason: WorksitePlayerReleaseReason) {
        if (boars.uses(identity)) boars.release(playerId, identity, reason)
        else raid.release(playerId, identity, reason)
    }

    fun clear(runtime: FarmRuntime, reason: String) = clearZone(runtime.settings.id, reason)

    private fun clearZone(zoneId: String, reason: String) {
        pending.remove(zoneId)?.cancel(false)
        boars.clear(zoneId)
        raid.clear(zoneId, reason)
        debug.event("farm_action_incident_cleared", "zone" to zoneId, "reason" to reason)
    }

    fun beforeReload() {
        pending.values.toList().forEach { it.cancel(false) }
        pending.clear()
        boars.invalidateFields()
    }

    fun cleanup(reason: String) {
        beforeReload()
        boars.cleanup()
        raid.cleanup(reason)
    }
}
