package ru.ruscrafting.farms.paper.mine.working

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MineWorkingPlacement
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.mine.point.MinePointDefaults

/** Reduced material fixture from the 2026-12-28 Spawn capture, X=71..122, Z=11..43.
 * The door, its beams and the furnished crosscut retain their obstructions. Unrelated
 * excavatable rock and open pockets beyond the entry are represented by stone.
 */
private fun compactMaterial(p: WorksitePosition): Material? {
    val x = p.x
    val y = p.y
    val z = p.z
    if (x !in 71..122 || z !in 11..43 || y !in 96..105 && y !in 110..119) return null
    return when {
        x == 73 && y == 113 && z == 28 -> Material.LANTERN
        x == 73 && y == 114 && z in 26..28 -> Material.STRIPPED_SPRUCE_WOOD
        x == 73 && y in 111..118 && z == 25 -> Material.STRIPPED_SPRUCE_LOG
        x == 71 && y == 100 && z == 27 -> Material.LANTERN
        x in 71..73 && z in 26..28 && (y in 97..99 || y in 111..113) -> Material.AIR
        x in 71..73 && z == 27 && (y == 96 || y == 110) -> Material.STONE_BRICKS
        x in 72..73 && z == 29 && y in 97..98 -> Material.TUFF
        x == 72 && y == 101 && z == 38 -> Material.SPRUCE_TRAPDOOR
        x == 75 && z == 43 && (y == 99 || y in 101..102) -> Material.SPRUCE_STAIRS
        x == 75 && z == 43 && y == 100 -> Material.LANTERN
        x == 75 && z == 43 && y in 103..104 -> Material.IRON_CHAIN
        x == 76 && z == 42 && y == 99 -> Material.COMPOSTER
        x == 76 && z == 43 && y in 99..104 -> Material.STRIPPED_SPRUCE_WOOD
        x == 77 && z == 43 && y in 100..103 -> Material.STRIPPED_SPRUCE_WOOD
        else -> Material.STONE
    }
}

class MineCompactWorkingClearanceTest : FunSpec({
    val world = "rc_atelier_compact_mine"
    val points = requireNotNull(MinePointDefaults().zone("old_shafts", world)).workings
    val top = points.getValue("working_1").workingPlacement("top")
    val middle = points.getValue("working_2").workingPlacement("middle")

    test("current drive and both railway incidents fit the real doorways without touching the service alcove") {
        val protected = setOf(Material.SPRUCE_STAIRS, Material.SPRUCE_TRAPDOOR, Material.COMPOSTER)
        for ((type, point) in listOf(
            MineIncidentType.TUNNEL_DRIVE to top,
            MineIncidentType.RAIL_EXTENSION to middle,
            MineIncidentType.TRACK_DAMAGE to middle,
        )) {
            for (seed in listOf(0L, 18L, 42L, -47L)) {
                val plan = MineWorkingLayout.plan(type, point.copy(layoutSeed = seed))
                MineWorkingPlanner.rejection(plan, ::compactMaterial) shouldBe null
                plan.blocks.keys.none { compactMaterial(it) in protected } shouldBe true
                if (type == MineIncidentType.RAIL_EXTENSION) {
                    val exit = MineDriveLayout.returnPoint(plan.placement, rail = true)
                    plan.blocks[exit] shouldBe "minecraft:air"
                    plan.blocks[exit.copy(y = exit.y + 1)] shouldBe "minecraft:air"
                }
                val foreign = point.position(0, 2, 5)
                for (material in listOf(Material.BARREL, Material.CHEST, Material.COMPOSTER)) {
                    val rejection = MineWorkingPlanner.rejection(plan) { if (it == foreign) material else compactMaterial(it) }
                    (rejection != null) shouldBe true
                }
            }
        }
    }

    test("v10 replay keeps its wide doorway and exposes both historical placement failures") {
        val old = MineWorkingLayout.plan(MineIncidentType.RAIL_EXTENSION, middle.copy(geometryVersion = 10))
        MineWorkingPlanner.rejection(old, ::compactMaterial) shouldBe "shell_not_geological"
        MineWorkingPlanner.rejection(old) { p ->
            if (p.z >= 38) Material.STONE else compactMaterial(p)
        } shouldBe "entry_not_clear"
        MineDriveLayout.radius(1, 10, rail = true) shouldBe 2
        MineDriveLayout.radius(3, 10, rail = true) shouldBe 15
    }

    test("v11 chassis and cutter leave the three-wide entry and reach the last chamber in one straight drive") {
        val plan = MineWorkingLayout.plan(MineIncidentType.RAIL_EXTENSION, middle)
        val version = middle.geometryVersion
        version shouldBe MineWorkingPlacement.CURRENT_GEOMETRY_VERSION
        MineDriveLayout.radius(1, version, rail = true) shouldBe 1
        for (tenth in 20..430) {
            val forward = tenth / 10.0
            val cells = MineDriveMotion.footprint(0.0, forward, 0f) +
                MineDriveMotion.cutterFootprint(0.0, forward, 0f, version, rail = true)
            cells.all { (s, f) ->
                MineDriveLayout.insideBoundary(s, f, version, rail = true) &&
                    (1..4).all { up -> middle.position(s, up, f) in plan.blocks }
            } shouldBe true
        }
        MineDriveLayout.reached(0.0, 43.0, version, rail = true) shouldBe true
    }
})
