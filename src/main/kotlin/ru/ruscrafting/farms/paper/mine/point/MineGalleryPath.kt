package ru.ruscrafting.farms.paper.mine.point

import org.bukkit.Location
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.workshop.MineWorkshopGeometry
import kotlin.math.abs
import kotlin.math.hypot

/** The three decks share a surveyed loop. Follow its shorter side, then turn into the working.
 * Geometry comes from the compact map, never from a live tick scan or a player's saved progress.
 */
internal class MineGalleryPath(
    val zone: String = "",
    val decks: Map<String, Int> = emptyMap(),
    val ring: List<Stop> = emptyList(),
    val door: List<Stop> = emptyList(),
    val oreExit: Stop? = null,
) {
    data class Stop(val x: Int, val z: Int) {
        fun distanceSquared(at: Location): Double {
            val dx = at.x - (x + .5)
            val dz = at.z - (z + .5)
            return dx * dx + dz * dz
        }

        // A miner can join between markers or take a corner tightly. Never send them back to touch a point.
        fun advance(at: Location, next: Stop): Stop {
            val along = (at.x - (x + .5)) * (next.x - x) + (at.z - (z + .5)) * (next.z - z)
            // A right-angle turn at the landing must wait until the miner has passed the fence.
            return if (distanceSquared(at) <= 1.2 * 1.2 || along > 0.0) next else this
        }
    }

    private val lengths by lazy {
        DoubleArray(ring.size + 1).also { distance ->
            for ((i, a) in ring.withIndex()) {
                val b = ring[(i + 1) % ring.size]
                distance[i + 1] = distance[i] + hypot((b.x - a.x).toDouble(), (b.z - a.z).toDouble())
            }
        }
    }

    /** Western veins are visible across a drop. Leave the lift on the boardwalk, then let the live
     * ore index take over. Nearby veins on the same side (including the redstone floor) stay direct. */
    fun towardsOre(at: Location, target: Location): Stop? {
        val exit = oreExit ?: return null
        val landing = ring.first()
        if (at.blockX !in (exit.x - 1)..(landing.x + 2) || at.blockZ !in exit.z..(landing.z + 3) ||
            (target.x >= exit.x && target.z >= exit.z) || hypot(at.x - target.x, at.z - target.z) <= 5.0) return null
        // Rejoin the boards first if someone has already walked to the edge of the landing.
        if (at.x < landing.x + .2 && at.blockZ >= landing.z - 2) return landing
        val start = ring.indices.minBy { ring[it].distanceSquared(at) }
        if (start >= ring.indexOf(exit)) return null
        return ring[start].advance(at, ring[start + 1])
    }

    fun next(at: Location, target: Location?, toDoor: Boolean): Stop? {
        val start = ring.indices.minBy { ring[it].distanceSquared(at) }
        val goal = if (toDoor) ring.indexOf(door.first()) else {
            if (target == null || !nearStations(target) || nearStations(at) ||
                hypot(at.x - target.x, at.z - target.z) <= 4.0) return null
            ring.indices.minBy { ring[it].distanceSquared(target) }
        }
        if (toDoor) {
            val index = door.indices.minBy { door[it].distanceSquared(at) }
            if (start == goal || door[index].distanceSquared(at) < ring[start].distanceSquared(at)) {
                val next = door.getOrNull(index + 1) ?: return null
                // The final surveyed cell is already within sight of the boarding panel.
                return door[index].advance(at, next).takeUnless { it == door.last() }
            }
        }
        if (start == goal) return ring[start]
        val clockwise = (lengths[goal] - lengths[start] + lengths.last()) % lengths.last()
        val step = if (clockwise <= lengths.last() / 2) 1 else -1
        return ring[start].advance(at, ring[(start + step + ring.size) % ring.size])
    }

    // All three bays open onto the same service aisle. Cutting diagonally before it hits the fence.
    private fun nearStations(at: Location) = with(MineWorkshopGeometry) {
        at.x in (MIN_X + 1.5)..(MAX_X - .5) && at.z in MIN_Z..(SERVICE_AISLE_MIN_Z + 3.0)
    }
}

/** Share the first visible turn between the travel camera, the HUD bearing and the world arrow. */
internal fun MineRuntime.galleryTurn(at: Location, target: Location?): Location? {
    val floor = shiftFloor ?: return null
    val plan = MinePointDefaults.gallery(settings.id, at.world.name) ?: return null
    val y = plan.decks[floor.id] ?: return null
    if (!floor.contains(y) || abs(at.y - y) > 2 || target != null && target.world !== at.world) return null
    val incident = state.incident
    fun loaded(stop: MineGalleryPath.Stop?): Location? {
        if (stop == null || !at.world.isChunkLoaded(stop.x shr 4, stop.z shr 4)) return null
        return Location(at.world, stop.x + .5, y.toDouble(), stop.z + .5)
    }
    if (incident == null && target != null &&
        (state.phase == MinePhase.MINING || state.phase == MinePhase.IDLE || state.phase == MinePhase.COOLDOWN)) {
        return loaded(plan.towardsOre(at, target))
    }
    val type = incident?.type ?: if (state.phase == MinePhase.EXTRACTION)
        state.incidentSchedule.getOrNull(state.incidentCursor) else null
    val toDoor = when (type) {
        MineIncidentType.RAIL_EXTENSION, MineIncidentType.TUNNEL_DRIVE, MineIncidentType.TRACK_DAMAGE -> true
        MineIncidentType.ORE_WORKSHOP, MineIncidentType.FREIGHT_WINCH, MineIncidentType.DRAINAGE_PUMP -> false
        else -> return null
    }
    if (toDoor && incident != null) {
        val entry = incident.working?.placement?.entrance ?: return null
        val gate = plan.door.last()
        if (entry.world != at.world.name || entry.y + 1 != y ||
            abs(entry.x - gate.x) > 2 || abs(entry.z - gate.z) > 2) return null
    }
    return loaded(plan.next(at, target, toDoor))
}
