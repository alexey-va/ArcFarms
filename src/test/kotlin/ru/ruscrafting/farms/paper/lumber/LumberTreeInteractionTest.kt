package ru.ruscrafting.farms.paper.lumber

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.event.Event
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockDamageEvent
import org.bukkit.event.player.PlayerAnimationEvent
import org.bukkit.event.player.PlayerAnimationType
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.LumbermillSettings
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.lumber.*
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.RuntimeTaskSupervisor
import ru.ruscrafting.farms.paper.lumber.scene.LumberPresentation
import ru.ruscrafting.farms.paper.worksite.*
import java.util.concurrent.CompletableFuture

class LumberTreeInteractionTest : FunSpec({
    test("a resumed corner finds its whole spruce after chunk load and takes both buttons on all faces") {
        MockBukkitTestRuntime.open().use { paper ->
            val f = TreeInteractionFixture(paper, scan = true)
            val player = f.player
            val se = f.world.getBlockAt(139, 74, 202)
            f.controller.onDamage(BlockDamageEvent(player, se, player.inventory.itemInMainHand, false)) shouldBe true
            val saved = f.controller.state
            saved.chopHits shouldBe 1
            f.controller.tick(f.now)
            f.controller.indexStatus shouldBe LumberIndexStatus.NO_LOADED_TREE

            f.loadWideTree()
            f.controller.onChunkChanged()
            f.controller.tick(f.now)
            val restored = f.controller.state
            restored.tree?.trunkWidth shouldBe 2
            restored.tree?.logs?.size shouldBe 44
            restored.roundId shouldBe saved.roundId
            restored.chopHits shouldBe 1
            restored.contributors shouldBe saved.contributors

            for ((i, face) in listOf(BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST).withIndex()) {
                player.gameMode = if (i < 2) org.bukkit.GameMode.SURVIVAL else org.bukkit.GameMode.CREATIVE
                val block = f.world.getBlockAt(if (i in 1..2) 139 else 138, 74, if (i >= 2) 202 else 201)
                player.teleport(block.location.clone().add(.5 + face.modX * 2, -1.0, .5 + face.modZ * 2))
                val click = if (i % 2 == 0) Action.LEFT_CLICK_BLOCK else Action.RIGHT_CLICK_BLOCK
                val axe = player.inventory.itemInMainHand
                f.now += 400L
                val offhand = PlayerInteractEvent(player, click, axe, block, face, EquipmentSlot.OFF_HAND)
                f.controller.onInteract(offhand)
                f.controller.state.chopHits shouldBe i + 1
                val event = PlayerInteractEvent(player, click, axe, block, face, EquipmentSlot.HAND)
                f.controller.onInteract(event) shouldBe true
                f.controller.onDamage(BlockDamageEvent(player, block, axe, false))
                f.controller.state.chopHits shouldBe i + 2
                block.type shouldBe Material.OAK_LOG
            }
            f.controller.state.phase shouldBe LumberPhase.FALLING
            f.now += 3_000
            f.controller.tickFast()
            f.controller.state.phase shouldBe LumberPhase.DELIMBING
            f.controller.state.branches?.targets?.size shouldBe 3
        }
    }

    test("a fifth chop waits for the full saved trunk and an off-arm swing never advances it") {
        MockBukkitTestRuntime.open().use { paper ->
            val f = TreeInteractionFixture(paper, scan = true)
            every { f.presentation.target(f.player) } returns LumberInput(LumberAction.CHOP_TREE)
            val swing = mockk<PlayerAnimationEvent> {
                every { player } returns f.player
                every { animationType } returns PlayerAnimationType.OFF_ARM_SWING
            }
            f.controller.onSwing(swing) shouldBe false
            f.controller.state.chopHits shouldBe 0
            every { swing.animationType } returns PlayerAnimationType.ARM_SWING
            repeat(5) {
                f.controller.onSwing(swing) shouldBe true
                f.now += 400L
            }
            f.controller.state.chopHits shouldBe 4
            f.controller.state.phase shouldBe LumberPhase.CHOPPING
            f.loadWideTree()
            f.controller.tick(f.now)
            f.controller.state.tree?.trunkWidth shouldBe 2
            f.controller.onSwing(swing) shouldBe true
            f.controller.state.chopHits shouldBe 5
            f.controller.state.phase shouldBe LumberPhase.FALLING
        }
    }

    test("a solo worker with a full inventory gets one working axe after freeing a slot") {
        MockBukkitTestRuntime.open().use { paper ->
            val f = TreeInteractionFixture(paper, fullInventory = true)
            val selected = f.player.inventory.heldItemSlot
            f.controller.tick(1_000L)
            f.controller.onBreakHigh(BlockBreakEvent(f.world.getBlockAt(139, 76, 202), f.player)) shouldBe true
            f.player.inventory.itemInMainHand.type shouldBe Material.STONE
            f.controller.state.chopHits shouldBe 0
            verify(exactly = 1) { f.audience.sendChat(f.player, MessageKey.FARM_ACTION_INVENTORY_FULL, any()) }

            f.player.inventory.setItem(selected, null)
            f.controller.tick(2_000L)
            f.player.inventory.itemInMainHand.type shouldBe Material.IRON_AXE
            f.controller.onBreakHigh(BlockBreakEvent(f.world.getBlockAt(139, 76, 202), f.player)) shouldBe true
            f.controller.state.chopHits shouldBe 1
            f.player.inventory.storageContents.count { it?.type == Material.IRON_AXE } shouldBe 1
        }
    }

    test("a trunk hit can reclaim a missing axe before the next tick and counts only once it is held") {
        MockBukkitTestRuntime.open().use { paper ->
            val f = TreeInteractionFixture(paper, fullInventory = true)
            val block = f.world.getBlockAt(139, 76, 202)
            f.player.inventory.setItem(f.player.inventory.heldItemSlot, null)
            f.controller.onBreakHigh(BlockBreakEvent(block, f.player)) shouldBe true
            f.player.inventory.itemInMainHand.type shouldBe Material.IRON_AXE
            f.controller.state.chopHits shouldBe 0
            f.controller.onBreakHigh(BlockBreakEvent(block, f.player)) shouldBe true
            f.controller.state.chopHits shouldBe 1
        }
    }

    test("a native selected-trunk hit outside the small root ray counts once and preserves the block") {
        MockBukkitTestRuntime.open().use { paper ->
            val f = TreeInteractionFixture(paper)
            val block = f.world.getBlockAt(139, 76, 202)
            val damage = BlockDamageEvent(f.player, block, f.player.inventory.itemInMainHand, false)
            f.controller.onDamage(damage) shouldBe true
            damage.isCancelled shouldBe true
            val broken = BlockBreakEvent(block, f.player)
            f.controller.onBreakHigh(broken) shouldBe true
            broken.isCancelled shouldBe true
            f.controller.state.chopHits shouldBe 1
            block.type shouldBe Material.OAK_LOG
        }
    }

    test("wrong forest timber is protected and gives the current action without a title") {
        MockBukkitTestRuntime.open().use { paper ->
            val f = TreeInteractionFixture(paper)
            for (type in listOf(Material.OAK_LOG, Material.OAK_LEAVES)) {
                val block = f.world.getBlockAt(142, 73, 202).apply { this.type = type }
                val event = BlockBreakEvent(block, f.player)
                f.controller.onBreakLowest(event) shouldBe true
                f.controller.onBreakHigh(event) shouldBe true
                event.isCancelled shouldBe true
                block.type shouldBe type
                f.controller.state.chopHits shouldBe 0
            }
            verify { f.audience.sendActionBar(f.player, MessageKey.LUMBER_CHOPPING_HINT, any()) }
            verify { f.access.allowInteraction("lumber-task-hint:${f.player.uniqueId}", 1_500L) }
            verify(exactly = 0) { f.audience.showScreenTitle(any(), any<MessageKey>(), any(), any()) }
        }
    }

    test("the yard stacks and crane reject breaking and axe stripping with either hand even between dispatches") {
        MockBukkitTestRuntime.open().use { paper ->
            val f = TreeInteractionFixture(paper)
            for ((block, type) in listOf(
                f.world.getBlockAt(221, 74, 182) to Material.SPRUCE_LOG,
                f.world.getBlockAt(231, 74, 181) to Material.OAK_LOG,
                f.world.getBlockAt(226, 76, 193) to Material.SPRUCE_LOG,
                f.world.getBlockAt(226, 74, 193) to Material.SPRUCE_WOOD,
            )) {
                block.type = type
                // MockBukkit exposes the block's own mutable Location.
                f.player.teleport(block.location.clone().add(0.5, 0.0, -2.0))
                val axe = ItemStack(Material.IRON_AXE)
                val damage = BlockDamageEvent(f.player, block, axe, false)
                f.controller.onDamage(damage) shouldBe true
                damage.isCancelled shouldBe true
                val breaking = BlockBreakEvent(block, f.player)
                f.controller.onBreakLowest(breaking) shouldBe true
                f.controller.onBreakHigh(breaking) shouldBe true
                breaking.isCancelled shouldBe true
                for (hand in listOf(EquipmentSlot.HAND, EquipmentSlot.OFF_HAND)) {
                    val strip = PlayerInteractEvent(f.player, Action.RIGHT_CLICK_BLOCK, axe, block, BlockFace.NORTH, hand)
                    f.controller.onInteract(strip) shouldBe true
                    strip.useItemInHand() shouldBe Event.Result.DENY
                }
                block.type shouldBe type
                f.controller.state.chopHits shouldBe 0
            }
        }
    }

    test("forest protection still skips players without permission and unrelated timber outside the forest") {
        MockBukkitTestRuntime.open().use { paper ->
            val f = TreeInteractionFixture(paper)
            val outside = f.world.getBlockAt(150, 73, 202).apply { type = Material.OAK_LOG }
            val outsideEvent = BlockBreakEvent(outside, f.player)
            f.controller.onBreakLowest(outsideEvent) shouldBe false
            f.controller.onBreakHigh(outsideEvent) shouldBe false
            outsideEvent.isCancelled shouldBe false
            f.player.addAttachment(paper.createSimplePlugin("LumberDeniedTimber"), LumbermillSettings.PERMISSION, false)
            val selectedEvent = BlockBreakEvent(f.world.getBlockAt(139, 76, 202), f.player)
            f.controller.onBreakLowest(selectedEvent) shouldBe false
            f.controller.onBreakHigh(selectedEvent) shouldBe false
            selectedEvent.isCancelled shouldBe false
            f.controller.state.chopHits shouldBe 0
            verify(exactly = 0) { f.audience.sendActionBar(any(), any(), any()) }
        }
    }
})

private class TreeInteractionFixture(paper: MockBukkitTestRuntime, fullInventory: Boolean = false, scan: Boolean = false) {
    var now = 1_000L
    private val rules = LumbermillSettings()
    val world = paper.server.addSimpleWorld(rules.world)
    private val plugin = paper.createSimplePlugin("LumberTreeInput")
    val player = paper.server.addPlayer().apply {
        teleport(Location(world, 139.5, 73.0, 204.5))
        addAttachment(plugin, LumbermillSettings.PERMISSION, true)
    }
    private val root = WorksitePosition(rules.world, 139, 73, 202)
    private val tree = LumberTreeSnapshot(root,
        (0..9).map { LumberBlockSnapshot(root.copy(y = root.y + it), "minecraft:oak_log[axis=y]") },
        listOf(LumberBlockSnapshot(root.copy(x = 140, y = 82), "minecraft:oak_leaves[persistent=false]")))
    private val token = mockk<RuntimeTaskSupervisor.Token>()
    private val tasks = if (scan) immediateTreeTasks() else mockk<WorksiteTaskPort>(relaxed = true) {
        every { lifecycleToken() } returns token
        every { runSync(token, any()) } answers { secondArg<() -> Unit>().invoke(); true }
    }
    val access = mockk<WorksiteAccessPort>(relaxed = true) {
        every { allowInteraction(any(), any()) } returns true
    }
    val audience = mockk<WorksiteAudiencePort>(relaxed = true)
    private val locale = mockk<ArcFarmsLocale> {
        every { render(any<MessageKey>(), any(), any()) } answers { Component.text(firstArg<MessageKey>().path) }
    }
    private val itemOwner = mockk<WorksiteServiceItemOwner>()
    private val items = WorksiteServiceItemController(plugin, itemOwner)
    fun loadWideTree() {
        for (x in 7..9) for (z in 11..13) world.getChunkAt(x, z)
        for (x in 138..139) for (z in 201..202) {
            world.getBlockAt(x, 72, z).type = Material.DIRT
            for (y in 73..83) world.getBlockAt(x, y, z).type = Material.OAK_LOG
            world.getBlockAt(x, 84, z).type = Material.OAK_LEAVES
        }
    }
    val presentation = mockk<LumberPresentation>(relaxed = true) { every { target(any()) } returns null }
    val controller = LumberController(rules, "spawn", locale, access, audience,
        mockk<WorksiteStatePort>(relaxed = true) { every { persistAsync() } returns CompletableFuture.completedFuture(Unit) },
        tasks, items, presentation,
        LumberEngine.start(LumberState(), tree, rules.cart, 0), { now }, LumberTreeIndex(tasks), mockk(relaxed = true),
        network = mockk(relaxed = true), incidentTethers = mockk(relaxed = true),
    )

    init {
        every { itemOwner.isActive(any()) } answers { controller.isActive(firstArg()) }
        if (fullInventory) {
            player.inventory.storageContents.indices.forEach { player.inventory.setItem(it, ItemStack(Material.STONE, 64)) }
        }
        tree.logs.forEach { world.getBlockAt(it.position.x, it.position.y, it.position.z).type = Material.OAK_LOG }
        controller.activate()
        controller.onMove(player)
    }
}
