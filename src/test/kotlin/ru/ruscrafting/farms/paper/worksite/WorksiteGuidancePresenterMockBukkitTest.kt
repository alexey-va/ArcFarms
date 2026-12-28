package ru.ruscrafting.farms.paper.worksite

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import org.bukkit.Color
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import java.util.UUID

class WorksiteGuidancePresenterMockBukkitTest : FunSpec({
    val playerId = UUID.fromString("00000000-0000-0000-0000-000000000001")
    val world = mockk<World>()
    val player = mockk<Player>()
    every { player.uniqueId } returns playerId
    every { player.isOnline } returns true
    every { player.gameMode } returns GameMode.SURVIVAL
    every { player.world } returns world
    every { player.location } returns Location(world, 0.0, 64.0, 0.0)

    test("a participant receives an immediate title plus a stalled reminder and only nearest loaded target per role") {
        val audience = mockk<WorksiteAudiencePort>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        val logRole = ObjectiveTargetRole("log")
        val cartRole = ObjectiveTargetRole("cart")
        val logColor = Color.fromRGB(80, 180, 90)
        val cartColor = Color.fromRGB(230, 160, 60)
        val view = WorksiteGuidanceView(
            runtimeKey = "lumber:sawmill",
            progressVersion = 7L,
            title = Component.text("Carry the log"),
            subtitle = Component.text("Follow the green column"),
            barName = Component.text("Felling 1/3"),
            barProgress = 1f / 3f,
            barColor = BossBar.Color.GREEN,
            targets = listOf(
                WorksiteGuidanceTarget("unloaded", logRole, Location(world, 1.0, 64.0, 0.0), logColor, loaded = false),
                WorksiteGuidanceTarget("near-log", logRole, Location(world, 2.0, 64.0, 0.0), logColor),
                WorksiteGuidanceTarget("far-log", logRole, Location(world, 9.0, 64.0, 0.0), logColor),
                WorksiteGuidanceTarget("cart", cartRole, Location(world, 0.0, 64.0, 3.0), cartColor),
            ),
        )
        val source = guidanceSource(player, view)
        val presenter = WorksiteGuidancePresenter(audience, access, source, stallMillis = 12_000L)

        presenter.updateHud(now = 1_000L)
        presenter.updateHud(now = 13_001L)

        verify(exactly = 2) { audience.showScreenTitle(player, view.title, view.subtitle) }
        verify(exactly = 2) {
            audience.updateBar(player, view.runtimeKey, view.barName, view.barProgress, view.barColor, any())
        }

        presenter.emitParticles()

        verify(exactly = 8) {
            audience.spawnGuidanceDust(player, match { it.blockX == 2 && it.blockZ == 0 }, logColor, 1.1f)
        }
        verify(exactly = 8) {
            audience.spawnGuidanceDust(player, match { it.blockX == 0 && it.blockZ == 3 }, cartColor, 1.1f)
        }
        verify(exactly = 0) {
            audience.spawnGuidanceDust(player, match { it.blockX == 1 || it.blockX == 9 }, any(), any())
        }
    }

    test("accepted progress produces a fresh title and restarts the reminder timer") {
        val audience = mockk<WorksiteAudiencePort>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        var view = basicView(progressVersion = 1L)
        val source = object : WorksiteGuidanceSource {
            override fun participants(): Collection<Player> = listOf(player)
            override fun view(playerId: UUID): WorksiteGuidanceView = view
        }
        val presenter = WorksiteGuidancePresenter(audience, access, source, stallMillis = 12_000L)

        presenter.updateHud(1_000L)
        view = basicView(progressVersion = 2L)
        presenter.updateHud(13_001L)
        presenter.updateHud(25_002L)

        verify(exactly = 3) { audience.showScreenTitle(player, view.title, view.subtitle) }
    }

    test("a presentation may request a tall high-contrast objective column") {
        val audience = mockk<WorksiteAudiencePort>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        val target = WorksiteGuidanceTarget(
            "mine-target", ObjectiveTargetRole("power_switch"), Location(world, 2.0, 64.0, 0.0),
            Color.fromRGB(255, 214, 72), particleSize = 1.65f, columnParticles = 18, columnStep = 0.45,
        )
        val presenter = WorksiteGuidancePresenter(
            audience, access, guidanceSource(player, basicView().copy(targets = listOf(target))),
        )

        presenter.emitParticles()

        verify(exactly = 18) { audience.spawnGuidanceDust(player, any(), target.color, 1.65f) }
        verify(exactly = 1) {
            audience.spawnGuidanceDust(player, match { it.y > 71.5 }, target.color, 1.65f)
        }
    }

    test("quiet mining updates HUD without repeating progress or idle titles") {
        val audience = mockk<WorksiteAudiencePort>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        var view = basicView().copy(quietProgress = true)
        val source = object : WorksiteGuidanceSource {
            override fun participants() = listOf(player)
            override fun view(playerId: UUID) = view
        }
        val presenter = WorksiteGuidancePresenter(audience, access, source)
        presenter.updateHud(1_000L)
        repeat(3) {
            view = view.copy(progressVersion = view.progressVersion + 1)
            presenter.updateHud(20_000L * (it + 1))
        }
        presenter.updateHud(100_000L)
        verify(exactly = 1) { audience.showScreenTitle(player, any<Component>(), any<Component>()) }
        view = view.copy(progressVersion = 10, subtitle = Component.text("New order"))
        presenter.updateHud(101_000L)
        verify(exactly = 2) { audience.showScreenTitle(player, any<Component>(), any<Component>()) }
    }

    test("incident announcement is not overwritten by HUD titles on entry progress or reminders") {
        val audience = mockk<WorksiteAudiencePort>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        var view = basicView().copy(screenTitles = false)
        val source = object : WorksiteGuidanceSource {
            override fun participants() = listOf(player)
            override fun view(playerId: UUID) = view
        }
        val presenter = WorksiteGuidancePresenter(audience, access, source)
        presenter.updateHud(1_000L)
        view = view.copy(progressVersion = 2, subtitle = Component.text("Next physical action"))
        presenter.updateHud(2_000L)
        presenter.updateHud(120_000L)
        verify(exactly = 0) { audience.showScreenTitle(player, any<Component>(), any<Component>()) }
        verify(exactly = 3) { audience.updateSidebar(player, any(), any(), any()) }
    }

    test("resuming a phase after a silent incident view does not overwrite its announcement") {
        val audience = mockk<WorksiteAudiencePort>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        var view = basicView().copy(screenTitles = false)
        val source = object : WorksiteGuidanceSource {
            override fun participants() = listOf(player)
            override fun view(playerId: UUID) = view
        }
        val presenter = WorksiteGuidancePresenter(audience, access, source)

        presenter.updateHud(1_000L)
        view = view.copy(progressVersion = 2L, screenTitles = true, subtitle = Component.text("Mine order"))
        presenter.updateHud(2_000L)

        verify(exactly = 0) { audience.showScreenTitle(player, any<Component>(), any<Component>()) }
    }

    test("a new runtime still receives its initial title after a silent view from another runtime") {
        val audience = mockk<WorksiteAudiencePort>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        var view = basicView().copy(screenTitles = false)
        val source = object : WorksiteGuidanceSource {
            override fun participants() = listOf(player)
            override fun view(playerId: UUID) = view
        }
        val presenter = WorksiteGuidancePresenter(audience, access, source)

        presenter.updateHud(1_000L)
        view = view.copy(runtimeKey = "mine:other", progressVersion = 2L, screenTitles = true)
        presenter.updateHud(2_000L)

        verify(exactly = 1) { audience.showScreenTitle(player, view.title, view.subtitle) }
    }

    test("spectators and admins editing or inspecting receive neither HUD nor markers") {
        val audience = mockk<WorksiteAudiencePort>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        val viewer = mockk<Player> {
            every { uniqueId } returns playerId
            every { isOnline } returns true
            every { gameMode } returns GameMode.SPECTATOR
        }
        val source = mockk<WorksiteGuidanceSource>()
        every { source.participants() } returns listOf(viewer)
        val presenter = WorksiteGuidancePresenter(audience, access, source)
        fun checkExcluded() {
            presenter.updateHud(1_000L)
            presenter.emitParticles()
            presenter.sessionCount shouldBe 0
        }
        checkExcluded()
        every { viewer.gameMode } returns GameMode.SURVIVAL
        every { access.isAdminEditing(viewer) } returns true
        checkExcluded()
        every { access.isAdminEditing(viewer) } returns false
        every { access.isAdminInspecting(viewer) } returns true
        checkExcluded()
        verify(exactly = 0) { source.view(playerId); source.particleTargets(viewer) }
        verify(exactly = 0) { audience.updateSidebar(viewer, any(), any(), any()) }
    }

    test("a personal route announces entry and changes once without repeating moving targets or counters") {
        val audience = mockk<WorksiteAudiencePort>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        var view = basicView().copy(quietProgress = true, announcementKey = "1:lift:middle")
        var visitors = listOf(player)
        val source = object : WorksiteGuidanceSource {
            override fun participants() = visitors
            override fun view(playerId: UUID) = view
        }
        val presenter = WorksiteGuidancePresenter(audience, access, source)
        presenter.updateHud(1_000L)
        view = view.copy(subtitle = Component.text("Still travelling"), progressVersion = 2L)
        presenter.updateHud(20_000L)
        view = view.copy(announcementKey = "1:winch", subtitle = Component.text("Take the rope"))
        presenter.updateHud(21_000L)
        view = view.copy(subtitle = Component.text("Pull 35%"), progressVersion = 3L)
        presenter.updateHud(22_000L)
        verify(exactly = 2) { audience.showScreenTitle(player, any<Component>(), any<Component>()) }
        visitors = emptyList()
        presenter.updateHud(23_000L)
        presenter.sessionCount shouldBe 0
        visitors = listOf(player)
        every { audience.isScreenTitleActive(player) } returns true
        presenter.updateHud(24_000L)
        every { audience.isScreenTitleActive(player) } returns false
        view = view.copy(subtitle = Component.text("Pull 70%"))
        presenter.updateHud(25_000L)
        verify(exactly = 1) { audience.showScreenTitle(player, view.title, Component.text("Pull 70%")) }
        view = view.copy(screenTitles = false, announcementKey = "1:cooldown")
        presenter.updateHud(60_000L)
        verify(exactly = 3) { audience.showScreenTitle(player, any<Component>(), any<Component>()) }
    }

    test("a shared packet arrow replaces dust and releases only the departing viewer") {
        MockBukkitTestRuntime.open().use { paper ->
            val mine = paper.server.addSimpleWorld("shaft")
            val first = paper.server.addPlayer("Scout")
            val second = paper.server.addPlayer("Miner")
            listOf(first, second).forEach { it.teleport(Location(mine, 2.5, 65.0, 3.5)) }
            val displays = mockk<PaperPacketDisplays>()
            val parts = mutableListOf<PacketBlockDisplay>()
            every { displays.spawnBlock(any(), any()) } answers {
                firstArg<Location>() shouldBe Location(mine, 5.5, 67.4, 8.5)
                mockk<PacketBlockDisplay>(relaxed = true) { every { isValid } returns true }.also(parts::add)
            }
            val audience = mockk<WorksiteAudiencePort>(relaxed = true)
            val access = mockk<WorksiteAccessPort>(relaxed = true)
            var target = WorksiteGuidanceTarget("lift", ObjectiveTargetRole("lift_panel"),
                Location(mine, 5.5, 65.0, 8.5), Color.AQUA, arrowTip = Location(mine, 5.5, 67.4, 8.5, 90f, 20f))
            val source = object : WorksiteGuidanceSource {
                override fun participants() = listOf(first, second)
                override fun view(playerId: UUID) = basicView().copy(targets = listOf(target))
            }
            val presenter = WorksiteGuidancePresenter(audience, access, source, displays = displays)
            repeat(3) { presenter.emitParticles() }
            parts.size shouldBe 3
            presenter.releasePlayer(first)
            parts.forEach { part ->
                verify(exactly = 1) { part.showTo(first.uniqueId); part.showTo(second.uniqueId); part.hideFrom(first.uniqueId) }
                verify(exactly = 0) { part.hideFrom(second.uniqueId); part.remove() }
            }
            verify(exactly = 0) { audience.spawnGuidanceDust(any(), any(), any(), any()) }
            target = target.copy(arrowScale = .62f)
            repeat(2) { presenter.emitParticles() }
            parts.size shouldBe 6
            parts.take(3).forEach { old -> verify(exactly = 1) { old.remove() } }
            verify { parts[3].transformation = match { it.scale.y == 1.15f * .62f } }
            presenter.clear()
            parts.forEach { part -> verify(exactly = 1) { part.remove() } }
        }
    }

    test("release forgets the session and removes every player worksite bar") {
        val audience = mockk<WorksiteAudiencePort>(relaxed = true)
        val access = mockk<WorksiteAccessPort>(relaxed = true)
        val presenter = WorksiteGuidancePresenter(audience, access, guidanceSource(player, basicView()), 12_000L)

        presenter.updateHud(1_000L)
        presenter.sessionCount shouldBe 1
        presenter.releasePlayer(player)

        presenter.sessionCount shouldBe 0
        verify(exactly = 1) { audience.removePlayerBars(player) }
    }
})

private fun guidanceSource(player: Player, view: WorksiteGuidanceView): WorksiteGuidanceSource =
    object : WorksiteGuidanceSource {
        override fun participants(): Collection<Player> = listOf(player)
        override fun view(playerId: UUID): WorksiteGuidanceView = view
    }

private fun basicView(progressVersion: Long = 1L): WorksiteGuidanceView = WorksiteGuidanceView(
    runtimeKey = "mine:deep",
    progressVersion = progressVersion,
    title = Component.text("Mine the marked ore"),
    subtitle = Component.text("Follow the column"),
    barName = Component.text("Mining 0/4"),
    barProgress = 0f,
    barColor = BossBar.Color.PURPLE,
)
