package ru.ruscrafting.farms.paper.mine.expedition

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import ru.ruscrafting.farms.domain.mine.expedition.ExpeditionPoint
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionGenerator
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionMachines
import kotlin.math.abs

class MineLiftPanelTest : FunSpec({
    val kind = MineExpeditionKind.LAST_DESCENT
    val plan = MineExpeditionGenerator.plan(kind, 73L, 4)
    val deck = MineExpeditionMachines.blocks(kind)
    val parts = MineLiftPanel.parts

    test("the instrument box rests on the copper pedestal and clears the eye line and drive lever") {
        deck[ExpeditionPoint(0, 0, -2)] shouldBe "minecraft:chiseled_copper"
        val box = parts.filter { it.base < 2f }
        box.minOf { it.base } shouldBe 1f
        box.all { it.base + it.height < 1.5f && abs(it.x) + it.width / 2 < .75f &&
            it.z + it.depth / 2 < -1.6f && it.material != Material.REDSTONE_BLOCK } shouldBe true
        parts.size shouldBe 12
    }

    test("each landing lights exactly its own bar in either direction") {
        val lamps = parts.mapNotNull { it.stop }
        lamps.sorted() shouldBe listOf(0, 1, 2)
        listOf("lift_top", "lift_middle", "lift_bottom").forEachIndexed { index, id ->
            MineLiftPanel.nearestStop(plan, plan.stations.getValue(id).y) shouldBe index
        }
    }

    test("both cables start outside the lanterns and reach the fixed headframe through the whole run") {
        val shoes = parts.filter { it.base == 2f }
        shoes.size shouldBe 2
        for (shoe in shoes) {
            val x = if (shoe.x > 0) 3 else -3
            deck.getValue(ExpeditionPoint(x, 1, -2)).startsWith("minecraft:stripped_spruce_log") shouldBe true
            deck.getValue(ExpeditionPoint(x, 2, -2)).startsWith("minecraft:lantern") shouldBe true
            (abs(shoe.x - x) - shoe.width / 2 >= .25f && abs(shoe.x - x) + shoe.width / 2 <= .5f) shouldBe true
            val cable = parts.single { it.cable && it.x == shoe.x && it.z == shoe.z }
            cable.base shouldBe shoe.base + shoe.height
            val head = plan.stations.getValue("lift_top").y + 6
            plan.blocks.getValue(ExpeditionPoint(x, head, -2)) shouldBe "minecraft:weathered_cut_copper"
            for (y in plan.stations.getValue("lift_bottom").y..plan.stations.getValue("lift_top").y) {
                (abs(y + cable.base + MineLiftPanel.cableLength(plan, y) - head) < .001f) shouldBe true
            }
        }
    }
})
