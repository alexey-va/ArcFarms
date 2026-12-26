package ru.ruscrafting.farms.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import io.papermc.paper.connection.PlayerGameConnection
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import org.bukkit.entity.Villager
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.persistence.PersistentDataType
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmOrder
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmRules
import ru.ruscrafting.farms.domain.FarmShiftEvent
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController
import ru.ruscrafting.farms.paper.farm.FarmEventRouter
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.scene.FarmContractSceneController
import java.nio.file.Files
import java.util.concurrent.CompletableFuture

class FarmMarketMenuTest : FunSpec({
    test("a pending click cannot answer a later offer in the same shift") {
        val offer = FarmMarketOffer("communal_farm", 42, 3)
        val state = FarmShiftState(phase = FarmPhase.INCIDENT, sequence = 42, placementSequence = 3,
            incidentType = FarmIncidentType.MARKET)
        offer.matches(state) shouldBe true
        offer.matches(state.copy(placementSequence = 4)) shouldBe false
        offer.matches(state.copy(sequence = 43)) shouldBe false
        offer.matches(state.copy(phase = FarmPhase.HARVESTING)) shouldBe false
    }

    test("market buyer clicks reopen after native root Close with either escape preference") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("FarmMarketDialogReopen")
            listOf("config.yml", "lang/ru.yml", "lang/en.yml").forEach { name ->
                val target = plugin.dataFolder.toPath().resolve(name)
                Files.createDirectories(target.parent)
                requireNotNull(javaClass.classLoader.getResourceAsStream(name)).use { Files.copy(it, target) }
            }
            val settings = ArcFarmsConfig.inspect(plugin.dataFolder.toPath())
            val locale = ArcFarmsLocale(plugin.dataFolder.toPath()) { settings }
            val player = spyk(paper.addPlayer("MarketVisitor"))
            every { player.closeDialog() } just Runs
            var shown = 0
            lateinit var displayed: PaperDialogScreen
            lateinit var registration: Any
            // The same native-presenter seam as FarmShopDialogTest keeps Core's real history.
            val presenter: (Player, PaperDialogScreen, Any) -> Unit = { _, screen, registered ->
                shown++
                displayed = screen
                registration = registered
            }
            val native = PaperDialogRuntime::class.java
                .getDeclaredConstructor(org.bukkit.plugin.Plugin::class.java, kotlin.jvm.functions.Function3::class.java)
                .newInstance(plugin, presenter)
            val display = PaperFarmDialogDisplay(native)
            var closeOnEscape = false
            ArcFarmsMenuPlatform(plugin, display, escapeCloses = { closeOnEscape }).use { menus ->
                menus.configureDialogs(locale)
                val order = FarmOrder("market_order", mapOf("WHEAT" to 64))
                val runtime = FarmRuntime(
                    settings = settings.farms.first().copy(showContractCustomer = false), region = mockk { every { contains(any()) } returns true },
                    orders = mapOf(order.id to order), orderList = listOf(order), rules = FarmRules(listOf(50), 1, 1_000),
                    state = FarmShiftState(phase = FarmPhase.INCIDENT, sequence = 42, orderId = order.id,
                        incidentType = FarmIncidentType.MARKET, incidentRequired = 64),
                )
                val port = mockk<WorksiteRuntimePort>(relaxed = true)
                every { port.hasAccess(player, runtime.settings.permission) } returns true
                var now = 10_000L
                val lastInteraction = mutableMapOf<String, Long>()
                // Model the access port's configured 700 ms feedback throttle.
                every { port.allowInteraction(any(), any()) } answers {
                    val key = firstArg<String>()
                    val previous = lastInteraction[key]
                    if (previous != null && now - previous < secondArg<Long>()) false
                    else { lastInteraction[key] = now; true }
                }
                val controller = FarmSpecialIncidentController(
                    plugin = plugin, settings = { settings }, locale = locale, debug = ArcFarmsDebug({ false }) {},
                    access = port, audience = port, state = port, tasks = port, serviceItems = mockk(),
                    ledger = mockk(), registry = mockk(), beds = mockk(), points = mockk(), transitions = mockk(),
                    runtimes = { listOf(runtime) }, clock = { now }, nightShift = mockk(), menus = menus,
                    displays = mockk(),
                )
                val scene = FarmContractSceneController(
                    plugin, { settings }, locale, ArcFarmsDebug({ false }) {}, port, port, port,
                    mockk(), controller, mockk(), { listOf(runtime) },
                )
                val router = FarmEventRouter(
                    locale = locale, debug = ArcFarmsDebug({ false }) {}, access = port, audience = port, state = port,
                    runtimes = { listOf(runtime) }, worldAdmin = mockk(relaxed = true), ledger = mockk(), registry = mockk(),
                    fixedCrops = mockk(), field = mockk(), care = mockk(relaxed = true), drought = mockk(),
                    pests = mockk { every { ownsNest(any()) } returns false },
                    birds = mockk(), foodDelivery = mockk(relaxed = true), routeAdmin = mockk(), perks = mockk(relaxed = true),
                    special = controller, processing = mockk(relaxed = true), barnFire = mockk(), frost = mockk(relaxed = true),
                    greenhouse = mockk(relaxed = true), actionIncidents = mockk(relaxed = true), delivery = mockk(relaxed = true),
                    enterprise = mockk(), supplies = mockk(relaxed = true), scene = scene, harvest = mockk(), hud = mockk(),
                    transitions = mockk(), shiftStartPending = { false }, persistAsync = { CompletableFuture.completedFuture(Unit) },
                    clock = { now },
                )
                val targets = listOf(
                    player.world.spawn(player.location, Villager::class.java) to FarmContractSceneRole.CUSTOMER,
                    player.world.spawn(player.location, Interaction::class.java) to FarmContractSceneRole.CUSTOMER_INTERACTION,
                )
                targets.forEach { (entity, role) ->
                    entity.persistentDataContainer.apply {
                        set(NamespacedKey(plugin, "farm_contract_scene_zone"), PersistentDataType.STRING, runtime.settings.id)
                        set(NamespacedKey(plugin, "farm_contract_scene_sequence"), PersistentDataType.LONG, runtime.state.sequence)
                        set(NamespacedKey(plugin, "farm_contract_scene_role"), PersistentDataType.STRING, role.name)
                    }
                }
                val connection = mockk<PlayerGameConnection> { every { this@mockk.player } returns player }
                val plain = PlainTextComponentSerializer.plainText()
                for (closePreference in listOf(false, true)) {
                    closeOnEscape = closePreference
                    for (accepted in listOf(false, true)) {
                        val special = FarmSpecialIncidentState(crop = "WHEAT", marketAccepted = accepted)
                        runtime.state = runtime.state.copy(specialIncident = special, incidentProgress = if (accepted) 9 else 0)
                        for ((target, _) in targets) {
                            lastInteraction.clear()
                            val openings = List(6) {
                                val before = shown
                                val offhand = PlayerInteractEntityEvent(player, target, EquipmentSlot.OFF_HAND)
                                router.onInteractEntityLowest(offhand)
                                router.onInteractEntity(offhand)
                                offhand.isCancelled shouldBe true
                                shown shouldBe before

                                val click = PlayerInteractEntityEvent(player, target, EquipmentSlot.HAND)
                                router.onInteractEntityLowest(click)
                                router.onInteractEntity(click)
                                click.isCancelled shouldBe true
                                val opened = shown == before + 1
                                if (opened) {
                                    menus.session(player)?.menuId shouldBe ArcFarmsMenuPlatform.MARKET
                                    displayed.id shouldBe "farms.market"
                                    val panel = displayed.body.single()
                                    val text = plain.serialize(panel.text)
                                    panel.text.toString() shouldContain "arc:dialog_panel_evergreen"
                                    (panel.width < 256) shouldBe true
                                    text shouldContain "Пшеница"
                                    text shouldContain "+25%"
                                    if (accepted) {
                                        displayed.buttons.isEmpty() shouldBe true
                                        text shouldContain "9 / 64"
                                        text.contains("Время на ответ") shouldBe false
                                    } else {
                                        displayed.buttons.map { it.id.value } shouldBe listOf("accept", "decline")
                                        text shouldContain "Время на ответ"
                                        text shouldContain "Время на сбор"
                                        text shouldContain "всю команду"
                                    }
                                    val footer = requireNotNull(displayed.exitButton)
                                    if (closeOnEscape) {
                                        PlainTextComponentSerializer.plainText().serialize(footer.label) shouldBe "Закрыть"
                                    } else {
                                        // Direct NPC entry starts a flow; Core owns the client-localized root Close.
                                        footer.label shouldBe Component.translatable("mco.notification.dismiss", "Закрыть", NamedTextColor.WHITE)
                                        footer.tooltip shouldBe footer.label
                                    }
                                    footer.closeDialogBeforeAction shouldBe closeOnEscape
                                    val key = registration.javaClass.methods.single { it.name.startsWith("key-") }
                                        .invoke(registration, footer.id.value) as String
                                    native.onCustomClick(mockk {
                                        every { commonConnection } returns connection
                                        every { identifier } returns Key.key(key)
                                        every { dialogResponseView } returns null
                                    })
                                    menus.session(player) shouldBe null
                                }
                                now += 350L
                                opened
                            }
                            openings shouldBe List(6) { true }
                        }
                    }
                }
                val openedMarkets = shown
                lastInteraction.clear()
                runtime.state = runtime.state.copy(phase = FarmPhase.HARVESTING, incidentType = null, specialIncident = null)
                repeat(2) { scene.interact(player, targets.first().first) }
                verify(exactly = 1) { port.sendChat(player, MessageKey.FARM_CUSTOMER_EXPLANATION, any()) }
                shown shouldBe openedMarkets

                runtime.state = runtime.state.copy(phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.MARKET,
                    specialIncident = FarmSpecialIncidentState(crop = "WHEAT"))
                every { port.hasAccess(player, runtime.settings.permission) } returns false
                scene.interact(player, targets.first().first)
                verify(exactly = 1) { port.sendChat(player, MessageKey.ZONE_LOCKED, any()) }
                every { port.hasAccess(player, runtime.settings.permission) } returns true
                runtime.state = runtime.state.copy(sequence = runtime.state.sequence + 1)
                scene.interact(player, targets.first().first)
                shown shouldBe openedMarkets
            }
        }
    }

    test("buyer waits without viewers, rejects a late answer and closes only matching native sessions") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("FarmMarketDeadline")
            for (file in listOf("config.yml", "lang/ru.yml", "lang/en.yml")) {
                val target = plugin.dataFolder.toPath().resolve(file)
                Files.createDirectories(target.parent)
                requireNotNull(javaClass.classLoader.getResourceAsStream(file)).use { Files.copy(it, target) }
            }
            val settings = ArcFarmsConfig.inspect(plugin.dataFolder.toPath())
            val locale = ArcFarmsLocale(plugin.dataFolder.toPath()) { settings }
            val player = paper.addPlayer("BuyerVisitor")
            val partner = paper.addPlayer("BuyerPartner")
            val screens = mutableMapOf<Player, PaperDialogScreen>()
            val capture = object : FarmDialogDisplay {
                override fun show(player: Player, screen: PaperDialogScreen) { screens[player] = screen }
                override fun close(player: Player) { screens.remove(player) }
                override fun close() = Unit
            }
            ArcFarmsMenuPlatform(plugin, capture, escapeCloses = { true }).use { menus ->
                menus.configureDialogs(locale)
                val port = mockk<WorksiteRuntimePort>(relaxed = true)
                every { port.hasAccess(any(), any()) } returns true
                val zone = settings.farms.first()
                val region = mockk<ActivityRegion> {
                    every { contains(any()) } returns true
                    every { world } returns player.world
                }
                val initial = FarmShiftState(phase = FarmPhase.INCIDENT, sequence = 42, placementSequence = 9,
                    incidentType = FarmIncidentType.MARKET, incidentRequired = 256,
                    specialIncident = FarmSpecialIncidentState(crop = "WHEAT"))
                val runtime = FarmRuntime(zone, region, emptyMap(), emptyList(), FarmRules(listOf(50), 1, 0), initial)
                var now = 1_000L
                var expirations = 0
                lateinit var controller: FarmSpecialIncidentController
                controller = FarmSpecialIncidentController(
                    plugin, { settings }, locale, ArcFarmsDebug({ false }) {}, port, port, port, port,
                    serviceItems = mockk(relaxed = true), ledger = mockk(), registry = mockk(), beds = mockk(),
                    points = mockk(), transitions = FarmTransitionSink { target, result, actor ->
                        target.state = result.state
                        if (FarmShiftEvent.MARKET_EXPIRED in result.events) {
                            actor shouldBe null
                            expirations++
                            controller.clearZone(target, "market_expired")
                        }
                    },
                    runtimes = { listOf(runtime) }, clock = { now }, nightShift = mockk(relaxed = true),
                    menus = menus, displays = mockk(),
                )
                fun open(viewer: Player) = controller.openMarket(viewer, runtime, requireNotNull(runtime.state.specialIncident))
                fun press(viewer: Player, id: String) {
                    screens.getValue(viewer).buttons.single { it.id.value == id }.onClick.handle(mockk(relaxed = true))
                }
                every { port.players(region) } returns emptyList()
                controller.expireMarket(runtime, now) shouldBe false
                runtime.state.specialIncident?.marketOfferDeadlineAt shouldBe 108_000L
                controller.expireMarket(runtime, 107_999L) shouldBe false
                controller.expireMarket(runtime, 108_000L) shouldBe true
                controller.expireMarket(runtime, 108_001L) shouldBe false
                expirations shouldBe 1

                every { port.players(region) } returns listOf(player, partner)
                runtime.state = initial.copy(specialIncident = FarmSpecialIncidentState(crop = "WHEAT", marketOfferDeadlineAt = 49_000L))
                val hud = locale.render(MessageKey.FARM_MARKET_PENDING_BOSSBAR, player,
                    controller.marketValues(runtime, requireNotNull(runtime.state.specialIncident), player))
                PlainTextComponentSerializer.plainText().serialize(hud) shouldContain "0:48"
                open(player)
                open(partner)
                exportMarket("pending", screens.getValue(player))
                val stale = screens.getValue(partner).buttons.single { it.id.value == "accept" }
                now = 49_000L
                press(player, "accept")
                expirations shouldBe 2
                screens.isEmpty() shouldBe true
                runtime.state.phase shouldBe FarmPhase.HARVESTING
                runtime.state.rewardMoneyBonusPercent shouldBe 0

                runtime.state = initial.copy(sequence = 43, specialIncident = FarmSpecialIncidentState(
                    crop = "SWEET_BERRY_BUSH", marketOfferDeadlineAt = now + 5_000L,
                ))
                open(player)
                open(partner)
                exportMarket("berries", screens.getValue(player))
                stale.onClick.handle(mockk(relaxed = true))
                runtime.state.specialIncident?.marketAccepted shouldBe false
                press(player, "accept")
                screens.isEmpty() shouldBe true
                runtime.state.specialIncident?.marketDeadlineAt shouldBe 156_000L
                runtime.state = runtime.state.copy(incidentProgress = 123)
                now += 60_000L
                open(player)
                exportMarket("active", screens.getValue(player))
                val body = PlainTextComponentSerializer.plainText().serialize(screens.getValue(player).body.single().text)
                body shouldContain "123 / 256"
                body shouldContain "0:47"
                menus.open(partner, ArcFarmsMenuPlatform.MAIN) { FarmMenuContent(title = Component.text("Other")) }
                controller.expireMarket(runtime, 156_000L) shouldBe true
                screens.containsKey(player) shouldBe false
                menus.session(partner)?.menuId shouldBe ArcFarmsMenuPlatform.MAIN
                expirations shouldBe 3
                runtime.state.rewardMoneyBonusPercent shouldBe 0

                runtime.state = initial.copy(sequence = 44)
                open(player)
                open(partner)
                press(player, "decline")
                runtime.state.phase shouldBe FarmPhase.HARVESTING
                runtime.state.rewardMoneyBonusPercent shouldBe 0
                menus.session(player) shouldBe null
                menus.session(partner) shouldBe null

                val english = mockk<ArcFarmsConfig> {
                    every { defaultLocale } returns "en"
                    every { useClientLocale } returns false
                }
                val translated = ArcFarmsLocale(plugin.dataFolder.toPath()) { english }
                menus.configureDialogs(translated)
                FarmMarketMenu(translated, menus, { _, _ -> }) { _, _, _ -> }.openPending(
                    player, FarmMarketOffer(zone.id, 45, 1), Material.SWEET_BERRY_BUSH, 256, 25, "1:47", "0:05",
                )
                val translatedScreen = screens.getValue(player)
                val plain = PlainTextComponentSerializer.plainText()
                plain.serialize(translatedScreen.body.single().text) shouldContain "Sweet Berries"
                translatedScreen.buttons.map { plain.serialize(it.label) } shouldBe listOf("Accept order", "Skip")
                exportMarket("english", translatedScreen)
            }
        }
    }

    test("pending market decision follows the configured semantic slot") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val plugin = paper.createSimplePlugin("FarmMarketMenuTest")
            Files.createDirectories(plugin.dataFolder.toPath().resolve("lang"))
            listOf("config.yml", "lang/ru.yml", "lang/en.yml").forEach { name ->
                val input = requireNotNull(FarmMarketMenuTest::class.java.classLoader.getResourceAsStream(name))
                val target = plugin.dataFolder.toPath().resolve(name)
                Files.createDirectories(target.parent)
                input.use { Files.copy(it, target) }
            }
            val configFile = plugin.dataFolder.toPath().resolve("config.yml").toFile()
            val yaml = YamlConfiguration.loadConfiguration(configFile)
            yaml.set("ui.menus.layouts.market.elements.accept.slot", 12)
            yaml.set("ui.menu-background.enabled", true)
            yaml.set("ui.menu-background.custom-model-data", 11_000)
            yaml.set("ui.menus.templates.background.custom-model-data", 0)
            yaml.set("ui.menu-presentation", "INVENTORY")
            yaml.save(configFile)
            val settings = ArcFarmsConfig.inspect(plugin.dataFolder.toPath())
            val locale = ArcFarmsLocale(plugin.dataFolder.toPath()) { settings }
            val menus = ArcFarmsMenuPlatform(plugin)
            var decision: FarmMarketClick? = null
            val menu = FarmMarketMenu(locale, menus, { _, _ -> }) { _, _, selected -> decision = selected }
            val player = paper.addPlayer("MarketFarmer")

            menu.openPending(player, FarmMarketOffer("communal_farm", 42, 3), Material.WHEAT, 64, 25, "5:00", "0:48")

            player.openInventory.topInventory.getItem(12)?.type shouldBe Material.EMERALD
            val lore = requireNotNull(player.openInventory.topInventory.getItem(13)?.itemMeta?.lore())
            val plain = PlainTextComponentSerializer.plainText()
            lore.map(plain::serialize) shouldBe listOf("", "Время на сбор 5:00", "К оплате за смену +25%", "Время на ответ 0:48")
            lore.drop(1).all { it.decoration(TextDecoration.ITALIC) == TextDecoration.State.FALSE } shouldBe true
            player.openInventory.topInventory.getItem(11)?.type shouldBe Material.GRAY_STAINED_GLASS_PANE
            @Suppress("DEPRECATION")
            player.openInventory.topInventory.getItem(11)?.itemMeta?.customModelData shouldBe 11_000
            val right = InventoryClickEvent(
                player.openInventory, InventoryType.SlotType.CONTAINER, 12, ClickType.RIGHT, InventoryAction.PICKUP_HALF,
            )
            paper.server.pluginManager.callEvent(right)
            right.isCancelled shouldBe true
            decision shouldBe null
            val event = InventoryClickEvent(
                player.openInventory,
                InventoryType.SlotType.CONTAINER,
                12,
                ClickType.LEFT,
                InventoryAction.PICKUP_ALL,
            )
            paper.server.pluginManager.callEvent(event)
            decision shouldBe FarmMarketClick(
                FarmMarketOffer("communal_farm", 42, 3), FarmMarketDecision.ACCEPT,
            )
            event.isCancelled shouldBe true
        } finally {
            paper.close()
        }
    }
})

private fun exportMarket(state: String, screen: PaperDialogScreen) {
    val directory = System.getenv("DIALOGUE_HIERARCHY_PREVIEW_OUT") ?: return
    val out = java.nio.file.Path.of(directory).resolve("farms-market-$state.json")
    Files.createDirectories(out.parent)
    val serializer = GsonComponentSerializer.gson()
    val content = mapOf(
        "title" to serializer.serializeToTree(screen.title), "columns" to screen.columns,
        "body" to screen.body.map { mapOf("width" to it.width, "text" to serializer.serializeToTree(it.text)) },
        "buttons" to screen.buttons.map { mapOf("id" to it.id.value, "width" to it.width,
            "text" to serializer.serializeToTree(it.label), "tooltip" to serializer.serializeToTree(it.tooltip)) },
        "exit" to screen.exitButton?.let { mapOf("width" to it.width, "text" to serializer.serializeToTree(it.label)) },
    )
    Files.writeString(out, com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(content))
}
