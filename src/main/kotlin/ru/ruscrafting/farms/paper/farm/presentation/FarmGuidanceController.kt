package ru.ruscrafting.farms.paper.farm.presentation

import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.entity.Player
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.domain.FarmChannelTrailPolicy
import ru.ruscrafting.farms.domain.FarmEventArchetype
import ru.ruscrafting.farms.domain.FarmEventTypeRegistry
import ru.ruscrafting.farms.domain.FarmGuidancePlanner
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.paper.ActivityBarKey
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmFieldPoiVisibility
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.care.FarmCareController
import ru.ruscrafting.farms.paper.farm.delivery.FarmDeliveryController
import ru.ruscrafting.farms.paper.farm.incident.frost.FarmFrostIncident
import ru.ruscrafting.farms.paper.farm.incident.pest.FarmPestIncident
import ru.ruscrafting.farms.paper.farm.incident.special.FarmNightShiftEffects
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController
import ru.ruscrafting.farms.paper.farm.placement.FarmSurfacePolicy
import ru.ruscrafting.farms.paper.toFarmPlotPosition
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteGuidanceArrows
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import java.util.UUID
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Owns personal navigation, world markers and explicit admin guidance bursts. */
internal class FarmGuidanceController(
    private val settings: () -> ArcFarmsConfig,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val tasks: WorksiteTaskPort,
    care: FarmCareController,
    delivery: FarmDeliveryController,
    private val harvest: FarmHarvestGuidance,
    private val points: FarmPointProvider,
    private val runtimes: () -> Collection<FarmRuntime>,
    special: FarmSpecialIncidentController,
    pests: FarmPestIncident,
    frost: FarmFrostIncident,
    displays: PaperPacketDisplays,
) {
    private val targets = FarmGuidanceTargets(care, delivery, special, points, harvest, pests, frost,
        missingBedThreshold = { settings().missingBedHighlightThreshold })
    private val compass = FarmCompass(access, audience, targets)
    private val arrows = WorksiteGuidanceArrows(displays)

    fun updateCompass(expectedBars: MutableSet<ActivityBarKey>) {
        if (settings().bossbars) compass.update(runtimes(), expectedBars) else compass.clear()
    }

    fun refreshCompass() = tasks.guarded("farm_compass", compass::refresh)

    fun clearCompass() {
        compass.clear()
        arrows.clear()
        harvest.clear()
    }

    fun emit() {
        val desired = mutableMapOf<WorksiteGuidanceArrows.Anchor, MutableSet<UUID>>()
        for (runtime in runtimes()) tasks.guarded("farm_guidance:${runtime.settings.id}") {
            harvest.clearInactive(runtime)
            val players = audience.players(runtime.region).filter {
                !access.isAdminEditing(it) && access.hasAccess(it, runtime.settings.permission) && !targets.underground(runtime, it)
            }
            if (players.isEmpty()) return@guarded
            val shared = targets.shared(runtime)
            compass.refreshTargets(runtime, shared)
            val common by lazy(LazyThreadSafetyMode.NONE) { groups(runtime, shared) }
            val type = runtime.state.incidentType
            val portal = type != null && FarmEventTypeRegistry.definition(type).archetype == FarmEventArchetype.PORTAL
            for (player in players) {
                val route = targets.personal(runtime, player, targets.carrying(runtime, player), shared)
                // Portal events own their entrance silhouette and caption.
                if (!portal) {
                    val markers = if (route === shared) common else groups(runtime, route)
                    val at = player.location
                    markers.asSequence().filter { !it.farOnly || it.at.distanceSquared(at) >= 16.0 * 16.0 }
                        .sortedBy { it.at.distanceSquared(at) }.take(MAX_ARROWS).forEach { guide ->
                            val tip = guide.at.clone().add(0.0, requireNotNull(guide.arrowHeight), 0.0)
                            tip.yaw = 0f
                            tip.pitch = 0f
                            val anchor = WorksiteGuidanceArrows.Anchor(tip, guide.color, FarmFieldPoiVisibility.fullField(runtime.settings.displayViewRange))
                            desired.getOrPut(anchor) { mutableSetOf() } += player.uniqueId
                        }
                }
                if (settings().particles) ambience(runtime, player, route)
            }
        }
        arrows.reconcile(desired)
    }

    private fun groups(runtime: FarmRuntime, route: List<FarmGuide>): List<FarmGuide> = route.filter { it.arrowHeight != null }
        .groupBy { it.color to it.glyph }.values.flatMap { group ->
            if (group.size == 1) return@flatMap group
            // The harvest scan rotates. Use its retained representatives, not the latest dense row.
            val stable = if (runtime.state.phase == FarmPhase.HARVESTING || runtime.state.incidentType == FarmIncidentType.MARKET) {
                group.distinctBy { (it.at.blockX shr 3) to (it.at.blockZ shr 3) }
            } else group
            val cells = stable.associateBy { it.at.toFarmPlotPosition() }
            FarmGuidancePlanner.centers(cells.keys, MAX_ARROWS).map(cells::getValue)
        }

    private fun ambience(runtime: FarmRuntime, player: Player, route: List<FarmGuide>) {
        if (runtime.state.phase == FarmPhase.DELIVERY) {
            val point = points.resolve(runtime, FarmPointKind.RECEIVING)
            if (point.world == player.world.name) {
                spawnRing(player, Location(player.world, point.x, point.y, point.z), runtime.settings.delivery.radius, DELIVERY_COLOR)
            }
            return
        }
        val event = runtime.state.specialIncident ?: return
        when (runtime.state.incidentType) {
            FarmIncidentType.CHANNELS -> FarmChannelTrailPolicy.visibleLinks(event.points.size, event.active)
                .forEach { (from, to) -> spawnWaterTrail(player, event.points[from], event.points[to]) }
            FarmIncidentType.NIGHT_SHIFT -> FarmNightShiftEffects.fireflies(player, route.map { it.at })
            FarmIncidentType.MARKET -> if (event.marketAccepted) {
                val at = player.location
                route.minByOrNull { at.distanceSquared(it.at) }?.let {
                    audience.spawnGuidanceSpark(player, it.at.clone().add(0.0, 0.6, 0.0))
                }
            }
            else -> Unit
        }
    }

    fun showDebug(playerId: UUID, zoneId: String, remainingBursts: Int) {
        if (remainingBursts <= 0) return
        val player = Bukkit.getPlayer(playerId)?.takeIf(Player::isOnline) ?: return
        val runtime = runtimes().firstOrNull { it.settings.id == zoneId } ?: return
        val active = targets.personal(runtime, player, targets.carrying(runtime, player), targets.shared(runtime))
        groups(runtime, active).filter { it.at.world == player.world }.forEach { marker ->
            audience.spawnGuidanceDust(player, marker.at.clone().add(0.0, 1.0, 0.0), marker.color, 2f)
        }
        POINT_COLORS.forEach { (kind, color) ->
            val point = if (kind == FarmPointKind.FIREWOOD) points.configured(runtime, kind) ?: return@forEach
                else points.resolve(runtime, kind)
            if (player.world.name == point.world) {
                audience.spawnGuidanceDust(player, Location(player.world, point.x, point.y + 1.0, point.z), color, 2f)
            }
        }
        if (remainingBursts > 1) tasks.runLater(10L) { showDebug(playerId, zoneId, remainingBursts - 1) }
    }

    private fun spawnWaterTrail(player: Player, from: FarmPointPosition, to: FarmPointPosition) {
        val dx = to.x - from.x
        val dy = to.y - from.y
        val dz = to.z - from.z
        val steps = (sqrt(dx * dx + dy * dy + dz * dz) * 2.0).toInt().coerceIn(1, 48)
        repeat(steps) { step ->
            val ratio = (step + 1).toDouble() / steps
            val location = Location(
                player.world,
                from.x + dx * ratio,
                from.y + dy * ratio + 0.2,
                from.z + dz * ratio,
            )
            if (!FarmSurfacePolicy.isAtOrAboveSurface(location)) return@repeat
            player.spawnParticle(
                Particle.SPLASH,
                location,
                1,
                0.04,
                0.02,
                0.04,
                0.0,
            )
        }
    }

    private fun spawnRing(player: Player, center: Location, radius: Double, color: Color) {
        repeat(24) { index ->
            val angle = 2.0 * PI * index / 24.0
            player.spawnParticle(
                Particle.DUST,
                center.clone().add(cos(angle) * radius, 0.35, sin(angle) * radius),
                2,
                0.08,
                0.04,
                0.08,
                0.0,
                Particle.DustOptions(color, 1.75f),
                true,
            )
        }
    }

    private companion object {
        const val MAX_ARROWS = 6
        val TILL_COLOR: Color = Color.fromRGB(255, 173, 66)
        val PLANT_COLOR: Color = Color.fromRGB(199, 120, 255)
        val AMBER_COLOR: Color = Color.fromRGB(255, 200, 87)
        val DELIVERY_COLOR: Color = Color.fromRGB(199, 120, 255)
        val DANGER_COLOR: Color = Color.fromRGB(255, 95, 109)
        val SUCCESS_COLOR: Color = Color.fromRGB(85, 217, 139)
        val WATER_COLOR: Color = Color.fromRGB(79, 195, 247)
        val FROST_COLOR: Color = Color.fromRGB(128, 220, 255)
        val POINT_COLORS = mapOf(
            FarmPointKind.TOOL to TILL_COLOR,
            FarmPointKind.SEEDS to PLANT_COLOR,
            FarmPointKind.WATER to WATER_COLOR,
            FarmPointKind.ARCHERY to DANGER_COLOR,
            FarmPointKind.CRATES to AMBER_COLOR,
            FarmPointKind.RECEIVING to DELIVERY_COLOR,
            FarmPointKind.CART to AMBER_COLOR,
            FarmPointKind.CUSTOMER to SUCCESS_COLOR,
            FarmPointKind.TRAVEL to SUCCESS_COLOR,
            FarmPointKind.HIVE to AMBER_COLOR,
            FarmPointKind.IRRIGATION to WATER_COLOR,
            FarmPointKind.COVERS to Color.fromRGB(154, 140, 255),
            FarmPointKind.SCARECROWS to DANGER_COLOR,
            FarmPointKind.PEN to SUCCESS_COLOR,
            FarmPointKind.PERK_VENDOR to AMBER_COLOR,
            FarmPointKind.PROCESSING to AMBER_COLOR,
            FarmPointKind.PROCESSING_INPUT to Color.fromRGB(91, 184, 255),
            FarmPointKind.PROCESSING_INPUT_2 to Color.fromRGB(91, 184, 255),
            FarmPointKind.PROCESSING_INPUT_3 to Color.fromRGB(91, 184, 255),
            FarmPointKind.PROCESSING_INPUT_4 to Color.fromRGB(91, 184, 255),
            FarmPointKind.PROCESSING_OUTPUT to SUCCESS_COLOR,
            FarmPointKind.FIRE_EQUIPMENT to WATER_COLOR,
            FarmPointKind.FIREWOOD to FROST_COLOR,
        )
    }
}
