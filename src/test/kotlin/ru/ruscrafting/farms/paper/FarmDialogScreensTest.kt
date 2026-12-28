package ru.ruscrafting.farms.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.string.shouldContain
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryType
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import ru.arc.menu.MenuElementId
import ru.arc.paper.menu.PaperDialogClickContext
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.PlayerActivityStats
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind
import ru.ruscrafting.farms.network.WorkdayState
import ru.ruscrafting.farms.paper.navigation.MineExpeditionRoute
import java.nio.file.Files

class FarmDialogScreensTest : FunSpec({
    test("native palette removes gray while preserving semantic and white child runs") {
        val source = Component.text("details", NamedTextColor.GRAY)
            .append(Component.text(" ").color(NamedTextColor.WHITE))
            .append(Component.text("ready", NamedTextColor.GREEN))

        val body = FarmDialogScreens.nativeBody(source)
        body.color()?.value() shouldBe 0xe8dfd2
        body.children()[0].color()?.value() shouldBe 0xffffff
        body.children()[1].color()?.value() shouldBe 0x55ff55
        FarmDialogScreens.nativeControl(Component.text("Back")).color()?.value() shouldBe 0xffffff
    }

    test("rendered summary tables do not reintroduce gray labels or fallback separators") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val plugin = paper.createSimplePlugin("FarmSummaryContrast")
            copyConfig(plugin)
            val capture = CapturingDialog()
            val menus = ArcFarmsMenuPlatform(plugin, capture)
            val player = paper.addPlayer("TableReader")
            menus.open(player, ArcFarmsMenuPlatform.MAIN) {
                FarmMenuContent(
                    title = Component.text("Activities"),
                    summary = listOf(
                        Component.text("Contribution: farm") to Component.text("10", NamedTextColor.GREEN),
                        Component.text("Вклад в лесопилку") to Component.text("125"),
                        Component.text("Печати смен") to Component.text("2 / 3"),
                        Component.text("Следующая цель") to Component.text("Лесопилка", NamedTextColor.GREEN),
                    ),
                )
            }
            fun colors(component: Component): List<Int> = listOfNotNull(component.color()?.value()) + component.children().flatMap(::colors)
            val table = capture.last!!.body.last().text
            colors(table).any { it in setOf(0x9aa8b7, 0xaaaaaa, 0x555555) } shouldBe false
            colors(table) shouldContain 0xe8dfd2
            colors(table) shouldContain 0x55ff55
            PlainTextComponentSerializer.plainText().serialize(table) shouldContain "Contribution: farm"
            System.getenv("DIALOGUE_HIERARCHY_PREVIEW_OUT")?.let { directory ->
                val out = java.nio.file.Path.of(directory).resolve("farms-summary.json")
                Files.createDirectories(out.parent)
                Files.writeString(out, com.google.gson.GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create().toJson(mapOf(
                    "body" to capture.last!!.body.map { mapOf("width" to it.width,
                        "text" to net.kyori.adventure.text.serializer.gson.GsonComponentSerializer.gson().serializeToTree(it.text)) },
                    "actions" to capture.last!!.buttons.map { it.id.value },
                )))
            }
        } finally { paper.close() }
    }

    test("only the current ready expedition adds a portal shortcut beside normal mine travel") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("FarmExpeditionDialog")
            copyConfig(plugin)
            val root = plugin.dataFolder.toPath()
            Files.createDirectories(root.resolve("lang"))
            for (file in listOf("lang/ru.yml", "lang/en.yml")) {
                requireNotNull(javaClass.classLoader.getResourceAsStream(file)).use { Files.copy(it, root.resolve(file)) }
            }
            val settings = ArcFarmsConfig.load(root)
            val locale = ArcFarmsLocale(root) { settings }
            val capture = CapturingDialog()
            val player = paper.addPlayer("PortalReader")
            val plain = PlainTextComponentSerializer.plainText()
            val context = mockk<PaperDialogClickContext>(relaxed = true)
            var route: MineExpeditionRoute? = null
            var allowed = true
            val service = mockk<ArcFarmsService>(relaxed = true) {
                every { playerStats(any()) } returns PlayerActivityStats(mapOf(ActivityKind.MINE to 710L))
                every { workday() } returns WorkdayState(completed = setOf(ActivityKind.FARM))
                every { canNavigate(any()) } returns true
                every { canAccess(any(), any()) } answers { allowed || secondArg<ActivityKind>() != ActivityKind.MINE }
                every { isAvailable(any()) } returns true
                every { mineExpedition(player) } answers { route }
            }
            ArcFarmsMenuPlatform(plugin, capture).use { menus ->
                val menu = ArcFarmsMenu(menus, service, locale) { settings }
                fun screen() = requireNotNull(capture.last)
                fun portal() = screen().buttons.firstOrNull { it.id.value == "expedition" }
                fun status() = plain.serialize(screen().body.first().text)
                menu.open(player)
                val normal = screen().buttons.map { it.id.value }
                normal shouldBe listOf("farm", "lumber", "mine", "companies")
                status().lowercase() shouldContain "экспедиц"
                status().lowercase() shouldContain "стрелк"
                status() shouldContain "на одном этаже"
                exportExpedition("idle", screen())

                val ready = MineExpeditionRoute("old_shafts", 4L, 7L, MineExpeditionKind.DRILLING_ARK, true)
                route = ready.copy(ready = false)
                menu.open(player)
                status() shouldContain "Буровой ковчег"
                portal() shouldBe null
                exportExpedition("preparing", screen())

                route = ready
                menu.open(player)
                screen().buttons.map { it.id.value } shouldBe listOf("expedition") + normal
                val stale = requireNotNull(portal())
                plain.serialize(stale.label) shouldBe "К порталу ›"
                plain.serialize(stale.tooltip) shouldContain "Буровой ковчег"
                exportExpedition("ready", screen())

                route = ready.copy(nonce = 8L)
                stale.onClick.handle(context)
                verify(exactly = 0) { service.travelToExpedition(any(), any()) }
                allowed = false
                requireNotNull(portal()).onClick.handle(context)
                portal() shouldBe null
                status().contains("Буровой ковчег") shouldBe false
                verify(exactly = 0) { service.travelToExpedition(any(), any()) }

                allowed = true
                menu.open(player)
                val current = requireNotNull(portal())
                repeat(2) { current.onClick.handle(context) }
                menus.session(player) shouldBe null
                verify(exactly = 1) { service.travelToExpedition(player, ready.copy(nonce = 8L)) }
                menu.open(player)
                screen().buttons.single { it.id.value == "mine" }.onClick.handle(context)
                verify(exactly = 1) { service.travel(player, ActivityKind.MINE) }

                val english = mockk<ArcFarmsConfig> {
                    every { defaultLocale } returns "en"
                    every { useClientLocale } returns false
                }
                route = null
                ArcFarmsMenu(menus, service, ArcFarmsLocale(root) { english }) { settings }.open(player)
                status() shouldContain "one floor"
                status() shouldContain "arrow"
                status() shouldContain "expedition"
                portal() shouldBe null
                route = ready.copy(kind = MineExpeditionKind.DEAD_FACTORY)
                ArcFarmsMenu(menus, service, ArcFarmsLocale(root) { english }) { settings }.open(player)
                plain.serialize(requireNotNull(portal()).label) shouldBe "Go to portal ›"
                status() shouldContain "The Dead Factory"
                exportExpedition("english", screen())
            }
        }
    }

    test("menu templates and unnamed native item labels resolve Minecraft names in Russian") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("FarmRussianMenuItems")
            copyConfig(plugin)
            val configFile = plugin.dataFolder.resolve("config.yml")
            val config = YamlConfiguration.loadConfiguration(configFile)
            for (template in listOf("market-order", "food-bread", "background")) {
                config.set("ui.menus.templates.$template.name", "<name> <lang:item.minecraft.wheat>")
                config.set("ui.menus.templates.$template.lore", listOf(
                    mapOf("repeat" to "lore", "text" to "<line> <lang:item.minecraft.carrot>"),
                ))
            }
            config.save(configFile)
            val capture = CapturingDialog()
            ArcFarmsMenuPlatform(plugin, capture).use { menus ->
                val plain = PlainTextComponentSerializer.plainText()
                val name = Component.text("Заказ")
                val lore = listOf(Component.text("Поставка"))
                val items = listOf(
                    menus.item(ArcFarmsMenuPlatform.MARKET, MenuElementId.of("order"), name, lore),
                    menus.item("food-bread", name, lore),
                )
                items.forEach { item ->
                    plain.serialize(requireNotNull(item.itemMeta.displayName())) shouldBe "Заказ Пшеница"
                    plain.serialize(requireNotNull(item.itemMeta.lore()).single()) shouldBe "Поставка Морковь"
                }
                plain.serialize(requireNotNull(menus.background(ArcFarmsMenuPlatform.MAIN)?.itemMeta?.displayName())).trim() shouldBe "Пшеница"
                menus.open(paper.addPlayer("NativeItemReader"), ArcFarmsMenuPlatform.MAIN) {
                    FarmMenuContent(Component.text("Работы"), elements = mapOf(
                        MenuElementId.of("farm") to FarmMenuEntry(ItemStack(Material.DIAMOND_PICKAXE)),
                    ))
                }
                plain.serialize(capture.last!!.buttons.single().label) shouldBe "Алмазная кирка ›"
            }
        }
    }

    test("native farm reads ARC escape preference from the registered LuckPerms service on every visit") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val plugin = paper.createSimplePlugin("FarmEscapePreferenceTest")
            copyConfig(plugin)
            val capture = CapturingDialog()
            val player = paper.addPlayer("EscapePreference")
            val permissions = mockk<net.luckperms.api.LuckPerms>()
            var preference = "close"
            io.mockk.every {
                permissions.userManager.getUser(player.uniqueId)?.cachedData?.metaData?.getMetaValue("arc-menu-escape")
            } answers { preference }
            paper.server.servicesManager.register(net.luckperms.api.LuckPerms::class.java, permissions, plugin, org.bukkit.plugin.ServicePriority.Normal)
            val menus = ArcFarmsMenuPlatform(plugin, capture)
            menus.open(player, ArcFarmsMenuPlatform.MAIN) { FarmMenuContent(Component.text("Root")) }
            capture.closeOnEscape shouldBe true
            menus.open(player, ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM) { FarmMenuContent(Component.text("Child")) }
            capture.closeOnEscape shouldBe true
            capture.closeCalls shouldBe 0
            preference = "back"
            menus.open(player, ArcFarmsMenuPlatform.MAIN) { FarmMenuContent(Component.text("Root")) }
            capture.closeOnEscape shouldBe false
        } finally { paper.close() }
    }

    test("native semantic Back keeps its footer and history policy for either escape preference") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val plugin = paper.createSimplePlugin("FarmDialogFooterLabelTest")
            copyConfig(plugin)
            val capture = CapturingDialog()
            var closePreference = false
            val menus = ArcFarmsMenuPlatform(plugin, capture, escapeCloses = { closePreference })
            menus.dialogText = { _, key -> Component.text(key) }
            val player = paper.addPlayer("DialogFooter")
            fun content() = FarmMenuContent(
                title = Component.text("Activities"),
                elements = mapOf(
                    MenuElementId.of("back") to FarmMenuEntry(
                        menus.item(ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM, MenuElementId.of("back"), Component.text("Back to activities"), listOf(Component.text("Return to the previous screen."))),
                    ),
                ),
            )

            for (preference in listOf(false, true)) {
                closePreference = preference
                menus.open(player, ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM, content = ::content)
                val screen = requireNotNull(capture.last)
                val footer = requireNotNull(screen.exitButton)
                PlainTextComponentSerializer.plainText().serialize(footer.label) shouldBe "back"
                PlainTextComponentSerializer.plainText().serialize(footer.tooltip) shouldBe "Return to the previous screen."
                footer.id.value shouldBe "back"
                footer.width shouldBe 200
                footer.closeDialogBeforeAction shouldBe false
                capture.closeOnEscape shouldBe false
                screen.buttons.any { it.id.value == "back" } shouldBe false
            }

            closePreference = true
            menus.open(player, ArcFarmsMenuPlatform.MAIN) { FarmMenuContent(Component.text("Activities")) }
            PlainTextComponentSerializer.plainText().serialize(capture.last!!.exitButton!!.label) shouldBe "close"
            capture.last!!.exitButton!!.tooltip shouldBe Component.empty()
            capture.last!!.exitButton!!.closeDialogBeforeAction shouldBe true
            capture.closeOnEscape shouldBe true
        } finally {
            paper.close()
        }
    }

    test("default DIALOG shows confirmation terms and dispatches an action only once") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val plugin = paper.createSimplePlugin("FarmDialogScreensTest")
            copyConfig(plugin)
            val capture = CapturingDialog()
            var preferenceCloses = false
            val menus = ArcFarmsMenuPlatform(plugin, capture) { preferenceCloses }
            val player = paper.addPlayer("DialogFarmer")
            var dispatches = 0
            menus.beginFlow(player)
            menus.open(player, ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM) {
                FarmMenuContent(
                    title = Component.text("Confirm"),
                    elements = mapOf(
                        MenuElementId.of("confirm") to FarmMenuEntry(
                            menus.item(ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM, MenuElementId.of("confirm"), Component.text("Buy"), listOf(Component.text("Price 100"))),
                            acceptedClicks = setOf(ClickType.LEFT),
                            onClick = FarmMenuClickHandler { dispatches++ },
                        ),
                        MenuElementId.of("back") to FarmMenuEntry(
                            menus.item(ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM, MenuElementId.of("back"), Component.text("Back"), emptyList()),
                        ),
                    ),
                )
            }
            capture.beginFlows shouldBe 1
            capture.closeOnEscape shouldBe false
            menus.session(player)!!.inventory shouldBe null
            capture.last!!.title.color()?.value() shouldBe 0xffb277
            capture.last!!.buttons.first().label.color()?.value() shouldBe 0x9bd48d
            capture.last!!.body.joinToString(" ") { it.text.toString() } shouldContain "Price 100"
            val confirm = capture.last!!.buttons.first { it.id.value == "confirm" }
            val context = mockk<PaperDialogClickContext>(relaxed = true)
            confirm.onClick.handle(context)
            confirm.onClick.handle(context)
            dispatches shouldBe 1

            val old = capture.last!!
            menus.replace(menus.prepareReload())
            old.buttons.first { it.id.value == "confirm" }.onClick.handle(context)
            dispatches shouldBe 1

            preferenceCloses = true
            menus.open(player, ArcFarmsMenuPlatform.MAIN) { FarmMenuContent(title = Component.text("Main")) }
            capture.closeOnEscape shouldBe true
        } finally {
            paper.close()
        }
    }

    test("pending transition is invalidated when the dialog session closes") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val plugin = paper.createSimplePlugin("FarmDialogTransitionTest")
            copyConfig(plugin)
            val menus = ArcFarmsMenuPlatform(plugin, CapturingDialog())
            val player = paper.addPlayer("DialogTransition")
            val session = menus.open(player, ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM) {
                FarmMenuContent(title = Component.text("x"))
            }
            var dispatched = 0
            menus.transition(player, session) { dispatched++ } shouldBe true
            dispatched shouldBe 1
            menus.close(player)
            paper.server.scheduler.performTicks(2)
            dispatched shouldBe 1
        } finally {
            paper.close()
        }
    }

    test("native child restoration uses a fresh parent session without closing the dialog") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val plugin = paper.createSimplePlugin("FarmDialogHistoryTest")
            copyConfig(plugin)
            val capture = CapturingDialog()
            val menus = ArcFarmsMenuPlatform(plugin, capture)
            val player = paper.addPlayer("DialogHistory")
            menus.open(player, ArcFarmsMenuPlatform.MAIN) { FarmMenuContent(title = Component.text("Root")) }
            val root = menus.session(player)!!
            menus.open(player, ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM) { FarmMenuContent(title = Component.text("Child")) }
            capture.reopens.first()!!.invoke()
            menus.session(player)!!.menuId shouldBe ArcFarmsMenuPlatform.MAIN
            menus.session(player) shouldNotBe root
            capture.closeCalls shouldBe 0
        } finally {
            paper.close()
        }
    }

    test("native navigation keeps the crafting view, while inventory to native closes a container") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val plugin = paper.createSimplePlugin("FarmDialogInventoryBoundaryTest")
            copyConfig(plugin)
            val capture = CapturingDialog()
            val menus = ArcFarmsMenuPlatform(plugin, capture)
            val player = spyk(paper.addPlayer("DialogBoundary"))

            menus.open(player, ArcFarmsMenuPlatform.MAIN) { FarmMenuContent(title = Component.text("Root")) }
            player.openInventory.type shouldBe InventoryType.CRAFTING
            menus.open(player, ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM) {
                FarmMenuContent(title = Component.text("Child"))
            }
            verify(exactly = 0) { player.closeInventory() }

            player.openInventory(Bukkit.createInventory(null, 9))
            player.openInventory.type shouldBe InventoryType.CHEST
            clearMocks(player, recordedCalls = true)
            menus.open(player, ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM) {
                FarmMenuContent(title = Component.text("From chest"))
            }
            verify(exactly = 1) { player.closeInventory() }
        } finally {
            paper.close()
        }
    }

    test("farm report groups information and keeps the selected action visible") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val plugin = paper.createSimplePlugin("FarmDialogDetailTest")
            copyConfig(plugin)
            val capture = CapturingDialog()
            val menus = ArcFarmsMenuPlatform(plugin, capture)
            val player = paper.addPlayer("DialogDetail")
            menus.open(player, ArcFarmsMenuPlatform.ENTERPRISE_FARM) {
                FarmMenuContent(
                    title = Component.text("Report"),
                    elements = mapOf(
                        MenuElementId.of("report") to FarmMenuEntry(menus.item(ArcFarmsMenuPlatform.ENTERPRISE_FARM, MenuElementId.of("report"), Component.text("Report"), listOf(Component.text("Revenue 100"))), enabled = false),
                        MenuElementId.of("workers") to FarmMenuEntry(menus.item(ArcFarmsMenuPlatform.ENTERPRISE_FARM, MenuElementId.of("workers"), Component.text("Workers"), listOf(Component.text("Workers 4"))), enabled = false),
                        MenuElementId.of("policy") to FarmMenuEntry(menus.item(ArcFarmsMenuPlatform.ENTERPRISE_FARM, MenuElementId.of("policy"), Component.text("Policy"), listOf(Component.text("Plan steady"))), enabled = false),
                        MenuElementId.of("license") to FarmMenuEntry(menus.item(ArcFarmsMenuPlatform.ENTERPRISE_FARM, MenuElementId.of("license"), Component.text("License"), listOf(Component.text("12 weeks"))), enabled = false),
                        MenuElementId.of("back") to FarmMenuEntry(menus.item(ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM, MenuElementId.of("back"), Component.text("Back"), emptyList())),
                    ),
                )
            }
            capture.last!!.buttons.map { it.id.value } shouldContain "details"
            capture.last!!.buttons.first { it.id.value == "details" }.onClick.handle(mockk<PaperDialogClickContext>(relaxed = true))
            capture.last!!.buttons shouldBe emptyList()
            capture.last!!.exitButton!!.id.value shouldBe "detail_back"
            capture.last!!.exitButton!!.width shouldBe 200
            listOf("Revenue 100", "Workers 4", "Plan steady", "12 weeks").forEach {
                capture.last!!.bodyText() shouldContain it
            }
            capture.last!!.exitButton!!.onClick.handle(mockk<PaperDialogClickContext>(relaxed = true))
            menus.session(player) shouldBe null
        } finally {
            paper.close()
        }
    }

    test("disabled share action exposes an explanation and money details remain visible") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val plugin = paper.createSimplePlugin("FarmDialogMoneyTest")
            copyConfig(plugin)
            val capture = CapturingDialog()
            val menus = ArcFarmsMenuPlatform(plugin, capture)
            val player = paper.addPlayer("DialogMoney")
            menus.open(player, ArcFarmsMenuPlatform.ENTERPRISE_SHARES) {
                FarmMenuContent(
                    title = Component.text("Shares"),
                    elements = mapOf(
                        MenuElementId.of("status") to FarmMenuEntry(menus.item(ArcFarmsMenuPlatform.ENTERPRISE_SHARES, MenuElementId.of("status"), Component.text("Status"), listOf(Component.text("Issued 20 / 100"))), enabled = false),
                        MenuElementId.of("holding") to FarmMenuEntry(menus.item(ArcFarmsMenuPlatform.ENTERPRISE_SHARES, MenuElementId.of("holding"), Component.text("Holding"), listOf(Component.text("Owned 7 / 100"))), enabled = false),
                        MenuElementId.of("account") to FarmMenuEntry(menus.item(ArcFarmsMenuPlatform.ENTERPRISE_SHARES, MenuElementId.of("account"), Component.text("Account"), listOf(Component.text("Balance 1,234¢"))), enabled = false),
                        MenuElementId.of("withdraw") to FarmMenuEntry(menus.item(ArcFarmsMenuPlatform.ENTERPRISE_SHARES, MenuElementId.of("withdraw"), Component.text("Withdraw"), listOf(Component.text("Unavailable"))), enabled = false),
                        MenuElementId.of("back") to FarmMenuEntry(menus.item(ArcFarmsMenuPlatform.ENTERPRISE_SHARES, MenuElementId.of("back"), Component.text("Back"), emptyList())),
                    ),
                )
            }
            capture.last!!.bodyText() shouldContain "Issued 20 / 100"
            capture.last!!.bodyText() shouldContain "Owned 7 / 100"
            capture.last!!.bodyText() shouldContain "Balance 1,234¢"
            capture.last!!.buttons.map { it.id.value } shouldContain "info_withdraw"
            capture.last!!.buttons.first { it.id.value == "info_withdraw" }.onClick.handle(mockk<PaperDialogClickContext>(relaxed = true))
            capture.last!!.exitButton!!.id.value shouldBe "detail_back"
            capture.last!!.exitButton!!.width shouldBe 200
            capture.last!!.exitButton!!.onClick.handle(mockk<PaperDialogClickContext>(relaxed = true))
            menus.session(player) shouldBe null
        } finally {
            paper.close()
        }
    }

    test("perk offer opens terms before purchase and dispatches buy once") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val plugin = paper.createSimplePlugin("FarmDialogPerkTest")
            copyConfig(plugin)
            val capture = CapturingDialog()
            val menus = ArcFarmsMenuPlatform(plugin, capture)
            val player = paper.addPlayer("DialogPerk")
            var purchases = 0
            menus.open(player, ArcFarmsMenuPlatform.FARM_PERKS) {
                FarmMenuContent(
                    title = Component.text("Perks"),
                    elements = mapOf(
                        MenuElementId.of("balance") to FarmMenuEntry(
                            menus.item(ArcFarmsMenuPlatform.FARM_PERKS, MenuElementId.of("balance"), Component.text("Points"), emptyList()),
                            enabled = false,
                        ),
                    ),
                    regions = mapOf(
                        ArcFarmsMenuPlatform.PERK_OFFERS to listOf(
                            FarmMenuEntry(
                                menus.item("perk-speed", Component.text("Speed"), listOf(Component.text("Price 25"), Component.text("Duration 6 hours"))),
                                acceptedClicks = setOf(ClickType.LEFT),
                                onClick = FarmMenuClickHandler { purchases++ },
                            ),
                        ),
                    ),
                )
            }
            val offer = capture.last!!.buttons.first { it.id.value == "offers_0" }
            offer.onClick.handle(mockk<PaperDialogClickContext>(relaxed = true))
            purchases shouldBe 0
            capture.last!!.bodyText() shouldContain "Price 25"
            capture.last!!.bodyText() shouldContain "Duration 6 hours"
            val buy = capture.last!!.buttons.first { it.id.value == "buy_perk" }
            buy.onClick.handle(mockk<PaperDialogClickContext>(relaxed = true))
            buy.onClick.handle(mockk<PaperDialogClickContext>(relaxed = true))
            purchases shouldBe 1
        } finally {
            paper.close()
        }
    }
})

private class CapturingDialog : FarmDialogDisplay {
    var last: PaperDialogScreen? = null
    var beginFlows = 0
    var closeOnEscape = false
    var closeCalls = 0
    val reopens = mutableListOf<(() -> Unit)?>()
    override fun show(player: Player, screen: PaperDialogScreen) { last = screen }
    override fun show(
        player: Player,
        screen: PaperDialogScreen,
        reopen: (() -> Unit)?,
        onDismiss: () -> Unit,
        closeOnEscape: Boolean,
    ) {
        last = screen
        this.closeOnEscape = closeOnEscape
        reopens += reopen
    }
    override fun beginFlow(player: Player) { beginFlows++ }
    override fun close(player: Player) { closeCalls++ }
    override fun close() = Unit
}

private fun PaperDialogScreen.bodyText(): String = body.joinToString(" ") { it.text.toString() }

private fun exportExpedition(state: String, screen: PaperDialogScreen) {
    val directory = System.getenv("DIALOGUE_HIERARCHY_PREVIEW_OUT") ?: return
    val out = java.nio.file.Path.of(directory).resolve("farms-expedition-$state.json")
    Files.createDirectories(out.parent)
    val serializer = net.kyori.adventure.text.serializer.gson.GsonComponentSerializer.gson()
    val content = mapOf(
        "title" to serializer.serializeToTree(screen.title), "columns" to screen.columns,
        "body" to screen.body.map { mapOf("width" to it.width, "text" to serializer.serializeToTree(it.text)) },
        "buttons" to screen.buttons.map { mapOf("id" to it.id.value, "width" to it.width,
            "text" to serializer.serializeToTree(it.label), "tooltip" to serializer.serializeToTree(it.tooltip)) },
    )
    Files.writeString(out, com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(content))
}

private fun copyConfig(plugin: org.bukkit.plugin.Plugin) {
    val source = requireNotNull(FarmDialogScreensTest::class.java.classLoader.getResourceAsStream("config.yml"))
    Files.createDirectories(plugin.dataFolder.toPath())
    source.use { Files.copy(it, plugin.dataFolder.toPath().resolve("config.yml")) }
}
