package ru.ruscrafting.farms.paper.farm.shift

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.entity.Player
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.FarmCropLayoutSettings
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.config.ShiftStartPersistenceSettings
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmSeederStage
import ru.ruscrafting.farms.domain.FarmShiftEngine
import ru.ruscrafting.farms.domain.FarmOrder
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmRules
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ActivityRegion
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.FarmBlockIndexDefinition
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.RuntimeTaskSupervisor
import ru.ruscrafting.farms.paper.WorksiteRuntimePort
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.admin.FarmWorldAdminService
import ru.ruscrafting.farms.paper.farm.care.FarmCarePlanService
import ru.ruscrafting.farms.paper.farm.enterprise.FarmEnterprisePort
import ru.ruscrafting.farms.paper.farm.field.FarmFieldController
import ru.ruscrafting.farms.paper.fixtures.FarmAsyncHarness
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.random.RandomGenerator

class FarmShiftStartServiceTest : FunSpec({
    test("shift 115 reserves its rig before a hoe can steal the machine field") {
        val patch = List(1413) { FarmPlotPosition("farm", it % 48, 64, it / 48) }
        val persisted = CompletableFuture<Unit>()
        val fixture = fixture(persisted, planning = CompletableFuture.completedFuture(patch), seeder = true)
        fixture.runtime.state = FarmShiftState(sequence = 114)
        fixture.service.start(fixture.runtime, fixture.player, 1_000L, fixture.order).shouldBeTrue()
        val staged = fixture.runtime.state
        staged.preparationRequired shouldBe 1272
        staged.careType shouldBe FarmCareType.SEEDER
        staged.seederStage shouldBe FarmSeederStage.TILLING
        staged.mechanizedPreparation shouldBe true
        staged.preparationReleased shouldBe false
        verify(exactly = 0) { fixture.transitions.apply(any(), any(), any()) }
        persisted.complete(Unit)
        verify(exactly = 1) { fixture.transitions.apply(any(), any(), any()) }
        FarmShiftEngine.till(staged.copy(preparationReleased = true), patch.first(), fixture.player.uniqueId)
            .accepted shouldBe false
    }

    test("empty loaded chunks do not stall a shift before or during patch planning") {
        FarmAsyncHarness("FarmEmptyChunkStart").use { h ->
            val world = h.paper.server.addSimpleWorld("farm")
            val definition = FarmBlockIndexDefinition(
                "farm", CuboidActivityRegion(world, "farm", CuboidBounds(0, 64, 0, 15, 66, 15)),
                setOf("WHEAT"), 16, 1_024, 8, FarmCropLayoutSettings(false, mapOf("WHEAT" to 1), 0, 0),
            )
            FarmBlockRegistry(h.plugin, FarmBlockLedger(h.plugin), tasks = h.tasks).use { registry ->
                val planning = CompletableFuture<List<FarmPlotPosition>>()
                val fixture = fixture(CompletableFuture.completedFuture(Unit), planning = planning, registry = registry)
                for (x in 0..7) registry.reconcileChunk(definition, world.getChunkAt(x, 0).also { it.load() })

                fixture.service.start(fixture.runtime, fixture.player, 1_000L, fixture.order).shouldBeTrue()
                registry.reconcileChunk(definition, world.getChunkAt(8, 0).also { it.load() })
                planning.complete(listOf(FarmPlotPosition(world.name, 1, 64, 1)))

                fixture.runtime.state.phase shouldBe FarmPhase.PREPARATION
                fixture.service.isPending("farm") shouldBe false
                registry.isReindexing("farm") shouldBe false
                verify(exactly = 1) { fixture.transitions.apply(fixture.runtime, any(), fixture.player) }
            }
        }
    }

    test("planning admission does not reserve or persist a shift until the actual patch is ready") {
        val planning = CompletableFuture<List<FarmPlotPosition>>()
        val persistence = CompletableFuture<Unit>()
        val fixture = fixture(persistence, planning = planning)
        fixture.service.start(fixture.runtime, fixture.player, 1_000L, fixture.order).shouldBeTrue()
        fixture.service.isPending("farm").shouldBeTrue()
        fixture.runtime.state.phase shouldBe FarmPhase.IDLE
        fixture.lifecycle shouldBe emptyList()
        fixture.service.start(fixture.runtime, fixture.player, 1_000L, fixture.order) shouldBe false
        planning.complete(listOf(FarmPlotPosition("farm", 1, 64, 1)))
        fixture.runtime.state.phase shouldBe FarmPhase.PREPARATION
        fixture.lifecycle shouldBe listOf("reserve", "persist")
        verify(exactly = 0) { fixture.transitions.apply(any(), any(), any()) }
        persistence.complete(Unit)
        verify(exactly = 1) { fixture.transitions.apply(any(), any(), any()) }
    }

    test("a changed source or cleared generation cannot start a late planned patch") {
        for (clear in listOf(false, true)) {
            val planning = CompletableFuture<List<FarmPlotPosition>>()
            val fixture = fixture(planning = planning)
            fixture.service.start(fixture.runtime, fixture.player, 1_000L, fixture.order).shouldBeTrue()
            if (clear) fixture.service.clearPending() else fixture.runtime.state = fixture.runtime.state.copy(sequence = 9)
            planning.complete(listOf(FarmPlotPosition("farm", 1, 64, 1)))
            fixture.lifecycle shouldBe emptyList()
            fixture.service.isPending("farm") shouldBe false
            fixture.runtime.state.phase shouldBe FarmPhase.IDLE
        }
    }

    test("does not apply the field transition before the shift snapshot is durable") {
        val persistence = CompletableFuture<Unit>()
        val fixture = fixture(persistence)

        fixture.service.start(fixture.runtime, fixture.player, 1_000L, fixture.order).shouldBeTrue()

        fixture.runtime.state.phase shouldBe FarmPhase.PREPARATION
        fixture.service.isPending("farm").shouldBeTrue()
        fixture.lifecycle shouldBe listOf("reserve", "persist")
        verify(exactly = 1) { fixture.enterprise.orderStarted("farm", "wheat", 1, 1_000L) }
        verify(exactly = 0) { fixture.transitions.apply(any(), any(), any()) }
        verify(exactly = 0) { fixture.registry.addBeds(any(), any()) }

        persistence.complete(Unit)

        fixture.service.isPending("farm") shouldBe false
        verify(exactly = 1) { fixture.transitions.apply(fixture.runtime, any(), fixture.player) }
        verify(exactly = 1) { fixture.registry.addBeds("farm", any()) }
    }

    test("keeps a staged shift and reservation while an ambiguous persistence outcome retries") {
        val firstAttempt = CompletableFuture<Unit>()
        val retryAttempt = CompletableFuture<Unit>()
        val fixture = fixture(firstAttempt, retryAttempt)

        fixture.service.start(fixture.runtime, fixture.player, 1_000L, fixture.order).shouldBeTrue()
        firstAttempt.completeExceptionally(IllegalStateException("directory fsync failed after move"))

        fixture.runtime.state.phase shouldBe FarmPhase.PREPARATION
        fixture.service.isPending("farm").shouldBeTrue()
        fixture.lifecycle shouldBe listOf("reserve", "persist")
        fixture.retryDelays shouldBe listOf(20L)
        verify(exactly = 0) { fixture.enterprise.orderCancelled(any(), any()) }
        verify(exactly = 0) { fixture.transitions.apply(any(), any(), any()) }
        verify(exactly = 0) { fixture.registry.addBeds(any(), any()) }

        fixture.runNextRetry()
        fixture.lifecycle shouldBe listOf("reserve", "persist", "persist")
        retryAttempt.complete(Unit)

        fixture.service.isPending("farm") shouldBe false
        verify(exactly = 1) { fixture.transitions.apply(fixture.runtime, any(), fixture.player) }
        verify(exactly = 1) { fixture.registry.addBeds("farm", any()) }
    }

    test("durably saves newer runtime state and registers beds without a stale start transition") {
        val stagedAttempt = CompletableFuture<Unit>()
        val currentStateAttempt = CompletableFuture<Unit>()
        val fixture = fixture(stagedAttempt, currentStateAttempt)

        fixture.service.start(fixture.runtime, fixture.player, 1_000L, fixture.order).shouldBeTrue()
        val edited = fixture.runtime.state.copy(preparationRequired = fixture.runtime.state.preparationRequired + 1)
        fixture.runtime.state = edited
        stagedAttempt.complete(Unit)

        fixture.runtime.state shouldBe edited
        fixture.service.isPending("farm").shouldBeTrue()
        fixture.lifecycle shouldBe listOf("reserve", "persist", "persist")
        verify(exactly = 0) { fixture.enterprise.orderCancelled(any(), any()) }
        verify(exactly = 0) { fixture.transitions.apply(any(), any(), any()) }
        verify(exactly = 0) { fixture.registry.addBeds(any(), any()) }

        currentStateAttempt.complete(Unit)

        fixture.service.isPending("farm") shouldBe false
        fixture.runtime.state shouldBe edited
        verify(exactly = 0) { fixture.transitions.apply(any(), any(), any()) }
        verify(exactly = 1) { fixture.registry.addBeds("farm", any()) }
    }

    test("reads the bounded retry policy again after a live configuration change") {
        val firstAttempt = CompletableFuture<Unit>()
        val secondAttempt = CompletableFuture<Unit>()
        val thirdAttempt = CompletableFuture<Unit>()
        var policy = ShiftStartPersistenceSettings(1, 4, 5)
        val fixture = fixture(firstAttempt, secondAttempt, thirdAttempt, retrySettings = { policy })

        fixture.service.start(fixture.runtime, fixture.player, 1_000L, fixture.order).shouldBeTrue()
        firstAttempt.completeExceptionally(IllegalStateException("first"))
        fixture.retryDelays shouldBe listOf(20L)

        policy = ShiftStartPersistenceSettings(5, 5, 5)
        fixture.runNextRetry()
        secondAttempt.completeExceptionally(IllegalStateException("second"))

        fixture.retryDelays shouldBe listOf(20L, 100L)
        fixture.service.isPending("farm").shouldBeTrue()
    }
})

private data class ShiftStartFixture(
    val service: FarmShiftStartService,
    val runtime: FarmRuntime,
    val player: Player,
    val order: FarmOrder,
    val registry: FarmBlockRegistry,
    val enterprise: FarmEnterprisePort,
    val transitions: FarmTransitionSink,
    val lifecycle: List<String>,
    val retryDelays: List<Long>,
    private val retryTasks: MutableList<() -> Unit>,
) {
    fun runNextRetry() = retryTasks.removeAt(0).invoke()
}

private fun fixture(
    vararg persistenceAttempts: CompletableFuture<Unit>,
    retrySettings: () -> ShiftStartPersistenceSettings = { ShiftStartPersistenceSettings(1, 4, 5) },
    planning: CompletableFuture<List<FarmPlotPosition>>? = null,
    seeder: Boolean = false,
    registry: FarmBlockRegistry = mockk(relaxed = true) { every { isReindexing(any()) } returns false },
): ShiftStartFixture {
    val retryTasks = mutableListOf<() -> Unit>()
    val retryDelays = mutableListOf<Long>()
    val port = mockk<WorksiteRuntimePort>(relaxed = true) {
        every { allowInteraction(any(), any()) } returns true
        every { lifecycleToken() } returns mockk<RuntimeTaskSupervisor.Token>()
        every { runSync(any(), any()) } answers {
            secondArg<() -> Unit>().invoke()
            true
        }
        every { runLater(any<RuntimeTaskSupervisor.Token>(), any(), any()) } answers {
            retryDelays += secondArg<Long>()
            retryTasks += thirdArg<() -> Unit>()
            true
        }
    }
    val orderCycle = mockk<FarmOrderCycleController> { every { isPaused(any()) } returns false }
    val worldAdmin = mockk<FarmWorldAdminService> { every { anyEditing() } returns false }
    val patch = listOf(FarmPlotPosition("farm", 1, 64, 1), FarmPlotPosition("farm", 2, 64, 1))
    val field = mockk<FarmFieldController> {
        every { selectPatchAsync(any(), any(), any(), any(), any(), any()) } returns
            (planning ?: CompletableFuture.completedFuture(patch))
    }
    val carePlans = mockk<FarmCarePlanService> { every { isSeederSequence(any(), any()) } returns seeder }
    val lifecycle = mutableListOf<String>()
    val attempts = ArrayDeque(persistenceAttempts.toList())
    val enterprise = mockk<FarmEnterprisePort>(relaxed = true) {
        every { orderStarted(any(), any(), any(), any()) } answers {
            lifecycle += "reserve"
            true
        }
        every { orderCancelled(any(), any()) } answers {
            lifecycle += "cancel"
            true
        }
    }
    val transitions = mockk<FarmTransitionSink>(relaxed = true)
    val settings = mockk<FarmZoneSettings>(relaxed = true) {
        every { id } returns "farm"
        every { preparationPatchSize } returns patch.size
        every { seederPatchSize } returns patch.size
        every { preparationSearchRadius } returns 64
        every { fieldCompletionPercent } returns 90
    }
    val order = FarmOrder("wheat", mapOf("WHEAT" to 100))
    val runtime = FarmRuntime(
        settings = settings,
        region = mockk<ActivityRegion>(),
        orders = mapOf(order.id to order),
        orderList = listOf(order),
        rules = mockk<FarmRules>(),
        state = FarmShiftState(),
    )
    val player = mockk<Player>(relaxed = true) {
        every { uniqueId } returns UUID.fromString("00000000-0000-0000-0000-000000000001")
        every { name } returns "Farmer"
        every { location } returns Location(null, 1.5, 65.0, 1.5)
        every { isOnline } returns true
    }
    val service = FarmShiftStartService(
        debug = ArcFarmsDebug({ false }) {},
        access = port,
        audience = port,
        state = port,
        tasks = port,
        orderCycle = orderCycle,
        worldAdmin = worldAdmin,
        registry = registry,
        field = field,
        carePlans = carePlans,
        enterprise = enterprise,
        transitions = transitions,
        persistAsync = {
            lifecycle += "persist"
            attempts.removeFirstOrNull() ?: error("Unexpected persistence attempt")
        },
        retrySettings = retrySettings,
        random = mockk<RandomGenerator>(relaxed = true),
    )
    return ShiftStartFixture(
        service,
        runtime,
        player,
        order,
        registry,
        enterprise,
        transitions,
        lifecycle,
        retryDelays,
        retryTasks,
    )
}
