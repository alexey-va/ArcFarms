package ru.ruscrafting.farms.paper.farm.incident.special

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.block.data.BlockData
import org.bukkit.inventory.ItemStack
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.FarmCropBreakEffectsSettings
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.farm.harvest.FarmCropBreakEffects
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** One burst per journalled hit. The final transition has already cleared the incident counters. */
internal object FarmGiantCropEffects {
    enum class Stage(val chips: Int, val speed: Double) {
        CHIP(2, 0.15), SPLIT(4, 0.19), CRUMBLE(5, 0.23), COLLAPSE(8, 0.28),
    }

    fun stage(hit: Int, total: Int): Stage = when {
        hit >= total -> Stage.COLLAPSE
        hit * 3 >= total * 2 -> Stage.CRUMBLE
        hit * 3 >= total -> Stage.SPLIT
        else -> Stage.CHIP
    }

    fun emit(
        center: Location,
        eye: Location,
        struck: BlockData,
        before: FarmShiftState,
        settings: ArcFarmsConfig,
        budget: FarmCropBreakEffectsSettings,
    ) {
        val hit = before.incidentProgress + 1
        val stage = stage(hit, before.incidentRequired)
        val world = center.world
        if (settings.sounds) {
            val sound = when (struck.material) {
                Material.OAK_FENCE -> Sound.BLOCK_WOOD_BREAK
                Material.OAK_LEAVES, Material.HAY_BLOCK -> Sound.BLOCK_GRASS_BREAK
                Material.MELON, Material.PUMPKIN -> Sound.BLOCK_HONEY_BLOCK_BREAK
                else -> Sound.BLOCK_ROOTED_DIRT_BREAK
            }
            world.playSound(center, sound, 0.8f, 0.9f + 0.42f * hit / before.incidentRequired)
            if (stage == Stage.COLLAPSE) world.playSound(center, Sound.ENTITY_GENERIC_EXPLODE, 0.4f, 1.15f)
        }
        if (!settings.particles) return

        // Bias the two fans toward the exposed face, even when the last stem is overhead.
        val toward = eye.toVector().subtract(center.toVector())
        val impact = if (stage == Stage.COLLAPSE || toward.lengthSquared() < 0.01) center
            else center.clone().add(toward.normalize().multiply(0.39))
        val chips = minOf(budget.blockParticleCount, stage.chips)
        if (chips > 0) {
            val texture = ItemStack(struck.material)
            val facing = atan2(toward.z, toward.x)
            repeat(chips) { i ->
                val angle = facing + when (stage) {
                    Stage.CHIP -> if (i == 0) -0.85 else 0.85
                    Stage.SPLIT, Stage.CRUMBLE -> (if (i % 2 == 0) -1 else 1) * (0.72 + 0.17 * (i / 2))
                    Stage.COLLAPSE -> 2.0 * PI * i / chips
                }
                // ITEM honours the supplied velocity and gravity. It never creates a collectible drop.
                world.spawnParticle(
                    Particle.ITEM, impact, 0, cos(angle) * stage.speed, 0.13 + (i % 3) * 0.045,
                    sin(angle) * stage.speed, 1.0, texture,
                )
            }
            val crumbs = budget.blockParticleCount - chips
            if (crumbs > 0) {
                val falling = stage == Stage.CRUMBLE
                val spread = if (stage == Stage.COLLAPSE) 0.47 else 0.22
                world.spawnParticle(
                    if (falling) Particle.BLOCK_CRUMBLE else Particle.BLOCK, impact,
                    if (stage == Stage.CHIP) minOf(crumbs, 4) else crumbs, spread, 0.24, spread, 0.075, struck,
                )
            }
        }
        if (budget.dustParticleCount > 0) {
            val crop = before.specialIncident?.crop?.let(MaterialRules::material) ?: struck.material
            val palette = FarmCropBreakEffects.palette(crop)
            val collapse = stage == Stage.COLLAPSE
            val dust = when (stage) {
                Stage.CHIP -> minOf(2, budget.dustParticleCount)
                Stage.SPLIT, Stage.CRUMBLE -> minOf(3, budget.dustParticleCount)
                Stage.COLLAPSE -> budget.dustParticleCount
            }
            world.spawnParticle(
                Particle.DUST_COLOR_TRANSITION, impact, dust,
                0.28, if (collapse) 0.42 else 0.14, 0.28, 0.02,
                if (collapse) Particle.DustTransition(palette.primary, palette.accent, 1.4f)
                else Particle.DustTransition(Color.fromRGB(0xFFF0BB), palette.primary, 1.05f),
            )
        }
        if (stage == Stage.CRUMBLE || stage == Stage.COLLAPSE) {
            val flecks = if (stage == Stage.COLLAPSE) budget.composterParticleCount else minOf(2, budget.composterParticleCount)
            if (flecks > 0) world.spawnParticle(Particle.COMPOSTER, impact, flecks, 0.44, 0.36, 0.44, 0.04)
        }
        if (stage == Stage.COLLAPSE && budget.poofParticleCount > 0) world.spawnParticle(
            Particle.POOF, center, budget.poofParticleCount, 0.52, 0.22, 0.52, 0.055,
        )
    }
}
