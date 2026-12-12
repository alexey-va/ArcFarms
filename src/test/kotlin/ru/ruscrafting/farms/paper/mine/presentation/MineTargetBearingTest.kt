package ru.ruscrafting.farms.paper.mine.presentation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.World
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.paper.worksite.WorksiteGuidanceTarget

class MineTargetBearingTest : FunSpec({
    val world = mockk<World>()
    fun origin(yaw: Float = 0f) = Location(world, 0.5, 65.0, 0.5, yaw, 0f)
    fun at(x: Int, z: Int, y: Int = 0) = WorksiteGuidanceTarget("work", ObjectiveTargetRole("creature"),
        origin().add(x.toDouble(), y.toDouble(), z.toDouble()), Color.YELLOW)

    test("arrows match Minecraft yaw on all sides and wrap across north") {
        val target = at(0, 5)
        listOf("↑", "↑←", "←", "↓←", "↓", "↓→", "→", "↑→", "↑").forEachIndexed { index, arrow ->
            MineTargetBearing.nearest(origin(index * 45f), listOf(target)) shouldBe MineTargetBearing(arrow, 5, 0)
        }
        MineTargetBearing.nearest(origin(-180f), listOf(at(0, -4)))?.arrow shouldBe "↑"
        MineTargetBearing.nearest(origin(180f), listOf(at(0, -4)))?.arrow shouldBe "↑"
    }

    test("a target on another floor shows its true height without a false forward direction") {
        MineTargetBearing.nearest(origin(), listOf(at(0, 0, -24))) shouldBe MineTargetBearing("", 24, -24)
        MineTargetBearing.nearest(origin(), listOf(at(3, 0, 4))) shouldBe MineTargetBearing("←", 5, 4)
    }

    test("unloaded or foreign targets and the generic region center cannot mask a nearby objective") {
        val ignored = listOf(at(0, 1).copy(loaded = false), at(0, 1).copy(role = ObjectiveTargetRole("destination")),
            at(0, 1).copy(position = Location(mockk<World>(), 0.5, 65.0, 1.5)))
        MineTargetBearing.nearest(origin(), ignored) shouldBe null
        MineTargetBearing.nearest(origin(), ignored + listOf(at(0, 8), at(-4, 0))) shouldBe MineTargetBearing("→", 4, 0)
    }
})
