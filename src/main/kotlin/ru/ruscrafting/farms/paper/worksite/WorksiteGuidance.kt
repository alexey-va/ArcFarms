package ru.ruscrafting.farms.paper.worksite

import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import org.bukkit.Color
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.entity.Player
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import java.util.UUID

internal fun Player.canReceiveGuidance(access: WorksiteAccessPort?): Boolean =
    isOnline && gameMode != GameMode.SPECTATOR && access?.isAdminEditing(this) != true &&
        access?.isAdminInspecting(this) != true

internal data class WorksiteGuidanceTarget(
    val id: String,
    val role: ObjectiveTargetRole,
    val position: Location,
    val color: Color,
    val loaded: Boolean = true,
    val particleSize: Float = 1.1f,
    val columnParticles: Int = 8,
    val columnStep: Double = 0.32,
    val bright: Boolean = false,
    /** A private arrow replaces the particle column, leaving the interaction point and bearing unchanged. */
    val arrowTip: Location? = null,
    val arrowScale: Float = 1.25f,
) {
    init {
        require(arrowScale.isFinite() && arrowScale > 0) { "Guidance arrow scale must be positive" }
        require(particleSize > 0f && particleSize.isFinite()) { "Guidance particle size must be positive" }
        require(columnParticles in 1..64) { "Guidance column particle count is invalid" }
        require(columnStep in 0.05..2.0) { "Guidance column step is invalid" }
    }
}

internal data class WorksiteGuidanceView(
    val runtimeKey: String,
    val progressVersion: Long,
    val title: Component,
    val subtitle: Component,
    val barName: Component,
    val barProgress: Float,
    val barColor: BossBar.Color,
    val targets: List<WorksiteGuidanceTarget> = emptyList(),
    val sidebarRows: List<Component> = listOf(barName),
    val quietProgress: Boolean = false,
    val screenTitles: Boolean = true,
    /** A stable, per-viewer navigation step. Counters, moving targets and timing cues stay in the HUD. */
    val announcementKey: String? = null,
) {
    init {
        require(runtimeKey.isNotBlank()) { "Worksite guidance runtime key cannot be blank" }
        require(progressVersion >= 0) { "Worksite guidance progress version cannot be negative" }
        require(barProgress.isFinite()) { "Worksite guidance progress must be finite" }
    }
}

internal interface WorksiteGuidanceSource {
    fun participants(): Collection<Player>
    fun view(playerId: UUID): WorksiteGuidanceView?
    fun particleTargets(player: Player): List<WorksiteGuidanceTarget> = view(player.uniqueId)?.targets.orEmpty()
}
