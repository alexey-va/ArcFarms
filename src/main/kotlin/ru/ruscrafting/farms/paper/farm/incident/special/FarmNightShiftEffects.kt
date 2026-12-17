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
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.block
import ru.ruscrafting.farms.paper.farm.placement.FarmSurfacePolicy
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import kotlin.math.cos
import kotlin.math.sin

/** Participant-only night cues. Patrol light blocks and their recovery stay in FarmNightShiftController. */
internal object FarmNightShiftEffects {
    private val GOLD = Color.fromRGB(0xFFE599)
    private val LIME = Color.fromRGB(0xE2FF82)
    private val EMBER = Color.fromRGB(0xFFAB51)
    private val SOUL = Color.fromRGB(0x66F4FF)

    /** One loaded, harvestable set for the compass, target glints and debug markers. */
    fun targets(runtime: FarmRuntime, event: FarmSpecialIncidentState): List<Location> {
        val harvested = runtime.state.specialDamagedCrops.mapTo(hashSetOf()) { it.position }
        return event.plots.mapNotNull { plot ->
            if (plot in harvested || plot.world != runtime.region.world.name) return@mapNotNull null
            val soil = plot.block()?.takeIf(FarmSurfacePolicy::isOutdoorBed) ?: return@mapNotNull null
            val crop = soil.getRelative(BlockFace.UP)
            val age = crop.blockData as? Ageable ?: return@mapNotNull null
            if (age.age != age.maximumAge || (event.crop != null && crop.type.name != event.crop)) return@mapNotNull null
            crop.location.toCenterLocation().takeIf(runtime.region::contains)
        }
    }

    fun fireflies(player: Player, targets: List<Location>) {
        if (targets.isEmpty() || player.isDead || player.gameMode == GameMode.SPECTATOR) return
        val at = player.location
        val pulse = at.world.gameTime / 10L
        var nearest: Location? = null
        var closest = 16.0 * 16.0
        targets.forEachIndexed { index, crop ->
            if (at.world != crop.world) return@forEachIndexed
            val distance = at.distanceSquared(crop)
            if (distance > 32.0 * 32.0) return@forEachIndexed
            player.spawnParticle(Particle.END_ROD, crop.x, crop.y + 0.56, crop.z, 1, 0.08, 0.09, 0.08, 0.0)
            if (distance < closest) {
                nearest = crop
                closest = distance
            }
            // Vanilla fireflies wander for 10–15 s and die inside a crop. Keep them sparse in the air above it.
            if (distance <= 16.0 * 16.0 && (pulse + index) % 12L == 0L) {
                player.spawnParticle(Particle.FIREFLY, crop.x, crop.y + 1.0, crop.z, 1, 0.25, 0.1, 0.25, 0.0)
            }
        }
        val tip = nearest?.clone()?.add(0.0, 0.59, 0.0) ?: return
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
