package ru.ruscrafting.farms.paper.farm.field

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Material
import org.bukkit.block.BlockFace
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.fixtures.FarmAsyncHarness
import java.util.concurrent.CompletableFuture

class FarmPatchAutoFinisherAsyncTest : FunSpec({
    for (action in listOf("till", "plant", "recorded")) {
        test("$action auto finish preserves all 300 native and journal results across ticks") {
            FarmAsyncHarness("AutoFinish-$action").use { h ->
                val expected = autoFinishFixture(h, "expected", action)
                val actual = autoFinishFixture(h, "actual", action)
                val legacy = FarmPatchAutoFinisher(expected.ledger, mockk(relaxed = true), h.tasks)
                val expectedCount = legacy.process(expected.runtime, 500)
                val owner = FarmPatchAutoFinisher(actual.ledger, mockk(relaxed = true), h.tasks)
                val pending = owner.processAsync(actual.runtime, 500)
                owner.processAsync(actual.runtime, 500) shouldBe pending
                h.until(before = {
                    for (position in actual.runtime.state.preparationPatch) {
                        val soil = actual.runtime.region.world.getBlockAt(position.x, position.y, position.z)
                        if (soil.type == Material.FARMLAND) {
                            requireNotNull(actual.ledger.record(soil)) { "Native auto-finish preceded its recovery journal" }
                        }
                    }
                }) { pending.isDone }
                pending.join() shouldBe expectedCount
                snapshotAutoFinish(actual) shouldBe snapshotAutoFinish(expected)
                owner.hasPending(actual.runtime) shouldBe false
                (h.ticks > 1) shouldBe true
                (h.maximumTickSteps <= 512) shouldBe true
                (h.workerCalls.get() > 1) shouldBe true
            }
        }
    }

    test("finished restoration skips repeated field scans but still permits tilling and new shifts") {
        FarmAsyncHarness("AutoFinishCompleted").use { h ->
            val fixture = autoFinishFixture(h, "actual", "recorded")
            val runtime = fixture.runtime
            val owner = FarmPatchAutoFinisher(fixture.ledger, mockk(relaxed = true), h.tasks)
            owner.process(runtime, 500) shouldBe 300
            val completed = runtime.state
            var visits = 0
            val observed = object : AbstractList<FarmPlotPosition>() {
                override val size get() = completed.preparationPatch.size
                override fun get(index: Int): FarmPlotPosition {
                    visits++
                    return completed.preparationPatch[index]
                }
            }
            runtime.state = completed.copy(preparationPatch = observed)
            repeat(20) { owner.hasPending(runtime) shouldBe false }
            visits shouldBe 0
            owner.hasPending(runtime, completed.copy(phase = FarmPhase.PLANTING, plantedPlots = emptySet())) shouldBe true
            owner.hasPending(runtime, completed.copy(sequence = completed.sequence + 1)) shouldBe true
            owner.clear()
            owner.hasPending(runtime) shouldBe true
        }
    }

    test("a quota keeps original patch order when beds alternate between chunks") {
        FarmAsyncHarness("AutoFinishOrder").use { h ->
            val expected = autoFinishFixture(h, "expected", "till", interleaved = true)
            val actual = autoFinishFixture(h, "actual", "till", interleaved = true)
            FarmPatchAutoFinisher(expected.ledger, mockk(relaxed = true), h.tasks).process(expected.runtime, 17) shouldBe 17
            val pending = FarmPatchAutoFinisher(actual.ledger, mockk(relaxed = true), h.tasks).processAsync(actual.runtime, 17)
            h.until { pending.isDone }
            pending.join() shouldBe 17
            snapshotAutoFinish(actual) shouldBe snapshotAutoFinish(expected)
        }
    }

    test("worker-delivered ledger results keep planting and the next chunk on the native thread") {
        FarmAsyncHarness("AutoFinishWorkerDelivery", deliverSyncResultsOnWorker = true).use { h ->
            val fixture = autoFinishFixture(h, "actual", "plant", interleaved = true)
            val runtime = fixture.runtime
            val owner = FarmPatchAutoFinisher(fixture.ledger, mockk(relaxed = true), h.tasks)
            val pending = owner.processAsync(runtime, 2)
            h.until { pending.isDone }
            pending.join() shouldBe 2

            val world = runtime.region.world
            val soils = runtime.state.preparationPatch.take(3).map { world.getBlockAt(it.x, it.y, it.z) }
            soils.map { it.type } shouldBe listOf(Material.FARMLAND, Material.FARMLAND, Material.DIRT)
            soils.map { it.getRelative(BlockFace.UP).type } shouldBe listOf(Material.WHEAT, Material.WHEAT, Material.AIR)
            soils.take(2).forEach { soil ->
                fixture.ledger.record(soil)?.activeCropData shouldBe soil.getRelative(BlockFace.UP).blockData.asString
            }
            fixture.ledger.record(soils.last()) shouldBe null
        }
    }

    test("a changed shift cancels delayed auto finish before native mutation") {
        FarmAsyncHarness("AutoFinishCancel").use { h ->
            val fixture = autoFinishFixture(h, "actual", "till")
            val before = snapshotAutoFinish(fixture)
            h.gate = CompletableFuture()
            val owner = FarmPatchAutoFinisher(fixture.ledger, mockk(relaxed = true), h.tasks)
            val pending = owner.processAsync(fixture.runtime, 500)
            fixture.runtime.state = fixture.runtime.state.copy(sequence = 5)
            h.gate!!.complete(Unit)
            h.until { pending.isDone }
            pending.isCompletedExceptionally shouldBe true
            snapshotAutoFinish(fixture) shouldBe before
            owner.isPending("farm") shouldBe false
        }
    }

    test("an unloaded chunk keeps whole-patch completion pending until its repair succeeds") {
        FarmAsyncHarness("AutoFinishUnloaded").use { h ->
            val fixture = autoFinishFixture(h, "actual", "recorded")
            val world = fixture.runtime.region.world
            world.unloadChunk(1, 0, true) shouldBe true
            val owner = FarmPatchAutoFinisher(fixture.ledger, mockk(relaxed = true), h.tasks)
            val first = owner.processAsync(fixture.runtime, 300)
            h.until { first.isDone }
            first.join() shouldBe 256
            owner.hasPending(fixture.runtime) shouldBe true

            val nativeSteps = h.totalNativeSteps
            val workerCalls = h.workerCalls.get()
            val stillUnloaded = owner.processAsync(fixture.runtime, 300)
            h.until { stillUnloaded.isDone }
            stillUnloaded.join() shouldBe 0
            h.totalNativeSteps - nativeSteps shouldBe 1
            h.workerCalls.get() shouldBe workerCalls
            world.isChunkLoaded(1, 0) shouldBe false

            world.getChunkAt(1, 0).load()
            val retry = owner.processAsync(fixture.runtime, 300)
            h.until { retry.isDone }
            retry.join() shouldBe 44
            owner.hasPending(fixture.runtime) shouldBe false
        }
    }

    test("a bounded quota keeps processing loaded beds before waiting for a missing chunk") {
        FarmAsyncHarness("AutoFinishPartial").use { h ->
            val fixture = autoFinishFixture(h, "actual", "till", interleaved = true)
            val runtime = fixture.runtime
            val world = runtime.region.world
            val owner = FarmPatchAutoFinisher(fixture.ledger, mockk(relaxed = true), h.tasks)
            world.unloadChunk(0, 0, true) shouldBe true
            fun process(limit: Int): Int {
                val pass = owner.processAsync(runtime, limit)
                h.until { pass.isDone }
                return pass.join()
            }
            process(100) shouldBe 100
            owner.waitingForChunk(runtime) shouldBe false
            process(100) shouldBe 50
            owner.waitingForChunk(runtime) shouldBe true
            owner.hasPending(runtime) shouldBe true
            world.getChunkAt(0, 0).load()
            owner.waitingForChunk(runtime) shouldBe false
            process(300) shouldBe 150
            owner.hasPending(runtime) shouldBe false
        }
    }

    test("a new patch in the same shift discards the old unloaded remainder") {
        FarmAsyncHarness("AutoFinishNewPatch").use { h ->
            val fixture = autoFinishFixture(h, "actual", "till")
            val runtime = fixture.runtime
            val world = runtime.region.world
            world.unloadChunk(1, 0, true) shouldBe true
            val owner = FarmPatchAutoFinisher(fixture.ledger, mockk(relaxed = true), h.tasks)
            val first = owner.processAsync(runtime, 300)
            h.until { first.isDone }
            first.join() shouldBe 256

            val bed = FarmPlotPosition(world.name, 0, 65, 0)
            val otherWorld = h.paper.server.addSimpleWorld("other")
            otherWorld.getChunkAt(0, 0).load()
            val foreign = bed.copy(world = otherWorld.name)
            val soil = world.getBlockAt(bed.x, bed.y, bed.z).apply { type = Material.DIRT }
            val foreignSoil = otherWorld.getBlockAt(foreign.x, foreign.y, foreign.z).apply { type = Material.DIRT }
            runtime.state = runtime.state.copy(preparationPatch = listOf(foreign, bed))

            owner.waitingForChunk(runtime) shouldBe false
            val next = owner.processAsync(runtime, 2)
            h.until { next.isDone }
            next.join() shouldBe 1
            owner.hasPending(runtime) shouldBe false
            soil.type shouldBe Material.FARMLAND
            foreignSoil.type shouldBe Material.DIRT
            world.isChunkLoaded(1, 0) shouldBe false
        }
    }
})

private data class AutoFinishFixture(val runtime: FarmRuntime, val ledger: FarmBlockLedger)

private fun autoFinishFixture(h: FarmAsyncHarness, name: String, action: String, interleaved: Boolean = false): AutoFinishFixture {
    val world = h.paper.server.addSimpleWorld(name)
    for (x in 0..1) world.getChunkAt(x, 0).load()
    val positions = (0 until 300).map { index ->
        val x = if (interleaved) (index % 2) * 16 + (index / 2) / 16 else index / 16
        val z = if (interleaved) (index / 2) % 16 else index % 16
        FarmPlotPosition(world.name, x, 64, z)
    }
    val ledger = FarmBlockLedger(h.plugin)
    val soils = positions.mapIndexed { index, position -> world.getBlockAt(position.x, position.y, position.z).also {
        it.type = Material.FARMLAND
        it.getRelative(BlockFace.UP).type = if (index % 2 == 0) Material.WHEAT else Material.CARROTS
    } }
    if (action == "recorded") ledger.captureAll(soils, "farm")
    soils.forEach { soil -> soil.type = Material.DIRT; soil.getRelative(BlockFace.UP).type = Material.AIR }
    val settings = mockk<FarmZoneSettings>(relaxed = true) {
        every { id } returns "farm"
        every { crops } returns setOf("WHEAT", "CARROTS")
    }
    val state = FarmShiftState(phase = if (action == "till") FarmPhase.PLANTING else FarmPhase.HARVESTING,
        sequence = 4, preparationReleased = true, preparationPatch = positions, preparationCrop = "WHEAT",
        plantedPlots = if (action == "till") emptySet() else positions.toSet(), mechanizedPreparation = action == "recorded")
    return AutoFinishFixture(FarmRuntime(settings,
        CuboidActivityRegion(world, "farm", CuboidBounds(0, 60, 0, 31, 70, 15)),
        emptyMap(), emptyList(), mockk(relaxed = true), state), ledger)
}

private fun snapshotAutoFinish(fixture: AutoFinishFixture) = fixture.runtime.state.preparationPatch.map { position ->
    val soil = fixture.runtime.region.world.getBlockAt(position.x, position.y, position.z)
    Triple(soil.blockData.asString, soil.getRelative(BlockFace.UP).blockData.asString, fixture.ledger.record(soil))
}
