package ru.ruscrafting.farms.paper

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.paper.worksite.WorksiteAdminHandler
import ru.ruscrafting.farms.paper.worksite.WorksiteAdminRegistry

class ArcFarmsCompletionTest : FunSpec({
    test("completion preserves argument routing order permissions and case insensitive prefixes") {
        val mine = mockk<WorksiteAdminHandler> {
            every { kind } returns ActivityKind.MINE
            every { zoneIds() } returns listOf("OldMine")
            every { incidentIds() } returns listOf("collapse", "gas")
        }
        val service = mockk<ArcFarmsService> {
            every { farmZoneIds() } returns listOf("FarmAlpha", "FarmBeta")
            every { farmOrderIds("FarmAlpha") } returns listOf("wheat", "carrot")
            every { adminFarmRouteNames("FarmAlpha") } returns listOf("main", "market")
            every { mineZoneIds() } returns listOf("OldMine")
            every { mineIncidentIds() } returns listOf("collapse", "gas")
            every { minePointKinds() } returns listOf("working_1", "working_2", "ore_input", "ore_crusher")
            every { worksiteAdmins } returns WorksiteAdminRegistry(listOf(mine))
        }
        val sender = mockk<Player> {
            every { isOnline } returns true
            every { hasPermission("arcfarms.admin") } returns true
            every { hasPermission("arcfarms.bypass") } returns false
        }
        val command = mockk<Command>()
        val handler = ArcFarmsCommand(service, mockk<ArcFarmsLocale>(), mockk<ArcFarmsMenu>()) { java.util.concurrent.CompletableFuture.completedFuture(Unit) }
        val cases = listOf(
            emptyList<String>() to emptyList(),
            listOf("") to listOf("status", "top", "travel", "expedition", "reload", "admin"),
            listOf("ExP") to listOf("expedition"),
            listOf("expedition", "") to emptyList(),
            listOf("TrAvEl", "M") to listOf("mine"),
            listOf("top", "") to listOf("farm", "lumber", "mine"),
            listOf("unknown", "") to emptyList(),
            listOf("admin", "WORK") to listOf("worksite"),
            listOf("debug", "FaRmB") to emptyList(),
            listOf("admin", "qa", "FaRmB") to listOf("FarmBeta"),
            listOf("ADMIN", "point", "FARM") to listOf("FarmAlpha", "FarmBeta"),
            listOf("admin", "point", "OldMine", "g") to emptyList(),
            listOf("admin", "point", "OldMine", "WORK") to listOf("working_1", "working_2"),
            listOf("admin", "point", "OldMine", "ore_") to listOf("ore_input", "ore_crusher"),
            listOf("admin", "event", "") to listOf("FarmAlpha", "FarmBeta", "OldMine", "help"),
            listOf("admin", "expeditions", "f") to listOf("factory"),
            listOf("admin", "expeditions", "factory", "") to listOf("OldMine"),
            listOf("admin", "expeditions", "factory", "OldMine", "c") to listOf("crane", "cooling"),
            listOf("admin", "expeditions", "status", "") to emptyList(),
            listOf("admin", "expeditions", "unknown", "") to emptyList(),
            listOf("admin", "expeditions", "help", "") to emptyList(),
            listOf("admin", "expeditions", "rebuild", "D") to listOf("drilling_ark", "dead_factory"),
            listOf("admin", "reset-farm", "he") to listOf("help"),
            listOf("admin", "edit", "") to listOf("help"),
            listOf("admin", "worksite", "") to listOf("lumber", "mine", "help"),
            listOf("admin", "worksite", "MiNe", "O") to listOf("OldMine"),
            listOf("admin", "worksite", "invalid", "") to listOf("help"),
            listOf("admin", "point", "FarmAlpha", "processing-input") to
                listOf("processing-input", "processing-input-2", "processing-input-3", "processing-input-4"),
            listOf("admin", "event", "FarmAlpha", "TOR") to listOf("tornado"),
            listOf("admin", "event", "OldMine", "G") to listOf("gas"),
            listOf("admin", "stage", "FarmAlpha", "PRE") to listOf("preparation"),
            listOf("admin", "route", "FarmAlpha", "") to listOf("start", "finish", "cancel", "status", "clear", "help"),
            listOf("admin", "blockreset", "FarmAlpha", "") to listOf("status", "help"),
            listOf("admin", "backup", "FarmAlpha", "") to listOf("save", "list", "status", "restore", "help"),
            listOf("admin", "next", "FarmAlpha", "") to listOf("help"),
            listOf("admin", "qa", "FarmAlpha", "contract", "C") to listOf("carrot"),
            listOf("admin", "qa", "FarmAlpha", "give", "") to listOf("tool", "seeds", "water", "archery"),
            listOf("admin", "route", "FarmAlpha", "REMOVE", "MA") to listOf("main", "market"),
            listOf("admin", "point", "FarmAlpha", "tool", "") to listOf("clear", "remove", "help"),
            listOf("admin", "backup", "FarmAlpha", "restore", "") to listOf("help"),
            listOf("admin", "worksite", "mine", "OldMine", "") to listOf("status", "start", "incident", "reindex", "help"),
            listOf("admin", "worksite", "mine", "OldMine", "incident", "G") to listOf("gas"),
            listOf("admin", "worksite", "mine", "OldMine", "reindex", "") to listOf("start", "tick", "cancel"),
            listOf("admin", "worksite", "invalid", "OldMine", "incident", "") to emptyList(),
            listOf("admin", "worksite", "invalid", "OldMine", "") to emptyList(),
            listOf("admin", "worksite", "farm", "FarmAlpha", "") to emptyList(),
            listOf("admin", "point", "help", "") to emptyList(),
            listOf("admin", "route", "FarmAlpha", "help", "") to emptyList(),
            listOf("admin", "point", "FarmAlpha", "tool", "clear", "extra", "") to emptyList(),
            listOf("admin", "points", "") to emptyList(),
        )
        cases.forEach { (args, expected) ->
            withClue(args) { handler.onTabComplete(sender, command, "arcfarms", args.toTypedArray()) shouldBe expected }
        }

        // An arbitrary non-player sender with the permission is not the trusted console.
        val other = mockk<CommandSender> { every { hasPermission("arcfarms.admin") } returns true }
        handler.onTabComplete(other, command, "arcfarms", arrayOf("deb")) shouldBe emptyList()
        handler.onTabComplete(other, command, "arcfarms", arrayOf("debug", "")) shouldBe emptyList()
        every { sender.hasPermission("arcfarms.admin") } returns false
        handler.onTabComplete(sender, command, "arcfarms", arrayOf("")) shouldBe listOf("status", "top", "travel", "expedition")
        cases.filter { it.first.firstOrNull()?.lowercase() in setOf("admin", "debug") }.forEach { (args, _) ->
            withClue(args) { handler.onTabComplete(sender, command, "arcfarms", args.toTypedArray()) shouldBe emptyList() }
        }
        verify(exactly = 0) { service.reportCommandFailure(any(), any(), any()) }
    }
})
