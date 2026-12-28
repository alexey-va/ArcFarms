package ru.ruscrafting.farms.paper.mine.working

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.bukkit.Location

class MineDriveBoardingTest : FunSpec({
    val cart = Location(null, 74.5, 97.5, 27.5)
    fun eye(x: Double, z: Double = 27.5) = Location(null, x, 98.62, z)

    test("measure reach against the rig interaction, not the arrow, including diagonal approaches") {
        val rail = MineDriveBoarding.RAIL
        val drill = MineDriveBoarding.DRILL
        rail.target(cart, 270f, 96, eye(70.5)).role shouldBe MineDriveBoarding.APPROACH
        drill.target(cart, 270f, 96, eye(70.5)).role.value shouldBe "working"
        rail.target(cart, 270f, 96, eye(71.5)).role.value shouldBe "working"
        rail.target(cart, 270f, 96, eye(71.5, 24.5)).role shouldBe MineDriveBoarding.APPROACH
        rail.target(cart, 270f, 96, eye(72.5, 25.5)).role.value shouldBe "working"
    }

    test("the tip sits below the doorway beam without moving the carrier or changing its bearing") {
        val seat = MineDriveBoarding.RAIL.target(cart, 270f, 96, eye(71.5))
        seat.arrowScale shouldBe .62f
        val tip = requireNotNull(seat.arrowTip)
        tip.x shouldBe (72.75 plusOrMinus .001)
        tip.z shouldBe (27.5 plusOrMinus .001)
        tip.y shouldBe 98.2
        (tip.y + 1.15 * seat.arrowScale < 99.0) shouldBe true
        seat.position shouldBe Location(null, 74.5, 98.2, 27.5)
        cart shouldBe Location(null, 74.5, 97.5, 27.5)
        val side = MineDriveBoarding.RAIL.target(cart, 270f, 96, eye(74.5, 25.0))
        side.arrowTip shouldBe Location(null, 74.5, 99.55, 27.5)
        val south = MineDriveBoarding.DRILL.target(cart, 0f, 96, eye(74.5, 23.0))
        south.arrowTip shouldBe Location(null, 74.5, 98.2, 25.75)
    }
})
