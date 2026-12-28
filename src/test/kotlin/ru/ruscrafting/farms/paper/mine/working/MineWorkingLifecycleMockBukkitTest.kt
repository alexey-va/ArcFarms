package ru.ruscrafting.farms.paper.mine.working

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.plugin.Plugin
import org.mockbukkit.mockbukkit.world.WorldMock
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.MineShiftFloor
import ru.ruscrafting.farms.domain.EngineResult
import ru.ruscrafting.farms.domain.MineIncidentState
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MineLocations
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.MineShiftState
import ru.ruscrafting.farms.domain.MineWorkingPlacement
import ru.ruscrafting.farms.domain.MineWorkingStage
import ru.ruscrafting.farms.domain.MineWorkingState
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.CuboidRegionGateway
import ru.ruscrafting.farms.paper.RuntimeTaskSupervisor
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.MineRuntimeFactory
import ru.ruscrafting.farms.paper.mine.MineRuntimeRegistry
import ru.ruscrafting.farms.paper.mine.incident.MineIncidentCoordinator
import ru.ruscrafting.farms.paper.mine.point.MinePointDefaults
import ru.ruscrafting.farms.paper.mine.point.MinePointService
import ru.ruscrafting.farms.paper.mine.mineV2Settings
import ru.ruscrafting.farms.paper.mine.immediateMinePort
import ru.ruscrafting.farms.paper.mine.testMineComponentGraph
import ru.ruscrafting.farms.paper.mine.ImmediateMineJournal
import ru.ruscrafting.farms.paper.fixtures.MockBukkitFarmBlockDataDecoder
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAsyncBlockScanner
import ru.ruscrafting.farms.paper.worksite.WorksiteExpeditionTravel
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import ru.ruscrafting.farms.paper.worksite.scene.WorksitePreparedScene
import ru.ruscrafting.farms.paper.worksite.scene.WorksitePreparedSceneBlockDataDecoder
import ru.ruscrafting.farms.paper.worksite.scene.WorksitePreparedSceneChunkRetention
import ru.ruscrafting.farms.paper.worksite.scene.WorksitePreparedSceneOwner
import ru.ruscrafting.farms.paper.farm.care.mole.FarmMoleBurrowWorksiteSceneCodec
import java.util.UUID
import java.util.concurrent.CompletableFuture

class MineWorkingLifecycleMockBukkitTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime

    beforeEach { paper = MockBukkitTestRuntime.open() }
    afterEach { paper.close() }

    test("migration and reconfigure preserve working stage/progress while dropping transient cargo leases") {
        val world = paper.server.addSimpleWorld("world")
        world.getChunkAt(0, 0).load()
        val plugin = paper.createSimplePlugin("MineWorkingLifecycleMigrationTest")
        val base = mineV2Settings()
        val settings = base.copy(orders = base.orders.map { order ->
            order.copy(incidentTypes = listOf(
                MineIncidentType.TUNNEL_DRIVE,
                MineIncidentType.RAIL_EXTENSION,
                MineIncidentType.ORE_WORKSHOP,
            ))
        })
        val placement = legacyWorkingPlacement(
            WorksitePosition(world.name, 2, 64, 2), direction = 0, floorId = "floor-a",
        )
        val working = MineWorkingState(
            placement = placement,
            stage = MineWorkingStage.SUPPORT,
            completed = setOf(0, 2),
            batch = 1,
        )
        val leases = mapOf(
            "supports_123" to UUID.fromString("00000000-0000-0000-0000-000000000123"),
            // This models cargo held by a player who is offline during restart.
            "ore_1" to UUID.fromString("00000000-0000-0000-0000-000000000456"),
        )
        val persisted = MineShiftState(
            engineVersion = 2,
            phase = MinePhase.INCIDENT,
            sequence = 41,
            orderId = "ore_run",
            incidentSchedule = listOf(MineIncidentType.TUNNEL_DRIVE),
            incident = MineIncidentState(
                type = MineIncidentType.TUNNEL_DRIVE,
                required = 9,
                progress = 3,
                objectiveNonce = 17,
                startedAt = 1_000,
                serviceLeases = leases,
                working = working,
            ),
        )
        val graph = testMineComponentGraph(
            plugin = plugin,
            regions = CuboidRegionGateway(),
            port = immediateMinePort(),
            clock = { 2_000L },
            journal = ImmediateMineJournal(),
        )
        val persistedIncident = requireNotNull(persisted.incident)

        graph.module.rebuild(listOf(settings), mapOf(settings.id to persisted), 5_000L)
        val rebuilt = graph.registry.byId(settings.id)!!
        rebuilt.state.phase shouldBe MinePhase.INCIDENT
        rebuilt.state.sequence shouldBe persisted.sequence
        val rebuiltIncident = requireNotNull(rebuilt.state.incident)
        rebuiltIncident.progress shouldBe persistedIncident.progress
        rebuiltIncident.working shouldBe working
        rebuiltIncident.serviceLeases shouldBe emptyMap()

        graph.module.reconfigure(listOf(settings), graph.module.states(), 5_000L)
        val reconfigured = graph.registry.byId(settings.id)!!
        reconfigured.state.sequence shouldBe persisted.sequence
        val reconfiguredIncident = requireNotNull(reconfigured.state.incident)
        reconfiguredIncident.progress shouldBe 3
        reconfiguredIncident.working shouldBe working
        reconfiguredIncident.serviceLeases shouldBe emptyMap()

        // The migration guard is deliberately scoped to a working incident.
        val ordinary = MineRuntimeFactory.migrate(
            settings,
            persisted.copy(incident = persistedIncident.copy(working = null)),
        )
        ordinary.incident!!.serviceLeases shouldBe leases
    }

    test("beforeReload releases a pending working save and ignores its stale callback") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("ReloadMiner")
        val runtime = lifecycleRuntime(world)
        val registry = MineRuntimeRegistry().also { it.replace(listOf(runtime)) }
        val pending = CompletableFuture<Unit>()
        val token = mockk<RuntimeTaskSupervisor.Token>()
        val placement = mockk<MineWorkingPlacementService>(relaxed = true)
        val scene = mockk<MineWorkingWorld>(relaxed = true)
        val incidents = mockk<MineIncidentCoordinator>(relaxed = true)
        val equipment = mockk<MineWorkingEquipment>(relaxed = true)
        val presentation = mockk<MineWorkingPresentation>(relaxed = true)
        val travel = mockk<WorksiteExpeditionTravel>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        val state = mockk<WorksiteStatePort>(relaxed = true)
        val tasks = mockk<WorksiteTaskPort>(relaxed = true)
        every { incidents.work(any(), any(), any(), any()) } returns EngineResult(runtime.state, true)
        every { state.persistAsync() } returns pending
        every { tasks.lifecycleToken() } returns token
        every { tasks.runSync(token, any()) } answers {
            secondArg<() -> Unit>().invoke()
            true
        }
        val controller = MineWorkingController(
            registry, placement, scene, incidents, equipment, presentation, travel, access, state, tasks, { 2_000L }, drive = mockk(relaxed = true),
        )

        val advance = MineWorkingController::class.java.getDeclaredMethod(
            "advance", MineRuntime::class.java, Player::class.java,
            Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!,
        ).also { it.isAccessible = true }
        advance.invoke(controller, runtime, player, 0, 2, false)
        controller.transitioning(runtime) shouldBe true
        controller.blocksOreSupply(runtime) shouldBe true

        controller.beforeReload()
        controller.transitioning(runtime) shouldBe false
        runtime.state = runtime.state.copy(sequence = runtime.state.sequence + 1)
        pending.complete(Unit)
        controller.blocksOreSupply(runtime) shouldBe false

        // The callback belongs to the discarded lifecycle and must not project old progress.
        verify(exactly = 0) { scene.project(runtime) }
        verify(exactly = 1) { placement.clear() }
    }

    test("module beforeReload routes to the working owner and releases its transition blocker") {
        val world = paper.server.addSimpleWorld("world")
        world.getChunkAt(0, 0).load()
        val graph = testMineComponentGraph(
            plugin = paper.createSimplePlugin("MineWorkingModuleReloadTest"),
            regions = CuboidRegionGateway(),
            port = immediateMinePort(),
            clock = { 2_000L },
            journal = ImmediateMineJournal(),
        )
        graph.module.rebuild(listOf(mineV2Settings()), emptyMap(), 5_000L)
        val runtime = graph.registry.byId("old_shafts")!!
        val pendingField = MineWorkingController::class.java.getDeclaredField("pendingSaves")
            .also { it.isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val pending = pendingField.get(graph.workings) as MutableSet<String>
        pending += runtime.settings.id
        graph.workings.transitioning(runtime) shouldBe true

        graph.module.beforeReload("test_reload")

        graph.workings.transitioning(runtime) shouldBe false
    }

    test("recovery keeps compatible v9 to v11 scenes and retires a wrong-floor rail drive without losing credit") {
        val world = paper.server.addSimpleWorld("world")
        val type = MineIncidentType.RAIL_EXTENSION
        val placement = MineWorkingPlacement(WorksitePosition(world.name, 2, 60, 2), 0, "middle")
        val settings = mineV2Settings().let { base ->
            base.copy(miningOnly = true, orders = base.orders.map {
                it.copy(shiftFloor = MineShiftFloor("middle", 58, 71),
                    incidentTypes = listOf(type, MineIncidentType.TRACK_DAMAGE, MineIncidentType.GAS_LEAK))
            })
        }
        val contributors = mapOf(UUID.randomUUID() to 5)
        val saved = MineShiftState(
            engineVersion = 2, phase = MinePhase.INCIDENT, sequence = 18, mined = 2, cart = 2,
            orderId = "ore_run", contributors = contributors, incidentSchedule = listOf(type),
            resumePhase = MinePhase.MINING,
            incident = MineIncidentState(type, required = 9, progress = 1, objectiveNonce = 1,
                working = MineWorkingState(placement, MineWorkingStage.EXCAVATE)),
        )
        val graph = testMineComponentGraph(paper.createSimplePlugin("MineFloorRecoveryTest"), CuboidRegionGateway(),
            immediateMinePort(), clock = { 2_000L }, journal = ImmediateMineJournal())
        graph.module.rebuild(listOf(settings), mapOf(settings.id to saved), 5_000L)
        val runtime = requireNotNull(graph.registry.byId(settings.id))
        fun place(p: MineWorkingPlacement) {
            val active = requireNotNull(runtime.state.incident)
            runtime.state = runtime.state.copy(incident = active.copy(working = requireNotNull(active.working).copy(placement = p)))
        }
        for (version in 9..11) {
            place(placement.copy(geometryVersion = version))
            graph.workings.incompatible(runtime) shouldBe false
        }
        place(placement.copy(floorId = "top"))
        graph.workings.incompatible(runtime) shouldBe true
        place(placement.copy(entrance = placement.entrance.copy(y = 64)))
        graph.workings.incompatible(runtime) shouldBe true
        place(placement.copy(entrance = placement.entrance.copy(y = 72)))
        graph.workings.incompatible(runtime) shouldBe true
        val owner = mockk<WorksitePreparedSceneOwner>()
        MineWorkingWorld(graph.registry, owner, MockBukkitFarmBlockDataDecoder).scene(runtime) shouldBe null
        graph.incidentSet.reconcileRecovery()
        runtime.state.incident shouldBe null
        runtime.state.phase shouldBe MinePhase.EXTRACTION
        runtime.state.sequence shouldBe 18L
        runtime.state.incidentCursor shouldBe 0
        runtime.state.mined shouldBe 2
        runtime.state.contributors shouldBe contributors
    }

    test("a cold floor is retried, a crossing ceiling is rejected and neither verdict survives a new slot") {
        val world = paper.server.addSimpleWorld("rc_atelier_compact_mine")
        val runtime = lifecycleRuntime(world)
        val type = MineIncidentType.RAIL_EXTENSION
        runtime.region = CuboidActivityRegion(world, runtime.settings.id, CuboidBounds(0, 64, 0, 87, 139, 87))
        runtime.state = runtime.state.copy(phase = MinePhase.MINING, incident = null)
        fun configure(floor: MineShiftFloor) {
            runtime.settings = runtime.settings.copy(
                miningOnly = true, incidentCountMin = 1, incidentCountMax = 1,
                orders = runtime.settings.orders.map { it.copy(shiftFloor = floor, incidentTypes = listOf(type)) },
            )
        }
        val points = mockk<MinePointService>()
        val authored = requireNotNull(MinePointDefaults().zone(runtime.settings.id, world.name)).workings
        every { points.snapshot() } returns MineLocations()
        every { points.workingPlacements(runtime) } returns authored
        val port = immediateMinePort()
        val service = MineWorkingPlacementService(mockk(), WorksiteAsyncBlockScanner(port), null, port, points, port)
        configure(MineShiftFloor("middle", 96, 109))
        service.search(runtime, type, 1000L) { error("Unloaded room") } shouldBe true
        service.diagnostics(runtime, type).considered shouldBe 1
        service.diagnostics(runtime, type).rejected shouldBe mapOf("unknown_shell" to 1)
        service.rejected(runtime, type) shouldBe false
        service.search(runtime, type, 1001L) { error("Unexpected retry") } shouldBe false

        configure(MineShiftFloor("middle", 96, 99))
        service.search(runtime, type, 1002L) { error("Ceiling outside floor") } shouldBe true
        service.diagnostics(runtime, type).rejected shouldBe mapOf("entrance_outside_region" to 1)
        service.rejected(runtime, type) shouldBe true
        runtime.state = runtime.state.copy(incidentCursor = runtime.state.incidentCursor + 1)
        service.rejected(runtime, type) shouldBe false
        every { points.workingPlacements(runtime) } returns authored.filterKeys { it == "working_1" }
        service.search(runtime, type, 1003L) { error("Wrong floor") } shouldBe false
        service.diagnostics(runtime, type).rejected shouldBe mapOf("working_points_missing" to 1)
        service.rejected(runtime, type) shouldBe true
        every { points.snapshot() } returns MineLocations()
        every { points.workingPlacements(runtime) } returns authored
        service.rejected(runtime, type) shouldBe false
        service.search(runtime, type, 1004L) { error("Ceiling outside floor") } shouldBe true
    }

    test("a reserve belongs only to its order, slot and sequence even if the same working is requested again") {
        val world = paper.server.addSimpleWorld("world")
        for (x in -1..1) for (z in -1..2) world.getChunkAt(x, z).load()
        val runtime = lifecycleRuntime(world)
        val type = MineIncidentType.TUNNEL_DRIVE
        val placement = requireNotNull(runtime.state.incident?.working).placement
        runtime.state = runtime.state.copy(phase = MinePhase.MINING, incident = null,
            incidentSchedule = listOf(type, type))
        populateGeology(world, MineWorkingLayout.plan(type, placement), placement)
        val registry = MineRuntimeRegistry().also { it.replace(listOf(runtime)) }
        val owner = mockk<WorksitePreparedSceneOwner>(relaxed = true)
        val workings = MineWorkingWorld(registry, owner, MockBukkitFarmBlockDataDecoder, tasks = immediateMinePort())
        workings.prewarm(runtime, type, placement)
        runtime.state = runtime.state.copy(mined = 1)
        workings.reserved(runtime, type) shouldBe placement
        runtime.state = runtime.state.copy(incidentCursor = 1)
        workings.reserved(runtime, type) shouldBe null
        workings.prewarm(runtime, type, placement)
        runtime.state = runtime.state.copy(orderId = "other_order")
        workings.reserved(runtime, type) shouldBe null
        workings.prewarm(runtime, type, placement)
        runtime.state = runtime.state.copy(sequence = runtime.state.sequence + 1)
        workings.prepareAsync(runtime, type, placement, 1).join() shouldBe false
        verify(exactly = 0) { owner.prepareAllAsync(any()) }
    }

    test("reload releases a pending working start and its late receipt cannot remove the replacement scene") {
        val world = paper.server.addSimpleWorld("world")
        for (chunkX in -1..1) for (chunkZ in -1..2) world.getChunkAt(chunkX, chunkZ).load()
        val runtime = lifecycleRuntime(world)
        val type = MineIncidentType.TUNNEL_DRIVE
        val placement = requireNotNull(runtime.state.incident?.working).placement
        runtime.state = runtime.state.copy(phase = MinePhase.MINING, incident = null)
        populateGeology(world, MineWorkingLayout.plan(type, placement), placement)
        val registry = MineRuntimeRegistry().also { it.replace(listOf(runtime)) }
        // Keep running callbacks inline to exercise the request identity even when an old receipt reaches Paper.
        val port = immediateMinePort()
        val placements = mockk<MineWorkingPlacementService>(relaxed = true)
        every { placements.search(runtime, type, any(), any()) } answers {
            arg<(MineWorkingPlacement) -> Unit>(3).invoke(placement)
            true
        }
        val prepared = mockk<WorksitePreparedSceneOwner>(relaxed = true)
        val oldReceipt = CompletableFuture<Boolean>()
        val newReceipt = CompletableFuture<Boolean>()
        every { prepared.prepareAllAsync(any()) } returnsMany listOf(oldReceipt, newReceipt)
        val workings = MineWorkingWorld(registry, prepared, MockBukkitFarmBlockDataDecoder, tasks = port)
        val incidents = mockk<MineIncidentCoordinator>()
        every { incidents.start(runtime, type, any(), any(), any(), any()) } returns true
        val controller = MineWorkingController(
            registry, placements, workings, incidents, mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), port, port, port, { 2_000L }, drive = mockk(relaxed = true),
        )

        repeat(3) { controller.prewarm(runtime, 1_000L) }
        val oldStart = controller.startAsync(runtime, type, 1_000L)
        oldStart.isDone shouldBe false
        (controller.startAsync(runtime, type, 1_001L) === oldStart) shouldBe true
        controller.startAsync(runtime, MineIncidentType.RAIL_EXTENSION, 1_002L).join() shouldBe false
        controller.transitioning(runtime) shouldBe true

        controller.beforeReload()
        controller.reconcileLoaded()
        controller.process()
        oldStart.isCancelled shouldBe true
        controller.transitioning(runtime) shouldBe false
        repeat(3) { controller.prewarm(runtime, 2_000L) }
        val newStart = controller.startAsync(runtime, type, 2_000L)
        newStart.isDone shouldBe false
        val replacement = requireNotNull(workings.retainedScene(runtime.settings.id, runtime.state.sequence))

        oldReceipt.completeExceptionally(IllegalStateException("Old preparation stopped"))
        (workings.retainedScene(runtime.settings.id, runtime.state.sequence) === replacement) shouldBe true
        controller.transitioning(runtime) shouldBe true
        verify(exactly = 0) { prepared.beginRestore(any(), any(), any(), any()) }

        newReceipt.complete(true)
        newStart.join() shouldBe true
        controller.transitioning(runtime) shouldBe false
        verify(exactly = 1) { incidents.start(runtime, type, any(), 2_000L, any(), any()) }
    }

    test("a former chamber outside the zone returns a rejoining visitor only when the rock has been restored") {
        val world = paper.server.addSimpleWorld("rc_atelier_compact_mine")
        val player = paper.server.addPlayer("ReturningMiner")
        val runtime = lifecycleRuntime(world)
        val registry = MineRuntimeRegistry().also { it.replace(listOf(runtime)) }
        val points = mockk<MinePointService>()
        every { points.workingPlacements(runtime) } returns
            requireNotNull(MinePointDefaults().zone("old_shafts", world.name)).workings
        val placement = MineWorkingPlacementService(mockk(), mockk(), null, mockk(), points)
        val travel = mockk<WorksiteExpeditionTravel>(relaxed = true)
        val tasks = mockk<WorksiteTaskPort>()
        val delayed = mutableListOf<() -> Unit>()
        every { tasks.runLater(5L, any()) } answers { delayed.add(secondArg()) }
        val controller = MineWorkingController(registry, placement, mockk(), mockk(), mockk(), mockk(),
            travel, mockk(relaxed = true), mockk(), tasks, { 0L }, mockk())
        val chamber = Location(world, 117.5, 97.0, 27.5)
        val exit = Location(world, 71.5, 97.0, 27.5, -90f, 0f)
        world.getChunkAt(7, 1).load()
        world.getChunkAt(4, 1).load()
        exit.block.getRelative(0, -1, 0).type = Material.STONE
        player.teleport(chamber)
        controller.recover(player)
        verify(exactly = 0) { travel.evacuatePlayer(any(), any()) }
        chamber.block.type = Material.STONE
        chamber.block.getRelative(0, 1, 0).type = Material.STONE
        var denied = true
        every { travel.evacuatePlayer(player, exit) } answers {
            if (denied) { denied = false; false } else player.teleport(secondArg<Location>())
        }
        controller.recover(player)
        player.location shouldBe chamber
        delayed.removeAt(0)()
        player.location shouldBe exit
        placement.blockedEntrance(runtime, exit) shouldBe null
        player.teleport(chamber)
        exit.block.type = Material.STONE
        controller.recover(player)
        player.location shouldBe chamber
        exit.block.type = Material.AIR
        val elsewhere = exit.clone().add(-2.0, 0.0, 0.0)
        player.teleport(elsewhere)
        delayed.removeAt(0)()
        player.location shouldBe elsewhere
        verify(exactly = 2) { travel.evacuatePlayer(player, exit) }
        delayed.shouldBeEmpty()
    }

    test("walking through a ready working entrance is not cancelled and records the destination") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("WalkingMiner")
        val from = Location(world, 4.5, 65.0, 4.5)
        val to = Location(world, 5.5, 65.0, 5.5)
        player.teleport(from)
        val runtime = lifecycleRuntime(world)
        val registry = MineRuntimeRegistry().also { it.replace(listOf(runtime)) }
        val placement = mockk<MineWorkingPlacementService>(relaxed = true)
        val sceneWorld = mockk<MineWorkingWorld>(relaxed = true)
        val scene = mockk<MineWorkingScene>(relaxed = true)
        val incidents = mockk<MineIncidentCoordinator>(relaxed = true)
        val equipment = mockk<MineWorkingEquipment>(relaxed = true)
        val presentation = mockk<MineWorkingPresentation>(relaxed = true)
        val travel = mockk<WorksiteExpeditionTravel>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        val state = mockk<WorksiteStatePort>(relaxed = true)
        val tasks = mockk<WorksiteTaskPort>(relaxed = true)
        every { sceneWorld.scene(runtime) } returns scene
        every { sceneWorld.isReady(runtime) } returns true
        every { scene.inside(to) } returns true
        every { scene.surface() } returns from
        every { travel.isAuthorized(player, to) } returns false
        every { travel.record(player) } returns null
        every { travel.retains(player) } returns false
        every { access.isAdminEditing(player) } returns false
        every { access.hasAccess(player, runtime.settings.permission) } returns true
        val request = slot<WorksiteExpeditionTravel.EntryRequest>()
        every { travel.enterOnFoot(capture(request), any()) } answers { }
        val controller = MineWorkingController(
            registry, placement, sceneWorld, incidents, equipment, presentation, travel, access, state, tasks, { 2_000L }, drive = mockk(relaxed = true),
        )

        val event = PlayerMoveEvent(player, from, to)
        controller.guardMovement(event) shouldBe false
        event.isCancelled shouldBe false
        request.captured.destination.blockX shouldBe to.blockX
        request.captured.destination.blockY shouldBe to.blockY
        request.captured.destination.blockZ shouldBe to.blockZ
        verify(exactly = 1) { travel.enterOnFoot(any(), any()) }

        val deep = from.clone().add(7.0, 0.0, 0.0)
        val back = deep.clone().add(-1.0, 0.0, 0.0)
        every { scene.inside(deep) } returns true
        every { scene.inside(back) } returns true
        player.teleport(deep)
        every { travel.busy(player) } returns true
        controller.guardMovement(PlayerMoveEvent(player, deep, back)) shouldBe false
        verify(exactly = 1) { travel.enterOnFoot(any(), any()) }
        // A failed save must also allow walking back and retrying the receipt.
        every { travel.busy(player) } returns false
        controller.guardMovement(PlayerMoveEvent(player, deep, back)) shouldBe false
        verify(exactly = 2) { travel.enterOnFoot(any(), any()) }
    }

    for (driveType in listOf(MineIncidentType.TUNNEL_DRIVE,MineIncidentType.RAIL_EXTENSION)) {
    test("$driveType boards without an entrance lease and reclaims equipment on departure") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("WalkingMiner")
        val from = Location(world, 4.5, 65.0, 4.5)
        val to = Location(world, 5.5, 65.0, 5.5)
        player.teleport(from)
        val runtime = lifecycleRuntime(world).also { runtime ->
            val incident=runtime.state.incident!!
            val working=incident.working!!
            runtime.state=runtime.state.copy(incident=incident.copy(type=driveType,
                working=working.copy(placement=working.placement.copy(geometryVersion=9))))
        }
        val registry = MineRuntimeRegistry().also { it.replace(listOf(runtime)) }
        val placement = mockk<MineWorkingPlacementService>(relaxed = true)
        val sceneWorld = mockk<MineWorkingWorld>(relaxed = true)
        val scene = mockk<MineWorkingScene>(relaxed = true)
        val incidents = mockk<MineIncidentCoordinator>(relaxed = true)
        val equipment = mockk<MineWorkingEquipment>(relaxed = true)
        val presentation = mockk<MineWorkingPresentation>(relaxed = true)
        val travel = mockk<WorksiteExpeditionTravel>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        val state = mockk<WorksiteStatePort>(relaxed = true)
        val tasks = mockk<WorksiteTaskPort>(relaxed = true)
        every { sceneWorld.scene(runtime) } returns scene
        every { sceneWorld.isReady(runtime) } returns true
        every { scene.inside(to) } returns true
        every { scene.surface() } returns from
        every { travel.isAuthorized(player, to) } returns false
        every { travel.record(player) } returns null
        every { travel.retains(player) } returns false
        every { access.isAdminEditing(player) } returns false
        every { access.hasAccess(player, runtime.settings.permission) } returns true
        val drive=mockk<MineDriveController>(relaxed=true)
        val railService=mockk<MineRailDriveService>(relaxed=true)
        val entity=world.spawn(from, org.bukkit.entity.Interaction::class.java)
        every { drive.zone(entity) } returns runtime.settings.id
        val controller = MineWorkingController(
            registry, placement, sceneWorld, incidents, equipment, presentation, travel, access, state, tasks, { 2_000L }, drive = drive, railService=railService,
        )

        val zone = runtime.settings.id
        val board = if (driveType == MineIncidentType.RAIL_EXTENSION) "rail-board" else "drive-board"
        every { drive.location(zone) } answers { to.clone() }
        every { drive.driver(zone) } returns null
        every { presentation.targets(runtime, scene) } returns listOf(
            MineWorkingTarget("drive-goal", WorksitePosition(world.name, 5, 65, 36), "drive_goal"))
        controller.guidanceHint(runtime, player, 2_000L)
        verify(exactly = 1) { presentation.text(board, player, any()) }
        val seat = controller.guidanceTargets(runtime, player).single()
        seat.id shouldBe "working_$board"
        seat.position shouldBe to.clone().add(0.0, .7, 0.0)
        every { drive.driver(zone) } returns paper.server.addPlayer("OtherMiner")
        controller.guidanceTargets(runtime, player).shouldBeEmpty()
        controller.guidanceHint(runtime, player, 2_000L)
        verify(exactly = 1) { presentation.text("drive-occupied", player, any()) }
        every { drive.driver(zone) } returns player
        controller.guidanceTargets(runtime, player).single().id shouldBe "working_drive-goal"
        every { drive.driver(zone) } returns null

        val event = PlayerMoveEvent(player, from, to)
        controller.guardMovement(event) shouldBe false
        event.isCancelled shouldBe false
        val click=org.bukkit.event.player.PlayerInteractEntityEvent(player,entity,org.bukkit.inventory.EquipmentSlot.HAND)
        controller.onInteractEntity(click) shouldBe true
        verify(exactly=1) { drive.mount(runtime,player) }
        verify(exactly=0) { travel.enterOnFoot(any(),any()) }
        every { access.isAdminEditing(player) } returns true
        controller.onInteractEntity(click)
        verify(exactly=1) { drive.mount(runtime,player) }
        val outside=Location(world,100.0,65.0,100.0)
        controller.guardMovement(PlayerMoveEvent(player,to,outside)) shouldBe false
        verify(exactly=1) { equipment.clear(runtime,player.uniqueId) }
        verify(exactly=1) { railService.release(player) }
        verify(exactly=1) { drive.release(player) }
    }
    }

    test("discovery return head uses the configured lift landing without requiring an entrance lease") {
        val world=paper.server.addSimpleWorld("world")
        val player=paper.server.addPlayer("ReturningMiner")
        val at=Location(world,4.5,65.0,4.5)
        player.teleport(at)
        val runtime=lifecycleRuntime(world)
        val registry=MineRuntimeRegistry().also { it.replace(listOf(runtime)) }
        val sceneWorld=mockk<MineWorkingWorld>(relaxed=true)
        val scene=mockk<MineWorkingScene>(relaxed=true)
        val presentation=mockk<MineWorkingPresentation>(relaxed=true)
        val travel=mockk<WorksiteExpeditionTravel>(relaxed=true)
        val access=mockk<WorksiteAccessPort>(relaxed=true)
        val drive=mockk<MineDriveController>(relaxed=true)
        val entity=world.spawn(at,org.bukkit.entity.Interaction::class.java)
        val target=MineWorkingTarget("return-lift",WorksitePosition(world.name,4,65,4),"return-lift")
        val lift=Location(world,28.5,111.0,43.5)
        every { scene.plan.placement.floorId } returns "top"
        every { drive.zone(entity) } returns null
        every { presentation.target(entity) } returns (runtime.settings.id to target)
        every { sceneWorld.scene(runtime) } returns scene
        every { scene.inside(any()) } returns true
        every { access.hasAccess(player,runtime.settings.permission) } returns true
        every { access.isAdminEditing(player) } returns false
        every { travel.evacuatePlayer(player,lift) } returns true
        val controller=MineWorkingController(registry,mockk(relaxed=true),sceneWorld,mockk(relaxed=true),mockk(relaxed=true),
            presentation,travel,access,mockk(relaxed=true),mockk(relaxed=true),{2000L},drive,
            { owner, floor -> lift.takeIf { owner === runtime && floor == "top" } })
        val click=org.bukkit.event.player.PlayerInteractEntityEvent(player,entity,org.bukkit.inventory.EquipmentSlot.HAND)
        // A preceding marker owner may cancel the native entity event before the
        // worksite router reaches this owner. Return handling must still be
        // idempotent and consume the exact return hitbox in that case.
        click.isCancelled = true
        controller.onInteractEntity(click) shouldBe true
        verify(exactly=1) { travel.evacuatePlayer(player,lift) }
        verify(exactly=1) { travel.reconcile(player,inside=false) }
        // The order can advance to another floor before the old return marker disappears.
        val previous = runtime.state.sequence
        every { sceneWorld.retainedScene(runtime.settings.id, previous) } returns scene
        MineWorkingController::class.java.getDeclaredMethod(
            "beginCompletionGrace", MineRuntime::class.java, Long::class.javaPrimitiveType!!,
        ).also { it.isAccessible = true }.invoke(controller, runtime, previous)
        runtime.state = runtime.state.copy(sequence = previous + 1, phase = MinePhase.MINING, incident = null)
        every { sceneWorld.scene(runtime) } returns null
        every { scene.returnHead() } returns target.position
        (controller.visit(runtime, player) as WorkingVisit.Exit).viaHead shouldBe true
        controller.onInteractEntity(click) shouldBe true
        verify(exactly=2) { travel.evacuatePlayer(player,lift) }
        player.teleport(at.clone().add(15.0,0.0,0.0))
        controller.onInteractEntity(click)
        verify(exactly=2) { travel.evacuatePlayer(player,lift) }
    }

    test("completed working remains walkable during grace and restores after everyone leaves") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("GraceMiner")
        player.teleport(Location(world, 100.5, 65.0, 100.5))
        val runtime = lifecycleRuntime(world).also { it.state = it.state.copy(phase = MinePhase.MINING, incident = null) }
        val registry = MineRuntimeRegistry().also { it.replace(listOf(runtime)) }
        val placement = mockk<MineWorkingPlacementService>(relaxed = true)
        val sceneWorld = mockk<MineWorkingWorld>(relaxed = true)
        val scene = mockk<MineWorkingScene>(relaxed = true)
        val blocks = mockk<WorksitePreparedScene>(relaxed = true)
        val plan = mockk<MineWorkingPlan>(relaxed = true)
        val incidents = mockk<MineIncidentCoordinator>(relaxed = true)
        val equipment = mockk<MineWorkingEquipment>(relaxed = true)
        val presentation = mockk<MineWorkingPresentation>(relaxed = true)
        val travel = mockk<WorksiteExpeditionTravel>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        val state = mockk<WorksiteStatePort>(relaxed = true)
        val tasks = mockk<WorksiteTaskPort>(relaxed = true)
        every { scene.blocks } returns blocks
        every { scene.plan } returns plan
        every { blocks.world } returns world
        every { blocks.sequence } returns runtime.state.sequence
        every { plan.footprint } returns emptySet()
        every { scene.surface() } returns Location(world, 0.5, 64.0, 0.5)
        every { sceneWorld.scene(runtime) } returns scene
        every { sceneWorld.retainedScene(runtime.settings.id, runtime.state.sequence) } returns scene
        every { sceneWorld.isReady(runtime) } returns true
        every { travel.isAuthorized(player, any<Location>()) } returns false
        every { travel.record(player) } returns null
        every { travel.evacuate(runtime.settings.id, any<Long>()) } returns true
        every { sceneWorld.occupied(scene) } returns false
        val controller = MineWorkingController(
            registry, placement, sceneWorld, incidents, equipment, presentation, travel, access, state, tasks, { 0L }, drive = mockk(relaxed = true),
        )
        MineWorkingController::class.java.getDeclaredMethod(
            "beginCompletionGrace", MineRuntime::class.java, Long::class.javaPrimitiveType!!,
        ).also { it.isAccessible = true }.invoke(controller, runtime, runtime.state.sequence)

        controller.transitioning(runtime) shouldBe true
        // A subsequent order may advance the runtime sequence while the old
        // prepared scene is still visible; it must not evict that scene early.
        runtime.state = runtime.state.copy(sequence = runtime.state.sequence + 1, phase = MinePhase.INCIDENT,
            incident = MineIncidentState(type = MineIncidentType.ORE_WORKSHOP, required = 1, objectiveNonce = 12))
        every { sceneWorld.scene(runtime) } returns null
        val from = Location(world, 5.5, 65.0, 5.5)
        val to = Location(world, 6.5, 65.0, 6.5)
        every { scene.inside(to) } returns true
        every { scene.inside(player.location) } returns true
        every { scene.returnHead() } returns null
        controller.visit(runtime, player) shouldBe WorkingVisit.Exit(scene.surface(), viaHead = false)
        every { scene.inside(player.location) } returns false
        controller.guardMovement(PlayerMoveEvent(player, from, to)) shouldBe false
        controller.tick(runtime, 59_999L)
        controller.transitioning(runtime) shouldBe true
        controller.tick(runtime, 60_000L)
        controller.transitioning(runtime) shouldBe false
        verify(exactly = 1) { sceneWorld.startRestore(scene) }
    }

    test("completion warns visitors and retries a refused evacuation even after the next shift starts") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("VisitorMiner")
        val runtime = lifecycleRuntime(world).also { it.state = it.state.copy(phase = MinePhase.MINING, incident = null) }
        val registry = MineRuntimeRegistry().also { it.replace(listOf(runtime)) }
        val placement = mockk<MineWorkingPlacementService>(relaxed = true)
        val sceneWorld = mockk<MineWorkingWorld>(relaxed = true)
        val scene = mockk<MineWorkingScene>(relaxed = true)
        val blocks = mockk<WorksitePreparedScene>(relaxed = true)
        val plan = mockk<MineWorkingPlan>(relaxed = true)
        val incidents = mockk<MineIncidentCoordinator>(relaxed = true)
        val equipment = mockk<MineWorkingEquipment>(relaxed = true)
        val presentation = mockk<MineWorkingPresentation>(relaxed = true)
        val travel = mockk<WorksiteExpeditionTravel>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        val state = mockk<WorksiteStatePort>(relaxed = true)
        val tasks = mockk<WorksiteTaskPort>(relaxed = true)
        val surface = Location(world, 0.5, 64.0, 0.5)
        every { scene.blocks } returns blocks
        every { scene.plan } returns plan
        every { blocks.world } returns world
        every { blocks.sequence } returns runtime.state.sequence
        every { plan.footprint } returns emptySet()
        every { scene.surface() } returns surface
        every { scene.inside(any()) } returns true
        every { sceneWorld.scene(runtime) } returns scene
        every { sceneWorld.retainedScene(runtime.settings.id, runtime.state.sequence) } returns scene
        every { travel.evacuate(runtime.settings.id, runtime.state.sequence) } returns true
        every { travel.evacuatePlayer(player, any()) } returns true
        every { sceneWorld.occupied(scene) } returns false
        player.teleport(surface)
        val controller = MineWorkingController(
            registry, placement, sceneWorld, incidents, equipment, presentation, travel, access, state, tasks, { 0L }, drive = mockk(relaxed = true),
        )
        MineWorkingController::class.java.getDeclaredMethod(
            "beginCompletionGrace", MineRuntime::class.java, Long::class.javaPrimitiveType!!,
        ).also { it.isAccessible = true }.invoke(controller, runtime, runtime.state.sequence)

        controller.tick(runtime, 4 * 60_000L + 44_999L)
        verify(exactly = 0) { presentation.feedback(player, "closing-warning", any()) }
        controller.tick(runtime, 4 * 60_000L + 45_000L)
        verify(exactly = 1) { presentation.feedback(player, "closing-warning", any()) }
        runtime.state = runtime.state.copy(sequence = runtime.state.sequence + 1)
        every { sceneWorld.scene(runtime) } returns null
        every { travel.evacuatePlayer(player, surface) } returnsMany listOf(false, true)
        controller.tick(runtime, 5 * 60_000L)
        verify(exactly = 1) { travel.evacuatePlayer(player, surface) }
        controller.transitioning(runtime) shouldBe true
        verify(exactly = 0) { sceneWorld.startRestore(scene) }
        controller.tick(runtime, 5 * 60_000L + 50L)
        verify(exactly = 2) { travel.evacuatePlayer(player, surface) }
        verify(exactly = 1) { sceneWorld.startRestore(scene) }
    }

    test("final working step projects its physical state before the incident is cleared") {
        val world = paper.server.addSimpleWorld("world")
        val player = paper.server.addPlayer("ProjectionMiner")
        val runtime = lifecycleRuntime(world)
        val registry = MineRuntimeRegistry().also { it.replace(listOf(runtime)) }
        val placement = mockk<MineWorkingPlacementService>(relaxed = true)
        val sceneWorld = mockk<MineWorkingWorld>(relaxed = true)
        val scene = mockk<MineWorkingScene>(relaxed = true)
        val incidents = mockk<MineIncidentCoordinator>(relaxed = true)
        val equipment = mockk<MineWorkingEquipment>(relaxed = true)
        val presentation = mockk<MineWorkingPresentation>(relaxed = true)
        val travel = mockk<WorksiteExpeditionTravel>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        val state = mockk<WorksiteStatePort>(relaxed = true)
        val tasks = mockk<WorksiteTaskPort>(relaxed = true)
        val token = mockk<RuntimeTaskSupervisor.Token>()
        every { sceneWorld.retainedScene(runtime.settings.id, runtime.state.sequence) } returns scene
        val projected = CompletableFuture<Unit>()
        every { sceneWorld.projectAsync(runtime, MineIncidentType.TUNNEL_DRIVE, any()) } returns projected
        every { incidents.work(any(), any(), any(), any()) } answers {
            runtime.state = runtime.state.copy(phase = MinePhase.MINING, incident = null)
            EngineResult(runtime.state, true)
        }
        every { state.persistAsync() } returns CompletableFuture.completedFuture(Unit)
        every { tasks.lifecycleToken() } returns token
        every { tasks.callSync<Any?>(token, any()) } answers {
            runCatching(secondArg<() -> Any?>()).fold(
                { CompletableFuture.completedFuture(it) }, { CompletableFuture.failedFuture(it) },
            )
        }
        every { tasks.runSync(token, any()) } answers {
            secondArg<() -> Unit>().invoke()
            true
        }
        val controller = MineWorkingController(
            registry, placement, sceneWorld, incidents, equipment, presentation, travel, access, state, tasks, { 2_000L }, drive = mockk(relaxed = true),
        )
        val advance = MineWorkingController::class.java.getDeclaredMethod(
            "advance", MineRuntime::class.java, Player::class.java,
            Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!,
        ).also { it.isAccessible = true }
        advance.invoke(controller, runtime, player, 0, 1, false)

        verify(exactly = 1) {
            sceneWorld.projectAsync(runtime, MineIncidentType.TUNNEL_DRIVE, any<MineWorkingState>())
        }
        verify(exactly = 0) { incidents.work(any(), any(), any(), any()) }
        runtime.state.phase shouldBe MinePhase.INCIDENT
        projected.complete(Unit)
        verify(exactly = 1) { incidents.work(any(), any(), any(), any()) }
        runtime.state.phase shouldBe MinePhase.MINING
        runtime.state.incident shouldBe null
    }

    test("reload preserves a saved working and releases its scene leases when the order is removed") {
        val world = paper.server.addSimpleWorld("mine_working_lifecycle")
        for (chunkX in -1..1) for (chunkZ in -1..2) world.getChunkAt(chunkX, chunkZ).load()
        val plugin = paper.createSimplePlugin("MineWorkingReconcileTest")
        val placement = legacyWorkingPlacement(
            WorksitePosition(world.name, 0, 64, 0), direction = 0, floorId = "fixture-floor",
        )
        val plan = MineWorkingLayout.plan(MineIncidentType.TUNNEL_DRIVE, placement)
        val base = mineV2Settings()
        val settings = base.copy(
            id = "mine_working_lifecycle",
            miningOnly = true,
            orders = base.orders.map { it.copy(incidentTypes = listOf(MineIncidentType.TUNNEL_DRIVE)) },
            incidentCountMin = 1,
            incidentCountMax = 1,
        )
        val runtime = MineRuntime(
            settings = settings,
            region = CuboidActivityRegion(world, "mine_working_lifecycle", CuboidBounds(-16, 50, -16, 32, 80, 40)),
            cooldownMillis = 0L,
            state = MineShiftState(
                engineVersion = 2,
                phase = MinePhase.INCIDENT,
                sequence = 7,
                orderId = settings.orders.single().id,
                resumePhase = MinePhase.MINING,
                incidentSchedule = listOf(MineIncidentType.TUNNEL_DRIVE),
                incident = MineIncidentState(
                    type = MineIncidentType.TUNNEL_DRIVE,
                    required = 1,
                    objectiveNonce = 9,
                    working = MineWorkingState(placement, MineWorkingStage.EXCAVATE),
                ),
            ),
        )
        val registry = MineRuntimeRegistry().also { it.replace(listOf(runtime)) }
        populateGeology(world, plan, placement)
        val excavation = plan.excavation.first()
        val original = world.getBlockAt(excavation.x, excavation.y, excavation.z).blockData.asString
        val owner = sceneOwner(plugin)
        val first = MineWorkingWorld(registry, owner, MockBukkitFarmBlockDataDecoder)
        first.prewarm(runtime, MineIncidentType.TUNNEL_DRIVE, placement)
        repeat(256) { first.process() }
        first.prepare(runtime, MineIncidentType.TUNNEL_DRIVE, placement, 9) shouldBe true
        drain(owner, first, runtime)
        first.isReady(runtime) shouldBe true

        // Simulate a saved stage update whose callback never reached world.project.
        val stagedIncident = requireNotNull(runtime.state.incident)
        runtime.state = runtime.state.copy(incident = stagedIncident.copy(
            working = MineWorkingState(placement, MineWorkingStage.SUPPORT, completed = setOf(0)),
        ))
        first.clearQueues()
        val port = immediateMinePort()
        val leasedChunks = mutableSetOf<Pair<Int, Int>>()
        val restartedOwner = sceneOwner(plugin, port) { chunk ->
            val key = chunk.x to chunk.z
            check(leasedChunks.add(key))
            AutoCloseable { check(leasedChunks.remove(key)) }
        }
        val restarted = MineWorkingWorld(registry, restartedOwner, MockBukkitFarmBlockDataDecoder, tasks = port)
        restarted.reconcileLoaded()
        drain(restartedOwner, restarted, runtime)
        restarted.scene(runtime) // The first query submits recovery layout planning.
        restarted.isReady(runtime) shouldBe true
        val keptScene = requireNotNull(restarted.scene(runtime)).blocks
        val position = Location(world, excavation.x.toDouble(), excavation.y.toDouble(), excavation.z.toDouble())
        restarted.protects(position) shouldBe true
        leasedChunks.isNotEmpty() shouldBe true
        world.getBlockAt(excavation.x, excavation.y, excavation.z).blockData.asString shouldBe "minecraft:air"
        original shouldBe "minecraft:stone"

        restarted.beforeReload()
        restarted.reconcileLoaded()
        restartedOwner.isBuilding(runtime.settings.id, runtime.state.sequence) shouldBe false
        restarted.process()
        world.getBlockAt(excavation.x, excavation.y, excavation.z).blockData.asString shouldBe "minecraft:air"

        restarted.beforeReload()
        runtime.settings = settings.copy(orders = settings.orders.map { it.copy(id = "replacement_order") })
        runtime.state = MineRuntimeFactory.migrate(runtime.settings, runtime.state)
        runtime.state.phase shouldBe MinePhase.IDLE
        runtime.state.sequence shouldBe keptScene.sequence
        restarted.reconcileLoaded()
        restarted.isRestoring(runtime) shouldBe true
        restarted.hasScene(runtime) shouldBe true
        var rounds = 0
        while (restarted.isRestoring(runtime)) {
            restarted.process()
            check(++rounds < 64) { "orphaned mine scene did not restore in bounded test" }
        }
        restarted.process()
        restarted.isRestoring(runtime) shouldBe false
        restarted.hasScene(runtime) shouldBe false
        restarted.scene(runtime) shouldBe null
        restarted.protects(position) shouldBe false
        restartedOwner.scene(world, keptScene.zoneId, keptScene.sequence, keptScene.sceneId,
            keptScene.surface, keptScene.start, keptScene.end) shouldBe null
        leasedChunks.shouldBeEmpty()
        world.getBlockAt(excavation.x, excavation.y, excavation.z).blockData.asString shouldBe original
    }
})

private fun lifecycleRuntime(world: WorldMock): MineRuntime {
    val settings = mineV2Settings()
    val placement = legacyWorkingPlacement(WorksitePosition(world.name, 2, 64, 2), 0, "lifecycle-floor")
    return MineRuntime(
        settings = settings,
        region = CuboidActivityRegion(world, settings.id, CuboidBounds(0, 50, 0, 20, 90, 20)),
        cooldownMillis = 0L,
        state = MineShiftState(
            engineVersion = 2,
            phase = MinePhase.INCIDENT,
            sequence = 4,
            orderId = "ore_run",
            incident = MineIncidentState(
                type = MineIncidentType.TUNNEL_DRIVE,
                required = 4,
                objectiveNonce = 8,
                working = MineWorkingState(placement, MineWorkingStage.SUPPORT),
            ),
        ),
    )
}

private fun sceneOwner(
    plugin: Plugin,
    tasks: WorksiteTaskPort? = null,
    retention: WorksitePreparedSceneChunkRetention = WorksitePreparedSceneChunkRetention { AutoCloseable {} },
): WorksitePreparedSceneOwner = WorksitePreparedSceneOwner(
    plugin = plugin,
    namespace = "mine_working",
    codec = FarmMoleBurrowWorksiteSceneCodec(plugin, "mine_working"),
    chunkRetention = retention,
    blockDataDecoder = WorksitePreparedSceneBlockDataDecoder { raw -> MockBukkitFarmBlockDataDecoder.decode(raw) },
    tasks = tasks,
)

private fun populateGeology(world: WorldMock, plan: MineWorkingPlan, placement: MineWorkingPlacement) {
    plan.blocks.keys.forEach { position -> world.getBlockAt(position.x, position.y, position.z).type = Material.STONE }
    plan.walkable.filter { it.z - placement.entrance.z in 0..2 }.forEach { position ->
        world.getBlockAt(position.x, position.y, position.z).type = Material.AIR
    }
    val ground = placement.position(0, 0, -1)
    world.getBlockAt(ground.x, ground.y, ground.z).type = Material.STONE
    val head = placement.position(0, 1, -1)
    for (up in 0..2) world.getBlockAt(head.x, head.y + up, head.z).type = Material.AIR
    plan.shell.firstOrNull()?.let { world.getBlockAt(it.x, it.y, it.z).type = Material.DEEPSLATE }
    plan.excavation.lastOrNull()?.let { world.getBlockAt(it.x, it.y, it.z).type = Material.TUFF }
}

private fun drain(owner: WorksitePreparedSceneOwner, world: MineWorkingWorld, runtime: MineRuntime) {
    val sceneId = (requireNotNull(runtime.state.incident).objectiveNonce % 16).toInt()
    var rounds = 0
    while (owner.isBuilding(runtime.settings.id, runtime.state.sequence, sceneId)) {
        world.process()
        check(++rounds < 64) { "prepared mine scene did not finish in bounded lifecycle test" }
    }
}

private fun legacyWorkingPlacement(entrance: WorksitePosition, direction: Int, floorId: String, layoutSeed: Long = 0L, geometryVersion: Int = 4) =
    MineWorkingPlacement(entrance, direction, floorId, layoutSeed, geometryVersion)
