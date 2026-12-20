package ru.ruscrafting.farms.paper.farm.perk

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryType
import org.mockbukkit.mockbukkit.ServerMock
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.FarmPerkOfferSettings
import ru.ruscrafting.farms.config.FarmPerkSettings
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.config.MenuBackgroundSettings
import ru.ruscrafting.farms.domain.FarmPerkType
import ru.ruscrafting.farms.domain.FarmPlayerPerks
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmRules
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.ArcFarmsMenuPlatform
import ru.ruscrafting.farms.paper.ArcFarmsReloadableInventory
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.WorksiteRuntimePort
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import java.nio.file.Files
import java.util.concurrent.CompletableFuture

class FarmPerkControllerMockBukkitTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    lateinit var server: ServerMock

    lateinit var player: Player
    lateinit var runtime: FarmRuntime
    lateinit var menus: ArcFarmsMenuPlatform
    lateinit var port: WorksiteRuntimePort
    lateinit var controller: FarmPerkController
    var now = 0L
    val farmPermission = "arcfarms.farm"

    beforeEach {
        paper = MockBukkitTestRuntime.open()
        server = paper.server
        val world = server.addSimpleWorld("farm")
        world.getChunkAt(0, 0).load()
        player = server.addPlayer("PerkFarmer")
        now = 10_000L
        val config = mockk<ArcFarmsConfig> {
            every { defaultLocale } returns "ru"
            every { useClientLocale } returns false
            every { menuBackground } returns MenuBackgroundSettings(true, "GRAY_STAINED_GLASS_PANE", 11_000)
        }
        val locale = ArcFarmsLocale(localeRoot()) { config }
        val offers = FarmPerkSettings(
            harvestArea = FarmPerkOfferSettings(250, 72),
            speed = FarmPerkOfferSettings(180, 72),
            sustenance = FarmPerkOfferSettings(150, 72),
            rewardBoost = FarmPerkOfferSettings(400, 72),
            rewardBonusPercent = 25,
            sustainIntervalSeconds = 5,
        )
        val zone = mockk<FarmZoneSettings>(relaxed = true) {
            every { id } returns "communal_farm"
            every { permission } returns farmPermission
            every { perks } returns offers
        }
        runtime = FarmRuntime(
            settings = zone,
            region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 0, 0, 31, 128, 31)),
            orders = emptyMap(),
            orderList = emptyList(),
            rules = FarmRules(listOf(50), 1, 1_000),
            state = FarmShiftState(),
        )
        val plugin = paper.createSimplePlugin("FarmPerkMenuTest")
        menus = menuPlatform(plugin)
        port = mockk<WorksiteRuntimePort>(relaxed = true) {
            every { runLater(any(), any()) } answers {
                server.scheduler.runTaskLater(plugin, secondArg<() -> Unit>(), firstArg())
                true
            }
        }
        controller = FarmPerkController(
            plugin = plugin,
            settings = { config },
            locale = locale,
            debug = ArcFarmsDebug({ false }) {},
            access = port,
            audience = port,
            state = port,
            tasks = port,
            points = FarmPointProvider { _, _ -> FarmPointPosition(world.name, 1.5, 65.0, 1.5) },
            runtimes = { listOf(runtime) },
            weeklyContribution = { 2_000 },
            currentWeekStart = { 107 },
            clock = { now },
            persistAsync = { CompletableFuture.completedFuture(Unit) },
            menus = menus,
        )
    }

    afterEach { paper.close() }

    test("active perk offer is non-italic and inert until it expires") {
        val activeUntil = now + 7_200_000
        controller.replace(mapOf(
            player.uniqueId to FarmPlayerPerks(
                weekStartEpochDay = 107,
                spentPoints = 250,
                activeUntil = mapOf(FarmPerkType.HARVEST_AREA to activeUntil),
            ),
        ))
        controller.open(player, runtime)

        val inventory = player.openInventory.topInventory
        inventory.getItem(0)?.itemMeta?.customModelData shouldBe 11_000
        val offer = requireNotNull(inventory.getItem(10))
        offer.type shouldBe Material.DIAMOND_HOE
        offer.itemMeta.enchantmentGlintOverride shouldBe true
        offer.itemMeta.displayName()?.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
        offer.itemMeta.lore()?.all { it.decoration(TextDecoration.ITALIC) == TextDecoration.State.FALSE } shouldBe true
        offer.itemMeta.lore()?.joinToString(" ") {
            PlainTextComponentSerializer.plainText().serialize(it)
        }?.contains("Активно ещё около 2 ч.") shouldBe true
        val click = InventoryClickEvent(
            player.openInventory,
            InventoryType.SlotType.CONTAINER,
            10,
            ClickType.LEFT,
            InventoryAction.PICKUP_ALL,
        )

        controller.handleClick(click) shouldBe true
        controller.handleClick(click) shouldBe true

        PlainTextComponentSerializer.plainText().serialize(requireNotNull(inventory.getItem(10)?.itemMeta?.displayName())) shouldBe
            "Широкий взмах"
        controller.snapshot().getValue(player.uniqueId).spentPoints shouldBe 250

        val beforeRefresh = player.openInventory.topInventory
        now = activeUntil + 1
        menus.session(player)?.requestRefresh()
        paper.server.scheduler.performTicks(2)
        val refreshed = player.openInventory.topInventory
        (refreshed === beforeRefresh) shouldBe true
        PlainTextComponentSerializer.plainText().serialize(requireNotNull(refreshed.getItem(10)?.itemMeta?.displayName())) shouldBe
            "Широкий взмах"
        refreshed.getItem(10)?.itemMeta?.lore()?.joinToString(" ") {
            PlainTextComponentSerializer.plainText().serialize(it)
        }?.contains("Активно") shouldBe false
        refreshed.getItem(10)?.type shouldBe Material.DIAMOND_HOE
        refreshed.getItem(10)?.itemMeta?.enchantmentGlintOverride shouldBe false
        val beforeRightClick = controller.snapshot()
        controller.handleClick(InventoryClickEvent(
            player.openInventory,
            InventoryType.SlotType.CONTAINER,
            10,
            ClickType.RIGHT,
            InventoryAction.PICKUP_HALF,
        )) shouldBe true
        controller.snapshot() shouldBe beforeRightClick

        val slots = listOf(10, 12, 14, 16, 19, 21, 23, 25)
        slots.forEach { slot ->
            val meta = requireNotNull(refreshed.getItem(slot)).itemMeta
            meta.displayName()?.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
            meta.lore()?.all { it.decoration(TextDecoration.ITALIC) == TextDecoration.State.FALSE } shouldBe true
        }
        val speedLore = refreshed.getItem(12)!!.itemMeta.lore()!!.joinToString(" ") {
            PlainTextComponentSerializer.plainText().serialize(it)
        }
        speedLore.contains("+60%") shouldBe true
    }

    fun grantPerks(vararg types: FarmPerkType) {
        controller.replace(mapOf(player.uniqueId to FarmPlayerPerks(
            weekStartEpochDay = 107,
            activeUntil = types.associateWith { now + 1_000 },
        )))
        every { port.players(runtime.region) } returns listOf(player)
        every { port.hasAccess(player, farmPermission) } returns true
        every { port.allowInteraction(any(), any()) } returns true
    }

    test("base perks restore health and food and preserve stronger or longer effects") {
        grantPerks(
            FarmPerkType.SPEED, FarmPerkType.STRENGTH, FarmPerkType.RESISTANCE,
            FarmPerkType.FIRE_RESISTANCE, FarmPerkType.JUMP_BOOST,
            FarmPerkType.SUSTENANCE, FarmPerkType.REWARD_BOOST,
        )
        player.foodLevel = 2
        player.saturation = 0f
        player.health = 10.0
        controller.tick(runtime)
        val effects = mapOf(
            PotionEffectType.SPEED to 2,
            PotionEffectType.STRENGTH to 1,
            PotionEffectType.RESISTANCE to 1,
            PotionEffectType.FIRE_RESISTANCE to 0,
            PotionEffectType.JUMP_BOOST to 1,
        )
        effects.forEach { (type, amplifier) -> player.getPotionEffect(type)?.amplifier shouldBe amplifier }
        player.foodLevel shouldBe 20
        player.health shouldBe 14.0
        controller.rewardMultiplier(player.uniqueId, 75) shouldBe 175

        val stronger = PotionEffect(PotionEffectType.STRENGTH, 600, 2)
        player.addPotionEffect(stronger)
        val longer = PotionEffect(PotionEffectType.SPEED, 600, 2)
        player.addPotionEffect(longer)
        controller.tick(runtime)
        player.getPotionEffect(stronger.type) shouldBe stronger
        player.getPotionEffect(longer.type) shouldBe longer
    }

    val iron = mapOf(PotionEffectType.STRENGTH to 2, PotionEffectType.RESISTANCE to 2)
    val courier = mapOf(PotionEffectType.SPEED to 4, PotionEffectType.SLOW_FALLING to 0)
    for ((perk, expected) in mapOf(FarmPerkType.IRON_FARMER to iron, FarmPerkType.SKY_COURIER to courier)) {
        test("$perk alone grants only its own effects") {
            grantPerks(perk)
            controller.tick(runtime)
            player.activePotionEffects.associate { it.type to it.amplifier } shouldBe expected
        }
    }

    test("combined perks upgrade base effects and respect access and expiry") {
        grantPerks(*FarmPerkType.entries.toTypedArray())
        controller.tick(runtime)
        val combined = iron + courier + mapOf(
            PotionEffectType.FIRE_RESISTANCE to 0,
            PotionEffectType.JUMP_BOOST to 1,
        )
        player.activePotionEffects.associate { it.type to it.amplifier } shouldBe combined
        combined.keys.forEach(player::removePotionEffect)
        every { port.hasAccess(player, farmPermission) } returns false
        controller.tick(runtime)
        player.activePotionEffects.isEmpty() shouldBe true
        every { port.hasAccess(player, farmPermission) } returns true
        now += 1_001
        controller.tick(runtime)
        player.activePotionEffects.isEmpty() shouldBe true
        controller.rewardMultiplier(player.uniqueId, 75) shouldBe 100
    }

    test("an open perk menu removes the active mark and glint when the perk expires") {
        val activeUntil = now + 50L
        controller.replace(mapOf(
            player.uniqueId to FarmPlayerPerks(
                weekStartEpochDay = 107,
                activeUntil = mapOf(FarmPerkType.HARVEST_AREA to activeUntil),
            ),
        ))
        controller.open(player, runtime)

        val activeInventory = player.openInventory.topInventory
        activeInventory.getItem(10)?.itemMeta?.enchantmentGlintOverride shouldBe true
        now = activeUntil + 1L
        // Expiry schedules one coalesced ARC Core refresh on the following tick.
        server.scheduler.performTicks(3L)

        (player.openInventory.topInventory === activeInventory) shouldBe true
        val expired = requireNotNull(player.openInventory.topInventory.getItem(10))
        expired.type shouldBe Material.DIAMOND_HOE
        expired.itemMeta.enchantmentGlintOverride shouldBe false
        expired.itemMeta.lore()?.joinToString(" ") {
            PlainTextComponentSerializer.plainText().serialize(it)
        }?.contains("Активно") shouldBe false
    }
}) {
    companion object {
        private fun localeRoot() = Files.createTempDirectory("arcfarms-perk-locale-test").also { root ->
            Files.createDirectories(root.resolve("lang"))
            listOf("lang/ru.yml", "lang/en.yml").forEach { name ->
                val input = requireNotNull(FarmPerkControllerMockBukkitTest::class.java.classLoader.getResourceAsStream(name))
                input.use { Files.copy(it, root.resolve(name)) }
            }
        }

        private fun menuPlatform(plugin: org.bukkit.plugin.Plugin): ArcFarmsMenuPlatform {
            Files.createDirectories(plugin.dataFolder.toPath())
            val input = requireNotNull(FarmPerkControllerMockBukkitTest::class.java.classLoader.getResourceAsStream("config.yml"))
            input.use { Files.copy(it, plugin.dataFolder.toPath().resolve("config.yml")) }
            val file = plugin.dataFolder.toPath().resolve("config.yml").toFile()
            val yaml = YamlConfiguration.loadConfiguration(file)
            yaml.set("ui.menu-presentation", "INVENTORY")
            yaml.set("ui.menus.templates.background.custom-model-data", 11_000)
            yaml.save(file)
            return ArcFarmsMenuPlatform(plugin)
        }
    }
}
