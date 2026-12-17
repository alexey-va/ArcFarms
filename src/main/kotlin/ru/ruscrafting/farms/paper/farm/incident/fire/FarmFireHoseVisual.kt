package ru.ruscrafting.farms.paper.farm.incident.fire

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.entity.Player
import org.bukkit.inventory.MainHand
import org.bukkit.util.Vector
import ru.ruscrafting.farms.config.FarmBarnFireSettings
import ru.ruscrafting.farms.paper.worksite.WorksiteWaterJet
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/** Visual nozzle offset only. The authoritative spray remains on the player's crosshair ray. */
internal object FarmFireHoseVisual {
    private val water = Particle.DustTransition(Color.fromRGB(0x349dff), Color.fromRGB(0xbdeeff), 1.05f)

    fun nozzle(start: Location, hand: MainHand): Location {
        val yaw = Math.toRadians(start.yaw.toDouble())
        val side = if (hand == MainHand.RIGHT) -0.27 else 0.27
        return start.clone().add(cos(yaw) * side, -0.24, sin(yaw) * side)
    }

    fun render(
        start: Location,
        direction: Vector,
        hand: MainHand,
        hit: Location?,
        config: FarmBarnFireSettings,
        viewers: List<Player>,
    ) {
        if (viewers.isEmpty()) return
        val from = nozzle(start, hand)
        val end = hit?.clone()?.add(0.0, 0.55, 0.0) ?: start.clone().add(direction.clone().multiply(config.sprayRange))
        val jet = end.toVector().subtract(from.toVector())
        val length = jet.length()
        if (length < 0.01) return
        // Resample the existing spray across long casts instead of stacking a full cone behind a struck fire.
        val maxSamples = 144 / (1 + config.waterSideStreams)
        val step = maxOf(config.particleStep, length / (maxSamples - 1))
        WorksiteWaterJet.renderJet(from, jet, length, step, config.waterSideStreams, viewers)
        val samples = ceil(length / 0.32).toInt().coerceIn(1, 36)
        val delta = jet.multiply(1.0 / samples)
        repeat(samples) {
            from.add(delta)
            viewers.forEach { it.spawnParticle(Particle.DUST_COLOR_TRANSITION, from, 1, 0.0, 0.0, 0.0, 0.0, water) }
        }
    }
}
