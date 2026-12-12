package ru.ruscrafting.farms.paper.mine.expedition

import org.bukkit.Location
import org.bukkit.Material
import ru.ruscrafting.farms.paper.ActivityRegion
import ru.ruscrafting.farms.paper.mine.lift.MineLiftAccess
import kotlin.math.abs
import ru.ruscrafting.farms.domain.mine.expedition.ExpeditionPoint
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionAction
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionEngine
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionMotion
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionPlan
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionStage
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionState

/** Geometry only. WorksiteExpeditionTravel owns the return record and both teleports. */
internal object MineExpeditionPortalPolicy {
    data class Entrance(val id: String, val at: Location, val returnAt: Location)

    /** At the rail opposite each door, leaving the lift exit and the crosswalk clear. */
    fun entrances(surface: Location, region: ActivityRegion, floors: List<MineLiftAccess.FloorSnapshot>): List<Entrance> {
        if (!region.contains(surface)) return emptyList()
        val landings = floors.mapNotNull { floor ->
            if (!region.contains(floor.exit)) return@mapNotNull null
            val exit = floor.exit.clone().apply { pitch = 0f }
            val at = exit.clone().add(exit.direction.multiply(2.0))
            if (!region.contains(at)) return@mapNotNull null
            exit.yaw = Location.normalizeYaw(exit.yaw + 180f)
            at.yaw = exit.yaw
            Entrance("enter_" + floor.id, at, exit)
        }
        // Keep authored gates independent of a distant lift or a different mine.
        if (landings.none { it.returnAt.distanceSquared(surface) <= 64.0 })
            return listOf(Entrance("enter", surface, surface))
        return landings.sortedByDescending { it.at.y }
    }

    fun nearest(entrances: List<Entrance>, region: ActivityRegion, player: Location): Entrance? =
        if (region.contains(player)) entrances.minByOrNull { abs(it.at.y - player.y) } else entrances.firstOrNull()

    fun faceDescentLift(scene: MineExpeditionScene, at: Location): Location {
        if (scene.plan.kind != MineExpeditionKind.LAST_DESCENT) return at
        val stop = scene.plan.routes.getValue("lift").minBy { abs(scene.at(it).y - at.y) }
        val direction = scene.at(stop).toVector().subtract(at.toVector()).setY(0)
        if (direction.lengthSquared() > 0) at.direction = direction
        return at
    }

    fun returnStationIds(plan: MineExpeditionPlan): List<String> = when (plan.kind) {
        // The factory has one authored doorway, even if a legacy plan has a separate exit.
        MineExpeditionKind.DEAD_FACTORY -> listOf("entry")
        else -> listOf("entry", "exit").distinctBy { plan.stations.getValue(it) }
    }

    /** Return from each fixed landing even if the lift has left the player behind. */
    fun landingReturns(plan: MineExpeditionPlan): Map<String, ExpeditionPoint> {
        if (plan.kind != MineExpeditionKind.LAST_DESCENT) return emptyMap()
        val middle = plan.stations.getValue("lift_middle")
        return if (plan.spawn == plan.exit) {
            mapOf(
                "middle_landing" to middle.offset(dx = 2, dz = 10),
                "bottom_landing" to plan.stations.getValue("lift_bottom").offset(dx = 6, dz = 7),
            )
        } else {
            // The older bottom hall already has its own exit.
            mapOf("middle_landing" to middle.offset(dz = 14))
        }
    }

    /** Start clear of the portal plane, facing into the room. */
    fun arrival(kind: MineExpeditionKind, entry: Location): Location =
        entry.clone().apply {
            val north = kind != MineExpeditionKind.DRILLING_ARK
            z += if (north) -3.0 else 2.0
            yaw = if (north) 180f else 0f
            pitch = 0f
        }

    /**
     * A returning miner cannot call the lift from above. Meet a moving car at the
     * next fixed landing. If the driver left mid-ride, board the stationary deck
     * itself so a solo player can restart the trip from the saved step.
     */
    fun descentArrival(plan: MineExpeditionPlan, state: MineExpeditionState, driving: Boolean): ExpeditionPoint {
        val lift = plan.routes.getValue("lift")
        if (MineExpeditionEngine.action(state) == MineExpeditionAction.MOTION) {
            if (driving) return MineExpeditionMotion.points(plan, state).last().offset(dz = 4)
            if (state.motionStep > 0) {
                val deck = MineExpeditionMotion.position(plan, state)
                // One step back keeps both the console and the labelled lever in view.
                return if (MineExpeditionEngine.isModernLastDescent(state)) deck.offset(dz = 1) else deck
            }
        }
        return when (state.stage) {
            MineExpeditionStage.DESCENT_MIDDLE -> plan.spawn.offset(dz = -3)
            MineExpeditionStage.DESCENT_COUNTERWEIGHTS, MineExpeditionStage.DESCENT_POWER_CELLS,
            MineExpeditionStage.DESCENT_BOTTOM -> lift[1].offset(dz = 4)
            MineExpeditionStage.DESCENT_CORE_VALVES, MineExpeditionStage.DESCENT_ENGINE -> lift.last().offset(dz = 4)
            else -> error("No active descent landing for ${state.stage}")
        }
    }

    /** Aim from standing eye height at the middle of the two-block control hitbox. */
    fun faceLiftControl(at: Location, control: Location) {
        at.direction = control.toVector().subtract(at.toVector()).add(org.bukkit.util.Vector(0.0, 1.0 - 1.62, 0.0))
    }

    fun safeArrival(destination: Location): Boolean {
        val world = destination.world
        if (!world.isChunkLoaded(destination.blockX shr 4, destination.blockZ shr 4) ||
            destination.blockY !in world.minHeight + 1 until world.maxHeight - 1) return false
        val feet = destination.block
        val floor = feet.getRelative(0, -1, 0).type
        val head = feet.getRelative(0, 1, 0)
        return floor.isSolid && floor !in unsafeFloor &&
            feet.isPassable && !feet.isLiquid && feet.type !in unsafeFloor &&
            head.isPassable && !head.isLiquid && head.type !in unsafeFloor
    }

    private val unsafeFloor = setOf(Material.MAGMA_BLOCK, Material.CAMPFIRE, Material.SOUL_CAMPFIRE, Material.CACTUS,
        Material.FIRE, Material.SOUL_FIRE, Material.POWDER_SNOW, Material.SWEET_BERRY_BUSH)
}
