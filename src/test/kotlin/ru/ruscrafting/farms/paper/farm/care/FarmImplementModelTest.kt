package ru.ruscrafting.farms.paper.farm.care

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.ruscrafting.farms.domain.FarmSeederFormation
import ru.ruscrafting.farms.domain.FarmSeederStage
import kotlin.math.cos
import kotlin.math.sin

class FarmImplementModelTest : FunSpec({
    test("tilling and planting keep the same seats and replace every share with a grain feed") {
        val plough = FarmImplementModel.parts(FarmSeederStage.TILLING, 2.5, 1.4, 3)
        val drill = FarmImplementModel.parts(FarmSeederStage.PLANTING, 2.5, 1.4, 3)
        plough.filter { it.material == Material.OAK_PLANKS } shouldBe drill.filter { it.material == Material.OAK_PLANKS }
        plough.any { it.material == Material.RED_CONCRETE } shouldBe true
        plough.none { it.material == Material.WARPED_PLANKS || it.material == Material.RAW_GOLD_BLOCK } shouldBe true
        drill.any { it.material == Material.WARPED_PLANKS } shouldBe true
        drill.any { it.material == Material.RAW_GOLD_BLOCK } shouldBe true
        drill.none { it.material == Material.IRON_BLOCK || it.material == Material.RED_CONCRETE } shouldBe true
        (plough.size <= 33 && drill.size <= 33) shouldBe true

        for ((parts, tool) in listOf(plough to Material.IRON_BLOCK, drill to Material.POLISHED_DEEPSLATE)) {
            val contacts = parts.filter { it.material == tool }
            contacts.size shouldBe 4
            contacts.forEach { part ->
                val points = part.corners()
                (points.minOf { it.y } in -.001f..0.003f) shouldBe true
                points.all { it.z < -2.77f } shouldBe true
            }
        }
    }

    test("all seat tops line up with the clickable sections through straight and diagonal turns") {
        for ((count, lead, spacing) in listOf(Triple(1, 1.85, .6), Triple(3, 2.5, 1.4), Triple(5, 6.0, 3.0))) {
            for (stage in FarmSeederStage.entries) {
                val parts = FarmImplementModel.parts(stage, lead, spacing, count)
                (parts.size <= 37) shouldBe true
                parts.flatMap { it.corners() }.all { it.y in -.001f..1.35f && it.z <= .11f } shouldBe true
                val seats = parts.filter { it.material == Material.OAK_PLANKS }
                seats.size shouldBe count
                for (yaw in listOf(0.0, .72, -1.57, 3.14)) {
                    val sections = FarmSeederFormation.implementPositions(
                        "farm", 0.0, 0.0, 0.0, -sin(yaw), cos(yaw), count, lead, spacing,
                    )
                    val turn = Quaternionf().rotateY(-yaw.toFloat())
                    seats.zip(sections).forEach { (seat, section) ->
                        val top = turn.transform(seat.at(.5f, 1f, .5f))
                        val expected = Vector3f(section.x.toFloat(), FarmImplementModel.SEAT_HEIGHT.toFloat(), section.z.toFloat())
                        (top.distance(expected) < .001f) shouldBe true
                    }
                }
            }
        }
    }
})

private fun FarmImplementPart.corners(): List<Vector3f> = buildList {
    for (x in 0..1) for (y in 0..1) for (z in 0..1) add(at(x.toFloat(), y.toFloat(), z.toFloat()))
}

private fun FarmImplementPart.at(x: Float, y: Float, z: Float): Vector3f = with(transform) {
    leftRotation.transform(rightRotation.transform(Vector3f(x, y, z)).mul(scale)).add(translation)
}
