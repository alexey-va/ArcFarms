package ru.ruscrafting.farms.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MineLocationKeys
import ru.ruscrafting.farms.paper.farm.admin.FarmWorldAdminService

class ArcFarmsCommand(
    private val service: ArcFarmsService,
    private val locale: ArcFarmsLocale,
    private val menu: ArcFarmsMenu,
    private val reload: () -> java.util.concurrent.CompletableFuture<Unit>,
) : CommandExecutor, TabCompleter {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        return try {
            execute(sender, args)
        } catch (failure: Exception) {
            service.reportCommandFailure(sender, label, failure)
            true
        }
    }

    private fun execute(sender: CommandSender, args: Array<out String>): Boolean {
        if (args.isEmpty()) {
            val player = sender as? Player
            if (player == null) sender.sendMessage(locale.render(MessageKey.HELP, sender)) else menu.open(player)
            return true
        }
        when (args[0].lowercase()) {
            "status" -> sendStatus(sender)
            "top" -> sendTop(sender, args.getOrNull(1))
            "travel" -> travel(sender, args.getOrNull(1))
            "expedition" -> if (sender is Player) service.travelToExpedition(sender)
                else sender.sendMessage(locale.render(MessageKey.PLAYER_ONLY, sender))
            "reload" -> reload(sender)
            "admin" -> admin(sender, args.drop(1))
            "debug" -> debug(sender, args.drop(1))
            else -> sender.sendMessage(locale.render(MessageKey.HELP, sender))
        }
        return true
    }

    private fun travel(sender: CommandSender, rawKind: String?) {
        val player = sender as? Player
        if (player == null) {
            sender.sendMessage(locale.render(MessageKey.PLAYER_ONLY, sender))
            return
        }
        val kind = parseKind(rawKind)
        if (kind == null) {
            sender.sendMessage(locale.render(MessageKey.BAD_ACTIVITY, sender))
            return
        }
        service.travel(player, kind)
    }

    private fun sendStatus(sender: CommandSender) {
        val statuses = service.statuses()
        sender.sendMessage(locale.render(MessageKey.STATUS_HEADER, sender))
        val workday = service.workday()
        if (workday == null) {
            sender.sendMessage(locale.render(MessageKey.STATUS_WORKDAY_LOADING, sender))
        } else {
            sender.sendMessage(
                locale.render(
                    MessageKey.STATUS_WORKDAY,
                    sender,
                    mapOf(
                        "cycle" to locale.text(workday.cycle),
                        "done" to locale.text(workday.completed.size),
                        "total" to locale.text(ActivityKind.entries.size),
                        "activity" to activityName(workday.recommended(), sender),
                    ),
                ),
            )
        }
        if (statuses.isEmpty()) {
            val key = if (ActivityKind.entries.any(service::canNavigate)) MessageKey.STATUS_RELAY else MessageKey.STATUS_EMPTY
            sender.sendMessage(locale.render(key, sender))
            return
        }
        statuses.forEach { status ->
            sender.sendMessage(
                locale.render(
                    MessageKey.STATUS_ENTRY,
                    sender,
                    mapOf(
                        "name" to if (status.kind == ActivityKind.MINE) {
                            locale.renderPath("route.mine.${status.id}", sender)
                        } else {
                            activityName(status.kind, sender)
                        },
                        "phase" to locale.renderPath(status.phasePath, sender),
                        "progress" to locale.text(status.progress),
                    ),
                ),
            )
        }
    }

    private fun sendTop(sender: CommandSender, rawKind: String?) {
        val kind = parseKind(rawKind)
        if (kind == null) {
            sender.sendMessage(locale.render(MessageKey.BAD_ACTIVITY, sender))
            return
        }
        val entries = service.leaderboard(kind)
        sender.sendMessage(
            locale.render(MessageKey.TOP_HEADER, sender, mapOf("activity" to activityName(kind, sender))),
        )
        if (entries.isEmpty()) {
            sender.sendMessage(locale.render(MessageKey.TOP_EMPTY, sender))
            return
        }
        entries.forEachIndexed { index, (playerId, amount) ->
            val playerName = Bukkit.getOfflinePlayer(playerId).name ?: playerId.toString().take(8)
            sender.sendMessage(
                locale.render(
                    MessageKey.TOP_ENTRY,
                    sender,
                    mapOf(
                        "place" to locale.text(index + 1),
                        "player" to Component.text(playerName),
                        "amount" to locale.text(amount),
                    ),
                ),
            )
        }
    }

    private fun reload(sender: CommandSender) {
        if (!canManage(sender)) {
            sender.sendMessage(locale.render(MessageKey.NO_PERMISSION, sender))
            return
        }
        reload().whenComplete { _, failure ->
            // The plugin completes admitted reloads on Paper. Cancellation after disable is silent.
            if (!org.bukkit.Bukkit.isPrimaryThread()) return@whenComplete
            if (failure == null) sender.sendMessage(locale.render(MessageKey.RELOAD_OK, sender))
            else sender.sendMessage(locale.render(MessageKey.RELOAD_FAILED, sender,
                mapOf("reason" to locale.text(failure.cause?.message ?: failure.message ?: "unknown"))))
        }
    }

    private fun admin(sender: CommandSender, args: List<String>) {
        val action = args.firstOrNull()?.lowercase()
        if (!canManage(sender) && !(action == "edit" && canEdit(sender))) {
            sender.sendMessage(locale.render(MessageKey.NO_PERMISSION, sender))
            return
        }
        if (action == null) {
            val status = service.adminStatus()
            val state = if (status.ready) MessageKey.ADMIN_READY else MessageKey.ADMIN_PAUSED
            sender.sendMessage(locale.render(MessageKey.ADMIN_SUMMARY, sender, mapOf(
                "state" to locale.render(state, sender),
                "farms" to locale.text(status.farms),
                "mines" to locale.text(status.mines),
                "pending" to locale.text(status.storage.pendingRequests),
            )))
            return
        }
        if (action == "qa") {
            if (sender is Player) qa(sender, args.drop(1))
            else sender.sendMessage(locale.render(MessageKey.PLAYER_ONLY, sender))
            return
        }
        if (action == "help") {
            sender.sendMessage(locale.render(MessageKey.ADMIN_HELP, sender))
            return
        }
        if (action == "expeditions") {
            MineExpeditionAdminCommand(service, locale).execute(sender, args.drop(1))
            return
        }
        if (args.requestsHelp()) {
            val zone = args.getOrNull(1)?.takeUnless { it.equals("help", true) }
            when (action) {
                "edit" -> sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_EDIT, sender))
                "inspect" -> sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_INSPECT, sender))
                "point" -> sendPointHelp(sender, zone)
                "unmanage" -> sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_UNMANAGE, sender))
                "blockreset" -> sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_BLOCKRESET, sender))
                "backup" -> sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_BACKUP, sender))
                "stage" -> sendStageHelp(sender, zone)
                "next" -> sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_NEXT, sender))
                "finish" -> sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_FINISH, sender))
                "event" -> sendEventHelp(sender, zone)
                "route" -> sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_ROUTE, sender))
                "worksite" -> sendWorksiteAdminHelp(sender)
                in ADMIN_SHORTCUTS -> sendShortcutHelp(sender, action)
                else -> sender.sendMessage(locale.render(MessageKey.ADMIN_HELP, sender))
            }
            return
        }
        if (action == "worksite") {
            worksiteAdmin(sender, args.drop(1))
            return
        }
        val player = sender as? Player
        if (player == null) {
            sender.sendMessage(locale.render(MessageKey.PLAYER_ONLY, sender))
            return
        }
        when (action) {
            "edit" -> service.toggleAdminEdit(player)
            "inspect" -> service.toggleAdminInspect(player)
            "point" -> {
                val zone = args.getOrNull(1)
                if (zone != null && isMineZone(zone)) {
                    if (args.size == 2) {
                        if (!sendMinePoints(sender, requireNotNull(zone))) sendMinePointHelp(sender, zone)
                        return
                    }
                    val point = args.getOrNull(2)?.let(MineLocationKeys::canonical)
                    if (point == null || args.size > 4) {
                        sendMinePointHelp(sender, zone)
                        return
                    }
                    when (args.getOrNull(3)?.lowercase()) {
                        null -> service.adminSetMinePoint(player, zone, point)
                        "clear", "remove" -> service.adminClearMinePoint(player, zone, point)
                        else -> sendMinePointHelp(sender, zone)
                    }
                    return
                }
                if (zone != null && args.size == 2) {
                    if (!sendFarmPoints(sender, zone)) sendPointHelp(sender, zone)
                    return
                }
                val point = args.getOrNull(2)?.let(::parsePoint)
                if (zone == null || point == null) {
                    sender.sendMessage(locale.render(MessageKey.ADMIN_HELP, sender))
                    return
                }
                if (args.size > 4) {
                    sendPointHelp(sender, zone)
                    return
                }
                when (args.getOrNull(3)?.lowercase()) {
                    null -> service.adminSetFarmPoint(player, zone, point)
                    "clear", "remove" -> service.adminClearFarmPoint(player, zone, point)
                    else -> sendPointHelp(sender, zone)
                }
            }
            "unmanage" -> {
                val zone = args.getOrNull(1)
                if (zone == null) sender.sendMessage(locale.render(MessageKey.ADMIN_HELP, sender))
                else service.adminUnmanageSelection(player, zone)
            }
            "blockreset" -> {
                val zone = args.getOrNull(1)
                if (zone == null) {
                    sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_BLOCKRESET, sender))
                } else {
                    when (args.getOrNull(2)?.lowercase()) {
                        null -> service.adminStartFarmBlockReset(player, zone)
                        "status" -> service.adminFarmBlockResetStatus(player, zone)
                        else -> sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_BLOCKRESET, sender))
                    }
                }
            }
            "backup" -> {
                val zone = args.getOrNull(1)
                if (zone == null) {
                    sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_BACKUP, sender))
                } else {
                    when (args.getOrNull(2)?.lowercase()) {
                        "save" -> service.adminSaveFarmBackup(player, zone)
                        "list" -> service.adminListFarmBackups(player, zone)
                        "status" -> service.adminFarmBackupStatus(player, zone)
                        "restore" -> args.getOrNull(3)?.let { service.adminRestoreFarmBackup(player, zone, it) }
                            ?: sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_BACKUP, sender))
                        else -> sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_BACKUP, sender))
                    }
                }
            }
            "stage" -> {
                val zone = args.getOrNull(1)
                val stage = args.getOrNull(2)
                if (zone == null || stage == null) {
                    sender.sendMessage(locale.render(MessageKey.ADMIN_HELP, sender))
                    return
                }
                service.adminSetFarmStageAsync(player, zone, stage)
            }
            "next" -> {
                val zone = args.getOrNull(1)
                if (zone == null) sender.sendMessage(locale.render(MessageKey.ADMIN_HELP, sender))
                else service.adminAdvanceFarmAsync(player, zone)
            }
            "finish" -> {
                val zone = args.getOrNull(1)
                if (zone == null) sender.sendMessage(locale.render(MessageKey.ADMIN_HELP, sender))
                else service.adminSetFarmStageAsync(player, zone, "complete")
            }
            "event" -> {
                val zone = args.getOrNull(1)
                val rawEvent = args.getOrNull(2)
                if (zone != null && isMineZone(zone)) {
                    if (rawEvent?.equals("power_failure", ignoreCase = true) == true) {
                        sendEventHelp(sender, zone)
                        return
                    }
                    val event = rawEvent?.let { raw ->
                        service.mineIncidentIds().firstOrNull { it.equals(raw, ignoreCase = true) }
                    }
                    if (event == null) {
                        sendEventHelp(sender, zone)
                        return
                    }
                    val values = mapOf(
                        "activity" to locale.text(ActivityKind.MINE.name.lowercase()),
                        "zone" to locale.text(zone),
                        "incident" to locale.renderPath("mine.incident-name.${event.lowercase()}", sender),
                    )
                    service.adminSetMineIncidentAsync(player,
                        service.mineZoneIds().first { it.equals(zone, ignoreCase = true) }, event).whenComplete { result, failure ->
                        if (!Bukkit.isPrimaryThread() || !player.isOnline) return@whenComplete
                        val started = failure == null && result == true
                        sender.sendMessage(locale.renderPath(
                            if (started) "admin.worksite.incident-started" else "admin.worksite.incident-rejected", sender, values))
                        if (!started) sendMinePlacementFailure(sender, zone, event)
                    }
                } else {
                    val event = rawEvent?.lowercase()
                    if (zone == null || event !in EVENT_STAGES) {
                        sender.sendMessage(locale.render(MessageKey.ADMIN_HELP, sender))
                        return
                    }
                    service.adminSetFarmStageAsync(player, zone, requireNotNull(event))
                }
            }
            "route" -> {
                val zone = args.getOrNull(1)
                val operation = args.getOrNull(2)?.lowercase()
                val routeName = args.getOrNull(3)?.lowercase() ?: "main"
                if (zone == null || operation == null) {
                    sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_ROUTE, sender))
                    return
                }
                when (operation) {
                    "start" -> service.adminStartFarmRoute(player, zone, routeName)
                    "finish", "save" -> service.adminFinishFarmRoute(player)
                    "cancel" -> service.adminCancelFarmRoute(player)
                    "status" -> service.adminFarmRouteStatus(player, zone, routeName)
                    "clear", "remove" -> service.adminClearFarmRoute(player, zone, routeName)
                    else -> sender.sendMessage(locale.render(MessageKey.ADMIN_HELP_ROUTE, sender))
                }
            }
            "reset-farm" -> args.getOrNull(1)?.let { service.adminSetFarmStageAsync(player, it, "reset") }
                ?: sendShortcutHelp(sender, action)
            "stop-order-cycle" -> args.getOrNull(1)?.let { service.adminStopFarmOrderCycle(player, it) }
                ?: sendShortcutHelp(sender, action)
            "start-order-cycle" -> args.getOrNull(1)?.let { service.adminStartFarmOrderCycle(player, it) }
                ?: sendShortcutHelp(sender, action)
            "save-farm-backup" -> args.getOrNull(1)?.let { service.adminSaveFarmBackup(player, it) }
                ?: sendShortcutHelp(sender, action)
            "list-farm-backups" -> args.getOrNull(1)?.let { service.adminListFarmBackups(player, it) }
                ?: sendShortcutHelp(sender, action)
            "restore-farm-backup" -> {
                val zone = args.getOrNull(1)
                val backupId = args.getOrNull(2)
                if (zone == null || backupId == null) sendShortcutHelp(sender, action)
                else service.adminRestoreFarmBackup(player, zone, backupId)
            }
            "farm-backup-status" -> args.getOrNull(1)?.let { service.adminFarmBackupStatus(player, it) }
                ?: sendShortcutHelp(sender, action)
            "reindex-farm" -> args.getOrNull(1)?.let { service.adminStartFarmBlockReset(player, it) }
                ?: sendShortcutHelp(sender, action)
            "farm-reindex-status" -> args.getOrNull(1)?.let { service.adminFarmBlockResetStatus(player, it) }
                ?: sendShortcutHelp(sender, action)
            else -> sender.sendMessage(locale.render(MessageKey.ADMIN_HELP, sender))
        }
    }

    private fun isLocalConsole(sender: CommandSender) =
        sender is ConsoleCommandSender && sender !is RemoteConsoleCommandSender

    private fun canManage(sender: CommandSender) =
        isLocalConsole(sender) || (sender is Player && sender.isOnline && sender.hasPermission("arcfarms.admin"))

    private fun canEdit(sender: CommandSender) =
        sender is Player && sender.isOnline && FarmWorldAdminService.canEdit(sender)

    private fun debug(sender: CommandSender, args: List<String>) {
        if (!isLocalConsole(sender)) {
            sender.sendMessage(locale.render(MessageKey.NO_PERMISSION, sender))
            return
        }
        if (args.size > 2 || (args.size == 2 && !args[1].equals("status", true))) {
            sender.sendMessage(Component.text("/arcfarms debug [zone] [status]"))
            return
        }
        service.debugSnapshot(args.firstOrNull()).forEach { sender.sendMessage(Component.text(it)) }
    }

    private fun qa(player: Player, args: List<String>) {
        val zone = args.firstOrNull()
        if (zone == null || args.any { it.equals("help", true) }) {
            player.sendMessage(locale.render(MessageKey.ADMIN_DEBUG_HELP, player))
            return
        }
        when (args.getOrNull(1)?.lowercase()) {
            null, "status" -> service.adminDebugFarmStatus(player, zone)
            "point" -> if (!sendFarmPoints(player, zone)) {
                player.sendMessage(locale.render(MessageKey.ADMIN_ZONE_UNKNOWN, player, mapOf("zone" to locale.text(zone))))
            }
            "show", "markers" -> service.adminShowFarmGuidance(player, zone)
            "next", "resolve" -> service.adminAdvanceFarmAsync(player, zone)
            "finish" -> service.adminSetFarmStageAsync(player, zone, "complete")
            "reset" -> service.adminSetFarmStageAsync(player, zone, "reset")
            "contract" -> {
                val orderId = args.getOrNull(2)
                if (orderId == null) player.sendMessage(locale.render(MessageKey.ADMIN_DEBUG_HELP, player))
                else service.adminSetFarmContract(player, zone, orderId)
            }
            "stage" -> {
                val stage = args.getOrNull(2)
                if (stage == null) player.sendMessage(locale.render(MessageKey.ADMIN_DEBUG_HELP, player))
                else service.adminSetFarmStageAsync(player, zone, stage)
            }
            "event" -> {
                val event = args.getOrNull(2)?.lowercase()
                if (event !in EVENT_STAGES) {
                    player.sendMessage(locale.render(MessageKey.ADMIN_DEBUG_HELP, player))
                } else {
                    service.adminSetFarmStageAsync(player, zone, requireNotNull(event))
                }
            }
            "give" -> {
                val kind = args.getOrNull(2)?.lowercase()
                if (kind !in setOf("tool", "seeds", "water", "archery")) {
                    player.sendMessage(locale.render(MessageKey.ADMIN_DEBUG_HELP, player))
                } else {
                    service.adminGiveFarmSupply(player, zone, requireNotNull(kind))
                }
            }
            else -> player.sendMessage(locale.render(MessageKey.ADMIN_DEBUG_HELP, player))
        }
    }

    private fun sendFarmPoints(sender: CommandSender, zone: String): Boolean {
        val points = service.adminFarmPoints(zone) ?: return false
        val overridden = service.adminOverriddenFarmPoints(zone).orEmpty()
        sender.sendMessage(locale.render(MessageKey.ADMIN_POINTS_HEADER, sender, mapOf("zone" to locale.text(zone))))
        points.forEach { (kind, point) ->
            sender.sendMessage(
                locale.render(
                    MessageKey.ADMIN_POINTS_ENTRY,
                    sender,
                    mapOf(
                        "point" to locale.renderPath("admin.point.${kind.name.lowercase()}", sender),
                        "world" to locale.text(point.world),
                        "x" to locale.text("%.2f".format(java.util.Locale.ROOT, point.x)),
                        "y" to locale.text("%.2f".format(java.util.Locale.ROOT, point.y)),
                        "z" to locale.text("%.2f".format(java.util.Locale.ROOT, point.z)),
                        "source" to locale.renderPath(
                            if (kind in overridden) "admin.point-source.override" else "admin.point-source.default",
                            sender,
                        ),
                    ),
                ),
            )
        }
        return true
    }

    private fun sendMinePoints(sender: CommandSender, zone: String): Boolean {
        val points = service.adminMinePoints(zone) ?: return false
        sender.sendMessage(locale.renderPath("admin.mine-points.header", sender, mapOf("zone" to locale.text(zone))))
        (points.workshop + points.workings).forEach { (kind, point) ->
            sender.sendMessage(
                locale.renderPath(
                    "admin.mine-points.entry",
                    sender,
                    mapOf(
                        "point" to locale.renderPath("admin.mine-point.$kind", sender),
                        "world" to locale.text(point.world),
                        "x" to locale.text("%.2f".format(java.util.Locale.ROOT, point.x)),
                        "y" to locale.text("%.2f".format(java.util.Locale.ROOT, point.y)),
                        "z" to locale.text("%.2f".format(java.util.Locale.ROOT, point.z)),
                        "yaw" to locale.text("%.0f".format(java.util.Locale.ROOT, point.yaw)),
                    ),
                ),
            )
        }
        if (points.workshop.isEmpty() && points.workings.isEmpty()) {
            sender.sendMessage(locale.renderPath("admin.mine-points.empty", sender))
        }
        return true
    }

    private fun sendMinePlacementFailure(sender: CommandSender, zone: String, rawIncident: String): Boolean {
        val type = MineIncidentType.entries.firstOrNull { it.name.equals(rawIncident, true) } ?: return false
        val selected = listOfNotNull(service.mineIncidentDiagnostics(zone, type))
        if (selected.isEmpty()) return false
        sender.sendMessage(locale.renderPath("admin.mine-placement.header", sender, mapOf("zone" to locale.text(zone))))
        selected.forEach { report ->
            val id = report.type.name.lowercase()
            val reasons = if (report.rejected.isEmpty()) {
                locale.renderPath("admin.mine-placement.no-rejection-details", sender)
            } else {
                report.rejected.entries.sortedByDescending { it.value }.map { (reason, count) ->
                    val path = "admin.mine-placement.reason.$reason"
                    val values = mapOf("count" to locale.text(count))
                    val rendered = locale.renderPath(path, sender, values)
                    if (PlainTextComponentSerializer.plainText().serialize(rendered) == path)
                        locale.renderPath("admin.mine-placement.reason.unsuitable", sender, values) else rendered
                }.foldIndexed(Component.empty()) { index, result, reason ->
                    result.append(if (index == 0) Component.empty() else Component.text(", "))
                        .append(reason)
                }
            }
            sender.sendMessage(locale.renderPath("admin.mine-placement.entry", sender, mapOf(
                "event" to locale.renderPath("mine.incident-name.$id", sender),
                "usable" to locale.text(report.usable),
                "required" to locale.text(report.required),
                "considered" to locale.text(report.considered),
                "requirement" to locale.renderPath("admin.mine-placement.requirement.$id", sender),
                "reasons" to reasons,
            )))
        }
        return true
    }

    private fun sendPointHelp(sender: CommandSender, zone: String?) {
        sender.sendMessage(
            locale.render(
                MessageKey.ADMIN_POINT_HELP_HEADER,
                sender,
                mapOf("zone" to locale.text(zone ?: "…")),
            ),
        )
        FarmPointKind.entries.forEach { kind ->
            sender.sendMessage(
                locale.render(
                    MessageKey.ADMIN_POINT_HELP_ENTRY,
                    sender,
                    mapOf(
                        "id" to locale.text(pointArgument(kind)),
                        "point" to locale.renderPath("admin.point.${kind.name.lowercase()}", sender),
                        "description" to locale.renderPath("admin.point-description.${kind.name.lowercase()}", sender),
                    ),
                ),
            )
        }
        sender.sendMessage(locale.render(MessageKey.ADMIN_POINT_HELP_FOOTER, sender))
    }

    private fun sendMinePointHelp(sender: CommandSender, zone: String?) {
        sender.sendMessage(locale.renderPath("admin.mine-point-help.header", sender, mapOf("zone" to locale.text(zone ?: "…"))))
        MineLocationKeys.all.forEach { kind ->
            sender.sendMessage(
                locale.renderPath(
                    "admin.mine-point-help.entry",
                    sender,
                    mapOf(
                        "id" to locale.text(kind),
                        "point" to locale.renderPath("admin.mine-point.$kind", sender),
                        "description" to locale.renderPath("admin.mine-point-description.$kind", sender),
                    ),
                ),
            )
        }
        sender.sendMessage(locale.renderPath("admin.mine-point-help.footer", sender))
    }

    private fun sendStageHelp(sender: CommandSender, zone: String?) {
        sender.sendMessage(
            locale.render(
                MessageKey.ADMIN_STAGE_HELP_HEADER,
                sender,
                mapOf("zone" to locale.text(zone ?: "…")),
            ),
        )
        STAGE_STAGES.forEach { stage ->
            sender.sendMessage(
                locale.render(
                    MessageKey.ADMIN_STAGE_HELP_ENTRY,
                    sender,
                    mapOf(
                        "id" to locale.text(stage),
                        "stage" to locale.renderPath("admin.stage.$stage", sender),
                        "description" to locale.renderPath("admin.stage-description.$stage", sender),
                    ),
                ),
            )
        }
    }

    private fun sendEventHelp(sender: CommandSender, zone: String?) {
        sender.sendMessage(
            locale.render(
                MessageKey.ADMIN_EVENT_HELP_HEADER,
                sender,
                mapOf("zone" to locale.text(zone ?: "…")),
            ),
        )
        if (isMineZone(zone)) {
            service.mineIncidentIds().forEach { incident ->
                val id = incident.lowercase()
                sender.sendMessage(
                    locale.render(
                        MessageKey.ADMIN_EVENT_HELP_ENTRY,
                        sender,
                        mapOf(
                            "id" to locale.text(incident),
                            "event" to locale.renderPath("mine.incident-name.$id", sender),
                            "description" to locale.renderPath("mine.guidance.$id", sender),
                        ),
                    ),
                )
            }
            return
        }
        EVENT_STAGES.forEach { event ->
            val careType = CARE_EVENT_TYPES[event]
            val description = if (careType == null) {
                locale.renderPath("admin.event-description.$event", sender)
            } else {
                locale.renderPath("care.${careType.name.lowercase()}.instruction", sender)
            }
            sender.sendMessage(
                locale.render(
                    MessageKey.ADMIN_EVENT_HELP_ENTRY,
                    sender,
                    mapOf(
                        "id" to locale.text(event),
                        "event" to locale.renderPath("admin.stage.$event", sender),
                        "description" to description,
                    ),
                ),
            )
        }
    }

    private fun sendShortcutHelp(sender: CommandSender, action: String) {
        sender.sendMessage(
            locale.render(
                MessageKey.ADMIN_HELP_SHORTCUT,
                sender,
                mapOf(
                    "command" to locale.text(action),
                    "arguments" to locale.text(if (action == "restore-farm-backup") "zone id" else "zone"),
                    "description" to locale.renderPath("admin.shortcut-description.$action", sender),
                ),
            ),
        )
    }

    private fun worksiteAdmin(sender: CommandSender, args: List<String>) {
        val kind = parseKind(args.getOrNull(0))?.takeIf { it != ActivityKind.FARM }
        val admin = kind?.let(service.worksiteAdmins::handler)
        val zone = args.getOrNull(1)
        val operation = args.getOrNull(2)?.lowercase()
        if (admin == null || zone == null || operation == null) {
            sendWorksiteAdminHelp(sender)
            return
        }
        val values = mutableMapOf("activity" to locale.text(kind.name.lowercase()), "zone" to locale.text(zone))
        when (operation) {
            "status" -> {
                val status = admin.status(zone)
                if (status == null) {
                    sender.sendMessage(locale.renderPath("admin.worksite.unknown", sender, values))
                } else {
                    values += mapOf(
                        "phase" to locale.text(status.phase.lowercase()),
                        "sequence" to locale.text(status.sequence),
                        "incident" to locale.text(status.incident?.lowercase() ?: "—"),
                        "progress" to locale.text(status.objective?.let { "${it.completed}/${it.required}" } ?: "—"),
                    )
                    sender.sendMessage(locale.renderPath("admin.worksite.status", sender, values))
                }
            }
            "start" -> {
                val player = sender as? Player
                if (player == null) {
                    sender.sendMessage(locale.render(MessageKey.PLAYER_ONLY, sender))
                } else {
                    sender.sendMessage(
                        locale.renderPath(
                            if (admin.start(zone, player)) "admin.worksite.started" else "admin.worksite.rejected",
                            sender,
                            values,
                        ),
                    )
                }
            }
            "incident" -> {
                val incident = args.getOrNull(3)
                values["incident"] = locale.text(incident?.lowercase() ?: "—")
                val player = sender as? Player
                if (player == null) {
                    sender.sendMessage(locale.render(MessageKey.PLAYER_ONLY, sender))
                } else {
                    val result = incident?.let { admin.forceIncidentAsync(zone, it, System.currentTimeMillis()) }
                        ?: java.util.concurrent.CompletableFuture.completedFuture(false)
                    result.whenComplete { accepted, failure ->
                        if (!Bukkit.isPrimaryThread() || !player.isOnline) return@whenComplete
                        sender.sendMessage(locale.renderPath(
                            if (failure == null && accepted == true) "admin.worksite.incident-started" else "admin.worksite.incident-rejected", sender, values))
                    }
                }
            }
            "reindex" -> when (args.getOrNull(3)?.lowercase() ?: "start") {
                "start" -> sender.sendMessage(
                    locale.renderPath(
                        if (admin.startReindex(zone)) "admin.worksite.reindex-started" else "admin.worksite.reindex-rejected",
                        sender,
                        values,
                    ),
                )
                "tick" -> {
                    val tick = admin.tickReindex(zone, 262_144)
                    values += mapOf(
                        "blocks" to locale.text(tick?.scannedBlocks ?: 0),
                        "targets" to locale.text(tick?.indexedTargets ?: 0),
                    )
                    sender.sendMessage(locale.renderPath("admin.worksite.reindex-progress", sender, values))
                }
                "cancel" -> sender.sendMessage(
                    locale.renderPath(
                        if (admin.cancelReindex(zone)) "admin.worksite.reindex-cancelled" else "admin.worksite.reindex-rejected",
                        sender,
                        values,
                    ),
                )
                else -> sendWorksiteAdminHelp(sender)
            }
            else -> sendWorksiteAdminHelp(sender)
        }
    }

    private fun sendWorksiteAdminHelp(sender: CommandSender) {
        sender.sendMessage(locale.renderPath("admin.worksite.help", sender))
    }

    private fun isMineZone(zone: String?): Boolean =
        zone != null && service.mineZoneIds().any { it.equals(zone, ignoreCase = true) }

    private fun eventIds(zone: String?): List<String> =
        if (isMineZone(zone)) service.mineIncidentIds() else EVENT_STAGES

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        alias: String,
        args: Array<out String>,
    ): List<String> {
        if (args.isEmpty()) return emptyList()
        val root = args[0].lowercase()
        if (root == "debug" && !isLocalConsole(sender)) return emptyList()
        val admin = canManage(sender)
        val editor = !admin && canEdit(sender)
        val candidates = when {
            args.size == 1 -> listOf("status", "top", "travel", "expedition") +
                (if (admin) listOf("reload", "admin") else if (editor) listOf("admin") else emptyList()) +
                (if (isLocalConsole(sender)) listOf("debug") else emptyList())
            root == "top" || root == "travel" -> if (args.size == 2) listOf("farm", "lumber", "mine") else emptyList()
            root == "admin" && admin && args.size > 2 && args[1].equals("qa", true) ->
                if (sender is Player) qaCompletions(args.copyOfRange(1, args.size)) else emptyList()
            root == "admin" && admin -> adminCompletions(args) +
                (if (args.size == 2 && sender is Player) listOf("qa") else emptyList())
            root == "admin" && editor -> when {
                args.size == 2 -> listOf("edit")
                args.size == 3 && args[1].equals("edit", true) -> listOf("help")
                else -> emptyList()
            }
            root == "debug" -> when (args.size) {
                2 -> service.farmZoneIds()
                3 -> listOf("status")
                else -> emptyList()
            }
            else -> emptyList()
        }
        return candidates.filter { it.startsWith(args.last(), ignoreCase = true) }
    }

    private fun adminCompletions(args: Array<out String>): List<String> {
        val action = args[1].lowercase()
        if (args.drop(2).dropLast(1).any { it.equals("help", true) }) return emptyList()
        if (action == "worksite" && args.size >= 5 &&
            (parseKind(args[2])?.takeUnless { it == ActivityKind.FARM }?.let(service.worksiteAdmins::handler) == null)) return emptyList()
        return when (args.size) {
            2 -> listOf("help", "edit", "inspect", "point", "unmanage", "blockreset", "backup", "stage", "next", "finish", "event", "route", "worksite", "expeditions") + ADMIN_SHORTCUTS
            3 -> when (action) {
                "expeditions" -> listOf("status", "rebuild", "edit", "factory", "help")
                "worksite" -> listOf("lumber", "mine", "help")
                "edit", "inspect" -> listOf("help")
                "point" -> (service.farmZoneIds() + service.mineZoneIds()) + "help"
                "unmanage", "blockreset", "backup", "stage", "next", "finish", "route",
                in ADMIN_SHORTCUTS -> service.farmZoneIds() + "help"
                "event" -> (service.farmZoneIds() + service.mineZoneIds()) + "help"
                else -> emptyList()
            }
            4 -> when (action) {
                "expeditions" -> when (args[2].lowercase()) {
                    "factory" -> service.mineZoneIds()
                    "rebuild" -> listOf("all", "last_descent", "drilling_ark", "dead_factory")
                    "edit" -> listOf("last_descent", "drilling_ark", "dead_factory")
                    else -> emptyList()
                }
                "worksite" -> parseKind(args[2])?.takeUnless { it == ActivityKind.FARM }?.let(service.worksiteAdmins::zoneIds).orEmpty() + "help"
                "point" -> if (isMineZone(args.getOrNull(2))) service.minePointKinds() + "help" else POINT_ARGUMENTS + "help"
                "stage" -> STAGE_STAGES + "help"
                "event" -> eventIds(args[2]) + "help"
                "route" -> listOf("start", "finish", "cancel", "status", "clear", "help")
                "blockreset" -> listOf("status", "help")
                "backup" -> listOf("save", "list", "status", "restore", "help")
                "unmanage", "next", "finish", in ADMIN_SHORTCUTS -> listOf("help")
                else -> emptyList()
            }
            5 -> when (action) {
                "expeditions" -> if (args[2].equals("factory", true)) MineExpeditionAdminCommand.FACTORY_PRESETS else emptyList()
                "worksite" -> listOf("status", "start", "incident", "reindex", "help")
                "route" -> if (args[3].lowercase() in setOf("start", "status", "clear", "remove")) {
                    (service.adminFarmRouteNames(args[2]) + "main").distinct()
                } else emptyList()
                "point" -> listOf("clear", "remove", "help")
                "backup" -> if (args[3].equals("restore", true)) listOf("help") else emptyList()
                else -> emptyList()
            }
            6 -> if (action == "worksite") when (args[4].lowercase()) {
                "incident" -> parseKind(args[2])?.let(service.worksiteAdmins::handler)?.incidentIds().orEmpty()
                "reindex" -> listOf("start", "tick", "cancel")
                else -> emptyList()
            } else emptyList()
            else -> emptyList()
        }
    }

    private fun qaCompletions(args: Array<out String>): List<String> = when (args.size) {
        2 -> service.farmZoneIds()
        3 -> listOf("status", "contract", "stage", "next", "finish", "event", "give", "show", "point", "reset")
        4 -> when (args[2].lowercase()) {
            "stage" -> listOf("preparation", "planting", "harvesting") + CARE_STAGES +
                listOf("pests", "drought", "giant-crop", "channels", "night-shift", "market", "delivery", "complete", "reset")
            "event" -> EVENT_STAGES
            "give" -> listOf("tool", "seeds", "water", "archery")
            "contract" -> service.farmOrderIds(args[1])
            else -> emptyList()
        }
        else -> emptyList()
    }

    private fun parsePoint(raw: String): FarmPointKind? = when (raw.lowercase()) {
        "tool" -> FarmPointKind.TOOL
        "seeds" -> FarmPointKind.SEEDS
        "water" -> FarmPointKind.WATER
        "archery", "bow" -> FarmPointKind.ARCHERY
        "crates" -> FarmPointKind.CRATES
        "receiving" -> FarmPointKind.RECEIVING
        "food-delivery-portal", "food_delivery_portal", "delivery-portal", "portal" ->
            FarmPointKind.FOOD_DELIVERY_PORTAL
        "cart" -> FarmPointKind.CART
        "customer" -> FarmPointKind.CUSTOMER
        "travel" -> FarmPointKind.TRAVEL
        "hive" -> FarmPointKind.HIVE
        "irrigation" -> FarmPointKind.IRRIGATION
        "covers" -> FarmPointKind.COVERS
        "scarecrows" -> FarmPointKind.SCARECROWS
        "barn", "pen" -> FarmPointKind.PEN
        "perk-vendor", "vendor" -> FarmPointKind.PERK_VENDOR
        "processing", "processing-machine", "workshop" -> FarmPointKind.PROCESSING
        "processing-input", "processing-input-1", "processing-raw" -> FarmPointKind.PROCESSING_INPUT
        "processing-input-2" -> FarmPointKind.PROCESSING_INPUT_2
        "processing-input-3" -> FarmPointKind.PROCESSING_INPUT_3
        "processing-input-4" -> FarmPointKind.PROCESSING_INPUT_4
        "processing-output", "processing-product" -> FarmPointKind.PROCESSING_OUTPUT
        "fire-equipment", "fire-hose", "extinguisher" -> FarmPointKind.FIRE_EQUIPMENT
        "firewood" -> FarmPointKind.FIREWOOD
        "ditch" -> FarmPointKind.DITCH
        "rival-farm", "rival_farm", "neighbor-farm" -> FarmPointKind.RIVAL_FARM
        else -> null
    }

    private fun pointArgument(kind: FarmPointKind): String = when (kind) {
        FarmPointKind.PEN -> "barn"
        FarmPointKind.PERK_VENDOR -> "perk-vendor"
        FarmPointKind.FIRE_EQUIPMENT -> "fire-equipment"
        FarmPointKind.FOOD_DELIVERY_PORTAL -> "food-delivery-portal"
        FarmPointKind.PROCESSING_INPUT -> "processing-input"
        FarmPointKind.PROCESSING_INPUT_2 -> "processing-input-2"
        FarmPointKind.PROCESSING_INPUT_3 -> "processing-input-3"
        FarmPointKind.PROCESSING_INPUT_4 -> "processing-input-4"
        FarmPointKind.PROCESSING_OUTPUT -> "processing-output"
        FarmPointKind.RIVAL_FARM -> "rival-farm"
        else -> kind.name.lowercase()
    }

    private fun List<String>.requestsHelp(): Boolean = drop(1).any { it.equals("help", ignoreCase = true) }

    private fun parseKind(raw: String?): ActivityKind? = when (raw?.lowercase()) {
        "farm" -> ActivityKind.FARM
        "lumber" -> ActivityKind.LUMBER
        "mine" -> ActivityKind.MINE
        else -> null
    }

    private fun activityName(kind: ActivityKind, sender: CommandSender): Component = locale.render(
        when (kind) {
            ActivityKind.FARM -> MessageKey.MENU_FARM_NAME
            ActivityKind.LUMBER -> MessageKey.MENU_LUMBER_NAME
            ActivityKind.MINE -> MessageKey.MENU_MINE_NAME
        },
        sender,
    )

    companion object {
        private val CARE_EVENT_TYPES = linkedMapOf(
            "seeder" to FarmCareType.SEEDER,
            "weeds" to FarmCareType.WEEDS,
            "irrigation" to FarmCareType.IRRIGATION,
            "pollination" to FarmCareType.POLLINATION,
            "covers" to FarmCareType.STORM_COVERS,
            "scarecrows" to FarmCareType.SCARECROWS,
            "animals" to FarmCareType.ANIMAL_RESCUE,
            "ditch-animals" to FarmCareType.DITCH_RESCUE,
            "disease" to FarmCareType.DISEASE,
            "moles" to FarmCareType.MOLES,
            "apples" to FarmCareType.APPLE_HARVEST,
        )
        private val CARE_STAGES = CARE_EVENT_TYPES.keys.toList()
        private val EVENT_STAGES = CARE_STAGES +
            listOf(
                "pests", "drought", "birds", "giant-crop", "channels", "night-shift", "market",
                "food-delivery", "processing", "barn-fire", "frost",
                "boar-breakout", "rival-raid",
                "tornado", "hell-greenhouse",
            )
        private val STAGE_STAGES = listOf("preparation", "planting", "harvesting") +
            EVENT_STAGES + listOf("delivery", "complete", "reset")
        private val POINT_ARGUMENTS = listOf(
            "tool", "seeds", "water", "crates", "receiving", "food-delivery-portal", "cart", "customer", "travel", "hive", "irrigation",
            "covers", "scarecrows", "barn", "archery", "perk-vendor", "processing", "processing-input",
            "processing-input-2", "processing-input-3", "processing-input-4", "processing-output", "fire-equipment",
            "firewood",
            "ditch", "rival-farm",
        )
        private val ADMIN_SHORTCUTS = listOf(
            "reset-farm",
            "stop-order-cycle",
            "start-order-cycle",
            "save-farm-backup",
            "list-farm-backups",
            "restore-farm-backup",
            "farm-backup-status",
            "reindex-farm",
            "farm-reindex-status",
        )
    }
}
