package ru.ruscrafting.farms.paper.farm.incident.fire

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Display
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmFieldPoiVisibility
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort

/** One protected, credited fire and four client-side crests, all against the same face. */
internal class FarmBarnFlames(private val displays: PaperPacketDisplays, private val access: WorksiteAccessPort) {
    private val groups = mutableMapOf<String, PacketDisplayAudienceGroup>()
    private val parts = mutableMapOf<FireKey, List<PacketBlockDisplay>>()

    fun contains(key: FireKey): Boolean = parts.containsKey(key)

    fun show(runtime: FarmRuntime, key: FireKey, at: Location) {
        val group = groups.getOrPut(key.zoneId) {
            displays.createAudienceGroup { player ->
                runtime.region.contains(player.location) && access.hasAccess(player, runtime.settings.permission)
            }
        }
        val root = at.block.location
        val face = requireNotNull(FarmBarnInterior.attachment(at))
        val fire = Material.FIRE.createBlockData()
        parts[key] = crests.mapIndexed { index, crest ->
            val height = heights[if (key.index % 2 == 0) index else heights.lastIndex - index]
            val against = if (face.modX + face.modZ < 0) crest.inset else 1f - crest.inset - crest.depth
            val offset = if (face.modX == 0) Vector3f(crest.start, crest.lift, against) else Vector3f(against, crest.lift, crest.start)
            val scale = if (face.modX == 0) Vector3f(crest.width, height, crest.depth) else Vector3f(crest.depth, height, crest.width)
            displays.spawnBlock(root, fire).also { display ->
                display.audienceGroup = group
                display.viewRange = FarmFieldPoiVisibility.nearby(80f)
                display.brightness = fullLight
                display.isGlowing = true
                display.glowColorOverride = if (height > 0.9f) gold else ember
                display.transformation = Transformation(offset, Quaternionf(), scale, Quaternionf())
            }
        }
    }

    fun remove(key: FireKey) {
        parts.remove(key)?.forEach { it.remove() }
    }

    fun clear(zoneId: String) {
        parts.keys.filter { it.zoneId == zoneId }.forEach(::remove)
        groups.remove(zoneId)?.close()
    }

    fun cleanup() = groups.keys.toList().forEach(::clear)

    private data class Crest(val start: Float, val width: Float, val depth: Float, val inset: Float, val lift: Float)

    private companion object {
        val fullLight = Display.Brightness(15, 15)
        val ember = Color.fromRGB(0xff7626)
        val gold = Color.fromRGB(0xffbc41)
        val heights = floatArrayOf(0.64f, 1.06f, 0.94f, 0.72f)
        val crests = listOf(
            Crest(0.01f, 0.31f, 0.14f, 0.016f, 0.04f),
            Crest(0.21f, 0.37f, 0.21f, 0.036f, 0.13f),
            Crest(0.44f, 0.35f, 0.17f, 0.060f, 0.02f),
            Crest(0.72f, 0.27f, 0.15f, 0.024f, 0.10f),
        )
    }
}
