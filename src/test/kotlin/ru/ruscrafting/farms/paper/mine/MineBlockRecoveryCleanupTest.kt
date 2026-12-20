package ru.ruscrafting.farms.paper.mine

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Material
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.domain.PendingMineBlock
import ru.ruscrafting.farms.paper.RuntimeTaskSupervisor
import ru.ruscrafting.farms.paper.WorksiteRuntimePort
import ru.ruscrafting.farms.paper.mine.recovery.MineBlockRecoveryController
import ru.ruscrafting.farms.paper.mine.recovery.MineIncidentBlockJournal
import ru.ruscrafting.farms.persistence.MineBlockJournal
import ru.ruscrafting.farms.persistence.MineRecoveryJournal
import java.util.concurrent.CompletableFuture
import java.util.logging.Level

class MineBlockRecoveryCleanupTest : FunSpec({
    test("failed startup closes an empty uninitialized queue without asking for a lifecycle token") {
        val port = immediateMinePort()
        val recovery = MineBlockRecoveryController(ImmediateMineJournal(), port, port, port) { 1_000L }
        port.stopRecoveryScope()
        repeat(2) { recovery.cleanup("plugin_close") }
        verify(exactly = 0) { port.lifecycleToken() }
    }

    test("shutdown only drains queued due blocks and a fresh controller recovers all remaining durable records") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("world")
            world.getChunkAt(0, 0).load()
            val root = paper.createSimplePlugin("MineRecoveryCleanup").dataFolder.toPath()
            fun withJournal(block: (MineBlockJournal) -> Unit) {
                val journal = MineBlockJournal(root)
                try { block(journal) } finally { journal.closeAsync().join() }
            }
            val queued = mineRecord(2)
            val late = mineRecord(3)
            val future = mineRecord(4).copy(restoreAt = 5_000L)
            fun material(record: PendingMineBlock) = world.getBlockAt(record.x, record.y, record.z).type
            withJournal { journal ->
                val port = immediateMinePort()
                val recovery = MineBlockRecoveryController(journal, port, port, port) { 1_000L }
                journal.prepareAll(listOf(queued, future)).join()
                recovery.activateLoadedState()
                journal.prepare(late).join()
                port.stopRecoveryScope()
                repeat(2) { recovery.cleanup("plugin_close") }
                material(queued) shouldBe Material.IRON_ORE
                material(late) shouldBe Material.AIR
                material(future) shouldBe Material.AIR
                journal.records().toSet() shouldBe setOf(late, future)
            }
            withJournal { journal ->
                journal.records().toSet() shouldBe setOf(late, future)
                val port = immediateMinePort()
                val recovery = MineBlockRecoveryController(journal, port, port, port) { 1_000L }
                recovery.activateLoadedState()
                recovery.processDue(1_000L) shouldBe 1
                material(late) shouldBe Material.IRON_ORE
                recovery.processDue(4_999L) shouldBe 0
                material(future) shouldBe Material.AIR
                recovery.processDue(5_000L) shouldBe 1
                material(future) shouldBe Material.IRON_ORE
                recovery.processDue(5_000L) shouldBe 0
            }
            withJournal { it.pendingCount() shouldBe 0 }
        }
    }

    test("service startup still captures due work before gameplay becomes operational") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("world")
            world.getChunkAt(0, 0).load()
            val port = immediateMinePort()
            every { port.isOperational() } returns false
            val recovery = MineBlockRecoveryController(ImmediateMineJournal(mineRecord(2)), port, port, port) { 1_000L }
            recovery.cleanup("service_start")
            world.getBlockAt(2, 64, 2).type shouldBe Material.IRON_ORE
            recovery.pendingCount shouldBe 0
        }
    }

    test("cave-in cleanup after recovery shutdown repairs loaded rubble and preserves unloaded intent") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("world")
            world.getChunkAt(0, 0).load()
            val rubble = world.getBlockAt(2, 64, 2).also { it.type = Material.COBBLESTONE }
            val loaded = PendingMineBlock("mine-incident:old_shafts:1:cave_in:0", "old_shafts", world.name,
                2, 64, 2, "AIR", "COBBLESTONE", "AIR", Long.MAX_VALUE)
            val waiting = loaded.copy(id = "mine-incident:old_shafts:1:cave_in:1", world = "other")
            val journal = ImmediateMineJournal(loaded, waiting)
            val port = immediateMinePort()
            val recovery = MineBlockRecoveryController(journal, port, port, port) { 1_000L }
            port.stopRecoveryScope()
            recovery.cleanup("plugin_close")
            MineIncidentBlockJournal(recovery).restore("old_shafts", 1L, "cave_in", 0L) shouldBe 2
            rubble.type shouldBe Material.AIR
            journal.records() shouldBe listOf(waiting)
            verify(exactly = 0) { port.lifecycleToken() }

            val other = paper.server.addSimpleWorld("other")
            other.getChunkAt(0, 0).load()
            val delayed = other.getBlockAt(2, 64, 2).also { it.type = Material.COBBLESTONE }
            val active = immediateMinePort()
            val restarted = MineBlockRecoveryController(journal, active, active, active) { 2_000L }
            MineIncidentBlockJournal(restarted).restoreOrphans(emptyList()) shouldBe 1
            delayed.type shouldBe Material.AIR
            journal.pendingCount() shouldBe 0
        }
    }

    test("cancelled preparation completes its caller without scheduling a new incident callback") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("world")
            world.getChunkAt(0, 0).load()
            val block = world.getBlockAt(2, 64, 2).also { it.type = Material.IRON_ORE }
            val port = immediateMinePort()
            every { port.runSync(any(), any()) } returns true
            val journal = ImmediateMineJournal()
            val recovery = MineBlockRecoveryController(journal, port, port, port) { 1_000L }
            val result = recovery.prepare(mineRecord(2), block, Material.IRON_ORE) { block.type = Material.AIR }
            val callback = result.thenApply { recovery.runOnMain { error("Stale incident callback") } }
            result.isDone shouldBe false
            port.stopRecoveryScope()
            recovery.cleanup("plugin_close")
            result.join() shouldBe false
            callback.join() shouldBe false
            block.type shouldBe Material.IRON_ORE
            journal.records() shouldBe listOf(mineRecord(2))
            verify(exactly = 1) { port.lifecycleToken() }
        }
    }

    test("failed removal on the writer thread retries only on a live queue and stays recoverable after shutdown") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("world")
            world.getChunkAt(0, 0).load()
            for ((index, boundary) in listOf("active", "reload", "plugin_close").withIndex()) {
                val record = mineRecord(index + 2)
                val stored = ImmediateMineJournal(record)
                val removal = CompletableFuture<Unit>()
                val journal = object : MineRecoveryJournal by stored {
                    override fun remove(recordId: String): CompletableFuture<Unit> =
                        if (removal.isDone) stored.remove(recordId) else removal
                }
                val port = immediateMinePort()
                val recovery = MineBlockRecoveryController(journal, port, port, port) { 1_000L }
                recovery.processDue() shouldBe 1
                val replacement = mockk<RuntimeTaskSupervisor.Token>()
                if (boundary == "plugin_close") {
                    port.stopRecoveryScope()
                    recovery.cleanup("plugin_close")
                } else if (boundary == "reload") {
                    recovery.beforeReload("config_reload")
                    every { port.lifecycleToken() } returns replacement
                    every { port.capture(replacement, any(), any()) } answers {
                        check(thirdArg<() -> Boolean>()())
                        CompletableFuture.completedFuture(Unit)
                    }
                    every { port.runSync(any(), any()) } returns false
                    recovery.activateLoadedState()
                }
                val failure = IllegalStateException("Simulated storage failure")
                CompletableFuture.runAsync { removal.completeExceptionally(failure) }.join()
                verify(exactly = 1) { port.log(Level.SEVERE, match { it.contains(record.id) }, failure) }
                verify(exactly = if (boundary == "reload") 2 else 1) { port.lifecycleToken() }
                verify(exactly = if (boundary == "plugin_close") 0 else 1) { port.runSync(any(), any()) }
                verify(exactly = 0) { port.runSync(replacement, any()) }
                stored.records() shouldBe listOf(record)
                val next = if (boundary == "plugin_close") {
                    val active = immediateMinePort()
                    MineBlockRecoveryController(journal, active, active, active) { 2_000L }
                } else {
                    if (boundary == "active") recovery.processDue(1_999L) shouldBe 0
                    recovery
                }
                next.processDue(2_000L) shouldBe 1
                stored.pendingCount() shouldBe 0
            }
        }
    }
})

private fun mineRecord(x: Int) = PendingMineBlock("mine:old_shafts:1:$x", "old_shafts", "world",
    x, 64, 2, "IRON_ORE", "AIR", "IRON_ORE", 1_000L)

private fun WorksiteRuntimePort.stopRecoveryScope() {
    val scope = RuntimeTaskSupervisor(TestTaskScheduler()).apply { activate(); cancelAll() }
    every { isOperational() } returns false
    every { lifecycleToken() } answers { scope.token() }
}
