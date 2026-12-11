package ru.ruscrafting.farms.paper.lumber

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.entity.Player
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.LumbermillSettings
import ru.ruscrafting.farms.paper.RuntimeTaskSupervisor
import ru.ruscrafting.farms.paper.lumber.sawmill.SawmillDisplayRecording
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import java.util.concurrent.CompletableFuture

class LumberLifecycleTest : FunSpec({
    test("only admitted viewers start the scene and the last departure releases its handles before reentry or reload") {
        MockBukkitTestRuntime.open().use { paper ->
            val rules = LumbermillSettings()
            val world = paper.server.addSimpleWorld(rules.world)
            val outside = paper.server.addSimpleWorld("outside_lumber")
            val plugin = paper.createSimplePlugin("LumberLifecycle")
            val groups = mutableListOf<PacketDisplayAudienceGroup>()
            val viewerAllowed = slot<(Player) -> Boolean>()
            val recording = SawmillDisplayRecording()
            val displays = recording.displays
            every { displays.createAudienceGroup(capture(viewerAllowed)) } answers {
                mockk<PacketDisplayAudienceGroup>(relaxed = true).also(groups::add)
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
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), storage, tasks, mockk(relaxed = true), { 1000L }, mockk(relaxed = true))
            module.rebuild(rules, emptyMap())
            module.cleanup("service_start")
            module.activateLoadedState()
            repeat(3) { module.updateVisuals() }
            val player = paper.addPlayer("LumberWorker")
            fun visit(at: Location) {
                player.teleport(at)
                module.tickFast()
                module.updateVisuals()
            }
            val site = Location(world, 139.5, 73.0, 202.5)
            visit(site)
            viewerAllowed.captured(player) shouldBe false
            player.addAttachment(plugin, LumbermillSettings.PERMISSION, true)
            player.gameMode = GameMode.SPECTATOR
            visit(site)
            viewerAllowed.captured(player) shouldBe false
            player.gameMode = GameMode.SURVIVAL
            val away = Location(outside, 0.0, 73.0, 0.0)
            visit(away)
            visit(Location(world, 0.0, 73.0, 0.0))
            repeat(3) { module.updateVisuals() }
            recording.handles shouldBe emptyList()

            visit(site)
            viewerAllowed.captured(player) shouldBe true
            val first = recording.handles.toList()
            first.isNotEmpty() shouldBe true
            val coworker = paper.addPlayer("LumberCoworker").apply {
                addAttachment(plugin, LumbermillSettings.PERMISSION, true)
                teleport(site)
            }
            module.tickFast()
            module.updateVisuals()
            visit(away)
            viewerAllowed.captured(player) shouldBe false
            viewerAllowed.captured(coworker) shouldBe true
            recording.handles shouldBe first
            coworker.teleport(away)
            module.tickFast()
            repeat(3) { module.updateVisuals() }
            recording.handles shouldBe first
            first.forEach { handle -> verify(exactly = 1) { handle.remove() } }

            visit(site)
            viewerAllowed.captured(player) shouldBe true
            recording.handles.size shouldBe first.size * 2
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
