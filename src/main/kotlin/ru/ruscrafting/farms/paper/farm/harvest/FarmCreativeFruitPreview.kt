package ru.ruscrafting.farms.paper.farm.harvest

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.event.PacketListenerAbstract
import com.github.retrooper.packetevents.event.PacketListenerPriority
import com.github.retrooper.packetevents.event.PacketSendEvent
import com.github.retrooper.packetevents.netty.channel.ChannelHelper
import com.github.retrooper.packetevents.protocol.packettype.PacketType
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.entity.Player
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException

/** The real fruit and its durable journal are untouched by this client prediction. */
internal class FarmCreativeFruitPreview(private val corrections: FarmFruitCorrections) {
    private class Pending(val player: Player, val block: Block, val mask: AutoCloseable)
    private val pending = mutableMapOf<String, Pending>()

    fun begin(key: String, player: Player, block: Block) {
        if (player.gameMode != GameMode.CREATIVE || player.world !== block.world || !player.isOnline) return
        val mask = corrections.mask(player, block) ?: return
        pending[key] = Pending(player, block, mask)
        // Supply the predicted server state before the native dig acknowledgement, even if
        // Paper decides the interaction does not require an explicit block correction.
        player.sendBlockChange(block.location, Material.AIR.createBlockData())
    }

    fun finish(key: String, committed: Boolean) {
        val preview = pending.remove(key) ?: return
        preview.mask.close()
        val block = preview.block
        val player = preview.player
        if (!committed && player.isOnline && player.world === block.world &&
            block.world.isChunkLoaded(block.x shr 4, block.z shr 4)
        ) player.sendBlockChange(block.location, block.blockData)
    }

    fun clear() {
        pending.keys.toList().forEach { finish(it, committed = false) }
        corrections.close()
    }

    companion object {
        fun create(): FarmCreativeFruitPreview? = if (Bukkit.getPluginManager().isPluginEnabled("packetevents")) {
            FarmCreativeFruitPreview(PaperFarmFruitCorrections())
        } else null
    }
}

internal interface FarmFruitCorrections : AutoCloseable {
    fun mask(player: Player, block: Block): AutoCloseable?
}

/** No Bukkit objects on Netty. Only the puncher's original fruit correction is superseded. */
internal class FarmFruitCorrectionSet {
    private data class Cell(val channel: Any, val x: Int, val y: Int, val z: Int)
    private class Claim(val original: Int)
    private val active = ConcurrentHashMap<Cell, Claim>()
    val empty: Boolean get() = active.isEmpty()

    fun add(channel: Any, x: Int, y: Int, z: Int, original: Int): AutoCloseable {
        val cell = Cell(channel, x, y, z)
        val claim = Claim(original)
        active[cell] = claim
        return AutoCloseable { active.remove(cell, claim) }
    }

    fun masks(channel: Any, x: Int, y: Int, z: Int, state: Int): Boolean =
        active[Cell(channel, x, y, z)]?.original == state

    fun leaveWorld(channel: Any) { active.keys.removeIf { it.channel === channel } }
    fun clear() = active.clear()
}

private class PaperFarmFruitCorrections : PacketListenerAbstract(PacketListenerPriority.HIGHEST), FarmFruitCorrections {
    private val selections = FarmFruitCorrectionSet()
    private var listening = false

    override fun mask(player: Player, block: Block): AutoCloseable? {
        val api = PacketEvents.getAPI() ?: return null
        val channel = api.playerManager.getChannel(player) ?: return null
        val crop = when (block.type) {
            Material.MELON -> StateTypes.MELON
            Material.PUMPKIN -> StateTypes.PUMPKIN
            else -> return null
        }
        val original = WrappedBlockState.getDefaultState(api.serverManager.version.toClientVersion(), crop).globalId
        if (!listening) {
            api.eventManager.registerListener(this)
            listening = true
        }
        val claim = selections.add(channel, block.x, block.y, block.z, original)
        // Paper can queue the cancelled click's correction before the journal callback,
        // but Netty may encode it later. Retire on that connection in packet order.
        return AutoCloseable {
            try {
                ChannelHelper.runInEventLoop(channel) { claim.close() }
            } catch (_: RejectedExecutionException) {
                // A disconnected player's channel can stop before the journal write finishes.
                claim.close()
            }
        }
    }

    override fun onPacketSend(event: PacketSendEvent) {
        if (selections.empty || event.isCancelled) return
        when (event.packetType) {
            PacketType.Play.Server.RESPAWN -> selections.leaveWorld(event.channel)
            PacketType.Play.Server.BLOCK_CHANGE -> {
                val packet = WrapperPlayServerBlockChange(event)
                val point = packet.blockPosition
                if (selections.masks(event.channel, point.x, point.y, point.z, packet.blockId)) event.isCancelled = true
            }
        }
    }

    override fun close() {
        selections.clear()
        if (listening) PacketEvents.getAPI()?.eventManager?.unregisterListener(this)
        listening = false
    }
}
