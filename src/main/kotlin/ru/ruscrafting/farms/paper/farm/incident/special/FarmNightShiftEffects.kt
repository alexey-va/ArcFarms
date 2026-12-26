package ru.ruscrafting.farms.paper.farm.incident.special

import org.bukkit.Color
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.block.BlockFace
import org.bukkit.block.data.Ageable
import org.bukkit.entity.Monster
import org.bukkit.entity.Player
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.block
import ru.ruscrafting.farms.paper.farm.field.FARM_SOIL_TYPES
import ru.ruscrafting.farms.paper.farm.placement.FarmSurfacePolicy
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import kotlin.math.cos
import kotlin.math.sin

/** Participant-only night cues. Patrol light blocks and their recovery stay in FarmNightShiftController. */
internal object FarmNightShiftEffects {
    const val GLOW_HEIGHT = 0.78
    private val GOLD = Color.fromRGB(0xFFE599)
    private val LIME = Color.fromRGB(0xE2FF82)
    private val EMBER = Color.fromRGB(0xFFAB51)
    private val SOUL = Color.fromRGB(0x66F4FF)

    /** One loaded set for fireflies, compass and glints, excluding damage from pre-upgrade saves. */
    fun targets(runtime: FarmRuntime, event: FarmSpecialIncidentState): List<Location> {
        val harvested = runtime.state.specialDamagedCrops.mapTo(hashSetOf()) { it.position }
        return event.plots.mapNotNull { plot -> if (plot in harvested) null else target(runtime, event, plot) }
    }

    fun target(runtime: FarmRuntime, event: FarmSpecialIncidentState, plot: FarmPlotPosition): Location? {
        if (plot.world != runtime.region.world.name) return null
        val soil = plot.block() ?: return null
        if (soil.type !in FARM_SOIL_TYPES || !FarmSurfacePolicy.isOutdoorBed(soil)) return null
        val crop = soil.getRelative(BlockFace.UP)
        val age = crop.blockData as? Ageable ?: return null
        if (age.age != age.maximumAge || (event.crop != null && crop.type.name != event.crop)) return null
        return crop.location.toCenterLocation().takeIf(runtime.region::contains)
    }

    fun fireflies(player: Player, targets: List<Location>) {
        if (targets.isEmpty() || player.isDead || player.gameMode == GameMode.SPECTATOR) return
        val at = player.location
        val pulse = at.world.gameTime / 10L
        var nearest: Location? = null
        var closest = 16.0 * 16.0
        for (crop in targets) {
            if (at.world != crop.world) continue
            val distance = at.distanceSquared(crop)
            if (distance > 32.0 * 32.0) continue
            player.spawnParticle(Particle.END_ROD, crop.x, crop.y + GLOW_HEIGHT, crop.z, 1, 0.08, 0.09, 0.08, 0.0)
            if (distance < closest) {
                nearest = crop
                closest = distance
            }
        }
        // Keep the glints attached to the catchable model. Vanilla fireflies would wander for 10–15s after a catch.
        val tip = nearest?.clone()?.add(0.0, GLOW_HEIGHT, 0.0) ?: return
        val side = at.clone().apply { pitch = 0f; yaw += 90f }.direction.multiply(if (pulse % 2L == 0L) 0.34 else -0.34)
        player.spawnParticle(Particle.TRAIL, tip.clone().add(side).add(0.0, 0.2, 0.0), 1, Particle.Trail(tip, LIME, 7))
        player.spawnParticle(Particle.TRAIL, tip.clone().subtract(side).add(0.0, 0.36, 0.0), 1, Particle.Trail(tip, GOLD, 9))
    }

    fun ambience(players: Collection<Player>, access: WorksiteAccessPort, permission: String) {
        for (player in players) {
            if (player.isDead || player.gameMode == GameMode.SPECTATOR || access.isAdminEditing(player) ||
                !access.hasAccess(player, permission) || !access.allowInteraction("farm-night-ambience:${player.uniqueId}", 12_000L)
            ) continue
            player.playSound(player.location, Sound.BLOCK_FIREFLY_BUSH_IDLE, SoundCategory.AMBIENT, 0.28f, 0.95f)
        }
    }

    fun lantern(patrol: Monster, players: Collection<Player>, heldItem: String) {
        val yaw = Math.toRadians(patrol.bodyYaw.toDouble())
        val arm = if (patrol.isLeftHanded) 0.34 else -0.34
        val hand = patrol.location.add(arm * cos(yaw) - 0.55 * sin(yaw), 1.30, arm * sin(yaw) + 0.55 * cos(yaw))
        val soul = heldItem == "SOUL_LANTERN" || heldItem == "SOUL_TORCH"
        val ember = Particle.Trail(hand.clone().add(0.04, 0.31, -0.06), if (soul) SOUL else EMBER, 8)
        for (player in players) {
            if (player.world != hand.world || player.location.distanceSquared(hand) > 24.0 * 24.0) continue
            player.spawnParticle(if (soul) Particle.SOUL_FIRE_FLAME else Particle.SMALL_FLAME, hand, 1, 0.03, 0.04, 0.03, 0.0)
            player.spawnParticle(Particle.TRAIL, hand, 1, ember)
        }
    }
}
