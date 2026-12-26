package ru.ruscrafting.farms.paper

import net.kyori.adventure.text.Component
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.inventory.ItemStack
import ru.arc.menu.MenuElementId
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmShiftState

internal enum class FarmMarketDecision { ACCEPT, DECLINE }

internal data class FarmMarketOffer(val zoneId: String, val sequence: Long, val placement: Long) {
    fun matches(state: FarmShiftState): Boolean = state.sequence == sequence && state.placementSequence == placement &&
        state.phase == FarmPhase.INCIDENT && state.incidentType == FarmIncidentType.MARKET
}

internal data class FarmMarketClick(
    val offer: FarmMarketOffer,
    val decision: FarmMarketDecision,
)

/** Pending and accepted orders share the same facts in the native dialog and the configured chest. */
internal class FarmMarketMenu(
    private val locale: ArcFarmsLocale,
    private val menus: ArcFarmsMenuPlatform,
    private val refreshView: (Player, FarmMarketOffer) -> Unit,
    private val onDecision: (Player, FarmMenuSession, FarmMarketClick) -> Unit,
) {
    fun openPending(
        player: Player,
        offer: FarmMarketOffer,
        crop: Material,
        required: Int,
        bonusPercent: Int,
        time: String,
        decisionTime: String,
    ) = open(player, offer, crop, null, required, bonusPercent, time, decisionTime)

    fun openActive(
        player: Player,
        offer: FarmMarketOffer,
        crop: Material,
        progress: Int,
        required: Int,
        bonusPercent: Int,
        time: String,
    ) = open(player, offer, crop, progress, required, bonusPercent, time, null)

    private fun open(
        player: Player,
        offer: FarmMarketOffer,
        crop: Material,
        progress: Int?,
        required: Int,
        bonusPercent: Int,
        time: String,
        decisionTime: String?,
    ) {
        val session = menus.open(player, MENU, { refreshView(player, offer) }) {
            fun label(field: String) = locale.renderPath("farm.market-menu.fields.$field", player)
            fun value(key: MessageKey, vararg values: Pair<String, Any>) =
                locale.render(key, player, values.associate { (name, value) -> name to locale.text(value) })

            val cropName = locale.renderPath("crop.${crop.name.lowercase()}", player)
            val order = locale.render(MessageKey.FARM_MARKET_MENU_ORDER, player,
                mapOf("crop" to cropName, "amount" to locale.text(required)))
            val facts = buildList {
                if (progress == null) {
                    add(label("order") to order)
                    add(label("limit") to value(MessageKey.FARM_MARKET_MENU_TIME_LIMIT, "time" to time))
                } else {
                    add(label("crop") to cropName)
                    add(label("progress") to value(MessageKey.FARM_MARKET_MENU_PROGRESS, "done" to progress, "total" to required))
                    add(label("remaining") to value(MessageKey.FARM_MARKET_MENU_TIME_REMAINING, "time" to time))
                }
                add(label("bonus") to value(MessageKey.FARM_MARKET_MENU_BONUS, "bonus" to bonusPercent))
                if (decisionTime != null) {
                    add(label("answer") to value(MessageKey.FARM_MARKET_MENU_TIME_REMAINING, "time" to decisionTime))
                }
            }

            val elements = linkedMapOf<MenuElementId, FarmMenuEntry>()
            if (!menus.usesDialogs) {
                val lore = listOf(Component.empty()) + facts.drop(1).map { (name, amount) ->
                    name.append(Component.space()).append(amount)
                }
                elements[ORDER] = FarmMenuEntry(item(MaterialRules.harvestItemForCrop(crop), order, lore), enabled = false)
            }
            if (progress == null) {
                fun hint(key: MessageKey) = buildList {
                    if (!menus.usesDialogs) add(Component.empty())
                    add(locale.render(key, player))
                    if (!menus.usesDialogs) {
                        add(Component.empty())
                        add(locale.render(MessageKey.FARM_MARKET_MENU_CHOOSE, player))
                    }
                }
                elements[ACCEPT] = decisionEntry(
                    ACCEPT, locale.render(MessageKey.FARM_MARKET_MENU_ACCEPT, player),
                    hint(MessageKey.FARM_MARKET_MENU_SHARED_TIMER), FarmMarketClick(offer, FarmMarketDecision.ACCEPT),
                )
                elements[DECLINE] = decisionEntry(
                    DECLINE, locale.render(MessageKey.FARM_MARKET_MENU_DECLINE, player),
                    hint(MessageKey.FARM_MARKET_MENU_SKIP), FarmMarketClick(offer, FarmMarketDecision.DECLINE),
                )
            }
            FarmMenuContent(
                title = locale.render(MessageKey.FARM_MARKET_MENU_TITLE, player),
                background = if (menus.usesDialogs) null else menus.background(MENU),
                elements = elements,
                summary = facts,
            )
        }
        session.marketOffer = offer
    }

    /** Retire only this buyer's screen. An inventory close must wait until after the click event. */
    fun close(player: Player, zoneId: String) {
        val session = menus.session(player)?.takeIf { it.marketOffer?.zoneId == zoneId } ?: return
        menus.transition(player, session) { session.close() }
    }

    fun handleClick(event: InventoryClickEvent): Boolean = menus.owns(event, setOf(MENU)).also { if (it) event.isCancelled = true }

    fun handleDrag(event: InventoryDragEvent): Boolean = menus.owns(event, setOf(MENU)).also { if (it) event.isCancelled = true }

    private fun decisionEntry(
        element: MenuElementId,
        name: Component,
        lore: List<Component>,
        decision: FarmMarketClick,
    ) = FarmMenuEntry(
        item = menus.item(MENU, element, name, lore),
        acceptedClicks = setOf(ClickType.LEFT),
        onClick = { context -> onDecision(context.player, context.session, decision) },
    )

    private fun item(material: Material, name: Component, lore: List<Component>): ItemStack {
        val configured = menus.item(MENU, ORDER, name, lore)
        return ItemStack.of(material, configured.amount).also { item -> item.itemMeta = configured.itemMeta }
    }

    private companion object {
        val MENU = ArcFarmsMenuPlatform.MARKET
        val ORDER = MenuElementId.of("order")
        val ACCEPT = MenuElementId.of("accept")
        val DECLINE = MenuElementId.of("decline")
    }
}
