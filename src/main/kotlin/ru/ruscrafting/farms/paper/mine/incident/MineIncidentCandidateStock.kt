package ru.ruscrafting.farms.paper.mine.incident

import org.bukkit.Material
import ru.ruscrafting.farms.config.MineShiftFloor
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.ActivityRegion
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.index.MineAnchorRole
import ru.ruscrafting.farms.paper.mine.index.MineBlockIndex
import ru.ruscrafting.farms.paper.mine.incident.entity.hasMineObjectiveMarkerSpace

/** Indexed candidates are validated ahead of requests, in small server-thread slices. */
internal class MineIncidentCandidateStock(private val index: MineBlockIndex) {
    private class Pool {
        var source: Iterator<WorksitePosition?>? = null
        var refreshAt = 0L
        val ready = linkedSetOf<WorksitePosition>()
        var considered = 0
        var rejected = 0
    }

    private class ZoneStock(val runtime: MineRuntime, val region: ActivityRegion, val floor: MineShiftFloor?) {
        val pools = mutableMapOf<MineIncidentType, Pool>()
        var lane = 0
    }

    private val zones = mutableMapOf<String, ZoneStock>()

    private fun zone(runtime: MineRuntime): ZoneStock {
        val floor = runtime.shiftFloor
        val id = runtime.settings.id
        return zones[id]?.takeIf { it.runtime === runtime && it.region === runtime.region && it.floor == floor }
            ?: ZoneStock(runtime, runtime.region, floor).also { zones[id] = it }
    }

    fun prewarm(runtime: MineRuntime, now: Long) {
        val zone = zone(runtime)
        val type = nextType(runtime, zone) ?: return
        val flooding = type == MineIncidentType.FLOODING
        if (flooding && runtime.state.incident?.type == type) return
        val pool = zone.pools.getOrPut(type, ::Pool)
        val world = runtime.region.world
        if (flooding) {
            pool.ready.removeIf { !world.isChunkLoaded(it.x shr 4, it.z shr 4) || !index.allowsEvent(it) }
            if (pool.ready.size >= FLOOD_STOCK_LIMIT) return
        }
        val deadline = System.nanoTime() + 1_000_000L
        val source = pool.source ?: run {
            if (now < pool.refreshAt) return
            pool.refreshAt = now + 15_000
            pool.considered = 0
            pool.rejected = 0
            index.incidentTargets(runtime.settings.id, role(type), flooding, runtime.incidentHeights).also { pool.source = it }
        }
        var checked = 0
        while (checked < 32 && System.nanoTime() < deadline) {
            if (!source.hasNext()) {
                pool.source = null
                if (pool.considered == 0) pool.refreshAt = now + 1_000L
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

    private fun nextType(runtime: MineRuntime, zone: ZoneStock): MineIncidentType? {
        repeat(TYPES.size) {
            val type = TYPES[zone.lane]
            zone.lane = (zone.lane + 1) % TYPES.size
            if (runtime.allowsOrderIncident(type)) return type
        }
        return null
    }

    fun candidates(runtime: MineRuntime, type: MineIncidentType): List<WorksitePosition> {
        if (!runtime.allowsOrderIncident(type)) return emptyList()
        val ready = zone(runtime).pools[type]?.ready ?: return emptyList()
        val world = runtime.region.world
        return ready.filter { position ->
            world.isChunkLoaded(position.x shr 4, position.z shr 4) && index.allowsEvent(position)
        }
    }

    fun discardFloodCandidate(runtime: MineRuntime, position: WorksitePosition) {
        zone(runtime).pools[MineIncidentType.FLOODING]?.ready?.remove(position)
    }

    fun discard(runtime: MineRuntime, type: MineIncidentType, position: WorksitePosition) {
        val pool = zone(runtime).pools[type] ?: return
        if (pool.ready.remove(position)) pool.rejected++
    }

    fun report(runtime: MineRuntime, type: MineIncidentType, required: Int): MineIncidentPlacementReport {
        if (!runtime.allowsOrderIncident(type)) {
            return MineIncidentPlacementReport(type, required, 0, 0, mapOf("incident_not_on_shift_floor" to 1))
        }
        val pool = zone(runtime).pools[type]
        val usable = candidates(runtime, type).size
        return MineIncidentPlacementReport(type, required, usable, pool?.considered ?: 0, buildMap {
            when {
                pool == null || pool.source != null && usable < required -> put("preparation_pending", 1)
                pool.considered == 0 -> put("no_indexed_anchors", 1)
            }
            if (pool != null && pool.rejected > 0) put("unsuitable", pool.rejected)
        })
    }

    fun clear() = zones.clear()

    private fun valid(runtime: MineRuntime, type: MineIncidentType, p: WorksitePosition): Boolean {
        if (!runtime.isLocalIncidentTarget(type, p)) return false
        if (type == MineIncidentType.FLOODING) return runtime.canFloodFrom(p, index)
        if (!index.isLiveTarget(runtime.settings.id, p, role(type), runtime.railMaterials)) return false
        if (type == MineIncidentType.CRYSTAL_RESONANCE) return p.blockType() == Material.AMETHYST_CLUSTER && hasMineObjectiveMarkerSpace(p)
        if (!runtime.isIncidentSurface(p)) return false
        if (type == MineIncidentType.CREATURE_NEST) return runtime.onShiftFloor(p.y + 1) && (-2..2).all { dx -> (-2..2).all { dz ->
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
