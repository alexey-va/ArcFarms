package ru.ruscrafting.farms.paper.mine.incident

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.MineShiftFloor
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.MineShiftEngine
import ru.ruscrafting.farms.domain.MineShiftState
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionEngine
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.expedition.MineExpeditionController
import ru.ruscrafting.farms.paper.mine.expedition.MineExpeditionStockStatus
import ru.ruscrafting.farms.paper.mine.incident.creature.MineCreatureNestIncident
import ru.ruscrafting.farms.paper.mine.floorwork.MineFloorActivities
import ru.ruscrafting.farms.paper.mine.working.MineWorkingController
import ru.ruscrafting.farms.paper.mine.mineV2Settings
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Level

class MineExpeditionScheduleTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    beforeEach { paper = MockBukkitTestRuntime.open() }
    afterEach { paper.close() }

    test("a rejected railway on shift 18 opens a real local job without advancing the slot or losing the cart") {
        val scenario = RailScenario()
        val saved = scenario.runtime.state
        scenario.rejected = true
        scenario.tick(1_000L, participants = 0) shouldBe false
        scenario.runtime.state shouldBe saved
        scenario.tick(2_000L) shouldBe true
        val active = scenario.runtime.state
        active.incident?.type shouldBe MineIncidentType.FREIGHT_WINCH
        active.incidentCursor shouldBe 0
        active.incidentSchedule shouldBe saved.incidentSchedule
        active.contributors shouldBe saved.contributors
        active.mined shouldBe 48
        active.resumePhase shouldBe MinePhase.EXTRACTION
        MineShiftEngine.resolveIncident(active).accepted shouldBe false
        val worked = MineShiftEngine.workIncident(active, UUID.randomUUID(), 3)
        val resolved = MineShiftEngine.resolveIncident(worked.state)
        resolved.state.incidentCursor shouldBe 1
        MineShiftEngine.extract(resolved.state, scenario.runtime.rules(), null, 3_000L).accepted shouldBe true
        verify(exactly = 0) { scenario.workings.startAsync(any(), any(), any()) }
        verify(exactly = 1) { scenario.state.log(Level.WARNING, match { "working_points_missing" in it }, null) }
    }

    test("a selected railway can wait for its prepared scene and start without a warning") {
        val scenario = RailScenario()
        scenario.scanning = true
        scenario.reasons = mapOf("preparation_pending" to 1)
        scenario.tick(1_000L) shouldBe false
        scenario.tick(6_000L) shouldBe false
        scenario.scanning = false
        every { scenario.workings.startAsync(scenario.runtime, MineIncidentType.RAIL_EXTENSION, 11_000L) } answers {
            val result = MineShiftEngine.startIncident(scenario.runtime.state, MineIncidentType.RAIL_EXTENSION, 1, 11_000L)
            scenario.runtime.state = result.state
            CompletableFuture.completedFuture(result.accepted)
        }
        scenario.tick(11_000L) shouldBe true
        scenario.runtime.state.incident?.type shouldBe MineIncidentType.RAIL_EXTENSION
        verify(exactly = 0) { scenario.state.log(Level.WARNING, any(), any()) }
    }

    test("a mixed placement refusal warns once even after an earlier wait") {
        val scenario = RailScenario()
        scenario.reasons = mapOf("preparation_pending" to 1)
        scenario.tick(1_000L) shouldBe false
        verify(exactly = 0) { scenario.state.log(Level.WARNING, any(), any()) }

        scenario.reasons = mapOf("preparation_pending" to 1, "surface_not_clear" to 2)
        scenario.tick(6_000L) shouldBe false
        scenario.tick(11_000L) shouldBe false
        verify(exactly = 1) {
            scenario.state.log(Level.WARNING, match { "preparation_pending=1" in it && "surface_not_clear=2" in it }, null)
        }
        verify(exactly = 1) { scenario.state.log(Level.WARNING, any(), any()) }
    }

    test("an exceptional preparation completion still reports its failure during a wait") {
        val scenario = RailScenario()
        val preparation = CompletableFuture<Boolean>()
        val failure = IllegalStateException("test journal failure")
        scenario.reasons = mapOf("preparation_pending" to 1)
        every { scenario.workings.startAsync(any(), any(), any()) } returns preparation
        scenario.tick(1_000L) shouldBe false
        scenario.tick(6_000L) shouldBe false
        verify(exactly = 0) { scenario.state.log(Level.WARNING, any(), any()) }

        preparation.completeExceptionally(failure)
        verify(exactly = 1) {
            scenario.state.log(Level.WARNING, match { "Mine incident preparation failed" in it },
                match<Throwable> { it === failure || it.cause === failure })
        }
    }

    test("neither an in-flight start nor a running floor scan times out into a different job") {
        val scenario = RailScenario()
        val before = scenario.runtime.state
        scenario.scanning = true
        scenario.reasons = mapOf("search_pending" to 1)
        for (now in listOf(1_000L, 6_000L, 11_000L, 16_000L)) scenario.tick(now) shouldBe false
        verify(exactly = 0) { scenario.state.log(Level.WARNING, any(), any()) }
        val receipt = CompletableFuture<Boolean>()
        scenario.scanning = false
        // A fresh sequence must not inherit the previous slot's failed start count.
        scenario.runtime.state = before.copy(sequence = 22L)
        every { scenario.workings.startAsync(any(), any(), any()) } returns receipt
        scenario.tick(21_000L) shouldBe false
        scenario.tick(121_000L) shouldBe false
        verify(exactly = 0) { scenario.machines.start(any(), any(), any()) }
        receipt.complete(false)
        scenario.rejected = true
        scenario.reasons = mapOf("working_points_missing" to 1)
        scenario.tick(126_000L) shouldBe true
        scenario.runtime.state.incident?.type shouldBe MineIncidentType.FREIGHT_WINCH
    }

    test("exhausted railway retries warn and rotate to a local job even when the last report was a wait") {
        val scenario = RailScenario()
        scenario.reasons = mapOf("search_pending" to 1, "preparation_pending" to 1)
        for (now in listOf(1_000L, 1_001L, 6_000L, 11_000L)) scenario.tick(now) shouldBe false
        verify(exactly = 0) { scenario.state.log(Level.WARNING, any(), any()) }

        scenario.tick(16_000L) shouldBe true
        scenario.runtime.state.incident?.type shouldBe MineIncidentType.FREIGHT_WINCH
        verify(exactly = 3) { scenario.workings.startAsync(any(), any(), any()) }
        verify(exactly = 1) {
            scenario.state.log(Level.WARNING, match { "reason=placement_retries_exhausted attempts=3" in it }, null)
        }
        verify(exactly = 1) { scenario.state.log(Level.WARNING, any(), any()) }
    }

    test("a failed expedition cannot block extraction forever or award a free incident") {
        val scenario = ReserveScenario()
        val runtime = scenario.runtime
        val before = runtime.state
        scenario.tick(1_000L) shouldBe false
        scenario.tick(26_000L) shouldBe false
        scenario.stock = scenario.stock.copy(failed = 0, building = 1)
        scenario.tick(61_000L) shouldBe false
        scenario.stock = scenario.stock.copy(building = 0, retiring = 1)
        scenario.tick(66_000L) shouldBe false
        runtime.state shouldBe before
        MineShiftEngine.extract(runtime.state, runtime.rules(), null, 66_000L).accepted shouldBe false

        scenario.stock = scenario.stock.copy(retiring = 0, failed = 1)
        scenario.tick(71_000L) shouldBe true
        runtime.state.incident?.type shouldBe MineIncidentType.CREATURE_NEST
        runtime.state.resumePhase shouldBe MinePhase.EXTRACTION
        runtime.state.incidentSchedule shouldBe before.incidentSchedule
        runtime.state.incidentCursor shouldBe 0
        runtime.state.mined shouldBe before.mined
        runtime.state.contributors shouldBe before.contributors
        MineShiftEngine.resolveIncident(runtime.state).accepted shouldBe false
        val worked = MineShiftEngine.workIncident(runtime.state, UUID.randomUUID(), 3)
        val resolved = MineShiftEngine.resolveIncident(worked.state)
        resolved.state.incidentCursor shouldBe 1
        MineShiftEngine.extract(resolved.state, runtime.rules(), null, 72_000L).accepted shouldBe true
    }

    test("ordinary warmup and a successful retry retain the scheduled expedition") {
        val scenario = ReserveScenario()
        scenario.stock = scenario.stock.copy(failed = 0, building = 1)
        scenario.tick(1_000L) shouldBe false
        scenario.tick(61_000L) shouldBe false
        scenario.stock = scenario.stock.copy(failed = 1, building = 0)
        scenario.tick(66_000L) shouldBe false
        scenario.stock = scenario.stock.copy(failed = 0, ready = 1)
        scenario.tick(106_000L) shouldBe true
        scenario.runtime.state.incident?.type shouldBe MineIncidentType.DEAD_FACTORY
    }
})

private class RailScenario {
    val workings = mockk<MineWorkingController>(relaxed = true)
    val machines = mockk<MineFloorActivities>()
    val state = mockk<WorksiteStatePort>(relaxed = true)
    var rejected = false
    var scanning = false
    var reasons = mapOf("working_points_missing" to 1)
    private val rail = MineIncidentType.RAIL_EXTENSION
    private val winch = MineIncidentType.FREIGHT_WINCH
    private val settings = mineV2Settings().let { base ->
        base.copy(miningOnly = true, incidentCountMin = 1, incidentCountMax = 1, orders = base.orders.map {
            it.copy(id = "crystal_order", incidentTypes = listOf(rail, winch), miningRequired = 48,
                shiftFloor = MineShiftFloor("middle", 96, 109))
        })
    }
    val runtime = MineRuntime(settings, mockk(), 60_000L, MineShiftState(
        engineVersion = 2, phase = MinePhase.EXTRACTION, sequence = 18L, orderId = "crystal_order",
        mined = 48, cart = 48, incidentSchedule = listOf(rail), contributors = mapOf(UUID.randomUUID() to 48),
    ))
    private val scheduler = MineIncidentScheduler(
        caveIn = mockk(), gasLeak = mockk(), flooding = mockk(), trackDamage = mockk(),
        crystal = mockk(), creatures = mockk(), power = mockk(), lostMiner = mockk(), workings = workings,
        diagnostics = mockk(), state = state, workshop = mockk(), floorActivities = machines,
    )

    init {
        every { workings.placementRejected(runtime, rail) } answers { rejected }
        every { workings.placementPending(runtime, rail) } answers { scanning }
        every { workings.diagnostics(runtime, rail) } answers { MineIncidentPlacementReport(rail, 1, 0, 1, reasons) }
        every { workings.startAsync(runtime, rail, any()) } returns CompletableFuture.completedFuture(false)
        every { machines.start(runtime, winch, any()) } answers {
            val started = MineShiftEngine.startIncident(runtime.state, winch, 3, thirdArg())
            runtime.state = started.state
            started.accepted
        }
    }

    fun tick(now: Long, participants: Int = 1) = scheduler.tick(runtime, now, participants)
}

private class ReserveScenario {
    var stock = MineExpeditionStockStatus(MineExpeditionKind.DEAD_FACTORY, ready = 0, building = 0, failed = 1, retiring = 0)
    private val pool = listOf(MineIncidentType.DEAD_FACTORY, MineIncidentType.DRILLING_ARK, MineIncidentType.CREATURE_NEST)
    private val settings = mineV2Settings().let { base ->
        base.copy(miningOnly = true, incidentCountMin = 1, incidentCountMax = 1,
            orders = base.orders.map { it.copy(incidentTypes = pool, miningMaterials = setOf("STONE")) })
    }
    private val order = settings.orders.first()
    val runtime = MineRuntime(settings, mockk(), 5_000L, MineShiftState(
        engineVersion = 2, phase = MinePhase.EXTRACTION, sequence = 8L, orderId = order.id,
        mined = order.totalMiningRequired, incidentSchedule = listOf(MineIncidentType.DEAD_FACTORY),
        contributors = mapOf(UUID.randomUUID() to order.totalMiningRequired),
    ))
    private val expeditions = mockk<MineExpeditionController>()
    private val creatures = mockk<MineCreatureNestIncident>()
    private val scheduler = MineIncidentScheduler(
        caveIn = mockk(relaxed = true), gasLeak = mockk(), flooding = mockk(), trackDamage = mockk(),
        crystal = mockk(), creatures = creatures, power = mockk(), lostMiner = mockk(), workings = mockk(),
        diagnostics = mockk(), state = mockk(relaxed = true), workshop = mockk(), expeditions = expeditions,
    )

    init {
        every { expeditions.configured(any()) } returns true
        every { expeditions.stockStatus() } answers { listOf(stock) }
        every { expeditions.available(any()) } answers { available(firstArg()) }
        every { expeditions.start(any(), any(), any()) } answers {
            val type = secondArg<MineIncidentType>()
            available(type) && start(type, MineExpeditionEngine.required(type), thirdArg())
        }
        every { creatures.start(any(), any(), any()) } answers {
            start(MineIncidentType.CREATURE_NEST, secondArg(), thirdArg())
        }
    }

    fun tick(now: Long) = scheduler.tick(runtime, now, 1)

    private fun available(type: MineIncidentType) = type == MineIncidentType.DEAD_FACTORY && stock.ready > 0

    private fun start(type: MineIncidentType, required: Int, now: Long): Boolean {
        val started = MineShiftEngine.startIncident(runtime.state, type, required, now)
        runtime.state = started.state
        return started.accepted
    }
}
