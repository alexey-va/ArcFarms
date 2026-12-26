package ru.ruscrafting.farms.paper.farm.care

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.block.data.type.Beehive
import org.bukkit.entity.BlockDisplay
import org.bukkit.entity.Entity
import org.bukkit.entity.Interaction
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.ruscrafting.farms.config.FarmCareVisualSettings
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.domain.FarmPollination
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmFieldPoiVisibility
import kotlin.math.abs

/** One full honey block model and a matching click volume, both anchored at ground level. */
internal object FarmPollinationHive {
    private val size = FarmPollination.HIVE_SIZE.toFloat()

    fun vanilla(visual: FarmCareVisualSettings): Boolean =
        visual.customModelData == 0 && (visual.material == "BEEHIVE" || visual.material == "BEE_NEST")

    fun matches(active: List<Entity>): Boolean =
        active.filterIsInstance<BlockDisplay>().singleOrNull()?.block?.material == Material.BEEHIVE &&
            active.filterIsInstance<Interaction>().singleOrNull()?.let { it.interactionWidth == size && it.interactionHeight == size } == true

    fun spawn(runtime: FarmRuntime, at: Location, mark: (Entity) -> Unit): List<Entity> {
        val hive = Material.BEEHIVE.createBlockData() as Beehive
        hive.honeyLevel = hive.maximumHoneyLevel
        val flowers = runtime.state.careTargets.filter { it.role == FarmCareRole.FLOWER_PATCH }
        if (flowers.isNotEmpty()) {
            val dx = flowers.sumOf { it.position.x - at.x }
            val dz = flowers.sumOf { it.position.z - at.z }
            hive.facing = when {
                abs(dx) > abs(dz) -> if (dx > 0) BlockFace.EAST else BlockFace.WEST
                dz > 0 -> BlockFace.SOUTH
                else -> BlockFace.NORTH
            }
        }
        val base = if (at.y == at.blockY.toDouble() && at.blockY > at.world.minHeight) {
            when (at.world.getBlockAt(at.blockX, at.blockY - 1, at.blockZ).type) {
                Material.FARMLAND, Material.DIRT_PATH -> at.clone().subtract(0.0, 1.0 / 16.0, 0.0)
                else -> at
            }
        } else at
        val display = at.world.spawn(base, BlockDisplay::class.java) {
            it.isPersistent = false
            it.block = hive
            it.transformation = Transformation(Vector3f(-size / 2, 0f, -size / 2), Quaternionf(), Vector3f(size), Quaternionf())
            it.viewRange = FarmFieldPoiVisibility.fullField(runtime.settings.displayViewRange)
            it.isGlowing = true
            it.glowColorOverride = FarmCarePresentation.AMBER_COLOR
            mark(it)
        }
        try {
            val interaction = at.world.spawn(base, Interaction::class.java) {
                it.isPersistent = false
                it.interactionWidth = size
                it.interactionHeight = size
                it.isResponsive = true
                mark(it)
            }
            return listOf(display, interaction)
        } catch (failure: Exception) {
            display.remove()
            throw failure
        }
    }
}
