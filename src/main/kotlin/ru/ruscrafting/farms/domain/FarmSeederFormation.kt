package ru.ruscrafting.farms.domain

import kotlin.math.hypot

/** A bounded world position occupied by one working animal in the field rig. */
data class FarmMachinePosition(
    val world: String,
    val x: Double,
    val y: Double,
    val z: Double,
) {
    init {
        require(DomainIdentifiers.isWorld(world)) { "Farm machine world is invalid" }
        require(x.isFinite() && y.isFinite() && z.isFinite()) { "Farm machine position is invalid" }
    }
}

/** Plans a horse-drawn row with evenly spaced working animals ahead of the rider. */
object FarmSeederFormation {
    fun scheduled(sequence: Long, every: Int): Boolean =
        every > 0 && Math.floorMod(sequence - 1L, every.toLong()) == 0L

    fun horse(patch: Collection<FarmPlotPosition>, x: Double, z: Double): FarmCareTarget {
        val first = patch.minWith(compareBy<FarmPlotPosition> {
            val dx = it.x + 0.5 - x
            val dz = it.z + 0.5 - z
            dx * dx + dz * dz
        }.thenBy(FarmPlotPosition::x).thenBy(FarmPlotPosition::z))
        return horseAt(first)
    }

    private fun horseAt(first: FarmPlotPosition) = FarmCareTarget(0, FarmCareRole.SEEDER_HORSE,
        FarmPointPosition(first.world, first.x + 0.5, first.y + 1.05, first.z + 0.5))

    /** Old builds exposed the machine field as a manual objective until the next care tick. */
    fun recover(state: FarmShiftState, every: Int, manualMax: Int): FarmShiftState {
        if (state.phase != FarmPhase.PREPARATION && state.phase != FarmPhase.PLANTING) return state
        val patch = state.preparationPatch
        if (patch.isEmpty() || !scheduled(state.sequence, every)) return state
        if (patch.size <= manualMax && (state.phase == FarmPhase.PLANTING || state.preparationProgress > 0)) return state
        val done = if (state.phase == FarmPhase.PLANTING) state.plantedPlots else state.tilledPlots
        val anchor = patch.firstOrNull { it !in done } ?: patch.first()
        val horse = horseAt(anchor)
        return FarmShiftEngine.startCare(state, FarmCareType.SEEDER, listOf(horse), resumeSeeder = true).state
    }

    fun pigPositions(
        world: String,
        horseX: Double,
        horseY: Double,
        horseZ: Double,
        directionX: Double,
        directionZ: Double,
        pigCount: Int,
        leadDistance: Double,
        spacing: Double,
    ): List<FarmMachinePosition> {
        require(pigCount in 1..5) { "Farm seeder pig count must be in 1..5" }
        require(leadDistance.isFinite() && leadDistance in 1.0..6.0) {
            "Farm seeder lead distance must be in 1..6"
        }
        require(spacing.isFinite() && spacing in 0.6..3.0) { "Farm seeder pig spacing must be in 0.6..3" }
        val length = hypot(directionX, directionZ)
        val forwardX = if (length > MIN_DIRECTION_LENGTH) directionX / length else 0.0
        val forwardZ = if (length > MIN_DIRECTION_LENGTH) directionZ / length else 1.0
        val rightX = -forwardZ
        val rightZ = forwardX
        val center = (pigCount - 1) / 2.0
        return List(pigCount) { index ->
            val lateral = (index - center) * spacing
            FarmMachinePosition(
                world = world,
                x = horseX + forwardX * leadDistance + rightX * lateral,
                y = horseY,
                z = horseZ + forwardZ * leadDistance + rightZ * lateral,
            )
        }
    }

    private const val MIN_DIRECTION_LENGTH = 1.0e-6
}
