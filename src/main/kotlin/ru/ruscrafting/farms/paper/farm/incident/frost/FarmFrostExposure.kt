package ru.ruscrafting.farms.paper.farm.incident.frost

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.entity.Player
import ru.ruscrafting.farms.paper.FarmRuntime
import java.util.UUID

/** Tracks the vignette independently of vanilla thaw between frames. Never locks freeze ticking. */
internal class FarmFrostExposure {
    private data class Exposure(val zone: String, val original: Int, var shown: Int = original)

    private val byPlayer = mutableMapOf<UUID, Exposure>()

    fun update(player: Player, runtime: FarmRuntime, now: Long) {
        val zone = runtime.settings.id
        val current = byPlayer[player.uniqueId]
        if (current != null && current.zone != zone) clear(player)
        val cap = (player.maxFreezeTicks * 0.8).toInt()
        if (player.isFreezeTickingLocked || player.freezeTicks > cap) {
            // Another source owns this stronger or locked state. Do not overwrite it on exit.
            byPlayer.remove(player.uniqueId)
            return
        }
        val exposure = byPlayer.getOrPut(player.uniqueId) { Exposure(zone, player.freezeTicks) }
        val progress = runtime.state.incidentProgress.toDouble() / runtime.state.incidentRequired.coerceAtLeast(1)
        val target = if (nearHeat(runtime, player.location, now)) 0 else (cap * (1.0 - progress)).toInt()
        val next = target.coerceIn(exposure.shown - 14, exposure.shown + 6)
        exposure.shown = next.coerceIn(exposure.original.coerceAtMost(cap), cap)
        if (player.freezeTicks != exposure.shown) player.freezeTicks = exposure.shown
    }

    private fun nearHeat(runtime: FarmRuntime, at: Location, now: Long): Boolean {
        val radius = runtime.settings.specialIncidents.frost.deliveryRadius
        return runtime.state.frost?.campfires.orEmpty().any { fire ->
            val position = fire.position
            if (fire.fuelUntil <= now || position.world != at.world.name) return@any false
            val dx = at.x - (position.x + 0.5)
            val dy = at.y - (position.y + 1.0)
            val dz = at.z - (position.z + 0.5)
            dx * dx + dy * dy + dz * dz <= radius * radius &&
                at.world.isChunkLoaded(position.x shr 4, position.z shr 4)
        }
    }

    fun clear(player: Player) {
        val exposure = byPlayer.remove(player.uniqueId) ?: return
        if (!player.isFreezeTickingLocked && player.freezeTicks <= exposure.shown) player.freezeTicks = exposure.original
    }

    fun clearZone(zone: String) {
        byPlayer.filterValues { it.zone == zone }.keys.forEach { id ->
            Bukkit.getPlayer(id)?.let(::clear) ?: byPlayer.remove(id)
        }
    }

    fun cleanup() {
        byPlayer.keys.toList().forEach { id -> Bukkit.getPlayer(id)?.let(::clear) }
        byPlayer.clear()
    }
}
