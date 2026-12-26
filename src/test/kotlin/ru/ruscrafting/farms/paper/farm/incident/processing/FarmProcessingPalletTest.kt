package ru.ruscrafting.farms.paper.farm.incident.processing

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketItemDisplay
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmProcessingLayout
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.MockBukkitFarmTextDisplays
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmProcessingPalletTest : FunSpec({
    test("the floor pallet stays clear of the chute and supports four two-by-two layers in every orientation") {
        for (yaw in listOf(0f, 90f, -90f, -180f)) {
            val layout = FarmProcessingLayout.create(FarmPointPosition("world", 12.5, 65.0, 13.5, yaw))
            val base = layout.outputPallet
            base.y shouldBe 65.0
            val slots = (0..15).map { FarmProcessingPallet.slot(base, it) }
            slots.toSet().size shouldBe 16
            slots.forEachIndexed { index, point ->
                point.y shouldBe (65.25 + .8 * (index / 4) plusOrMinus .00001)
                if (index >= 4) point.copy(y = 0.0) shouldBe slots[index - 4].copy(y = 0.0)
            }
            repeat(4) { index ->
                val from = FarmProcessingLayout.floorPackagePosition(layout.outputChute, index)
                (maxOf(kotlin.math.abs(from.x - base.x), kotlin.math.abs(from.z - base.z)) > 1.53) shouldBe true
            }
        }
    }

    test("an old barrel-stack profile starts empty and a finished pallet stays for exactly one second") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val at = fixture.location(fixture.processingPoint)
            val boards = FarmProcessingPallet.boards(at, "PAPER", active = false)
            boards.size shouldBe 8
            boards.all { it.item == null && !it.glowing } shouldBe true
            boards.count { it.board?.material == Material.OAK_PLANKS } shouldBe 5
            boards.count { it.board?.material == Material.SPRUCE_PLANKS } shouldBe 3
            val blocks = mutableListOf<PacketBlockDisplay>()
            val boxes = mutableListOf<PacketItemDisplay>()
            every { fixture.displays.spawnBlock(any(), any()) } answers {
                mockk<PacketBlockDisplay>(relaxed = true) {
                    every { location } returns at
                    every { isValid } returns true
                }.also(blocks::add)
            }
            every { fixture.displays.spawnItem(any(), any()) } answers {
                val position = firstArg<Location>()
                mockk<PacketItemDisplay>(relaxed = true) {
                    every { location } returns position
                    every { isValid } returns true
                }.also(boxes::add)
            }
            val scene = FarmProcessingScene(fixture.plugin, ArcFarmsDebug({ false }) {}, MockBukkitFarmTextDisplays,
                displays = fixture.displays)
            val spec = FarmProcessingSceneSpec("farm", 1, 2f, 4, boards)
            repeat(2) { scene.ensure(spec) }
            blocks.size shouldBe 8
            boxes.size shouldBe 0
            fun box(index: Int) = FarmProcessingSceneObject(FarmProcessingSceneRole.DELIVERED_PACKAGE, index,
                at.clone().add(index.toDouble(), .65, 0.0), item = ItemStack(Material.BREAD))
            repeat(2) { scene.ensure(spec.copy(objects = boards + box(0))) }
            boxes.size shouldBe 1
            scene.finishPallet("farm", box(1), 100)
            scene.clear("farm", "incident_resolved")
            boxes.size shouldBe 2
            scene.retireResults(119)
            boxes.forEach { verify(exactly = 0) { it.remove() } }
            scene.retireResults(120)
            scene.cleanup("shutdown")
            boxes.forEach { verify(exactly = 1) { it.remove() } }
            blocks.forEach { verify(exactly = 1) { it.remove() } }
        } }
    }
})
