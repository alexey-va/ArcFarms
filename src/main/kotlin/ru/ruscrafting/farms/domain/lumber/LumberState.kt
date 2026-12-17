package ru.ruscrafting.farms.domain.lumber

import ru.ruscrafting.farms.domain.worksite.WorksiteObjectiveState
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import java.util.UUID

object LumberTiming {
    const val FALL_TICKS = 60
    const val CART_LOAD_TICKS = 60
    const val SAWMILL_LOAD_TICKS = 120
    const val SAW_PASS_TICKS = 240
    const val OUTPUT_SETTLE_TICKS = 20
    const val CRANE_TRANSFER_TICKS = 280
}

enum class LumberPhase {
    IDLE, CHOPPING, FALLING, DELIMBING, LOADING_CART, HAULING,
    LOADING_SAWMILL, SAWING, COLLECTING_BOARDS, CRANE_TRANSFER, DELIVERING,
    MARKING_STACK, SIGNALING_CRANE;

    val inYard: Boolean get() = this == MARKING_STACK || this == SIGNALING_CRANE
}

data class LumberBlockSnapshot(val position: WorksitePosition, val blockData: String)

/** Existing terrain is captured for presentation and validation; it is never written back. */
data class LumberTreeSnapshot(
    val root: WorksitePosition,
    val logs: List<LumberBlockSnapshot>,
    val leaves: List<LumberBlockSnapshot>,
    val fallX: Int = 1,
    val fallZ: Int = 0,
    val cartHome: LumberPose? = null,
) {
    // Derive from the snapshot, including saves made before wide trunks were grouped.
    val trunkWidth: Int get() = if (logs.count {
        val p = it.position
        p.y == root.y && p.x in root.x..root.x + 1 && p.z in root.z..root.z + 1
    } == 4) 2 else 1
    val blocks: List<LumberBlockSnapshot> get() = logs + leaves
    val maskedBlocks: List<LumberBlockSnapshot>
        get() = logs.filter { it.position.y >= root.y + 2 } + leaves
}

data class LumberPose(val world: String, val x: Double, val y: Double, val z: Double, val yaw: Float = 0f)

/** cart/cartCarrier hold the log. Board carrier/cart fields remain readable for retired manual deliveries. */
data class LumberState(
    val roundId: Long = 0L,
    val phase: LumberPhase = LumberPhase.IDLE,
    val phaseStartedAt: Long = 0L,
    val tree: LumberTreeSnapshot? = null,
    val chopHits: Int = 0,
    val branches: WorksiteObjectiveState? = null,
    val cart: LumberPose? = null,
    val cartCarrier: UUID? = null,
    val sawPasses: Int = 0,
    val sawRunning: Boolean = false,
    val boardsCarrier: UUID? = null,
    val boardCartLoaded: Boolean = false,
    val progressVersion: Long = 0L,
    val completedRounds: Long = 0L,
    val contributors: Map<UUID, Int> = emptyMap(),
    val incident: LumberIncidentState? = null,
    val incidentHandledRoundId: Long = 0L,
    val incidentGeneration: Long = 0L,
)

enum class LumberAction {
    CHOP_TREE, CUT_BRANCH, LOAD_CART, TAKE_CART, LOAD_SAWMILL, SAW_LEVER, COLLECT_BOARDS, DELIVER_BOARDS,
    START_CRANK, EXTINGUISH_SAWDUST,
    MARK_STACK, SIGNAL_CRANE,
}

data class LumberInput(val action: LumberAction, val index: Int = 0)

/** Renderer receives an immutable frame; all phase and saw clocks remain backend-owned. */
data class LumberVisualView(
    val state: LumberState,
    val phaseAgeTicks: Int,
    val viewers: Set<UUID>,
    val sawElapsedTicks: Int,
    val now: Long,
    val crankRadians: Double = 0.0,
    val chopHitAgeTicks: Int = Int.MAX_VALUE,
    val requiredChopHits: Int = 5,
)
