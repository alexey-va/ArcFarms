package ru.ruscrafting.farms.paper.farm.incident.tornado

import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.particle.PaperViewerParticles
import ru.ruscrafting.farms.domain.FarmMotionVector
import ru.ruscrafting.farms.domain.FarmTornadoShape
import ru.ruscrafting.farms.paper.FarmRuntime
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Only visual entities: no falling-block physics, item drops or terrain writes. */
internal class FarmTornadoScene(
    plugin: Plugin,
    private val displays: PaperPacketDisplays,
    private val viewerParticles: PaperViewerParticles,
) {
    private class Scene(val audience: PacketDisplayAudienceGroup) {
        val parts = mutableMapOf<Int, PacketBlockDisplay>()
    }

    private val key = NamespacedKey(plugin, "farm_tornado_zone")
    private val scenes = mutableMapOf<String, Scene>()
    private val dark = Particle.DustOptions(Color.fromRGB(77, 87, 96), 2.8f)
    private val silver = Particle.DustOptions(Color.fromRGB(174, 190, 195), 2.1f)
    private val earth = Particle.DustOptions(Color.fromRGB(155, 119, 78), 2.6f)
    private val warning = Particle.DustOptions(Color.fromRGB(255, 195, 83), 1.55f)
    private val danger = Particle.DustOptions(Color.fromRGB(255, 91, 48), 1.9f)

    fun render(runtime: FarmRuntime, center: Location, tick: Int, strength: Double, players: List<Player>, particles: Boolean) {
        if (tick % FRAME_TICKS != 0) return
        val zone = runtime.settings.id
        val options = runtime.settings.specialIncidents.tornado
        val time = tick / 20.0
        val height = options.height * strength
        val radius = options.radius * strength
        val viewers = players.filter { it.world === center.world && it.location.distanceSquared(center) <= 96.0 * 96.0 }
        if (viewers.isEmpty()) {
            clear(zone)
            return
        }
        val point = center.clone()
        if (particles) {
            // Round-robin updates preserve a hard packet ceiling when a farm is crowded.
            val offset = (tick / FRAME_TICKS * MAX_PARTICLE_VIEWERS) % viewers.size
            val particleViewers = List(minOf(MAX_PARTICLE_VIEWERS, viewers.size)) { viewers[(offset + it) % viewers.size] }
            // The ropes follow the same spiral as the translucent body and the rising hay.
            repeat(24) { level ->
                val fraction = level / 23.0
                repeat(4) { strand ->
                    val angle = strand * PI / 2 + spin(fraction, time)
                    val edge = FarmTornadoShape.funnel(fraction, angle, time, height, radius)
                    point.set(center.x + edge.x, center.y + edge.y, center.z + edge.z)
                    val dust = if (level < 4) earth else if (strand == 0) silver else dark
                    particleViewers.forEach { viewerParticles.emit(it, point, Particle.DUST, 1, 0.1, 0.16, 0.1, 0.0, dust) }
                }
            }
            repeat(16) { index ->
                val crown = FarmTornadoShape.funnel(1.0, index * PI / 8 + time * 1.8, time, height, radius)
                point.set(center.x + crown.x, center.y + crown.y, center.z + crown.z)
                particleViewers.forEach { viewerParticles.emit(it, point, Particle.CLOUD, 1, 0.55, 0.2, 0.55, 0.005) }
            }
            // A fading funnel still pulls at full reach. Mark both thresholds above mature crops.
            fun boundary(reach: Double, samples: Int, color: Particle.DustOptions) {
                repeat(samples) { index ->
                    val angle = index * PI * 2 / samples
                    point.set(center.x + cos(angle) * reach, center.y + 0.95, center.z + sin(angle) * reach)
                    if (runtime.region.contains(point)) {
                        particleViewers.forEach { it.spawnParticle(Particle.DUST, point, 1, 0.0, 0.0, 0.0, 0.0, color) }
                    }
                }
            }
            boundary(FarmTornadoIncident.PULL_RADIUS, 32, warning)
            boundary(FarmTornadoIncident.LIFT_RADIUS, 20, if (tick > options.warningSeconds * 20) danger else warning)
        }
        val scene = scenes.getOrPut(zone) { Scene(displays.createAudienceGroup { runtime.region.contains(it.location) }) }
        repeat(options.debrisCount) { index ->
            val part = part(index, options.debrisCount, time, height, radius)
            point.set(center.x + part.offset.x, center.y + part.offset.y, center.z + part.offset.z)
            if (!point.world.isChunkLoaded(point.blockX shr 4, point.blockZ shr 4)) {
                scene.parts.remove(index)?.remove()
                return@repeat
            }
            val display = scene.parts[index]?.takeIf { it.isValid }
                ?: displays.spawnBlock(point, part.material.createBlockData()).also { entity ->
                    entity.audienceGroup = scene.audience
                    entity.interpolationDuration = FRAME_TICKS
                    entity.viewRange = 1.5f
                    scene.parts[index] = entity
                }
            // A spent piece reappears at the foot without streaking back through the funnel.
            display.teleportDuration = if (display.location.y - point.y > height * 0.3) 0 else FRAME_TICKS
            display.teleport(point)
            display.transformation = part.pose
            display.interpolationDelay = 0
        }
    }

    fun owns(entity: Entity): Boolean = entity.persistentDataContainer.has(key, PersistentDataType.STRING)

    fun clear(zone: String) {
        val scene = scenes.remove(zone) ?: return
        scene.parts.values.forEach { it.remove() }
        scene.audience.close()
    }

    fun cleanup() {
        scenes.keys.toList().forEach(::clear)
        Bukkit.getWorlds().forEach { world -> world.entities.filter(::owns).forEach(Entity::remove) }
    }

    internal data class Part(val material: Material, val offset: FarmMotionVector, val pose: Transformation)

    companion object {
        const val FRAME_TICKS = 3
        const val MAX_PARTICLE_VIEWERS = 8
        private val debris = listOf(Material.HAY_BLOCK, Material.COARSE_DIRT, Material.OAK_PLANKS, Material.HAY_BLOCK, Material.OAK_LEAVES)

        private fun spin(fraction: Double, time: Double): Double =
            time * 2.8 - fraction * PI * 2.25 + 0.16 * sin(2 * time + fraction * PI * 2)

        /** Split the existing display budget between a tapered body and tumbling debris. */
        internal fun part(index: Int, count: Int, time: Double, height: Double, radius: Double): Part {
            val bands = (count * 3 / 5).coerceIn(6, 20)
            if (index >= bands) {
                val piece = index - bands
                val material = debris[piece % debris.size]
                val orbit = FarmTornadoShape.debris(piece, count - bands, time, height, radius)
                return Part(material, orbit.copy(y = orbit.y + 0.5), debrisTransformation(time, piece, material == Material.HAY_BLOCK))
            }
            val fraction = (index + 0.5) / bands
            val east = FarmTornadoShape.funnel(fraction, 0.0, time, height, radius)
            val west = FarmTornadoShape.funnel(fraction, PI, time, height, radius)
            val center = FarmMotionVector((east.x + west.x) * 0.5, east.y, east.z)
            val width = (east.x - west.x) * 0.94
            val step = height / bands
            val rotation = Quaternionf().rotationY(-spin(fraction, time).toFloat())
                .rotateZ(atan2(step * 0.36, width).coerceAtMost(0.22).toFloat())
            val scale = Vector3f(width.toFloat(), (step * 0.92).toFloat(), (width * 0.68).toFloat())
            val glass = if (index % 3 == 1) Material.LIGHT_GRAY_STAINED_GLASS else Material.GRAY_STAINED_GLASS
            return Part(glass, center, centered(rotation, scale))
        }

        internal fun debrisTransformation(time: Double, index: Int, hay: Boolean = false): Transformation {
            val size = (0.35 + (index % 5) * 0.14).toFloat()
            val rotation = Quaternionf().rotationXYZ(
                (time * 1.8 + index).toFloat(), (time * 2.3).toFloat(), (time + index).toFloat(),
            )
            return centered(rotation, if (hay) Vector3f(0.85f, 1.2f, 0.85f) else Vector3f(size))
        }

        private fun centered(rotation: Quaternionf, scale: Vector3f) = Transformation(
            Vector3f(scale).mul(-0.5f).rotate(rotation), rotation, scale, Quaternionf(),
        )
    }
}
