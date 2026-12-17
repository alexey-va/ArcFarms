package ru.ruscrafting.farms.paper

import org.bukkit.Location
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import kotlin.math.abs

/** Paper synchronously forwards the seat teleport to its passenger, including PlayerTeleportEvent. */
internal class FarmSeederSeatTransport {
    private var moving: Move? = null

    fun owns(player: Player, destination: Location): Boolean {
        val move = moving ?: return false
        return move.player == player && move.region.contains(destination) &&
            abs(destination.x - move.at.x) < 0.01 && abs(destination.z - move.at.z) < 0.01 &&
            abs(destination.y - move.at.y) <= 1.0
    }

    fun move(seat: Interaction, at: Location, region: ActivityRegion): Boolean {
        val passenger = seat.passengers.filterIsInstance<Player>().singleOrNull() ?: return seat.teleport(at)
        val previous = moving
        moving = Move(passenger, at, region)
        return try {
            seat.teleport(at)
        } finally {
            moving = previous
        }
    }

    private data class Move(val player: Player, val at: Location, val region: ActivityRegion)
}
