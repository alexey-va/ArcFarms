package ru.ruscrafting.farms.paper.mine.presentation

import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.entity.Player
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetStatus
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.MineRuntimeRegistry
import ru.ruscrafting.farms.paper.worksite.WorksiteGuidanceSource
import ru.ruscrafting.farms.paper.worksite.WorksiteGuidanceTarget
import ru.ruscrafting.farms.paper.worksite.WorksiteGuidanceView
import ru.ruscrafting.farms.paper.worksite.WorksiteCooldownTimer
import java.util.UUID
import kotlin.math.absoluteValue

internal class MineGuidanceSource(
    private val registry: MineRuntimeRegistry,
    private val audience: WorksiteAudiencePort,
    private val locale: ArcFarmsLocale? = null,
    private val routeTarget: (MineRuntime) -> WorksitePosition? = { null },
    private val routeTotal: (MineRuntime) -> Int = { 1 },
    private val clock: () -> Long = System::currentTimeMillis,
    private val workingHint: (MineRuntime, Player, Long) -> Component? = { _, _, _ -> null },
    private val workingTargets: (MineRuntime, Player) -> List<WorksiteGuidanceTarget> = { _, _ -> emptyList() },
    private val expeditionParticipants: () -> Collection<Player> = { emptyList() },
    private val expeditionRuntime: (Player) -> MineRuntime? = { null },
    private val oreGuidance: MineOrderOreGuidance? = null,
    private val liveTarget: (MineRuntime, String, ObjectiveTargetRole) -> Location? = { _, _, _ -> null },
) : WorksiteGuidanceSource {
    override fun participants(): Collection<Player> = registry.snapshot().flatMap { runtime ->
        runtime.region.world.players.filter { runtimeFor(it) === runtime }
    }.plus(expeditionParticipants()).distinctBy(Player::getUniqueId)

    override fun view(playerId: UUID): WorksiteGuidanceView? {
        val player = Bukkit.getPlayer(playerId) ?: return null
        val runtime = runtimeFor(player) ?: return null
        return view(player, runtime)
    }

    internal fun view(player: Player, runtime: MineRuntime): WorksiteGuidanceView {
        val (done, total) = progress(runtime)
        val action = actionKey(runtime)
        val incident = runtime.state.incident
        val resource = if (runtime.state.phase == MinePhase.MINING) resourceSummary(runtime, player) else Component.empty()
        val cooldownValues = if (runtime.state.phase == MinePhase.COOLDOWN) {
            mapOf("seconds" to text(WorksiteCooldownTimer.remainingSeconds(runtime.state.cooldownEndsAt, clock())))
        } else {
            emptyMap()
        }
        val resourceValues = mapOf("resource" to resource)
        val hint = workingHint(runtime, player, clock()) ?: render("mine.guidance.$action", player, resourceValues + cooldownValues)
        val targets = targets(player, runtime)
        val values = resourceValues + cooldownValues + mapOf(
            "done" to text(done), "total" to text(total),
            "action" to hint,
        )
        return WorksiteGuidanceView(
            "mine:${runtime.settings.id}", progressVersion(runtime),
            if (incident != null) render("mine.incident-name.$action", player) else render("mine.guidance.title", player, values),
            hint,
            render("mine.guidance.bar", player, values),
            barProgress(runtime, done, total),
            when (runtime.state.phase) {
                MinePhase.INCIDENT -> when {
                    incident?.expedition != null -> BossBar.Color.PURPLE
                    incident?.working != null -> BossBar.Color.YELLOW
                    else -> BossBar.Color.RED
                }
                MinePhase.COOLDOWN -> BossBar.Color.YELLOW
                else -> BossBar.Color.BLUE
            },
            targets,
            quietProgress = runtime.settings.miningOnly,
            screenTitles = runtime.state.phase != MinePhase.INCIDENT,
            sidebarRows = buildList {
                add(render("route.mine.${runtime.settings.id}", player))
                add(hint)
                if (incident != null) bearing(player, targets)?.let(::add)
                add(render("scoreboard.progress", player, values))
                addAll(resourceRows(runtime, player))
            },
        )
    }

    override fun particleTargets(player: Player): List<WorksiteGuidanceTarget> =
        runtimeFor(player)?.let { targets(player, it) }.orEmpty()

    private fun bearing(player: Player, targets: List<WorksiteGuidanceTarget>): Component? {
        val target = MineTargetBearing.nearest(player.location, targets) ?: return null
        if (target.distance <= 2 && target.elevation.absoluteValue <= 1) return render("mine.guidance.nearby", player)
        val direction = render("mine.guidance.bearing", player, mapOf(
            "arrow" to text(target.arrow), "distance" to text(target.distance),
        ))
        if (target.elevation.absoluteValue < 3) return direction
        val key = if (target.elevation > 0) "above" else "below"
        return direction.appendSpace().append(render("mine.guidance.$key", player, mapOf(
            "height" to text(target.elevation.absoluteValue),
        )))
    }

    private fun resourceSummary(runtime: MineRuntime, player: Player): Component {
        val resources = runtime.currentOrder()?.requestedResources.orEmpty()
        return resources.map { resourceName(it, player) }.foldIndexed(Component.empty()) { index, result, resource ->
            result.append(if (index == 0) Component.empty() else Component.text(" · ")).append(resource)
        }
    }

    private fun resourceRows(runtime: MineRuntime, player: Player): List<Component> {
        val requirements = runtime.currentOrder()?.normalizedRequirements.orEmpty()
        if (requirements.isEmpty() || runtime.state.phase != MinePhase.MINING) return emptyList()
        return requirements.map { (resource, required) ->
            render("mine.guidance.resource-progress", player, mapOf(
                "resource" to resourceName(resource, player),
                "done" to text((runtime.state.minedByMaterial[resource] ?: 0).coerceAtMost(required)),
                "total" to text(required),
            ))
        }
    }

    private fun resourceName(resource: String, player: Player): Component =
        MineResourceText.name(locale, resource, player)

    private fun targets(player: Player, runtime: MineRuntime): List<WorksiteGuidanceTarget> {
        if (runtime.state.incident?.let { it.working != null || it.type in ru.ruscrafting.farms.paper.mine.floorwork.MineFloorActivities.TYPES ||
                ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionEngine.supports(it.type) } == true)
            return workingTargets(runtime, player)
        if (runtime.settings.miningOnly && runtime.state.phase == MinePhase.MINING) return oreGuidance?.targets(runtime, player).orEmpty()
        val playerId = player.uniqueId
        val objective = runtime.state.objective?.targets.orEmpty().filter { target ->
            target.status != ObjectiveTargetStatus.COMPLETED &&
                (target.status != ObjectiveTargetStatus.LEASED || target.leasedBy == playerId)
        }.mapNotNull { target ->
            val at = liveTarget(runtime, target.id, target.role)
            if (at == null) target.position.guidance(target.id, target.role)
            else WorksiteGuidanceTarget(target.id, target.role, at, color(target.role),
                at.world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4),
                particleSize = 1.65f, columnParticles = 18, columnStep = 0.45)
        }
        if (objective.isNotEmpty()) return objective
        runtime.state.incident?.crystal?.cuts?.firstOrNull()?.position?.let { cut ->
            return listOfNotNull(cut.guidance("crystal_wall", ObjectiveTargetRole("crystal_node")))
        }
        val route = if (!runtime.settings.miningOnly && runtime.state.phase == MinePhase.EXTRACTION) routeTarget(runtime) else null
        if (route != null) return listOfNotNull(route.guidance("route_next", ObjectiveTargetRole("extraction")))
        if (runtime.state.phase in setOf(MinePhase.IDLE, MinePhase.COOLDOWN, MinePhase.EXTRACTION)) return emptyList()
        val bounds = runtime.region.bounds
        return listOf(
            WorksiteGuidanceTarget(
                "${runtime.state.phase.name.lowercase()}_destination", ObjectiveTargetRole("destination"),
                Location(runtime.region.world, (bounds.minX + bounds.maxX + 1) / 2.0, bounds.minY + 1.0,
                    (bounds.minZ + bounds.maxZ + 1) / 2.0),
                color(ObjectiveTargetRole("destination")),
            ),
        )
    }

    private fun runtimeFor(player: Player): MineRuntime? = expeditionRuntime(player) ?: registry.forAudience(player.location)

    private fun WorksitePosition.guidance(id: String, role: ObjectiveTargetRole): WorksiteGuidanceTarget? {
        val world = Bukkit.getWorld(world) ?: return null
        return WorksiteGuidanceTarget(
            id, role, Location(world, x + 0.5, y + 0.35, z + 0.5), color(role),
            world.isChunkLoaded(x shr 4, z shr 4),
            particleSize = if (role.value == "lost_miner") 1.9f else 1.65f,
            columnParticles = 18,
            columnStep = 0.45,
        )
    }

    private fun actionKey(runtime: MineRuntime): String = if (runtime.state.phase == MinePhase.INCIDENT) {
        runtime.state.incident?.type?.name?.lowercase() ?: "incident"
    } else if (runtime.settings.miningOnly && runtime.state.phase == MinePhase.EXTRACTION) "completion_pending"
    else if (runtime.settings.miningOnly && runtime.state.phase == MinePhase.MINING &&
        runtime.currentOrder()?.normalizedRequirements?.isNotEmpty() == true) "multi_resource_order"
    else if (runtime.settings.miningOnly && runtime.state.phase == MinePhase.MINING) "resource_order"
    else runtime.state.phase.name.lowercase()

    private fun progress(runtime: MineRuntime): Pair<Int, Int> = when (runtime.state.phase) {
        MinePhase.PROSPECTING -> runtime.state.prospected to runtime.rules().prospectingQuota
        MinePhase.MINING -> runtime.state.mined to runtime.rules().miningQuota
        MinePhase.LOADING -> runtime.state.loaded to runtime.rules().loadingQuota
        MinePhase.EXTRACTION -> runtime.state.routeIndex to routeTotal(runtime).coerceAtLeast(1)
        MinePhase.INCIDENT -> runtime.state.incident?.let { it.progress to it.required } ?: (0 to 1)
        MinePhase.IDLE, MinePhase.HAZARD, MinePhase.COOLDOWN -> 0 to 1
    }

    private fun barProgress(runtime: MineRuntime, done: Int, total: Int): Float =
        if (runtime.state.phase == MinePhase.COOLDOWN) {
            WorksiteCooldownTimer.progress(runtime.state.cooldownEndsAt, clock(), runtime.cooldownMillis)
        } else {
            done.toFloat() / total.coerceAtLeast(1)
        }

    /** A change detector only. Map.hashCode is order-independent and needs no sorted copy. */
    private fun progressVersion(runtime: MineRuntime): Long {
        val state = runtime.state
        val incident = state.incident
        var hash = 17L * 31 + state.sequence
        hash = hash * 31 + state.phase.ordinal
        hash = hash * 31 + state.prospected
        hash = hash * 31 + state.mined
        hash = hash * 31 + state.loaded
        hash = hash * 31 + state.routeIndex
        hash = hash * 31 + state.incidentCursor
        hash = hash * 31 + (incident?.type?.ordinal ?: -1)
        hash = hash * 31 + (incident?.objectiveNonce ?: 0L)
        hash = hash * 31 + (incident?.expedition?.stage?.ordinal ?: -1)
        hash = hash * 31 + (incident?.progress ?: 0)
        return (hash * 31 + state.minedByMaterial.hashCode()).and(Long.MAX_VALUE)
    }

    private fun color(role: ObjectiveTargetRole): Color = COLORS[role.value] ?: run {
        val hash = role.value.hashCode().absoluteValue
        Color.fromRGB(80 + hash % 150, 80 + hash / 17 % 150, 80 + hash / 31 % 150)
    }

    private fun render(path: String, player: Player, values: Map<String, Component> = emptyMap()): Component =
        locale?.renderPath(path, player, values) ?: Component.text(path.substringAfterLast('.').replace('_', ' '))
    private fun text(value: Any): Component = locale?.text(value) ?: Component.text(value.toString())

    private companion object {
        val COLORS = mapOf(
            "prospect" to Color.fromRGB(69, 200, 245), "mineable" to Color.fromRGB(255, 200, 87),
            "ore_crate" to Color.fromRGB(255, 173, 66), "support_kit" to Color.fromRGB(85, 217, 139),
            "gas_vent" to Color.fromRGB(139, 211, 255), "crystal_node" to Color.fromRGB(189, 82, 214),
            "flood_pump" to Color.fromRGB(69, 150, 245), "lost_miner" to Color.fromRGB(255, 95, 109),
            "power_switch" to Color.fromRGB(255, 214, 72), "creature_nest" to Color.fromRGB(255, 90, 55),
            "creature" to Color.fromRGB(255, 135, 60),
            "extraction" to Color.fromRGB(85, 217, 139),
        )
    }
}
