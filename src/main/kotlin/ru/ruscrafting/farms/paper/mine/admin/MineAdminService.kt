package ru.ruscrafting.farms.paper.mine.admin

import org.bukkit.entity.Player
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.paper.mine.MineRuntimeRegistry
import ru.ruscrafting.farms.paper.mine.extraction.MineExtractionController
import ru.ruscrafting.farms.paper.mine.incident.MineIncidentScheduler
import ru.ruscrafting.farms.paper.mine.incident.MineIncidentSet
import ru.ruscrafting.farms.paper.mine.incident.MineIncidentPlacementReport
import ru.ruscrafting.farms.paper.mine.index.MineBlockIndex
import ru.ruscrafting.farms.paper.mine.index.MineChunkTicket
import ru.ruscrafting.farms.paper.mine.index.MineIndexDefinition
import ru.ruscrafting.farms.paper.mine.index.MineReindexJob
import ru.ruscrafting.farms.paper.mine.prospecting.MineProspectingController
import ru.ruscrafting.farms.paper.worksite.WorksiteAdminHandler
import ru.ruscrafting.farms.paper.worksite.WorksiteAdminReindexTick
import ru.ruscrafting.farms.paper.worksite.WorksiteAdminStatus
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import java.util.logging.Level

internal typealias MineAdminStatus = WorksiteAdminStatus

/** Typed admin boundary; callers never access the runtime collection directly. */
internal class MineAdminService(
    private val registry: MineRuntimeRegistry,
    private val index: MineBlockIndex,
    private val tickets: MineChunkTicket,
    private val prospecting: MineProspectingController,
    private val extraction: MineExtractionController,
    private val incidents: MineIncidentScheduler,
    private val incidentSet: MineIncidentSet,
    private val state: WorksiteStatePort,
) : WorksiteAdminHandler {
    private val reindexes = mutableMapOf<String, MineReindexJob>()
    private val reindexProgress = mutableMapOf<String, Int>()
    private val reindexFailures = mutableMapOf<String, Int>()
    private var reindexCursor = 0
    override val kind: ActivityKind = ActivityKind.MINE

    override fun zoneIds(): List<String> = registry.snapshot().map { it.settings.id }.sorted()
    override fun incidentIds(): List<String> = MineIncidentScheduler.SUPPORTED_TYPES.map(Enum<*>::name)
    fun incidentDiagnostics(zoneId: String): List<MineIncidentPlacementReport> =
        registry.byId(zoneId)?.let(incidents::diagnostics).orEmpty()
    fun incidentDiagnostics(zoneId: String, type: MineIncidentType): MineIncidentPlacementReport? =
        registry.byId(zoneId)?.let { incidents.diagnostics(it, type) }

    override fun status(zoneId: String): MineAdminStatus? = registry.byId(zoneId)?.let { runtime ->
        MineAdminStatus(
            kind, zoneId, runtime.state.phase.name, runtime.state.sequence, runtime.state.incident?.type?.name,
            runtime.state.objective,
            extraction.routeFor(runtime)?.let { route -> (0..route.finalIndex).map(route::sample) }.orEmpty(),
        )
    }

    override fun start(zoneId: String, player: Player): Boolean =
        registry.byId(zoneId)?.takeIf { it.state.phase == ru.ruscrafting.farms.domain.MinePhase.IDLE }
            ?.let { prospecting.adminStart(it, player) } == true

    override fun forceIncident(zoneId: String, incidentId: String, now: Long): Boolean =
        MineIncidentType.entries.firstOrNull { it.name.equals(incidentId, ignoreCase = true) }
            ?.let { forceIncident(zoneId, it, now) } == true

    fun forceIncident(zoneId: String, type: MineIncidentType, now: Long): Boolean {
        val runtime = registry.byId(zoneId) ?: return false
        return incidentSet.forceAdmin(runtime, type, now)
    }

    override fun forceIncidentAsync(zoneId: String, incidentId: String, now: Long): java.util.concurrent.CompletableFuture<Boolean> {
        val type = MineIncidentType.entries.firstOrNull { it.name.equals(incidentId, ignoreCase = true) }
            ?: return java.util.concurrent.CompletableFuture.completedFuture(false)
        val runtime = registry.byId(zoneId) ?: return java.util.concurrent.CompletableFuture.completedFuture(false)
        return incidentSet.forceAdminAsync(runtime, type, now)
    }

    override fun startReindex(zoneId: String): Boolean {
        if (zoneId in reindexes) return false
        val runtime = registry.byId(zoneId) ?: return false
        val phase = runtime.state.phase
        if (phase != ru.ruscrafting.farms.domain.MinePhase.IDLE &&
            !(runtime.settings.miningOnly && (phase == ru.ruscrafting.farms.domain.MinePhase.MINING ||
                phase == ru.ruscrafting.farms.domain.MinePhase.EXTRACTION && runtime.state.incident == null))) return false
        reindexes[zoneId] = reindexJob(runtime)
        reindexFailures.remove(zoneId)
        reindexProgress[zoneId] = 0
        state.log(Level.INFO, "Mine reindex started zone=$zoneId phase=$phase bounds=${runtime.region.bounds} volume=${runtime.region.bounds.volume}")
        return true
    }

    private fun reindexJob(runtime: ru.ruscrafting.farms.paper.mine.MineRuntime): MineReindexJob = MineReindexJob(
            MineIndexDefinition(
                runtime.settings.id,
                runtime.region,
                runtime.mineableMaterials,
                runtime.railMaterials,
            ),
            index,
            tickets,
        )

    override fun tickReindex(zoneId: String, budget: Int): WorksiteAdminReindexTick? {
        val job = reindexes[zoneId] ?: return null
        val tick = try {
            job.tick(budget)
        } catch (failure: Throwable) {
            reindexes.remove(zoneId)
            reindexProgress.remove(zoneId)
            val attempt = reindexFailures.getOrDefault(zoneId, 0) + 1
            val runtime = registry.byId(zoneId)
            if (runtime != null && attempt <= MAX_REINDEX_RETRIES) {
                reindexFailures[zoneId] = attempt
                reindexes[zoneId] = reindexJob(runtime)
                reindexProgress[zoneId] = 0
                state.log(
                    Level.WARNING,
                    "Mine reindex failed zone=$zoneId budget=$budget retry=$attempt/$MAX_REINDEX_RETRIES",
                    failure,
                )
            } else {
                reindexFailures.remove(zoneId)
                state.log(Level.SEVERE, "Mine reindex failed permanently zone=$zoneId budget=$budget", failure)
            }
            throw failure
        }.also {
            if (it.finished) {
                extraction.invalidateRoute(zoneId)
                reindexes.remove(zoneId)
                reindexProgress.remove(zoneId)
                reindexFailures.remove(zoneId)
                state.log(Level.INFO, "Mine reindex completed zone=$zoneId scanned=${it.scannedBlocks} indexed=${it.indexedTargets}")
            } else {
                val total = registry.byId(zoneId)?.region?.bounds?.volume ?: 0L
                val percent = if (total == 0L) 0 else ((it.scannedBlocks * 100L) / total).toInt().coerceIn(0, 99)
                val bucket = percent / 10
                if (bucket > reindexProgress.getOrDefault(zoneId, 0)) {
                    reindexProgress[zoneId] = bucket
                    state.log(Level.INFO, "Mine reindex progress zone=$zoneId scanned=${it.scannedBlocks}/$total " +
                        "percent=$percent indexed=${it.indexedTargets} budget=$budget")
                }
            }
        }
        return WorksiteAdminReindexTick(tick.finished, tick.scannedBlocks, tick.indexedTargets)
    }

    override fun cancelReindex(zoneId: String): Boolean = reindexes.remove(zoneId)?.let {
        it.cancel()
        reindexProgress.remove(zoneId)
        reindexFailures.remove(zoneId)
        state.log(Level.INFO, "Mine reindex cancelled zone=$zoneId")
        true
    } == true

    fun tickReindexes(blockBudget: Int) {
        val zones = reindexes.keys.toList()
        if (zones.isEmpty()) { reindexCursor = 0; return }
        val current = Math.floorMod(reindexCursor, zones.size)
        reindexCursor = (current + 1) % zones.size
        tickReindex(zones[current], blockBudget)
    }

    fun cleanup() {
        if (reindexes.isNotEmpty()) state.log(Level.INFO, "Mine reindex cleanup zones=${reindexes.keys.sorted()}")
        reindexes.values.forEach(MineReindexJob::cancel)
        reindexes.clear()
        reindexProgress.clear()
        reindexFailures.clear()
    }

    private companion object {
        const val MAX_REINDEX_RETRIES = 3
    }
}
