package ru.ruscrafting.farms.paper.mine.working

import org.bukkit.Location
import org.bukkit.Material
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.MineWorkingPlacement
import ru.ruscrafting.farms.domain.placement.WorksitePlacementPlanner
import ru.ruscrafting.farms.domain.placement.toPlacementPoint
import ru.ruscrafting.farms.domain.worksite.WorksiteDeterministicSeed
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.expedition.MineExpeditionPortalPolicy
import ru.ruscrafting.farms.paper.mine.incident.MineIncidentPlacementReport
import ru.ruscrafting.farms.paper.mine.index.MineBlockIndex
import ru.ruscrafting.farms.paper.mine.lift.MineLiftAccess
import ru.ruscrafting.farms.paper.worksite.WorksiteAsyncBlockScanner
import ru.ruscrafting.farms.paper.worksite.WorksiteChunkCoordinate
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import java.util.concurrent.CompletableFuture
import java.util.logging.Level
import kotlin.math.abs

/** Indexed floor candidates -> bounded snapshots -> background geometry -> final live validation. */
internal class MineWorkingPlacementService(
    private val index: MineBlockIndex,
    private val scanner: WorksiteAsyncBlockScanner,
    private val lift: MineLiftAccess?,
    private val state: WorksiteStatePort,
    private val points: ru.ruscrafting.farms.paper.mine.point.MinePointService? = null,
    private val tasks: WorksiteTaskPort? = null,
) {
    private inner class Search(runtime: MineRuntime, val type: MineIncidentType) {
        val attempt = MineWorkingAttempt(runtime)
        private val configured = points?.snapshot()

        fun current(runtime: MineRuntime): Boolean =
            attempt.current(runtime) && points?.snapshot() === configured && canSearch(runtime)
    }

    private data class Outcome(
        val search: Search,
        val report: MineIncidentPlacementReport,
        val retryAt: Long,
    )
    private val pending = mutableMapOf<String, Search>()
    private val outcomes = mutableMapOf<Pair<String, MineIncidentType>, Outcome>()

    fun search(runtime: MineRuntime, type: MineIncidentType, now: Long, complete: (MineWorkingPlacement) -> Unit): Boolean {
        val zone = runtime.settings.id
        val key = zone to type
        if (pending[zone]?.current(runtime) == true) return true
        pending.remove(zone)
        if (!canSearch(runtime) || !runtime.allowsOrderIncident(type)) return false
        val prior = outcomes[key]?.takeIf { it.search.current(runtime) }
        if (prior != null && now < prior.retryAt) return false
        outcomes.remove(key)
        val search = Search(runtime, type)
        val attempt = search.attempt
        val world = runtime.region.world
        val floors = lift?.floors().orEmpty().filter { it.exit.world === world }
        val seed = WorksiteDeterministicSeed.derive(attempt.sequence, type.name.hashCode().toLong() + attempt.cursor)
        val authored = points?.workingPlacements(runtime).orEmpty().mapNotNull { (id, point) ->
            if (point.world != world.name || lift?.excludesEvent(org.bukkit.Location(world, point.x, point.y, point.z)) == true) return@mapNotNull null
            val floor = attempt.floor?.id ?: floors.minByOrNull { abs(it.exit.y - point.y) }?.id ?: id
            point.workingPlacement(floor, layoutSeed = seed).takeIf(attempt::accepts)
        }
        val candidates = WorksitePlacementPlanner.seededOrder(authored, seed) { it.entrance.toPlacementPoint() }
        if (candidates.isEmpty()) {
            outcomes[key] = Outcome(search, MineIncidentPlacementReport(type, 1, 0, 0,
                mapOf("working_points_missing" to 1)), now + RETRY_MILLIS)
            return false
        }
        val bounds = runtime.region.bounds
        val exits = floors.map { WorksitePosition(world.name, it.exit.blockX, it.exit.blockY, it.exit.blockZ) }
        val coordinates = { candidates.flatMap { candidate ->
            val end = candidate.position(0, 0, FOOTPRINT_RADIUS)
            val minX = minOf(candidate.entrance.x, end.x) - FOOTPRINT_RADIUS / 2
            val maxX = maxOf(candidate.entrance.x, end.x) + FOOTPRINT_RADIUS / 2
            val minZ = minOf(candidate.entrance.z, end.z) - FOOTPRINT_RADIUS / 2
            val maxZ = maxOf(candidate.entrance.z, end.z) + FOOTPRINT_RADIUS / 2
            buildList { for (x in (minX shr 4)..(maxX shr 4)) for (z in (minZ shr 4)..(maxZ shr 4)) {
                add(WorksiteChunkCoordinate(x, z))
            } }
        }.distinct() }
        pending[zone] = search
        fun current(): Boolean {
            if (pending[zone] !== search) return false
            if (search.current(runtime)) return true
            pending.remove(zone, search)
            return false
        }
        fun finish(chosen: MineWorkingPlan?, selected: Int, considered: Int, rejected: Map<String, Int>) {
            if (!current()) return
            pending.remove(zone, search)
            val usable = chosen?.takeUnless { obsolete(runtime, it.placement) }
            val reasons = if (usable == null && selected > 0) rejected + ("live_placement_changed" to selected) else rejected
            val report = MineIncidentPlacementReport(type, 1, if (usable == null) 0 else 1, considered, reasons)
            // Even a suitable room can go cold or be claimed by recovery during the final capture.
            outcomes[key] = Outcome(search, report, now + RETRY_MILLIS)
            if (usable != null) complete(usable.placement)
        }
        fun occupied(plan: MineWorkingPlan): Boolean = world.players.any { player ->
            val location = player.location
            val base = plan.entrance.y
            location.blockY in base..base + MineWorkingLayout.maxHeight(type, plan.placement) &&
                WorksitePosition(world.name, location.blockX, base + 1, location.blockZ) in plan.blocks
        }
        val submitted = scanner.submit(world, coordinates, ::current, plan = { snapshot ->
            val rejected = linkedMapOf<String, Int>()
            val selected = mutableListOf<MineWorkingPlan>()
            var considered = 0
            for (candidate in candidates) {
                considered++
                val plan = MineWorkingLayout.plan(type, candidate)
                val reason = when {
                    !bounds.contains(candidate.entrance.x, candidate.entrance.y, candidate.entrance.z) -> "entrance_outside_region"
                    attempt.floor?.fits(type, candidate) == false -> "entrance_outside_region"
                    plan.blocks.keys.any { block -> exits.any { exit ->
                        abs(block.y - exit.y) <= 5 && abs(block.x - exit.x) <= 6 && abs(block.z - exit.z) <= 6
                    } } -> "lift_clearance"
                    else -> MineWorkingPlanner.rejection(plan, snapshot::type)
                }
                if (reason == null) {
                    selected += plan
                    if (selected.size == MAX_FINALISTS) break
                } else rejected[reason] = rejected.getOrDefault(reason, 0) + 1
            }
            Triple(selected.toList(), considered, rejected.toMap())
        }, complete = { result ->
            if (!current()) return@submit
            result.fold(onSuccess = { (selected, considered, rejected) ->
                if (tasks == null) {
                    val chosen = selected.firstOrNull { plan ->
                        !occupied(plan) && plan.blocks.keys.none { p ->
                            lift?.excludesEvent(org.bukkit.Location(world, p.x + .5, p.y + .5, p.z + .5)) == true
                        } && MineWorkingPlanner.rejection(plan) { position ->
                            if (!world.isChunkLoaded(position.x shr 4, position.z shr 4)) null
                            else world.getBlockAt(position.x, position.y, position.z).type
                        } == null
                    }
                    finish(chosen, selected.size, considered, rejected)
                } else {
                    val token = tasks.lifecycleToken()
                    fun validate(index: Int): CompletableFuture<MineWorkingPlan?> {
                        val candidate = selected.getOrNull(index) ?: return CompletableFuture.completedFuture(null)
                        val placement = candidate.placement
                        if (occupied(candidate)) return validate(index + 1)
                        return tasks.compute {
                            linkedSetOf<WorksitePosition>().apply {
                                addAll(candidate.blocks.keys)
                                val surface = placement.position(0, 0, -1)
                                add(surface)
                                (1..3).forEach { add(surface.copy(y = surface.y + it)) }
                            }.iterator()
                        }.thenCompose { positions -> tasks.callSync(token) {
                            val types = mutableMapOf<WorksitePosition, Material>()
                            var rejectedLive = false
                            tasks.capture(token, ::current) {
                                if (positions.hasNext()) {
                                    val p = positions.next()
                                    if (!world.isChunkLoaded(p.x shr 4, p.z shr 4) ||
                                        lift?.excludesEvent(org.bukkit.Location(world, p.x + .5, p.y + .5, p.z + .5)) == true) rejectedLive = true
                                    else types[p] = world.getBlockAt(p.x, p.y, p.z).type
                                }
                                !positions.hasNext()
                            }.thenCompose { tasks.compute { !rejectedLive && MineWorkingPlanner.rejection(candidate) { types[it] } == null } }
                        }.thenCompose { it } }.thenCompose { valid -> tasks.callSync(token) {
                            if (valid) CompletableFuture.completedFuture(candidate) else validate(index + 1)
                        }.thenCompose { it } }
                    }
                    validate(0).whenComplete { chosen, failure -> tasks.callSync(token) {
                        if (!current()) return@callSync
                        if (failure != null) state.log(Level.WARNING, "Mine live placement validation failed zone=$zone type=$type", failure)
                        finish(chosen.takeIf { failure == null }, selected.size, considered, rejected)
                    } }
                }
            }, onFailure = { failure ->
                finish(null, 0, 0, mapOf("search_pending" to 1))
                state.log(Level.WARNING, "Mine working planning failed zone=$zone type=$type", failure)
            })
        })
        if (!submitted) pending.remove(zone, search)
        return submitted
    }

    private fun canSearch(runtime: MineRuntime) =
        runtime.state.incident == null && runtime.state.phase in PREPARATION_PHASES

    /** A restored working extends outside the zone. Match the authored entrance, not the next shift. */
    fun blockedEntrance(runtime: MineRuntime, at: Location): Location? {
        val world = runtime.region.world
        if (at.world !== world || !world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4) ||
            at.blockY !in world.minHeight until world.maxHeight - 1) return null
        if (!at.block.type.isOccluding && !at.block.getRelative(0, 1, 0).type.isOccluding) return null
        for ((key, point) in points?.workingPlacements(runtime).orEmpty()) {
            if (point.world != world.name) continue
            val placement = point.workingPlacement(key)
            val height = MineWorkingLayout.maxHeight(MineIncidentType.TUNNEL_DRIVE, placement)
            if (at.blockY - placement.entrance.y !in 1..height) continue
            val (side, forward) = MineDriveLayout.local(placement, at.blockX + .5, at.blockZ + .5)
            if (abs(side) > MineDriveLayout.HALF_WIDTH || forward !in 0.0..MineDriveLayout.RAIL_LENGTH.toDouble()) continue
            return placement.position(0, 1, -1).location(world).apply { yaw = point.yaw }
        }
        return null
    }

    fun safeReturn(runtime: MineRuntime, surface: Location): Location? {
        if (MineExpeditionPortalPolicy.safeArrival(surface)) return surface
        return lift?.floors()?.firstOrNull {
            it.exit.world === surface.world && it.exit.blockY == surface.blockY && runtime.region.contains(it.exit) &&
                MineExpeditionPortalPolicy.safeArrival(it.exit)
        }?.exit?.clone()
    }

    fun obsolete(runtime: MineRuntime, placement: MineWorkingPlacement): Boolean =
        points != null && points.workingPlacements(runtime).values.none {
            it.workingPlacement(placement.floorId, placement.layoutSeed) == placement
        }

    fun searching(runtime: MineRuntime, type: MineIncidentType): Boolean =
        pending[runtime.settings.id]?.let { it.type == type && it.current(runtime) } == true

    fun diagnostics(runtime: MineRuntime, type: MineIncidentType): MineIncidentPlacementReport {
        val zone = runtime.settings.id
        val searching = searching(runtime, type)
        if (searching) return MineIncidentPlacementReport(type, 1, 0, 0, mapOf("search_pending" to 1))
        return outcomes[zone to type]?.takeIf { it.search.current(runtime) }?.report
            ?: MineIncidentPlacementReport(type, 1, 0, 0, mapOf("not_searched" to 1))
    }

    /** A cold chunk, a player in the working or a changing scene does not exhaust the slot. */
    fun rejected(runtime: MineRuntime, type: MineIncidentType): Boolean {
        val result = outcomes[runtime.settings.id to type]?.takeIf { it.search.current(runtime) }?.report ?: return false
        return result.usable == 0 && result.rejected.isNotEmpty() &&
            result.rejected.keys.none { it.startsWith("unknown_") || it == "live_placement_changed" || it == "search_pending" }
    }

    fun cancel(zone: String) { pending.remove(zone); outcomes.keys.removeIf { it.first == zone } }
    fun clear() { pending.clear(); outcomes.clear() }

    companion object {
        private val PREPARATION_PHASES = setOf(MinePhase.PROSPECTING, MinePhase.MINING, MinePhase.LOADING, MinePhase.EXTRACTION)

        /** Retry scans advance through the whole indexed floor, not the same unlucky prefix. */
        internal fun <T> page(values: List<T>, page: Int, limit: Int): List<T> {
            if (values.size <= limit) return values
            val start = Math.floorMod(page.toLong() * limit, values.size.toLong()).toInt()
            return List(limit) { values[(start + it) % values.size] }
        }

        const val MAX_ANCHORS = 512
        const val MAX_FINALISTS = 2
        const val FOOTPRINT_RADIUS = 46
        const val RETRY_MILLIS = 10_000L
    }
}
