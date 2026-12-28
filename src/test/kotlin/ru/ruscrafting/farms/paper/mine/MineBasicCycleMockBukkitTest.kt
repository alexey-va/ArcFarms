package ru.ruscrafting.farms.paper.mine

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.Player
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockDamageEvent
import org.bukkit.inventory.ItemStack
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.config.MineShiftFloor
import ru.ruscrafting.farms.config.ZoneReference
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.CuboidRegionGateway
import ru.ruscrafting.farms.paper.WorksiteRuntimePort
import ru.ruscrafting.farms.paper.WorksiteTickBudget
import ru.ruscrafting.farms.paper.mineClientBreakTicks
import ru.ruscrafting.farms.paper.mine.incident.entity.MineIncidentEntityEffects
import ru.ruscrafting.farms.paper.mine.incident.entity.MineIncidentEntityIdentity
import ru.ruscrafting.farms.paper.mine.incident.entity.MineIncidentEntityKind
import ru.ruscrafting.farms.paper.mine.index.MineAnchorRole
import ru.ruscrafting.farms.paper.mine.index.MineIndexDefinition
import ru.ruscrafting.farms.paper.mine.index.MineIndexedTarget
import ru.ruscrafting.farms.paper.mine.lift.MineLiftAccess
import java.util.UUID

class MineBasicCycleMockBukkitTest : FunSpec({
    test("client resync delay follows the original vanilla break speed") {
        mineClientBreakTicks(1.0f) shouldBe 1L
        mineClientBreakTicks(0.5f) shouldBe 2L
        mineClientBreakTicks(1.0f / 150.0f) shouldBe 150L
        mineClientBreakTicks(0.0f) shouldBe 400L
    }

    lateinit var paper: MockBukkitTestRuntime

    beforeEach { paper = MockBukkitTestRuntime.open() }
    afterEach { paper.close() }

    test("arrival and late join share the shift floor, blocked exits fall back and the next order moves only after completion") {
        val world = paper.server.addSimpleWorld("world")
        val default = Location(world, 11.5, 80.0, 5.5)
        val lower = Location(world, 4.5, 60.0, 5.5)
        val upper = Location(world, 4.5, 80.0, 5.5)
        world.getChunkAt(0, 0).load()
        world.isChunkLoaded(0, 0) shouldBe true
        for (landing in listOf(lower, upper)) {
            landing.block.getRelative(0, -1, 0).type = Material.STONE
            landing.block.type = Material.AIR
            landing.block.getRelative(0, 1, 0).type = Material.AIR
        }
        val lift = mockk<MineLiftAccess>(relaxed = true) {
            every { floors() } returns listOf(MineLiftAccess.FloorSnapshot("top", upper.y, upper),
                MineLiftAccess.FloorSnapshot("bottom", lower.y, lower))
        }
        val base = miningOnlySettings()
        val first = base.orders.first().copy(shiftFloor = MineShiftFloor("bottom", 50, 69))
        val second = first.copy(id = "second", shiftFloor = MineShiftFloor("top", 70, 90))
        val settings = base.copy(orders = listOf(first, second))
        val graph = testMineComponentGraph(paper.createSimplePlugin("MineArrival"), CuboidRegionGateway(),
            immediateMinePort(), clock = { 1_000L }, journal = ImmediateMineJournal(), lift = lift)
        graph.module.rebuild(listOf(settings), emptyMap(), 5_000L)
        val runtime = requireNotNull(graph.registry.byId(settings.id))
        graph.module.arrival(default) shouldBe lower
        val seam = listOf(9, 10).map { x ->
            world.getBlockAt(x, 60, 5).also {
                it.type = Material.STONE
                it.getRelative(0, 1, 0).type = Material.AIR
            }
        }
        graph.index.replaceZone(MineIndexDefinition(settings.id, runtime.region, setOf(Material.STONE)),
            listOf(world.getChunkAt(0, 0)),
            seam.map { MineIndexedTarget(it.position(), setOf(MineAnchorRole.MINEABLE)) })
        val facing = graph.module.arrival(default)
        facing.toVector() shouldBe lower.toVector()
        (facing.direction.x > .95) shouldBe true
        lower.yaw shouldBe 0f
        runtime.state = runtime.state.copy(phase = MinePhase.MINING, orderId = first.id, sequence = 1)
        graph.module.arrival(default) shouldBe facing
        runtime.state = runtime.state.copy(phase = MinePhase.EXTRACTION)
        graph.module.arrival(default) shouldBe lower
        lower.block.getRelative(0, 1, 0).type = Material.STONE
        graph.module.arrival(default) shouldBe default
        lower.block.getRelative(0, 1, 0).type = Material.AIR
        lower.block.getRelative(0, -1, 0).type = Material.MAGMA_BLOCK
        graph.module.arrival(default) shouldBe default
        runtime.state = runtime.state.copy(phase = MinePhase.COOLDOWN)
        graph.module.arrival(default) shouldBe upper
        val outside = Location(world, 22.5, 80.0, 5.5)
        graph.module.arrival(outside) shouldBe outside
    }

    test("any matching ore on the shift floor counts while ore or a miner across a floor boundary cannot contribute") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("FloorMiner")
        player.teleport(Location(world, 5.5, 64.0, 5.5))
        player.inventory.setItemInMainHand(ItemStack(Material.IRON_PICKAXE))
        val base = miningOnlySettings()
        val settings = base.copy(orders = base.orders.map {
            it.copy(miningRequired = 100, miningMaterials = setOf("IRON_ORE"), shiftFloor = MineShiftFloor("top", 64, 90))
        })
        val graph = graph(paper, settings)
        val runtime = requireNotNull(graph.registry.byId(settings.id))
        val local = world.getBlockAt(6, 64, 5).also { it.type = Material.IRON_ORE }
        val other = world.getBlockAt(6, 63, 5).also { it.type = Material.IRON_ORE }
        graph.index.replaceZone(MineIndexDefinition(settings.id, runtime.region, setOf(Material.IRON_ORE)),
            listOf(world.getChunkAt(0, 0)),
            listOf(local, other).map { MineIndexedTarget(it.position(), setOf(MineAnchorRole.MINEABLE)) })
        graph.module.tick(1_000L)
        graph.breakManagedOre(other, player).isCancelled shouldBe true
        other.type shouldBe Material.IRON_ORE
        player.teleport(Location(world, 5.5, 63.0, 5.5))
        graph.breakManagedOre(local, player).isCancelled shouldBe true
        runtime.state.contributors shouldBe emptyMap()
        player.teleport(Location(world, 5.5, 64.0, 5.5))
        graph.breakManagedOre(local, player).isCancelled shouldBe false
        runtime.state.mined shouldBe 1
        runtime.state.contributors shouldBe mapOf(player.uniqueId to 1)
    }

    test("idle mine guidance is available outside the region and auto-starts for a nearby miner") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("NearbyMiner")
        player.teleport(Location(world, 10.5, 70.0, 22.5))
        val graph = graph(paper, miningOnlySettings())
        val runtime = graph.registry.byId("old_shafts")!!
        indexMineables(graph, runtime, world)

        val view = requireNotNull(graph.guidance.view(player.uniqueId))
        val plain = PlainTextComponentSerializer.plainText()
        plain.serialize(view.title).isNotBlank() shouldBe true
        plain.serialize(view.subtitle).isNotBlank() shouldBe true
        plain.serialize(view.barName).isNotBlank() shouldBe true
        runtime.state.phase shouldBe MinePhase.IDLE
        runtime.region.contains(player.location) shouldBe false

        graph.module.tick(1_000L)

        runtime.state.phase shouldBe MinePhase.MINING
        runtime.state.objective shouldBe null
    }

    test("resource order counts matching ore anywhere without assigning mandatory targets") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("ResourceMiner")
        player.teleport(Location(world, 5.5, 64.0, 5.5))
        player.inventory.setItemInMainHand(ItemStack(Material.IRON_PICKAXE))
        val original = miningOnlySettings()
        val settings = original.copy(orders = original.orders.map {
            it.copy(miningRequired = 100, miningMaterials = setOf("IRON_ORE"))
        })
        val graph = graph(paper, settings)
        val runtime = graph.registry.byId("old_shafts")!!
        val stone = world.getBlockAt(1, 64, 2).also { it.type = Material.STONE }
        val ore = world.getBlockAt(19, 64, 19).also { it.type = Material.IRON_ORE }
        graph.index.replaceZone(
            MineIndexDefinition(settings.id, runtime.region, setOf(Material.STONE, Material.IRON_ORE)),
            listOf(world.getChunkAt(0, 0), world.getChunkAt(1, 1)),
            listOf(stone, ore).map { MineIndexedTarget(it.position(), setOf(MineAnchorRole.MINEABLE)) },
        )
        graph.module.tick(1_000L)
        runtime.state.phase shouldBe MinePhase.MINING
        runtime.state.objective shouldBe null
        graph.guidance.view(player.uniqueId)!!.targets.isEmpty() shouldBe true
        graph.breakManagedOre(stone, player)
        runtime.state.mined shouldBe 0
        graph.breakManagedOre(ore, player)
        runtime.state.mined shouldBe 1
        graph.breakManagedOre(ore, player)
        runtime.state.mined shouldBe 1
        graph.recovery.processDue(4_000L)
        // The journal restored the position; either weighted material may have been selected.
        ore.type = Material.IRON_ORE
        graph.breakManagedOre(ore, player)
        runtime.state.mined shouldBe 2
        val saved = graph.module.states()
        graph.module.rebuild(listOf(settings), saved, 5_000L)
        graph.registry.byId(settings.id)!!.state.mined shouldBe 2
    }

    test("ordinary and deepslate variants share one configured resource quota") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("VariantMiner")
        player.teleport(Location(world, 5.5, 64.0, 5.5))
        player.inventory.setItemInMainHand(ItemStack(Material.IRON_PICKAXE))
        val original = miningOnlySettings()
        val settings = original.copy(
            materialWeights = linkedMapOf("STONE" to 1, "IRON_ORE" to 1),
            orders = original.orders.map {
                it.copy(
                    miningRequired = 2,
                    miningMaterials = emptySet(),
                    miningRequirements = emptyMap(),
                    miningResources = setOf("IRON"),
                    resourceRequirements = mapOf("IRON" to 2),
                )
            },
        )
        val port = immediateMinePort()
        val graph = graph(paper, settings, port = port)
        val runtime = graph.registry.byId(settings.id)!!
        val ordinary = world.getBlockAt(2, 64, 2).also { it.type = Material.IRON_ORE }
        val deepslate = world.getBlockAt(3, 64, 2).also { it.type = Material.DEEPSLATE_IRON_ORE }
        graph.index.replaceZone(
            MineIndexDefinition(settings.id, runtime.region, runtime.mineableMaterials),
            listOf(world.getChunkAt(0, 0)),
            listOf(ordinary, deepslate).map { MineIndexedTarget(it.position(), setOf(MineAnchorRole.MINEABLE)) },
        )

        graph.module.tick(1_000L)
        graph.breakManagedOre(ordinary, player).isCancelled shouldBe false
        graph.breakManagedOre(deepslate, player).isCancelled shouldBe false
        ordinary.type shouldBe Material.AIR
        deepslate.type shouldBe Material.AIR

        runtime.state.mined shouldBe 2
        runtime.state.minedByMaterial shouldBe mapOf("IRON" to 2)
        runtime.state.phase shouldBe MinePhase.EXTRACTION
        verify(exactly = 1) {
            port.showScreenTitle(
                player,
                MessageKey.MINE_RESOURCE_COMPLETED,
                mapOf("resource" to Component.text("Iron")),
                "mine:resource-complete:IRON",
            )
        }
    }

    test("managed ore is consumed by the order without item or experience drops") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("OrderOnlyMiner")
        player.teleport(Location(world, 5.5, 64.0, 5.5))
        player.inventory.setItemInMainHand(ItemStack(Material.IRON_PICKAXE))
        val original = miningOnlySettings()
        val settings = original.copy(
            materialWeights = linkedMapOf("STONE" to 1, "COAL_ORE" to 1),
            orders = original.orders.map { it.copy(miningRequired = 100, miningMaterials = setOf("COAL_ORE")) },
        )
        val graph = graph(paper, settings)
        val runtime = graph.registry.byId(settings.id)!!
        val ore = world.getBlockAt(2, 64, 2).also { it.type = Material.COAL_ORE }
        graph.index.replaceZone(
            MineIndexDefinition(settings.id, runtime.region, setOf(Material.STONE, Material.COAL_ORE)),
            listOf(world.getChunkAt(0, 0)),
            listOf(MineIndexedTarget(ore.position(), setOf(MineAnchorRole.MINEABLE))),
        )
        graph.module.tick(1_000L)
        val damage = BlockDamageEvent(player, ore, player.inventory.itemInMainHand, false)

        graph.module.onBlockDamage(damage) shouldBe true
        damage.instaBreak shouldBe false
        damage.isCancelled shouldBe false
        runtime.state.mined shouldBe 0

        val event = BlockBreakEvent(ore, player).also { it.expToDrop = 7 }
        graph.module.onBreakLowest(event) shouldBe true
        graph.module.onBreakHigh(event) shouldBe true
        event.isCancelled shouldBe false
        // MockBukkit does not execute ServerPlayerGameMode's post-event native mutation.
        ore.type shouldBe Material.COAL_ORE
        runtime.state.mined shouldBe 0
        graph.module.onBreakMonitor(event) shouldBe true
        ore.setType(Material.AIR, false)

        runtime.state.mined shouldBe 1
        event.isDropItems shouldBe false
        event.expToDrop shouldBe 0
        ore.type shouldBe Material.AIR
        player.inventory.contents.none { it?.type == Material.COAL } shouldBe true
        player.totalExperience shouldBe 0
    }

    test("natural cave walls receive a connected order deposit and do not exceed the deficit") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("WallMiner")
        player.teleport(Location(world, 5.5, 64.0, 5.5))
        val original = miningOnlySettings()
        val settings = original.copy(orders = original.orders.map {
            it.copy(miningRequired = 16, miningMaterials = setOf("IRON_ORE"))
        })
        val graph = graph(paper, settings)
        val runtime = graph.registry.byId(settings.id)!!
        val wall = (2..5).flatMap { x -> (64..67).map { y ->
            world.getBlockAt(x, y, 2).also { it.type = if (x % 2 == 0) Material.STONE else Material.TUFF }
        } }
        graph.index.replaceZone(MineIndexDefinition(settings.id, runtime.region, setOf(Material.STONE, Material.IRON_ORE)),
            listOf(world.getChunkAt(0, 0)), wall.map { MineIndexedTarget(it.position(), setOf(MineAnchorRole.SUPPORT)) })
        graph.module.tick(1_000L)
        graph.module.updateVisuals()
        runtime.state.phase shouldBe MinePhase.MINING
        wall.count { it.type == Material.IRON_ORE } shouldBe 8
        graph.recovery.processDue(5_000L)
        graph.veins.tick(runtime, 6_000L)
        wall.count { it.type == Material.IRON_ORE } shouldBe 16
        wall.forEach { graph.index.contains(settings.id, it, MineAnchorRole.MINEABLE) shouldBe true }
        runtime.state.mined shouldBe 0
    }

    test("prearmed visible ore is not counted twice when supplying the remaining quota") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("WarmSupplyMiner")
        player.teleport(Location(world, 5.5, 64.0, 5.5))
        player.inventory.setItemInMainHand(ItemStack(Material.IRON_PICKAXE))
        val original = miningOnlySettings()
        val settings = original.copy(orders = original.orders.map {
            it.copy(miningRequired = 6, miningMaterials = setOf("IRON_ORE"))
        })
        val graph = graph(paper, settings)
        val runtime = graph.registry.byId(settings.id)!!
        val wall = (2..5).flatMap { x -> (64..67).map { y ->
            world.getBlockAt(x, y, 2).also { it.type = Material.STONE }
        } }
        wall.take(2).forEach { it.type = Material.IRON_ORE }
        graph.index.replaceZone(MineIndexDefinition(settings.id, runtime.region, runtime.mineableMaterials),
            listOf(world.getChunkAt(0, 0)), wall.map {
                MineIndexedTarget(it.position(), setOf(MineAnchorRole.SUPPORT, MineAnchorRole.MINEABLE))
            })
        graph.module.tick(1_000L)
        wall.take(2).forEach { graph.mining.prepareHit(player, it) shouldBe true }
        graph.recovery.records().size shouldBe 2

        graph.veins.tick(runtime, 1_000L)

        wall.count { it.type == Material.IRON_ORE } shouldBe 6
        runtime.state.mined shouldBe 0
    }

    test("large mines spread managed veins across vertical sections") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("SpreadMiner")
        player.teleport(Location(world, 5.5, 10.0, 5.5))
        val original = miningOnlySettings()
        val settings = original.copy(
            reference = ZoneReference("world", null, CuboidBounds(0, 0, 0, 20, 99, 20)),
            orders = original.orders.map { it.copy(miningRequired = 40, miningMaterials = setOf("IRON_ORE")) },
        )
        val graph = graph(paper, settings)
        val runtime = graph.registry.byId(settings.id)!!
        val walls = listOf(10, 30, 50, 70, 90).flatMap { floorY ->
            (2..5).flatMap { x -> (floorY..floorY + 3).map { y ->
                world.getBlockAt(x, y, 2).also { it.type = Material.STONE }
            } }
        }
        graph.index.replaceZone(
            MineIndexDefinition(settings.id, runtime.region, setOf(Material.STONE, Material.IRON_ORE)),
            listOf(world.getChunkAt(0, 0)),
            walls.map { MineIndexedTarget(it.position(), setOf(MineAnchorRole.SUPPORT)) },
        )

        graph.module.tick(1_000L)
        var now = 1_000L
        fun stock() = walls.count { it.type == Material.IRON_ORE }

        // Let long surveys yield at the real time limit. Do not equate ticks with finished scans.
        for (expected in listOf(8, 16, 24, 32, 40, 40)) {
            val before = stock()
            var slices = 0
            do {
                graph.recovery.processDue(now)
                var nanos = 0L
                val budget = WorksiteTickBudget(1_024, nowNanos = { nanos.also { nanos += 1_000_000L } })
                graph.veins.tick(runtime, now, budget)
                if (budget.stoppedByTime) stock() shouldBe before
                now += 50L
                slices++
                check(slices <= 10) { "Vein survey did not resume after yielding" }
            } while (budget.stoppedByTime)
            (slices > 1) shouldBe true
            stock() shouldBe expected
            now += 5_000L
        }

        // Count actual occupied floors independently of the production band calculation.
        walls.filter { it.type == Material.IRON_ORE }
            .groupingBy { it.y / 20 }.eachCount().values.sorted() shouldBe listOf(8, 16, 16)
    }

    test("the V2 runtime rejects a legacy zone even when its region and materials are valid") {
        paper.server.addSimpleWorld("world")
        val settings = miningOnlySettings()
        val legacy = settings.copy(engineVersion = 1)
        val regions = CuboidRegionGateway()
        shouldThrow<IllegalArgumentException> {
            MineRuntimeFactory.build(listOf(legacy), emptyMap(), 5_000L, regions)
        }
        MineRuntimeFactory.build(listOf(settings), emptyMap(), 5_000L, regions).single().settings shouldBe settings
    }

    test("startup validates the migrated legacy order before building the ordinary resource runtime") {
        paper.server.addSimpleWorld("world")
        val settings = miningOnlySettings()
        val legacy = ru.ruscrafting.farms.domain.MineShiftState(
            engineVersion = 2, phase = MinePhase.MINING, orderId = "removed_vein", sequence = 7, mined = 12,
        )
        ru.ruscrafting.farms.paper.MineController.validatePersisted(listOf(settings), mapOf(settings.id to legacy))
        val restored = MineRuntimeFactory.build(listOf(settings), mapOf(settings.id to legacy), 5_000L, CuboidRegionGateway()).single()
        restored.state.phase shouldBe MinePhase.IDLE
        restored.state.sequence shouldBe 7L
        restored.state.mined shouldBe 0
    }

    test("unauthorized and admin players outside a mine cannot auto-start it") {
        val world = paper.server.addSimpleWorld("world")
        val unauthorized = paper.server.addPlayer("UnauthorizedMiner")
        val admin = paper.server.addPlayer("AdminMiner")
        listOf(unauthorized, admin).forEach { it.teleport(Location(world, 10.5, 70.0, 22.5)) }
        val port = immediateMinePort().also {
            every { it.guarded(any(), any()) } answers { secondArg<() -> Unit>().invoke() }
            every { it.hasAccess(unauthorized, any()) } returns false
            every { it.isAdminEditing(admin) } returns true
        }
        val graph = testMineComponentGraph(
            paper.createSimplePlugin("MineBasicBoundaryTest"), CuboidRegionGateway(), port,
            clock = { 1_000L }, journal = ImmediateMineJournal(),
        )
        graph.module.rebuild(listOf(miningOnlySettings()), emptyMap(), 5_000L)
        val runtime = graph.registry.byId("old_shafts")!!
        indexMineables(graph, runtime, world)

        graph.module.tick(1_000L)

        runtime.state.phase shouldBe MinePhase.IDLE
        runtime.state.sequence shouldBe 0L
    }

    test("an expedition with no gate can use another permitted incident and preserves its full quota and incident slot") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("ReserveMiner")
        player.teleport(Location(world, 5.5, 64.0, 5.5))
        player.inventory.setItemInMainHand(ItemStack(Material.IRON_PICKAXE))
        val original = miningOnlySettings()
        val settings = original.copy(orders = original.orders.map {
            it.copy(incidentTypes = listOf(MineIncidentType.DEAD_FACTORY, MineIncidentType.CREATURE_NEST))
        })
        val graph = graph(paper, settings)
        val runtime = graph.registry.byId("old_shafts")!!
        indexMineables(graph, runtime, world)
        graph.module.tick(1_000L)
        runtime.state = runtime.state.copy(incidentSchedule = listOf(MineIncidentType.DEAD_FACTORY))
        graph.breakManagedOre(world.getBlockAt(1, 64, 2), player)
        graph.module.tick(2_000L)
        runtime.state.incidentSchedule shouldBe listOf(MineIncidentType.DEAD_FACTORY)
        graph.breakManagedOre(world.getBlockAt(2, 64, 2), player)
        graph.module.tick(7_000L)
        runtime.state.phase shouldBe MinePhase.EXTRACTION
        runtime.state.incidentSchedule shouldBe listOf(MineIncidentType.DEAD_FACTORY)

        prepareMineAndNests(graph, runtime, world)
        graph.module.tick(12_000L)
        runtime.state.incident?.type shouldBe MineIncidentType.CREATURE_NEST
        runtime.state.incidentSchedule shouldBe listOf(MineIncidentType.DEAD_FACTORY)
        runtime.state.incidentCursor shouldBe 0
        val saved = graph.module.states()
        graph.module.rebuild(listOf(settings), saved, 5_000L)
        val resumed = graph.registry.byId("old_shafts")!!
        resumed.state.incident?.type shouldBe MineIncidentType.CREATURE_NEST
        resumed.state.resumePhase shouldBe MinePhase.EXTRACTION
        resumed.state.mined shouldBe 2
        val targets = resumed.state.objective!!.targets
        targets.filter { it.role.value == "creature" }.forEach { graph.creatureNest.defeat(resumed, it.id, player) }
        targets.filter { it.role.value == "creature_nest" }.forEach { graph.creatureNest.destroyNest(resumed, it.id, player) }
        graph.module.tick(17_000L)
        resumed.state.phase shouldBe MinePhase.COOLDOWN
    }

    test("a cold procedural reserve keeps its scheduled slot while another allowed incident is ready") {
        val world = paper.server.addSimpleWorld("world")
        val original = miningOnlySettings()
        val settings = original.copy(orders = original.orders.map {
            it.copy(incidentTypes = listOf(MineIncidentType.CAVE_IN, MineIncidentType.CREATURE_NEST))
        })
        val graph = graph(paper, settings)
        val runtime = graph.registry.byId("old_shafts")!!
        prepareMineAndNests(graph, runtime, world)
        runtime.state = runtime.state.copy(phase = MinePhase.EXTRACTION, orderId = settings.orders.first().id,
            mined = settings.orders.first().totalMiningRequired, incidentSchedule = listOf(MineIncidentType.CAVE_IN))
        for (now in listOf(1_000L, 6_000L)) {
            graph.incidentScheduler.tick(runtime, now, 1) shouldBe false
            runtime.state.incidentSchedule shouldBe listOf(MineIncidentType.CAVE_IN)
            runtime.state.incident shouldBe null
        }
    }

    test("scheduled incident starts inside the mine without creating or entering a room") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("IncidentMiner")
        player.inventory.setItemInMainHand(ItemStack(Material.IRON_PICKAXE))
        player.teleport(Location(world, 5.5, 64.0, 5.5))
        val effects = RecordingIncidentEntities()
        val settings = miningOnlySettings()
        val graph = graph(paper, settings, effects)
        val runtime = graph.registry.byId("old_shafts")!!
        val mineable = prepareMineAndNests(graph, runtime, world)

        graph.module.tick(1_000L)
        runtime.state.phase shouldBe MinePhase.MINING
        graph.breakManagedOre(mineable.first(), player).isCancelled shouldBe false
        runtime.state.mined shouldBe 1

        graph.module.tick(2_000L)

        runtime.state.phase shouldBe MinePhase.INCIDENT
        runtime.state.mined shouldBe 1
        runtime.state.incident?.type shouldBe MineIncidentType.CREATURE_NEST
        runtime.state.incident?.scenarioPlacement shouldBe null
        runtime.state.resumePhase shouldBe MinePhase.MINING
        effects.count(MineIncidentEntityKind.CREATURE) shouldBe 3
        effects.count(MineIncidentEntityKind.CREATURE_NEST_DISPLAY) shouldBe 3
        val targets = runtime.state.objective!!.targets
        targets.filter { it.role.value == "creature" }.forEach { target ->
            graph.creatureNest.defeat(runtime, target.id, player) shouldBe true
        }
        targets.filter { it.role.value == "creature_nest" }.forEach { target ->
            graph.creatureNest.destroyNest(runtime, target.id, player) shouldBe true
        }
        runtime.state.phase shouldBe MinePhase.MINING
        runtime.state.incident shouldBe null
        runtime.state.objective shouldBe null
        graph.breakManagedOre(mineable[1], player).isCancelled shouldBe false
        runtime.state.phase shouldBe MinePhase.EXTRACTION
        graph.module.tick(3_000L)
        runtime.state.phase shouldBe MinePhase.COOLDOWN
        graph.module.tick(3_001L)
        runtime.state.sequence shouldBe 1L
    }
})

private fun graph(
    paper: MockBukkitTestRuntime,
    settings: ru.ruscrafting.farms.config.MineZoneSettings,
    effects: MineIncidentEntityEffects = RecordingIncidentEntities(),
    port: WorksiteRuntimePort = immediateMinePort(),
) = testMineComponentGraph(
    paper.createSimplePlugin("MineBasicCycleTest"), CuboidRegionGateway(),
    port.also {
        every { it.guarded(any(), any()) } answers { secondArg<() -> Unit>().invoke() }
    },
    clock = { 1_000L }, journal = ImmediateMineJournal(), incidentEntityEffects = effects,
).also { it.module.rebuild(listOf(settings), emptyMap(), 5_000L) }

private fun miningOnlySettings() = mineV2Settings().let { original ->
    original.copy(miningOnly = true, guidanceRadius = 24.0, incidentCountMin = 1, incidentCountMax = 1,
        orders = original.orders.map { it.copy(incidentTypes = listOf(MineIncidentType.CREATURE_NEST), miningMaterials = setOf("STONE")) })
}

private fun prepareMineAndNests(
    graph: MineComponentGraph,
    runtime: MineRuntime,
    world: org.bukkit.World,
): List<org.bukkit.block.Block> {
    val mineable = (1..4).map { x -> world.getBlockAt(x, 64, 2).also { it.type = Material.STONE } }
    val nests = (1..14).flatMap { x -> (4..14).map { z -> world.getBlockAt(x, 64, z).also { it.type = Material.STONE } } }
    graph.index.replaceZone(
        MineIndexDefinition(runtime.settings.id, runtime.region, setOf(Material.STONE)),
        listOf(world.getChunkAt(0, 0)),
        mineable.map { MineIndexedTarget(it.position(), setOf(MineAnchorRole.MINEABLE)) } +
            nests.map { MineIndexedTarget(it.position(), setOf(MineAnchorRole.NEST)) },
    )
    graph.prewarmIncidentCandidates(runtime)
    return mineable
}

private fun indexMineables(graph: MineComponentGraph, runtime: MineRuntime, world: org.bukkit.World) {
    val blocks = (1..4).map { x -> world.getBlockAt(x, 64, 2).also { it.type = Material.STONE } }
    graph.index.replaceZone(
        MineIndexDefinition(runtime.settings.id, runtime.region, setOf(Material.STONE)),
        listOf(world.getChunkAt(0, 0)),
        blocks.map { MineIndexedTarget(it.position(), setOf(MineAnchorRole.MINEABLE)) },
    )
}

private class RecordingIncidentEntities : MineIncidentEntityEffects {
    private val identities = linkedMapOf<UUID, MineIncidentEntityIdentity>()
    private val entities = linkedMapOf<UUID, Entity>()

    override fun spawn(runtime: MineRuntime, kind: MineIncidentEntityKind, targetId: String, position: WorksitePosition): UUID {
        val world = runtime.region.world
        val entity = world.spawnEntity(Location(world, position.x + 0.5, position.y + 1.0, position.z + 0.5), EntityType.ARMOR_STAND)
        identities[entity.uniqueId] = MineIncidentEntityIdentity(kind, runtime.settings.id, runtime.state.sequence, targetId)
        entities[entity.uniqueId] = entity
        return entity.uniqueId
    }

    override fun identity(entity: Entity): MineIncidentEntityIdentity? = identities[entity.uniqueId]
    override fun entity(id: UUID): Entity? = entities[id]?.takeIf { it.isValid }
    override fun remove(id: UUID) { entities.remove(id)?.remove(); identities.remove(id) }

    override fun reconcileChunk(
        runtime: MineRuntime,
        chunk: Chunk,
        kind: MineIncidentEntityKind,
        expected: Map<String, WorksitePosition>,
        loadedEntities: List<Entity>?,
    ): Map<String, UUID> {
        val canonical = linkedMapOf<String, UUID>()
        expected.forEach { (targetId, position) -> canonical[targetId] = spawn(runtime, kind, targetId, position) }
        return canonical
    }

    override fun cleanup(runtime: MineRuntime, kind: MineIncidentEntityKind) {
        identities.filterValues { it.zoneId == runtime.settings.id && it.kind == kind }.keys.toList().forEach(::remove)
    }

    fun count(kind: MineIncidentEntityKind): Int = identities.values.count { it.kind == kind }
}

private fun org.bukkit.block.Block.position() = WorksitePosition(world.name, x, y, z)
