package ru.ruscrafting.farms.paper.lumber.scene

import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.joml.Vector3f
import ru.ruscrafting.farms.config.LumbermillSettings
import ru.ruscrafting.farms.domain.lumber.LumberAction
import ru.ruscrafting.farms.domain.lumber.LumberInput
import ru.ruscrafting.farms.domain.lumber.LumberPhase
import ru.ruscrafting.farms.domain.lumber.LumberPose
import ru.ruscrafting.farms.domain.lumber.LumberState
import ru.ruscrafting.farms.paper.lumber.sawmill.CedarSawmillController

/** The two aisle-facing stacks and the north post of the outdoor crane in lumber-area.snapshot.json. */
internal object LumberYard {
    private const val WORLD = CedarSawmillController.WORLD_NAME
    private val spruce = LumberPose(WORLD, 221.5, 74.5, 182.5)
    private val oak = LumberPose(WORLD, 231.5, 74.5, 181.5)
    private val panel = LumberPose(WORLD, 226.5, 76.4, 192.845)

    private fun stack(state: LumberState) = if (state.completedRounds % 8L == 2L) spruce else oak

    fun target(state: LumberState): LumberPose = if (state.phase == LumberPhase.MARKING_STACK) stack(state) else panel

    /** Protect both stockpiles and the crane uprights between dispatches as well. */
    fun protectsTimber(block: Block): Boolean = with(block) {
        world.name == WORLD && when {
            x in 218..221 && y in 74..75 && z in 175..183 -> type == Material.SPRUCE_LOG
            x in 231..235 && y in 74..76 && z in 177..183 -> type == Material.OAK_LOG
            x in 224..226 && y in 74..92 && z in 193..195 -> type == Material.SPRUCE_LOG || type == Material.SPRUCE_WOOD
            else -> false
        }
    }

    fun guide(state: LumberState, x: Double, z: Double): LumberPose = when {
        x < 200 && z < 195 -> LumberSceneGeometry.receivingCenter()
        x < 202 -> LumberPose(WORLD, 202.5, 74.0, 207.5)
        z >= 203 && x < 229 -> LumberPose(WORLD, 230.5, 73.0, 207.5)
        z > 197 -> LumberPose(WORLD, 230.5, 74.0, 190.5)
        z > 190 && state.phase == LumberPhase.MARKING_STACK -> LumberPose(WORLD, 226.5, 74.0, 185.5)
        else -> target(state)
    }

    /** An unloaded chunk is unknown. Never fetch it synchronously or complete an active task on unload. */
    fun available(world: World, rules: LumbermillSettings, state: LumberState): Boolean? {
        val at = stack(state)
        val x = at.x.toInt()
        val z = at.z.toInt()
        if (world.name != WORLD || !rules.worksite.contains(x, 74, z) || !rules.worksite.contains(226, 76, 192)) return false
        if (!world.isChunkLoaded(x shr 4, z shr 4) || !world.isChunkLoaded(226 shr 4, 192 shr 4) ||
            !world.isChunkLoaded(226 shr 4, 185 shr 4)) return null
        val wood = if (at == spruce) Material.SPRUCE_LOG else Material.OAK_LOG
        return world.getBlockAt(x, 74, z).type == wood && world.getBlockAt(226, 76, 193).type == Material.SPRUCE_LOG &&
            world.getBlockAt(226, 76, 192).type.isAir && world.getBlockAt(226, 74, 185).type.isAir &&
            world.getBlockAt(226, 75, 185).type.isAir
    }

    fun parts(state: LumberState): List<LumberSceneGeometry.Part> {
        val at = stack(state)
        val center = LumberSceneGeometry.vector(at)
        if (state.phase == LumberPhase.MARKING_STACK) {
            val log = if (at == spruce) "spruce_log" else "oak_log"
            return listOf(LumberSceneGeometry.Part("yard-stack", center, Vector3f(1.002f),
                block = "minecraft:${log}[axis=z]", action = LumberInput(LumberAction.MARK_STACK)))
        }
        val button = LumberSceneGeometry.vector(panel)
        return listOf(
            LumberSceneGeometry.Part("yard-mark", center.add(if (at == spruce) .52f else -.52f, 0f, 0f),
                Vector3f(.04f, .52f, .52f), block = "minecraft:yellow_terracotta"),
            LumberSceneGeometry.Part("yard-panel", Vector3f(button.x, button.y, 192.96f),
                Vector3f(.76f, .76f, .08f), block = "minecraft:polished_deepslate"),
            LumberSceneGeometry.Part("yard-call", button, Vector3f(.50f, .50f, .15f),
                block = "minecraft:redstone_block", action = LumberInput(LumberAction.SIGNAL_CRANE)),
        )
    }
}
