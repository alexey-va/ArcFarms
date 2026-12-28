package ru.ruscrafting.farms.paper.mine.lift

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import org.bukkit.block.BlockFace
import kotlin.math.abs

class MineLiftCallButtonTest : FunSpec({
    test("the raised button faces the player and fits the click target on every wall and landing") {
        for (height in listOf(111.0, 97.0, 83.0)) {
            for ((yaw, facing) in listOf(0f to BlockFace.SOUTH, 90f to BlockFace.WEST,
                180f to BlockFace.NORTH, -90f to BlockFace.EAST)) {
                val panel = LiftPoint(25.0, height, 39.5, yaw)
                val button = MineLiftCallButton(panel)
                button.facing shouldBe facing
                button.label.yaw shouldBe yaw
                button.layers.map { it.material } shouldBe listOf(
                    Material.IRON_BLOCK, Material.POLISHED_BLACKSTONE, Material.WAXED_COPPER_BLOCK,
                )
                val target = button.interaction
                val half = MineLiftCallButton.INTERACTION_WIDTH / 2
                var previousFront = .002
                for ((index, layer) in button.layers.withIndex()) {
                    val (_, origin, sx, sy, sz) = layer
                    origin.yaw shouldBe 0f
                    val x = origin.x + sx / 2
                    val z = origin.z + sz / 2
                    val width = if (facing.modX == 0) sx else sz
                    val depth = if (facing.modX == 0) sz else sx
                    width shouldBe (7.0 - index) / 16
                    sy shouldBe (5.5 - index) / 16
                    val normal = (x - panel.x) * facing.modX + (z - panel.z) * facing.modZ
                    normal - depth / 2 shouldBe (previousFront plusOrMinus 1e-8)
                    previousFront = normal + depth / 2
                    ((x - button.label.x) * facing.modZ - (z - button.label.z) * facing.modX) shouldBe
                        (0.0 plusOrMinus 1e-8)
                    origin.y + sy / 2 shouldBe (height + 1.5 plusOrMinus 1e-8)
                    (abs(x - target.x) + sx / 2 <= half && abs(z - target.z) + sz / 2 <= half) shouldBe true
                    (origin.y >= target.y && origin.y + sy <= target.y + MineLiftCallButton.INTERACTION_HEIGHT) shouldBe true
                }
                previousFront shouldBe (.002 + 2.15 / 16 plusOrMinus 1e-8)
            }
        }
    }
})
