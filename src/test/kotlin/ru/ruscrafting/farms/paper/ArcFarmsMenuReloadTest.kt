package ru.ruscrafting.farms.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import io.papermc.paper.connection.PlayerGameConnection
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryType
import org.bukkit.plugin.Plugin
import ru.arc.menu.MenuElementId
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Files

class ArcFarmsMenuReloadTest : FunSpec({
    test("reload refreshes the visible farm dialog and Back still returns to its foreign parent") {
        withMenus { menus, player, farm, foreign ->
            var reopens = 0
            foreign.runtime.openRoot(player, foreignScreen {
                menus.beginFlow(player)
                menus.open(player, ArcFarmsMenuPlatform.MAIN, {
                    reopens++
                    menus.open(player, ArcFarmsMenuPlatform.MAIN) { FarmMenuContent(Component.text("Reloaded")) }
                }) { FarmMenuContent(Component.text("Before reload")) }
            })
            foreign.click(player, PaperDialogActionId.of("continue"))
            farm.shown.size shouldBe 1

            menus.replace(menus.prepareReload())

            farm.shown.size shouldBe 2
            PlainTextComponentSerializer.plainText().serialize(farm.shown.last().screen.title) shouldBe "Reloaded"
            reopens shouldBe 1
            verify(exactly = 0) { player.closeDialog() }

            farm.click(player, requireNotNull(farm.shown.last().screen.exitButton).id)
            foreign.shown.size shouldBe 2
            menus.session(player) shouldBe null
            menus.replace(menus.prepareReload())
            farm.shown.size shouldBe 2
            foreign.shown.size shouldBe 2
        }
    }

    test("dialog to inventory reload moves the visible ArcFarms view to a chest") {
        withMenus { menus, player, farm, _ ->
            menus.beginFlow(player)
            menus.open(player, ArcFarmsMenuPlatform.MAIN) { FarmMenuContent(Component.text("Farm")) }

            menus.replace(menus.prepareReload().copy(dialogMode = false))

            farm.shown.size shouldBe 1
            farm.runtime.hasCurrentVisit(player) shouldBe false
            player.openInventory.type shouldBe InventoryType.CHEST
            menus.session(player)?.inventory shouldBe player.openInventory.topInventory
        }
    }

    test("changing from dialogs to inventory leaves a foreign child in control") {
        withMenus { menus, player, farm, foreign ->
            var reopens = 0
            menus.beginFlow(player)
            val companies = MenuElementId.of("companies")
            menus.open(player, ArcFarmsMenuPlatform.MAIN) {
                FarmMenuContent(Component.text("Farm"), elements = mapOf(
                    companies to FarmMenuEntry(
                        menus.item(ArcFarmsMenuPlatform.MAIN, companies, Component.text("Companies"), emptyList()),
                        onClick = {
                            menus.open(player, ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM, { reopens++ }) {
                                FarmMenuContent(Component.text("Company"))
                            }
                            foreign.runtime.openInFlow(player, foreignScreen {})
                        },
                    ),
                ))
            }
            farm.click(player, PaperDialogActionId.of("companies"))
            foreign.shown.size shouldBe 1
            menus.session(player)?.menuId shouldBe ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM

            menus.replace(menus.prepareReload().copy(dialogMode = false))

            reopens shouldBe 0
            player.openInventory.type shouldBe InventoryType.CRAFTING
            menus.session(player) shouldBe null
            foreign.shown.size shouldBe 1
            foreign.runtime.ownsCurrentVisit(player) shouldBe true
            verify(exactly = 0) { player.closeDialog() }
        }
    }

    test("inventory to dialog reload admits the owned view after a previous dialog closed") {
        withMenus(dialogMode = false) { menus, player, farm, foreign ->
            foreign.runtime.openRoot(player, foreignScreen {})
            foreign.runtime.close(player)
            menus.beginFlow(player)
            menus.open(player, ArcFarmsMenuPlatform.MAIN) { FarmMenuContent(Component.text("Farm")) }
            player.openInventory.type shouldBe InventoryType.CHEST

            menus.replace(menus.prepareReload().copy(dialogMode = true))

            farm.shown.size shouldBe 1
            player.openInventory.type shouldBe InventoryType.CRAFTING
            menus.session(player)?.menuId shouldBe ArcFarmsMenuPlatform.MAIN
        }
    }

    test("inventory to dialog reload does not replace a foreign dialog above its chest") {
        withMenus(dialogMode = false) { menus, player, farm, foreign ->
            var reopens = 0
            menus.beginFlow(player)
            menus.open(player, ArcFarmsMenuPlatform.MAIN, { reopens++ }) { FarmMenuContent(Component.text("Farm")) }
            foreign.runtime.openRoot(player, foreignScreen {})
            player.openInventory.type shouldBe InventoryType.CHEST

            menus.replace(menus.prepareReload().copy(dialogMode = true))

            reopens shouldBe 0
            farm.shown.size shouldBe 0
            menus.session(player) shouldBe null
            foreign.shown.size shouldBe 1
            foreign.runtime.ownsCurrentVisit(player) shouldBe true
            verify(exactly = 0) { player.closeDialog() }
        }
    }

    test("inventory reload discards a pending transition and the refreshed view can navigate next tick") {
        withMenus(dialogMode = false) { menus, player, _, _ ->
            val original = menus.open(player, ArcFarmsMenuPlatform.MAIN) { FarmMenuContent(Component.text("Activities")) }
            var opens = 0
            fun openCompanies() {
                opens++
                menus.open(player, ArcFarmsMenuPlatform.ENTERPRISE_OVERVIEW) { FarmMenuContent(Component.text("Companies")) }
            }

            menus.transition(player, original, ::openCompanies) shouldBe true
            opens shouldBe 0
            menus.replace(menus.prepareReload().copy(dialogMode = false))
            val refreshed = requireNotNull(menus.session(player))
            (refreshed !== original) shouldBe true
            performTicks(1)
            opens shouldBe 0
            player.openInventory.topInventory shouldBe refreshed.inventory

            menus.transition(player, refreshed, ::openCompanies) shouldBe true
            menus.transition(player, refreshed, ::openCompanies) shouldBe false
            opens shouldBe 0
            player.openInventory.topInventory shouldBe refreshed.inventory
            performTicks(1)
            opens shouldBe 1
            menus.session(player)?.menuId shouldBe ArcFarmsMenuPlatform.ENTERPRISE_OVERVIEW
        }
    }
})

private fun withMenus(
    dialogMode: Boolean = true,
    test: MockBukkitTestRuntime.(ArcFarmsMenuPlatform, Player, NativeDialogs, NativeDialogs) -> Unit,
) {
    MockBukkitTestRuntime.open().use { paper ->
        val plugin = paper.createSimplePlugin("FarmMenuReload")
        val root = plugin.dataFolder.toPath()
        Files.createDirectories(root)
        requireNotNull(ArcFarmsMenuReloadTest::class.java.classLoader.getResourceAsStream("config.yml")).use {
            Files.copy(it, root.resolve("config.yml"))
        }
        val player = spyk(paper.addPlayer("MenuViewer"))
        every { player.closeDialog() } just Runs
        NativeDialogs(plugin).use { farm ->
            NativeDialogs(paper.createSimplePlugin("ForeignMenu")).use { foreign ->
                val prepared = ArcFarmsMenuPlatform.prepare(root).copy(dialogMode = dialogMode)
                val display = PaperFarmDialogDisplay(farm.runtime)
                ArcFarmsMenuPlatform(plugin, display, prepared, escapeCloses = { false }).use { menus ->
                    paper.test(menus, player, farm, foreign)
                }
            }
        }
    }
}

private fun foreignScreen(continueAction: () -> Unit) = PaperDialogScreen(
    id = "foreign", title = Component.text("Foreign"), buttons = listOf(
        PaperDialogButton(PaperDialogActionId.of("continue"), Component.text("Continue"), onClick = { continueAction() }),
    ),
)

private class NativeDialogs(plugin: Plugin) : AutoCloseable {
    data class Presentation(val screen: PaperDialogScreen, val registration: Any)

    val shown = mutableListOf<Presentation>()
    private val presenter: (Player, PaperDialogScreen, Any) -> Unit = { _, screen, registration ->
        shown += Presentation(screen, registration)
    }
    val runtime: PaperDialogRuntime = PaperDialogRuntime::class.java
        .getDeclaredConstructor(Plugin::class.java, Function3::class.java)
        .newInstance(plugin, presenter)

    fun click(player: Player, action: PaperDialogActionId) {
        val registration = shown.last().registration
        val key = registration.javaClass.methods.single { it.name.startsWith("key-") }
            .invoke(registration, action.value) as String
        val connection = mockk<PlayerGameConnection> { every { this@mockk.player } returns player }
        runtime.onCustomClick(mockk {
            every { commonConnection } returns connection
            every { identifier } returns Key.key(key)
            every { dialogResponseView } returns null
        })
    }

    override fun close() = runtime.close()
}
