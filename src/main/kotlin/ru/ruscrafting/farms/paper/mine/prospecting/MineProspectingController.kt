package ru.ruscrafting.farms.paper.mine.prospecting

import net.kyori.adventure.text.Component
import org.bukkit.Sound
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.EngineResult
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.MineShiftEngine
import ru.ruscrafting.farms.domain.MineShiftEvent
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetCandidate
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetPool
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetStatus
import ru.ruscrafting.farms.domain.worksite.WorksiteObjectiveKey
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.MineRuntimeRegistry
import ru.ruscrafting.farms.paper.mine.MineTransitionCoordinator
import ru.ruscrafting.farms.paper.mine.index.MineAnchorRole
import ru.ruscrafting.farms.paper.mine.index.MineBlockIndex
import ru.ruscrafting.farms.paper.mine.recovery.MineBlockRecoveryController
import kotlin.math.absoluteValue

internal class MineProspectingController(
    private val registry: MineRuntimeRegistry,
    private val index: MineBlockIndex,
    private val recovery: MineBlockRecoveryController,
    private val transitions: MineTransitionCoordinator,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val clock: () -> Long,
    private val canStartLoading: (MineRuntime) -> Boolean,
    private val routeName: (MineRuntime, org.bukkit.entity.Player) -> Component = { runtime, _ ->
        Component.text(runtime.settings.id)
    },
) {
    fun onInteract(event: PlayerInteractEvent): Boolean {
        val clicked = event.clickedBlock ?: return false
        val runtime = registry.at(clicked.location) ?: return false
        if (runtime.settings.miningOnly || event.action != Action.RIGHT_CLICK_BLOCK) return false
        event.isCancelled = true
        if (!access.hasAccess(event.player, runtime.settings.permission)) {
            audience.sendChat(event.player, MessageKey.ZONE_LOCKED)
            return true
        }
        if (!index.contains(runtime.settings.id, clicked, MineAnchorRole.PROSPECT)) {
            remind(event.player, MessageKey.MINE_PROSPECT_REQUIRED)
            return true
        }
        if (!ensureStarted(runtime, event.player)) return true
        if (runtime.state.phase != MinePhase.PROSPECTING) {
            remind(event.player, MessageKey.MINE_TARGET_REQUIRED)
            return true
        }
        val objective = requireNotNull(runtime.state.objective)
        val target = objective.targets.firstOrNull { it.position == clicked.position() }
        if (target == null || target.status != ObjectiveTargetStatus.AVAILABLE) {
            remind(event.player, MessageKey.MINE_PROSPECT_REQUIRED)
            return true
        }
        val completed = ObjectiveTargetPool.complete(objective, target.id, event.player.uniqueId)
        if (!completed.accepted) return true
        val advanced = MineShiftEngine.prospect(
            runtime.state.copy(objective = completed.state), runtime.rules(), event.player.uniqueId,
        )
        val finalState = if (advanced.state.phase == MinePhase.MINING) {
            advanced.state.copy(objective = plan(runtime, MineAnchorRole.MINEABLE, "mining", runtime.rules().miningQuota))
        } else {
            advanced.state.copy(objective = completed.state)
        }
        transitions.apply(runtime, advanced.copy(state = finalState), event.player)
        return true
    }

    fun adminStart(runtime: MineRuntime, player: org.bukkit.entity.Player): Boolean = ensureStarted(runtime, player)

    fun autoStart(runtime: MineRuntime, player: org.bukkit.entity.Player): Boolean {
        if (!runtime.settings.miningOnly || runtime.state.phase != MinePhase.IDLE ||
            !recovery.canStart(runtime.settings.id) ||
            (index.loadedTargets(runtime.settings.id, MineAnchorRole.MINEABLE).isEmpty() &&
                index.loadedTargets(runtime.settings.id, MineAnchorRole.SUPPORT).isEmpty())) return false
        return ensureStarted(runtime, player)
    }

    private fun ensureStarted(runtime: MineRuntime, player: org.bukkit.entity.Player): Boolean {
        if (runtime.state.phase == MinePhase.COOLDOWN) return false.also { remind(player, MessageKey.COOLDOWN) }
        if (runtime.state.phase != MinePhase.IDLE) return true
        if (!recovery.canStart(runtime.settings.id)) return false.also { remind(player, MessageKey.MINE_RECOVERY_PENDING) }
        val order = runtime.nextOrder()
        val rules = runtime.rules(order)
        if ((!rules.miningOnly && (!hasCapacity(runtime, MineAnchorRole.PROSPECT, rules.prospectingQuota) || !canStartLoading(runtime))) ||
            (!rules.miningOnly && !hasCapacity(runtime, MineAnchorRole.MINEABLE, rules.miningQuota))) {
            remind(player, MessageKey.MINE_INDEX_SHORTAGE)
            return false
        }
        val started = MineShiftEngine.start(runtime.state, order.domain(), rules, clock())
        val objective = if (rules.miningOnly) null
        else plan(runtime, MineAnchorRole.PROSPECT, "prospecting", rules.prospectingQuota, started.state.sequence)
        transitions.apply(runtime, started.copy(state = started.state.copy(objective = objective)), player)
        if (rules.miningOnly) return true // The presenter owns personal titles, including late arrivals.
        audience.broadcast(
            listOf(runtime.region),
            MessageKey.MINE_STARTED,
            sound = Sound.BLOCK_IRON_DOOR_OPEN,
            title = true,
            valuesForPlayer = { viewer -> mapOf("route" to routeName(runtime, viewer)) },
        )
        return true
    }

    private fun hasCapacity(runtime: MineRuntime, role: MineAnchorRole, quota: Int): Boolean =
        candidates(runtime, role).size >= quota * runtime.rules(runtime.nextOrder()).targetMultiplier

    private fun plan(
        runtime: MineRuntime,
        role: MineAnchorRole,
        objectiveId: String,
        required: Int,
        sequence: Long = runtime.state.sequence,
    ) = ObjectiveTargetPool.plan(
        WorksiteObjectiveKey(runtime.settings.id, objectiveId, sequence),
        required,
        candidates(runtime, role),
    )

    private fun candidates(runtime: MineRuntime, role: MineAnchorRole): List<ObjectiveTargetCandidate> =
        index.loadedTargets(runtime.settings.id, role).filter { position ->
            val block = runtime.region.world.getBlockAt(position.x, position.y, position.z)
            block.type.name in runtime.settings.materialWeights &&
                (!runtime.settings.miningOnly || listOf(org.bukkit.block.BlockFace.UP, org.bukkit.block.BlockFace.NORTH,
                    org.bukkit.block.BlockFace.SOUTH, org.bukkit.block.BlockFace.EAST, org.bukkit.block.BlockFace.WEST)
                    .any { block.getRelative(it).isPassable })
        }.map { position ->
            ObjectiveTargetCandidate(
                "${role.name.lowercase()}_${token(position.x)}_${token(position.y)}_${token(position.z)}",
                position,
                ObjectiveTargetRole(role.name.lowercase()),
                score(runtime, position),
            )
        }

    private fun score(runtime: MineRuntime, position: WorksitePosition): Long {
        val center = runtime.region.bounds
        val dx2 = position.x.toLong() * 2L - center.minX - center.maxX
        val dy2 = position.y.toLong() * 2L - center.minY - center.maxY
        val dz2 = position.z.toLong() * 2L - center.minZ - center.maxZ
        return dx2 * dx2 + dy2 * dy2 + dz2 * dz2
    }

    private fun token(value: Int): String = if (value < 0) "m${value.toLong().absoluteValue}" else value.toString()

    private fun remind(player: org.bukkit.entity.Player, key: MessageKey, values: Map<String, Component> = emptyMap()) {
        audience.sendActionBar(player, key, values)
        audience.showScreenTitle(player, key, values, scope = "mine:${key.path}")
    }

    private fun org.bukkit.block.Block.position() = WorksitePosition(world.name, x, y, z)
}
