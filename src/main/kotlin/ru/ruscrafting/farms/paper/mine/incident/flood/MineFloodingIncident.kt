package ru.ruscrafting.farms.paper.mine.incident.flood

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetCandidate
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetStatus
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.MineRuntimeRegistry
import ru.ruscrafting.farms.paper.mine.incident.MineIncidentCoordinator
import ru.ruscrafting.farms.paper.mine.incident.orderMineIncidentPositions
import ru.ruscrafting.farms.paper.mine.incident.canFloodFrom
import ru.ruscrafting.farms.paper.mine.incident.blockType
import ru.ruscrafting.farms.paper.mine.incident.floodFootprint
import ru.ruscrafting.farms.paper.mine.incident.isLocalIncidentPosition
import ru.ruscrafting.farms.paper.mine.index.MineBlockIndex
import ru.ruscrafting.farms.paper.mine.recovery.MineIncidentBlockJournal
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import kotlin.math.absoluteValue

internal class MineFloodingIncident(
    private val registry: MineRuntimeRegistry,
    private val index: MineBlockIndex,
    private val incidents: MineIncidentCoordinator,
    private val journal: MineIncidentBlockJournal,
    private val state: WorksiteStatePort,
    private val access: ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort,
    private val items: ru.ruscrafting.farms.paper.worksite.WorksiteServiceItems? = null,
    private val locale: ru.ruscrafting.farms.config.ArcFarmsLocale? = null,
    private val candidateStock: ru.ruscrafting.farms.paper.mine.incident.MineIncidentCandidateStock? = null,
) {
    private val pendingScoops = mutableSetOf<String>()
    private val pendingPreparations = ConcurrentHashMap.newKeySet<String>()

    private class Session {
        var lastScooper: UUID? = null
        var water: WorksitePosition? = null
    }

    private val sessions = mutableMapOf<String, Session>()

    fun ensureKit(runtime: MineRuntime, player: Player) {
        if (!active(runtime) || access.isAdminEditing(player) || !access.hasAccess(player, runtime.settings.permission) ||
            player.gameMode == org.bukkit.GameMode.SPECTATOR) return
        val identity = ru.ruscrafting.farms.paper.worksite.ServiceItemIdentity(
            ru.ruscrafting.farms.domain.ActivityKind.MINE, runtime.settings.id, runtime.state.sequence,
            runtime.state.incident!!.objectiveNonce, ObjectiveTargetRole("flood_bucket"), player.uniqueId.toString())
        if (items?.has(player, identity) == true) return
        items?.issueTool(player, identity, Material.BUCKET,
            locale?.renderPath("mine.flood-bucket", player) ?: net.kyori.adventure.text.Component.empty())
    }

    fun isActive(identity: ru.ruscrafting.farms.paper.worksite.ServiceItemIdentity): Boolean {
        val runtime = registry.byId(identity.zoneId) ?: return false
        return identity.activity == ru.ruscrafting.farms.domain.ActivityKind.MINE && identity.role.value == "flood_bucket" &&
            active(runtime) && runtime.state.sequence == identity.sequence && runtime.state.incident?.objectiveNonce == identity.objectiveNonce
    }

    fun allowsFlow(from: org.bukkit.Location, to: org.bukkit.Location): Boolean {
        val runtime = registry.at(from) ?: return false
        if (!active(runtime) || from.world !== to.world || !runtime.onShiftFloor(from.blockY) ||
            !runtime.onShiftFloor(to.blockY)) return false
        val owned = journal.positions(runtime, INCIDENT_ID).toSet()
        return WorksitePosition(from.world.name, from.blockX, from.blockY, from.blockZ) in owned &&
            WorksitePosition(to.world.name, to.blockX, to.blockY, to.blockZ) in owned
    }

    fun start(runtime: MineRuntime, required: Int, now: Long): Boolean {
        val type = MineIncidentType.FLOODING
        val stock = candidateStock ?: return false
        val available = stock.candidates(runtime, type).filter { position ->
            val valid = runtime.canFloodFrom(position, index)
            if (!valid) stock.discard(runtime, type, position)
            valid
        }
        val position = orderMineIncidentPositions(runtime, available, 1, 0xF100DL).firstOrNull() ?: return false
        val candidate = ObjectiveTargetCandidate(
            "flood_1_${token(position.x)}_${token(position.z)}", position, ObjectiveTargetRole("flood_pump"), 0L,
        )
        // Flooding is one local obstruction, like cave-in, rather than several remote water rooms.
        if (!incidents.start(runtime, type, 1, now, listOf(candidate))) return false
        stock.discardFloodCandidate(runtime, position)
        clearSession(runtime)
        reconcile(runtime)
        return true
    }

    /** The marker only locates the leak; scooping always targets a real water block. */
    fun onInteractEntity(runtime: MineRuntime, targetId: String, player: Player): Boolean = false

    fun onInteract(event: PlayerInteractEvent): Boolean {
        if (event.action !in setOf(Action.RIGHT_CLICK_BLOCK, Action.RIGHT_CLICK_AIR) || event.item?.type != Material.BUCKET) return false
        val clicked = event.player.rayTraceBlocks(6.0, org.bukkit.FluidCollisionMode.ALWAYS)?.hitBlock
            ?: event.clickedBlock ?: return false
        val runtime = registry.at(clicked.location) ?: return false
        if (!active(runtime)) return false
        if (clicked.type != Material.WATER) return false
        val position = WorksitePosition(clicked.world.name, clicked.x, clicked.y, clicked.z)
        if (position !in waterPositions(runtime)) return false
        event.isCancelled = true
        drainAt(runtime, position, event.player)
        return true
    }

    fun onBucketFill(event: org.bukkit.event.player.PlayerBucketFillEvent): Boolean {
        val block = event.block
        val runtime = registry.at(block.location) ?: return false
        if (!active(runtime) || event.bucket != Material.BUCKET) return false
        val position = WorksitePosition(block.world.name, block.x, block.y, block.z)
        if (position !in waterPositions(runtime)) return false
        event.isCancelled = true
        if (event.player.world === block.world && event.player.location.distanceSquared(block.location) <= 36.0) {
            drainAt(runtime, position, event.player)
        }
        return true
    }

    fun reconcile(runtime: MineRuntime): Int {
        if (!active(runtime)) {
            clearSession(runtime)
            return 0
        }
        val key = incidentKey(runtime)
        // Journal persistence completes before the recovery callback applies water.
        // Do not replay those records while that first mutation is still pending.
        if (key in pendingPreparations || pendingScoops.any { it.startsWith("$key:") }) return 0
        val target = runtime.state.objective?.targets?.singleOrNull()
            ?.takeIf { it.status != ObjectiveTargetStatus.COMPLETED } ?: return 0
        // The journal is the exact footprint of this one breach. Never expand it after a scoop.
        val existing = waterPositions(runtime)
        if (!validLocation(runtime, target.position) || existing.any { !validLocation(runtime, it) }) {
            journal.restore(runtime, INCIDENT_ID)
            clearSession(runtime)
            incidents.abort(runtime)
            state.log(Level.WARNING, "Mine flood footprint excluded zone=${runtime.settings.id} sequence=${runtime.state.sequence}")
            return 0
        }
        if (existing.isNotEmpty()) {
            val session = sessions.getOrPut(key, ::Session)
            session.water = null
            var dry = true
            for (position in existing) {
                when (position.blockType()) {
                    Material.AIR -> continue
                    Material.WATER -> {
                        session.water = position
                        return 0
                    }
                    else -> dry = false // Unloaded or changed blocks are not proof that the water receded.
                }
            }
            if (dry) {
                val player = session.lastScooper?.let { Bukkit.getPlayer(it) }
                if (player != null) {
                    incidents.completeTarget(runtime, target.id, player)
                } else if (journal.ensureTemporary(existing.first(), Material.WATER)) {
                    // A restart or disconnect can leave only dry flow cells and nobody to credit.
                    // Replay just one owned source so the next miner can finish the job.
                    session.lastScooper = null
                    session.water = existing.first()
                }
            }
            return 0
        }
        val missing = runtime.floodFootprint(target.position).mapIndexedNotNull { ordinal, position ->
            if (validLocation(runtime, position) && position.blockType() == Material.AIR) ordinal to position else null
        }
        if (missing.isNotEmpty() && pendingPreparations.add(key)) journal.prepareAll(runtime, INCIDENT_ID, missing, Material.WATER).whenComplete { prepared, failure ->
            pendingPreparations.remove(key)
            if (incidentKey(runtime) != key) return@whenComplete
            if (failure != null || prepared != true) {
                state.log(
                    Level.WARNING,
                    "Mine flooding placement failed zone=${runtime.settings.id} sequence=${runtime.state.sequence} " +
                        "blocks=${missing.size} reason=${failure?.javaClass?.simpleName ?: "journal_rejected"}",
                    failure,
                )
                if (active(runtime)) journal.runOnMain {
                    if (!active(runtime) || incidentKey(runtime) != key) return@runOnMain
                    journal.restore(runtime, INCIDENT_ID)
                    incidents.abort(runtime)
                }
            } else {
                shapeWater(runtime)
            }
        }
        return missing.size
    }

    fun waterPositions(runtime: MineRuntime): List<WorksitePosition> = journal.positions(runtime, INCIDENT_ID)

    fun guidancePosition(runtime: MineRuntime): Location? {
        if (!active(runtime)) return null
        val water = sessions[incidentKey(runtime)]?.water ?: return null
        if (!validLocation(runtime, water) || water.blockType() != Material.WATER) return null
        return Location(runtime.region.world, water.x + 0.5, water.y + 0.5, water.z + 0.5)
    }

    fun protects(location: org.bukkit.Location): Boolean {
        val runtime = registry.at(location) ?: return false
        return WorksitePosition(location.world.name, location.blockX, location.blockY, location.blockZ) in journal.positions(runtime, INCIDENT_ID)
    }

    private fun drainAt(runtime: MineRuntime, clicked: WorksitePosition, player: Player) {
        if (access.isAdminEditing(player) || !access.hasAccess(player, runtime.settings.permission) ||
            player.gameMode == org.bukkit.GameMode.SPECTATOR || !validLocation(runtime, clicked) ||
            clicked.blockType() != Material.WATER) return
        val target = runtime.state.objective?.targets?.singleOrNull()
            ?.takeIf { it.status != ObjectiveTargetStatus.COMPLETED } ?: return
        val scope = incidentKey(runtime)
        val key = "$scope:${clicked.x}:${clicked.y}:${clicked.z}"
        if (!pendingScoops.add(key)) return
        journal.restoreNow(clicked).whenComplete { restored, failure ->
            pendingScoops.remove(key)
            if (failure != null || restored != true || !active(runtime) || incidentKey(runtime) != scope) return@whenComplete
            val session = sessions.getOrPut(scope, ::Session)
            session.lastScooper = player.uniqueId
            val remaining = waterPositions(runtime)
            session.water = remaining.firstOrNull { it.blockType() == Material.WATER }
            if (remaining.isEmpty()) {
                incidents.completeTarget(runtime, target.id, player)
            } else if (locale != null && session.water != null &&
                access.allowInteraction("mine-flood-scoop:${player.uniqueId}", 750L)) {
                player.sendActionBar(locale.renderPath("mine.flood-scooped", player))
            }
            player.playSound(player.location, Sound.BLOCK_WATER_AMBIENT, 0.75f, 1.15f)
        }
    }

    private fun incidentKey(runtime: MineRuntime): String =
        "${runtime.settings.id}:${runtime.state.sequence}:$INCIDENT_ID:${runtime.state.incident?.objectiveNonce ?: -1L}"

    private fun clearSession(runtime: MineRuntime) {
        if (sessions.isEmpty()) return
        val prefix = "${runtime.settings.id}:"
        sessions.keys.removeIf { it.startsWith(prefix) }
    }

    private fun active(runtime: MineRuntime): Boolean =
        runtime.state.phase == MinePhase.INCIDENT && runtime.state.incident?.type == MineIncidentType.FLOODING

    private fun token(value: Int): String = if (value < 0) "m${value.toLong().absoluteValue}" else value.toString()

    private fun shapeWater(runtime: MineRuntime) {
        // Every potential flow cell is durable before the first source receives a physics update.
        val positions = journal.positions(runtime, INCIDENT_ID)
        val source = positions.firstOrNull() ?: return
        val world = runtime.region.world
        if (positions.any { !validLocation(runtime, it) || !world.isChunkLoaded(it.x shr 4, it.z shr 4) }) return
        positions.drop(1).forEach { point -> world.getBlockAt(point.x, point.y, point.z).setType(Material.AIR, false) }
        val block = world.getBlockAt(source.x, source.y, source.z)
        block.setType(Material.AIR, false)
        block.setType(Material.WATER, true)
        sessions.getOrPut(incidentKey(runtime), ::Session).water = source
    }

    private fun validLocation(runtime: MineRuntime, position: WorksitePosition): Boolean =
        runtime.isLocalIncidentPosition(position) && index.allowsEvent(position)

    private companion object {
        const val INCIDENT_ID = "flooding"
    }
}
