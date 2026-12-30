package ru.ruscrafting.farms.paper.farm.leaderboard

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe
import org.joml.Vector3f
import ru.ruscrafting.farms.paper.worksite.WorksiteDisplayGeometryValidator
import kotlin.math.abs

class FarmBoardGeometryTest : FunSpec({
    val parts = FarmBoardGeometry.parts
    val lantern = "minecraft:lantern[hanging=true,waterlogged=false]"

    fun corners(part: FarmBoardGeometry.Part): List<Vector3f> = buildList {
        for (x in listOf(-1f, 1f)) for (y in listOf(-1f, 1f)) for (z in listOf(-1f, 1f)) {
            // The hanging model is six texels wide. Its base starts one texel above the cell floor.
            val v = if (part.block == lantern) {
                Vector3f(x * 3 / 16, if (y > 0) .5f else -7f / 16, z * 3 / 16)
            } else {
                Vector3f(x, y, z).mul(.5f)
            }
            add(part.rotation.transform(v.mul(part.size)).add(part.center))
        }
    }

    test("a single static board fits the display budget and has no coplanar cuboid faces") {
        (parts.size <= 42) shouldBe true
        parts.map { it.id }.distinct().size shouldBe parts.size
        val boxes = parts.filterNot { it.block == lantern }.map {
            WorksiteDisplayGeometryValidator.Box(it.id, it.center, it.size, it.rotation)
        }
        WorksiteDisplayGeometryValidator.conflicts(boxes) shouldBe emptyList<WorksiteDisplayGeometryValidator.Conflict>()
    }

    test("two feet sit on the path and both lanterns hang from the lintel") {
        val feet = parts.filter { it.id.startsWith("foot-") }
        feet.size shouldBe 2
        feet.forEach { foot -> corners(foot).minOf { it.y } shouldBe (0f plusOrMinus .0001f) }
        val lintel = parts.single { it.id == "lintel" }
        val lamps = parts.filter { it.block == lantern }
        lamps.size shouldBe 2
        lamps.forEach { lamp ->
            corners(lamp).maxOf { it.y } shouldBe (corners(lintel).minOf { it.y } plusOrMinus .0001f)
            (abs(lamp.center.x) < lintel.size.x / 2) shouldBe true
        }
        val vertices = parts.flatMap(::corners)
        vertices.all { it.y in -.0001f..4.7f && abs(it.x) <= 2.96f } shouldBe true
        // The back of the path at z = +.43 is a solid, one-and-a-half-block-high stone edge.
        vertices.filter { it.y <= 1.5f }.all { it.z < .415f } shouldBe true
    }

    test("both faces leave the heading and the five rows above the stone edge unobstructed") {
        val panel = parts.single { it.id == "panel" }
        panel.size.z shouldBe (.26f plusOrMinus .0001f)
        for (y in listOf(1.50f..3.22f, 3.36f..3.91f)) {
            val overlapping = parts.filter { part ->
                val v = corners(part)
                v.minOf { it.x } < 2.10f && v.maxOf { it.x } > -2.10f &&
                    v.minOf { it.y } < y.endInclusive && v.maxOf { it.y } > y.start
            }
            overlapping.map { it.id } shouldBe listOf("panel")
        }
    }
})
