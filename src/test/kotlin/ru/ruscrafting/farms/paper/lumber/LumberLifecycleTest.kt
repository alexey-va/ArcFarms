package ru.ruscrafting.farms.paper.lumber

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.entity.Player
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.LumbermillSettings
import ru.ruscrafting.farms.paper.RuntimeTaskSupervisor
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import java.util.concurrent.CompletableFuture

class LumberLifecycleTest : FunSpec({
    test("the first lumber viewer starts rendering after idle startup and reload recreates live scene owners") {
        MockBukkitTestRuntime.open().use { paper ->
            val rules = LumbermillSettings()
            val world = paper.server.addSimpleWorld(rules.world)
            val plugin = paper.createSimplePlugin("LumberLifecycle")
            val groups = mutableListOf<PacketDisplayAudienceGroup>()
            val viewerAllowed = slot<(Player) -> Boolean>()
            val displays = mockk<PaperPacketDisplays>(relaxed = true) {
                every { createAudienceGroup(capture(viewerAllowed)) } answers { mockk<PacketDisplayAudienceGroup>(relaxed = true).also(groups::add) }
            }
            val token = mockk<RuntimeTaskSupervisor.Token>()
            val tasks = mockk<WorksiteTaskPort>(relaxed = true) {
                every { lifecycleToken() } returns token
                every { runSync(token, any()) } answers { secondArg<() -> Unit>().invoke(); true }
            }
            val storage = mockk<WorksiteStatePort>(relaxed = true) {
                every { persistAsync() } returns CompletableFuture.completedFuture(Unit)
            }
            val module = LumbermillVersionedModule(plugin, "spawn", displays, rules,
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), storage, tasks, mockk(relaxed = true), { 1000L })
            module.rebuild(rules, emptyMap())
            module.cleanup("service_start")
            module.activateLoadedState()
            repeat(3) { module.updateVisuals() }
            verify(exactly = 0) { displays.spawnBlock(any(), any()) }
            val player = paper.addPlayer("LumberWorker").apply {
                addAttachment(plugin, LumbermillSettings.BETA_PERMISSION, true)
                teleport(Location(world, 139.5, 73.0, 202.5))
            }
            module.tickFast()
            module.updateVisuals()
            verify(atLeast = 1) { displays.spawnBlock(any(), any()) }
            viewerAllowed.captured(player) shouldBe true
            val retained = module.states()
            module.beforeReload("reload")
            module.reconfigure(rules, retained)
            module.activateLoadedState()
            module.tickFast()
            module.updateVisuals()
            viewerAllowed.captured(player) shouldBe true
            module.states().keys shouldBe retained.keys
            world.entities.filterNot { it == player } shouldBe emptyList()
            module.cleanup("shutdown")
            module.cleanup("shutdown_again")
            groups.size shouldBe 4
            groups.forEach { group -> verify(exactly = 1) { group.close() } }
        }
    }
})
