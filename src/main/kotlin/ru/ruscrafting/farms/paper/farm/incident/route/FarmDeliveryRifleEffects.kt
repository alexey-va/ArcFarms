package ru.ruscrafting.farms.paper.farm.incident.route

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.entity.Player
import org.bukkit.inventory.MainHand
import org.bukkit.util.Vector
import ru.ruscrafting.farms.config.ArcFarmsConfig
import kotlin.math.cos
import kotlin.math.sin

/** The sight line still owns the hit. The effect converges from the first-person barrel onto that point. */
internal object FarmDeliveryRifleEffects {
    private val tracer = Particle.DustTransition(Color.fromRGB(255, 231, 165), Color.fromRGB(99, 85, 68), .85f)

    fun muzzle(eye: Location, leftHand: Boolean, distance: Double): Location {
        // ArcEvents FirearmMuzzleGeometry, M1_GARAND hip pose, in camera coordinates.
        val yaw = Math.toRadians(eye.yaw.toDouble())
        val right = Vector(-cos(yaw), 0.0, -sin(yaw))
        val up = right.clone().crossProduct(eye.direction).normalize()
        val reach = if (leftHand) 1.905625 else 1.801875
        val offset = right.multiply(if (leftHand) .005 else .471352834)
            .add(up.multiply(if (leftHand) -.08189125 else -.182696172))
            .add(eye.direction.multiply(reach))
        return eye.clone().add(offset.multiply(((distance - .03) / reach).coerceIn(0.0, 1.0)))
    }

    fun shot(player: Player, end: Location, settings: ArcFarmsConfig) {
        val eye = player.eyeLocation
        val start = muzzle(eye, player.mainHand == MainHand.LEFT, eye.distance(end))
        val world = start.world
        if (settings.sounds) world.playSound(start, "arc:weapon_m1_garand_fire", SoundCategory.PLAYERS, 1.5f, .9f)
        if (!settings.particles) return
        val delta = end.toVector().subtract(start.toVector())
        val length = delta.length()
        if (length < .01) return
        val direction = delta.normalize()
        world.spawnParticle(Particle.FLAME, start, 0, direction.x, direction.y, direction.z, .025)
        world.spawnParticle(Particle.ELECTRIC_SPARK, start, 0, direction.x, direction.y, direction.z, .24)
        world.spawnParticle(Particle.SMOKE, start, 1, .025, .02, .025, .012)
        val samples = (length / 1.25).toInt().coerceAtMost(36)
        val step = direction.multiply(length / (samples + 1))
        val cursor = start.clone()
        repeat(samples) {
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, cursor.add(step), 1, 0.0, 0.0, 0.0, 0.0, tracer)
        }
    }

    fun accent(player: Player, tick: Int) {
        val (sound, pitch) = when (tick) {
            FarmDeliveryRifle.accents[0] -> Sound.ITEM_BUNDLE_REMOVE_ONE to 1.35f
            FarmDeliveryRifle.accents[1] -> Sound.ITEM_BUNDLE_INSERT to 1.5f
            else -> Sound.BLOCK_STONE_BUTTON_CLICK_ON to 1.4f
        }
        player.playSound(player.location, sound, SoundCategory.PLAYERS, .85f, pitch)
    }
}
