package ru.ruscrafting.farms.paper.farm.protection

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.event.Event
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.farm.admin.FarmWorldAdminService
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmPlayerProtectionTest : FunSpec({
    test("world protection includes distant scenery but keeps the worksite and other worlds separate") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val field = fixture.runtime(FarmShiftState())
            val runtime = field.copy(settings = field.settings.copy(protectWorld = true))
            val editor = mockk<FarmWorldAdminService>(relaxed = true)
            val player = fixture.paper.addPlayer("Visitor")
            val guard = FarmPlayerProtection({ listOf(runtime) }, editor)
            val outside = fixture.world.getBlockAt(410, 65, 900)
            val inside = fixture.world.getBlockAt(8, 64, 8)
            val other = fixture.paper.server.addSimpleWorld("outside").getBlockAt(410, 65, 900)
            runtime.region.contains(outside.location) shouldBe false
            runtime.protectsFarmTerrain(outside.location) shouldBe true
            field.protectsFarmTerrain(outside.location) shouldBe false
            field.protectsFarmTerrain(inside.location) shouldBe true
            runtime.protectsFarmTerrain(other.location) shouldBe false
            for (mode in listOf(GameMode.CREATIVE, GameMode.SURVIVAL)) {
                player.gameMode = mode
                BlockBreakEvent(outside, player).also { guard.onBreak(it) }.isCancelled shouldBe true
                BlockBreakEvent(other, player).also { guard.onBreak(it) }.isCancelled shouldBe false
                // The separate field owner decides whether a crop is ripe and counts it once.
                BlockBreakEvent(inside, player).also { guard.onBreak(it) }.isCancelled shouldBe false
                val place = BlockPlaceEvent(outside, outside.state, outside, ItemStack(Material.STONE), player, true, EquipmentSlot.HAND)
                guard.onPlace(place)
                place.isCancelled shouldBe true
            }
            every { editor.isEditing(player) } returns true
            BlockBreakEvent(outside, player).also { guard.onBreak(it) }.isCancelled shouldBe false
            val veto = BlockBreakEvent(outside, player).also { it.isCancelled = true }
            guard.onBreak(veto)
            veto.isCancelled shouldBe true
        } }
    }

    test("vanilla interactions in both hands cannot change scenery or containers, while a bow still fires") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val field = fixture.runtime(FarmShiftState())
            val runtime = field.copy(settings = field.settings.copy(protectWorld = true))
            val editor = mockk<FarmWorldAdminService>(relaxed = true)
            val player = fixture.paper.addPlayer("Visitor")
            val guard = FarmPlayerProtection({ listOf(runtime) }, editor)
            val block = fixture.world.getBlockAt(81, 64, 90)
            for (slot in listOf(EquipmentSlot.HAND, EquipmentSlot.OFF_HAND)) {
                val till = PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK, ItemStack(Material.IRON_HOE), block, BlockFace.UP, slot)
                guard.onUse(till)
                till.useInteractedBlock() shouldBe Event.Result.DENY
                till.useItemInHand() shouldBe Event.Result.DENY
            }
            val bow = PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK, ItemStack(Material.BOW), block, BlockFace.UP, EquipmentSlot.HAND)
            guard.onUse(bow)
            bow.useInteractedBlock() shouldBe Event.Result.DENY
            bow.useItemInHand() shouldBe Event.Result.DEFAULT
            val air = PlayerInteractEvent(player, Action.RIGHT_CLICK_AIR, null, null, BlockFace.SELF, EquipmentSlot.HAND)
            val before = air.useItemInHand()
            guard.onUse(air)
            air.useItemInHand() shouldBe before
        } }
    }
})
