package ru.ruscrafting.farms.paper.farm.field

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.type.Farmland
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.domain.FarmCareTarget
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.RuntimeTaskSupervisor
import ru.ruscrafting.farms.paper.fixtures.FarmAsyncHarness
import ru.ruscrafting.farms.paper.farm.care.FarmDitchLayout
import ru.ruscrafting.farms.paper.farm.care.FarmDitchRescueWorld
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.logging.Level

class FarmFieldMaintenanceAsyncTest : FunSpec({
    test("a pass validates each intact bed once and decodes each distinct crop once across chunks") {
        FarmAsyncHarness("MaintenanceReads").use { h ->
            val (runtime, positions, ledger) = maintenanceFixture(h, 258)
            val beds = listOf(positions[0], positions[1], positions[256], positions[257])
            val index = FarmBlockRegistry(h.plugin, ledger, tasks = h.tasks)
            index.addBeds("farm", beds)
            val owner = FarmFieldMaintenance(ledger, index, h.tasks, mockk(relaxed = true), mockk(relaxed = true))
            val parses = mutableListOf<String>()
            var upperLookups = 0
            var upperReads = 0
            var moistureReads = 0
            val soils = beds.associate { position ->
                val crop = if (position.z == 0) Material.WHEAT else Material.CARROTS
                val above = mockk<Block> { every { type } answers { upperReads++; crop } }
                val wet = (Material.FARMLAND.createBlockData() as Farmland).apply { moisture = maximumMoisture }
                val soil = mockk<Block> {
                    every { type } returns Material.FARMLAND
                    every { getRelative(BlockFace.UP) } answers { upperLookups++; above }
                    every { blockData } answers { moistureReads++; wet }
                }
                (position.x to position.z) to soil
            }
            val loaded = mockk<World> {
                every { isChunkLoaded(any<Int>(), any<Int>()) } returns true
                every { getBlockAt(any<Int>(), 64, any<Int>()) } answers { soils.getValue(firstArg<Int>() to thirdArg<Int>()) }
            }
            val worldName = runtime.region.world.name
            mockkStatic(Bukkit::class)
            try {
                every { Bukkit.getWorld(worldName) } returns loaded
                every { Bukkit.createBlockData(any<String>()) } answers {
                    check(Thread.currentThread() === h.nativeThread)
                    parses += firstArg<String>()
                    callOriginal()
                }
                fun pass() {
                    val result = owner.maintainAsync(runtime, false, emptySet()) { true }
                    h.until { result.isDone }
                    result.join()
                }
                pass()
                index.beds("farm") shouldBe beds.toSet()
                parses.toSet().size shouldBe 2
                listOf(parses.size, upperLookups, upperReads, moistureReads) shouldBe listOf(2, 4, 4, 4)

                // A soil write can change the crop. Even a matching pre-write type must be checked again.
                val soil = soils.getValue(0 to 0)
                val above = soil.getRelative(BlockFace.UP)
                val dry = (Material.FARMLAND.createBlockData() as Farmland).apply { moisture = 0 }
                var liveCrop = Material.WHEAT
                every { soil.blockData } returns dry
                every { soil.setBlockData(any(), false) } answers { liveCrop = Material.AIR }
                every { above.type } answers { liveCrop }
                every { above.setBlockData(any(), false) } answers {
                    liveCrop = firstArg<org.bukkit.block.data.BlockData>().material
                }
                pass()
                verify(exactly = 1) { above.setBlockData(any(), false) }
                liveCrop shouldBe Material.WHEAT
            } finally {
                unmockkStatic(Bukkit::class)
                index.close()
            }
        }
    }

    test("bad crop data is skipped once per pass without blocking the next bed or changing null handling") {
        FarmAsyncHarness("MaintenanceMalformed").use { h ->
            val (runtime, beds, ledger) = maintenanceFixture(h, 5)
            val planted = listOf(beds[1], beds[3], beds[4])
            runtime.state = runtime.state.copy(preparationPatch = planted, preparationReleased = true,
                preparationCrop = "WHEAT", tilledPlots = planted.toSet(), plantedPlots = planted.toSet())
            val world = runtime.region.world
            val chunk = world.getChunkAt(0, 0)
            val invalid = "minecraft:wheat[age=broken]"
            val loading = ledger.loadAsync(chunk, h.tasks) { true }
            h.until { loading.isDone }
            val loaded = loading.join()
            val records = loaded.contents.blocks.mapNotNull { record ->
                when (record.z) {
                    0, 1 -> record.copy(activeCropData = invalid)
                    3 -> record.copy(activeCropData = null)
                    4 -> null
                    else -> record
                }
            }
            val writing = ledger.commitBlocksAsync(chunk, loaded, records, h.tasks) { true }
            h.until { writing.isDone }
            writing.join()
            val crops = beds.map { world.getBlockAt(it.x, it.y + 1, it.z) }
            crops.forEach { it.type = Material.CARROTS }
            val index = FarmBlockRegistry(h.plugin, ledger, tasks = h.tasks)
            index.addBeds("farm", beds)
            val owner = FarmFieldMaintenance(ledger, index, h.tasks, mockk(relaxed = true), mockk(relaxed = true))
            mockkStatic(Bukkit::class)
            try {
                var invalidParses = 0
                every { Bukkit.createBlockData(invalid) } answers {
                    invalidParses++
                    throw IllegalArgumentException("bad age")
                }
                repeat(2) {
                    val pass = owner.maintainAsync(runtime, false, emptySet()) { true }
                    h.until { pass.isDone }
                    pass.join()
                    crops.map { it.type } shouldBe listOf(
                        Material.CARROTS, Material.CARROTS, Material.WHEAT, Material.AIR, Material.WHEAT,
                    )
                }
                invalidParses shouldBe 2
                index.beds("farm") shouldBe beds.toSet()
            } finally {
                unmockkStatic(Bukkit::class)
                index.close()
            }
        }
    }

    test("a later pass rechecks the live bed and restores the current ledger crop without replacing a solid block") {
        FarmAsyncHarness("MaintenanceRepeat").use { h ->
            val (runtime, beds, ledger) = maintenanceFixture(h, 3)
            val index = FarmBlockRegistry(h.plugin, ledger, tasks = h.tasks)
            index.addBeds("farm", beds)
            val owner = FarmFieldMaintenance(ledger, index, h.tasks, mockk(relaxed = true), mockk(relaxed = true))
            fun pass() {
                val result = owner.maintainAsync(runtime, false, emptySet()) { true }
                h.until { result.isDone }
                result.join()
            }
            val soil = runtime.region.world.getBlockAt(0, 64, 0)
            val first = soil.getRelative(BlockFace.UP)
            val changed = runtime.region.world.getBlockAt(0, 65, 1)
            val covered = runtime.region.world.getBlockAt(0, 65, 2)
            pass()
            first.type shouldBe Material.WHEAT
            changed.type shouldBe Material.CARROTS
            first.type = Material.CARROTS
            ledger.captureActiveCrop(soil, "farm")
            first.type = Material.AIR
            soil.type = Material.DIRT
            changed.type = Material.WHEAT
            covered.type = Material.STONE
            pass()
            first.type shouldBe Material.CARROTS
            changed.type shouldBe Material.CARROTS
            covered.type shouldBe Material.STONE
            val farmland = soil.blockData as Farmland
            farmland.moisture shouldBe farmland.maximumMoisture
            index.beds("farm") shouldBe beds.take(2).toSet()
            index.close()
        }
    }

    test("a restarted mechanized field can maintain loaded beds while auto finish waits for other chunks") {
        FarmAsyncHarness("MaintenanceRestart").use { h ->
            val (runtime, positions, ledger) = maintenanceFixture(h, 1414)
            val world = runtime.region.world
            val patch = positions.drop(1)
            val source = FarmShiftState(phase = FarmPhase.CARE, sequence = 119, orderId = "market_crates",
                careType = FarmCareType.SCARECROWS, careGoal = 5, careTargets = List(5) {
                    FarmCareTarget(it, FarmCareRole.SCARECROW, FarmPointPosition(world.name, it + .5, 65.0, .5))
                }, preparationPatch = patch, preparationReleased = true, mechanizedPreparation = true,
                preparationCrop = "WHEAT", tilledPlots = patch.toSet(), plantedPlots = patch.toSet(),
                preparationProgress = 1413, plantingProgress = 1413, preparationRequired = 1272)
            runtime.state = source
            val index = FarmBlockRegistry(h.plugin, ledger, tasks = h.tasks)
            index.addBeds("farm", positions)
            val access = mockk<WorksiteAccessPort> { every { allowInteraction(any(), any()) } returns true }
            val logging = mockk<WorksiteStatePort>(relaxed = true)
            val field = FarmFieldController({ mockk() }, ArcFarmsDebug({ false }) {}, access, mockk(), logging,
                h.tasks, ledger, index, mockk(), mockk(), { CompletableFuture.completedFuture(Unit) })
            world.unloadChunk(4, 0, true) shouldBe true
            world.unloadChunk(5, 0, true) shouldBe true
            val first = field.finishAutomaticQuotaAsync(runtime, patch.size)
            h.until { first.isDone }
            first.join() shouldBe 1023
            field.hasPendingAutomaticQuota(runtime) shouldBe true
            fun restoreTick() {
                if (!field.isPending(runtime) && field.hasPendingAutomaticQuota(runtime))
                    field.finishAutomaticQuotaAsync(runtime, patch.size)
            }
            val outside = world.getBlockAt(0, 65, 0)
            outside.type shouldBe Material.AIR
            val maintenance = field.maintainAsync(runtime, false)
            h.until(before = ::restoreTick) { maintenance.isDone }
            maintenance.join()
            outside.type shouldBe Material.WHEAT
            verify(exactly = 0) { logging.log(any(), any(), any()) }
            val steps = h.totalNativeSteps
            repeat(40) { h.tick(::restoreTick) }
            h.totalNativeSteps shouldBe steps
            world.isChunkLoaded(4, 0) shouldBe false
            world.isChunkLoaded(5, 0) shouldBe false
            world.getChunkAt(5, 0).load()
            h.until(before = ::restoreTick) { world.getBlockAt(80, 65, 0).type == Material.WHEAT }
            field.hasPendingAutomaticQuota(runtime) shouldBe true
            world.isChunkLoaded(4, 0) shouldBe false
            world.getChunkAt(4, 0).load()
            h.until(before = ::restoreTick) { !field.hasPendingAutomaticQuota(runtime) }
            world.getBlockAt(64, 65, 0).type shouldBe Material.WHEAT
            runtime.state shouldBe source
            (h.maximumTickSteps <= 512) shouldBe true
            index.close()
        }
    }

    test("transient source and native cancellations preserve the warning budget for a real failure") {
        FarmAsyncHarness("MaintenanceFailures").use { h ->
            val (runtime, positions, ledger) = maintenanceFixture(h)
            val index = FarmBlockRegistry(h.plugin, ledger, tasks = h.tasks)
            index.addBeds("farm", positions)
            val access = mockk<WorksiteAccessPort> { every { allowInteraction(any(), any()) } returns true }
            val logging = mockk<WorksiteStatePort>(relaxed = true)
            var rejectNative = true
            var broken = false
            val tasks = object : WorksiteTaskPort by h.tasks {
                override fun capture(token: RuntimeTaskSupervisor.Token, isCurrent: () -> Boolean, step: () -> Boolean) =
                    h.tasks.capture(token, { !rejectNative && isCurrent() }) {
                        if (broken) throw IllegalStateException("broken ledger")
                        step()
                    }
            }
            val owner = FarmFieldMaintenance(ledger, index, tasks, access, logging)
            fun outcome(result: CompletableFuture<Unit>): Throwable? {
                h.until { result.isDone }
                return result.handle { _, failure -> failure }.join()
            }
            fun pass() = owner.maintainAsync(runtime, false, emptySet()) { true }
            var busy = false
            h.gate = CompletableFuture()
            val delayed = owner.maintainAsync(runtime, false, emptySet()) { !busy }
            busy = true
            h.gate!!.complete(Unit)
            h.gate = null
            (outcome(delayed) as CancellationException).message shouldBe "Farm maintenance source changed"
            (outcome(pass()) as CancellationException).message shouldBe "Native work context changed"
            runtime.region.world.getBlockAt(0, 65, 0).type shouldBe Material.AIR
            verify(exactly = 0) { access.allowInteraction(any(), any()) }
            verify(exactly = 0) { logging.log(any(), any(), any()) }
            rejectNative = false
            broken = true
            (outcome(pass())?.cause as IllegalStateException).message shouldBe "broken ledger"
            verify(exactly = 1) { logging.log(Level.WARNING, "Farm field maintenance will retry: farm", any()) }
            broken = false
            outcome(pass()) shouldBe null
            runtime.region.world.getBlockAt(0, 65, 0).type shouldBe Material.WHEAT
            index.close()
        }
    }

    test("both maintenance paths preserve every uneven active ditch column including previously planted beds") {
        FarmAsyncHarness("MaintenanceDitch").use { h ->
            val world = h.paper.server.addSimpleWorld("ditch_maintenance")
            world.getChunkAt(0, 0).load()
            val layout = FarmDitchLayout.cells(12)
            val soils = layout.mapIndexed { index, cell ->
                world.getBlockAt(8 + cell.x, 64 + index % 5 - 2, 8 + cell.z).also { soil ->
                    soil.type = Material.FARMLAND
                    soil.getRelative(BlockFace.UP).type = Material.WHEAT
                    (1..cell.depth).forEach { soil.getRelative(BlockFace.DOWN, it).type = Material.STONE }
                }
            }
            val outside = world.getBlockAt(14, 64, 14).also {
                it.type = Material.FARMLAND
                it.getRelative(BlockFace.UP).type = Material.CARROTS
            }
            val ledger = FarmBlockLedger(h.plugin)
            ledger.replaceZoneIndex(world.getChunkAt(0, 0), "farm", soils + outside, emptyList(), emptyList())
            val positions = (soils + outside).map { FarmPlotPosition(world.name, it.x, it.y, it.z) }
            val prepared = positions.take(positions.size / 2)
            val settings = mockk<FarmZoneSettings>(relaxed = true) {
                every { id } returns "farm"
                every { crops } returns setOf("WHEAT", "CARROTS")
            }
            val runtime = FarmRuntime(settings, CuboidActivityRegion(world, "farm", CuboidBounds(0, 54, 0, 15, 72, 15)),
                emptyMap(), emptyList(), mockk(relaxed = true), FarmShiftState(
                    phase = FarmPhase.CARE, sequence = 12, placementSequence = 12,
                    careType = FarmCareType.DITCH_RESCUE, careGoal = 1,
                    careTargets = listOf(FarmCareTarget(0, FarmCareRole.ANIMAL, FarmPointPosition(world.name, 8.5, 64.0, 8.5))),
                    preparationPatch = prepared, preparationReleased = true,
                    tilledPlots = prepared.toSet(), plantedPlots = prepared.toSet(), preparationCrop = "WHEAT",
                ))
            val index = FarmBlockRegistry(h.plugin, ledger, tasks = h.tasks)
            index.addBeds("farm", positions)
            val ditch = FarmDitchRescueWorld(ledger, mockk(relaxed = true), ArcFarmsDebug({ false }) {})
            ditch.ensure(runtime)
            outside.type = Material.DIRT
            outside.getRelative(BlockFace.UP).type = Material.AIR
            val owner = FarmFieldMaintenance(ledger, index, h.tasks, mockk(relaxed = true), mockk(relaxed = true))

            repeat(2) { pass ->
                if (pass == 0) owner.maintain(runtime, false, emptySet()) else {
                    val pending = owner.maintainAsync(runtime, false, emptySet()) { true }
                    h.until { pending.isDone }
                    pending.join()
                }
                soils.forEach { soil ->
                    soil.type shouldBe Material.AIR
                    soil.getRelative(BlockFace.UP).type shouldBe Material.AIR
                }
                index.beds("farm").toSet() shouldBe positions.toSet()
                outside.type shouldBe Material.FARMLAND
                outside.getRelative(BlockFace.UP).type shouldBe Material.CARROTS
            }
            index.close()
        }
    }

    test("400 indexed beds retain exact native hydration crop repair and invalid bed removal") {
        FarmAsyncHarness("FieldMaintenance").use { h ->
            val fixture = maintenanceFixture(h)
            val world = fixture.runtime.region.world
            val legacyIndex = FarmBlockRegistry(h.plugin, fixture.ledger)
            legacyIndex.addBeds("farm", fixture.positions)
            fun snapshot() = fixture.positions.associateWith { position -> world.getBlockAt(position.x, position.y, position.z).let {
                it.blockData.asString to it.getRelative(BlockFace.UP).blockData.asString
            } }
            val before = snapshot()
            FarmFieldMaintenance(fixture.ledger, legacyIndex, h.tasks, mockk(relaxed = true), mockk(relaxed = true))
                .maintain(fixture.runtime, false, emptySet())
            val expected = snapshot()
            val expectedIndex = legacyIndex.beds("farm")
            for ((position, data) in before) world.getBlockAt(position.x, position.y, position.z).let {
                it.setBlockData(Bukkit.createBlockData(data.first), false)
                it.getRelative(BlockFace.UP).setBlockData(Bukkit.createBlockData(data.second), false)
            }
            val ledger = FarmBlockLedger(h.plugin)
            val index = FarmBlockRegistry(h.plugin, ledger, tasks = h.tasks)
            index.addBeds("farm", fixture.positions)
            val owner = FarmFieldMaintenance(ledger, index, h.tasks, mockk(relaxed = true), mockk(relaxed = true))
            val result = owner.maintainAsync(fixture.runtime, false, emptySet()) { true }
            owner.maintainAsync(fixture.runtime, false, emptySet()) { true } shouldBe result
            h.until { result.isDone }
            result.join()
            snapshot() shouldBe expected
            index.beds("farm") shouldBe expectedIndex
            (h.ticks > 1) shouldBe true
            (h.workerCalls.get() > 1) shouldBe true
            (h.maximumTickSteps <= 512) shouldBe true
            index.close(); legacyIndex.close()
        }
    }

    test("a new shift cancels delayed maintenance before it can repair stale positions") {
        FarmAsyncHarness("MaintenanceCancel").use { h ->
            val fixture = maintenanceFixture(h)
            val index = FarmBlockRegistry(h.plugin, fixture.ledger, tasks = h.tasks)
            index.addBeds("farm", fixture.positions)
            val owner = FarmFieldMaintenance(fixture.ledger, index, h.tasks, mockk(relaxed = true), mockk(relaxed = true))
            h.gate = CompletableFuture()
            val result = owner.maintainAsync(fixture.runtime, false, emptySet()) { true }
            fixture.runtime.state = fixture.runtime.state.copy(sequence = 9)
            h.gate!!.complete(Unit)
            h.until { result.isDone }
            result.isCompletedExceptionally shouldBe true
            fixture.runtime.region.world.getBlockAt(0, 65, 0).type shouldBe Material.AIR
            index.close()
        }
    }

    test("300 expired terrain effects restore their exact active crops without an extra hydration pass") {
        FarmAsyncHarness("MaintenanceExpiry").use { h ->
            val fixture = maintenanceFixture(h)
            val world = fixture.runtime.region.world
            val affected = fixture.positions.take(300).map { world.getBlockAt(it.x, it.y, it.z) }
            fixture.ledger.restoreOriginals(affected, clear = false)
            val expected = affected.map { it.blockData.asString to it.getRelative(BlockFace.UP).blockData.asString }
            fixture.ledger.beginTemporaryRemoval(affected, "farm", "test:terrain", 0L)
            affected.forEach { it.type = Material.AIR; it.getRelative(BlockFace.UP).type = Material.AIR }
            val registry = FarmBlockRegistry(h.plugin, fixture.ledger, tasks = h.tasks)
            registry.addBeds("farm", fixture.positions)
            // Execute the operation on Paper and deliver its result from a worker after the caller can chain it.
            val tasks = object : WorksiteTaskPort by h.tasks {
                override fun <T> callSync(token: RuntimeTaskSupervisor.Token, task: () -> T): CompletableFuture<T> =
                    h.tasks.callSync(token, task).thenCompose { value ->
                        val delivered = CompletableFuture<T>()
                        check(h.tasks.runLater(token, 1L) { h.tasks.compute { delivered.complete(value) } })
                        delivered
                    }
            }
            val owner = FarmFieldMaintenance(fixture.ledger, registry, tasks, mockk(relaxed = true), mockk(relaxed = true))
            val pending = owner.maintainAsync(fixture.runtime, false, emptySet()) { true }
            h.until { pending.isDone }
            pending.join()
            affected.map { it.blockData.asString to it.getRelative(BlockFace.UP).blockData.asString } shouldBe expected
            affected.all { fixture.ledger.record(it)?.temporaryMutation == null } shouldBe true
            affected.all { fixture.ledger.record(it)?.indexed == true } shouldBe true
            (h.maximumTickSteps <= 512) shouldBe true
            registry.close()
        }
    }
})

private data class MaintenanceFixture(val runtime: FarmRuntime, val positions: List<FarmPlotPosition>, val ledger: FarmBlockLedger)

private fun maintenanceFixture(h: FarmAsyncHarness, count: Int = 400): MaintenanceFixture {
    val world = h.paper.server.addSimpleWorld("maintenance")
    val lastChunk = (count - 1) / 256
    for (x in 0..lastChunk) world.getChunkAt(x, 0).load()
    val soils = (0 until count).map { i -> world.getBlockAt(i / 16, 64, i % 16).also {
        it.type = Material.FARMLAND
        it.getRelative(BlockFace.UP).type = if (i % 2 == 0) Material.WHEAT else Material.CARROTS
    } }
    val ledger = FarmBlockLedger(h.plugin)
    soils.groupBy { it.chunk }.forEach { (chunk, group) -> ledger.replaceZoneIndex(chunk, "farm", group, emptyList(), emptyList()) }
    soils.forEachIndexed { index, soil ->
        soil.type = Material.DIRT
        soil.getRelative(BlockFace.UP).type = if (index > 0 && index % 101 == 0) Material.STONE else Material.AIR
    }
    val zone = mockk<FarmZoneSettings>(relaxed = true) {
        every { id } returns "farm"
        every { crops } returns setOf("WHEAT", "CARROTS")
    }
    val runtime = FarmRuntime(zone, CuboidActivityRegion(world, "farm", CuboidBounds(0, 60, 0, 16 * lastChunk + 15, 70, 15)),
        emptyMap(), emptyList(), mockk(relaxed = true), FarmShiftState(phase = FarmPhase.HARVESTING, sequence = 3))
    return MaintenanceFixture(runtime, soils.map { FarmPlotPosition(world.name, it.x, it.y, it.z) }, ledger)
}
