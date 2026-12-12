package ru.ruscrafting.farms.paper.mine.expedition

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.mine.lift.MineLiftAccess
import ru.ruscrafting.farms.paper.navigation.MineExpeditionNavigation
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.domain.mine.expedition.ExpeditionBounds
import ru.ruscrafting.farms.domain.mine.expedition.ExpeditionPoint
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionGenerator
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionMachines
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionMotion
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionObjectives
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionPlacement
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionStage
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionState
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionPlan

class MineExpeditionPortalPolicyTest : FunSpec({
    test("three public landings face the lift, preserve their exits and route back to the clicked level") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("compact_mine")
            val region = CuboidActivityRegion(world, "mine", CuboidBounds(0, 64, 0, 87, 139, 87))
            val point = Location(world, 29.0, 111.0, 47.5)
            val floors = listOf("middle" to 97.0, "bottom" to 83.0, "top" to 111.0).map { (id, y) ->
                MineLiftAccess.FloorSnapshot(id, y, Location(world, 28.5, y, 43.5, -90f, 0f))
            }
            val gates = MineExpeditionPortalPolicy.entrances(point, region, floors)
            gates.map { it.id } shouldBe listOf("enter_top", "enter_middle", "enter_bottom")
            for (floor in floors) {
                val player = Location(world, 21.5, floor.y + 0.1, 43.5)
                val gate = requireNotNull(MineExpeditionPortalPolicy.nearest(gates, region, player))
                gate.at shouldBe Location(world, 30.5, floor.y, 43.5, 90f, 0f)
                gate.returnAt shouldBe Location(world, 28.5, floor.y, 43.5, 90f, 0f)
                floor.exit.yaw shouldBe -90f
                val approach = MineExpeditionNavigation.candidates(gate.at).first()
                approach.x shouldBe 27.5
                approach.z shouldBe 43.5
                approach.y shouldBe floor.y
                (approach.direction.x > .99) shouldBe true
            }
            val outside = Location(paper.server.addSimpleWorld("spawn"), 21.5, 83.0, 43.5)
            MineExpeditionPortalPolicy.nearest(gates, region, outside) shouldBe gates.first()
            MineExpeditionPortalPolicy.entrances(point, region, emptyList()).single().at shouldBe point
            val remote = Location(world, 70.0, 111.0, 49.0)
            MineExpeditionPortalPolicy.entrances(remote, region, floors).single().at shouldBe remote
            MineExpeditionPortalPolicy.entrances(outside, region, floors) shouldBe emptyList()
        }
    }

    test("the return frame on the diagonal bottom landing faces the lift, not the wall") {
        val scene = mockk<MineExpeditionScene> {
            every { plan } returns MineExpeditionGenerator.plan(MineExpeditionKind.LAST_DESCENT, 71L)
            every { at(any()) } answers {
                val p = firstArg<ExpeditionPoint>()
                Location(null, p.x.toDouble(), p.y.toDouble(), p.z.toDouble())
            }
        }
        val at = MineExpeditionPortalPolicy.faceDescentLift(scene, Location(null, 6.0, 9.0, 7.0))
        val towardLift = org.bukkit.util.Vector(-6.0, 0.0, -7.0).normalize()
        (at.direction.dot(towardLift) > .99999) shouldBe true
    }

    test("co-located factory entry and exit render one return portal") {
        val point = ExpeditionPoint(0, 5, 24)

        MineExpeditionPortalPolicy.returnStationIds(plan(point, point)) shouldContainExactly listOf("entry")
    }

    test("legacy factory stations still expose only the entry return portal") {
        val entry = ExpeditionPoint(-5, 5, 24)
        val exit = ExpeditionPoint(5, 5, 24)

        MineExpeditionPortalPolicy.returnStationIds(plan(entry, exit)) shouldContainExactly listOf("entry")
    }

    test("factory arrival moves into the hall and faces its -Z aisle") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val world = paper.server.addSimpleWorld("factory-portal")
            val entry = Location(world, 0.5, 64.0, 24.5, 0f, 22f)

            val arrival = MineExpeditionPortalPolicy.arrival(MineExpeditionKind.DEAD_FACTORY, entry)

            arrival.x shouldBe 0.5
            arrival.y shouldBe 64.0
            arrival.z shouldBe 21.5
            arrival.yaw shouldBe 180f
            arrival.pitch shouldBe 0f
            entry.z shouldBe 24.5
            entry.yaw shouldBe 0f
            entry.pitch shouldBe 22f
            val ark = MineExpeditionPortalPolicy.arrival(MineExpeditionKind.DRILLING_ARK, entry)
            ark.z shouldBe 26.5
            ark.yaw shouldBe 0f
        } finally {
            paper.close()
        }
    }

    test("a returning miner reaches every live deck and has a clear return portal away from the workstations") {
        val plan = MineExpeditionGenerator.plan(MineExpeditionKind.LAST_DESCENT, 71L)
        val middle = ExpeditionPoint(0, 33, 4)
        val bottom = ExpeditionPoint(0, 9, 4)
        val landings = mapOf(
            MineExpeditionStage.DESCENT_MIDDLE to ExpeditionPoint(0, 57, 22),
            MineExpeditionStage.DESCENT_COUNTERWEIGHTS to middle,
            MineExpeditionStage.DESCENT_POWER_CELLS to middle,
            MineExpeditionStage.DESCENT_BOTTOM to middle,
            MineExpeditionStage.DESCENT_CORE_VALVES to bottom,
            MineExpeditionStage.DESCENT_ENGINE to bottom,
        )
        val placement = MineExpeditionPlacement("world", 0, 0, 0, 71L, 4)
        val portals = MineExpeditionPortalPolicy.returnStationIds(plan).map { plan.stations.getValue(it) } +
            MineExpeditionPortalPolicy.landingReturns(plan).values
        portals.map { it.y }.sorted() shouldBe listOf(9, 33, 57)
        val controls = plan.stations.filterKeys { it !in setOf("entry", "exit") && !it.startsWith("lift_") }
        portals.forEach { portal ->
            for (dx in -1..1) {
                plan.blocks.getValue(portal.offset(dx, -1)) shouldNotBe "minecraft:air"
                for (dy in 0..2) plan.blocks.getValue(portal.offset(dx, dy)) shouldBe "minecraft:air"
            }
            controls.values.filter { it.y == portal.y }.forEach { control ->
                val dx = control.x - portal.x
                val dz = control.z - portal.z
                (dx * dx + dz * dz > 36) shouldBe true
            }
        }
        landings.forEach { (stage, expected) ->
            val state = MineExpeditionState(placement, stage)
            val point = MineExpeditionPortalPolicy.descentArrival(plan, state, driving = false)
            point shouldBe expected
            plan.blocks.getValue(point.offset(dy = -1)) shouldNotBe "minecraft:air"
            plan.blocks.getValue(point) shouldBe "minecraft:air"
            plan.blocks.getValue(point.offset(dy = 1)) shouldBe "minecraft:air"
        }

        val cabin = MineExpeditionMachines.blocks(plan.kind)
        cabin[ExpeditionPoint(0, -1, 0)] shouldBe "minecraft:spruce_planks"
        cabin[ExpeditionPoint(0, 0, 0)] shouldBe null
        cabin[ExpeditionPoint(0, 1, 0)] shouldBe null
        cabin[ExpeditionPoint(0, -1, 1)] shouldBe "minecraft:spruce_planks"
        cabin[ExpeditionPoint(0, 0, 1)] shouldBe null
        cabin[ExpeditionPoint(0, 1, 1)] shouldBe null
        mapOf(
            MineExpeditionStage.DESCENT_MIDDLE to middle,
            MineExpeditionStage.DESCENT_BOTTOM to bottom,
            MineExpeditionStage.DESCENT_ENGINE to ExpeditionPoint(0, 57, 4),
        ).forEach { (stage, next) ->
            val start = MineExpeditionState(placement, stage)
            for (step in 1 until MineExpeditionMotion.steps(plan, start)) {
                val paused = start.copy(motionStep = step)
                val deck = MineExpeditionMotion.position(plan, paused)
                val arrival = MineExpeditionPortalPolicy.descentArrival(plan, paused, driving = false)
                arrival shouldBe deck.offset(dz = 1)
                val control = MineExpeditionObjectives.targets(plan, paused, deck).single().position
                control shouldBe deck.offset(2, 0, -1)
                val at = Location(null, arrival.x.toDouble(), arrival.y.toDouble(), arrival.z.toDouble())
                val target = Location(null, control.x.toDouble(), control.y.toDouble(), control.z.toDouble())
                MineExpeditionPortalPolicy.faceLiftControl(at, target)
                val eye = at.toVector().setY(at.y + 1.62)
                val hit = target.toVector().setY(target.y + 1.0)
                (eye.distance(hit) < 3.0) shouldBe true
                (at.direction.dot(hit.subtract(eye).normalize()) > 0.999) shouldBe true
                MineExpeditionPortalPolicy.descentArrival(plan, paused, driving = true) shouldBe next
            }
        }
    }

    test("the previous layout retains its bottom return and mid-level players can leave too") {
        val plan = MineExpeditionGenerator.plan(MineExpeditionKind.LAST_DESCENT, 71L, 3)
        MineExpeditionPortalPolicy.returnStationIds(plan) shouldContainExactly listOf("entry", "exit")
        MineExpeditionPortalPolicy.landingReturns(plan).values.single() shouldBe ExpeditionPoint(0, 15, 14)
        val state = MineExpeditionState(MineExpeditionPlacement("world", 0, 0, 0, 71L, 3), MineExpeditionStage.DESCENT_ENGINE)
        MineExpeditionPortalPolicy.descentArrival(plan, state, driving = false) shouldBe ExpeditionPoint(0, 5, 4)
    }

    test("a landing must stay dry, clear and supported until the teleport") {
        MockBukkitTestRuntime.open().use {
            val floor = mockk<Block>()
            val feet = mockk<Block>()
            val head = mockk<Block>()
            val world = mockk<World>()
            every { world.isChunkLoaded(0, 0) } returns true
            every { world.minHeight } returns -64
            every { world.maxHeight } returns 320
            every { world.getBlockAt(any<Location>()) } returns feet
            every { feet.getRelative(0, -1, 0) } returns floor
            every { feet.getRelative(0, 1, 0) } returns head
            every { floor.type } returns Material.SPRUCE_PLANKS
            listOf(feet, head).forEach { block ->
                every { block.type } returns Material.AIR
                every { block.isPassable } returns true
                every { block.isLiquid } returns false
            }
            val at = Location(world, 0.5, 64.0, 0.5)
            MineExpeditionPortalPolicy.safeArrival(at) shouldBe true
            every { head.isPassable } returns false
            MineExpeditionPortalPolicy.safeArrival(at) shouldBe false
            every { head.isPassable } returns true
            every { feet.isLiquid } returns true
            MineExpeditionPortalPolicy.safeArrival(at) shouldBe false
            every { feet.isLiquid } returns false
            every { floor.type } returns Material.AIR
            MineExpeditionPortalPolicy.safeArrival(at) shouldBe false
            every { floor.type } returns Material.SPRUCE_PLANKS
            every { world.isChunkLoaded(0, 0) } returns false
            MineExpeditionPortalPolicy.safeArrival(at) shouldBe false
        }
    }
})

private fun plan(entry: ExpeditionPoint, exit: ExpeditionPoint) = MineExpeditionPlan(
    kind = MineExpeditionKind.DEAD_FACTORY,
    seed = 1L,
    bounds = ExpeditionBounds(ExpeditionPoint(-32, 0, -32), ExpeditionPoint(32, 20, 32)),
    blocks = emptyMap(),
    stations = mapOf("entry" to entry, "exit" to exit),
    routes = emptyMap(),
    walkingRoutes = emptyList(),
)
