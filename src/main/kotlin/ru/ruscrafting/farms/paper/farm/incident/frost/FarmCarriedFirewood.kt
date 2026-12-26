package ru.ruscrafting.farms.paper.farm.incident.frost

import org.bukkit.Bukkit
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.config.FarmFrostSettings
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.MaterialRules
import java.util.UUID
import kotlin.math.cos
import kotlin.math.sin

internal fun interface FarmCarrierHeading {
    fun yaw(player: Player): Float
}

internal object PaperFarmCarrierHeading : FarmCarrierHeading {
    override fun yaw(player: Player) = player.bodyYaw
}

/** Core owns passenger lists and predicted movement. Only body rotation and pose change the local transform. */
internal class FarmCarriedFirewood(
    private val displays: PaperPacketDisplays,
    private val heading: FarmCarrierHeading,
) {
    private class Log(
        val zone: String, val sequence: Long, val display: PacketItemDisplay,
        var yaw: Float, var height: Double,
    )

    private val logs = mutableMapOf<UUID, Log>()

    fun has(zone: String) = logs.values.any { it.zone == zone }

    fun show(player: Player, runtime: FarmRuntime) {
        val zone = runtime.settings.id
        val current = logs[player.uniqueId]
        if (current != null) {
            if (current.zone == zone && current.sequence == runtime.state.sequence && current.display.isValid) return
            remove(player.uniqueId)
        }
        val settings = runtime.settings.specialIncidents.frost
        val yaw = heading.yaw(player)
        val height = player.height
        val at = player.location.apply { this.yaw = 0f; pitch = 0f }
        val display = displays.spawnItem(at, ItemStack(MaterialRules.material(settings.fuelMaterial)))
        try {
            display.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
            display.pauseWhenNotObserved = false
            display.viewRange = settings.carriedViewRange
            display.transformation = pose(settings, yaw, height)
            display.attachTo(player)
            logs[player.uniqueId] = Log(zone, runtime.state.sequence, display, yaw, height)
        } catch (failure: Exception) {
            display.remove()
            throw failure
        }
    }

    fun tick(runtime: FarmRuntime) {
        val iterator = logs.iterator()
        while (iterator.hasNext()) {
            val (id, log) = iterator.next()
            if (log.zone != runtime.settings.id) continue
            val player = Bukkit.getPlayer(id)
            if (player == null || !player.isOnline || player.isDead || player.world !== runtime.region.world ||
                log.sequence != runtime.state.sequence || !log.display.isValid) {
                iterator.remove()
                log.display.remove()
                continue
            }
            val yaw = heading.yaw(player)
            val height = player.height
            if (yaw == log.yaw && height == log.height) continue
            log.display.transformation = pose(runtime.settings.specialIncidents.frost, yaw, height)
            log.yaw = yaw
            log.height = height
        }
    }

    private fun pose(settings: FarmFrostSettings, bodyYaw: Float, height: Double): Transformation {
        val yaw = Math.toRadians(bodyYaw.toDouble())
        val back = settings.carriedForwardOffset
        // The native seat is at the player's current height. Keep the centre on the back, even when crouching.
        return Transformation(
            Vector3f((sin(yaw) * back).toFloat(), (settings.carriedYOffset - height).toFloat(), (-cos(yaw) * back).toFloat()),
            Quaternionf().rotateY(-yaw.toFloat()).rotateZ(Math.toRadians(-55.0).toFloat()),
            Vector3f(.24f, .86f, .24f).mul(settings.carriedScale),
            Quaternionf(),
        )
    }

    fun remove(playerId: UUID, zone: String? = null) {
        val current = logs[playerId] ?: return
        if (zone != null && current.zone != zone) return
        logs.remove(playerId)
        current.display.remove()
    }

    fun clear(zone: String? = null) {
        logs.entries.removeIf { (_, log) ->
            if (zone != null && log.zone != zone) return@removeIf false
            log.display.remove()
            true
        }
    }
}
