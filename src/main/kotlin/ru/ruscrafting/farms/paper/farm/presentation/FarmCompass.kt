package ru.ruscrafting.farms.paper.farm.presentation

import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.format.TextColor
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.entity.Player
import ru.arc.dungeons.api.CompassStrip
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ActivityBarKey
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/** The HUD owns bar lifetime. Between its passes a turn only reprojects an in-memory selection. */
internal class FarmCompass(
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val targets: FarmGuidanceTargets,
) {
    private class View(
        val playerId: UUID,
        val runtime: FarmRuntime,
        var origin: Location,
        var shared: List<FarmGuide>,
        var personal: List<FarmGuide>,
        var carrying: Boolean,
    ) {
        var shift: FarmShiftState = runtime.state
        var dirty = false
        var pins = emptyList<FarmGuide>()

        fun current(): Boolean {
            val state = runtime.state
            return state.sequence == shift.sequence && state.placementSequence == shift.placementSequence &&
                state.phase == shift.phase && state.careType == shift.careType && state.incidentType == shift.incidentType &&
                state.specialIncident?.marketAccepted == shift.specialIncident?.marketAccepted
        }

        fun changed(): Boolean {
            val state = runtime.state
            return state.careTargets !== shift.careTargets || state.specialIncident !== shift.specialIncident ||
                state.specialDamagedCrops !== shift.specialDamagedCrops || state.pestNests !== shift.pestNests ||
                state.tilledPlots !== shift.tilledPlots || state.plantedPlots !== shift.plantedPlots ||
                state.droughtPlots !== shift.droughtPlots || state.deliveredCrates !== shift.deliveredCrates ||
                state.phase == FarmPhase.HARVESTING && state.progress !== shift.progress ||
                state.incidentType == FarmIncidentType.MARKET && state.incidentProgress != shift.incidentProgress
        }
    }

    private val views = mutableListOf<View>()

    fun clear() = views.clear()

    fun update(runtimes: Collection<FarmRuntime>, expected: MutableSet<ActivityBarKey>) {
        clear()
        val viewers = expected.groupBy { it.runtimeKey }
        for (runtime in runtimes) {
            targets.harvest.clearInactive(runtime)
            // An idle farm has landmarks but no shift bar yet. Active shifts still follow the HUD audience.
            val participants = if (runtime.state.phase == FarmPhase.IDLE) audience.players(runtime.region)
                else viewers["farm:${runtime.settings.id}"]?.mapNotNull { Bukkit.getPlayer(it.playerId) } ?: continue
            val shared by lazy(LazyThreadSafetyMode.NONE) { targets.shared(runtime) }
            for (player in participants) {
                val at = player.location
                if (!eligible(player, runtime, at)) continue
                val carrying = targets.carrying(runtime, player)
                val personal = targets.personal(runtime, player, carrying, shared)
                val view = View(player.uniqueId, runtime, at, shared, personal, carrying)
                views += view
                select(view)
                show(player, view, expected)
            }
        }
    }

    /** The ten-tick scene pass also sees moving creatures, harvested crops and removed sculpture blocks. */
    fun refreshTargets(runtime: FarmRuntime, shared: List<FarmGuide>) {
        for (view in views) if (view.runtime === runtime && view.current()) {
            view.shared = shared
            view.dirty = true
        }
    }

    fun refresh() {
        if (views.isEmpty()) return
        val updated = mutableSetOf<ActivityBarKey>()
        val changed = mutableMapOf<String, List<FarmGuide>>()
        views.removeIf { view ->
            val runtime = view.runtime
            if (!view.current()) return@removeIf true
            val player = Bukkit.getPlayer(view.playerId) ?: return@removeIf true
            val at = player.location
            if (!eligible(player, runtime, at)) return@removeIf true
            val carrying = targets.carrying(runtime, player)
            val moving = runtime.state.phase == FarmPhase.CARE && runtime.state.careType == FarmCareType.SEEDER
            if (view.changed() && !moving) {
                view.shared = changed.getOrPut(runtime.settings.id) { targets.shared(runtime) }
                view.dirty = true
            }
            view.shift = runtime.state
            val personal = if (moving || view.dirty || carrying != view.carrying) {
                targets.personal(runtime, player, carrying, view.shared)
            } else view.personal
            view.dirty = false
            view.carrying = carrying
            val moved = view.origin.distanceSquared(at) != 0.0
            val retarget = moved || personal != view.personal
            if (view.origin.yaw != at.yaw || retarget) {
                view.origin = at
                view.personal = personal
                if (retarget) select(view)
                show(player, view, updated)
            }
            false
        }
    }

    private fun eligible(player: Player, runtime: FarmRuntime, at: Location): Boolean =
        player.isOnline && runtime.region.contains(at) && !access.isAdminEditing(player) &&
            access.hasAccess(player, runtime.settings.permission) && !targets.underground(runtime, player)

    private fun select(view: View) {
        val state = view.runtime.state
        val at = view.origin
        val candidates = if (state.incidentType == FarmIncidentType.PESTS && state.pestNests.isNotEmpty())
            view.personal.filterNot { it.farOnly }.ifEmpty { view.personal } else view.personal
        val nearest = candidates.minByOrNull { at.distanceSquared(it.at) }
        if (nearest == null) {
            view.pins = emptyList()
            return
        }
        if (state.phase == FarmPhase.HARVESTING) targets.harvest.remember(view.runtime, nearest.at)
        if (state.incidentType == FarmIncidentType.MARKET && state.specialIncident?.marketAccepted == true) {
            targets.harvest.market.remember(view.runtime, nearest.at)
        }
        // Every voxel belongs to one sculpture. Don't carpet the strip with its individual leaves.
        if (candidates.size == 1 || state.incidentType == FarmIncidentType.GIANT_CROP) {
            view.pins = listOf(nearest)
            return
        }
        val pins = mutableListOf(nearest)
        // Hundreds of ripe beds can be in view. Keep the closest choice per 15° sector,
        // so a dense row on one side can't occupy the entire compass or force a full sort.
        val bearings = arrayOfNulls<FarmGuide>(24)
        for (other in candidates) {
            if (other.at.distanceSquared(nearest.at) < 9.0) continue
            val angle = atan2(other.at.z - at.z, other.at.x - at.x)
            val index = Math.floorMod((angle * 12.0 / Math.PI).roundToInt(), bearings.size)
            val previous = bearings[index]
            if (previous == null || at.distanceSquared(previous.at) > at.distanceSquared(other.at)) bearings[index] = other
        }
        for (other in bearings.filterNotNull().sortedBy { at.distanceSquared(it.at) }) {
            if (pins.all { it.at.distanceSquared(other.at) >= 9.0 }) pins += other
            if (pins.size == 8) break
        }
        view.pins = pins
    }

    private fun show(player: Player, view: View, expected: MutableSet<ActivityBarKey>) {
        if (view.pins.isEmpty()) return
        audience.updateBar(
            player, "farm-compass:${view.runtime.settings.id}", render(view.origin, view.pins),
            1f, BossBar.Color.WHITE, expected,
        )
    }

    private fun render(at: Location, pins: List<FarmGuide>): Component {
        val nearest = pins.first()
        val distance = at.distance(nearest.at).roundToInt().toString()
        val selected = mutableListOf<CompassStrip.Marker>()
        val cells = mutableListOf<Int>()
        val edge = CompassStrip.WIDTH / 2
        for (pin in pins) {
            val dx = pin.at.x - at.x
            val dz = pin.at.z - at.z
            val dy = pin.at.y - at.y
            val horizontal = dx * dx + dz * dz
            val aboveOrBelow = horizontal < 2.25 && abs(dy) > 2.0
            val underfoot = horizontal < .36
            val bearing = if (aboveOrBelow || underfoot) at.yaw.toDouble() else Math.toDegrees(atan2(-dx, dz))
            val delta = ((bearing - at.yaw) % 360.0 + 540.0) % 360.0 - 180.0
            val cell = delta.roundToInt().coerceIn(-edge, edge)
            if (cells.any { abs(it - cell) < 5 }) continue
            val glyph = when {
                delta < -edge -> "←"
                delta > edge -> "→"
                aboveOrBelow -> if (dy > 0) "↑" else "↓"
                underfoot -> "○"
                selected.isNotEmpty() && pin.glyph == nearest.glyph -> "○"
                else -> pin.glyph
            }
            selected += CompassStrip.Marker(at.yaw + delta.coerceIn(-edge.toDouble(), edge.toDouble()),
                glyph, pin.color.asRGB())
            cells += cell
            if (selected.size == 5) break
        }
        val primary = selected.first()
        val strip = if (selected.size == 1) {
            CompassStrip.render(at.yaw, primary.bearingDegrees(), primary.glyph(), primary.colorRgb())
        } else compact(CompassStrip.render(at.yaw, selected))
        val left = " ".repeat(1 + (distance.length * 3 + 1) / 2)
        return Component.text(left).append(strip)
            .append(Component.text(" $distance", TextColor.color(nearest.color.asRGB())))
    }

    /** The API's multi-marker fallback has 73 cells. Only shrink blank runs, preserving the pack argument. */
    private fun compact(strip: Component): Component {
        val themed = strip as? TranslatableComponent ?: return strip
        val fallback = themed.arguments().first().value() as Component
        val compact = fallback.children(fallback.children().map { child ->
            if (child is TextComponent && child.content().isBlank()) {
                child.content(" ".repeat((child.content().length * 3 + 2) / 4))
            } else child
        })
        return themed.arguments(compact, themed.arguments()[1].value() as Component)
    }
}
