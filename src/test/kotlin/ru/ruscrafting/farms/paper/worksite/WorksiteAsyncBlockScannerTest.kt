package ru.ruscrafting.farms.paper.worksite

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Material
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.RuntimeTaskSupervisor
import java.util.concurrent.CompletableFuture

class WorksiteAsyncBlockScannerTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    beforeEach { paper = MockBukkitTestRuntime.open() }
    afterEach { paper.close() }

    for (stale in listOf(false, true)) test("captures chunks in bounded slices and plans only while current stale=$stale") {
        val world = paper.server.addSimpleWorld("world")
        val positions = (0..2).map { chunkX ->
            world.getChunkAt(chunkX, 0)
            WorksitePosition("world", chunkX * 16 + 1, 64, 1).also { position ->
                world.getBlockAt(position.x, position.y, position.z).type = Material.STONE
            }
        }
        val missing = WorksitePosition("world", 9 * 16, 64, 0)
        val requested = positions + missing
        val delayed = ArrayDeque<() -> Unit>()
        val token = mockk<RuntimeTaskSupervisor.Token>()
        var asyncCalls = 0
        var onWorker = false
        var current = true
        val tasks = mockk<WorksiteTaskPort>(relaxed = true) {
            every { lifecycleToken() } returns token
            every { capture(token, any(), any()) } answers {
                val current = secondArg<() -> Boolean>()
                val step = thirdArg<() -> Boolean>()
                val result = CompletableFuture<Unit>()
                fun slice() {
                    if (!current()) result.cancel(false)
                    else if (step()) result.complete(Unit)
                    else delayed.addLast(::slice)
                }
                delayed.addLast(::slice)
                result
            }
            every { runAsync(token, any()) } answers {
                asyncCalls++
                if (asyncCalls == 2) {
                    val first = positions.first()
                    world.getBlockAt(first.x, first.y, first.z).type = Material.DIRT
                }
                onWorker = true
                try { secondArg<() -> Unit>().invoke() } finally { onWorker = false }
                true
            }
            every { runSync(token, any()) } answers {
                val previous = onWorker
                onWorker = false
                try { secondArg<() -> Unit>().invoke() } finally { onWorker = previous }
                true
            }
        }
        var result: Result<List<Material?>>? = null
        val scanner = WorksiteAsyncBlockScanner(tasks)

        scanner.submit(
            world = world,
            chunkCoordinates = (requested + positions.first()).map { WorksiteChunkCoordinate(it.x shr 4, it.z shr 4) },
            stillValid = { current },
            plan = { snapshot -> onWorker shouldBe true; requested.map(snapshot::type) },
            complete = { result = it },
        ) shouldBe true

        var captureSlices = 0
        while (delayed.isNotEmpty()) {
            captureSlices++
            delayed.removeFirst().invoke()
            if (stale) current = false
        }

        world.isChunkLoaded(missing.x shr 4, missing.z shr 4) shouldBe false
        if (stale) {
            captureSlices shouldBe 2
            asyncCalls shouldBe 1
            result shouldBe null
        } else {
            captureSlices shouldBe 4
            asyncCalls shouldBe 2
            result!!.getOrThrow().shouldContainExactly(Material.STONE, Material.STONE, Material.STONE, null)
        }
    }

    test("visits all 1156 coordinates for a 512 by 512 forest with padding") {
        val world = paper.server.addSimpleWorld("world")
        val coordinates = (-1..32).flatMap { x -> (-1..32).map { z -> WorksiteChunkCoordinate(x, z) } }
        val edge = WorksitePosition(world.name, 32 * 16 + 1, 64, 32 * 16 + 1)
        world.getChunkAt(32, 32)
        world.getBlockAt(edge.x, edge.y, edge.z).type = Material.DIAMOND_ORE
        val token = mockk<RuntimeTaskSupervisor.Token>()
        val tasks = mockk<WorksiteTaskPort> {
            every { lifecycleToken() } returns token
            every { runAsync(token, any()) } answers { secondArg<() -> Unit>().invoke(); true }
            every { runSync(token, any()) } answers { secondArg<() -> Unit>().invoke(); true }
            every { capture(token, any(), any()) } answers {
                val step = thirdArg<() -> Boolean>()
                for (index in coordinates.indices) step() shouldBe (index == coordinates.lastIndex)
                CompletableFuture.completedFuture(Unit)
            }
        }
        var result: Result<Material?>? = null
        WorksiteAsyncBlockScanner(tasks).submit(
            world = world,
            chunkCoordinates = coordinates,
            stillValid = { true },
            plan = { it.type(edge) },
            complete = { result = it },
        ) shouldBe true
        requireNotNull(result).getOrThrow() shouldBe Material.DIAMOND_ORE
    }
})
