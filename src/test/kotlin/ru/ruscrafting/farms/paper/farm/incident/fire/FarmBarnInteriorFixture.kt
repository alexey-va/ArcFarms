package ru.ruscrafting.farms.paper.farm.incident.fire

import org.bukkit.Material
import org.bukkit.World
import ru.ruscrafting.farms.config.CuboidBounds

// Captured sp11 aisle, x147..168 z511..522, translated into the scenario world's loaded chunks.
// Rows run north to south. Other solid materials are obstacles, including lanterns and partitions.
internal val barnInteriorBounds = CuboidBounds(37, 66, 37, 58, 68, 48)

internal fun installBarnInterior(world: World) {
    interiorRows.forEachIndexed { index, row ->
        row.forEachIndexed cell@ { column, material ->
            val block = world.getBlockAt(37 + column, 66 + index / 12, 37 + index % 12)
            block.type = when (material) {
                'S' -> Material.SPRUCE_WOOD
                'M' -> Material.MANGROVE_PLANKS
                'H' -> Material.HAY_BLOCK
                'B' -> Material.BARREL
                '#' -> Material.STONE
                else -> return@cell
            }
        }
    }
}

private val interiorRows = listOf(
    // Y48
    "#...##....#M....#M##MM",
    "#...SS#..#SS#..#SHHHH#",
    "M.................HH.M",
    "S....................S",
    "#.....................",
    "#.....................",
    "#.....................",
    "M....SSSSSS....S......",
    "S.........S....S...#.S",
    "#.........S....S..####",
    "#....S....SBBBBS..####",
    "##M###M#M#######M#####",
    // Y49
    "M...M#....M#....MM####",
    "##.#SS#..#SS#..#SHHH.#",
    "#.................H..#",
    "S....................S",
    "M.....................",
    "#.....................",
    "#.....................",
    "#....S#...S....S......",
    "S.........#....#.....S",
    "#..................##M",
    "M....S....SBBBBS..####",
    "####M##M###M###M###M##",
    // Y50
    "M...M#....M#....M##M#M",
    "#...SS....SS....S..H.#",
    "#....................M",
    "S....................S",
    "M.....................",
    "#.....................",
    "#.....................",
    "#....S....S....S......",
    "S....................S",
    "M....................#",
    "#....S....S.BB.S...###",
    "M#M######MM##MM##M###M",
    // Y51
    "#################M##M#",
    "#.#.SS.##.SS.##.S.##.M",
    "M....................#",
    "S....................S",
    "#....................#",
    "M....................#",
    "#....................M",
    "M.##.S.##.S.##.S.....#",
    "S....#....#....#.....S",
    "#....................#",
    "#....S....S....S....#M",
    "M###M#MM#####M##M##M##",
)
