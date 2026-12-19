package ru.ruscrafting.farms.paper.mine.incident

import org.bukkit.Material
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.index.MineAnchorRole
import ru.ruscrafting.farms.paper.mine.index.MineBlockIndex
import ru.ruscrafting.farms.paper.mine.incident.entity.hasMineObjectiveMarkerSpace

/** Indexed candidates are validated ahead of requests, in small server-thread slices. */
internal class MineIncidentCandidateStock(private val index: MineBlockIndex) {
    private class Pool(var source: Iterator<WorksitePosition?>? = null,
        var refreshAt: Long = 0, val ready: LinkedHashSet<WorksitePosition> = linkedSetOf(),
        var considered: Int = 0, var rejected: Int = 0)
    private val pools = mutableMapOf<Pair<String, MineIncidentType>, Pool>()
    private var lane = 0

    fun prewarm(runtime: MineRuntime, now: Long) {
        val type = TYPES[lane]
        lane = (lane + 1) % TYPES.size
        val flooding = type == MineIncidentType.FLOODING
        if (flooding && runtime.state.incident?.type == type) return
        val pool = pools.getOrPut(runtime.settings.id to type) { Pool() }
        if (flooding && pool.ready.size >= FLOOD_STOCK_LIMIT) return
        val deadline = System.nanoTime() + 1_000_000L
        val source = pool.source ?: run {
            if (now < pool.refreshAt) return
            pool.refreshAt = now + 15_000
            pool.considered = 0; pool.rejected = 0
            index.incidentTargets(runtime.settings.id, role(type), flooding).also { pool.source = it }
        }
        var checked = 0
        while (checked < 32 && System.nanoTime() < deadline) {
            if (!source.hasNext()) {
                pool.source = null
                return
            }
            val position = source.next() ?: continue
            checked++
            pool.considered++
            if (valid(runtime, type, position)) {
                pool.ready.add(position)
                if (flooding && pool.ready.size >= FLOOD_STOCK_LIMIT) return
                if (pool.ready.size > 256) pool.ready.remove(pool.ready.first())
            } else { pool.ready.remove(position); pool.rejected++ }
        }
    }

    fun candidates(runtime: MineRuntime, type: MineIncidentType): List<WorksitePosition> {
        val ready = pools[runtime.settings.id to type]?.ready ?: return emptyList()
        // Flooding revalidates the entire local footprint and returns failing anchors to the stock owner.
        return if (type == MineIncidentType.FLOODING) ready.toList() else ready.filter(index::allowsEvent)
    }

    fun discardFloodCandidate(runtime: MineRuntime, position: WorksitePosition) {
        pools[runtime.settings.id to MineIncidentType.FLOODING]?.ready?.remove(position)
    }

    fun report(runtime: MineRuntime, type: MineIncidentType, required: Int): MineIncidentPlacementReport {
        val p = pools[runtime.settings.id to type]
        return MineIncidentPlacementReport(type, required, p?.ready?.size ?: 0, p?.considered ?: 0,
            if (p == null) mapOf("preparation_pending" to 1) else mapOf("unsuitable" to p.rejected))
    }

    fun clear() = pools.clear()

    private fun valid(runtime: MineRuntime, type: MineIncidentType, p: WorksitePosition): Boolean {
        if (type == MineIncidentType.FLOODING) return runtime.canFloodFrom(p, index)
        if (!index.isLiveTarget(runtime.settings.id, p, role(type), runtime.railMaterials)) return false
        if (type == MineIncidentType.CRYSTAL_RESONANCE) return p.blockType() == Material.AMETHYST_CLUSTER && hasMineObjectiveMarkerSpace(p)
        if (!runtime.isIncidentSurface(p)) return false
        if (type == MineIncidentType.CREATURE_NEST) return (-2..2).all { dx -> (-2..2).all { dz ->
            // The NEST anchor at the centre passed the same live check above.
            dx * dx + dz * dz !in 1..4 ||
                index.isLiveTarget(runtime.settings.id, p.copy(x = p.x + dx, z = p.z + dz), MineAnchorRole.NEST, runtime.railMaterials)
        } }
        return hasMineObjectiveMarkerSpace(p)
    }

    private fun role(type: MineIncidentType) = when (type) {
        MineIncidentType.CRYSTAL_RESONANCE -> MineAnchorRole.CRYSTAL
        MineIncidentType.GAS_LEAK -> MineAnchorRole.SUPPORT
        MineIncidentType.LOST_MINER -> MineAnchorRole.MINER
        else -> MineAnchorRole.NEST
    }

    private companion object {
        const val FLOOD_STOCK_LIMIT = 8
        val TYPES = listOf(MineIncidentType.FLOODING, MineIncidentType.GAS_LEAK,
            MineIncidentType.CREATURE_NEST, MineIncidentType.CRYSTAL_RESONANCE, MineIncidentType.LOST_MINER)
    }
}
