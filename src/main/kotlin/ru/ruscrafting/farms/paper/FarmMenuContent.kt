package ru.ruscrafting.farms.paper

import net.kyori.adventure.text.Component
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import ru.arc.menu.MenuElementId
import ru.arc.menu.MenuId
import ru.arc.menu.MenuRegionId
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.menu.PaperMenuSession

/** One set of business actions, shared by the native dialog and inventory presentation. */
data class FarmMenuContent(
    val title: Component,
    val background: ItemStack? = null,
    val elements: Map<MenuElementId, FarmMenuEntry> = emptyMap(),
    val regions: Map<MenuRegionId, List<FarmMenuEntry>> = emptyMap(),
    val summary: List<Pair<Component, Component>> = emptyList(),
    val expedition: FarmExpeditionNotice? = null,
)

data class FarmExpeditionNotice(
    val status: Component,
    val tooltip: Component = Component.empty(),
    val travel: (() -> Unit)? = null,
)

enum class FarmMenuCategory { DEFAULT, PERK, PREMIUM_PERK, FOOD }

fun interface FarmMenuClickHandler { fun handle(context: FarmMenuClickContext) }
data class FarmMenuEntry(
    val item: ItemStack,
    val enabled: Boolean = true,
    val acceptedClicks: Set<ClickType> = setOf(ClickType.LEFT),
    val onClick: FarmMenuClickHandler = FarmMenuClickHandler {},
    val selected: Boolean = false,
    val category: FarmMenuCategory = FarmMenuCategory.DEFAULT,
    val details: List<Pair<Component, Component>> = emptyList(),
    val catalogValue: Component? = null,
)
data class FarmMenuClickContext(val player: Player, val session: FarmMenuSession, val slot: Int)

class FarmMenuSession internal constructor(
    val player: Player,
    val menuId: MenuId,
    internal val platform: ArcFarmsMenuPlatform,
    internal val content: () -> FarmMenuContent,
    internal val reopen: () -> Unit,
) {
    internal var delegate: PaperMenuSession? = null
    internal var revision = 0L
    internal var pending = false
    internal var detailSlot: Int? = null
    internal var showInformation = false
    internal var marketOffer: FarmMarketOffer? = null
    internal val feedback = mutableMapOf<Int, ItemStack>()
    val inventory: Inventory? get() = delegate?.inventory
    fun requestRefresh() { feedback.clear(); platform.refresh(this) }
    fun feedback(slot: Int, item: ItemStack) {
        feedback[slot] = item
        delegate?.inventory?.setItem(slot, item)
        if (delegate == null) platform.refresh(this)
    }
    fun close() { if (platform.session(player) === this) platform.close(player) }
}

/** Paper's native dialog display is the only boundary replaced by MockBukkit tests. */
interface FarmDialogDisplay : AutoCloseable {
    fun show(player: Player, screen: PaperDialogScreen)
    fun show(
        player: Player,
        screen: PaperDialogScreen,
        reopen: (() -> Unit)?,
        onDismiss: () -> Unit,
        closeOnEscape: Boolean,
    ) = show(player, screen)
    fun beginFlow(player: Player) = Unit
    fun ownsCurrentVisit(player: Player): Boolean = false
    fun hasCurrentVisit(player: Player): Boolean = false
    fun close(player: Player)
    override fun close()
}

internal class PaperFarmDialogDisplay(private val runtime: PaperDialogRuntime) : FarmDialogDisplay {
    override fun show(player: Player, screen: PaperDialogScreen) = runtime.openInFlow(player, screen)
    override fun show(
        player: Player,
        screen: PaperDialogScreen,
        reopen: (() -> Unit)?,
        onDismiss: () -> Unit,
        closeOnEscape: Boolean,
    ) = runtime.openInFlow(player, screen, reopen, onDismiss, closeOnEscape)
    override fun beginFlow(player: Player) = runtime.beginFlow(player)
    override fun ownsCurrentVisit(player: Player) = runtime.ownsCurrentVisit(player)
    override fun hasCurrentVisit(player: Player) = runtime.hasCurrentVisit(player)
    override fun close(player: Player) = runtime.close(player)
    override fun close() = runtime.close()
}
