package ru.ruscrafting.farms.paper.mine.lift

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import ru.arc.config.Config
import ru.ruscrafting.farms.domain.mine.lift.MineLiftMotion
import java.nio.file.Path

private const val MINE_LIFT_CABIN_WALL_HEIGHT = 2.65
private const val MINE_LIFT_CABIN_HEIGHT = 2.83
private const val MINE_LIFT_CLEARANCE_ABOVE_STOP = 2.8
private val CASINO_LIFT_MESSAGE_KEYS = setOf("title", "description", "panel", "panel-ready", "panel-call", "near-panel")

internal data class LiftPoint(val x: Double, val y: Double, val z: Double, val yaw: Float = 0f) {
    fun location(world: World) = Location(world, x, y, z, yaw, 0f)
}

/** Cardinal side of the cabin that faces a floor landing. */
internal enum class MineLiftDoorSide { NORTH, EAST, SOUTH, WEST }

internal enum class MineLiftTheme(
    val floorMaterial: Material,
    val ceilingMaterial: Material,
    val cornerMaterial: Material,
    val wallMaterial: Material?,
    val windowMaterial: Material?,
    val doorMaterial: Material,
    val railMaterial: Material,
    val panelMaterial: Material,
    val lightMaterial: Material,
    val chainMaterial: Material,
    val doorTravel: Double,
    val enclosed: Boolean,
) {
    MINE(
        Material.SPRUCE_PLANKS,
        Material.DARK_OAK_PLANKS,
        Material.STRIPPED_SPRUCE_LOG,
        null,
        null,
        Material.IRON_BLOCK,
        Material.IRON_BLOCK,
        Material.WAXED_COPPER_BLOCK,
        Material.LANTERN,
        Material.IRON_CHAIN,
        doorTravel = 1.6,
        enclosed = false,
    ),
    CASINO(
        Material.SMOOTH_QUARTZ,
        Material.DARK_OAK_PLANKS,
        Material.STRIPPED_DARK_OAK_LOG,
        Material.SMOOTH_QUARTZ,
        Material.GRAY_STAINED_GLASS,
        Material.WAXED_EXPOSED_CUT_COPPER,
        Material.WAXED_EXPOSED_CUT_COPPER,
        Material.WAXED_CUT_COPPER,
        Material.SEA_LANTERN,
        Material.IRON_CHAIN,
        doorTravel = 1.1,
        enclosed = true,
    );

    val shaftClearanceAboveStop: Double =
        if (enclosed) MINE_LIFT_CABIN_WALL_HEIGHT + MINE_LIFT_CABIN_HEIGHT else MINE_LIFT_CLEARANCE_ABOVE_STOP

    val cabinWallHeight: Double get() = MINE_LIFT_CABIN_WALL_HEIGHT

    // Casino targets arrive every server tick; two client ticks absorb the
    // measured sub-tick delivery jitter without changing the trip trajectory.
    val positionInterpolationTicks: Int get() = if (this == CASINO) 2 else 1
    // One additional tick covers the client/server tick phase before dismount.
    val arrivalHoldTicks: Int get() = if (this == CASINO) positionInterpolationTicks + 1 else 0

    fun messagePath(key: String): String =
        if (this == CASINO && key in CASINO_LIFT_MESSAGE_KEYS) "mine-lift.casino.$key" else "mine-lift.$key"

    companion object {
        fun parse(value: String?): MineLiftTheme = when (value) {
            null, "mine" -> MINE
            "casino" -> CASINO
            else -> throw IllegalArgumentException("Mine lift theme must be mine or casino")
        }
    }
}

internal data class MineLiftFloor(val id: String, val y: Double, val exit: LiftPoint, val panel: LiftPoint)

internal data class MineLiftSettings(
    val id: String,
    val world: String,
    val x: Double,
    val z: Double,
    val width: Double,
    val depth: Double,
    val speed: Double,
    val floors: List<MineLiftFloor>,
    val theme: MineLiftTheme = MineLiftTheme.MINE,
) {
    fun contains(point: Location): Boolean = point.world.name == world &&
        kotlin.math.abs(point.x - x) < width / 2 + CABIN_SHAFT_MARGIN &&
        kotlin.math.abs(point.z - z) < depth / 2 + CABIN_SHAFT_MARGIN &&
        point.y in (floors.minOf { it.y } - 2)..(floors.maxOf { it.y } + 4)

    /** True only for an outside-to-cabin crossing through the configured landing doorway. */
    fun entersCabin(from: Location, to: Location, floorIndex: Int): Boolean {
        if (floorIndex !in floors.indices || from.world.name != world || to.world.name != world) return false
        if (contains(from) || !contains(to)) return false
        val floorY = floors[floorIndex].y
        if (kotlin.math.abs(from.y - floorY) > CABIN_ENTRY_VERTICAL_RANGE ||
            kotlin.math.abs(to.y - floorY) > CABIN_ENTRY_VERTICAL_RANGE) return false

        val sideSpan = when (openingSide(floorIndex)) {
            MineLiftDoorSide.WEST, MineLiftDoorSide.EAST -> depth / 2 - CABIN_ENTRY_CORNER_CLEARANCE
            MineLiftDoorSide.NORTH, MineLiftDoorSide.SOUTH -> width / 2 - CABIN_ENTRY_CORNER_CLEARANCE
        }
        return when (openingSide(floorIndex)) {
            MineLiftDoorSide.WEST -> from.x <= x - width / 2 - CABIN_SHAFT_MARGIN &&
                to.x > x - width / 2 - CABIN_SHAFT_MARGIN &&
                kotlin.math.abs(from.z - z) < sideSpan && kotlin.math.abs(to.z - z) < sideSpan
            MineLiftDoorSide.EAST -> from.x >= x + width / 2 + CABIN_SHAFT_MARGIN &&
                to.x < x + width / 2 + CABIN_SHAFT_MARGIN &&
                kotlin.math.abs(from.z - z) < sideSpan && kotlin.math.abs(to.z - z) < sideSpan
            MineLiftDoorSide.NORTH -> from.z <= z - depth / 2 - CABIN_SHAFT_MARGIN &&
                to.z > z - depth / 2 - CABIN_SHAFT_MARGIN &&
                kotlin.math.abs(from.x - x) < sideSpan && kotlin.math.abs(to.x - x) < sideSpan
            MineLiftDoorSide.SOUTH -> from.z >= z + depth / 2 + CABIN_SHAFT_MARGIN &&
                to.z < z + depth / 2 + CABIN_SHAFT_MARGIN &&
                kotlin.math.abs(from.x - x) < sideSpan && kotlin.math.abs(to.x - x) < sideSpan
        }
    }

    /** Ignores look-only motion; the walk-in menu latch resets after a real step away from the cabin. */
    fun movedAwayFromCabin(from: Location, to: Location): Boolean {
        if (from.world.name != world || to.world.name != world) return true
        val fromDistanceSquared = (from.x - x) * (from.x - x) + (from.z - z) * (from.z - z)
        val toDistanceSquared = (to.x - x) * (to.x - x) + (to.z - z) * (to.z - z)
        return toDistanceSquared - fromDistanceSquared > CABIN_WALK_AWAY_DISTANCE_SQUARED
    }

    // Floor stops describe cabin travel, not shaft bounds: the inaccessible pit continues below them.
    fun excludesEvent(point: Location): Boolean = point.world.name == world &&
        kotlin.math.abs(point.x - x) <= width / 2 + 2.5 &&
        kotlin.math.abs(point.z - z) <= depth / 2 + 2.5

    /** The cabin is an entity scene, so this is deliberately a soft reach bound around its live Y. */
    fun cabinContains(point: Location, cabinY: Double): Boolean = point.world.name == world &&
        kotlin.math.abs(point.x - x) <= width / 2 + 3.0 &&
        kotlin.math.abs(point.z - z) <= depth / 2 + 3.0 &&
        kotlin.math.abs(point.y - cabinY) <= 3.0

    /** Padded dimensions put the interaction ray in front of the illuminated display shell. */
    fun cabinHitboxBottomOffset(): Double = -CABIN_CLICK_BOTTOM_PADDING
    fun cabinHitboxWidth(): Double = maxOf(width, depth) + CABIN_CLICK_MARGIN * 2
    fun cabinHitboxHeight(): Double = CABIN_HEIGHT + CABIN_CLICK_MARGIN * 2

    fun openingSide(index: Int): MineLiftDoorSide {
        require(index in floors.indices)
        val exit = floors[index].exit
        val dx = exit.x - x
        val dz = exit.z - z
        // Exits are authored on a cardinal landing. For a malformed diagonal/center point,
        // preserve a deterministic side instead of rotating the scene unpredictably.
        return when {
            kotlin.math.abs(dx) > kotlin.math.abs(dz) -> if (dx < 0.0) MineLiftDoorSide.WEST else MineLiftDoorSide.EAST
            kotlin.math.abs(dz) > 0.0 -> if (dz < 0.0) MineLiftDoorSide.NORTH else MineLiftDoorSide.SOUTH
            dx < 0.0 -> MineLiftDoorSide.WEST
            else -> MineLiftDoorSide.EAST
        }
    }

    fun overlaps(other: MineLiftSettings): Boolean {
        if (world != other.world) return false
        fun overlap(leftMin: Double, leftMax: Double, rightMin: Double, rightMax: Double) =
            leftMin < rightMax && rightMin < leftMax
        return overlap(x - width / 2, x + width / 2, other.x - other.width / 2, other.x + other.width / 2) &&
            overlap(z - depth / 2, z + depth / 2, other.z - other.depth / 2, other.z + other.depth / 2) &&
            overlap(floors.minOf { it.y }, floors.maxOf { it.y } + 2.8,
                other.floors.minOf { it.y }, other.floors.maxOf { it.y } + 2.8)
    }

    companion object {
        private val ID_PATTERN = Regex("[a-z][a-z0-9_]{0,31}")
        private const val CABIN_HEIGHT = 2.83
        private const val CABIN_CLICK_MARGIN = .2
        private const val CABIN_SHAFT_MARGIN = .3
        private const val CABIN_ENTRY_CORNER_CLEARANCE = .5
        private const val CABIN_ENTRY_VERTICAL_RANGE = 1.25
        private const val CABIN_WALK_AWAY_DISTANCE_SQUARED = .1
        // The rendered floor starts at -.22; leave a small clearance below it so
        // an eye ray aimed at the lower frame still enters the interaction hitbox.
        private const val CABIN_CLICK_BOTTOM_PADDING = .24

        fun load(root: Path): MineLiftSettings? = loadAll(root).firstOrNull { it.id == "main" }

        fun loadAll(root: Path, report: (String, Throwable) -> Unit = { _, _ -> }): List<MineLiftSettings> {
            val config = Config(root, "modules/mine-lift.yml")
            val candidates = mutableListOf<MineLiftSettings>()

            fun add(id: String, prefix: String, enabled: Boolean) {
                if (!enabled) return
                runCatching { parse(config, id, prefix) }
                    .onSuccess(candidates::add)
                    .onFailure { report(id, it) }
            }

            add("main", "", config.booleanOrNull("enabled") == true)
            config.keys("additional-lifts").sorted().forEach { id ->
                if (id == "main" || id == "status" || !ID_PATTERN.matches(id)) {
                    report(id, IllegalArgumentException("Mine lift id must match ${ID_PATTERN.pattern} and cannot be main or status"))
                } else {
                    val prefix = "additional-lifts.$id"
                    add(id, prefix, config.booleanOrNull("$prefix.enabled") == true)
                }
            }

            val accepted = mutableListOf<MineLiftSettings>()
            candidates.forEach { candidate ->
                val conflict = accepted.firstOrNull(candidate::overlaps)
                if (conflict == null) {
                    accepted += candidate
                } else {
                    report(candidate.id, IllegalArgumentException("overlaps configured mine lift ${conflict.id}"))
                }
            }
            return accepted
        }

        private fun parse(config: Config, id: String, prefix: String): MineLiftSettings {
            require(id.matches(ID_PATTERN) && id != "status") { "Invalid or reserved mine lift id $id" }
            fun path(value: String) = if (prefix.isBlank()) value else "$prefix.$value"
            fun number(name: String): Double = requireNotNull(config.doubleOrNull(path(name))) { "Missing mine lift $id $name" }
                .also { require(it.isFinite()) { "Non-finite mine lift $id $name" } }
            fun point(name: String) = LiftPoint(number("$name.x"), number("$name.y"), number("$name.z"),
                (config.doubleOrNull(path("$name.yaw")) ?: 0.0).toFloat().also { require(it.isFinite()) })
            val ids = config.stringList(path("floor-order"))
            require(ids.size in 2..8 && ids.distinct().size == ids.size && ids.all { it.matches(ID_PATTERN) })
            val floors = ids.map { floorId ->
                MineLiftFloor(floorId, number("floors.$floorId.y"), point("floors.$floorId.exit"), point("floors.$floorId.panel"))
            }
            require(floors.map { it.y }.distinct().size == floors.size)
            require(floors.zipWithNext().all { (a, b) -> a.y - b.y >= 4 }) { "Lift floors must descend by at least four blocks" }
            val width = number("cabin.width").also { require(it in 1.8..6.5) }
            val depth = number("cabin.depth").also { require(it in 1.8..6.5) }
            return MineLiftSettings(
                id = id,
                world = requireNotNull(config.stringOrNull(path("world"))),
                x = number("cabin.x"),
                z = number("cabin.z"),
                width = width,
                depth = depth,
                speed = number("speed").also { require(it in 1.0..MineLiftMotion.MAX_SPEED) },
                floors = floors,
                theme = MineLiftTheme.parse(config.stringOrNull(path("theme"))),
            )
        }
    }
}
