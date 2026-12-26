package ru.ruscrafting.farms.paper.farm.care

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.data.type.Beehive
import org.bukkit.entity.BlockDisplay
import org.bukkit.entity.Interaction
import org.joml.Vector3f
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.FarmCareVisualSettings
import ru.ruscrafting.farms.config.FarmItemDisplayTransform
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmLocationOverrides
import ru.ruscrafting.farms.domain.FarmOrder
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmRules
import ru.ruscrafting.farms.domain.FarmShiftEngine
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.fixtures.FarmAsyncHarness
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort

class FarmPollinationHiveMockBukkitTest : FunSpec({
    test("normal and async planning expose real 3 by 3 hives with reusable personal charges") {
        FarmAsyncHarness("Pollination").use { h ->
            val world = h.paper.server.addSimpleWorld("farm")
            for (x in 0..1) for (z in 0..1) world.getChunkAt(x, z).load()
            val field = (2..29).flatMapTo(linkedSetOf()) { x ->
                (2..23).map { z ->
                    world.getBlockAt(x, 64, z).type = Material.FARMLAND
                    FarmPlotPosition(world.name, x, 64, z)
                }
            }
            val hiveVisual = FarmCareVisualSettings("BEEHIVE", 0, FarmItemDisplayTransform.FIXED, 1f, 0.45)
            val zone = mockk<FarmZoneSettings>(relaxed = true) {
                every { id } returns "farm"
                every { careTargetsPerPlayer } returns 15
                every { careTargetsMax } returns 45
                every { proceduralCareFixtures } returns true
                every { pollinationCharges } returns 5
                every { careSpawnsPerUpdate } returns 3
                every { careVisuals } returns mapOf(FarmCareRole.HIVE to hiveVisual)
            }
            val order = FarmOrder("pollination", mapOf("WHEAT" to 64))
            val runtime = FarmRuntime(zone, CuboidActivityRegion(world, "farm", CuboidBounds(0, 56, 0, 31, 80, 31)),
                mapOf(order.id to order), listOf(order), FarmRules(listOf(50), 1, 1_000),
                FarmShiftState(phase = FarmPhase.HARVESTING, orderId = order.id, preparationPatch = field.toList()))
            val registry = mockk<FarmBlockRegistry> { every { beds("farm") } returns field }
            val anchor = FarmPointPosition(world.name, 1.5, 65.0, 1.5)
            val overrides = FarmLocationOverrides(zones = mapOf("farm" to mapOf(FarmPointKind.HIVE to anchor)))
            val debug = ArcFarmsDebug({ false }) {}
            val plans = FarmCarePlanService(debug, registry, mockk(relaxed = true), mockk(relaxed = true),
                { overrides }, java.util.Random(99L), mockk(relaxed = true), { 1 }, { _, _ -> }, h.tasks)
            val manual = requireNotNull(plans.select(runtime, FarmCareType.POLLINATION, null))
            val pending = plans.selectAsync(runtime, FarmCareType.POLLINATION, null)
            h.until { pending.isDone }
            val plan = requireNotNull(pending.join())
            for (selected in listOf(manual, plan)) {
                selected.goal shouldBe 8
                selected.targets.count { it.role == FarmCareRole.HIVE } shouldBe 3
                selected.targets.count { it.role == FarmCareRole.FLOWER_PATCH } shouldBe 7
            }
            runtime.state = FarmShiftEngine.startCare(runtime.state, plan.type, plan.targets, plan.goal).state
            val access = mockk<WorksiteAccessPort>(relaxed = true) {
                every { hasAccess(any(), any()) } returns true
                every { allowInteraction(any(), any()) } returns true
            }
            val care = FarmCareController(h.plugin, { mockk(relaxed = true) }, mockk(relaxed = true), debug,
                access, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
                registry, plans, mockk(relaxed = true), mockk(relaxed = true),
                FarmTransitionSink { owner, result, _ -> owner.state = result.state },
                { listOf(runtime) }, { 0L }, tasks = h.tasks, displays = mockk(relaxed = true))

            // First budgeted update creates all three supplies before the flowers.
            care.ensure(runtime)
            val hives = world.entities.filterIsInstance<BlockDisplay>()
            val hitboxes = world.entities.filterIsInstance<Interaction>()
            hives shouldHaveSize 3
            hitboxes shouldHaveSize 3
            val player = h.paper.addPlayer("Pollinator")
            for ((index, box) in hitboxes.withIndex()) {
                val display = hives.single { care.identity(it) == care.identity(box) }
                val data = display.block as Beehive
                data.material shouldBe Material.BEEHIVE
                data.honeyLevel shouldBe data.maximumHoneyLevel
                display.transformation.translation shouldBe Vector3f(-1.5f, 0f, -1.5f)
                display.transformation.scale shouldBe Vector3f(3f)
                display.location shouldBe box.location
                val point = plan.targets.single { it.id == care.identity(box)!!.targetId }.position
                box.location.y shouldBe if (point == anchor) 65.0 else 64.9375
                box.interactionWidth shouldBe 3f
                box.interactionHeight shouldBe 3f
                box.isPersistent shouldBe false
                display.isPersistent shouldBe false
                FarmPollinationHive.matches(listOf(display, box)) shouldBe true
                player.gameMode = if (index == 1) GameMode.CREATIVE else GameMode.SURVIVAL
                player.teleport(box.location.clone().add(0.0, 0.0, 2.0))
                care.hasPollen(player, runtime) shouldBe false
                care.interact(player, box)
                care.hasPollen(player, runtime) shouldBe true
                runtime.state.careProgress() shouldBe 1
                care.releasePlayer(player, "left_zone")
            }
            runtime.state.contributors[player.uniqueId] shouldBe 1
            care.clear(runtime, "complete") shouldBe true
            world.entities.filter(care::owns) shouldHaveSize 0
            world.getBlockAt(1, 65, 1).type shouldBe Material.AIR
        }
    }
})
