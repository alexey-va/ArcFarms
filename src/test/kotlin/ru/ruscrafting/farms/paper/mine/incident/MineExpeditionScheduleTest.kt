package ru.ruscrafting.farms.paper.mine.incident

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import ru.arc.paper.testing.MockBukkitTestRuntime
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
import ru.ruscrafting.farms.paper.mine.mineV2Settings
import java.util.UUID

class MineExpeditionScheduleTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    beforeEach { paper = MockBukkitTestRuntime.open() }
    afterEach { paper.close() }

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
