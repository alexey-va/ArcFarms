package ru.ruscrafting.farms.paper.farm.harvest

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Player
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmCreativeFruitPreviewTest : FunSpec({
    test("only the original correction for the exact connection and fruit is suppressed") {
        val masks = FarmFruitCorrectionSet()
        val channel = Any()
        val other = Any()
        val first = masks.add(channel, 5, 65, -12, 72)
        masks.masks(channel, 5, 65, -12, 72) shouldBe true
        masks.masks(channel, 5, 65, -12, 0) shouldBe false
        masks.masks(channel, 5, 65, -13, 72) shouldBe false
        masks.masks(other, 5, 65, -12, 72) shouldBe false
        val second = masks.add(channel, 5, 65, -12, 74)
        first.close()
        masks.masks(channel, 5, 65, -12, 74) shouldBe true
        val neighbour = masks.add(other, 5, 65, -12, 72)
        masks.leaveWorld(channel)
        masks.masks(channel, 5, 65, -12, 74) shouldBe false
        masks.masks(other, 5, 65, -12, 72) shouldBe true
        second.close()
        neighbour.close()
        masks.empty shouldBe true
    }

    test("an aborted reservation restores the actual block and reload clears pending predictions") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val block = f.world.getBlockAt(10, 65, 10).also { it.type = Material.PUMPKIN }
            val player = mockk<Player>(relaxUnitFun = true) {
                every { gameMode } returns GameMode.CREATIVE
                every { isOnline } returns true
                every { world } returns f.world
            }
            val mask = mockk<AutoCloseable>(relaxed = true)
            val corrections = mockk<FarmFruitCorrections>(relaxed = true) {
                every { mask(player, block) } returns mask
            }
            val preview = FarmCreativeFruitPreview(corrections)
            preview.begin("crop", player, block)
            block.type shouldBe Material.PUMPKIN
            verify(exactly = 1) { player.sendBlockChange(block.location, match<BlockData> { it.material.isAir }) }
            preview.finish("crop", committed = false)
            verify(exactly = 1) { player.sendBlockChange(block.location, match<BlockData> { it.material == Material.PUMPKIN }) }

            preview.begin("crop", player, block)
            block.type = Material.STONE
            preview.clear()
            preview.finish("crop", committed = false)
            verify(exactly = 1) { player.sendBlockChange(block.location, match<BlockData> { it.material == Material.STONE }) }
            verify(exactly = 2) { mask.close() }
            verify(exactly = 1) { corrections.close() }
        } }
    }
})
