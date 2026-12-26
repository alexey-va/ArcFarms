package ru.ruscrafting.farms.paper.farm.incident.fire

import org.bukkit.Color
import org.bukkit.Particle
import org.bukkit.entity.Player
import ru.ruscrafting.farms.config.FarmBarnFireSettings
import kotlin.math.ceil

internal object FarmFireHoseVisual {
    private val water = Particle.DustTransition(Color.fromRGB(0x349dff), Color.fromRGB(0xbdeeff), 1.05f)

    fun render(spray: FarmWaterSpray, config: FarmBarnFireSettings, viewers: List<Player>) {
        if (viewers.isEmpty() || spray.length < 0.01) return
        val ribbon = ceil(spray.length / 0.32).toInt().coerceIn(1, 36)
        val drops = (1 + config.waterSideStreams)
        val samples = ceil(spray.length / config.particleStep).toInt().coerceIn(1, 144 / drops)
        // Keep the crest and splash on the clipped curve. Mist widens toward the landing point.
        for (i in 1..ribbon) {
            val point = spray.at(i.toDouble() / ribbon)
            viewers.forEach { it.spawnParticle(Particle.DUST_COLOR_TRANSITION, point, 1, 0.0, 0.0, 0.0, 0.0, water) }
        }
        for (i in 1..samples) {
            val progress = i.toDouble() / samples
            val point = spray.at(progress)
            val spread = 0.035 + 0.15 * progress * progress
            viewers.forEach { it.spawnParticle(Particle.SPLASH, point, drops, spread, spread, spread, 0.025) }
        }
    }
}
