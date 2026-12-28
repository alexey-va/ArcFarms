package ru.ruscrafting.farms.paper.worksite

import org.bukkit.Location
import org.bukkit.entity.Player
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.paper.ActivityBarKey
import java.util.UUID

internal class WorksiteGuidancePresenter(
    private val audience: WorksiteAudiencePort,
    private val access: WorksiteAccessPort,
    private val source: WorksiteGuidanceSource,
    private val stallMillis: Long = 12_000L,
    displays: PaperPacketDisplays? = null,
) {
    private val sessions = mutableMapOf<UUID, Session>()
    private val arrows = displays?.let(::WorksiteGuidanceArrows)

    init {
        require(stallMillis in 1_000L..300_000L) { "Worksite guidance stall interval is invalid" }
    }

    val sessionCount: Int get() = sessions.size

    fun updateHud(now: Long, sharedExpected: MutableSet<ru.ruscrafting.farms.paper.ActivityBarKey>? = null) {
        require(now >= 0) { "Worksite guidance time cannot be negative" }
        val expected = sharedExpected ?: mutableSetOf()
        val participants = source.participants().associateBy(Player::getUniqueId)
        sessions.keys.retainAll(participants.keys)
        participants.values.forEach { player ->
            if (!player.canReceiveGuidance(access)) {
                releasePlayer(player)
                return@forEach
            }
            val view = source.view(player.uniqueId)
            if (view == null) {
                releasePlayer(player)
                return@forEach
            }
            val previous = sessions[player.uniqueId]
            val changed = previous == null || previous.runtimeKey != view.runtimeKey || previous.progressVersion != view.progressVersion
            // Incident announcements are emitted by the transition coordinator. When an
            // async replacement briefly exposes the resumed phase, do not overwrite that
            // announcement with a transient phase title before the new incident starts.
            val resumedFromSilentView = previous?.runtimeKey == view.runtimeKey &&
                previous.screenTitles == false && view.screenTitles
            var session = sessionFor(player.uniqueId, view, now)
            audience.updateBar(
                player,
                view.runtimeKey,
                view.barName,
                view.barProgress.coerceIn(0f, 1f),
                view.barColor,
                expected,
            )
            audience.updateSidebar(player, view.runtimeKey, view.title, view.sidebarRows)
            if (view.announcementKey != null) {
                val announced = previous?.takeIf { it.runtimeKey == view.runtimeKey }?.announcedStep
                val pending = view.screenTitles && announced != view.announcementKey
                val occupied = pending && audience.isScreenTitleActive(player) &&
                    (previous?.announcedSubtitle == null || !audience.isScreenTitleActive(player, previous.announcedSubtitle))
                if (pending && !occupied) {
                    audience.showScreenTitle(player, view.title, view.subtitle)
                    session = session.copy(announcedStep = view.announcementKey, announcedSubtitle = view.subtitle)
                } else {
                    session = session.copy(announcedStep = announced, announcedSubtitle = previous?.announcedSubtitle)
                }
            } else if (view.screenTitles && changed && !resumedFromSilentView &&
                (!view.quietProgress || previous == null || previous.runtimeKey != view.runtimeKey || previous.subtitle != view.subtitle)) {
                audience.showScreenTitle(player, view.title, view.subtitle)
            } else if (view.screenTitles && !view.quietProgress && elapsed(now, session.lastProgressAt) >= stallMillis && elapsed(now, session.lastReminderAt) >= stallMillis) {
                audience.showScreenTitle(player, view.title, view.subtitle)
                session = session.copy(lastReminderAt = now)
            }
            sessions[player.uniqueId] = session.copy(subtitle = view.subtitle, screenTitles = view.screenTitles)
        }
        if (sharedExpected == null) audience.reconcileBars(expected)
    }

    fun emitParticles() {
        val desired = mutableMapOf<WorksiteGuidanceArrows.Anchor, MutableSet<UUID>>()
        source.participants().distinctBy(Player::getUniqueId).forEach { player ->
            if (!player.canReceiveGuidance(access)) return@forEach
            for (target in nearestLoadedTargets(player, source.particleTargets(player))) {
                if (target.arrowTip != null) {
                    val tip = target.arrowTip.clone().apply {
                        yaw = 0f
                        pitch = 0f
                    }
                    val anchor = WorksiteGuidanceArrows.Anchor(tip, target.color, 2f, target.arrowScale)
                    desired.getOrPut(anchor) { mutableSetOf() } += player.uniqueId
                    continue
                }
                repeat(target.columnParticles) { index ->
                    val point = target.position.clone().add(0.0, index * target.columnStep, 0.0)
                    if (target.bright) audience.spawnGuidanceSpark(player, point)
                    else audience.spawnGuidanceDust(player, point, target.color, target.particleSize)
                }
            }
        }
        arrows?.reconcile(desired)
    }

    fun clear() {
        arrows?.clear()
        sessions.clear()
    }

    fun recordProgress(playerId: UUID, runtimeKey: String, progressVersion: Long, now: Long) {
        require(runtimeKey.isNotBlank()) { "Worksite guidance runtime key cannot be blank" }
        require(progressVersion >= 0 && now >= 0) { "Worksite guidance progress marker is invalid" }
        val previous = sessions[playerId]?.takeIf { it.runtimeKey == runtimeKey }
        sessions[playerId] = Session(
            runtimeKey,
            progressVersion,
            now,
            now,
            screenTitles = previous?.screenTitles ?: true,
            announcedStep = previous?.announcedStep,
            announcedSubtitle = previous?.announcedSubtitle,
        )
    }

    fun releasePlayer(player: Player) {
        arrows?.releasePlayer(player.uniqueId)
        sessions.remove(player.uniqueId)
        audience.removePlayerBars(player)
    }

    private fun sessionFor(playerId: UUID, view: WorksiteGuidanceView, now: Long): Session {
        val current = sessions[playerId]
        if (current == null || current.runtimeKey != view.runtimeKey || current.progressVersion != view.progressVersion) {
            return Session(view.runtimeKey, view.progressVersion, now, now, screenTitles = view.screenTitles)
        }
        return current
    }

    private fun nearestLoadedTargets(
        player: Player,
        targets: List<WorksiteGuidanceTarget>,
    ): List<WorksiteGuidanceTarget> = targets.asSequence()
        .filter { it.loaded && it.position.world === player.world }
        .groupBy(WorksiteGuidanceTarget::role)
        .values
        .mapNotNull { roleTargets ->
            roleTargets.minWithOrNull(compareBy<WorksiteGuidanceTarget>({ distanceSquared(player.location, it.position) }, { it.id }))
        }
        .sortedWith(compareBy({ it.role.value }, { it.id }))

    private fun distanceSquared(origin: Location, target: Location): Double {
        val dx = origin.x - target.x
        val dy = origin.y - target.y
        val dz = origin.z - target.z
        return dx * dx + dy * dy + dz * dz
    }

    private fun elapsed(now: Long, then: Long): Long = if (now >= then) now - then else 0L

    private data class Session(
        val runtimeKey: String,
        val progressVersion: Long,
        val lastProgressAt: Long,
        val lastReminderAt: Long,
        val subtitle: net.kyori.adventure.text.Component? = null,
        val screenTitles: Boolean = true,
        val announcedStep: String? = null,
        val announcedSubtitle: net.kyori.adventure.text.Component? = null,
    )

}
