package ru.ruscrafting.farms.paper.farm.presentation

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.entity.Display
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.particle.PaperViewerParticles
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.paper.worksite.WorksiteGuidanceArrow
import kotlin.math.PI
import kotlin.math.sqrt

/** The luminous threshold follows the square entry check. All four approaches stay open. */
internal object FarmPortalRenderer {
    fun spawnFrame(
        displays: PaperPacketDisplays,
        viewers: PacketDisplayAudienceGroup,
        at: Location,
        style: FarmPortalStyle,
        incident: FarmIncidentType,
    ): List<PacketBlockDisplay> {
        val raid = incident == FarmIncidentType.RIVAL_RAID
        val color = if (raid) RAID else DELIVERY
        val frame = if (raid) raidFrame(style.width, style.height) else deliveryFrame(style.width, style.height)
        val block = (if (raid) Material.PEARLESCENT_FROGLIGHT else Material.SEA_LANTERN).createBlockData()
        val wall = if (raid) block else Material.LIGHT_BLUE_STAINED_GLASS.createBlockData()
        val parts = mutableListOf<PacketBlockDisplay>()
        try {
            for (beam in frame) {
                val part = displays.spawnBlock(at, if (beam.billboard == Display.Billboard.FIXED) wall else block)
                parts += part
                part.audienceGroup = viewers
                part.billboard = beam.billboard
                part.transformation = beam.pose
                part.viewRange = style.viewRange
                part.brightness = LIGHT
                part.isGlowing = true
                part.glowColorOverride = color
                part.pauseWhenNotObserved = false
            }
        } catch (failure: Exception) {
            parts.forEach { it.remove() }
            throw failure
        }
        return parts
    }

    data class Beam(val pose: Transformation, val billboard: Display.Billboard)

    /** Transparent, non-colliding sides trace the exact entry square. Only the arrow turns to face the viewer. */
    fun deliveryFrame(width: Float, height: Float): List<Beam> = buildList {
        val half = width / 2
        val wallHeight = minOf(.38f, height * .28f)
        fun wall(x: Float, z: Float, dx: Float, dz: Float) {
            add(Beam(Transformation(Vector3f(x, .015f, z), Quaternionf(),
                Vector3f(dx, wallHeight, dz), Quaternionf()), Display.Billboard.FIXED))
        }
        wall(-half, -half, RIM, width)
        wall(half - RIM, -half, RIM, width)
        wall(-half + RIM, -half, width - RIM * 2, RIM)
        wall(-half + RIM, half - RIM, width - RIM * 2, RIM)
        val scale = minOf(1f, width * .7f, height * .4f)
        val tip = minOf(1.3f, height * .4f)
        for (pose in WorksiteGuidanceArrow.parts(scale)) {
            add(Beam(Transformation(Vector3f(pose.translation).add(0f, tip, 0f), pose.leftRotation,
                pose.scale, pose.rightRotation), Display.Billboard.VERTICAL))
        }
    }

    fun raidFrame(width: Float, height: Float): List<Beam> = buildList {
        fun beam(center: Vector3f, size: Vector3f, billboard: Display.Billboard, angle: Float = 0f) {
            val rotation = Quaternionf().rotateZ(angle)
            val corner = rotation.transform(Vector3f(size).mul(-.5f)).add(center)
            add(Beam(Transformation(corner, rotation, size, Quaternionf()), billboard))
        }
        // The floor is fixed in world space. The arch shares one billboard pivot so a corner
        // post never crosses the middle of the opening or the caption on a diagonal approach.
        val edge = (width - RIM) / 2
        val side = width * .43f
        val crown = height * .9f
        val bevel = minOf(width, height) * .2f
        val shoulder = crown - bevel
        for (sign in listOf(-1f, 1f)) {
            beam(Vector3f(sign * edge, .08f, 0f), Vector3f(RIM, .06f, width), Display.Billboard.FIXED)
            beam(Vector3f(0f, .08f, sign * edge), Vector3f(width - 2 * RIM, .06f, RIM), Display.Billboard.FIXED)
            beam(Vector3f(sign * side, (shoulder + .12f) / 2, 0f),
                Vector3f(RIM, shoulder - .18f, RIM), Display.Billboard.VERTICAL)
            beam(Vector3f(sign * (side - bevel / 2), crown - bevel / 2, 0f),
                Vector3f(bevel * sqrt(2f) - .06f, RIM, RIM), Display.Billboard.VERTICAL, -sign * (PI / 4).toFloat())
        }
        beam(Vector3f(0f, crown, 0f), Vector3f(2 * (side - bevel) - .06f, RIM, RIM), Display.Billboard.VERTICAL)
    }

    fun render(portal: Interaction, viewers: Collection<Player>, particles: PaperViewerParticles) {
        if (viewers.isEmpty()) return
        val center = portal.location.add(0.0, portal.interactionHeight * 0.35, 0.0)
        val spread = portal.interactionWidth * 0.21
        viewers.forEach { viewer ->
            particles.emit(viewer, center, Particle.REVERSE_PORTAL, 4, spread, portal.interactionHeight * 0.2, spread, 0.025)
        }
    }

    private const val RIM = .10f
    private val LIGHT = Display.Brightness(15, 15)
    private val RAID = Color.fromRGB(0xc778ff)
    private val DELIVERY = Color.fromRGB(0x45c8f5)
}
