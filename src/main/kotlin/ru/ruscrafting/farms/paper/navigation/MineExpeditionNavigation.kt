package ru.ruscrafting.farms.paper.navigation

import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerTeleportEvent
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind
import ru.ruscrafting.farms.paper.ActivityRegion
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import kotlin.math.floor

/** A menu carries only the incident identity. Coordinates and access are read again on arrival. */
internal data class MineExpeditionRoute(
    val zoneId: String,
    val sequence: Long,
    val nonce: Long,
    val kind: MineExpeditionKind,
    val ready: Boolean,
)

internal data class MineExpeditionGate(val route: MineExpeditionRoute, val surface: Location, val region: ActivityRegion)

internal fun interface MineExpeditionGates {
    fun gateFor(player: Player): MineExpeditionGate?
}

/** Public shortcut ends on the mine side. Only the portal may start a durable underground visit. */
internal class MineExpeditionNavigation(
    private val gates: MineExpeditionGates?,
    private val travel: ActivityTravelService,
    private val access: WorksiteAccessPort,
    private val tasks: WorksiteTaskPort,
    private val locale: ArcFarmsLocale,
) {
    fun route(player: Player): MineExpeditionRoute? = gate(player)?.route

    private fun gate(player: Player): MineExpeditionGate? {
        if (gates == null || !access.isOperational() || !player.isOnline || player.isDead ||
            player.gameMode == GameMode.SPECTATOR || player.isInsideVehicle || access.isAdminEditing(player) ||
            !travel.canNavigate(ActivityKind.MINE) || !travel.canAccess(player, ActivityKind.MINE)) return null
        return gates.gateFor(player)
    }

    fun go(player: Player, expected: MineExpeditionRoute? = null) {
        val gate = gate(player)
        if (gate == null || expected != null && gate.route != expected) {
            notice(player, if (expected == null) "route-idle" else "route-expired")
            return
        }
        if (!gate.route.ready) return notice(player, "preparing")
        if (!access.allowInteraction("expedition-approach:${player.uniqueId}", 2_000L)) return
        val world = gate.surface.world
        val options = candidates(gate.surface)
        val loaded = options.firstOrNull { safe(it, gate.region) }
        if (loaded != null) return arrive(player, loaded)
        val front = options.first()
        val cx = front.blockX shr 4
        val cz = front.blockZ shr 4
        if (world.isChunkLoaded(cx, cz)) return failed(player)
        val token = tasks.lifecycleToken()
        val start = player.location
        player.sendActionBar(locale.render(MessageKey.TRAVEL_PREPARING, player))
        // Do not generate terrain, and never move a player who left while the approach loaded.
        world.getChunkAtAsync(cx, cz, false).whenComplete { chunk, failure ->
            tasks.runSync(token) {
                if (!access.isOperational() || !player.isOnline || player.world !== start.world ||
                    player.location.distanceSquared(start) > 16.0) return@runSync
                val current = this.gate(player)
                when {
                    failure != null || chunk == null -> failed(player)
                    current?.route != gate.route || current.surface != gate.surface -> notice(player, "route-expired")
                    else -> options.firstOrNull { safe(it, current.region) }?.let { arrive(player, it) } ?: failed(player)
                }
            }
        }
    }

    private fun arrive(player: Player, destination: Location) {
        if (!player.teleport(destination, PlayerTeleportEvent.TeleportCause.PLUGIN) ||
            player.world !== destination.world || player.location.distanceSquared(destination) > 4.0) return failed(player)
        notice(player, "route-arrived")
    }

    private fun failed(player: Player) = player.sendMessage(locale.render(MessageKey.TRAVEL_FAILED, player))
    private fun notice(player: Player, key: String) = player.sendActionBar(locale.renderPath("mine.expedition.$key", player))

    internal companion object {
        /** Stand in front of the frame, never in the hitbox. The gate is two-sided. */
        fun candidates(surface: Location): List<Location> {
            val normal = surface.clone().apply { pitch = 0f }.direction
            return listOf(3.0, 2.0, -3.0, -2.0).map { offset ->
                surface.clone().add(normal.clone().multiply(offset)).apply {
                    x = floor(x) + 0.5
                    z = floor(z) + 0.5
                    direction = surface.toVector().subtract(toVector()).setY(0)
                }
            }
        }

        fun safe(at: Location, region: ActivityRegion): Boolean {
            val world = at.world
            if (world !== region.world || !region.contains(at) || at.blockY <= world.minHeight ||
                at.blockY + 1 >= world.maxHeight || !world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4) ||
                !world.worldBorder.isInside(at)) return false
            val floor = world.getBlockAt(at.blockX, at.blockY - 1, at.blockZ)
            return floor.type.isSolid && floor.type !in unsafeGround && floor.boundingBox.maxY == at.y &&
                clear(at.block.type) && clear(world.getBlockAt(at.blockX, at.blockY + 1, at.blockZ).type)
        }

        private fun clear(type: Material) = type.isAir || type == Material.LIGHT

        private val unsafeGround = setOf(Material.MAGMA_BLOCK, Material.CACTUS, Material.CAMPFIRE,
            Material.SOUL_CAMPFIRE, Material.POWDER_SNOW, Material.POINTED_DRIPSTONE)
    }
}
