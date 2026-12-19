package ru.ruscrafting.farms.paper.farm.presentation

import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.entity.Player
import ru.arc.dungeons.api.CompassStrip
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmGiantCropBlueprint
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.ActivityBarKey
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.incident.special.FarmNightShiftEffects
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.care.FarmCareController
import ru.ruscrafting.farms.paper.farm.delivery.FarmDeliveryController
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController
import ru.ruscrafting.farms.paper.farm.placement.FarmSurfacePolicy
import ru.ruscrafting.farms.paper.platform.FarmBlockPassability
import ru.ruscrafting.farms.paper.platform.PaperFarmBlockPassability
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import java.util.UUID
import kotlin.math.atan2
import kotlin.math.roundToInt

/** One destination per local player. The existing HUD pass owns bar creation and retirement. */
internal class FarmCompass(
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val care: FarmCareController,
    private val delivery: FarmDeliveryController,
    private val special: FarmSpecialIncidentController,
    private val points: FarmPointProvider,
    private val market: FarmMarketGuidance,
    private val passability: FarmBlockPassability = PaperFarmBlockPassability,
) {
    private class View(
        val playerId: UUID,
        val runtime: FarmRuntime,
        var origin: Location,
        var target: Location,
        var carrying: Boolean,
    ) {
        private val shift: FarmShiftState = runtime.state

        // Progress and timers replace the immutable snapshot without changing the objective.
        fun current(): Boolean {
            val state = runtime.state
            return state.sequence == shift.sequence && state.placementSequence == shift.placementSequence &&
                state.phase == shift.phase && state.careType == shift.careType && state.incidentType == shift.incidentType &&
                state.specialIncident?.marketAccepted == shift.specialIncident?.marketAccepted
        }
    }

    private val views = mutableListOf<View>()

    fun clear() = views.clear()

    fun update(runtimes: Collection<FarmRuntime>, expected: MutableSet<ActivityBarKey>) {
        clear()
        // Only players already receiving this shift's HUD. Off-site escorts do not get field bearings.
        val viewers = expected.groupBy { it.runtimeKey }
        for (runtime in runtimes) {
            market.clearInactive(runtime)
            val participants = viewers["farm:${runtime.settings.id}"] ?: continue
            val shared by lazy(LazyThreadSafetyMode.NONE) { candidates(runtime) }
            for (key in participants) {
                val player = Bukkit.getPlayer(key.playerId) ?: continue
                val at = player.location
                if (!eligible(player, runtime, at)) continue
                val carrying = carrying(player, runtime)
                val target = destination(player, runtime, at, carrying) { shared } ?: continue
                if (!runtime.region.contains(target)) continue
                if (runtime.state.incidentType == FarmIncidentType.MARKET &&
                    runtime.state.specialIncident?.marketAccepted == true) market.remember(runtime, target)
                val view = View(player.uniqueId, runtime, at, target, carrying)
                views += view
                show(player, view, expected)
            }
        }
    }

    /** Reuse a saved target until a personal action changes it. Field scans stay on the HUD pass. */
    fun refresh() {
        if (views.isEmpty()) return
        val updated = mutableSetOf<ActivityBarKey>()
        views.removeIf { view ->
            val runtime = view.runtime
            if (!view.current()) return@removeIf true
            val player = Bukkit.getPlayer(view.playerId) ?: return@removeIf true
            val at = player.location
            if (!eligible(player, runtime, at)) return@removeIf true
            val carrying = carrying(player, runtime)
            val moving = runtime.state.phase == FarmPhase.CARE && runtime.state.careType == FarmCareType.SEEDER
            val target = if (moving || carrying != view.carrying) {
                view.carrying = carrying
                destination(player, runtime, at, carrying) { candidates(runtime) }
                    ?.takeIf(runtime.region::contains) ?: return@removeIf true
            } else view.target
            if (view.origin.yaw != at.yaw || view.origin.distanceSquared(at) != 0.0 || view.target != target) {
                view.origin = at
                view.target = target
                show(player, view, updated)
            }
            false
        }
    }

    private fun eligible(player: Player, runtime: FarmRuntime, at: Location): Boolean =
        player.isOnline && runtime.region.contains(at) && !access.isAdminEditing(player) &&
            access.hasAccess(player, runtime.settings.permission)

    private fun show(player: Player, view: View, expected: MutableSet<ActivityBarKey>) {
        audience.updateBar(
            player, "farm-compass:${view.runtime.settings.id}", render(view.origin, view.target),
            1f, BossBar.Color.WHITE, expected,
        )
    }

    private fun carrying(player: Player, runtime: FarmRuntime): Boolean = when (runtime.state.phase) {
        FarmPhase.CARE -> runtime.state.careType == FarmCareType.POLLINATION && care.hasPollen(player, runtime)
        FarmPhase.DELIVERY -> delivery.isCarrying(runtime.settings.id, player.uniqueId)
        else -> false
    }

    private inline fun destination(
        player: Player, runtime: FarmRuntime, at: Location, carrying: Boolean, shared: () -> List<Location>,
    ): Location? {
        val state = runtime.state
        if (state.phase == FarmPhase.CARE) {
            if (state.careType == FarmCareType.SEEDER) return care.seederDestination(runtime, player)
            if (state.careType == FarmCareType.POLLINATION && !carrying) {
                return state.careTargets.firstOrNull { it.role == FarmCareRole.HIVE }?.position?.inZone(runtime)
            }
        }
        if (state.phase == FarmPhase.DELIVERY && carrying) {
            return points.resolve(runtime, FarmPointKind.RECEIVING).inZone(runtime)
        }
        return shared().minByOrNull(at::distanceSquared)
    }

    /** One bounded selection per zone per second, independent of the number of participants. */
    private fun candidates(runtime: FarmRuntime): List<Location> {
        val state = runtime.state
        return when (state.phase) {
            FarmPhase.DELIVERY -> delivery.uncarriedLocations(runtime).filter(runtime.region::contains)
            FarmPhase.CARE -> if (state.careType == FarmCareType.POLLINATION) {
                state.careTargets.mapNotNull { target ->
                    if (target.complete || target.role != FarmCareRole.FLOWER_PATCH) return@mapNotNull null
                    target.position.inZone(runtime)?.takeIf { FarmSurfacePolicy.isSurfaceSpawn(it, passability) }
                }
            } else emptyList()
            FarmPhase.INCIDENT -> incidentTargets(runtime, state.specialIncident ?: return emptyList())
            else -> emptyList()
        }
    }

    private fun incidentTargets(runtime: FarmRuntime, event: FarmSpecialIncidentState): List<Location> {
        val state = runtime.state
        return when (state.incidentType) {
            FarmIncidentType.GIANT_CROP -> giantTargets(runtime, event)
            FarmIncidentType.CHANNELS -> event.points.mapIndexedNotNull { index, point ->
                if (index in event.solution) return@mapIndexedNotNull null
                val target = point.inZone(runtime) ?: return@mapIndexedNotNull null
                if (!target.world.isChunkLoaded(target.blockX shr 4, target.blockZ shr 4)) return@mapIndexedNotNull null
                val soil = target.block.getRelative(BlockFace.DOWN)
                target.takeIf { soil.type == Material.DIRT && FarmSurfacePolicy.isOutdoorBed(soil) }
            }
            FarmIncidentType.NIGHT_SHIFT -> FarmNightShiftEffects.targets(runtime, event)
            FarmIncidentType.MARKET -> if (!event.marketAccepted) {
                listOfNotNull(points.resolve(runtime, FarmPointKind.CUSTOMER).inZone(runtime))
            } else market.targets(runtime)
            else -> emptyList()
        }
    }

    private fun giantTargets(runtime: FarmRuntime, event: FarmSpecialIncidentState): List<Location> {
        val state = runtime.state
        if (state.incidentProgress >= state.incidentRequired) return emptyList()
        val crop = event.crop?.takeIf(FarmGiantCropBlueprint::supports) ?: return emptyList()
        val anchor = event.points.firstOrNull()?.inZone(runtime) ?: return emptyList()
        val world = runtime.region.world
        val remaining = special.giantTargets(runtime).mapNotNull { cell ->
            if (cell.world != world.name) return@mapNotNull null
            Location(world, cell.x + 0.5, cell.y + 0.5, cell.z + 0.5).takeIf(runtime.region::contains)
        }
        if (remaining.isNotEmpty()) return remaining
        // Approaching a distant sculpture must work before its first display chunk is in memory.
        val unloaded = FarmGiantCropBlueprint.voxels(crop).any { voxel ->
            !world.isChunkLoaded((anchor.blockX + voxel.dx) shr 4, (anchor.blockZ + voxel.dz) shr 4)
        }
        return if (unloaded) listOf(anchor) else emptyList()
    }

    private fun FarmPointPosition.inZone(runtime: FarmRuntime): Location? =
        if (world == runtime.region.world.name) Location(runtime.region.world, x, y, z).takeIf(runtime.region::contains)
        else null

    private companion object {
        const val GOLD = 0xffcf70

        fun render(at: Location, target: Location): Component {
            val dx = target.x - at.x
            val dz = target.z - at.z
            val horizontal = dx * dx + dz * dz
            val overhead = horizontal < 2.25 && target.y - at.y > 2.0
            val bearing = if (overhead || horizontal < 0.000001) at.yaw.toDouble() else Math.toDegrees(atan2(-dx, dz))
            val marker = if (overhead) "↑" else "♧"
            val distance = at.distance(target).roundToInt().toString()
            val strip = CompassStrip.render(at.yaw, bearing, marker, GOLD)
            // Vanilla digits advance six pixels and spaces four. Balance the range across the crosshair.
            val left = " ".repeat(1 + (distance.length * 3 + 1) / 2)
            return Component.text(left).append(strip)
                .append(Component.text(" $distance", TextColor.color(GOLD)))
        }
    }
}
