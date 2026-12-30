package ru.ruscrafting.farms.paper.farm.leaderboard

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Location
import org.bukkit.entity.TextDisplay
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.menu.DialogTextLayout
import ru.ruscrafting.farms.config.FarmLeaderboardSettings
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.ActivityStatsIndex
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.MockBukkitFarmBlockDataDecoder
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmBoardRuntimeTest : FunSpec({
    val plain = PlainTextComponentSerializer.plainText()

    test("top five and weekly results share handles, refresh on the clock and never persist entities") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            var now = 0L
            var week = 0L
            val stats = ActivityStatsIndex(currentWeekStartEpochDay = { week })
            val players = (1..6).map { f.paper.addPlayer("Farmer$it").uniqueId }
            players.forEachIndexed { index, id -> stats.contribute(id, ActivityKind.FARM, (index + 1) * 1000) }
            week = 7L
            stats.contribute(players[0], ActivityKind.FARM, 12)
            stats.contribute(players[1], ActivityKind.FARM, 3)
            stats.contribute(players[5], ActivityKind.MINE, 100000)

            val displays = mockk<PaperPacketDisplays>(relaxed = true)
            val handles = mutableListOf<PacketDisplay>()
            val captions = mutableListOf<String>()
            fun prepare(handle: PacketDisplay, at: Location) {
                val id = handles.size + 1
                every { handle.entityId } returns id
                every { handle.isValid } returns true
                every { handle.location } returns at
                handles += handle
            }
            every { displays.spawnBlock(any(), any()) } answers {
                mockk<PacketBlockDisplay>(relaxed = true).also { prepare(it, firstArg()) }
            }
            every { displays.spawnText(any(), any()) } answers {
                mockk<PacketTextDisplay>(relaxed = true).also { handle ->
                    prepare(handle, firstArg())
                    every { handle.text(any()) } answers { captions.add(plain.serialize(firstArg<Component>())); Unit }
                }
            }

            val at = Location(f.world, 20.7, 64.0, 20.57)
            val before = f.world.entities.toSet()
            val board = FarmBoard(displays, stats, f.locale, MockBukkitFarmBlockDataDecoder, { now }, at)
            handles.size shouldBe 0
            board.refresh()
            captions.count { it == "Farmer6\nFarmer5\nFarmer4\nFarmer3\nFarmer2" } shouldBe 2
            captions.count { it == "6 000\n5 000\n4 000\n3 000\n2 003" } shouldBe 2
            val count = handles.size
            count shouldBe FarmBoardGeometry.parts.size + 10
            captions.clear()
            stats.contribute(players[5], ActivityKind.FARM, 7)
            now = 4_999L
            board.refresh()
            captions shouldBe emptyList()
            now++
            board.refresh()
            captions.size shouldBe 2
            captions.first().startsWith("6 007\n") shouldBe true
            now = 10_000L
            board.refresh()
            captions.count { it == "Farmer1\nFarmer6\nFarmer2" } shouldBe 2
            handles.size shouldBe count
            captions.clear()
            week = 14L
            now = 15_000L
            board.refresh()
            captions.size shouldBe 2
            captions.none { it.isBlank() || it.contains("Farmer") } shouldBe true
            now = 20_000L
            board.refresh()
            captions.count { it.startsWith("Farmer6\n") } shouldBe 2
            board.close()
            board.close()
            handles.forEach { verify(exactly = 1) { it.remove() } }
            verify(exactly = 0) { displays.close() }
            f.world.entities.toSet() shouldBe before
        } }
    }

    test("both faces align wide names, long scores and short weekly results inside the timber") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val at = Location(f.world, 1.5, 65.0, 1.5)
            val lettering = FarmBoardLettering(f.locale)
            val rows = listOf(FarmBoardEntry("W".repeat(16), 1_234_567), FarmBoardEntry("Ii", 5))
            val parts = lettering.render(at, FarmBoardPage(true, rows))
            parts.size shouldBe 10
            for (side in listOf(-1, 1)) {
                val names = parts.single { it.key == "name-$side" }
                val points = parts.single { it.key == "score-$side" }
                names.textStyle.alignment shouldBe TextDisplay.TextAlignment.LEFT
                points.textStyle.alignment shouldBe TextDisplay.TextAlignment.RIGHT
                plain.serialize(names.text) shouldBe "WWWWWWWWWWWWWWWW\nIi"
                plain.serialize(points.text) shouldBe "1 234 567\n5"
                val n = names.pose.transformation()
                val p = points.pose.transformation()
                n.translation.z shouldBe side * .156f
                n.translation.y shouldBe p.translation.y
                val right = side * n.translation.x + (1f + requireNotNull(DialogTextLayout.naturalWidth(names.text)) / 2f) * n.scale.x * .025f
                val left = side * p.translation.x + (1f - requireNotNull(DialogTextLayout.naturalWidth(points.text)) / 2f) * p.scale.x * .025f
                (left - right >= .08f) shouldBe true
            }
            val empty = lettering.render(at, FarmBoardPage(true, emptyList()))
            empty.size shouldBe 6
            empty.none { it.key.startsWith("rank") || it.key.startsWith("score") } shouldBe true
        } }
    }

    test("an opt-in board can be removed on reconfiguration without closing the common owner") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val displays = mockk<PaperPacketDisplays>(relaxed = true)
            val boards = FarmBoards(displays, ActivityStatsIndex(), f.locale, MockBukkitFarmBlockDataDecoder) { 0L }
            val runtime = f.runtime(FarmShiftState())
            boards.activate(listOf(runtime))
            runtime.settings = runtime.settings.copy(leaderboard = FarmLeaderboardSettings(20.7, 64.0, 20.57))
            boards.activate(listOf(runtime))
            runtime.settings = runtime.settings.copy(leaderboard = null)
            boards.activate(listOf(runtime))
            boards.close()
            boards.close()
            verify(exactly = 0) { displays.close() }
            verify(exactly = 0) { displays.spawnBlock(any(), any()) }
        } }
    }
})
