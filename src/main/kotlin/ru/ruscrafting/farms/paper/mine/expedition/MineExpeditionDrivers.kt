package ru.ruscrafting.farms.paper.mine.expedition

import org.bukkit.entity.Player
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionStage
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionState
import java.util.UUID

/** A ride belongs to its first operator until the machine parks or the operator leaves. */
internal class MineExpeditionDrivers(private val machinery: MineExpeditionMachinery) {
    class Driver(val scene: MineExpeditionScene, val playerId: UUID, val stage: MineExpeditionStage, var nextStepAt: Long) {
        var started = false
    }

    private val active = mutableMapOf<String, Driver>()

    operator fun get(scope: String) = active[scope]

    fun start(scope: String, scene: MineExpeditionScene, state: MineExpeditionState, player: Player, now: Long): Boolean {
        if (scope in active || !machinery.canBoard(scene, state, player)) return false
        active[scope] = Driver(scene, player.uniqueId, state.stage, now)
        return true
    }

    fun stop(scope: String) {
        active.remove(scope)?.let { machinery.park(it.scene) }
    }

    fun release(player: Player) {
        machinery.release(player)
        if (active.isEmpty()) return
        active.filterValues { it.playerId == player.uniqueId }.keys.forEach(::stop)
    }

    fun clear() = active.clear()
}
