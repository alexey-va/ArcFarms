package ru.ruscrafting.farms.paper.farm.presentation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.GameMode
import org.bukkit.entity.Player
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmProcessingStage
import ru.ruscrafting.farms.domain.FarmProcessingState
import ru.ruscrafting.farms.domain.FarmSeederStage
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.domain.FarmTornadoState
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmScoreboardPort
import ru.ruscrafting.farms.paper.FarmScoreboardRenderer
import ru.ruscrafting.farms.paper.FarmScoreboardView
import ru.ruscrafting.farms.paper.PaperWorksiteAdapter
import ru.ruscrafting.farms.paper.farm.care.FarmCareController
import ru.ruscrafting.farms.paper.farm.care.FarmSeederRole
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerReleaseReason
import java.util.concurrent.CompletableFuture

class FarmActivityTitlesMockBukkitTest : FunSpec({
    test("late arrival sees the actual giant crop once, including a direct login and a quick boundary recrossing") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val present = f.paper.addPlayer("AtStart")
            val visitor = f.paper.addPlayer("Newcomer").apply { gameMode = GameMode.CREATIVE }
            val runtime = f.runtime(giantCrop())
            var now = 10_000L
            var onFarm = listOf(present, visitor)
            every { f.port.players(any()) } answers { onFarm }
            val hud = f.farmHud { now }
            val titles = f.recordTitles()
            hud.activityAnnounced(present, runtime)
            hud.update(listOf(runtime))
            hud.enter(visitor, runtime)
            runtime.state = runtime.state.copy(incidentProgress = 13)
            repeat(15) { now += 1_000L; hud.update(listOf(runtime)) }
            onFarm = listOf(present)
            now += 1_000L
            hud.update(listOf(runtime))
            hud.enter(visitor, runtime)
            titles shouldBe listOf("Newcomer" to ("Тыква-гигант" to "Разбейте все блоки ЛКМ или ПКМ"))

            runtime.state = giantCrop().copy(placementSequence = 2, specialIncident = FarmSpecialIncidentState(crop = "MELON"))
            hud.enter(visitor, runtime)
            titles.last().second.first shouldBe "Арбуз-гигант"
            now += f.settings.taskTitleCooldownMillis + 1
            hud.update(emptyList())
            hud.enter(visitor, runtime)
            titles.size shouldBe 3
            listOf(FarmPhase.COOLDOWN, FarmPhase.IDLE).forEach { phase ->
                runtime.state = FarmShiftState(phase = phase)
                hud.enter(visitor, runtime)
                hud.update(listOf(runtime))
            }
            verify(exactly = 0) { f.port.showScreenTitle(any(), any<MessageKey>(), any(), any()) }
            titles.size shouldBe 3
        } }
    }

    test("a real disconnect resets both the visit and the title timer, unlike a quick zone exit") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val player = f.paper.addPlayer("Rejoining")
            val runtime = f.runtime(giantCrop())
            val audience = f.hudAudience()
            val hud = f.farmHud(audience = audience) { 10_000L }
            hud.enter(player, runtime)
            hud.removePlayer(player, "left_zone")
            hud.enter(player, runtime)
            f.paper.adventureTitles(player).size shouldBe 1
            audience.isScreenTitleActive(player) shouldBe true

            hud.removePlayer(player, "worksite_quit", WorksitePlayerReleaseReason.QUIT)
            audience.isScreenTitleActive(player) shouldBe false
            player.disconnect() shouldBe true
            player.reconnect() shouldBe true
            hud.enter(player, runtime)
            hud.enter(player, runtime)
            f.paper.adventureTitles(player).size shouldBe 2
            f.paper.adventureTitles(player).last().title().plain() shouldBe "Тыква-гигант"
        } }
    }

    test("an existing screen title wins through fade-out and the retry reads the new mill stage") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val player = f.paper.addPlayer("MillVisitor")
            val runtime = f.runtime(giantCrop())
            val debug = ArcFarmsDebug({ false }) {}
            val audience = f.hudAudience()
            val titles = FarmActivityTitles(f.locale, audience, debug, mockk(), mockk())
            audience.showScreenTitle(player, MessageKey.FARM_GIANT_CROP_STARTED, mapOf("crop" to f.locale.renderPath("crop.pumpkin", player)))
            val start = f.paper.adventureTitles(player).single()
            start.title().plain() shouldBe "Тыква-гигант"
            start.subtitle().plain() shouldBe "Разбейте все блоки ЛКМ или ПКМ"
            titles.enter(player, runtime, 1_000L)
            f.paper.performTicks((f.settings.titleStaySeconds + 1) * 20L - 1)
            titles.enter(player, runtime, 2_000L)
            f.paper.adventureTitles(player).size shouldBe 1
            runtime.state = runtime.state.copy(
                incidentType = FarmIncidentType.PROCESSING, specialIncident = null, placementSequence = 2,
                processing = FarmProcessingState("WHEAT", FarmProcessingStage.PACKING,
                    inputRequired = 2, cyclesRequired = 1, outputRequired = 2),
            )
            f.paper.performTicks(1)
            titles.enter(player, runtime, 3_000L)
            f.paper.adventureTitles(player).size shouldBe 2
            val packing = f.paper.adventureTitles(player).last()
            packing.title().plain() shouldBe "Продукция готова"
            packing.subtitle().plain() shouldBe "Перенесите готовые упаковки на поддон"
        } }
    }

    test("mounting retires a boarding prompt but preserves a newer title") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val player = f.paper.addPlayer("FastRider")
            val runtime = f.runtime(seederCare())
            val audience = f.hudAudience()
            val care = mockk<FarmCareController>()
            val titles = FarmActivityTitles(f.locale, audience, ArcFarmsDebug({ false }) {}, mockk(), care)
            every { care.seederRole(runtime, player) } returns FarmSeederRole.BOARD
            titles.showCare(player, runtime, 1_000L)
            audience.isScreenTitleActive(player) shouldBe true
            titles.reconcileSeederHint(player, FarmSeederRole.DRIVE)
            audience.isScreenTitleActive(player) shouldBe false

            every { care.seederRole(runtime, player) } returns FarmSeederRole.JOIN_HELPER
            titles.showCare(player, runtime, 2_000L)
            titles.reconcileSeederHint(player, FarmSeederRole.HELP)
            audience.isScreenTitleActive(player) shouldBe false
            titles.showCare(player, runtime, 3_000L)
            val replacement = Component.text("Другой этап")
            audience.showScreenTitle(player, Component.text("Задание"), replacement)
            titles.reconcileSeederHint(player, FarmSeederRole.HELP)
            audience.isScreenTitleActive(player, replacement) shouldBe true
        } }
    }

    test("reconnecting during care waits for the horse and shows role-specific instructions on all HUD surfaces") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val player = f.paper.addPlayer("FarmRider")
            val runtime = f.runtime(seederCare())
            val care = mockk<FarmCareController>()
            var role = FarmSeederRole.WAITING
            every { care.seederRole(runtime, player) } answers { role }
            val renderer = FarmScoreboardRenderer(f.locale)
            val boards = mockk<FarmScoreboardPort>(relaxed = true)
            var sidebar = ""
            var bar = ""
            every { boards.update(player, any(), any()) } answers {
                sidebar = renderer.rows(thirdArg<FarmScoreboardView>(), player).drop(4)
                    .joinToString(" ") { it.plain().removePrefix("| ").trim() }
            }
            every { f.port.updateBar(player, any(), any(), any(), any(), any()) } answers { bar = thirdArg<Component>().plain() }
            val hud = f.farmHud(care, boards) { 10_000L }
            val titles = f.recordTitles()
            hud.update(listOf(runtime))
            titles.size shouldBe 0
            bar shouldContain "Конь ещё не на поле"
            role = FarmSeederRole.BOARD
            hud.update(listOf(runtime))
            titles.single().second.first shouldBe "Вспашка"
            titles.single().second.second shouldContain "ЛКМ или ПКМ"
            sidebar shouldContain "Сядьте на подсвеченного коня"
            role = FarmSeederRole.DRIVE
            hud.update(listOf(runtime))
            bar shouldContain "Ведите коня по грядкам"
            bar shouldContain "плуг"
            sidebar shouldContain "плуг"
            bar shouldNotContain "ПКМ"
            sidebar shouldNotContain "Сядьте"
            runtime.state = runtime.state.copy(seederStage = FarmSeederStage.PLANTING)
            hud.update(listOf(runtime))
            bar shouldContain "сеялка"
            sidebar.lowercase() shouldContain "сеялка"
            bar shouldNotContain "плуг"
            sidebar shouldNotContain "плуг"
            role = FarmSeederRole.JOIN_HELPER
            hud.update(listOf(runtime))
            bar shouldContain "скамь"
            role = FarmSeederRole.HELP
            hud.showCareTitle(player, runtime, plantingStarted = true)
            hud.update(listOf(runtime))
            val markHint = "ЛКМ или ПКМ — отметить пропуск"
            titles.last().second.second shouldContain markHint
            bar shouldContain markHint
            sidebar shouldContain markHint
            sidebar shouldNotContain "Сядьте"
            role = FarmSeederRole.FULL
            hud.update(listOf(runtime))
            bar shouldContain "места заняты"
            titles.size shouldBe 2
        } }
    }

    test("only a live tornado gets an arrival prompt during ordinary harvesting") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val player = f.paper.addPlayer("HarvestVisitor")
            val runtime = f.runtime(FarmShiftState(phase = FarmPhase.HARVESTING, orderId = "bakery_supply"))
            val hud = f.farmHud { 10_000L }
            val titles = f.recordTitles()
            hud.update(listOf(runtime))
            titles.size shouldBe 0
            runtime.state = runtime.state.copy(tornado = FarmTornadoState())
            every { f.port.isAdminEditing(player) } returns true
            hud.update(listOf(runtime))
            titles.size shouldBe 0
            every { f.port.isAdminEditing(player) } returns false
            hud.update(listOf(runtime))
            titles.single().second.second shouldContain "Собирайте урожай вдали от торнадо"
            titles.single().second.second shouldNotContain "воронк"
        } }
    }
})

private fun seederCare() = FarmShiftState(
    phase = FarmPhase.CARE, orderId = "bakery_supply", sequence = 7, placementSequence = 1,
    careType = FarmCareType.SEEDER, seederStage = FarmSeederStage.TILLING, preparationRequired = 12,
)

private fun giantCrop() = FarmShiftState(
    phase = FarmPhase.INCIDENT, sequence = 7, placementSequence = 1, orderId = "bakery_supply",
    incidentType = FarmIncidentType.GIANT_CROP, incidentCrop = "WHEAT", incidentRequired = 85,
    specialIncident = FarmSpecialIncidentState(crop = "PUMPKIN"),
)

internal fun FarmIncidentScenarioFixture.hudAudience() = PaperWorksiteAdapter(
    plugin, locale, { settings }, ArcFarmsDebug({ false }) {}, mockk(), mockk(), mockk(), mockk(),
    operational = { true }, access = { _, _ -> true }, interaction = { _, _ -> true },
    interactionReset = {}, interactionResetMatching = {}, adminEditing = { false }, adminInspecting = { false },
    persist = { CompletableFuture.completedFuture(Unit) }, guard = { _, task -> task() }, sidebar = null,
)

private fun FarmIncidentScenarioFixture.farmHud(
    care: FarmCareController = mockk(relaxed = true),
    boards: FarmScoreboardPort = mockk(relaxed = true),
    audience: WorksiteAudiencePort = port,
    clock: () -> Long,
) = FarmHudController(
    plugin = plugin, settings = { settings }, locale = locale, debug = ArcFarmsDebug({ false }) {},
    access = port, audience = audience, tasks = port, care = care, delivery = mockk(relaxed = true),
    foodDelivery = mockk(relaxed = true), actionIncidents = mockk(relaxed = true),
    special = mockk(relaxed = true), harvest = mockk(relaxed = true), clock = clock, scoreboards = boards,
)

private fun FarmIncidentScenarioFixture.recordTitles(): List<Pair<String, Pair<String, String>>> {
    val sent = mutableListOf<Pair<String, Pair<String, String>>>()
    every { port.showScreenTitle(any(), any<Component>(), any<Component>()) } answers {
        sent += firstArg<Player>().name to (secondArg<Component>().plain() to thirdArg<Component>().plain())
    }
    return sent
}

private fun Component.plain() = PlainTextComponentSerializer.plainText().serialize(this)
