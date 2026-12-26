package ru.ruscrafting.farms.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.ItemStack
import ru.arc.menu.MenuElementKind
import ru.arc.paper.menu.*
import ru.arc.paper.menu.DialogTables

/** The Help center's restrained palette and two-column native dialog composition. */
internal object FarmDialogScreens {
    fun screen(session: FarmMenuSession, config: PaperMenuConfiguration, text: (Player, String) -> Component, closeOnEscape: Boolean = false): PaperDialogScreen =
        compose(session, config, text, closeOnEscape).let { screen ->
            screen.copy(body = screen.body.map { it.copy(text = nativeBody(it.text)) })
        }

    private fun compose(session: FarmMenuSession, config: PaperMenuConfiguration, text: (Player, String) -> Component, closeOnEscape: Boolean): PaperDialogScreen {
        val content = session.content()
        val layout = config.catalog.require(session.menuId)
        val market = session.menuId == ArcFarmsMenuPlatform.MARKET
        val rows = buildList {
            content.elements.forEach { (id, entry) ->
                val spec = layout.elements.getValue(id)
                add(DialogRow(id.value, spec.slots.first().index, entry, spec.kind == MenuElementKind.BUTTON && entry.enabled))
            }
            content.regions.forEach { (id, entries) ->
                val slots = layout.regions.getValue(id).slots
                require(entries.size <= slots.size) { "Dialog region exceeds its configured capacity" }
                entries.forEachIndexed { index, entry -> add(DialogRow("${id.value}_$index", slots[index].index, entry, entry.enabled)) }
            }
        }
        val information = rows.filter {
            !it.actionable && it.id in setOf("stats", "workday", "report", "workers", "policy", "license")
        }
        val revision = session.revision
        fun button(
            id: String,
            name: Component,
            tooltip: Component = Component.empty(),
            style: LabelStyle = LabelStyle(ORDINARY),
            action: () -> Unit,
        ) = PaperDialogButton(
            id = PaperDialogActionId.of(id.replace('-', '_')), label = label(name, style),
            tooltip = tooltip, width = if (market) 106 else 230, onClick = {
                if (session.platform.session(session.player) === session && session.revision == revision && !session.pending) {
                    session.revision++
                    val consumedRevision = session.revision
                    action()
                    // Core consumes the whole dialog registration. A rejected/no-op action
                    // must publish fresh buttons too, otherwise even Back stops responding.
                    if (session.platform.session(session.player) === session &&
                        session.revision == consumedRevision && !session.pending) session.platform.refresh(session)
                }
            },
        )
        fun style(row: DialogRow): LabelStyle {
            val informational = row.id in setOf("stats", "workday", "report", "workers", "policy", "license")
            if (row.entry.selected && row.entry.category != FarmMenuCategory.DEFAULT) return LabelStyle(SELECTED, marker = "✔", chevron = true)
            if (!row.entry.enabled && !informational) return LabelStyle(CONTROL, marker = "[Недоступно]")
            return when (session.menuId) {
                ArcFarmsMenuPlatform.MAIN -> when (row.id) {
                    "farm", "lumber", "mine" -> LabelStyle(TELEPORT, chevron = true)
                    "companies" -> LabelStyle(TRADE, chevron = true)
                    else -> LabelStyle(ORDINARY)
                }
                ArcFarmsMenuPlatform.ENTERPRISE_OVERVIEW -> when (row.id) {
                    "farm", "lumber", "mine" -> LabelStyle(DETAIL, chevron = true)
                    else -> LabelStyle(ORDINARY)
                }
                ArcFarmsMenuPlatform.ENTERPRISE_FARM -> when (row.id) {
                    "shares" -> LabelStyle(DETAIL, chevron = true)
                    "market" -> LabelStyle(TRADE, chevron = true)
                    else -> LabelStyle(ORDINARY)
                }
                ArcFarmsMenuPlatform.ENTERPRISE_SHARES -> when {
                    row.id.startsWith("buy-options_") -> LabelStyle(TRADE, chevron = true)
                    row.id == "withdraw" -> LabelStyle(SAVE)
                    else -> LabelStyle(ORDINARY)
                }
                ArcFarmsMenuPlatform.ENTERPRISE_CONFIRM -> when (row.id) {
                    "confirm" -> LabelStyle(SAVE)
                    else -> LabelStyle(ORDINARY)
                }
                ArcFarmsMenuPlatform.ENTERPRISE_PARTICIPATION -> when (row.id) {
                    "steady", "team", "challenge" -> if (row.entry.selected) {
                        LabelStyle(SELECTED, marker = "✔")
                    } else {
                        LabelStyle(AVAILABLE, marker = "○")
                    }
                    "confirm" -> LabelStyle(SAVE)
                    else -> LabelStyle(ORDINARY)
                }
                ArcFarmsMenuPlatform.FARM_PERKS -> if (row.id.startsWith("offers_")) {
                    LabelStyle(when (row.entry.category) {
                        FarmMenuCategory.FOOD -> TRADE
                        FarmMenuCategory.PREMIUM_PERK -> PROGRESSION
                        else -> DETAIL
                    }, chevron = true)
                } else LabelStyle(ORDINARY)
                ArcFarmsMenuPlatform.MARKET -> when (row.id) {
                    "accept" -> LabelStyle(SAVE)
                    "decline" -> LabelStyle(CONTROL)
                    else -> LabelStyle(ORDINARY)
                }
                else -> LabelStyle(ORDINARY)
            }
        }
        fun headingColor(row: DialogRow): TextColor = if (session.menuId == ArcFarmsMenuPlatform.MAIN) {
            when (row.id) {
                "farm", "lumber", "mine" -> TELEPORT
                "companies" -> TRADE
                else -> TITLE
            }
        } else TITLE
        val detail = session.detailSlot?.let { slot -> rows.firstOrNull { it.slot == slot } }
        if (detail != null || session.showInformation) {
            val detailTitleColor = detail?.let { style(it).color } ?: DETAIL
            return PaperDialogScreen(
                id = "farms.${session.menuId.value}.detail",
                title = recolor(detail?.let { name(it.entry.item) } ?: text(session.player, "details"), detailTitleColor),
                body = if (detail != null) {
                    val frame = when (detail.entry.category) {
                        FarmMenuCategory.FOOD -> DialogTables.Frame.UNCOMMON
                        FarmMenuCategory.PREMIUM_PERK -> DialogTables.Frame.EPIC
                        else -> DialogTables.Frame.COMMON
                    }
                    if (detail.entry.details.isNotEmpty()) listOf(DialogTables.body(nativeRows(detail.entry.details), headers = null, frame = frame, width = 320, columns = DialogTables.Columns.AUTO))
                    else listOf(DialogTables.framedBody(join(lore(detail.entry.item)), frame = frame, width = 400))
                } else listOf(DialogTables.body(information.map { row -> nativeBody(name(row.entry.item)) to nativeBody(join(lore(row.entry.item))) }, headers = null, frame = DialogTables.Frame.COMMON, width = 400, columns = DialogTables.Columns.AUTO)),
                buttons = buildList {
                    if (session.menuId == ArcFarmsMenuPlatform.FARM_PERKS && detail?.actionable == true) {
                        add(button("buy_perk", text(session.player, if (detail.entry.category == FarmMenuCategory.FOOD) "buy-food" else "buy-perk"), style = LabelStyle(SAVE)) {
                            if (ClickType.LEFT in detail.entry.acceptedClicks) {
                                detail.entry.onClick.handle(FarmMenuClickContext(session.player, session, detail.slot))
                            }
                        })
                    }
                },
                exitButton = button("detail_back", text(session.player, "back"), style = LabelStyle(CONTROL)) { session.close() }
                    .copy(width = 200), columns = 1,
            )
        }
        val notice = content.expedition
        val intro = when {
            market -> {
                val heading = if (rows.any { it.id == "accept" }) "intro.market" else "intro.market-active"
                DialogTables.groupedFactsBody(
                    listOf(DialogTables.FactsGroup(text(session.player, heading), nativeRows(content.summary))),
                    DialogTables.PanelSpec(DialogTables.PanelSkin.EVERGREEN, 256, 1, fitContent = true),
                )
            }
            notice == null -> PaperDialogBody(restyle(text(session.player, "intro.${session.menuId.value}")), 468)
            else -> DialogTables.filledBody(
                rows = listOf(listOf(nativeBody(notice.status))), headers = null, width = 320, columnWeights = listOf(1),
            )
        }
        val body = mutableListOf(intro)
        val farmShop = session.menuId == ArcFarmsMenuPlatform.FARM_PERKS
        if (!market && content.summary.isNotEmpty()) body += DialogTables.filledBody(
            rows = nativeRows(content.summary).map { (label, value) -> listOf(label, value) },
            headers = null,
            width = if (farmShop) FARM_SHOP_TABLE_WIDTH else 320,
            columnWeights = listOf(1, 1),
        )
        val catalog = rows.mapNotNull { row ->
            row.entry.catalogValue?.let { recolor(name(row.entry.item), BODY) to it.color(TRADE).decoration(TextDecoration.ITALIC, false) }
        }
        if (catalog.isNotEmpty()) body += DialogTables.body(
            catalog, headers = null, frame = DialogTables.Frame.LEGENDARY,
            width = FARM_SHOP_TABLE_WIDTH, columns = DialogTables.Columns.LABEL_WIDE,
        )
        val buttons = mutableListOf<PaperDialogButton>()
        notice?.travel?.let { travel ->
            buttons += button("expedition", text(session.player, "expedition.travel"), nativeBody(notice.tooltip),
                LabelStyle(TELEPORT, chevron = true), travel)
        }
        var back: PaperDialogButton? = null
        rows.forEach { row ->
            val item = session.feedback[row.slot] ?: row.entry.item
            val lines = lore(item)
            val title = name(item)
            val tooltip = join(lines)
            if (content.summary.isEmpty() && row.actionable && row.id != "back" && session.menuId in setOf(
                    ArcFarmsMenuPlatform.MAIN, ArcFarmsMenuPlatform.ENTERPRISE_FARM,
                    ArcFarmsMenuPlatform.ENTERPRISE_PARTICIPATION,
                )) {
                    lines.firstOrNull { plain.serialize(it).isNotBlank() }?.let {
                    body += PaperDialogBody(join(listOf(recolor(title, headingColor(row)), it)), 468)
                }
            }
            val dispatch = {
                if (ClickType.LEFT in row.entry.acceptedClicks && row.entry.enabled) {
                    row.entry.onClick.handle(FarmMenuClickContext(session.player, session, row.slot))
                }
            }
            when {
                row in information -> Unit
                row.id == "back" -> {
                    back = button("back", text(session.player, "back"), tooltip, LabelStyle(CONTROL), dispatch)
                        .copy(width = 200)
                }
                row.id == "confirm" -> {
                    // Price, license loss and voting terms stay visible before the action.
                    body += PaperDialogBody(join(listOf(recolor(title, TITLE)) + lines), 468)
                    if (row.actionable) buttons += button(row.id, title, tooltip, style(row), dispatch)
                }
                row.id == "balance" && content.summary.isNotEmpty() -> Unit
                row.id in setOf("header", "summary", "balance", "order", "status", "holding", "account") ->
                    body.add(PaperDialogBody(join(listOf(recolor(title, TITLE)) + lines), 468))
                row.actionable -> buttons += button(row.id, title, tooltip, style(row)) {
                    if (session.menuId == ArcFarmsMenuPlatform.FARM_PERKS) {
                        session.detailSlot = row.slot; session.platform.refresh(session)
                    } else dispatch()
                }
                else -> buttons += button("info_${row.id}", title, tooltip, style(row)) {
                    session.showInformation = false; session.detailSlot = row.slot; session.platform.refresh(session)
                }
            }
        }
        if (information.isNotEmpty() && content.summary.isEmpty()) buttons += button("details", text(session.player, "details"), style = LabelStyle(DETAIL, chevron = true)) {
            session.detailSlot = null; session.showInformation = true; session.platform.refresh(session)
        }
        if (back == null && closeOnEscape) {
            back = button("close", text(session.player, "close"), style = LabelStyle(CONTROL)) { session.close() }
                .copy(width = 200, closeDialogBeforeAction = true)
        }
        return PaperDialogScreen(
            id = "farms.${session.menuId.value}",
            title = recolor(content.title, if (session.menuId == ArcFarmsMenuPlatform.FARM_PERKS) TRADE else TITLE), body = body,
            buttons = buttons, exitButton = back, columns = if (buttons.size == 1) 1 else 2,
        )
    }

    private fun name(item: ItemStack) = item.itemMeta.displayName()
        ?: ru.ruscrafting.farms.config.MinecraftRussianLocale.render(MaterialRules.itemComponent(item.type))
    private fun nativeRows(rows: List<Pair<Component, Component>>) = rows.map { nativeBody(it.first) to nativeBody(it.second) }
    internal fun nativeBody(value: Component): Component = restyle(value)
    internal fun nativeControl(value: Component): Component = recolor(value, CONTROL)

    internal fun lore(item: ItemStack): List<Component> = item.itemMeta.lore().orEmpty()
        .filterNot { plain.serialize(it).contains("[▶]") }
        .dropLastWhile { plain.serialize(it).isBlank() }
        .map { restyle(it).decoration(TextDecoration.ITALIC, false) }
    private fun join(lines: List<Component>) = Component.join(JoinConfiguration.newlines(), lines)
    private data class LabelStyle(
        val color: TextColor,
        val marker: String? = null,
        val chevron: Boolean = false,
    )

    private fun label(value: Component, style: LabelStyle): Component {
        val styled = recolor(value, style.color)
        val plainValue = plain.serialize(value).trimStart()
        val alreadyMarked = plainValue.startsWith("✔") || plainValue.startsWith("○")
        val prefix = style.marker?.takeUnless { alreadyMarked }?.let { Component.text("$it ").color(style.color) }
        val suffix = if (style.chevron && !plain.serialize(value).trimEnd().endsWith("›")) Component.text(" ›").color(style.color) else null
        return (prefix?.append(styled) ?: styled).let { suffix?.let(it::append) ?: it }
    }

    private fun recolor(value: Component, color: TextColor, root: Boolean = true): Component {
        val source = value.color()
        val tinted = if (root || source?.value() in AUTHORED_NEUTRALS) value.color(color) else value
        return tinted.decoration(TextDecoration.ITALIC, false)
            .children(tinted.children().map { recolor(it, color, root = false) })
    }

    private fun restyle(value: Component): Component {
        val source = value.color()
        val restyled = if (source?.value() in AUTHORED_NEUTRALS) value.color(BODY) else value
        return restyled.decoration(TextDecoration.ITALIC, false)
            .children(restyled.children().map(::restyle))
    }
    private data class DialogRow(val id: String, val slot: Int, val entry: FarmMenuEntry, val actionable: Boolean)
    private val plain = PlainTextComponentSerializer.plainText()
    private val TITLE = TextColor.color(0xffb277)
    private val TELEPORT = TextColor.color(0x92bed8)
    private const val FARM_SHOP_TABLE_WIDTH = 280
    private val TRADE = TextColor.color(0xf4d87a)
    private val PROGRESSION = TextColor.color(0xc4abff)
    private val DETAIL = TextColor.color(0xc4a7e7)
    private val AVAILABLE = TextColor.color(0xffffff)
    private val SELECTED = TextColor.color(0x9bd48d)
    private val SAVE = TextColor.color(0x9bd48d)
    private val CONTROL = TextColor.color(0xffffff)
    private val BODY = TextColor.color(0xe8dfd2)
    private val ORDINARY = TextColor.color(0xd7b486)
    private val AUTHORED_NEUTRALS = setOf(
        0x20252b, 0x555555, 0x666666, 0x707070, 0x707a76, 0x77736d, 0x777777,
        0x8c8c8c, 0x969696, 0x9aa8b7, 0xaaaaaa, 0xaaa49a, 0xb8b8b8, 0xb8c8c0,
        0xc9c3ba, 0xd0d0d0,
    )
}
