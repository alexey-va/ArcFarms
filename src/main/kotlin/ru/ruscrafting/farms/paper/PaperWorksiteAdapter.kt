package ru.ruscrafting.farms.paper

import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.title.Title
import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.metadata.FixedMetadataValue
import org.bukkit.plugin.Plugin
import ru.arc.paper.api.ArcSidebarHandle
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.config.SCREEN_TITLE_SUBTITLES
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.ActivityStatsIndex
import ru.ruscrafting.farms.domain.EngineResult
import ru.ruscrafting.farms.domain.winner
import ru.ruscrafting.farms.network.ActivityNetworkGateway
import ru.ruscrafting.farms.network.NetworkSignal
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteNetworkPort
import ru.ruscrafting.farms.paper.worksite.WorksitePorts
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.worksite.WorksiteStatsPort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level

/** Shared Paper presentation and infrastructure adapter for every worksite type. */
internal class PaperWorksiteAdapter(
    private val plugin: Plugin,
    private val locale: ArcFarmsLocale,
    private val settings: () -> ArcFarmsConfig,
    private val debug: ArcFarmsDebug,
    private val network: ActivityNetworkGateway,
    private val stats: ActivityStatsIndex,
    private val lifecycleSupervisor: RuntimeTaskSupervisor,
    private val delayedSupervisor: RuntimeTaskSupervisor,
    private val operational: () -> Boolean,
    private val access: (Player, String) -> Boolean,
    private val interaction: (String, Long) -> Boolean,
    private val interactionReset: (String) -> Unit,
    private val interactionResetMatching: (String) -> Unit,
    private val adminEditing: (Player) -> Boolean,
    private val adminInspecting: (Player) -> Boolean,
    private val persist: () -> CompletableFuture<Unit>,
    private val guard: (String, () -> Unit) -> Unit,
    sidebar: ArcSidebarHandle?,
    private val calculate: (() -> Unit) -> CompletableFuture<Unit> = { action ->
        action(); CompletableFuture.completedFuture(Unit)
    },
    private val retainStorage: (() -> CompletableFuture<Unit>) -> Unit = {},
) : WorksiteAccessPort,
    WorksiteAudiencePort,
    WorksiteStatePort,
    WorksiteTaskPort,
    WorksiteStatsPort,
    WorksiteNetworkPort {
    override fun ownStorage(close: () -> CompletableFuture<Unit>) = retainStorage(close)
    fun ports(): WorksitePorts = WorksitePorts(this, this, this, this, this, this)

    private val sidebars = ru.ruscrafting.farms.paper.worksite.WorksiteSidebarController(sidebar)

    private val activeBars = mutableMapOf<ActivityBarKey, BossBar>()

    override fun isOperational(): Boolean = operational()
    override fun hasAccess(player: Player, permission: String): Boolean = access(player, permission)
    override fun allowInteraction(key: String, cooldownMillis: Long): Boolean = interaction(key, cooldownMillis)
    override fun resetInteraction(key: String) = interactionReset(key)
    override fun resetInteractionsContaining(fragment: String) = interactionResetMatching(fragment)
    override fun players(region: ActivityRegion): List<Player> = region.world.players.filter { region.contains(it.location) }
    override fun isAdminEditing(player: Player): Boolean = adminEditing(player)
    override fun isAdminInspecting(player: Player): Boolean = adminInspecting(player)

    override fun sendChat(player: Player, key: MessageKey, values: Map<String, Component>) {
        val message = locale.render(key, player, values)
        player.sendMessage(message)
        debug.message("chat", "player", key.path, player, message)
    }

    override fun sendActionBar(player: Player, key: MessageKey, values: Map<String, Component>) {
        val message = locale.render(key, player, values)
        player.sendActionBar(message)
        debug.message("actionbar", "player", key.path, player, message)
    }

    override fun broadcast(
        regions: Collection<ActivityRegion>,
        key: MessageKey,
        values: Map<String, Component>,
        sound: Sound?,
        title: Boolean,
        valuesForPlayer: ((Player) -> Map<String, Component>)?,
    ) {
        regions.flatMap(::players).distinctBy(Player::getUniqueId).forEach { player ->
            val playerValues = valuesForPlayer?.invoke(player) ?: values
            if (title) {
                showScreenTitle(player, key, playerValues, "local")
            } else {
                val message = locale.render(key, player, playerValues)
                player.sendActionBar(message)
                debug.message("actionbar", "local", key.path, player, message)
            }
            if (sound != null && settings().sounds) player.playSound(player.location, sound, 0.8f, 1.0f)
        }
    }

    override fun showScreenTitle(
        player: Player,
        key: MessageKey,
        values: Map<String, Component>,
        scope: String,
    ) {
        val title = locale.render(key, player, values)
        val subtitleKey = TITLE_SUBTITLES[key]
        val subtitle = subtitleKey?.let { locale.render(it, player, values) } ?: Component.empty()
        showScreenTitle(player, title, subtitle)
        debug.message("title", scope, key.path, player, title)
        if (subtitleKey != null) debug.message("subtitle", scope, subtitleKey.path, player, subtitle)
    }

    private data class ActiveTitle(val untilTick: Int, val subtitle: Component)

    override fun showScreenTitle(player: Player, title: Component, subtitle: Component) {
        val times = Title.Times.times(
            Duration.ofMillis(300),
            Duration.ofSeconds(settings().titleStaySeconds.toLong()),
            Duration.ofMillis(700),
        )
        player.showTitle(Title.title(title, subtitle, times))
        val ticks = (times.fadeIn() + times.stay() + times.fadeOut()).toMillis() / 50
        val active = ActiveTitle(Bukkit.getCurrentTick() + ticks.toInt(), subtitle)
        player.setMetadata(TITLE_UNTIL, FixedMetadataValue(plugin, active))
    }

    override fun isScreenTitleActive(player: Player, expectedSubtitle: Component?): Boolean {
        val value = player.getMetadata(TITLE_UNTIL).firstOrNull { it.owningPlugin === plugin }
        val active = value?.value() as? ActiveTitle ?: return false
        if (active.untilTick - Bukkit.getCurrentTick() > 0) {
            // Only the original sender may retire its prompt. Equal text can belong to a newer title.
            return expectedSubtitle == null || active.subtitle === expectedSubtitle
        }
        forgetScreenTitle(player)
        return false
    }

    override fun forgetScreenTitle(player: Player) {
        player.removeMetadata(TITLE_UNTIL, plugin)
    }

    override fun clearScreenTitle(player: Player) {
        forgetScreenTitle(player)
        player.clearTitle()
    }

    override fun updateBar(
        player: Player,
        runtimeKey: String,
        name: Component,
        progress: Float,
        color: BossBar.Color,
        expected: MutableSet<ActivityBarKey>,
    ) {
        val key = ActivityBarKey(player.uniqueId, runtimeKey)
        expected += key
        if (!settings().bossbars) return
        val existing = activeBars[key]
        val fill = progress.coerceIn(0f, 1f)
        if (existing?.name() != name) debug.message("bossbar", "local", runtimeKey, player, name)
        if (existing != null) {
            existing.name(name).progress(fill).color(color)
            return
        }
        // The client stacks bars in first-show order. Keep the first row visible even
        // when a route starts between HUD passes, and append just the displaced objective.
        if (runtimeKey.startsWith("farm-compass:")) {
            val objectiveKey = key.copy(runtimeKey = "farm:${runtimeKey.substringAfter(':')}")
            activeBars[objectiveKey]?.let { first ->
                val objective = BossBar.bossBar(first.name(), first.progress(), first.color(), first.overlay(), first.flags())
                first.name(name).progress(fill).color(color)
                activeBars[key] = first
                activeBars[objectiveKey] = objective
                player.showBossBar(objective)
                return
            }
        }
        val bar = BossBar.bossBar(name, fill, color, BossBar.Overlay.PROGRESS)
        activeBars[key] = bar
        player.showBossBar(bar)
    }

    override fun updateSidebar(player: Player, runtimeKey: String, title: Component, rows: List<Component>) {
        val current = settings().farmScoreboard
        if (!current.enabled || current.provider != ru.ruscrafting.farms.config.FarmScoreboardProvider.BUKKIT) {
            sidebars.remove(player, runtimeKey.substringBefore(':'))
            return
        }
        sidebars.update(player, runtimeKey, title, rows, current.replaceExisting)
    }

    override fun reconcileSidebars(owner: String, expected: Set<UUID>) = sidebars.reconcile(owner, expected)
    override fun removeSidebar(player: Player, owner: String) = sidebars.remove(player, owner)

    override fun reconcileBars(expected: Set<ActivityBarKey>) {
        sidebars.reconcileKeys(expected.mapTo(hashSetOf()) { it.playerId to it.runtimeKey })
        (activeBars.keys - expected).forEach { key ->
            val bar = activeBars.remove(key) ?: return@forEach
            Bukkit.getPlayer(key.playerId)?.hideBossBar(bar)
        }
    }

    override fun removePlayerBars(player: Player) {
        sidebars.remove(player)
        activeBars.keys.filter { it.playerId == player.uniqueId }.forEach { key ->
            activeBars.remove(key)?.let(player::hideBossBar)
        }
    }

    override fun hideAllBars() {
        sidebars.restoreAll()
        activeBars.forEach { (key, bar) -> Bukkit.getPlayer(key.playerId)?.hideBossBar(bar) }
        activeBars.clear()
    }

    override fun spawnGuidanceDust(player: Player, location: Location, color: Color, size: Float) {
        player.spawnParticle(Particle.DUST, location, 1, 0.0, 0.0, 0.0, 0.0, Particle.DustOptions(color, size))
    }

    override fun spawnGuidanceSpark(player: Player, location: Location) {
        player.spawnParticle(Particle.END_ROD, location, 1, 0.06, 0.06, 0.06, 0.002)
    }

    override fun warningBurst(region: ActivityRegion) {
        if (!settings().particles) return
        players(region).forEach { player ->
            player.spawnParticle(
                Particle.DUST,
                player.location.clone().add(0.0, 1.15, 0.0),
                5,
                0.55,
                0.4,
                0.55,
                0.0,
                Particle.DustOptions(DANGER_COLOR, 1.1f),
            )
        }
    }

    override fun successBurst(region: ActivityRegion) {
        if (!settings().particles) return
        players(region).forEach { player ->
            player.spawnParticle(
                Particle.DUST,
                player.location.clone().add(0.0, 1.0, 0.0),
                6,
                0.55,
                0.45,
                0.55,
                0.0,
                Particle.DustOptions(SUCCESS_COLOR, 1.15f),
            )
        }
    }

    override fun celebration(regions: Collection<ActivityRegion>) {
        val recipients = regions.flatMap(::players).distinctBy(Player::getUniqueId)
        recipients.forEach { player ->
            if (settings().particles) {
                player.spawnParticle(Particle.FIREWORK, player.location.add(0.0, 1.2, 0.0), 8, 0.7, 0.55, 0.7, 0.025)
            }
            if (settings().sounds) player.playSound(player.location, Sound.ENTITY_FIREWORK_ROCKET_LAUNCH, 0.7f, 1.15f)
        }
        if (recipients.isEmpty()) return
        delayedSupervisor.runLater(8L) {
            recipients.filter(Player::isOnline).forEach { player ->
                if (settings().particles) {
                    player.spawnParticle(Particle.FIREWORK, player.location.add(0.0, 1.8, 0.0), 10, 0.9, 0.7, 0.9, 0.04)
                }
                if (settings().sounds) {
                    player.playSound(player.location, Sound.ENTITY_FIREWORK_ROCKET_BLAST, 0.9f, 1.0f)
                    player.playSound(player.location, Sound.ENTITY_FIREWORK_ROCKET_TWINKLE, 0.65f, 1.2f)
                }
            }
        }
    }

    override fun announceWinner(regions: Collection<ActivityRegion>, contributors: Map<UUID, Int>) {
        val winnerId = winner(contributors) ?: return
        val winnerName = Bukkit.getPlayer(winnerId)?.name ?: winnerId.toString().take(8)
        broadcast(
            regions,
            MessageKey.SHIFT_WINNER,
            mapOf(
                "player" to Component.text(winnerName),
                "amount" to locale.text(contributors.getValue(winnerId)),
            ),
        )
    }

    override fun traceBlockBreak(event: BlockBreakEvent, activity: ActivityKind, zone: String) {
        debug.event(
            "player_block_break",
            "player" to event.player.name,
            "activity" to activity,
            "zone" to zone,
            "block" to event.block.type,
            "world" to event.block.world.name,
            "x" to event.block.x,
            "y" to event.block.y,
            "z" to event.block.z,
        )
    }

    override fun tracePlayerAction(
        player: Player,
        activity: ActivityKind,
        zone: String,
        action: String,
        block: org.bukkit.Material?,
    ) {
        debug.event(
            "player_action",
            "player" to player.name,
            "activity" to activity,
            "zone" to zone,
            "action" to action,
            "block" to block,
        )
    }

    override fun traceResult(
        activity: ActivityKind,
        zone: String,
        actor: Player?,
        phase: Any,
        progress: String?,
        result: EngineResult<*, *>,
    ) {
        if (!result.accepted && result.events.isEmpty()) return
        debug.event(
            "activity_result",
            "activity" to activity,
            "zone" to zone,
            "player" to actor?.name,
            "phase" to phase,
            "progress" to progress,
            "contribution" to result.contribution,
            "events" to result.events.joinToString(","),
        )
    }

    override fun recordContribution(playerId: UUID, kind: ActivityKind, amount: Int) = stats.contribute(playerId, kind, amount)

    override fun recordCompletion(kind: ActivityKind, contributors: Map<UUID, Int>) {
        contributors.keys.forEach { playerId -> stats.complete(playerId, kind) }
    }

    override fun recordFarmIntroduction(players: Set<UUID>, eventId: String) = stats.recordFarmIntroduction(players, eventId)

    override fun signal(signal: NetworkSignal, activity: ActivityKind, actorName: String?, excludedPlayers: Set<UUID>) =
        network.signal(signal, activity, actorName, excludedPlayers)

    override fun complete(activity: ActivityKind, actorName: String?, excludedPlayers: Set<UUID>) =
        network.complete(activity, actorName, excludedPlayers)

    override fun persistAsync(): CompletableFuture<Unit> = persist()
    override fun guarded(scope: String, task: () -> Unit) = guard(scope, task)
    override fun capture(token: RuntimeTaskSupervisor.Token, isCurrent: () -> Boolean, step: () -> Boolean): CompletableFuture<Unit> =
        lifecycleSupervisor.capture(token, isCurrent, step)
    override fun <T> callSync(token: RuntimeTaskSupervisor.Token, task: () -> T): CompletableFuture<T> =
        lifecycleSupervisor.callSync(token, task)

    override fun <T> compute(task: () -> T): CompletableFuture<T> =
        computeWorksiteTask(lifecycleSupervisor, calculate, task)

    override fun lifecycleToken(): RuntimeTaskSupervisor.Token = lifecycleSupervisor.token()
    override fun runSync(token: RuntimeTaskSupervisor.Token, task: () -> Unit): Boolean =
        lifecycleSupervisor.runSync(token, task) != null

    override fun runAsync(token: RuntimeTaskSupervisor.Token, task: () -> Unit): Boolean =
        lifecycleSupervisor.runAsync(token, task) != null

    override fun runLater(delayTicks: Long, task: () -> Unit): Boolean = delayedSupervisor.runLater(delayTicks, task) != null
    override fun runLater(token: RuntimeTaskSupervisor.Token, delayTicks: Long, task: () -> Unit): Boolean =
        lifecycleSupervisor.runLater(token, delayTicks, task) != null

    override fun log(level: Level, message: String, failure: Throwable?) {
        if (failure == null) plugin.logger.log(level, message) else plugin.logger.log(level, message, failure)
    }

    private companion object {
        const val TITLE_UNTIL = "arcfarms-title-until"
        val DANGER_COLOR: Color = Color.fromRGB(255, 95, 109)
        val SUCCESS_COLOR: Color = Color.fromRGB(85, 217, 139)
        val TITLE_SUBTITLES = SCREEN_TITLE_SUBTITLES
    }
}

/** Keep rejected, unstarted calculations owned by the existing native/lifecycle queue. */
internal fun <T> computeWorksiteTask(
    supervisor: RuntimeTaskSupervisor,
    calculate: (() -> Unit) -> CompletableFuture<Unit>,
    task: () -> T,
): CompletableFuture<T> {
    val result = CompletableFuture<T>()
    val token = runCatching(supervisor::token).getOrElse { return CompletableFuture.failedFuture(it) }
    val retryReady = AtomicBoolean()
    val retryScheduled = AtomicBoolean()
    fun attempt() {
        retryReady.set(false)
        val started = AtomicBoolean()
        val admission = runCatching { calculate { started.set(true); result.complete(task()) } }
            .getOrElse { CompletableFuture.failedFuture(it) }
        admission.whenComplete { _, failure ->
            if (failure == null) return@whenComplete
            var cause = failure
            while (cause is CompletionException && cause.cause != null) cause = cause.cause!!
            if (started.get() || cause !is RejectedExecutionException) {
                result.completeExceptionally(failure)
            } else {
                retryReady.set(true)
                if (retryScheduled.compareAndSet(false, true)) {
                    supervisor.callSync(token) {
                        var lastAttemptTick = Bukkit.getCurrentTick()
                        supervisor.capture(token, { true }) {
                            if (result.isDone) true else {
                                val tick = Bukkit.getCurrentTick()
                                if (retryReady.get() && lastAttemptTick != tick) {
                                    lastAttemptTick = tick
                                    attempt()
                                }
                                result.isDone
                            }
                        }
                    }.thenCompose { it }.whenComplete { _, cancelled ->
                        if (cancelled != null) result.completeExceptionally(cancelled)
                    }
                }
            }
        }
    }
    attempt()
    return result
}
