package ru.ruscrafting.farms.paper.mine.expedition

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import ru.ruscrafting.farms.paper.worksite.WorksiteDisplayGeometryValidator
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class MineExpeditionPortalModelTest : FunSpec({
    val preparing = MineExpeditionPortalModel.parts(returning = false, ready = false)
    val entrance = MineExpeditionPortalModel.parts(returning = false, ready = true)
    val exit = MineExpeditionPortalModel.parts(returning = true, ready = false)

    test("opening changes only the signal and field materials and keeps the return visible during work") {
        preparing.map { it.copy(material = Material.AIR) } shouldBe entrance.map { it.copy(material = Material.AIR) }
        preparing.none { MineExpeditionPortalModel.illuminated(it.material) } shouldBe true
        entrance.count { it.material == Material.NETHER_PORTAL } shouldBe 1
        entrance.any { it.material == Material.SEA_LANTERN } shouldBe true
        exit.count { it.material == Material.NETHER_PORTAL } shouldBe 1
        exit.any { it.material == Material.OCHRE_FROGLIGHT } shouldBe true
        MineExpeditionPortalModel.parts(returning = true, ready = true) shouldBe exit
    }

    test("the portal clears the walking lane, the ark nose and the caption on both sides") {
        for (frame in listOf(preparing, entrance, exit)) {
            (frame.size <= 24) shouldBe true
            val boxes = frame.mapIndexed { i, part ->
                val width = abs(cos(part.angle)) * part.size.x + abs(sin(part.angle)) * part.size.y
                val height = abs(cos(part.angle)) * part.size.y + abs(sin(part.angle)) * part.size.x
                val bottom = part.center.y - height / 2
                val top = part.center.y + height / 2
                (abs(part.center.x) + width / 2 <= MineExpeditionPortalModel.WIDTH / 2 + 1e-5f) shouldBe true
                (bottom >= -1e-5f && top <= MineExpeditionPortalModel.HEIGHT) shouldBe true
                (abs(part.center.z) + part.size.z / 2 <= .4f) shouldBe true
                if (part.material !in setOf(Material.NETHER_PORTAL, Material.GRAY_STAINED_GLASS)) {
                    (top < .15f || bottom >= 2.0f || abs(part.center.x) - width / 2 >= .8f) shouldBe true
                }
                WorksiteDisplayGeometryValidator.Box("part-$i", part.center, part.size,
                    MineDisplayBlueprints.rotation(part, 0f))
            }
            WorksiteDisplayGeometryValidator.conflicts(boxes) shouldBe emptyList()
        }
    }
})
