package ru.ruscrafting.farms.paper.farm.incident.action

import java.util.UUID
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
import ru.ruscrafting.farms.paper.farm.FarmIncidentBedProvider
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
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
    tasks: WorksiteTaskPort,
    serviceItems: WorksiteServiceItems,
    ledger: FarmBlockLedger,
    beds: FarmIncidentBedProvider,
    points: FarmPointProvider,
    transitions: FarmTransitionSink,
    runtimes: () -> Collection<FarmRuntime>,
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
    boarSight: FarmBoarSight = PaperFarmBoarSight,
) {
    private val boars = FarmBoarIncident(
        plugin, settings, locale, debug, access, audience, state, serviceItems, ledger, beds, points,
        transitions, runtimes, mobDespawns, mobNavigation, random, displays, viewerParticles, boarSight,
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

    fun initialize(runtime: FarmRuntime, type: FarmIncidentType): FarmIncidentType? {
        if (runtime.state.phase != FarmPhase.INCIDENT || runtime.state.incidentType != type ||
            runtime.state.specialIncident != null || type !in ACTION_FARM_INCIDENT_TYPES
        ) return null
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
        val selected = candidates.firstNotNullOfOrNull { candidate ->
            val attempt = when (candidate) {
                FarmIncidentType.BOAR_BREAKOUT -> boars.plan(runtime)
                FarmIncidentType.RIVAL_RAID -> raid.plan(runtime)
                else -> FarmActionIncidentPlanAttempt(null, 0, "unsupported_type")
            }
            attempts += candidate to attempt
            attempt.plan?.let { candidate to it }
        } ?: run {
            state.log(
                Level.WARNING,
                "Could not plan farm action incident: zone=${runtime.settings.id} sequence=${runtime.state.sequence} " +
                    "requested=$type attempts=${attempts.joinToString { (candidate, attempt) ->
                        "$candidate:${attempt.rejection ?: "unknown"}(candidates=${attempt.candidates})"
                    }}",
            )
            return null
        }
        val (activeType, plan) = selected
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
        if (activeType == FarmIncidentType.RIVAL_RAID) {
            raid.start(runtime, plan)
        }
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
        val activeType = if (runtime.state.specialIncident == null) initialize(runtime, requireNotNull(type)) else type
            ?: return
        when (activeType) {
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

    fun boarDestination(runtime: FarmRuntime, player: Player): Location? = boars.destination(runtime, player)

    fun boarDiagnostics(runtime: FarmRuntime): String = boars.diagnostics(runtime)

    fun interact(event: PlayerInteractEntityEvent): Boolean = boars.interact(event) || raid.interact(event)

    fun interact(event: PlayerInteractEvent): Boolean = raid.interact(event)

    fun onDamage(event: EntityDamageEvent): Boolean = boars.onDamage(event) || raid.onDamage(event)

    fun onDeath(event: EntityDeathEvent): Boolean = boars.onDeath(event) || raid.onDeath(event)

    fun onTarget(event: EntityTargetLivingEntityEvent): Boolean = boars.onTarget(event) || raid.onTarget(event)

    fun onDismount(event: EntityDismountEvent): Boolean = raid.onDismount(event)

    fun onProjectileHit(event: org.bukkit.event.entity.ProjectileHitEvent): Boolean = raid.onProjectileHit(event)

    fun owns(entity: Entity): Boolean = boars.owns(entity) || raid.owns(entity)

    fun participantRuntime(player: Player): FarmRuntime? = raid.participantRuntime(player)

    fun participants(runtime: FarmRuntime): List<Player> = raid.participants(runtime)

    fun enterPortal(player: Player, destination: Location): Boolean = raid.enterPortal(player, destination)

    fun onQuit(player: Player) {
        boars.onQuit(player)
        raid.onQuit(player)
    }

    fun leaveZone(player: Player, runtime: FarmRuntime) = boars.leaveZone(player, runtime)

    fun isActive(identity: ServiceItemIdentity): Boolean =
        if (boars.uses(identity)) boars.isActive(identity) else raid.isActive(identity)

    fun release(playerId: UUID, identity: ServiceItemIdentity, reason: WorksitePlayerReleaseReason) {
        if (boars.uses(identity)) boars.release(playerId, identity, reason)
        else raid.release(playerId, identity, reason)
    }

    fun clear(runtime: FarmRuntime, reason: String) = clearZone(runtime.settings.id, reason)

    private fun clearZone(zoneId: String, reason: String) {
        boars.clear(zoneId)
        raid.clear(zoneId, reason)
        debug.event("farm_action_incident_cleared", "zone" to zoneId, "reason" to reason)
    }

    fun cleanup(reason: String) {
        boars.cleanup()
        raid.cleanup(reason)
    }
}
