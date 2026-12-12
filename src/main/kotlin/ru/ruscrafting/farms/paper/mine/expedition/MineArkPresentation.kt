package ru.ruscrafting.farms.paper.mine.expedition

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.domain.mine.expedition.ExpeditionPoint
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionStage
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionState
import kotlin.math.PI

/** One crawler, owned and disposed by its existing machinery runtime. No independent task or world edits. */
internal class MineArkPresentation(private val plugin: Plugin) : AutoCloseable {
    private val renderer = PaperPacketDisplays(plugin, "mine-ark")
    private val displays = mutableListOf<PacketBlockDisplay>()
    private val spin = Spin()
    private var previous: MineExpeditionState? = null
    private var anchor: ExpeditionPoint? = null
    private var lastAngle = Float.NaN
    private var nextPose = 0L
    private var nextEngine = 0L

    /** Drive the wheel only after the journalled crawler has actually advanced one block. */
    internal class Spin {
        private var start = 0L
        private var base = 0f
        private var arc = 0f

        fun advance(now: Long, reverse: Boolean) {
            base = angle(now)
            start = now
            arc = (if (reverse) -1 else 1) * (PI / 3).toFloat()
        }

        fun angle(now: Long): Float = base + arc * ((now - start).toFloat() / MOTION_STEP_MILLIS.toFloat()).coerceIn(0f, 1f)
    }

    fun tick(scene: MineExpeditionScene, center: ExpeditionPoint, state: MineExpeditionState,
        now: Long, players: Collection<Player>) {
        val old = previous
        val shifted = anchor != center
        if (!shifted && state == old && now < nextPose) return
        val moved = shifted && old != null
        if (moved) spin.advance(now, old.stage == MineExpeditionStage.ARK_HOME)
        val angle = spin.angle(now)
        if (!shifted && state == old && angle == lastAngle) return

        val at = scene.at(center)
        val signal = MineArkRotor.signal(state)
        val changeSignal = old == null || MineArkRotor.signal(old) != signal
        for ((index, part) in MineArkRotor.parts.withIndex()) {
            val lamp = MineArkRotor.lamp(part)
            val display = displays.getOrNull(index) ?: renderer.spawnBlock(at, part.material.createBlockData()).apply {
                viewRange = 1.5f
                brightness = MineDisplayLighting.brightness(part.material)
                interpolationDuration = 2
                teleportDuration = 1
                displays += this
            }
            if (old != null && shifted) display.teleport(at)
            if (state != old) {
                display.isVisibleByDefault = MineArkRotor.visible(part, state)
                if (lamp && changeSignal) {
                    display.blockData = signal.createBlockData()
                    display.brightness = MineDisplayLighting.brightness(signal, signal != Material.GRAY_CONCRETE)
                }
            }
            if (old == null || part.moving && angle != lastAngle) {
                val turn = MineExpeditionMarkerGeometry.continuousRotation(
                    MineDisplayBlueprints.rotation(part, angle), display.transformation.leftRotation)
                val corner = turn.transform(Vector3f(part.size).mul(-.5f)).add(MineDisplayBlueprints.center(part, angle))
                display.interpolationDelay = 0
                display.transformation = Transformation(corner, turn, Vector3f(part.size), Quaternionf())
            }
        }
        nextPose = now + 100
        lastAngle = angle
        previous = state
        anchor = center
        if (old != null && state != old) feedback(old, state, at, now, moved, players)
    }

    /** Sounds and particles explain accepted actions, never a click or an uncommitted attempt. */
    private fun feedback(old: MineExpeditionState, state: MineExpeditionState, at: Location,
        now: Long, moved: Boolean, players: Collection<Player>) {
        val source = at.clone()
        val sound: Sound
        val particle: Particle
        when {
            moved -> {
                if (now < nextEngine) return
                nextEngine = now + 750
                source.add(0.0, 6.7, -3.0)
                sound = Sound.BLOCK_PISTON_EXTEND
                particle = Particle.SMOKE
            }
            state.stage == MineExpeditionStage.ARK_JAM && old.stage == MineExpeditionStage.ARK_BRANCH -> {
                source.add(0.0, 1.5, 8.6)
                sound = Sound.BLOCK_ANVIL_LAND
                particle = Particle.ELECTRIC_SPARK
            }
            old.stage == MineExpeditionStage.ARK_JAM -> {
                val cleared = (0..2).firstOrNull { it !in old.completed &&
                    (state.stage != old.stage || it in state.completed) } ?: return
                source.add(cleared - 1.0, 1.5, 8.5)
                sound = Sound.BLOCK_TUFF_BREAK
                particle = Particle.CRIT
            }
            old.stage == MineExpeditionStage.ARK_FUEL -> {
                source.add(-1.5, 1.6, -2.0)
                sound = Sound.BLOCK_FURNACE_FIRE_CRACKLE
                particle = Particle.SMALL_FLAME
            }
            old.stage == MineExpeditionStage.ARK_COOLANT -> {
                source.add(1.5, 1.6, -2.0)
                sound = Sound.BLOCK_FIRE_EXTINGUISH
                particle = Particle.CLOUD
            }
            old.stage == MineExpeditionStage.ARK_CORES -> {
                val slot = (0..2).firstOrNull { it !in old.completed &&
                    (state.stage != old.stage || it in state.completed) } ?: return
                source.add((slot - 1) * .94, 3.0, -1.35)
                sound = Sound.BLOCK_AMETHYST_BLOCK_CHIME
                particle = Particle.END_ROD
            }
            else -> return
        }
        val sounds = plugin.config.getBoolean("ui.sounds", true)
        val particles = plugin.config.getBoolean("ui.particles", true)
        for (player in players) {
            if (!player.isOnline || player.world !== source.world || player.location.distanceSquared(source) > 32.0 * 32.0) continue
            if (sounds) player.playSound(source, sound, if (moved) .28f else .52f, if (moved) .74f else 1f)
            if (particles) player.spawnParticle(particle, source, if (moved) 2 else 6, .18, .16, .15, .025)
        }
    }

    override fun close() {
        renderer.close()
        displays.clear()
    }
}
