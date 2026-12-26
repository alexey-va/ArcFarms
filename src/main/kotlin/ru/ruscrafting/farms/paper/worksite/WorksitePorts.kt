package ru.ruscrafting.farms.paper.worksite

import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import org.bukkit.Chunk
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.bukkit.event.block.BlockBreakEvent
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.EngineResult
import ru.ruscrafting.farms.network.NetworkSignal
import ru.ruscrafting.farms.paper.ActivityBarKey
import ru.ruscrafting.farms.paper.ActivityRegion
import ru.ruscrafting.farms.paper.RuntimeTaskSupervisor
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Level

internal interface RuntimeComponent {
    fun activateLoadedState() = Unit
    fun reconcileChunk(chunk: Chunk) = Unit
    fun beforeChunkUnload(chunk: Chunk) = Unit
    fun beforeReload(reason: String) = Unit
    fun cleanup(reason: String) = Unit
}

internal interface WorksiteAccessPort {
    fun isOperational(): Boolean
    fun hasAccess(player: Player, permission: String): Boolean
    fun allowInteraction(key: String, cooldownMillis: Long): Boolean
    fun resetInteraction(key: String)
    fun resetInteractionsContaining(fragment: String)
    fun isAdminEditing(player: Player): Boolean
    fun isAdminInspecting(player: Player): Boolean
}

internal interface WorksiteAudiencePort {
    fun players(region: ActivityRegion): List<Player>
    fun sendChat(player: Player, key: MessageKey, values: Map<String, Component> = emptyMap())
    fun sendActionBar(player: Player, key: MessageKey, values: Map<String, Component> = emptyMap())
    fun showScreenTitle(
        player: Player,
        key: MessageKey,
        values: Map<String, Component> = emptyMap(),
        scope: String = "player",
    )
    fun showScreenTitle(player: Player, title: Component, subtitle: Component)
    fun isScreenTitleActive(player: Player, expectedSubtitle: Component? = null): Boolean
    fun forgetScreenTitle(player: Player)
    fun clearScreenTitle(player: Player)
    fun broadcast(
        regions: Collection<ActivityRegion>,
        key: MessageKey,
        values: Map<String, Component> = emptyMap(),
        sound: Sound? = null,
        title: Boolean = false,
        valuesForPlayer: ((Player) -> Map<String, Component>)? = null,
    )

    fun updateBar(
        player: Player,
        runtimeKey: String,
        name: Component,
        progress: Float,
        color: BossBar.Color,
        expected: MutableSet<ActivityBarKey>,
    )
    fun updateSidebar(player: Player, runtimeKey: String, title: Component, rows: List<Component>) = Unit
    fun reconcileSidebars(owner: String, expected: Set<UUID>) = Unit
    fun removeSidebar(player: Player, owner: String) = Unit
    fun reconcileBars(expected: Set<ActivityBarKey>)
    fun removePlayerBars(player: Player)
    fun hideAllBars()
    fun spawnGuidanceDust(player: Player, location: Location, color: Color, size: Float = 1.1f)
    fun spawnGuidanceSpark(player: Player, location: Location) = spawnGuidanceDust(player, location, Color.WHITE, 1.65f)
    fun successBurst(region: ActivityRegion)
    fun warningBurst(region: ActivityRegion)
    fun celebration(regions: Collection<ActivityRegion>)
    fun announceWinner(regions: Collection<ActivityRegion>, contributors: Map<UUID, Int>)
}

internal interface WorksiteStatePort {
    fun traceBlockBreak(event: BlockBreakEvent, activity: ActivityKind, zone: String)
    fun tracePlayerAction(
        player: Player,
        activity: ActivityKind,
        zone: String,
        action: String,
        block: Material? = null,
    )
    fun traceResult(
        activity: ActivityKind,
        zone: String,
        actor: Player?,
        phase: Any,
        progress: String?,
        result: EngineResult<*, *>,
    )
    fun persistAsync(): CompletableFuture<Unit>
    fun log(level: Level, message: String, failure: Throwable? = null)
}

internal interface WorksiteTaskPort {
    /** Retain nested durable writers until the owning plugin generation finishes draining. */
    fun ownStorage(close: () -> CompletableFuture<Unit>) = Unit
    fun guarded(scope: String, task: () -> Unit)
    fun capture(token: RuntimeTaskSupervisor.Token, isCurrent: () -> Boolean, step: () -> Boolean): CompletableFuture<Unit>
    /** Production adapters use the lifecycle-aware core future and owned bounded worker. */
    fun <T> callSync(token: RuntimeTaskSupervisor.Token, task: () -> T): CompletableFuture<T> =
        runCatching(task).fold({ CompletableFuture.completedFuture(it) }, { CompletableFuture.failedFuture(it) })
    fun <T> compute(task: () -> T): CompletableFuture<T> =
        runCatching(task).fold({ CompletableFuture.completedFuture(it) }, { CompletableFuture.failedFuture(it) })
    fun lifecycleToken(): RuntimeTaskSupervisor.Token
    fun runSync(token: RuntimeTaskSupervisor.Token, task: () -> Unit): Boolean
    fun runAsync(token: RuntimeTaskSupervisor.Token, task: () -> Unit): Boolean
    fun runLater(delayTicks: Long, task: () -> Unit): Boolean
    fun runLater(token: RuntimeTaskSupervisor.Token, delayTicks: Long, task: () -> Unit): Boolean
}

internal interface WorksiteStatsPort {
    fun recordContribution(playerId: UUID, kind: ActivityKind, amount: Int)
    fun recordCompletion(kind: ActivityKind, contributors: Map<UUID, Int>)
    fun recordFarmIntroduction(players: Set<UUID>, eventId: String) = Unit
}

internal interface WorksiteNetworkPort {
    fun signal(signal: NetworkSignal, activity: ActivityKind, actorName: String?, excludedPlayers: Set<UUID>)
    fun complete(activity: ActivityKind, actorName: String?, excludedPlayers: Set<UUID>)
}

/** Wiring-only bundle. Gameplay owners receive only the capabilities they actually use. */
internal data class WorksitePorts(
    val access: WorksiteAccessPort,
    val audience: WorksiteAudiencePort,
    val state: WorksiteStatePort,
    val tasks: WorksiteTaskPort,
    val stats: WorksiteStatsPort,
    val network: WorksiteNetworkPort,
)
