package ru.ruscrafting.farms.paper.farm.scene

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.entity.Player
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.platform.FarmTextDisplayRenderer
import ru.ruscrafting.farms.paper.platform.FarmTextDisplayStyle
import java.util.UUID

/** A local harvest meter above the central arrival square, independent of the barn and its incidents. */
internal class FarmHarvestProgress(
    private val displays: PaperPacketDisplays,
    private val renderer: FarmTextDisplayRenderer,
    private val locale: ArcFarmsLocale,
    private val points: FarmPointProvider,
) {
    private data class Sign(val display: PacketTextDisplay, val percent: Int, val language: String, val at: Location)
    private val signs = mutableMapOf<String, MutableMap<UUID, Sign>>()
    private val style = FarmTextDisplayStyle(viewRange = 0.6f, backgroundColor = Color.fromARGB(168, 45, 28, 16))

    fun update(runtime: FarmRuntime, players: List<Player>) {
        val zone = runtime.settings.id
        val order = runtime.state.orderId?.let(runtime.orders::get) ?: return clear(zone)
        if (players.isEmpty()) return clear(zone)
        val at = anchor(runtime) ?: return clear(zone)
        val world = runtime.region.world
        val percent = (runtime.state.completed(order).toLong() * 100 / order.totalRequired).toInt().coerceIn(0, 100)
        val local = signs.getOrPut(zone) { mutableMapOf() }
        val visible = mutableSetOf<UUID>()
        for (player in players) {
            if (player.world !== world || player.location.distanceSquared(at) > 32.0 * 32.0) continue
            val id = player.uniqueId
            visible += id
            val language = locale.localeTag(player)
            val previous = local[id]
            if (previous != null && previous.display.isValid && previous.at == at &&
                previous.language == language && previous.percent == percent) continue
            val label = previous?.display?.takeIf { it.isValid } ?: displays.spawnText(at, Component.empty()).apply {
                isVisibleByDefault = false
                transformation = transformation.also { it.scale.set(1.5f) }
                showTo(player)
            }
            if (previous != null && previous.at != at) label.teleport(at)
            renderer.renderPacket(label, caption(player, percent), style)
            local[id] = Sign(label, percent, language, at)
        }
        local.entries.removeIf { (id, sign) ->
            (id !in visible).also { if (it) sign.display.remove() }
        }
        if (local.isEmpty()) signs.remove(zone)
    }

    private fun anchor(runtime: FarmRuntime): Location? {
        val region = runtime.region
        val world = region.world
        val travel = points.resolve(runtime, FarmPointKind.TRAVEL)
        val at = Location(world, travel.x, travel.y, travel.z)
        // The global destination can belong to another zone. Use this zone's own ground level then.
        if (travel.world != world.name || !region.contains(at)) {
            val bounds = region.bounds
            at.x = (bounds.minX + bounds.maxX + 1.0) / 2
            at.z = (bounds.minZ + bounds.maxZ + 1.0) / 2
            at.y = runtime.settings.delivery.y
        }
        // Leave the lower sight line for the cart portal and its caption on the same square.
        at.y += 5.75
        if (!world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4)) return null
        val top = at.clone().add(0.0, 0.8, 0.0)
        if (!region.contains(at) || !region.contains(top) || !at.block.type.isAir || !top.block.type.isAir) return null
        return at
    }

    private fun caption(player: Player, percent: Int): Component {
        val filled = percent / 10
        return locale.render(MessageKey.FARM_BARN_PROGRESS, player, mapOf("percent" to locale.text(percent)))
            .append(Component.newline())
            .append(Component.text("■".repeat(filled), TextColor.color(0xffc857)))
            .append(Component.text("□".repeat(10 - filled), TextColor.color(0xa9987c)))
    }

    fun clear(zone: String) {
        signs.remove(zone)?.values?.forEach { it.display.remove() }
    }

    fun cleanup() = signs.keys.toList().forEach(::clear)
}
