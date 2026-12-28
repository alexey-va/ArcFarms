package ru.ruscrafting.farms.paper.mine.point

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import ru.ruscrafting.farms.paper.mine.point.MineGalleryPath.Stop
import kotlin.math.hypot

class MineGalleryPathTest : FunSpec({
    val world = "rc_atelier_compact_mine"
    val map = requireNotNull(MinePointDefaults.gallery("old_shafts", world))
    fun at(p: Stop, y: Int = 97) = Location(null, p.x + .5, y.toDouble(), p.z + .5)
    fun door(p: Stop) = map.next(at(p), null, toDoor = true)

    test("the mining route leaves the landing on boards before pointing to ore beyond the open shaft") {
        val landing = Stop(28, 43)
        val turn = Stop(28, 35)
        val west = Stop(27, 35)
        val exit = Stop(25, 33)
        val goldAndIron = Location(null, 18.0, 98.5, 42.0)
        val coal = Location(null, 18.0, 113.5, 30.0)
        map.towardsOre(at(landing), goldAndIron) shouldBe turn
        map.towardsOre(at(Stop(24, 43)), goldAndIron) shouldBe landing
        map.towardsOre(at(Stop(28, 37)), goldAndIron) shouldBe turn
        map.towardsOre(at(landing, 111), coal) shouldBe turn
        map.towardsOre(at(turn, 111), coal) shouldBe west
        map.towardsOre(at(west, 111), coal) shouldBe exit
        map.towardsOre(at(exit, 111), coal) shouldBe null
        map.towardsOre(at(exit), at(Stop(18, 34))) shouldBe null
        map.towardsOre(at(Stop(60, 43)), goldAndIron) shouldBe null
        map.towardsOre(at(landing, 83), Location(null, 34.0, 83.5, 38.0)) shouldBe null
        map.towardsOre(at(landing), at(Stop(27, 40))) shouldBe null
    }

    test("a walking miner following successive turns clears the railings from every side of the loop") {
        // Spawn capture 2026-12-28, X=22..72, Z=23..60. Intersection of all three walkable decks.
        // # blocks a standing player, _ permits walking, . also leaves space for a full arrow.
        val mask = requireNotNull(javaClass.getResourceAsStream("/mine/compact-gallery-mask.txt"))
            .bufferedReader().use { it.readLines() }
        fun tile(x: Int, z: Int) = mask[z - 23][x - 22]
        for (marker in map.ring + map.door.dropLast(1)) tile(marker.x, marker.z) shouldBe '.'
        val stations = MinePointDefaults().zone("old_shafts", world)!!.workshop.values.map {
            Location(null, it.x, it.y, it.z)
        }
        for (station in stations + listOf(null)) for (from in map.ring) {
            val p = at(from)
            var steps = 0
            while (true) {
                val next = map.next(p, station, toDoor = station == null) ?: break
                check(++steps <= 600) { "Loop from $from to $station at $p" }
                val dx = next.x + .5 - p.x
                val dz = next.z + .5 - p.z
                val factor = (.19 / hypot(dx, dz)).coerceAtMost(1.0)
                p.add(dx * factor, 0.0, dz * factor)
                for (offsetX in listOf(-.30, .30)) for (offsetZ in listOf(-.30, .30)) {
                    check(tile((p.x + offsetX).toInt(), (p.z + offsetZ).toInt()) != '#') {
                        "Obstructed turn from $from to $next at $p"
                    }
                }
            }
            if (station == null) (map.door.last().distanceSquared(p) <= 9.0) shouldBe true
            else (p.x in 36.5..52.5 && p.z <= 26) shouldBe true
        }
    }

    test("each deck follows the walkable northern side from the lift, then hands off to the machine") {
        map.decks shouldBe mapOf("top" to 111, "middle" to 97, "bottom" to 83)
        val route = listOf(Stop(28, 43), Stop(28, 35), Stop(27, 35), Stop(25, 33), Stop(24, 31),
            Stop(25, 28), Stop(29, 26), Stop(37, 25), Stop(46, 25), Stop(51, 25), Stop(57, 25),
            Stop(65, 29), Stop(68, 30), Stop(70, 28))
        for (y in map.decks.values) {
            for ((from, to) in route.zipWithNext()) map.next(at(from, y), null, true) shouldBe to
            map.next(at(route.last(), y), null, true) shouldBe null
            map.next(at(Stop(71, 27), y), null, true) shouldBe null
        }
    }

    test("a miner joining the eastern or southern side follows its shorter path") {
        door(Stop(60, 43)) shouldBe Stop(60, 35)
        door(Stop(60, 35)) shouldBe Stop(62, 33)
        door(Stop(63, 32)) shouldBe Stop(65, 31)
        door(Stop(49, 58)) shouldBe Stop(53, 56)
        door(Stop(42, 25)) shouldBe Stop(46, 25)
        door(Stop(47, 25)) shouldBe Stop(51, 25)
        door(Stop(73, 27)) shouldBe null
    }

    test("in-gallery machines stop using turns when the station is close, custom maps keep direct guidance") {
        val station = at(Stop(36, 20))
        map.next(at(Stop(28, 43)), station, false) shouldBe Stop(28, 35)
        map.next(at(Stop(35, 25)), station, false) shouldBe Stop(37, 25)
        map.next(at(Stop(37, 25)), station, false) shouldBe null
        map.next(at(Stop(28, 43)), at(Stop(65, 40)), false) shouldBe null
        map.next(at(Stop(28, 43)), null, false) shouldBe null
        MinePointDefaults.gallery("other_zone", world) shouldBe null
        MinePointDefaults.gallery("old_shafts", "custom") shouldBe null
    }
})
