package ru.ruscrafting.farms.paper.mine

import ru.ruscrafting.farms.paper.worksite.captureLoadedChunks
import ru.ruscrafting.farms.paper.worksite.canReceiveGuidance
import org.bukkit.Chunk
import org.bukkit.entity.Player
import org.bukkit.block.Block
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockDamageEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.Location
import ru.ruscrafting.farms.config.MineZoneSettings
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.MineShiftEngine
import ru.ruscrafting.farms.domain.MineShiftState
import ru.ruscrafting.farms.paper.ActivityStatus
import ru.ruscrafting.farms.paper.RegionGateway
import ru.ruscrafting.farms.paper.WorksiteModule
import ru.ruscrafting.farms.paper.WorksiteBlockBreakHandler
import ru.ruscrafting.farms.paper.WorksiteBlockBreakGuard
import ru.ruscrafting.farms.paper.WorksiteBlockDamageHandler
import ru.ruscrafting.farms.paper.WorksiteBlockPlaceHandler
import ru.ruscrafting.farms.paper.WorksiteBlockInteractHandler
import ru.ruscrafting.farms.paper.WorksitePlayerInteractHandler
import ru.ruscrafting.farms.paper.WorksiteMoveHandler
import ru.ruscrafting.farms.paper.WorksiteTeleportRetention
import ru.ruscrafting.farms.paper.WorksiteTemporaryBlockOwner
import ru.ruscrafting.farms.paper.WorksiteFastVisualHandler
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.mineClientBreakTicks
import ru.ruscrafting.farms.paper.scheduleMineClientResync
import ru.ruscrafting.farms.paper.mine.index.MineBlockIndex
import ru.ruscrafting.farms.paper.mine.index.MineChunkTicket
import ru.ruscrafting.farms.paper.mine.index.MineIndexDefinition
import ru.ruscrafting.farms.paper.mine.index.MineReindexJob
import ru.ruscrafting.farms.paper.mine.recovery.MineBlockRecoveryController
import ru.ruscrafting.farms.paper.mine.prospecting.MineProspectingController
import ru.ruscrafting.farms.paper.mine.mining.MineMiningController
import ru.ruscrafting.farms.paper.mine.loading.MineLoadingController
import ru.ruscrafting.farms.paper.mine.extraction.MineCartScene
import ru.ruscrafting.farms.paper.mine.extraction.MineExtractionController
import ru.ruscrafting.farms.paper.mine.incident.MineIncidentSet
import ru.ruscrafting.farms.paper.WorksiteEntityInteractHandler
import ru.ruscrafting.farms.paper.WorksiteEntityDeathHandler
import ru.ruscrafting.farms.paper.WorksiteEntityDamageHandler
import ru.ruscrafting.farms.paper.WorksiteGuidanceHandler
import ru.ruscrafting.farms.paper.ActivityBarKey
import ru.ruscrafting.farms.paper.worksite.WorksiteGuidancePresenter
import ru.ruscrafting.farms.paper.mine.admin.MineAdminService
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.paper.mine.admin.MineAdminStatus
import ru.ruscrafting.farms.paper.worksite.WorksiteAdminReindexTick
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import ru.ruscrafting.farms.paper.worksite.ServiceItemIdentity
import ru.ruscrafting.farms.paper.worksite.WorksiteParticipantOwner
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerReleaseReason
import ru.ruscrafting.farms.paper.worksite.WorksiteServiceItemOwner
import java.util.UUID

internal class MineModule(
    private val regions: RegionGateway,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val tasks: WorksiteTaskPort,
    private val state: WorksiteStatePort,
    private val transitions: MineTransitionCoordinator,
    internal val registry: MineRuntimeRegistry,
    internal val recovery: MineBlockRecoveryController,
    internal val index: MineBlockIndex,
    internal val tickets: MineChunkTicket,
    private val worldWarmup: MineWorldWarmup,
    private val prospecting: MineProspectingController,
    private val mining: MineMiningController,
    private val loading: MineLoadingController,
    private val extraction: MineExtractionController,
    private val cartScene: MineCartScene,
    private val incidents: MineIncidentSet,
    private val guidance: WorksiteGuidancePresenter,
    internal val admin: MineAdminService,
    private val clock: () -> Long,
    private val veins: ru.ruscrafting.farms.paper.mine.mining.MineVeinController,
    private val pickaxes: MinePickaxeSupply,
    private val lift: ru.ruscrafting.farms.paper.mine.lift.MineLiftAccess?,
    private val shiftArrival: ru.ruscrafting.farms.paper.mine.presentation.MineShiftArrival,
) : WorksiteModule<MineShiftState>, WorksiteBlockBreakHandler, WorksiteBlockBreakGuard, WorksiteBlockDamageHandler, WorksiteBlockPlaceHandler, ru.ruscrafting.farms.paper.WorksiteBucketFillHandler,
    WorksiteBlockInteractHandler, WorksitePlayerInteractHandler,
    WorksiteMoveHandler, WorksiteEntityInteractHandler, WorksiteEntityDeathHandler, WorksiteEntityDamageHandler, WorksiteFastVisualHandler,
    WorksiteParticipantOwner, WorksiteServiceItemOwner, WorksiteGuidanceHandler, WorksiteTeleportRetention, WorksiteTemporaryBlockOwner,
    ru.ruscrafting.farms.paper.WorksiteMovementGuard, ru.ruscrafting.farms.paper.WorksiteParticipantRecoveryOwner {
    override val kind: ActivityKind = ActivityKind.MINE

    override fun arrival(default: Location): Location = registry.at(default)?.let { shiftArrival.location(it, default) } ?: default
    override val zoneCount: Int get() = registry.size
    val pendingBlockCount: Int get() = recovery.pendingCount

    fun rebuild(configured: List<MineZoneSettings>, persisted: Map<String, MineShiftState>, cooldownMillis: Long) {
        mining.clear()
        veins.clear()
        index.clear()
        extraction.clearRoutes()
        registry.replace(MineRuntimeFactory.build(configured, persisted, cooldownMillis, regions))
    }

    fun reconfigure(configured: List<MineZoneSettings>, persisted: Map<String, MineShiftState>, cooldownMillis: Long) {
        mining.clear()
        veins.clear()
        index.clear()
        extraction.clearRoutes()
        registry.reconfigure(MineRuntimeFactory.build(configured, persisted, cooldownMillis, regions))
    }

    fun canStart(zoneId: String): Boolean = recovery.canStart(zoneId)

    override fun states(): Map<String, MineShiftState> =
        registry.snapshot().associate { it.settings.id to it.state }

    override fun statuses(): List<ActivityStatus> = registry.snapshot().map { runtime ->
        val (done, total) = progress(runtime)
        ActivityStatus(kind, runtime.settings.id, "phase.mine.${runtime.state.phase.name.lowercase()}", "$done/$total")
    }

    override fun tick(now: Long) {
        registry.snapshot().forEach { runtime ->
            tasks.guarded("mine_v2:${runtime.settings.id}") {
                transitions.apply(runtime, MineShiftEngine.tick(runtime.state, runtime.rules(), now), null)
                val nearby = runtime.region.world.players.filter { eligible(runtime, it) }
                if (runtime.settings.miningOnly && runtime.state.phase == MinePhase.IDLE) {
                    nearby.firstOrNull()?.let { prospecting.autoStart(runtime, it) }
                }
                // Visitors on other floors need a route. Only miners on site start jobs or receive supplies.
                val participants = nearby.filter { onSite(runtime, it) }
                participants.forEach { pickaxes.ensure(runtime, it) }
                incidents.tick(runtime, now, participants)
                extraction.completeMiningOrder(runtime)
                extraction.reconcile(runtime)
            }
        }
        tasks.guarded("mine_v2_lost_miner_maze") { incidents.process() }
        tasks.guarded("mine_v2_recovery") { recovery.processDue(now) }
    }

    override fun canAccess(player: Player): Boolean =
        registry.snapshot().any { access.hasAccess(player, it.settings.permission) }

    private fun eligible(runtime: MineRuntime, player: Player): Boolean =
        player.canReceiveGuidance(access) && !player.isDead && registry.forAudience(player.location) === runtime &&
            access.hasAccess(player, runtime.settings.permission)

    private fun onSite(runtime: MineRuntime, player: Player): Boolean =
        runtime.shiftFloor == null || (runtime.onShiftFloor(player.location.blockY) && runtime.region.contains(player.location) &&
            lift?.isRiding(player.uniqueId) != true)

    override fun onBreakHigh(event: BlockBreakEvent): Boolean =
        !access.isAdminEditing(event.player) && (incidents.onBreak(event) || mining.onBreakHigh(event))

    override fun onBreakMonitor(event: BlockBreakEvent): Boolean = mining.onBreakMonitor(event)

    fun allowsTemporaryFlow(from: Location, to: Location) = incidents.allowsTemporaryFlow(from, to)

    override fun onBucketFill(event: org.bukkit.event.player.PlayerBucketFillEvent): Boolean = incidents.onBucketFill(event)

    override fun onBlockDamage(event: BlockDamageEvent): Boolean {
        if (access.isAdminEditing(event.player)) return false
        if (registry.at(event.block.location) == null && incidents.protectsTemporaryBlock(event.block.location)) {
            event.isCancelled = !incidents.canMine(event.player, event.block)
            return true
        }
        val runtime = registry.at(event.block.location) ?: return false
        if (mining.onBlockDamage(event)) return true
        if (access.hasAccess(event.player, runtime.settings.permission) && incidents.canMine(event.player, event.block)) {
            event.isCancelled = false
        }
        val predictedBreakTicks = mineClientBreakTicks(event.block, event.player)
        scheduleMineClientResync(
            tasks,
            state,
            event.player,
            event.block,
            "damage:${runtime.settings.id}:${runtime.state.sequence}:${event.block.x}:${event.block.y}:${event.block.z}",
            predictedBreakTicks,
        )
        return true
    }

    override fun onBreakLowest(event: BlockBreakEvent): Boolean {
        if (access.isAdminEditing(event.player)) return false
        if (incidents.protectsTemporaryBlock(event.block.location)) { event.isCancelled = true; return true }
        return mining.onBreakLowest(event)
    }

    override fun onBlockPlace(event: BlockPlaceEvent): Boolean {
        if (access.isAdminEditing(event.player)) return false
        if (incidents.protectsTemporaryBlock(event.blockPlaced.location)) { event.isCancelled = true; return true }
        val runtime = registry.at(event.blockPlaced.location) ?: return false
        event.isCancelled = true
        mining.logPlacement(event, runtime, false)
        audience.sendActionBar(event.player, ru.ruscrafting.farms.config.MessageKey.MINE_MANAGED_REQUIRED)
        return true
    }

    override fun onInteract(event: PlayerInteractEvent, clicked: Block, player: Player): Boolean {
        // LEFT_CLICK_BLOCK precedes BlockBreakEvent in Paper. Editors must pass
        // this gate as well as the later damage/break guards.
        if (access.isAdminEditing(player)) return false
        val runtime = registry.at(clicked.location)
        if (event.action == org.bukkit.event.block.Action.LEFT_CLICK_BLOCK &&
            (mining.prepareHit(player, clicked) ||
                (runtime == null || access.hasAccess(player, runtime.settings.permission)) && incidents.canMine(player, clicked))) {
            event.setUseInteractedBlock(org.bukkit.event.Event.Result.ALLOW)
            event.setUseItemInHand(org.bukkit.event.Event.Result.ALLOW)
            return true
        }
        return incidents.onInteract(event) || loading.onInteract(event) || prospecting.onInteract(event)
    }

    override fun onInteract(event: PlayerInteractEvent, player: Player): Boolean {
        if (event.clickedBlock != null || access.isAdminEditing(player)) return false
        return incidents.onInteract(event)
    }

    override fun onMove(from: Location, to: Location, player: Player): Boolean =
        incidents.onMove(to, player) || loading.onMove(to, player) || extraction.onMove(from, to, player)

    override fun guardMovement(event: org.bukkit.event.player.PlayerMoveEvent): Boolean = incidents.guardMovement(event)

    override fun recoverPlayer(player: Player) = incidents.recoverPlayer(player)

    override fun retainOnTeleport(player: Player, destination: Location): Boolean =
        incidents.retainOnTeleport(player, destination)

    override fun protectsTemporaryBlock(location: Location): Boolean = incidents.protectsTemporaryBlock(location)

    override fun onInteractEntity(event: PlayerInteractEntityEvent): Boolean = incidents.onInteractEntity(event)

    override fun onEntityDeath(event: EntityDeathEvent): Boolean = incidents.onEntityDeath(event)

    override fun onEntityDamage(event: EntityDamageEvent): Boolean = incidents.onEntityDamage(event)

    override fun updateVisuals() {
        mining.prewarm()
        incidents.updateVisuals(clock())
        val supplyBudget = ru.ruscrafting.farms.paper.WorksiteTickBudget(1_024)
        registry.snapshot().forEach { runtime ->
            if (runtime.settings.miningOnly && runtime.state.phase == MinePhase.MINING &&
                !incidents.blocksOreSupply(runtime) &&
                runtime.region.world.players.any { eligible(runtime, it) && onSite(runtime, it) }) {
                tasks.guarded("mine_v2_supply:${runtime.settings.id}") { veins.tick(runtime, clock(), supplyBudget) }
            }
        }
        tasks.guarded("mine_v2_reindex") { admin.tickReindexes(REINDEX_BLOCKS_PER_TICK) }
        tasks.guarded("mine_v2_index_flush") { index.flushDirty() }
    }

    override fun beforeChunkUnload(chunk: Chunk) = index.flushChunk(chunk)

    override fun updateGuidance(expectedBars: MutableSet<ActivityBarKey>) = guidance.updateHud(clock(), expectedBars)

    override fun emitGuidance() = guidance.emitParticles()

    override fun releasePlayer(player: Player, reason: WorksitePlayerReleaseReason) {
        mining.releasePlayer(player)
        loading.releasePlayer(player, reason)
        incidents.releasePlayer(player, reason)
        guidance.releasePlayer(player)
    }

    override fun isActive(identity: ServiceItemIdentity): Boolean =
        pickaxes.isActive(identity) || loading.isActive(identity) || incidents.isActive(identity)

    override fun release(playerId: UUID, identity: ServiceItemIdentity, reason: WorksitePlayerReleaseReason) {
        loading.release(playerId, identity, reason)
        incidents.release(playerId, identity, reason)
    }

    override fun activateLoadedState() {
        worldWarmup.activate(registry.snapshot().map { it.region.world }, registry.snapshot())
        tasks.captureLoadedChunks { chunk ->
            registry.snapshot().filter { it.region.world === chunk.world }.forEach { runtime ->
                index.reconcileChunk(runtime.indexDefinition(), chunk)
                incidents.reconcileChunk(runtime, chunk)
            }
            cartScene.reconcileChunk(chunk)
        }
        registry.snapshot().forEach(extraction::reconcile)
        incidents.reconcileRecovery()
        recovery.activateLoadedState()
        // Mining-only maps depend on a complete visible-surface index. Rebuild it on every activation,
        // including a persisted active order after a restart or region topology change.
        registry.snapshot().filter { it.settings.miningOnly }.forEach {
            mining.logRuntimeActivation(it)
            admin.startReindex(it.settings.id)
        }
    }

    override fun reconcileChunk(chunk: Chunk) {
        registry.snapshot().filter { it.region.world === chunk.world }.forEach { runtime ->
            index.reconcileChunk(runtime.indexDefinition(), chunk)
        }
        recovery.reconcileChunk(chunk)
        incidents.reconcileRecovery(chunk)
        cartScene.reconcileChunk(chunk)
        registry.snapshot().filter { it.region.world === chunk.world }.forEach { runtime ->
            incidents.reconcileChunk(runtime, chunk)
        }
    }

    fun onEntitiesLoad(chunk: Chunk, entities: List<org.bukkit.entity.Entity>) {
        registry.snapshot().filter { it.region.world === chunk.world }.forEach { runtime ->
            incidents.onEntitiesLoad(runtime, chunk, entities)
        }
    }

    override fun beforeReload(reason: String) {
        guidance.clear()
        mining.clear()
        incidents.beforeReload()
        veins.clear()
        worldWarmup.cleanup()
        admin.cleanup()
        index.flushDirty(Int.MAX_VALUE)
        recovery.beforeReload(reason)
    }

    override fun cleanup(reason: String) {
        guidance.clear()
        mining.clear()
        veins.clear()
        worldWarmup.cleanup()
        recovery.cleanup(reason)
        loading.cleanup()
        extraction.cleanup()
        incidents.cleanup(shutdown = reason == "plugin_close")
        admin.cleanup()
        index.clear()
    }

    fun reindex(zoneId: String): MineReindexJob? = registry.byId(zoneId)?.let { runtime ->
        MineReindexJob(runtime.indexDefinition(), index, tickets)
    }

    val expeditionGates: ru.ruscrafting.farms.paper.navigation.MineExpeditionGates? get() = incidents.expeditionGates
    fun editExpeditionFurnishings(player: Player, action: String?) = incidents.editExpeditionFurnishings(player,action)
    fun expeditionStock() = incidents.expeditionStock()
    fun rebuildExpeditionStock(kind: ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind?) = incidents.rebuildExpeditionStock(kind)
    fun configureFactoryExperiments(zoneId: String, preset: String): Boolean =
        incidents.configureFactoryExperiments(zoneId, preset)

    fun adminStatus(zoneId: String): MineAdminStatus? = admin.status(zoneId)
    fun adminStart(zoneId: String, player: Player): Boolean = admin.start(zoneId, player)
    fun adminForceIncident(zoneId: String, type: MineIncidentType, now: Long): Boolean =
        admin.forceIncident(zoneId, type, now)
    fun adminStartReindex(zoneId: String): Boolean = admin.startReindex(zoneId)
    fun adminTickReindex(zoneId: String, budget: Int): WorksiteAdminReindexTick? = admin.tickReindex(zoneId, budget)
    fun adminCancelReindex(zoneId: String): Boolean = admin.cancelReindex(zoneId)

    private fun progress(runtime: MineRuntime): Pair<Int, Int> = when (runtime.state.phase) {
        MinePhase.PROSPECTING -> runtime.state.prospected to runtime.rules().prospectingQuota
        MinePhase.MINING -> runtime.state.mined to runtime.rules().miningQuota
        MinePhase.LOADING -> runtime.state.loaded to runtime.rules().loadingQuota
        MinePhase.EXTRACTION -> runtime.state.routeIndex to 1
        MinePhase.INCIDENT -> runtime.state.incident?.let { it.progress to it.required } ?: (0 to 1)
        MinePhase.IDLE, MinePhase.HAZARD, MinePhase.COOLDOWN -> 0 to 1
    }

    private fun MineRuntime.indexDefinition() = MineIndexDefinition(
        settings.id,
        region,
        mineableMaterials,
        settings.extractionRailMaterials.mapTo(linkedSetOf(), MaterialRules::material),
    )

    private companion object {
        const val REINDEX_BLOCKS_PER_TICK = 8_192
    }
}
