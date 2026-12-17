package ru.ruscrafting.farms.paper.farm

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.entity.Horse
import org.bukkit.entity.Interaction
import org.bukkit.event.block.BlockFromToEvent
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.paper.farm.care.FarmCareController
import ru.ruscrafting.farms.paper.farm.care.FarmCareEntityIdentity
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario
import org.bukkit.event.block.BlockBreakEvent
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.farm.admin.FarmWorldAdminService
import ru.ruscrafting.farms.paper.farm.harvest.FarmHarvestController
import ru.ruscrafting.farms.paper.farm.incident.farmEventRouter
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture

class FarmEventRouterProtectionTest : FunSpec({
    test("the seated helper can point with an empty hand swing and never overrides editing or a veto") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val care = mockk<FarmCareController>(relaxed = true)
            val admin = mockk<FarmWorldAdminService>(relaxed = true)
            val router = farmEventRouter(fixture, fixture.runtime(FarmShiftState()), care = care, worldAdmin = admin)
            val player = mockk<org.bukkit.entity.Player>(relaxed = true)
            every { player.inventory.itemInMainHand } returns org.bukkit.inventory.ItemStack(Material.AIR)
            val swing = org.bukkit.event.player.PlayerAnimationEvent(player, org.bukkit.event.player.PlayerAnimationType.ARM_SWING)
            every { player.vehicle } returns null
            router.onSwing(swing) shouldBe false
            every { player.vehicle } returns mockk<Interaction>()
            every { care.markSeederPlot(player, null) } returns true
            router.onSwing(swing) shouldBe true
            swing.isCancelled = true
            router.onSwing(swing) shouldBe false
            swing.isCancelled = false
            every { admin.isEditing(player) } returns true
            router.onSwing(swing) shouldBe false
            verify(exactly = 1) { care.markSeederPlot(player, null) }
        } }
    }

    test("a direct hit boards an owned horse or bench in both modes and respects a prior veto") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val runtime = fixture.runtime(FarmShiftState())
            val player = fixture.paper.addPlayer("Driver")
            val care = mockk<FarmCareController>(relaxed = true)
            val admin = mockk<FarmWorldAdminService>(relaxed = true)
            val router = farmEventRouter(fixture, runtime, care = care, worldAdmin = admin)
            val horse = mockk<Horse>(relaxed = true)
            val bench = mockk<Interaction>(relaxed = true)
            val identity = FarmCareEntityIdentity(runtime.settings.id, 117, 0, FarmCareRole.SEEDER_HORSE)
            every { care.identity(horse) } returns identity
            every { care.identity(bench) } returns identity
            for (mode in listOf(GameMode.CREATIVE, GameMode.SURVIVAL)) {
                player.gameMode = mode
                for (target in listOf(horse, bench)) {
                    val attack = PrePlayerAttackEntityEvent(player, target, target == horse)
                    router.onSeederAttack(attack) shouldBe true
                    attack.isCancelled shouldBe true
                }
            }
            val veto = PrePlayerAttackEntityEvent(player, horse, true).also { it.isCancelled = true }
            router.onSeederAttack(veto) shouldBe false
            every { admin.isEditing(player) } returns true
            router.onSeederAttack(PrePlayerAttackEntityEvent(player, horse, true)) shouldBe true
            for (slot in listOf(org.bukkit.inventory.EquipmentSlot.HAND, org.bukkit.inventory.EquipmentSlot.OFF_HAND)) {
                val use = org.bukkit.event.player.PlayerInteractEntityEvent(player, horse, slot)
                router.onInteractEntityLowest(use)
                use.isCancelled shouldBe true
            }
            every { care.identity(horse) } returns null
            val ordinary = org.bukkit.event.player.PlayerInteractEntityEvent(player, horse)
            router.onInteractEntityLowest(ordinary)
            ordinary.isCancelled shouldBe false
            router.onSeederAttack(PrePlayerAttackEntityEvent(player, horse, true)) shouldBe false
            verify(exactly = 2) { care.interact(player, horse) }
            verify(exactly = 2) { care.interact(player, bench) }
        } }
    }

    test("untracked fluid cannot cross the field or a distant part of its dedicated world") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val runtime = fixture.runtime(FarmShiftState())
            runtime.settings = runtime.settings.copy(protectWorld = false)
            val router = farmEventRouter(fixture, runtime)
            val edge = fixture.world.getBlockAt(63, 65, 8)
            val next = fixture.world.getBlockAt(64, 65, 8)
            val neighbor = fixture.world.getBlockAt(65, 65, 8)
            BlockFromToEvent(edge, next).also { router.onBlockFromTo(it) }.isCancelled shouldBe true
            BlockFromToEvent(next, edge).also { router.onBlockFromTo(it) }.isCancelled shouldBe true
            BlockFromToEvent(next, neighbor).also { router.onBlockFromTo(it) }.isCancelled shouldBe false
            runtime.settings = runtime.settings.copy(protectWorld = true)
            BlockFromToEvent(next, neighbor).also { router.onBlockFromTo(it) }.isCancelled shouldBe true
        } }
    }

    test("the player on the far side of the border cannot advance a crop inside the field") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val runtime = fixture.runtime(FarmShiftState())
            val player = fixture.paper.addPlayer("Neighbor")
            player.teleport(org.bukkit.Location(fixture.world, 64.5, 65.0, 8.5))
            val special = mockk<FarmSpecialIncidentController>(relaxed = true)
            val harvest = mockk<FarmHarvestController>(relaxed = true)
            val router = farmEventRouter(fixture, runtime, special = special, harvest = harvest)
            val crop = fixture.world.getBlockAt(63, 65, 8).also { it.type = Material.PUMPKIN }
            val event = BlockBreakEvent(crop, player)
            router.onBreakHigh(event) shouldBe true
            event.isCancelled shouldBe true
            verify(exactly = 0) { harvest.onBreak(any(), any()) }
            verify(exactly = 0) { special.handleCropBreak(any(), any(), any()) }
        } }
    }

    test("an editor cannot undo another listener's denial or remove a ledger entry after a veto") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val runtime = fixture.runtime(FarmShiftState())
            val player = fixture.paper.addPlayer("Editor")
            val admin = mockk<FarmWorldAdminService>(relaxed = true)
            every { admin.isEditing(player) } returns true
            val router = farmEventRouter(fixture, runtime, worldAdmin = admin)
            val block = fixture.world.getBlockAt(8, 64, 8).also { it.type = Material.PUMPKIN }
            val event = BlockBreakEvent(block, player).also { it.isCancelled = true }
            router.onBreakLowest(event)
            router.onBreakHigh(event) shouldBe true
            event.isCancelled shouldBe true
            block.type shouldBe Material.PUMPKIN
        } }
    }

    test("denied farm breaking preserves protection and offers the edit hint only within its region") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val runtime = fixture.runtime(FarmShiftState())
            val player = fixture.paper.addPlayer("FarmBuilder")
            val admin = mockk<FarmWorldAdminService>(relaxed = true)
            val router = farmEventRouter(fixture, runtime, worldAdmin = admin)
            val block = fixture.world.getBlockAt(8, 64, 8).also { it.type = Material.STONE }
            val denied = BlockBreakEvent(block, player)

            router.onBreakLowest(denied)
            denied.isCancelled shouldBe true
            router.onBreakHigh(denied) shouldBe true
            denied.isCancelled shouldBe true
            block.type shouldBe Material.STONE
            verify(exactly = 1) { admin.remindEdit(player) }

            val outside = BlockBreakEvent(fixture.world.getBlockAt(80, 64, 80), player)
            router.onBreakLowest(outside)
            router.onBreakHigh(outside) shouldBe false
            outside.isCancelled shouldBe false
            verify(exactly = 1) { admin.remindEdit(player) }
        }
    }

    test("accepted harvests and incident actions do not suggest leaving gameplay for edit mode") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val runtime = fixture.runtime(FarmShiftState())
            val player = fixture.paper.addPlayer("FarmHarvester")
            val admin = mockk<FarmWorldAdminService>(relaxed = true)
            val harvest = mockk<FarmHarvestController>(relaxed = true)
            val special = mockk<FarmSpecialIncidentController>(relaxed = true)
            val router = farmEventRouter(fixture, runtime, worldAdmin = admin, harvest = harvest, special = special)
            val block = fixture.world.getBlockAt(8, 64, 8).also { it.type = Material.WHEAT }
            for (fixedCrop in listOf(false, true)) {
                every { harvest.onBreak(any(), runtime) } answers {
                    firstArg<BlockBreakEvent>().apply {
                        isCancelled = fixedCrop
                        isDropItems = false
                    }
                }
                val event = BlockBreakEvent(block, player)
                router.onBreakLowest(event)
                router.onBreakHigh(event) shouldBe true
                event.isCancelled shouldBe fixedCrop
            }
            verify(exactly = 0) { admin.remindEdit(any()) }

            clearMocks(harvest, answers = false)
            every { special.handleChannelBreak(runtime, player, block) } returns true
            router.onBreakHigh(BlockBreakEvent(block, player)) shouldBe true
            verify(exactly = 0) { harvest.onBreak(any(), any()) }
            verify(exactly = 0) { admin.remindEdit(any()) }
        }
    }
})
