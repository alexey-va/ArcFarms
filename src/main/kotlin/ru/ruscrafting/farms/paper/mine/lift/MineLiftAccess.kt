package ru.ruscrafting.farms.paper.mine.lift

import org.bukkit.Location

/** Narrow maintenance surface for mine scenario owners. */
public interface MineLiftAccess {
    public data class FloorSnapshot(val id: String, val y: Double, val exit: Location, val panel: Location = exit)

    /** Full configured swept shaft, including clearance for event models. */
    public fun excludesEvent(point: Location): Boolean = false

    public fun floors(): List<FloorSnapshot>
    public fun isRiding(playerId: java.util.UUID): Boolean = false
    public fun beginMaintenance(ownerKey: String): Boolean
    public fun endMaintenance(ownerKey: String)
    public fun maintenanceReady(ownerKey: String): Boolean
}
